package backend.yourtrip.global.ai.openai;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import backend.yourtrip.global.ai.AiCourseMetrics;
import backend.yourtrip.global.ai.LlmCall;
import backend.yourtrip.global.ai.LlmResponseParser;
import backend.yourtrip.global.ai.LlmRetryExecutor;
import backend.yourtrip.global.ai.config.AiLlmProperties;
import backend.yourtrip.global.ai.config.AiLlmProperties.Agent;
import backend.yourtrip.global.ai.config.AiLlmProperties.OpenAi;
import backend.yourtrip.global.ai.config.AiLlmProperties.Retry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * OpenAI로 나가는 <b>요청의 전선 형식(wire format)</b>을 통째로 고정한다.
 *
 * <p>{@link OpenAiLlmClientTest}는 필드 몇 개(model·temperature·response_format.type 등)를 개별로
 * 확인한다. 이 테스트는 한 걸음 더 나가 <b>요청 본문 전체와 헤더</b>를 기대값과 비교한다. 전송 계층을
 * 바꾸는 작업(Spring AI → WebClient 직접 호출)이 "동작 동일"이라는 주장을 하려면, 서버가 받는 바이트가
 * 같다는 근거가 필요하기 때문이다. 기대값은 <b>교체 전 구현이 실제로 보낸 본문을 그대로 옮긴 것</b>이고,
 * 교체 후에도 같은 테스트가 통과해야 한다.
 *
 * <p>본문 비교는 JSON 트리 동등성이라 필드 순서는 보지 않는다. 값이 없는 필드(null)가 실려 나가는지
 * 여부는 비교에 포함된다 — OpenAI는 gpt-5 계열에 커스텀 temperature를 400으로 거부하므로, "안 보내는
 * 필드"가 실제로 안 나가는지가 동작의 일부다.
 */
@DisplayName("OpenAI 요청 전선 형식 — 전송 계층 교체 전후 동일성")
class OpenAiWireFormatTest {

    private static final String COMPLETIONS_PATH = "/v1/chat/completions";
    private static final String API_KEY = "test-api-key";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String SCHEMA = """
        {
          "type": "object",
          "properties": { "title": { "type": "string" } },
          "required": ["title"],
          "additionalProperties": false
        }
        """;

    record Plan(String title) {}

    private WireMockServer wireMock;

    @BeforeEach
    void startStubServer() {
        wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wireMock.start();
    }

    @AfterEach
    void stopStubServer() {
        if (wireMock != null) {
            wireMock.stop();
        }
    }

    @Test
    @DisplayName("스키마·system 메시지·temperature·추론 강도가 모두 있는 요청")
    void fullRequest() throws Exception {
        stubSuccess();
        AiLlmProperties properties = properties(new Agent("gpt-5.6-luna", 0.7, 2048, "low"));

        client(properties).generate(
            new LlmCall<>("planner", "너는 여행 플래너다", "경주 3일 코스의 제목을 정해줘", Plan.class, SCHEMA));

        // 교체 전 구현(Spring AI)이 실제로 보낸 본문이다. stream:false 가 명시적으로 실리는 점,
        // 메시지에 role·content 외의 필드가 없는 점까지가 "동작"이다.
        assertThat(lastRequestBody()).isEqualTo(OBJECT_MAPPER.readTree("""
            {
              "model": "gpt-5.6-luna",
              "messages": [
                { "role": "system", "content": "너는 여행 플래너다" },
                { "role": "user", "content": "경주 3일 코스의 제목을 정해줘" }
              ],
              "max_completion_tokens": 2048,
              "temperature": 0.7,
              "reasoning_effort": "low",
              "stream": false,
              "response_format": {
                "type": "json_schema",
                "json_schema": {
                  "name": "yourtrip_planner",
                  "strict": true,
                  "schema": {
                    "type": "object",
                    "properties": { "title": { "type": "string" } },
                    "required": ["title"],
                    "additionalProperties": false
                  }
                }
              }
            }
            """));
    }

    @Test
    @DisplayName("스키마·system 메시지·temperature·추론 강도가 모두 없는 최소 요청")
    void minimalRequest() throws Exception {
        stubSuccess();
        AiLlmProperties properties = properties(new Agent("gpt-5-nano", null, 1024, null));

        client(properties).generate(
            new LlmCall<>("planner", null, "경주 3일 코스의 제목을 정해줘", Plan.class, null));

        // temperature·reasoning_effort 는 필드 자체가 없어야 한다(null 로 실려도 안 된다).
        assertThat(lastRequestBody()).isEqualTo(OBJECT_MAPPER.readTree("""
            {
              "model": "gpt-5-nano",
              "messages": [
                { "role": "user", "content": "경주 3일 코스의 제목을 정해줘" }
              ],
              "max_completion_tokens": 1024,
              "stream": false,
              "response_format": { "type": "json_object" }
            }
            """));
    }

    @Test
    @DisplayName("의미 재시도 요청은 보정 지시가 붙고 temperature 가 0으로 내려간다")
    void correctionRequest() throws Exception {
        wireMock.stubFor(post(urlPathEqualTo(COMPLETIONS_PATH))
            .inScenario("broken").whenScenarioStateIs("Started")
            .willReturn(okJson(completion("이건 JSON이 아니다")))
            .willSetStateTo("corrected"));
        wireMock.stubFor(post(urlPathEqualTo(COMPLETIONS_PATH))
            .inScenario("broken").whenScenarioStateIs("corrected")
            .willReturn(okJson(completion("{\\\"title\\\":\\\"고쳐짐\\\"}"))));
        AiLlmProperties properties = properties(new Agent("gpt-5.6-luna", 0.7, 2048, null));

        client(properties).generate(
            new LlmCall<>("planner", null, "경주 3일 코스의 제목을 정해줘", Plan.class, SCHEMA));

        // 보정 지시는 user 프롬프트 뒤에 줄바꿈 하나로 이어 붙는다. 텍스트 블록 안의 \\n 은 JSON 이스케이프다.
        assertThat(lastRequestBody()).isEqualTo(OBJECT_MAPPER.readTree("""
            {
              "model": "gpt-5.6-luna",
              "messages": [
                {
                  "role": "user",
                  "content": "경주 3일 코스의 제목을 정해줘\\n[재시도] 직전 응답이 유효한 JSON이 아니었거나 스키마를 위반했다.\\n지정된 스키마에 정확히 맞는 JSON만 출력하라. 설명 문장이나 코드블록 표시를 덧붙이지 마라."
                }
              ],
              "max_completion_tokens": 2048,
              "temperature": 0.0,
              "stream": false,
              "response_format": {
                "type": "json_schema",
                "json_schema": {
                  "name": "yourtrip_planner",
                  "strict": true,
                  "schema": {
                    "type": "object",
                    "properties": { "title": { "type": "string" } },
                    "required": ["title"],
                    "additionalProperties": false
                  }
                }
              }
            }
            """));
    }

    @Test
    @DisplayName("인증·콘텐츠 타입 헤더가 같은 형태로 나간다")
    void headers() {
        stubSuccess();

        client(properties(new Agent("gpt-5.6-luna", 0.7, 2048, null))).generate(
            new LlmCall<>("planner", null, "경주 3일 코스의 제목을 정해줘", Plan.class, SCHEMA));

        LoggedRequest request = lastRequest();
        assertThat(request.getHeader("Authorization")).isEqualTo("Bearer " + API_KEY);
        assertThat(request.getHeader("Content-Type")).startsWith("application/json");
    }

    // ── 헬퍼 ──────────────────────────────────────────────────────────────────

    private OpenAiLlmClient client(AiLlmProperties properties) {
        return new OpenAiLlmClient(
            properties,
            new LlmResponseParser(new ObjectMapper()),
            new LlmRetryExecutor(properties),
            new AiCourseMetrics(new SimpleMeterRegistry()),
            OpenAiLlmClient.buildChatModel(wireMock.baseUrl(), API_KEY, properties.timeoutMs()));
    }

    private static AiLlmProperties properties(Agent agent) {
        return new AiLlmProperties("openai", 5_000, 2, new Retry(3, 2, 0.01, 0.02, 0.0),
            Map.of("planner", agent), new OpenAi(API_KEY, "http://localhost"));
    }

    private void stubSuccess() {
        wireMock.stubFor(post(urlPathEqualTo(COMPLETIONS_PATH))
            .willReturn(okJson(completion("{\\\"title\\\":\\\"경주 야경 코스\\\"}"))));
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder okJson(String body) {
        return aResponse().withStatus(200)
            .withHeader("Content-Type", "application/json")
            .withBody(body);
    }

    /** @param escapedContent JSON 문자열 안에 들어갈 형태로 이스케이프된 응답 본문 */
    private static String completion(String escapedContent) {
        return """
            {
              "id": "chatcmpl-test",
              "object": "chat.completion",
              "created": 1700000000,
              "model": "gpt-5.6-luna",
              "choices": [
                {
                  "index": 0,
                  "message": { "role": "assistant", "content": "%s" },
                  "finish_reason": "stop"
                }
              ],
              "usage": { "prompt_tokens": 10, "completion_tokens": 20, "total_tokens": 30 }
            }
            """.formatted(escapedContent);
    }

    private LoggedRequest lastRequest() {
        List<LoggedRequest> requests =
            wireMock.findAll(postRequestedFor(urlPathEqualTo(COMPLETIONS_PATH)));
        assertThat(requests).isNotEmpty();
        return requests.get(requests.size() - 1);
    }

    private JsonNode lastRequestBody() throws Exception {
        return OBJECT_MAPPER.readTree(lastRequest().getBodyAsString());
    }
}
