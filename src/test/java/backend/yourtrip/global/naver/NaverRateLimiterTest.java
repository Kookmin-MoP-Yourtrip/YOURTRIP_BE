package backend.yourtrip.global.naver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * {@link NaverRateLimiter} — 버스트 뒤 고른 간격, 대기 상한 거절 (이슈 #185).
 *
 * <p>시계를 가짜로 바꿔 잰다. 제한기는 예약만 하고 자지 않으므로, "기다렸다가 보낸 뒤 다음 호출을
 * 예약한다"는 순차 호출자의 흐름은 {@link #sendAfterWait}가 시계를 대기만큼 밀어 흉내 낸다.
 */
@DisplayName("NaverRateLimiter — 서버 단위 호출 속도 제한 (이슈 #185)")
class NaverRateLimiterTest {

    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);

    /** 초당 25건 = 40ms 간격. */
    private static final double RATE = 25;

    private final AtomicLong clock = new AtomicLong(1_000_000 * MS);
    private final List<Long> sleeps = new ArrayList<>();

    private NaverRateLimiter limiter(int burst, long maxWaitMs) {
        return new NaverRateLimiter(RATE, burst, maxWaitMs, clock::get);
    }

    /** 예약한 대기만큼 시간이 흐른 뒤 보내는 호출자 하나. 다음 예약은 그 시각에 일어난다. */
    private long sendAfterWait(NaverRateLimiter limiter) {
        long wait = limiter.reserve();
        if (wait > 0) {
            sleeps.add(wait);
            clock.addAndGet(wait);
        }
        return wait;
    }

    @Nested
    @DisplayName("버스트와 간격")
    class BurstAndInterval {

        @Test
        @DisplayName("쉬던 뒤에는 burst 건을 기다리지 않고 내보낸다 — 단일 요청의 기본 질의가 늦어지지 않는다")
        void burstPassesImmediately() throws Exception {
            NaverRateLimiter limiter = limiter(15, 2_000);

            for (int i = 0; i < 15; i++) {
                assertThat(sendAfterWait(limiter)).as("%d번째", i + 1).isZero();
            }
            assertThat(sleeps).isEmpty();
        }

        @Test
        @DisplayName("버스트를 넘긴 호출은 간격(1/rate)마다 하나씩 나간다")
        void spacesCallsAfterBurst() throws Exception {
            NaverRateLimiter limiter = limiter(15, 2_000);
            for (int i = 0; i < 15; i++) {
                sendAfterWait(limiter);
            }

            assertThat(sendAfterWait(limiter)).isEqualTo(40 * MS);
            assertThat(sendAfterWait(limiter)).isEqualTo(40 * MS);
        }

        @Test
        @DisplayName("한꺼번에 몰린 호출의 대기는 줄 선 순서대로 간격만큼 늘어난다 — 시계가 멈춘 채 예약만 쌓인다")
        void queuedWaitsGrowLinearly() throws Exception {
            // 시계를 밀지 않아 "같은 순간 몰린 호출들"을 흉내 낸다.
            NaverRateLimiter limiter = new NaverRateLimiter(RATE, 1, 2_000, clock::get);

            List<Long> waits = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                waits.add(limiter.reserve());
            }
            assertThat(waits).containsExactly(0L, 40 * MS, 80 * MS, 120 * MS);
        }

        @Test
        @DisplayName("충분히 쉬면 버스트가 다시 찬다")
        void refillsAfterIdle() throws Exception {
            NaverRateLimiter limiter = limiter(3, 2_000);
            for (int i = 0; i < 3; i++) {
                sendAfterWait(limiter);
            }
            clock.addAndGet(1_000 * MS);

            for (int i = 0; i < 3; i++) {
                assertThat(sendAfterWait(limiter)).isZero();
            }
        }

        @Test
        @DisplayName("임의의 1초 창에 나가는 호출은 burst + rate 를 넘지 않는다")
        void boundsAnyOneSecondWindow() throws Exception {
            NaverRateLimiter limiter = limiter(15, 60_000);
            long start = clock.get();
            int sent = 0;
            while (true) {
                sendAfterWait(limiter);
                if (clock.get() - start >= TimeUnit.SECONDS.toNanos(1)) {
                    break;
                }
                sent++;
            }
            // 버스트 15 + 1초 동안 25건 (경계의 1건은 1초 시점에 나가므로 창 밖이다)
            assertThat(sent).isEqualTo(15 + 25 - 1);
        }
    }

    @Nested
    @DisplayName("대기 상한")
    class MaxWait {

        @Test
        @DisplayName("상한보다 오래 기다려야 하면 -1 로 거절한다")
        void rejectsBeyondMaxWait() throws Exception {
            NaverRateLimiter limiter = new NaverRateLimiter(RATE, 1, 100, clock::get);

            assertThat(limiter.reserve()).isZero();          // 0ms
            assertThat(limiter.reserve()).isEqualTo(40 * MS); // 40ms
            assertThat(limiter.reserve()).isEqualTo(80 * MS); // 80ms
            assertThat(limiter.reserve()).as("120ms > 상한 100ms").isEqualTo(-1);
        }

        @Test
        @DisplayName("거절은 차례를 예약하지 않는다 — 포기한 호출이 뒤 호출의 대기를 늘리면 안 된다")
        void rejectionDoesNotReserve() throws Exception {
            NaverRateLimiter limiter = new NaverRateLimiter(RATE, 1, 100, clock::get);
            for (int i = 0; i < 3; i++) {
                limiter.reserve();
            }
            assertThat(limiter.reserve()).isEqualTo(-1);
            assertThat(limiter.reserve()).isEqualTo(-1);

            clock.addAndGet(40 * MS);
            assertThat(limiter.reserve())
                .as("거절이 예약했다면 여기서도 상한을 넘었을 것이다")
                .isEqualTo(80 * MS);
        }
    }

    @Nested
    @DisplayName("동시성과 경계")
    class Concurrency {

        @Test
        @DisplayName("여러 스레드가 동시에 와도 같은 차례를 두 번 주지 않는다")
        void reservesDistinctSlotsAcrossThreads() throws Exception {
            NaverRateLimiter limiter = new NaverRateLimiter(RATE, 1, 60_000, clock::get);
            int threads = 16;
            List<Long> waits = java.util.Collections.synchronizedList(new ArrayList<>());
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> workers = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                workers.add(Thread.ofPlatform().start(() -> {
                    try {
                        start.await();
                        waits.add(limiter.reserve());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            start.countDown();
            for (Thread worker : workers) {
                worker.join();
            }

            // 시계가 멈춰 있으므로 대기는 0, 40, 80 … 이 정확히 한 번씩 나와야 한다.
            List<Long> expected = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                expected.add(i * 40 * MS);
            }
            assertThat(waits).containsExactlyInAnyOrderElementsOf(expected);
        }

        @Test
        @DisplayName("제한 없는 인스턴스는 기다리지 않는다 — 스텁 테스트·프로브용")
        void unlimitedNeverWaits() throws Exception {
            NaverRateLimiter unlimited = NaverRateLimiter.unlimited();
            for (int i = 0; i < 1_000; i++) {
                assertThat(unlimited.reserve()).isZero();
            }
        }

        @Test
        @DisplayName("잘못된 설정은 기동 시점에 거부한다")
        void rejectsInvalidSettings() {
            assertThatThrownBy(() -> new NaverRateLimiter(0, 1, 100))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new NaverRateLimiter(25, 0, 100))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
