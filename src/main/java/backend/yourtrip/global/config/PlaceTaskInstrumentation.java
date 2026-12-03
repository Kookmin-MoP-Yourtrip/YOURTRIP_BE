package backend.yourtrip.global.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.TimeUnit;
import org.springframework.core.task.TaskDecorator;

/**
 * 장소 API 풀({@code placeGroundingExecutor})의 작업이 <b>어디서 시간을 쓰는지</b> 잰다.
 *
 * <h2>왜 필요한가</h2>
 * #229 부하테스트에서 504의 직접 원인은 후보 공급이 예산 안에 끝나지 못한 것이었다(r70 17/18,
 * r100 23/25). 원인 후보 중 둘이 이 풀에 걸려 있다. 하나는 16스레드가 차서 작업이 큐에서 기다리는
 * 것이고, 다른 하나는 큐까지 차서 {@code CallerRunsPolicy}로 요청 스레드가 장소 API 호출을 직접
 * 떠안는 것이다. 실행기 바인더({@code AiExecutorMetricsBinder})의 {@code executor.queued}는
 * 큐에 <b>몇 개</b>가 있는지만 알려 주고, 작업 하나가 <b>얼마나</b> 기다렸는지와 caller-runs가
 * 몇 번 났는지는 알려 주지 않는다.
 *
 * <h2>동작을 바꾸지 않는다</h2>
 * 거절 처리기는 {@code ThreadPoolExecutor.CallerRunsPolicy}와 같은 일을 한다(풀이 종료됐으면
 * 버리고, 아니면 호출 스레드에서 실행한다). 감싸서 시간만 잰다. 이 계측은 비동기 전환 전후를
 * 같은 잣대로 비교하는 도구이므로, 계측이 동작을 바꾸면 기준선 자체가 흔들린다.
 *
 * <h2>caller-runs를 구별하는 방법</h2>
 * 작업 데코레이터는 실행 시점에 자기가 풀 스레드에서 도는지 호출 스레드에서 도는지 모른다.
 * "제출 스레드와 실행 스레드가 같은가"로 가르면 틀린다 — 풀 스레드가 같은 풀에 제출한
 * 작업(시더의 수식어 질의)을 큐에서 자기가 다시 꺼내 실행할 수 있기 때문이다. 그래서 거절
 * 처리기가 실행하는 동안만 {@link ThreadLocal} 표시를 세우고, 데코레이터는 그 표시를 읽는다.
 */
final class PlaceTaskInstrumentation {

    /** 제출부터 풀 스레드가 실행을 시작할 때까지. caller-runs로 실행된 작업은 기다리지 않았으므로 빠진다. */
    static final String QUEUE_WAIT = "ai.place.task.queue.wait";

    /**
     * 작업 하나의 실행 시간. {@code mode=caller_runs}의 count가 caller-runs 발생 횟수이고,
     * sum은 요청 스레드가 장소 API 호출을 직접 떠안은 총 시간이다.
     */
    static final String RUN = "ai.place.task.run";

    static final String MODE_POOLED = "pooled";
    static final String MODE_CALLER_RUNS = "caller_runs";

    /** 상한은 요청 예산(35초)과 같다. 그보다 오래 걸리는 작업은 이미 마감 뒤라 구별할 이유가 없다. */
    private static final Duration MAX_EXPECTED = Duration.ofSeconds(35);
    private static final Duration MIN_EXPECTED = Duration.ofMillis(1);

    private static final ThreadLocal<Boolean> RUNNING_AS_CALLER = new ThreadLocal<>();

    private final Timer queueWait;
    private final Timer pooledRun;
    private final Timer callerRun;

    /** 시계열을 0으로 미리 등록한다 — "caller-runs 0건"과 "시계열 없음"을 갈라야 전후 비교가 된다. */
    PlaceTaskInstrumentation(MeterRegistry registry) {
        this.queueWait = timer(QUEUE_WAIT).register(registry);
        this.pooledRun = timer(RUN).tag("mode", MODE_POOLED).register(registry);
        this.callerRun = timer(RUN).tag("mode", MODE_CALLER_RUNS).register(registry);
    }

    private static Timer.Builder timer(String name) {
        return Timer.builder(name)
            .publishPercentileHistogram()
            .minimumExpectedValue(MIN_EXPECTED)
            .maximumExpectedValue(MAX_EXPECTED);
    }

    /**
     * 제출 시각을 붙잡아 두었다가 실행 시작 시점에 큐 대기를 기록한다.
     *
     * <p>{@code ThreadPoolTaskExecutor}는 데코레이터를 거절 판정보다 <b>먼저</b> 적용한다. 그래서
     * 거절 처리기가 받는 작업도 이 래퍼이고, caller-runs 실행도 여기서 잰다.
     */
    TaskDecorator decorator() {
        return task -> {
            long submittedNanos = System.nanoTime();
            return () -> {
                boolean callerRuns = Boolean.TRUE.equals(RUNNING_AS_CALLER.get());
                long startNanos = System.nanoTime();
                if (!callerRuns) {
                    queueWait.record(startNanos - submittedNanos, TimeUnit.NANOSECONDS);
                }
                try {
                    task.run();
                } finally {
                    (callerRuns ? callerRun : pooledRun)
                        .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
                }
            };
        };
    }

    /**
     * {@code CallerRunsPolicy}와 같은 동작에 caller-runs 표시만 더한다.
     *
     * <p>표시를 지우지 않고 이전 값으로 되돌리는 이유는 중첩 때문이다. caller-runs로 실행 중인 작업이
     * 다시 같은 풀에 제출해 또 거절되면 처리기가 한 번 더 겹친다. 안쪽이 표시를 지우면 바깥 작업이
     * 끝날 때 잘못된 {@code mode}로 기록된다.
     */
    RejectedExecutionHandler callerRunsPolicy() {
        return (task, executor) -> {
            if (executor.isShutdown()) {
                return;
            }
            Boolean outer = RUNNING_AS_CALLER.get();
            RUNNING_AS_CALLER.set(Boolean.TRUE);
            try {
                task.run();
            } finally {
                if (outer == null) {
                    RUNNING_AS_CALLER.remove();
                } else {
                    RUNNING_AS_CALLER.set(outer);
                }
            }
        };
    }
}
