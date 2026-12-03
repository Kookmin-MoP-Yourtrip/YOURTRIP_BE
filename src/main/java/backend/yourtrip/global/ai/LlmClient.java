package backend.yourtrip.global.ai;

import java.util.concurrent.CompletableFuture;

/**
 * LLM 호출의 벤더 중립 포트.
 *
 * <p><b>이 인터페이스와 {@link LlmCall}에는 벤더 SDK 타입이 한 개도 등장하지 않는다.</b> 그것이
 * 이 포트의 존재 이유다. 벤더는 OpenAI로 확정됐으므로 "향후 교체 대비"는 이미 소진된 근거이고,
 * 남은 근거는 <b>테스트 가능성</b> 하나다 — 기존 {@code com.google.genai.Client}는
 * {@code public final class}라 Mockito로 묶을 수 없어 LLM 호출부의 단위 테스트가 원천적으로
 * 불가능했다. 3~7단계에서 만들 에이전트들이 이 포트에만 의존하면 그 제약을 물려받지 않는다.
 *
 * <p>구현체는 {@code backend.yourtrip.global.ai.openai.OpenAiLlmClient} 하나이며, OpenAI 전선 형식
 * (요청·응답 DTO와 WebClient 전송)은 그 어댑터 패키지 안에만 갇힌다.
 *
 * <p>설계 근거: {@code docs/tasks/ai-course-create/design/LLM-연동.md} "벤더 중립 LLM 추상화"
 *
 * <h2>던지는 예외</h2>
 * 전부 비검사 예외이며, {@code backend.yourtrip.global.ai.exception} 패키지의 계층이
 * <b>재시도 2계층 구조를 타입으로 표현</b>한다.
 * <ul>
 *   <li>{@code LlmTransportException} — 429/5xx/타임아웃. 어댑터가 지수 백오프로 재시도한 뒤
 *       그래도 실패했을 때 나온다(= 호출자가 다시 시도해봐야 소용없다)</li>
 *   <li>{@code LlmResponseException} — 200 OK인데 쓸 수 없는 응답(절단/파싱 실패). 어댑터가
 *       보정 지시를 붙여 1회 재시도한 뒤에도 실패했을 때 나온다</li>
 * </ul>
 */
public interface LlmClient {

    /**
     * LLM을 동기 호출하고 응답을 {@code call.responseType()}으로 역직렬화해 돌려준다.
     *
     * <p>전송 재시도와 의미 재시도는 구현체가 내부적으로 수행한다 — 이 메서드가 예외를 던졌다면
     * 재시도가 이미 소진된 상태다.
     */
    <T> T generate(LlmCall<T> call);

    /**
     * 호출을 시작하고 결과 future를 돌려준다. <b>어떤 스레드도 점유하지 않는다</b> — 슬롯 대기·응답 대기·백오프가
     * 모두 스레드 없이 일어나므로, 호출 수와 스레드 수가 무관하다.
     *
     * <p>돌려준 future를 {@code cancel}하면 호출이 그 시점에 있는 자리에서 멈춘다(슬롯 대기열에서 빠지고, 보낸
     * 요청은 연결이 닫히고, 백오프 타이머는 해제된다). 취소는 <b>반환된 future 그대로</b> 해야 한다 —
     * {@code thenApply} 같은 파생 future를 취소하면 호출은 계속 돈다.
     *
     * <p>실패는 예외를 던지는 대신 <b>실패한 future</b>로 돌려준다. 예외 계층은 {@link #generate}와 같다.
     */
    <T> CompletableFuture<T> generateAsync(LlmCall<T> call);
}
