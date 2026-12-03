package backend.yourtrip.global.ai.openai;

import backend.yourtrip.global.ai.AiCourseMetrics;
import backend.yourtrip.global.ai.AsyncPermitGate;
import backend.yourtrip.global.ai.AsyncPermitGate.Permit;
import backend.yourtrip.global.ai.LlmCall;
import backend.yourtrip.global.ai.LlmClient;
import backend.yourtrip.global.ai.LlmResponseParser;
import backend.yourtrip.global.ai.LlmRetryExecutor;
import backend.yourtrip.global.ai.config.AiLlmProperties;
import backend.yourtrip.global.ai.exception.LlmException;
import backend.yourtrip.global.ai.exception.LlmResponseException;
import backend.yourtrip.global.ai.exception.LlmTransportException;
import backend.yourtrip.global.ai.exception.LlmTruncatedResponseException;
import backend.yourtrip.global.ai.openai.OpenAiChatTransport.ChatCompletion;
import backend.yourtrip.global.ai.openai.OpenAiChatTransport.ChatRequest;
import backend.yourtrip.global.ai.openai.OpenAiChatTransport.Choice;
import backend.yourtrip.global.ai.openai.OpenAiChatTransport.Message;
import backend.yourtrip.global.ai.openai.OpenAiChatTransport.ResponseFormat;
import backend.yourtrip.global.ai.openai.OpenAiChatTransport.Usage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * {@link LlmClient}의 OpenAI 어댑터 — <b>OpenAI 전선 형식(요청·응답 DTO)을 아는 유일한 프로덕션 파일이다.</b>
 *
 * <p>이 경계를 지키는 것이 설계의 핵심이다. 에이전트(6·9단계)와 파이프라인(7단계)은
 * {@code LlmClient}·{@code LlmCall}만 알고, 여기서 벤더가 바뀌어도 그 위쪽 코드는 한 줄도
 * 바뀌지 않는다. {@code LlmPortIsolationTest}가 이 규칙을 테스트로 강제한다.
 *
 * <p>설계 근거: {@code docs/tasks/ai-course-create/design/LLM-연동.md} "벤더 중립 LLM 추상화"
 *
 * <h2>전송 계층: Spring AI가 아니라 WebClient 직접 호출</h2>
 * HTTP 호출은 {@link OpenAiChatTransport}가 맡는다. 종전에는 Spring AI({@code OpenAiChatModel})를
 * 어댑터 안에서만 쓰는 전송 계층으로 두었으나, 걷어냈다. 이 어댑터가 쓰는 필드는 몇 개뿐인데 라이브러리가
 * 기본값(온도 0.7 등)을 병합하고 재시도·오류 분류를 자체로 들고 있어, 이를 전부 무력화하는 설정이
 * 오히려 코드의 큰 부분이었다. 또 Spring AI의 논블로킹 경로는 스트리밍뿐이라 요청 하나에 응답 하나인
 * 우리 호출에는 맞지 않는다. {@code baseUrl}을 갈아끼울 수 있어 WireMock으로 어댑터를 검증하는
 * 성질은 그대로다.
 *
 * <h2>호출 한 건의 사슬 — 스레드를 쥐지 않는다</h2>
 * 호출은 하나의 Reactor 사슬이고, 기다리는 모든 지점(슬롯 대기·HTTP 응답·백오프)이 스레드가 아니라
 * 타이머와 소켓 이벤트에 걸려 있다. 취소는 사슬을 거슬러 올라가 대기열 항목을 빼고, 소켓을 닫고,
 * 타이머를 해제한다 — 스레드를 인터럽트해서 깨우는 것이 아니다.
 * <pre>
 * generateAsync(call)
 *   └ 슬롯: AsyncPermitGate (llm.max-concurrent-calls) — 호출 전체(재시도·백오프 포함)에 걸쳐 쥔다
 *       └ 의미 계층: 최대 2회 (초회 + 보정 1회)
 *           └ 전송 계층: LlmRetryExecutor 가 429/5xx 를 지수 백오프 + 지터로 재시도
 *               └ HTTP 호출
 *           finish_reason 확인  → 비정상이면 LlmTruncatedResponseException
 *           LlmResponseParser   → 실패면 LlmParseException
 * </pre>
 * 의미 계층을 여기 두는 이유는 <b>재시도하려면 프롬프트를 다시 조립해야 하기 때문</b>이다.
 * 전송 계층만 {@link LlmRetryExecutor}로 떼어낸 것은 백오프 계산을 순수 함수로 테스트하기 위해서다.
 *
 * <p>응답 파싱은 이벤트 루프 스레드에서 그대로 한다 — 작은 JSON 한 건이라 스레드를 옮길 값이 없다.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "llm.provider", havingValue = "openai")
public class OpenAiLlmClient implements LlmClient {

    /** OpenAI가 정상 종료를 알리는 값. 그 외(length·content_filter 등)는 전부 절단으로 다룬다. */
    private static final String FINISH_REASON_STOP = "stop";

    /**
     * 응답 스키마의 이름. OpenAI가 요구하는 필수 필드지만 모델 동작에는 영향을 주지 않는다.
     * agentName을 넣으면 스키마 이름이 곧 어느 에이전트의 것인지를 말해준다.
     */
    private static final String SCHEMA_NAME_PREFIX = "yourtrip_";

    /**
     * 의미 재시도 시 덧붙이는 보정 지시. <b>"다시 해줘"가 아니라 무엇이 틀렸는지를 말한다</b> —
     * 같은 요청을 그대로 되풀이하면 같은 응답이 온다.
     */
    private static final String CORRECTION_INSTRUCTION = """

        [재시도] 직전 응답이 유효한 JSON이 아니었거나 스키마를 위반했다.
        지정된 스키마에 정확히 맞는 JSON만 출력하라. 설명 문장이나 코드블록 표시를 덧붙이지 마라.""";

    /** 응답 스키마 문자열을 트리로 올리는 데만 쓴다. 요청 직렬화는 WebClient 의 코덱이 한다. */
    private static final ObjectMapper SCHEMA_MAPPER = new ObjectMapper();

    /** 보정 재시도에서 쓰는 온도. 일관성을 최대로 올려 형식 오류를 반복하지 않게 한다. */
    private static final double CORRECTION_TEMPERATURE = 0.0;

    private final AiLlmProperties properties;
    private final LlmResponseParser responseParser;
    private final LlmRetryExecutor retryExecutor;
    private final OpenAiChatTransport transport;
    private final AiCourseMetrics metrics;
    private final AsyncPermitGate concurrencyGate;

    /**
     * 생성자가 둘이라 주입 대상을 명시한다. 표시하지 않으면 Spring이 기본 생성자를 찾다가
     * 컨텍스트가 통째로 깨진다.
     */
    @Autowired
    public OpenAiLlmClient(AiLlmProperties properties, LlmResponseParser responseParser,
        LlmRetryExecutor retryExecutor, AiCourseMetrics metrics) {
        this(properties, responseParser, retryExecutor, metrics,
            OpenAiChatTransport.create(properties.openai().baseUrl(), properties.openai().apiKey(),
                properties.timeoutMs()));
    }

    /**
     * 테스트·벤치마크 하네스가 조립한 {@link OpenAiChatTransport}를 직접 넣기 위한 생성자.
     *
     * <p>하네스({@code AiHallucinationBaselineTest})는 Spring 컨텍스트를 띄우지 않는다 —
     * 컨텍스트를 띄우면 DB/Redis가 필요해져 측정의 초점이 흐려지기 때문이다.
     * {@code KakaoConfig.buildKakaoWebClient}가 같은 이유로 만든 선례를 따른다.
     */
    public OpenAiLlmClient(AiLlmProperties properties, LlmResponseParser responseParser,
        LlmRetryExecutor retryExecutor, AiCourseMetrics metrics, OpenAiChatTransport transport) {
        this.properties = properties;
        this.responseParser = responseParser;
        this.retryExecutor = retryExecutor;
        this.metrics = metrics;
        this.transport = transport;
        this.concurrencyGate = new AsyncPermitGate(properties.maxConcurrentCalls());
        // 게이트를 만든 자리에서 계측을 붙인다 — agent 목록과 슬롯 수를 아는 곳이 여기뿐이다.
        metrics.registerLlmPermitSeries(properties.agents().keySet());
        metrics.registerLlmTokenSeries(properties.agents().keySet());
        metrics.registerLlmTruncationSeries(properties.agents().keySet());
        metrics.bindLlmPermitGauges(concurrencyGate);

        // 어느 모델이 살아 있는지를 기동 로그에서 바로 볼 수 있게 한다. 이 어댑터는 조건부 빈이라
        // 기동 성공만으로는 활성 여부가 드러나지 않고, agent별 모델은 설정 파일을 열어야 알 수 있다.
        // API 키는 찍지 않는다.
        log.info("LLM 어댑터 활성화: provider={}, timeoutMs={}, maxConcurrentCalls={}, agents={}",
            properties.provider(), properties.timeoutMs(), properties.maxConcurrentCalls(),
            properties.agents().entrySet().stream()
                .map(entry -> "%s=%s(t=%s)".formatted(
                    entry.getKey(), entry.getValue().model(), entry.getValue().temperature()))
                .toList());
    }

    /**
     * 호출을 <b>동기로</b> 받는다 — 같은 사슬을 {@code block()}으로 기다릴 뿐이다. 벤치마크와 테스트가 쓰고,
     * 요청 경로는 {@link #generateAsync}를 쓴다.
     *
     * <p>기다리는 스레드가 인터럽트되면 {@code block()}이 구독을 취소해 호출이 거기서 멈추고, 그 신호가
     * {@code InterruptedException}을 원인으로 하는 예외로 올라온다. 포트의 계약대로 우리 예외 타입으로
     * 번역하고 인터럽트 표시는 되살린다.
     */
    @Override
    public <T> T generate(LlmCall<T> call) {
        try {
            return invoke(call).block();
        } catch (RuntimeException e) {
            if (!(e instanceof LlmException) && hasCause(e, InterruptedException.class)) {
                Thread.currentThread().interrupt();
                throw new LlmTransportException(call.agentName(), 0, "LLM 호출 대기 중 인터럽트됐다", e);
            }
            throw e;
        }
    }

    /**
     * 호출을 시작하고 결과 future를 돌려준다. <b>이 future를 {@code cancel}하면 호출이 사슬 어디에 있든
     * 그 자리에서 멈춘다</b> — 슬롯 대기열에서 빠지고, 보낸 요청은 소켓이 닫히고, 백오프 타이머는 해제된다
     * (이슈 #176). 이 메서드는 어떤 스레드도 점유하지 않는다.
     *
     * <p>호출자가 취소할 때는 <b>반드시 이 future 그대로</b> 해야 한다. {@code thenApply}·{@code handle}로 파생한
     * future를 취소하면 파생 future만 끝나고 원본(= 호출)은 계속 돈다.
     */
    @Override
    public <T> CompletableFuture<T> generateAsync(LlmCall<T> call) {
        return invoke(call).toFuture();
    }

    /**
     * 호출 한 건의 전체 사슬 — 슬롯을 얻고, 의미 재시도·전송 재시도를 거쳐 결과를 낸다.
     *
     * <p>슬롯은 {@code Mono.usingWhen}으로 쥔다. 완료·오류·취소 어느 경로에서도 반납된다. 슬롯을 호출 전체
     * (재시도와 백오프 포함)에 걸쳐 쥐는 것은 의도다 — 슬롯은 조직 TPM 한도를 나눠 쓰는 예산이므로
     * 백오프 중에 풀어 주면 같은 한도를 기다리던 다른 호출이 그 틈에 들어와 429를 키운다.
     *
     * <p>슬롯 대기 제한은 게이트에 직접 건다({@link AsyncPermitGate#acquire(Duration)}). 중간에
     * {@code timeout()}을 끼우면 만료와 겹쳐 도착한 슬롯이 버려져 새는 경합이 있다. 지표용 {@code doOn*}은
     * 신호를 그대로 통과시키므로 안전하다.
     */
    private <T> Mono<T> invoke(LlmCall<T> call) {
        return Mono.defer(() -> {
            String agentName = call.agentName();
            long waitStartedAt = System.nanoTime();
            AtomicBoolean waitRecorded = new AtomicBoolean();

            Mono<Permit> permit = concurrencyGate.acquire(Duration.ofMillis(properties.timeoutMs()))
                .doOnNext(granted -> recordPermitWait(
                    agentName, AiCourseMetrics.PERMIT_ACQUIRED, waitStartedAt, waitRecorded))
                .doOnError(TimeoutException.class, e -> recordPermitWait(
                    agentName, AiCourseMetrics.PERMIT_TIMEOUT, waitStartedAt, waitRecorded))
                .doOnCancel(() -> recordPermitWait(
                    agentName, AiCourseMetrics.PERMIT_CANCELLED, waitStartedAt, waitRecorded))
                .onErrorMap(TimeoutException.class, e -> new LlmTransportException(agentName, 0,
                    "LLM 동시 호출 슬롯(%d)을 %dms 안에 얻지 못했다"
                        .formatted(properties.maxConcurrentCalls(), properties.timeoutMs()), null));

            return Mono.usingWhen(permit, granted -> callUnderPermit(call),
                granted -> Mono.fromRunnable(granted::release));
        });
    }

    /**
     * 기다린 시간은 결과와 무관하게 {@code ai.llm.permit.wait}로 한 번만 남긴다(이슈 #173) —
     * {@code ai.llm.call}이 이 대기를 빼고 재므로, 여기서 재지 않으면 어디에도 잡히지 않는다.
     * 같은 호출에서 두 번째 기록(예: 슬롯을 받은 뒤 도착한 취소)은 버린다.
     */
    private void recordPermitWait(String agentName, String result, long startedAt,
        AtomicBoolean recorded) {
        if (recorded.compareAndSet(false, true)) {
            metrics.llmPermitWait(agentName, result, System.nanoTime() - startedAt);
        }
    }

    /**
     * 슬롯을 쥔 동안의 호출 — 결말을 {@code ai.llm.call}로 남긴다. 슬롯 대기는 지연에 넣지 않는다 — 그건
     * 모델이 아니라 우리가 건 동시성 상한이 만든 대기이고, 섞으면 "모델이 느려졌다"와 "슬롯이 좁다"를
     * 구분할 수 없다.
     *
     * <p>결말은 사슬의 신호(완료·오류·취소)에서 직접 읽는다. 종전에는 스레드의 인터럽트 표시를 보고
     * 취소를 추정했는데, 이제 취소는 추정할 필요가 없는 신호다.
     */
    private <T> Mono<T> callUnderPermit(LlmCall<T> call) {
        return Mono.defer(() -> {
            long startedAt = System.nanoTime();
            AtomicBoolean recorded = new AtomicBoolean();
            int attempts = Math.max(1, properties.retry().semanticAttempts());
            return generateWithSemanticRetry(call, 1, attempts)
                .doOnNext(result -> recordCall(call, AiCourseMetrics.LLM_OUTCOME_SUCCESS,
                    startedAt, recorded))
                .doOnError(error -> recordCall(call, outcomeOf(error), startedAt, recorded))
                // 호출자가 기다림을 끊고 취소한 호출은 장애가 아니다 — 전송 오류 비율을 부풀리지 않게 따로 센다.
                .doOnCancel(() -> recordCall(call, AiCourseMetrics.LLM_OUTCOME_CANCELLED,
                    startedAt, recorded));
        });
    }

    private void recordCall(LlmCall<?> call, String outcome, long startedAt, AtomicBoolean recorded) {
        if (recorded.compareAndSet(false, true)) {
            metrics.llmCall(call.agentName(), properties.provider(), outcome,
                System.nanoTime() - startedAt);
        }
    }

    private static String outcomeOf(Throwable error) {
        if (error instanceof LlmTruncatedResponseException) {
            // 절단은 따로 센다 — 2-6이 JSON 실패의 진짜 원인으로 지목한 사건이라
            // "스키마 위반"과 뭉치면 그 결론을 다시 확인할 수 없다.
            return AiCourseMetrics.LLM_OUTCOME_TRUNCATED;
        }
        if (error instanceof LlmResponseException) {
            return AiCourseMetrics.LLM_OUTCOME_RESPONSE_ERROR;
        }
        if (error instanceof LlmTransportException) {
            return AiCourseMetrics.LLM_OUTCOME_TRANSPORT_ERROR;
        }
        return AiCourseMetrics.LLM_OUTCOME_ERROR;
    }

    /**
     * 의미 계층 — 200 OK인데 쓸 수 없는 응답이면 보정 지시를 붙여 다시 부른다.
     *
     * <p>기본값은 총 2회(초회 + 보정 1회)다. 3회 이상은 지연 예산만 태운다는 것이 LLM 포트 설계의
     * 판단이며, {@code llm.retry.semantic-attempts}로 조절한다.
     */
    private <T> Mono<T> generateWithSemanticRetry(LlmCall<T> call, int attempt, int attempts) {
        return callOnce(call, attempt > 1).onErrorResume(LlmResponseException.class, e -> {
            if (attempt >= attempts) {
                return Mono.error(e);
            }
            log.warn("LLM 응답이 유효하지 않아 보정 재시도한다({}/{}). agent={}, cause={}",
                attempt, attempts - 1, call.agentName(), e.getMessage());
            return generateWithSemanticRetry(call, attempt + 1, attempts);
        });
    }

    private <T> Mono<T> callOnce(LlmCall<T> call, boolean correcting) {
        // 요청 조립은 구독 시점에 한다 — 재시도로 다시 구독될 때마다 새 요청을 만든다.
        return Mono.defer(() -> callTransport(call.agentName(), buildRequest(call, correcting)))
            .singleOptional()
            .map(response -> interpret(call, response.orElse(null)));
    }

    /** 응답을 판정하고 파싱한다. 본문이 비어 있으면 {@code response}가 {@code null}이다. */
    private <T> T interpret(LlmCall<T> call, ChatCompletion response) {
        // 판정보다 먼저 센다 — 절단·선택지 없음·스키마 위반으로 끝나는 응답도 토큰은 이미 썼다.
        recordTokenUsage(call.agentName(), response);

        Choice choice = requireChoice(call, response);
        String finishReason = choice.finishReason();
        String text = choice.message().content();

        // 파싱보다 먼저 확인한다. 잘린 JSON을 파싱하면 원인이 "스키마 위반"으로 오분류되고,
        // 그게 정확히 Gemini baseline에서 파싱 실패율의 원인을 몇 달 놓친 경위다.
        if (!isNormalFinish(finishReason)) {
            throw truncated(call.agentName(), finishReason, text);
        }

        return responseParser.parse(call.agentName(), text, call.responseType());
    }

    /**
     * 응답의 {@code usage}를 지표로 남긴다 (이슈 #174).
     *
     * <p><b>응답에 {@code usage}가 실려 왔을 때만 센다.</b> 없는 것을 0으로 채워 기록하면 "모른다"가
     * "0 토큰"이 되어 호출당 평균이 내려간다. 추론·캐시 토큰은 세부 블록이 있을 때만 값이 있고, 없으면
     * {@code null}로 넘겨 그 계열은 건너뛴다.
     */
    private void recordTokenUsage(String agentName, ChatCompletion response) {
        if (response == null || response.usage() == null) {
            return;
        }
        Usage usage = response.usage();
        Integer reasoning = usage.completionTokensDetails() == null
            ? null : usage.completionTokensDetails().reasoningTokens();
        Integer cached = usage.promptTokensDetails() == null
            ? null : usage.promptTokensDetails().cachedTokens();
        metrics.llmTokens(agentName, usage.promptTokens(), usage.completionTokens(),
            reasoning, cached);
    }

    /**
     * agent별 설정을 <b>호출마다</b> 요청으로 조립한다. 설정을 한 번만 박아둘 수 없는 이유는
     * model·temperature·응답 스키마가 에이전트마다 다르기 때문이다.
     */
    private <T> ChatRequest buildRequest(LlmCall<T> call, boolean correcting) {
        AiLlmProperties.Agent agent = properties.agent(call.agentName());

        List<Message> messages = new ArrayList<>();
        if (call.systemInstruction() != null && !call.systemInstruction().isBlank()) {
            messages.add(new Message("system", call.systemInstruction()));
        }
        messages.add(new Message("user",
            correcting ? call.userPrompt() + CORRECTION_INSTRUCTION : call.userPrompt()));

        // 온도를 지원하지 않는 모델이 있다 — gpt-5 계열은 커스텀 값을 400으로 거부한다.
        // 설정이 비어 있으면 필드를 아예 싣지 않는다(null 은 직렬화에서 빠진다). 보정 재시도에서도
        // 마찬가지다: "일관성을 위해 0으로 내린다"는 것도 값을 보내는 행위라 똑같이 거부된다.
        Double temperature = agent.temperature() == null
            ? null : correcting ? CORRECTION_TEMPERATURE : agent.temperature();

        // 추론 강도. 낮추지 않으면 max-output-tokens 를 추론이 다 먹고 본문이 0바이트로 오는 일이
        // 실제로 발생한다.
        String reasoningEffort = agent.reasoningEffort() == null || agent.reasoningEffort().isBlank()
            ? null : agent.reasoningEffort();

        return new ChatRequest(
            agent.model(),
            messages,
            // max_tokens 가 아니라 max_completion_tokens 다 — 추론 계열 모델은 추론 토큰이
            // 출력에 포함되므로 이쪽이 실제 상한을 가리킨다.
            agent.maxOutputTokens(),
            temperature,
            reasoningEffort,
            buildResponseFormat(call),
            false);
    }

    /**
     * 스키마를 <b>프롬프트가 아니라 API 필드로</b> 보낸다 — 이것이 파싱 실패를 디코딩 레벨에서
     * 막는 지점이고, 0단계에서 WireMock으로 실제 전송 위치를 확인한 근거이기도 하다.
     *
     * <p>{@code responseJsonSchema}가 없으면 스키마 없는 JSON 모드로 떨어진다. 2-6 baseline
     * 재측정이 "구조화 출력을 켜지 않은 OpenAI" 측정점을 필요로 하기 때문이다.
     */
    private <T> ResponseFormat buildResponseFormat(LlmCall<T> call) {
        if (!call.hasJsonSchema()) {
            return ResponseFormat.jsonObject();
        }
        return ResponseFormat.jsonSchema(
            SCHEMA_NAME_PREFIX + call.agentName().replace('-', '_'),
            parseSchema(call));
    }

    /** 스키마 문자열을 JSON 트리로 올린다 — 문자열 그대로 실으면 따옴표로 감싸여 객체가 아니게 된다. */
    private <T> JsonNode parseSchema(LlmCall<T> call) {
        try {
            return SCHEMA_MAPPER.readTree(call.responseJsonSchema());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(
                "응답 스키마가 유효한 JSON이 아니다: agent=" + call.agentName(), e);
        }
    }

    /**
     * 전송 계층 호출 — 재시도를 걸고, <b>어떤 실패가 나오든 우리 예외 타입으로 번역해서</b> 내보낸다.
     *
     * <p>번역을 여기서 마무리하는 이유는 포트의 계약 때문이다. 여기서 벤더 예외가 하나라도 새면
     * 위쪽 파이프라인이 그걸 잡으려고 어댑터 타입을 import하게 되고, 그 순간 포트가
     * 무의미해진다.
     */
    private Mono<ChatCompletion> callTransport(String agentName, ChatRequest request) {
        return retryExecutor.retrying(agentName, transport.exchange(request), OpenAiLlmClient::isRetriable)
            .onErrorMap(e -> !(e instanceof LlmTransportException),
                e -> new LlmTransportException(agentName, 1,
                    "LLM 호출이 재시도 대상이 아닌 오류로 실패했다: " + e.getMessage(), e));
    }

    /**
     * 재시도 대상 판정 — <b>벤더 오류 모양을 아는 유일한 지점</b>이라 어댑터에 있다.
     *
     * <p><b>HTTP 상태 코드로 분류한다.</b> {@link OpenAiHttpException}이 상태를 필드로 들고 있어
     * 429(rate limit)·408·5xx만 재시도 대상으로 판정한다. 종전 Spring AI의 기본 분류는 4xx 전체를
     * "재시도 무의미"로 묶어 <b>429를 정확히 반대로 분류</b>했고(WireMock 테스트가
     * {@code NonTransientAiException: 429 -}를 관측), 메시지 문자열에서 "429"를 찾는 방식은 벤더가
     * 문구를 바꾸면 조용히 깨지므로 택하지 않았다.
     *
     * <p><b>취소는 이 판정에 오지 않는다</b>(이슈 #176). 종전에는 스레드가 인터럽트되면 그 신호가 예외로
     * 번역돼 재시도 판정에 올라왔고(RestClient에서는 {@code IOException ← InterruptedException}이라
     * 재시도 대상으로 오판해 <b>취소가 "전송 재시도 N회 소진"으로 보고</b>됐다) 그래서 인터럽트부터 걸러야 했다.
     * 지금은 취소가 오류 신호가 아니라 구독 취소로 사슬을 거슬러 올라가므로, 재시도 판정까지 도달하지 않고
     * 다음 요청도 나가지 않는다.
     */
    private static boolean isRetriable(RuntimeException e) {
        for (Throwable current = e; current != null && current != current.getCause();
            current = current.getCause()) {
            if (current instanceof OpenAiHttpException http) {
                return http.isRetriable();
            }
            // 연결 실패·읽기 타임아웃은 상대 상태와 무관하게 다시 시도할 가치가 있다.
            // reactor-netty 의 응답 타임아웃(ReadTimeoutException)은 IOException 이 아니라 Netty 의
            // TimeoutException 이고, WebClient 는 전송 중 I/O 오류를 WebClientRequestException 으로 감싼다.
            if (current instanceof java.io.IOException
                || current instanceof io.netty.handler.timeout.TimeoutException
                || current instanceof org.springframework.web.reactive.function.client.WebClientRequestException) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCause(Throwable e, Class<? extends Throwable> type) {
        for (Throwable current = e; current != null; current =
            current.getCause() == current ? null : current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
        }
        return false;
    }

    private <T> Choice requireChoice(LlmCall<T> call, ChatCompletion response) {
        Choice choice = response == null || response.choices() == null || response.choices().isEmpty()
            ? null : response.choices().get(0);
        if (choice == null || choice.message() == null) {
            throw truncated(call.agentName(), AiCourseMetrics.TRUNCATION_NO_CHOICE, "");
        }
        return choice;
    }

    /**
     * 절단 예외를 만들면서 응답 단위로 센다 (이슈 #182). 던지기 전에 세는 이유는 의미 재시도가 이
     * 예외를 삼키면 호출 결말({@code ai.llm.call})에는 흔적이 남지 않기 때문이다.
     */
    private LlmTruncatedResponseException truncated(String agentName, String finishReason,
        String text) {
        metrics.llmTruncated(agentName, finishReason);
        return new LlmTruncatedResponseException(agentName, finishReason, text);
    }

    private static boolean isNormalFinish(String finishReason) {
        // 스텁이나 일부 게이트웨이가 finish_reason 을 아예 안 주는 경우가 있다. 값이 없는 것을
        // 절단으로 단정하면 정상 응답을 버리게 되므로, 명시적으로 다른 값일 때만 절단으로 본다.
        return finishReason == null
            || finishReason.isBlank()
            || FINISH_REASON_STOP.equalsIgnoreCase(finishReason);
    }
}
