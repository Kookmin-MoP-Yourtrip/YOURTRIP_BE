package backend.yourtrip.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@DisplayName("AsyncConfig")
class AsyncConfigTest {

    @Nested
    @DisplayName("aiAgentExecutor — 줄이 풀이 아니라 LLM 슬롯 앞에 서야 한다 (#177)")
    class AgentExecutor {

        @Test
        @DisplayName("스레드 수는 슬롯 수를 따라가고, core 와 max 가 같다")
        void threadsFollowPermits() {
            ThreadPoolTaskExecutor executor = AsyncConfig.agentExecutorFor(4);
            try {
                assertThat(executor.getCorePoolSize()).isEqualTo(4 * AsyncConfig.THREADS_PER_PERMIT);
                assertThat(executor.getMaxPoolSize()).isEqualTo(executor.getCorePoolSize());
            } finally {
                executor.shutdown();
            }
        }

        /**
         * 슬롯보다 많은 작업이 몰려도 전부 스레드를 얻어야, 기다림이 세마포어(대기 상한·지표 있음) 앞으로
         * 간다. #177 이전 설정은 작업 5개째부터 큐에 쌓였다(STEP-4 실측: 동시 5명에서 큐 최대 11).
         */
        @Test
        @DisplayName("슬롯 × 4 개의 작업이 동시에 와도 큐에 쌓이지 않고 모두 스레드를 얻는다")
        void absorbsBurstWithoutQueueing() throws Exception {
            int permits = 4;
            int tasks = permits * AsyncConfig.THREADS_PER_PERMIT;
            ThreadPoolTaskExecutor executor = AsyncConfig.agentExecutorFor(permits);
            CountDownLatch started = new CountDownLatch(tasks);
            CountDownLatch release = new CountDownLatch(1);
            try {
                for (int i = 0; i < tasks; i++) {
                    executor.execute(() -> {
                        started.countDown();
                        await(release);
                    });
                }

                assertThat(started.await(5, TimeUnit.SECONDS)).as("모든 작업이 실행을 시작했다").isTrue();
                ThreadPoolExecutor pool = executor.getThreadPoolExecutor();
                assertThat(pool.getActiveCount()).isEqualTo(tasks);
                assertThat(pool.getQueue()).isEmpty();
            } finally {
                release.countDown();
                executor.shutdown();
            }
        }
    }

    @Nested
    @DisplayName("mailExecutor — SMTP 지연이 Tomcat 워커로 새지 않아야 한다 (#221)")
    class MailExecutor {

        @Test
        @DisplayName("스레드 4(core = max), 큐 50, 종료 시 큐를 비운다")
        void sizing() {
            ThreadPoolTaskExecutor executor = new AsyncConfig().mailExecutor();
            try {
                assertThat(executor.getCorePoolSize()).isEqualTo(4);
                assertThat(executor.getMaxPoolSize()).isEqualTo(executor.getCorePoolSize());
                assertThat(executor.getQueueCapacity()).isEqualTo(50);
                assertThat(executor.getThreadNamePrefix()).isEqualTo("mail-");
            } finally {
                executor.shutdown();
            }
        }

        /**
         * {@code CallerRunsPolicy}로 바뀌면 넘친 메일을 호출한 Tomcat 워커가 직접 SMTP로 보낸다. 그러면 개선 전처럼
         * SMTP 지연이 워커를 묶는다 — 예외 없이 조용히 격리가 사라지므로 거부 정책을 직접 잠근다.
         */
        @Test
        @DisplayName("넘치면 호출 스레드가 떠안지 않고 거절한다(AbortPolicy)")
        void abortsInsteadOfCallerRuns() {
            ThreadPoolTaskExecutor executor = new AsyncConfig().mailExecutor();
            try {
                assertThat(executor.getThreadPoolExecutor().getRejectedExecutionHandler())
                    .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
            } finally {
                executor.shutdown();
            }
        }
    }

    @Nested
    @DisplayName("aiAgentExecutor — LLM 호출 풀")
    class AiAgentExecutor {

        /**
         * {@code CallerRunsPolicy}면 넘친 LLM 호출을 예산을 감시하는 요청 스레드가 직접 실행해 마감 판정도
         * 취소도 못 하게 된다. 거절은 에이전트가 그 day(또는 Planner)의 폴백으로 처리한다.
         */
        @Test
        @DisplayName("넘치면 호출 스레드가 떠안지 않고 거절한다(AbortPolicy)")
        void abortsInsteadOfCallerRuns() {
            ThreadPoolTaskExecutor executor = AsyncConfig.agentExecutorFor(5);
            try {
                assertThat(executor.getThreadPoolExecutor().getRejectedExecutionHandler())
                    .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
            } finally {
                executor.shutdown();
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
