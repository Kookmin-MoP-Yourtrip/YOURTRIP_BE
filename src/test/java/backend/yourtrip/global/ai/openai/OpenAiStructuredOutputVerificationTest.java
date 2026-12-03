package backend.yourtrip.global.ai.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import backend.yourtrip.global.ai.openai.OpenAiChatTransport.ChatCompletion;
import backend.yourtrip.global.ai.openai.OpenAiChatTransport.ChatRequest;
import backend.yourtrip.global.ai.openai.OpenAiChatTransport.Message;
import backend.yourtrip.global.ai.openai.OpenAiChatTransport.ResponseFormat;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * ROADMAP.md 0단계(0-3b)의 <b>실제 OpenAI 호출</b> 검증 — 선택한 모델이 strict json_schema를 지키는가.
 *
 * <p>멀티 에이전트 파이프라인 설계(docs/tasks/ai-course-create/design/LLM-연동.md)는
 * "JSON 스키마를 프롬프트 텍스트가 아니라 디코딩 레벨에서 강제한다"는 전제 위에 서 있다. 그 전제가
 * 성립해야 파싱 실패율이 near-zero가 되고 "의미 재시도"를 1회로 제한할 수 있다.
 *
 * <p>이 클래스는 종전의 {@code SpringAiStructuredOutputVerificationTest}를 이어받았다. 종전 클래스의
 * 0-3a(스키마가 프롬프트가 아니라 {@code response_format} API 필드로 실려 나가는가)는 WireMock으로
 * 본문을 가로채 확인했는데, 전송 계층을 WebClient 직접 호출로 바꾸면서 그 확인은
 * {@code OpenAiWireFormatTest}가 요청 본문 전체를 고정하는 것으로 대체됐다. 여기에는 <b>돈과 쿼터를 쓰는
 * 실호출 검증</b>만 남겼고, 키가 있어야 하므로 {@code @Tag("benchmark")}로 일반 빌드에서 제외한다
 * ({@code ./gradlew benchmarkTest --tests '*OpenAiStructuredOutput*' --rerun}).
 *
 * <p>Spring 컨텍스트를 띄우지 않는다. spring-dotenv도 동작하지 않아 레포 루트 {@code .env}를 직접 읽는다
 * ({@code AiHallucinationBaselineTest}와 같은 방식).
 */
@DisplayName("OpenAI 구조화 출력 실호출 검증 (ROADMAP 0-3b)")
class OpenAiStructuredOutputVerificationTest {

    /**
     * Planner 응답 스키마의 축소판. {@code additionalProperties: false}와 {@code required} 전체 명시는
     * OpenAI strict 모드의 요구사항이라 그대로 지킨다 — 빠뜨리면 400이 떨어져 엉뚱한 이유로 실패한다.
     */
    private static final String PLANNER_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "title":   { "type": "string" },
            "concept": { "type": "string" }
          },
          "required": ["title", "concept"],
          "additionalProperties": false
        }
        """;

    private static final String OPENAI_BASE_URL = "https://api.openai.com";
    private static final int TIMEOUT_MS = 60_000;

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /**
     * 0단계에서 확정한 에이전트별 모델. Planner·Curator는 {@code gpt-5.6-luna},
     * PlaceProfile은 {@code gpt-5-nano}를 쓴다. <b>둘 중 하나라도 strict json_schema를 지원하지
     * 않으면 그게 모델 선택의 하한선이 되므로</b> 두 모델을 모두 검증한다.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"gpt-5.6-luna", "gpt-5-nano"})
    @Tag("benchmark")
    @DisplayName("실제 OpenAI 호출에서 선택한 모델이 strict json_schema를 지원한다")
    void realApiHonorsStrictJsonSchema(String model) throws Exception {
        OpenAiChatTransport transport = transport(requireApiKey());

        ChatCompletion response = transport.complete(
            request(model, PLANNER_SCHEMA, "경주 3일 여행 코스의 컨셉과 제목을 정해줘"));

        String content = response.choices().get(0).message().content();
        System.out.println("[0-3b] model=" + model + " content=" + content);

        // 스키마 준수 여부를 파싱으로 확인한다. strict 가 실제로 걸렸다면 파싱이 실패할 수 없다.
        JsonNode parsed = OBJECT_MAPPER.readTree(content);
        assertThat(parsed.hasNonNull("title")).as("스키마의 required 필드 title").isTrue();
        assertThat(parsed.hasNonNull("concept")).as("스키마의 required 필드 concept").isTrue();
        assertThat(parsed.properties())
            .as("additionalProperties:false 이므로 스키마 밖 필드가 없어야 한다")
            .hasSize(2);
    }

    /**
     * <b>최상위가 배열인 스키마를 OpenAI가 받아주는지 확인한다.</b>
     *
     * <p>이걸 재는 이유는 CuratorAgent의 응답이 정확히 그 모양이기 때문이다 — 파이프라인 전체 구조의
     * 예시는 {@code { "day": 1, "slots": [...] }}지만, 슬롯 배열을 루트로 두고 싶은 유혹이 있고
     * 그렇게 설계했다가 6단계에서 400을 맞으면 스키마와 파싱 코드를 되돌려야 한다.
     *
     * <p>거부되는 것이 정상이며, 그 경우 <b>배열을 객체로 감싸는 것이 선택이 아니라 제약</b>이 된다.
     * 만약 이 테스트가 실패한다면(= 배열이 통과한다면) 제약이 풀린 것이므로 설계의 스키마 제약
     * 서술을 완화하면 된다. 어느 쪽이든 6단계 착수 전에 알아야 하는 사실이다.
     */
    @Test
    @Tag("benchmark")
    @DisplayName("최상위가 배열인 스키마는 거부된다 — Curator 응답을 객체로 감싸야 하는 근거")
    void rejectsTopLevelArraySchema() throws Exception {
        OpenAiChatTransport transport = transport(requireApiKey());

        String rootArraySchema = """
            {
              "type": "array",
              "items": {
                "type": "object",
                "properties": { "placeName": { "type": "string" } },
                "required": ["placeName"],
                "additionalProperties": false
              }
            }
            """;

        assertThatThrownBy(() -> transport.complete(
            request("gpt-5-nano", rootArraySchema, "경주 관광지 3곳을 알려줘")))
            .as("최상위 배열 스키마는 OpenAI가 거부해야 한다")
            .satisfies(thrown -> System.out.println(
                "[0-3b] 최상위 배열 스키마 응답: " + thrown.getMessage()));
    }

    // ── 헬퍼 ──────────────────────────────────────────────────────────────────

    private static OpenAiChatTransport transport(String apiKey) {
        return OpenAiChatTransport.create(OPENAI_BASE_URL, apiKey, TIMEOUT_MS);
    }

    private static ChatRequest request(String model, String jsonSchema, String prompt)
        throws IOException {
        return new ChatRequest(model, List.of(new Message("user", prompt)),
            null, null, null,
            ResponseFormat.jsonSchema("planner_output", OBJECT_MAPPER.readTree(jsonSchema)),
            false);
    }

    private static String requireApiKey() throws IOException {
        String apiKey = resolveEnv("OPENAI_API_KEY");
        assumeTrue(apiKey != null && !apiKey.isBlank(),
            "이 검증은 실제 OPENAI_API_KEY 가 필요하다 (.env 또는 환경변수)");
        return apiKey;
    }

    /** Spring 컨텍스트가 없어 spring-dotenv 가 동작하지 않으므로 실제 환경변수 → .env 순으로 찾는다. */
    private static String resolveEnv(String key) throws IOException {
        String fromSystem = System.getenv(key);
        if (fromSystem != null && !fromSystem.isBlank()) {
            return fromSystem;
        }
        Path dotEnv = Path.of(".env");
        if (!Files.exists(dotEnv)) {
            return null;
        }
        for (String line : Files.readAllLines(dotEnv, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq > 0 && trimmed.substring(0, eq).trim().equals(key)) {
                return trimmed.substring(eq + 1).trim();
            }
        }
        return null;
    }
}
