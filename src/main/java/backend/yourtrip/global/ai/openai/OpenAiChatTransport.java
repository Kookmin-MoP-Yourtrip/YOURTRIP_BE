package backend.yourtrip.global.ai.openai;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import io.netty.channel.ChannelOption;
import java.time.Duration;
import java.util.List;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/**
 * OpenAI chat completions 엔드포인트로 나가는 <b>전송 계층</b> — {@code WebClient} 직접 호출.
 *
 * <p>종전에는 Spring AI의 {@code OpenAiChatModel}이 이 자리를 맡았다. 걷어낸 이유는 세 가지다.
 * <ol>
 *   <li><b>블로킹 경로뿐이었다.</b> {@code chatModel.call}은 {@code RestClient}를 타서 응답을 기다리는
 *       동안 스레드를 쥔다. Spring AI가 논블로킹으로 내주는 것은 스트리밍({@code Flux})뿐인데, 응답을
 *       한 번에 받는 우리 호출에는 청크 조립·idle 타임아웃 등 얻는 것 없이 복잡도만 는다.</li>
 *   <li><b>우리가 쓰는 필드는 몇 개 안 된다.</b> model·messages·출력 상한·온도·추론 강도·응답 형식과,
 *       응답의 본문·종료 사유·토큰 사용량뿐이다. 그만큼의 DTO를 직접 갖는 편이 라이브러리가 병합하는
 *       기본값(예: {@code temperature 0.7})과 싸우는 것보다 단순하다.</li>
 *   <li><b>재시도·오류 분류를 이미 직접 소유하고 있었다.</b> Spring AI의 재시도와 오류 핸들러를 모두
 *       무력화해서 쓰고 있었으므로, 남는 것은 요청 직렬화와 HTTP 호출뿐이었다.</li>
 * </ol>
 *
 * <p>이 클래스는 <b>재시도하지 않는다</b>. 429/5xx 재시도는 {@code LlmRetryExecutor}가 한 곳에서만 한다.
 * HTTP 오류 응답은 상태 코드가 살아 있는 {@link OpenAiHttpException}으로 올린다.
 *
 * <p>설정(타임아웃·커넥션 풀)은 카카오·네이버 클라이언트와 같은 방식으로 한 곳({@link #create})에서
 * 조립한다. 벤치마크 하네스가 컨텍스트 없이 같은 전송을 쓰려면 조립이 한 곳이어야 프로덕션과 설정이
 * 갈라지지 않는다.
 */
public final class OpenAiChatTransport {

    static final String COMPLETIONS_PATH = "/v1/chat/completions";

    /**
     * 커넥션 풀 크기. <b>동시 호출 상한이 아니다</b> — 그 상한은 {@code llm.max-concurrent-calls} 슬롯이
     * 정한다(조직 TPM 한도를 나눠 쓰는 예산이라 정책이 따로 있다). 풀은 슬롯보다 넉넉해서 평소에
     * 닿지 않는 자원 한도이고, 그래야 풀이 슬롯 정책을 몰래 대신하지 않는다.
     */
    private static final int MAX_CONNECTIONS = 50;

    /** 상대가 조용히 끊은 커넥션을 재사용해 실패하는 것을 막는다. */
    private static final Duration MAX_IDLE_TIME = Duration.ofSeconds(30);
    private static final Duration MAX_LIFE_TIME = Duration.ofMinutes(5);

    private final WebClient webClient;

    private OpenAiChatTransport(WebClient webClient) {
        this.webClient = webClient;
    }

    /**
     * 프로덕션과 동일한 설정으로 전송을 조립한다.
     *
     * @param timeoutMs 연결 수립 제한이자 <b>응답 읽기 공백</b> 제한. 비스트리밍이라 사실상
     *                  "첫 바이트까지"로 동작한다({@code llm.timeout-ms})
     */
    public static OpenAiChatTransport create(String baseUrl, String apiKey, int timeoutMs) {
        Duration timeout = Duration.ofMillis(timeoutMs);

        // reactor-netty 를 쓴다. 상태 코드 기반 자동 재시도가 없어 재시도 정책이 llm.retry 한 곳에만
        // 존재하고(Apache HttpClient 5 는 429·503 을 자체로 한 번 더 시도해 llm.retry.attempts: 3 이 실제
        // 요청 6건으로 관측됐다), 이 레포의 다른 외부 호출(Kakao·Naver·TourAPI)과 HTTP 스택이 하나로 모인다.
        ConnectionProvider connectionProvider = ConnectionProvider.builder("openai")
            .maxConnections(MAX_CONNECTIONS)
            .pendingAcquireTimeout(timeout)
            .maxIdleTime(MAX_IDLE_TIME)
            .maxLifeTime(MAX_LIFE_TIME)
            // 다른 외부 호출과 같은 이름 규칙으로 활성·대기 커넥션 수를 내보낸다
            // (reactor.netty.connection.provider.*{name=openai}).
            .metrics(true)
            .build();

        HttpClient httpClient = HttpClient.create(connectionProvider)
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, timeoutMs)
            .responseTimeout(timeout);

        WebClient client = WebClient.builder()
            .baseUrl(baseUrl)
            .defaultHeader("Authorization", "Bearer " + (apiKey == null ? "" : apiKey))
            .clientConnector(new ReactorClientHttpConnector(httpClient))
            .build();
        return new OpenAiChatTransport(client);
    }

    /**
     * 요청을 보내고 응답이 올 때까지 <b>스레드를 쥐고 기다린다</b>.
     *
     * <p>호출 스레드가 인터럽트되면 {@code block()}이 구독을 취소하고 {@code InterruptedException}을 원인으로
     * 하는 예외를 던진다. 취소는 이 경로로 요청까지 내려간다.
     *
     * @return 본문이 비어 있으면 {@code null}
     * @throws OpenAiHttpException 4xx/5xx 응답
     */
    ChatCompletion complete(ChatRequest request) {
        return exchange(request).block();
    }

    Mono<ChatCompletion> exchange(ChatRequest request) {
        return webClient.post()
            .uri(COMPLETIONS_PATH)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON)
            .bodyValue(request)
            .retrieve()
            .onStatus(HttpStatusCode::isError, response -> response.bodyToMono(String.class)
                .defaultIfEmpty("")
                .map(body -> new OpenAiHttpException(response.statusCode().value(),
                    "POST %s -> %s".formatted(COMPLETIONS_PATH, body))))
            .bodyToMono(ChatCompletion.class);
    }

    // ── 요청 DTO ──────────────────────────────────────────────────────────────
    // 필드 이름은 OpenAI 전선 형식 그대로다. 값이 null 인 필드는 싣지 않는다 — gpt-5 계열은 커스텀
    // temperature 를 400 으로 거부하므로 "안 보내는 것"이 실제로 안 나가야 한다.

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ChatRequest(
        String model,
        List<Message> messages,
        @JsonProperty("max_completion_tokens") Integer maxCompletionTokens,
        Double temperature,
        @JsonProperty("reasoning_effort") String reasoningEffort,
        @JsonProperty("response_format") ResponseFormat responseFormat,
        boolean stream
    ) {}

    record Message(String role, String content) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ResponseFormat(
        String type,
        @JsonProperty("json_schema") JsonSchema jsonSchema
    ) {

        static ResponseFormat jsonObject() {
            return new ResponseFormat("json_object", null);
        }

        static ResponseFormat jsonSchema(String name, JsonNode schema) {
            return new ResponseFormat("json_schema", new JsonSchema(name, schema, true));
        }
    }

    record JsonSchema(String name, JsonNode schema, boolean strict) {}

    // ── 응답 DTO ──────────────────────────────────────────────────────────────
    // 읽는 필드만 선언하고 나머지(id·created·system_fingerprint 등)는 무시한다.

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ChatCompletion(List<Choice> choices, Usage usage) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Choice(ResponseMessage message, @JsonProperty("finish_reason") String finishReason) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ResponseMessage(String content) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Usage(
        @JsonProperty("prompt_tokens") Integer promptTokens,
        @JsonProperty("completion_tokens") Integer completionTokens,
        @JsonProperty("completion_tokens_details") CompletionTokensDetails completionTokensDetails,
        @JsonProperty("prompt_tokens_details") PromptTokensDetails promptTokensDetails
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record CompletionTokensDetails(@JsonProperty("reasoning_tokens") Integer reasoningTokens) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PromptTokensDetails(@JsonProperty("cached_tokens") Integer cachedTokens) {}
}
