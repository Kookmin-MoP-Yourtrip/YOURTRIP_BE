package backend.yourtrip.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * AI 실행기 크기와 다른 설정 사이의 부등식을 고정한다 (#178, 입장 제한 제거 이후).
 *
 * <p>입장 제한이 없어 요청이 몰리면 LLM 호출이 {@code aiAgentExecutor}에 쌓일 수 있다. 그때 안전한 것은 풀이 가득 찼을 때
 * {@code AbortPolicy}로 거절돼 에이전트가 해당 day(또는 Planner)를 폴백으로 처리하는 구조이고, 이 테스트는 그 전제가 되는
 * 값들을 묶는다.
 * <ol>
 *   <li><b>요청 풀은 큐가 없다</b> — 큐가 있으면 풀에 들어가기 전의 대기가 예산 시계 밖에서 생겨 응답 최대 시간이 늘어난다</li>
 *   <li><b>LLM·요청 풀의 거부 정책은 {@code AbortPolicy}</b> — {@code CallerRunsPolicy}면 요청 스레드가 LLM 호출을 직접
 *       돌려 서비스 전체 장애로 번진다(#178)</li>
 * </ol>
 *
 * <p>요청 풀 크기와 Tomcat 워커 수는 묶지 않는다 — 요청은 비동기 디스패치로 워커를 제출 직후 반납하므로(
 * {@code AiCourseAsyncDispatchTest}) 풀이 가득 차도 워커를 쥐지 않는다. 값은 운영과 같은 {@code application.yml}에서 읽는다. 하나만 바꾸면 이 테스트가
 * 깨져 나머지를 함께 보라고 알린다.
 */
class AiExecutorCapacityInvariantTest {

    @Test
    @DisplayName("요청 풀은 설정한 크기만큼 스레드를 갖고 큐가 없으며 넘친 요청을 거부한다")
    void requestExecutorHasNoQueueAndAborts() throws IOException {
        int poolSize = requestPoolSize(binderOf("application.yml"));
        var executor = AsyncConfig.requestExecutorFor(poolSize);
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(poolSize);
            assertThat(executor.getMaxPoolSize()).isEqualTo(poolSize);
            assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity()).isZero();
            assertThat(executor.getThreadPoolExecutor().getRejectedExecutionHandler())
                .isInstanceOf(java.util.concurrent.ThreadPoolExecutor.AbortPolicy.class);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("LLM 실행기는 슬롯 수의 배수 스레드를 갖고 넘친 호출을 거부한다 — CallerRuns 가 아니다")
    void agentExecutorAbortsWhenFull() throws IOException {
        int slots = binderOf("application.yml").bind("llm.max-concurrent-calls", Integer.class).get();
        var executor = AsyncConfig.agentExecutorFor(slots);
        try {
            assertThat(executor.getMaxPoolSize()).isEqualTo(slots * AsyncConfig.THREADS_PER_PERMIT);
            assertThat(executor.getThreadPoolExecutor().getRejectedExecutionHandler())
                .isInstanceOf(java.util.concurrent.ThreadPoolExecutor.AbortPolicy.class);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("비동기 응답 상한은 예산보다 길고 ALB·클라이언트 60초보다 짧다")
    void asyncTimeoutSitsBetweenBudgetAndClient() throws IOException {
        Binder binder = binderOf("application.yml");
        long asyncTimeout = binder.bind("spring.mvc.async.request-timeout", Long.class).get();
        long budget = binder.bind("ai.course.budget-ms", Long.class).get();

        assertThat(asyncTimeout).isGreaterThan(budget).isLessThan(60_000L);
    }

    private static int requestPoolSize(Binder binder) {
        return binder.bind("ai.course.request-pool.size", Integer.class).get();
    }

    private static Binder binderOf(String resource) throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
            .load(resource, new ClassPathResource(resource));
        StandardEnvironment environment = new StandardEnvironment();
        // 시스템 환경변수·프로퍼티는 빼 로컬 셸 값(LLM_MAXCONCURRENTCALLS 등)에 흔들리지 않게 한다
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.forEach(environment.getPropertySources()::addLast);
        return new Binder(ConfigurationPropertySources.get(environment));
    }
}
