package backend.yourtrip.global.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * AI 코스 생성의 두 실행기(요청·LLM 호출)를 Micrometer에 연결한다.
 *
 * <p>입장 제한이 사라져 "지금 얼마나 몰렸는가"를 말해 주는 지표가 실행기뿐이다. {@code executor.active}·
 * {@code executor.queued}·{@code executor.pool.size}·{@code executor.completed}가
 * {@code name} 태그({@code aiRequestExecutor}·{@code aiAgentExecutor})별로 올라온다.
 * 요청 풀의 거절은 {@code ai.course.saturated}가 세고, LLM 풀의 거절은 해당 day·Planner의 폴백
 * (Curator 칸의 {@code ai.curation.slot{result=fallback}})으로 드러난다.
 *
 * <p>장소 API 호출은 풀 없이 논블로킹으로 돈다. 그쪽의 동시성은 WebClient 커넥션 풀 지표
 * ({@code reactor.netty.connection.provider.*})로 본다.
 */
@Configuration
public class AiExecutorMetricsBinder {

    public AiExecutorMetricsBinder(MeterRegistry registry,
        @Qualifier("aiRequestExecutor") ThreadPoolTaskExecutor aiRequestExecutor,
        @Qualifier("aiAgentExecutor") ThreadPoolTaskExecutor aiAgentExecutor) {
        bind(registry, aiRequestExecutor, "aiRequestExecutor");
        bind(registry, aiAgentExecutor, "aiAgentExecutor");
    }

    private static void bind(MeterRegistry registry, ThreadPoolTaskExecutor executor, String name) {
        ExecutorServiceMetrics.monitor(registry, executor.getThreadPoolExecutor(), name);
    }
}
