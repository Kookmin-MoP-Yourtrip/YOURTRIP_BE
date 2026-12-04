package backend.yourtrip.global.benchmark;

import static org.assertj.core.api.Assertions.assertThat;

import backend.yourtrip.domain.uploadcourse.entity.enums.KeywordType;
import backend.yourtrip.global.ai.AiCourseMetrics;
import backend.yourtrip.global.ai.LlmResponseParser;
import backend.yourtrip.global.ai.LlmRetryExecutor;
import backend.yourtrip.global.ai.agent.CuratorAgent;
import backend.yourtrip.global.ai.agent.PlannerAgent;
import backend.yourtrip.global.ai.candidate.AreaGeocoder;
import backend.yourtrip.global.ai.candidate.CandidateRetrievalStage;
import backend.yourtrip.global.ai.candidate.NaverLocalSeedSource;
import backend.yourtrip.global.ai.candidate.TourApiSource;
import backend.yourtrip.global.ai.config.AiCourseProperties;
import backend.yourtrip.global.ai.config.AiLlmProperties;
import backend.yourtrip.global.ai.grounding.GroundingStage;
import backend.yourtrip.global.ai.openai.OpenAiChatTransport;
import backend.yourtrip.global.ai.openai.OpenAiLlmClient;
import backend.yourtrip.global.ai.pipeline.AiCourseDraft;
import backend.yourtrip.global.ai.pipeline.AiCoursePipeline;
import backend.yourtrip.global.ai.pipeline.CourseBrief;
import backend.yourtrip.global.ai.prompt.PromptLoader;
import backend.yourtrip.global.ai.route.RouteOptimizer;
import backend.yourtrip.global.kakao.KakaoLocalClient;
import backend.yourtrip.global.kakao.config.KakaoConfig;
import backend.yourtrip.global.naver.NaverLocalClient;
import backend.yourtrip.global.naver.NaverRateLimiter;
import backend.yourtrip.global.naver.config.NaverConfig;
import backend.yourtrip.global.tour.TourApiClient;
import backend.yourtrip.global.tour.config.TourApiConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * 외부 API 스텁({@code scripts/loadtest/stub-external-apis.py})이 <b>운영과 같은 클라이언트·파이프라인을
 * 끝까지 통과시키는지</b> 확인한다. 스텁의 응답 형식이 앱 DTO·검증기와 어긋나면 부하테스트가 "LLM 응답을 못 받아
 * 전부 폴백"하는 다른 부하를 재게 되는데, 그걸 회차를 돌린 뒤에야 알게 되지 않도록 먼저 잡는다.
 *
 * <p>스텁 서버가 떠 있을 때만 돈다 — {@code STUB_URL=http://127.0.0.1:18080 ./gradlew benchmarkTest
 * --tests '*StubExternalApisSmokeTest*'}. 외부 호출은 전혀 나가지 않는다(TourAPI 는 닫힌 포트로 보내 fail-open).
 */
@Tag("benchmark")
@EnabledIfEnvironmentVariable(named = "STUB_URL", matches = "http://.+")
class StubExternalApisSmokeTest {

    @Test
    void 스텁만으로_파이프라인이_장소가_있는_코스를_끝까지_만든다() {
        String stub = System.getenv("STUB_URL");
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AiCourseMetrics metrics = new AiCourseMetrics(registry);

        AiLlmProperties properties = new AiLlmProperties("openai", 20_000, 5,
            new AiLlmProperties.Retry(3, 2, 0.5, 4.0, 0.3),
            Map.of(
                PlannerAgent.AGENT_NAME, new AiLlmProperties.Agent("gpt-5.6-luna", null, 2048, null),
                CuratorAgent.AGENT_NAME, new AiLlmProperties.Agent("gpt-5.6-luna", null, 2048, "low")),
            new AiLlmProperties.OpenAi("stub-key", stub));
        OpenAiLlmClient llmClient = new OpenAiLlmClient(properties,
            new LlmResponseParser(new ObjectMapper()), new LlmRetryExecutor(properties), metrics,
            OpenAiChatTransport.create(stub, "stub-key", properties.timeoutMs()));

        PromptLoader promptLoader = new PromptLoader();
        KakaoLocalClient kakao = new KakaoLocalClient(KakaoConfig.buildKakaoWebClient(stub, "stub-key"));
        NaverLocalClient naver = new NaverLocalClient(
            NaverConfig.buildNaverWebClient(stub, "stub-id", "stub-secret"),
            new NaverRateLimiter(25, 15, 2_000), registry);
        TourApiClient tour = new TourApiClient(
            TourApiConfig.buildTourApiWebClient("http://127.0.0.1:9"), "stub-key");

        AiCoursePipeline pipeline = new AiCoursePipeline(
            new PlannerAgent(llmClient, promptLoader),
            new CandidateRetrievalStage(new AreaGeocoder(kakao),
                new NaverLocalSeedSource(naver, metrics), new TourApiSource(tour), metrics),
            new CuratorAgent(llmClient, promptLoader, metrics),
            new GroundingStage(kakao, metrics),
            new RouteOptimizer(),
            metrics,
            new AiCourseProperties(35_000));

        AiCourseDraft draft = pipeline.generate(
            CourseBrief.of("경주", 3, List.of(KeywordType.values()[0])));

        System.out.println("STUB-SMOKE 제목=" + draft.title() + " day=" + draft.days().size());
        draft.days().forEach(day -> System.out.println("STUB-SMOKE day " + day.day() + " 장소 "
            + day.places().size() + "개 "
            + day.places().stream().map(p -> p.place().name() + "(" + p.place().source() + ")").toList()));
        System.out.println("STUB-SMOKE 칸 채움 "
            + registry.find("ai.curation.slot").counters().stream()
            .map(c -> c.getId().getTag("result") + "=" + (long) c.count()).toList());

        assertThat(draft.days()).hasSize(3);
        assertThat(draft.days()).allSatisfy(day -> assertThat(day.places()).isNotEmpty());
        // 후보 폴백만으로도 장소는 채워진다. Curator 응답이 전부 거부되는(스텁 형식이 DTO·검증기와 어긋난) 상태를
        // 잡으려면 Curator 가 실제로 칸을 채웠는지도 봐야 한다.
        double curatorFilled = registry.find("ai.curation.slot").tag("result", "curator").counters().stream()
            .mapToDouble(c -> c.count()).sum();
        assertThat(curatorFilled).as("Curator 가 채운 칸 수").isGreaterThan(0);
    }
}
