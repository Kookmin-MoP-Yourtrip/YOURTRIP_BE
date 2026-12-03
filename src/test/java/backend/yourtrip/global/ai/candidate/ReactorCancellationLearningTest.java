package backend.yourtrip.global.ai.candidate;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/**
 * 학습 테스트 — 후보 공급·그라운딩의 마감 취소가 기대는 Reactor 동작을 못 박는다.
 *
 * <p>단계는 {@code Mono.toFuture()}로 호출을 시작하고 마감 뒤 미완료 future 를 {@code cancel}한다.
 * 그 취소가 <b>원천 구독까지 내려가는가</b>, 그리고 <b>어떤 future 에 걸어야 내려가는가</b>는 라이브러리
 * 동작이라 코드만 봐서는 보장되지 않는다. Reactor 를 올렸을 때 이 성질이 바뀌면 여기서 먼저 깨진다.
 */
@DisplayName("Reactor 취소 전파 — 학습 테스트")
class ReactorCancellationLearningTest {

    @Test
    @DisplayName("toFuture() 원본을 cancel 하면 원천 구독이 취소된다")
    void cancellingToFutureCancelsSource() {
        AtomicBoolean sourceCancelled = new AtomicBoolean();
        CompletableFuture<String> future =
            Mono.<String>never().doOnCancel(() -> sourceCancelled.set(true)).toFuture();

        future.cancel(true);

        assertThat(sourceCancelled).isTrue();
    }

    @Test
    @DisplayName("Mono.delay 대기 중에 취소하면 뒤에 이어진 호출은 시작되지 않는다")
    void cancellingDuringDelaySkipsCall() throws Exception {
        AtomicBoolean callStarted = new AtomicBoolean();
        AtomicBoolean delayCancelled = new AtomicBoolean();
        CompletableFuture<String> future = Mono.delay(Duration.ofMillis(200))
            .doOnCancel(() -> delayCancelled.set(true))
            .then(Mono.fromCallable(() -> {
                callStarted.set(true);
                return "sent";
            }))
            .toFuture();

        future.cancel(true);
        Thread.sleep(400);

        assertThat(delayCancelled).isTrue();
        assertThat(callStarted).as("제한기 대기 중 취소된 네이버 호출은 나가지 않는다").isFalse();
    }

    /**
     * 단계가 파생 future({@code thenApply} 결과)가 아니라 {@code toFuture()} 원본에 cancel 을 거는 이유.
     * 파생 쪽을 취소하면 그 future 만 취소 상태가 되고 원천 호출은 끝까지 돈다.
     */
    @Test
    @DisplayName("thenApply 로 만든 파생 future 를 cancel 해도 원천은 취소되지 않는다")
    void cancellingDerivedFutureDoesNotReachSource() {
        AtomicBoolean sourceCancelled = new AtomicBoolean();
        CompletableFuture<String> origin =
            Mono.<String>never().doOnCancel(() -> sourceCancelled.set(true)).toFuture();
        CompletableFuture<Integer> derived = origin.thenApply(String::length);

        derived.cancel(true);

        assertThat(derived).isCancelled();
        assertThat(sourceCancelled).isFalse();
        assertThat(origin).isNotDone();
        origin.cancel(true);
    }
}
