package backend.yourtrip.global.ai.openai;

/**
 * HTTP 오류 응답을 상태 코드가 살아 있는 예외로 올린다.
 *
 * <p>상태 코드를 메시지 문자열에만 남기면 재시도 판정이 문자열 파싱이 될 수밖에 없다
 * (Spring AI 기본 핸들러가 그랬다 — {@code "429 - ..."}). 상태를 필드로 들고 있으면 "재시도할 가치가
 * 있는가"를 타입으로 묻는다. 패키지 안에서만 쓰인다.
 */
final class OpenAiHttpException extends RuntimeException {

    private final int status;

    OpenAiHttpException(int status, String body) {
        super("OpenAI가 %d를 반환했다: %s".formatted(status, body));
        this.status = status;
    }

    int status() {
        return status;
    }

    /**
     * 429(rate limit) · 408(요청 타임아웃) · 5xx만 재시도한다.
     *
     * <p>400(스키마 오류)·401(키 오류)·404는 같은 요청을 다시 보내도 같은 답이 온다 —
     * 백오프를 태우면 오류를 늦게 볼 뿐이다.
     */
    boolean isRetriable() {
        return status == 429 || status == 408 || status >= 500;
    }
}
