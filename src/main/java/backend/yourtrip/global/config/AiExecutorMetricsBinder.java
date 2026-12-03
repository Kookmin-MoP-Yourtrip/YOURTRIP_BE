package backend.yourtrip.global.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * AI 코스 생성 요청 풀({@code aiRequestExecutor})을 Micrometer에 연결한다.
 *
 * <p>입장 제한이 사라져 "지금 얼마나 몰렸는가"를 말해 주는 지표가 실행기뿐이다. {@code executor.active}·
 * {@code executor.queued}·{@code executor.pool.size}·{@code executor.completed}가
 * {@code name} 태그({@code aiRequestExecutor})로 올라온다. 요청 풀의 거절은 {@code ai.course.saturated}가 센다.
 *
 * <p>외부 호출(LLM·장소 API)은 풀 없이 논블로킹으로 돈다 — LLM은 {@code aiAgentExecutor}가 있던 자리다.
 * LLM 동시성은 {@code ai.llm.permits.in_use}·{@code ai.llm.permits.waiting}, 장소 API는 WebClient 커넥션 풀
 * 지표({@code reactor.netty.connection.provider.*})로 본다.
 */
@Configuration
public class AiExecutorMetricsBinder {

    public AiExecutorMetricsBinder(MeterRegistry registry,
        @Qualifier("aiRequestExecutor") ThreadPoolTaskExecutor aiRequestExecutor) {
        bind(registry, aiRequestExecutor, "aiRequestExecutor");
    }

    private static void bind(MeterRegistry registry, ThreadPoolTaskExecutor executor, String name) {
        ExecutorServiceMetrics.monitor(registry, executor.getThreadPoolExecutor(), name);
    }
}
