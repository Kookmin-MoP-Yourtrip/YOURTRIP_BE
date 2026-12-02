package backend.yourtrip.global.ai;

import backend.yourtrip.global.ai.config.AiRequestPoolProperties;
import backend.yourtrip.global.exception.RetryLaterException;
import backend.yourtrip.global.exception.errorCode.AiCourseErrorCode;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * AI 코스 생성 요청을 전용 풀에 넘긴다. 풀이 가득 찼을 때만 429로 거절한다.
 *
 * <h2>입장 제한이 아니다</h2>
 * 예전의 {@code AiCourseAdmission}은 LLM 작업 자리를 세어 슬롯 공급을 넘는 요청을 미리 거절했다.
 * 지금은 그 판정이 없다 — 동시 요청이 몰려도 받아들이고, 슬롯이 모자란 만큼 LLM 호출이 대기·타임아웃을
 * 겪다 기존 폴백(기본 플랜, 결정론적 채움)으로 응답한다. 거절은 요청 풀이 포화됐을 때의 안전망 하나뿐이다.
 *
 * <h2>큐가 없는 이유</h2>
 * 풀 앞에 큐를 두면 요청이 풀에 들어가기 전에 기다려 {@code CourseDeadline}이 시작되기 전의 대기가
 * 생긴다. 응답 최대 시간이 "대기 + 예산"이 되고 그 시간 동안 요청이 쌓인다. 큐가 없으면 넘친 요청은
 * 그 자리에서 거절돼 그런 대기가 존재하지 않는다 — 그래서 데드라인을 풀 제출 시점으로 앞당길 필요도 없다.
 */
@Component
public class AiRequestDispatcher {

    private final Executor aiRequestExecutor;
    private final int retryAfterSeconds;
    private final AiCourseMetrics metrics;

    public AiRequestDispatcher(@Qualifier("aiRequestExecutor") Executor aiRequestExecutor,
        AiRequestPoolProperties properties, AiCourseMetrics metrics) {
        this.aiRequestExecutor = aiRequestExecutor;
        this.retryAfterSeconds = properties.retryAfterSeconds();
        this.metrics = metrics;
    }

    /**
     * {@code work}를 요청 풀에서 실행한다. 호출한 스레드(Tomcat 워커)는 제출만 하고 돌아온다.
     *
     * @throws RetryLaterException {@code AI_COURSE_BUSY}(429). 풀이 가득 차 {@code work}는 실행되지 않았다
     */
    public <T> CompletableFuture<T> dispatch(Supplier<T> work) {
        try {
            return CompletableFuture.supplyAsync(work, aiRequestExecutor);
        } catch (RejectedExecutionException e) {
            metrics.saturated();
            throw new RetryLaterException(AiCourseErrorCode.AI_COURSE_BUSY, retryAfterSeconds);
        }
    }
}
