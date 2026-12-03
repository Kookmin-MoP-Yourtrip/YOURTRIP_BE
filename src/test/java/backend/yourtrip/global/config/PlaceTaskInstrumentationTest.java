package backend.yourtrip.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 묻는 것은 두 가지다. 풀에서 돈 작업과 호출 스레드가 떠안은 작업을 <b>섞지 않고</b> 세는가, 그리고
 * 계측이 {@code CallerRunsPolicy}의 동작을 <b>바꾸지 않는가</b>.
 *
 * <p>스레드 1개·큐 0인 풀로 caller-runs를 일부러 일으킨다. 운영 풀(16·큐 200)로는 테스트에서 포화를
 * 재현하기 어렵고, 계측이 보는 것은 풀 크기가 아니라 "거절됐는가"다.
 */
@DisplayName("PlaceTaskInstrumentation — 장소 API 풀의 큐 대기와 caller-runs 계측")
class PlaceTaskInstrumentationTest {

    private SimpleMeterRegistry registry;
    private ThreadPoolTaskExecutor executor;
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        PlaceTaskInstrumentation instrumentation = new PlaceTaskInstrumentation(registry);
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(0);
        executor.setTaskDecorator(instrumentation.decorator());
        executor.setRejectedExecutionHandler(instrumentation.callerRunsPolicy());
        executor.setThreadNamePrefix("place-test-");
        executor.initialize();
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        executor.shutdown();
    }

    @Test
    @DisplayName("실행 전에도 시계열이 0으로 등록돼 있다 — caller-runs 0건과 시계열 없음은 다르다")
    void registersZeroSeries() {
        assertThat(queueWait().count()).isZero();
        assertThat(run(PlaceTaskInstrumentation.MODE_POOLED).count()).isZero();
        assertThat(run(PlaceTaskInstrumentation.MODE_CALLER_RUNS).count()).isZero();
    }

    @Test
    @DisplayName("풀 스레드에서 돈 작업은 큐 대기와 pooled 실행으로 기록된다")
    void recordsPooledTask() throws Exception {
        CountDownLatch done = new CountDownLatch(1);

        executor.execute(done::countDown);

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        awaitRecorded(PlaceTaskInstrumentation.MODE_POOLED, 1);
        assertThat(queueWait().count()).isEqualTo(1);
        assertThat(run(PlaceTaskInstrumentation.MODE_CALLER_RUNS).count()).isZero();
    }

    @Test
    @DisplayName("풀이 차서 거절된 작업은 호출 스레드에서 실행되고 caller_runs 로만 기록된다")
    void recordsCallerRuns() throws Exception {
        occupyOnlyThread();
        AtomicReference<Thread> ranOn = new AtomicReference<>();

        executor.execute(() -> ranOn.set(Thread.currentThread()));

        assertThat(ranOn.get()).as("CallerRunsPolicy 와 같게 호출 스레드에서 돈다")
            .isSameAs(Thread.currentThread());
        assertThat(run(PlaceTaskInstrumentation.MODE_CALLER_RUNS).count()).isEqualTo(1);
        // 큐 대기는 풀을 점유한 첫 작업 하나뿐이다. caller-runs 작업은 기다리지 않았다.
        assertThat(queueWait().count()).isEqualTo(1);
    }

    /**
     * caller-runs 로 도는 작업이 같은 풀에 다시 제출해 또 거절되는 경우다. 안쪽 처리기가 표시를
     * 지워 버리면 바깥 작업이 pooled 로 잘못 기록된다.
     */
    @Test
    @DisplayName("caller-runs 가 겹쳐도 바깥 작업이 pooled 로 잘못 기록되지 않는다")
    void nestedCallerRunsKeepsMode() throws Exception {
        occupyOnlyThread();
        AtomicBoolean innerRan = new AtomicBoolean();

        executor.execute(() -> executor.execute(() -> innerRan.set(true)));

        assertThat(innerRan).isTrue();
        assertThat(run(PlaceTaskInstrumentation.MODE_CALLER_RUNS).count()).isEqualTo(2);
        assertThat(run(PlaceTaskInstrumentation.MODE_POOLED).count()).isZero();
    }

    @Test
    @DisplayName("풀이 종료됐으면 CallerRunsPolicy 처럼 작업을 조용히 버린다")
    void discardsAfterShutdown() {
        executor.shutdown();
        AtomicBoolean ran = new AtomicBoolean();

        executor.getThreadPoolExecutor().execute(() -> ran.set(true));

        assertThat(ran).isFalse();
        assertThat(run(PlaceTaskInstrumentation.MODE_CALLER_RUNS).count()).isZero();
    }

    @Test
    @DisplayName("운영 풀은 크기·큐를 그대로 두고 계측만 씌운다")
    void productionExecutorKeepsShape() throws Exception {
        SimpleMeterRegistry productionRegistry = new SimpleMeterRegistry();
        ThreadPoolTaskExecutor production = new AsyncConfig().placeGroundingExecutor(productionRegistry);
        try {
            assertThat(production.getCorePoolSize()).isEqualTo(16);
            assertThat(production.getMaxPoolSize()).isEqualTo(16);
            assertThat(production.getQueueCapacity()).isEqualTo(200);

            CountDownLatch done = new CountDownLatch(1);
            production.execute(done::countDown);
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(productionRegistry.get(PlaceTaskInstrumentation.QUEUE_WAIT).timer().count())
                .isEqualTo(1);
        } finally {
            production.shutdown();
        }
    }

    /** 유일한 풀 스레드를 붙잡아 다음 제출이 거절되게 만든다. */
    private void occupyOnlyThread() throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        executor.execute(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    }

    /** 실행 시간은 작업 본문이 끝난 뒤 기록되므로, 본문의 래치보다 조금 늦을 수 있다. */
    private void awaitRecorded(String mode, long expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (run(mode).count() < expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(run(mode).count()).isEqualTo(expected);
    }

    private Timer queueWait() {
        return registry.get(PlaceTaskInstrumentation.QUEUE_WAIT).timer();
    }

    private Timer run(String mode) {
        return registry.get(PlaceTaskInstrumentation.RUN).tag("mode", mode).timer();
    }
}
