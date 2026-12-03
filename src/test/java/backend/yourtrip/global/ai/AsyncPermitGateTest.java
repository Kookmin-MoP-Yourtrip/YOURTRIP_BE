package backend.yourtrip.global.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import backend.yourtrip.global.ai.AsyncPermitGate.Permit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Mono;

/**
 * {@link AsyncPermitGate} 검증 — 허가를 <b>새게 하지 않는가</b>가 핵심이다.
 *
 * <p>이 게이트는 {@code llm.max-concurrent-calls}(조직 TPM 예산)를 지키는 유일한 장치다. 허가가 새면 상한이
 * 조용히 줄어 호출이 영영 못 나가고, 반납이 겹쳐 부풀면 상한이 조용히 풀려 429를 맞는다. 둘 다 예외 없이
 * 일어나므로 테스트가 직접 허가 수를 세어야 한다.
 */
@DisplayName("AsyncPermitGate — 스레드 없는 동시 실행 허가")
class AsyncPermitGateTest {

    @Test
    @DisplayName("허가 수만큼은 즉시 받고, 초과분은 줄을 선다")
    void grantsUpToMaxThenQueues() {
        AsyncPermitGate gate = new AsyncPermitGate(2);

        Permit first = gate.acquire().block();
        Permit second = gate.acquire().block();
        List<Permit> third = subscribeCollecting(gate);

        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(third).isEmpty();
        assertThat(gate.inUse()).isEqualTo(2);
        assertThat(gate.waiting()).isEqualTo(1);
    }

    @Test
    @DisplayName("반납하면 가장 오래 기다린 호출이 허가를 받는다 — FIFO, 끼어들기 없음")
    void handsOffToOldestWaiter() {
        AsyncPermitGate gate = new AsyncPermitGate(1);
        Permit holder = gate.acquire().block();
        List<Permit> firstWaiter = subscribeCollecting(gate);
        List<Permit> secondWaiter = subscribeCollecting(gate);

        holder.release();

        assertThat(firstWaiter).hasSize(1);
        assertThat(secondWaiter).isEmpty();
        // 허가는 풀에 돌아가지 않고 대기자에게 직접 갔다 — 그 사이에 새 호출이 끼어들 수 없다.
        List<Permit> newcomer = subscribeCollecting(gate);
        assertThat(newcomer).isEmpty();
        assertThat(gate.inUse()).isEqualTo(1);
        assertThat(gate.waiting()).isEqualTo(2);
    }

    @Test
    @DisplayName("대기 중 취소하면 줄에서 빠지고, 다음 반납은 취소된 호출을 건너뛴다")
    void cancelWhileWaitingLeavesQueueAndKeepsPermitCount() {
        AsyncPermitGate gate = new AsyncPermitGate(1);
        Permit holder = gate.acquire().block();
        List<Permit> cancelledWaiter = new ArrayList<>();
        Disposable cancelled = gate.acquire().subscribe(cancelledWaiter::add);
        List<Permit> liveWaiter = subscribeCollecting(gate);

        cancelled.dispose();
        assertThat(gate.waiting()).isEqualTo(1);

        holder.release();

        assertThat(cancelledWaiter).isEmpty();
        assertThat(liveWaiter).hasSize(1);
        assertThat(gate.inUse()).isEqualTo(1);
    }

    @Test
    @DisplayName("구독 직후 이미 취소된 호출은 허가가 남아 있어도 가져가지 않는다")
    void cancelDuringSubscribeTakesNothing() {
        AsyncPermitGate gate = new AsyncPermitGate(1);

        gate.acquire().subscribe(new BaseSubscriber<>() {
            @Override
            protected void hookOnSubscribe(org.reactivestreams.Subscription subscription) {
                subscription.cancel();
            }
        });

        assertThat(gate.inUse()).isZero();
        assertThat(gate.waiting()).isZero();
    }

    @Test
    @DisplayName("같은 허가를 두 번 반납해도 허가 수가 부풀지 않는다")
    void releaseIsIdempotent() {
        AsyncPermitGate gate = new AsyncPermitGate(1);
        Permit permit = gate.acquire().block();

        permit.release();
        permit.release();

        assertThat(gate.inUse()).isZero();
        // 부풀었다면 허가가 2개로 보여 두 호출이 동시에 받는다.
        Permit first = gate.acquire().block();
        List<Permit> second = subscribeCollecting(gate);
        assertThat(first).isNotNull();
        assertThat(second).isEmpty();
    }

    @Test
    @DisplayName("timeout 으로 끊긴 대기는 줄에서 빠지고, 이후 허가는 정상으로 돈다")
    void timeoutLeavesQueueWithoutLeak() {
        AsyncPermitGate gate = new AsyncPermitGate(1);
        Permit holder = gate.acquire().block();

        assertThatThrownBy(() -> gate.acquire(Duration.ofMillis(50)).block())
            .hasRootCauseInstanceOf(TimeoutException.class);

        assertThat(gate.waiting()).isZero();
        holder.release();
        assertThat(gate.inUse()).isZero();
        assertThat(gate.acquire().block()).isNotNull();
    }

    @Test
    @DisplayName("usingWhen 으로 쓰면 완료·오류·취소 어느 경로에서도 반납된다")
    void usingWhenReleasesOnEveryPath() {
        AsyncPermitGate gate = new AsyncPermitGate(1);

        Mono.usingWhen(gate.acquire(), permit -> Mono.just("done"),
            permit -> Mono.fromRunnable(permit::release)).block();
        assertThat(gate.inUse()).as("완료").isZero();

        assertThatThrownBy(() -> Mono.usingWhen(gate.acquire(),
            permit -> Mono.<String>error(new IllegalStateException("실패")),
            permit -> Mono.fromRunnable(permit::release)).block())
            .isInstanceOf(IllegalStateException.class);
        assertThat(gate.inUse()).as("오류").isZero();

        Disposable running = Mono.usingWhen(gate.acquire(), permit -> Mono.never(),
            permit -> Mono.fromRunnable(permit::release)).subscribe();
        assertThat(gate.inUse()).as("호출 중").isEqualTo(1);
        running.dispose();
        assertThat(gate.inUse()).as("취소").isZero();
    }

    /**
     * 허가를 얻는 순간과 취소가 겹치는 경합을 무작위로 많이 일으킨 뒤, <b>허가가 정확히 복원되는지</b>를 본다.
     * 각 호출은 허가를 받아 잠시 쥐거나(usingWhen), 대기 중이나 보유 중에 무작위 시점에 취소되거나, timeout 으로 끊긴다.
     */
    @Test
    @DisplayName("무작위 획득·취소·타임아웃을 섞어도 허가가 새지 않고 상한을 넘지 않는다")
    void stressKeepsPermitsExact() throws Exception {
        int maxPermits = 3;
        int callers = 4_000;
        AsyncPermitGate gate = new AsyncPermitGate(maxPermits);
        AtomicInteger holders = new AtomicInteger();
        AtomicInteger maxHolders = new AtomicInteger();
        CountDownLatch finished = new CountDownLatch(callers);

        for (int i = 0; i < callers; i++) {
            // 허가를 받은 순간 세고, 반납 직전에 뺀다 — 허가의 실제 보유 구간을 그대로 센다. 호출 본문 안에서
            // 세면 취소 때 "본문 정리"와 "반납"의 순서에 따라 잠깐 부풀어 보이는 측정 오차가 생긴다.
            Mono<String> call = Mono.usingWhen(
                gate.acquire(Duration.ofMillis(ThreadLocalRandom.current().nextInt(1, 30)))
                    .doOnNext(permit -> maxHolders.accumulateAndGet(
                        holders.incrementAndGet(), Math::max)),
                permit -> Mono.delay(Duration.ofMillis(ThreadLocalRandom.current().nextInt(0, 3)))
                    .thenReturn("done"),
                permit -> Mono.fromRunnable(() -> {
                    holders.decrementAndGet();
                    permit.release();
                }));

            Disposable subscription = call
                .onErrorResume(error -> Mono.empty())
                .doFinally(signal -> finished.countDown())
                .subscribe();

            // 일부는 곧바로, 일부는 잠시 뒤에 취소해 "대기 중 취소"와 "보유 중 취소"와 "허가가 나가는 순간의 취소"를 모두 만든다.
            int cancelMode = ThreadLocalRandom.current().nextInt(4);
            if (cancelMode == 0) {
                subscription.dispose();
            } else if (cancelMode == 1) {
                Mono.delay(Duration.ofMillis(ThreadLocalRandom.current().nextInt(0, 5)))
                    .subscribe(ignored -> subscription.dispose());
            }
        }

        assertThat(finished.await(30, TimeUnit.SECONDS)).as("모든 호출이 끝나야 한다").isTrue();
        // 취소 훅이 도는 마지막 경로까지 정리될 시간을 준다.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((gate.inUse() != 0 || gate.waiting() != 0) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }

        assertThat(gate.inUse()).as("끝난 뒤 쥐고 있는 허가").isZero();
        assertThat(gate.waiting()).as("끝난 뒤 줄 서 있는 호출").isZero();
        assertThat(maxHolders.get()).as("동시에 허가를 쥔 최대 수").isLessThanOrEqualTo(maxPermits);

        // 허가 수가 정확히 복원됐는지 마지막으로 직접 센다.
        List<Permit> drained = new ArrayList<>();
        for (int i = 0; i < maxPermits; i++) {
            drained.add(gate.acquire().block(Duration.ofSeconds(1)));
        }
        assertThat(drained).doesNotContainNull();
        assertThat(subscribeCollecting(gate)).as("허가가 상한보다 많이 남아 있으면 안 된다").isEmpty();
    }

    private static List<Permit> subscribeCollecting(AsyncPermitGate gate) {
        List<Permit> received = new ArrayList<>();
        gate.acquire().subscribe(received::add);
        return received;
    }
}
