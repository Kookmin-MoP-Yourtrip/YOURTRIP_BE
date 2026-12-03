package backend.yourtrip.global.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import backend.yourtrip.global.ai.config.AiRequestPoolProperties;
import backend.yourtrip.global.config.AsyncConfig;
import backend.yourtrip.global.exception.RetryLaterException;
import backend.yourtrip.global.exception.errorCode.AiCourseErrorCode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@DisplayName("AiRequestDispatcher — 요청 풀이 가득 찼을 때만 거절한다")
class AiRequestDispatcherTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AiCourseMetrics metrics = new AiCourseMetrics(registry);

    private AiRequestDispatcher dispatcherOver(java.util.concurrent.Executor executor) {
        return new AiRequestDispatcher(executor, new AiRequestPoolProperties(1, 7), metrics);
    }

    @Test
    @DisplayName("풀에 자리가 있으면 작업을 실행하고 결과를 돌려준다")
    void runsWorkWhenPoolHasRoom() {
        CompletableFuture<String> result = dispatcherOver(Runnable::run).dispatch(() -> "ok");

        assertThat(result.join()).isEqualTo("ok");
        assertThat(registry.counter(AiCourseMetrics.SATURATED).count()).isZero();
    }

    @Test
    @DisplayName("풀이 거부하면 작업을 실행하지 않고 Retry-After 와 함께 AI_COURSE_BUSY 로 거절하며 포화로 센다")
    void rejectsWhenPoolRejects() {
        AtomicBoolean ran = new AtomicBoolean();
        AiRequestDispatcher dispatcher = dispatcherOver(task -> {
            throw new RejectedExecutionException("full");
        });

        assertThatThrownBy(() -> dispatcher.dispatch(() -> {
            ran.set(true);
            return null;
        })).isInstanceOfSatisfying(RetryLaterException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(AiCourseErrorCode.AI_COURSE_BUSY);
            assertThat(e.getRetryAfterSeconds()).isEqualTo(7);
        });

        assertThat(ran).isFalse();
        assertThat(registry.counter(AiCourseMetrics.SATURATED).count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("큐 없는 실제 요청 풀은 스레드가 다 찬 순간 다음 요청을 즉시 거절하고, 자리가 나면 다시 받는다")
    void realPoolRejectsImmediatelyWhenFull() throws Exception {
        ThreadPoolTaskExecutor pool = AsyncConfig.requestExecutorFor(1);
        try {
            AiRequestDispatcher dispatcher = dispatcherOver(pool);
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CompletableFuture<String> first = dispatcher.dispatch(() -> {
                started.countDown();
                await(release);
                return "first";
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> dispatcher.dispatch(() -> "second"))
                .isInstanceOf(RetryLaterException.class);

            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("first");
            // 스레드가 풀로 돌아와 다음 작업을 받을 때까지는 큐가 없어 제출이 거절될 수 있다 — 접수될 때까지 제한 시간 안에서 재시도한다
            CompletableFuture<String> third = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (third == null) {
                try {
                    third = dispatcher.dispatch(() -> "third");
                } catch (RetryLaterException e) {
                    assertThat(System.nanoTime()).as("자리가 돌아오지 않았다").isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            assertThat(third.get(5, TimeUnit.SECONDS)).isEqualTo("third");
        } finally {
            pool.shutdown();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
