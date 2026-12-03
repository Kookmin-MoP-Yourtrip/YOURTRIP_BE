package backend.yourtrip.global.config;

import backend.yourtrip.global.ai.config.AiLlmProperties;
import backend.yourtrip.global.ai.config.AiRequestPoolProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 애플리케이션의 전용 스레드풀을 한곳에 모아 둔다.
 *
 * <p>풀을 나누는 기준은 "무엇을 하는 작업인가"가 아니라 <b>포화됐을 때 무엇을 지켜야 하는가</b>다.
 * 서로 다른 성격의 작업이 한 풀을 쓰면 한쪽의 지연이 다른 쪽의 슬롯을 잠식한다(벌크헤드).
 *
 * <ul>
 *   <li>{@code courseImageCleanupExecutor} — 커밋 이후의 S3 정리 후처리</li>
 *   <li>{@code aiRequestExecutor} — AI 코스 생성 요청 전체. Tomcat 워커를 AI 대기에서 뗀다</li>
 *   <li>{@code aiAgentExecutor} — AI 코스 생성의 LLM 호출 (ROADMAP 5-1)</li>
 *   <li>{@code placeGroundingExecutor} — AI 코스 생성의 장소 API 호출 (ROADMAP 5-1)</li>
 *   <li>{@code mailExecutor} — 인증 메일 SMTP 발송. Tomcat 워커를 SMTP 대기에서 뗀다 (#221)</li>
 * </ul>
 */
@Configuration
@EnableAsync
public class AsyncConfig {

    /**
     * 코스 삭제 시 자식 이미지가 많아도 API 응답 시간이 늘어나지 않도록, S3 정리처럼 외부 I/O가
     * 섞인 후처리를 요청 스레드에서 분리하기 위한 전용 스레드풀. DB 삭제(cascade)는 자식 row 수가
     * 적어(코스 1건당 최대 수백 건 수준) 이 규모에서는 동기로 유지해도 무방하지만, 이미지마다
     * 개별 네트워크 호출이 필요한 S3 삭제는 이미지 개수에 비례해 응답이 늘어질 수 있어 분리한다.
     */
    @Bean(name = "courseImageCleanupExecutor")
    public ThreadPoolTaskExecutor courseImageCleanupExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        // S3 삭제는 네트워크 I/O 대기가 대부분이라 CPU 코어 수보다 넉넉하게 잡아도 이득이 있다.
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(200);
        // 큐가 가득 차면 호출 스레드가 직접 실행 — 응답 자체를 막지는 않되(이미 커밋 이후 시점),
        // 무한정 쌓이는 것보다 자연스럽게 degrade하는 편이 안전하다.
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setThreadNamePrefix("course-image-cleanup-");
        executor.initialize();
        return executor;
    }

    /**
     * AI 코스 생성 <b>요청 전체</b>를 쥐는 풀. 요청이 LLM·장소 API를 기다리는 동안 Tomcat 워커를 쥐지 않게 한다.
     *
     * <p><b>입장 제한이 아니라 자원 보호 안전망이다.</b> 예전에는 LLM 작업 자리로 요청을 미리 거절했지만(#192, #200),
     * 지금은 몰린 요청을 받아들여 LLM 슬롯 대기와 폴백으로 흡수한다. 이 풀은 처리 중인 요청이 쌓일 때 스레드가
     * 무한히 늘지 않게 하는 상한이고, 평소에는 닿지 않는 크기로 둔다. 처리량은 LLM 슬롯이 정한다.
     *
     * <p>스레드 수는 {@code ai.course.request-pool.size}이고 <b>큐는 없다</b>(core = max, 큐 0). 큐가 있으면 풀에 들어가기 전의
     * 대기가 예산 시계 밖에서 생겨 응답 최대 시간이 늘어난다. 넘친 요청은 {@code AbortPolicy}로 즉시 거절돼
     * {@code AiRequestDispatcher}가 429로 바꾼다. {@code CallerRunsPolicy}면 넘친 요청을 Tomcat 워커가 직접 돌려
     * 이 풀의 목적이 사라진다.
     *
     * <p>종료 시 진행 중인 요청을 예산({@code ai.course.budget-ms} 35초)만큼 기다린다.
     */
    @Bean(name = "aiRequestExecutor")
    public ThreadPoolTaskExecutor aiRequestExecutor(AiRequestPoolProperties poolProperties) {
        return requestExecutorFor(poolProperties.size());
    }

    public static ThreadPoolTaskExecutor requestExecutorFor(int size) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(size);
        executor.setMaxPoolSize(size);
        executor.setQueueCapacity(0);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setThreadNamePrefix("ai-request-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(40);
        executor.initialize();
        return executor;
    }

    /**
     * AI 코스 생성의 <b>LLM 호출 전용</b> 풀 (Planner 1회 + Curator day별).
     *
     * <p>장소 API와 벌크헤드로 나누는 이유: LLM은 3~10초짜리 <b>소수</b>, 장소 API는 0.15~0.3초짜리
     * <b>다수</b>다. 최적 풀 크기가 다르고 포화 시 대응도 달라야 하는데, 한 풀을 공유하면 장소 API가
     * 느려질 때 그 대기가 LLM 슬롯을 잠식한다.
     *
     * <p>동시 호출의 실질 상한은 이 풀이 아니라 {@code llm.max-concurrent-calls} 세마포어가 정한다
     * (OpenAI RPM/TPM 티어 보호). 풀은 그보다 넉넉해야 대기가 큐가 아니라 <b>세마포어 앞</b>에 선다.
     * 세마포어 대기는 {@code llm.timeout-ms}에서 끊기고 {@code ai.llm.permit.wait}·{@code waiting}에
     * 잡히지만, 큐 대기는 상한도 지표도 없이 마감 뒤에도 차례가 오면 호출을 끝까지 실행한다.
     *
     * <p><b>크기를 슬롯 수에서 유도한다(#177).</b> 예전에는 core 4 / max 8 고정이었는데,
     * {@code ThreadPoolExecutor}는 큐 50칸이 다 차야 core 를 넘겨 스레드를 늘리므로 max 8 은 쓰이지
     * 않았다. 슬롯을 4로 올리자 스레드 수와 같아져 세마포어는 할 일이 없어지고 줄이 큐로 옮겨갔다
     * (STEP-4 실측: 동시 5명에서 슬롯 대기 0, 큐 최대 11). 두 값을 따로 두면 슬롯만 바꾸고 풀을 잊는
     * 일이 또 생기므로 손잡이를 슬롯 하나로 묶었다.
     *
     * <p>근거: {@code docs/tasks/llm-performance/steps/STEP-4-1-executor-sizing.md}
     */
    @Bean(name = "aiAgentExecutor")
    public ThreadPoolTaskExecutor aiAgentExecutor(AiLlmProperties llmProperties) {
        return agentExecutorFor(llmProperties.maxConcurrentCalls());
    }

    /**
     * 슬롯 하나 뒤에서 대기 상한 안에 차례가 오는 작업 수(호출 중 1 + 대기).
     *
     * <p>Curator 호출은 슬롯을 약 9초 쥔다(STEP-4 p50 8.7초). 대기 상한 20초 동안 슬롯 하나가 약
     * 2.3번 비므로 슬롯당 3.3개가 "쓸모 있게 기다릴 수 있는" 한계이고, 그 위의 스레드는 세마포어
     * 앞에서 20초를 채우고 포기할 뿐이다. 3.3을 올려 4로 둔다. 정밀할 필요는 없다 — 많으면 스레드
     * 몇 개를 더 쓸 뿐이지만, 적으면 줄이 다시 큐로 넘어간다.
     */
    static final int THREADS_PER_PERMIT = 4;

    /**
     * {@code aiAgentExecutor}의 실제 구성. 스프링 컨텍스트 없이 운영과 같은 풀이 필요한 벤치마크
     * 하네스가 슬롯 수만 넘겨 쓴다.
     */
    public static ThreadPoolTaskExecutor agentExecutorFor(int maxConcurrentCalls) {
        int threads = maxConcurrentCalls * THREADS_PER_PERMIT;
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        // core = max — ThreadPoolExecutor 는 큐가 다 차야 core 를 넘기므로 max 를 따로 두는 것은 의미가 없다.
        executor.setCorePoolSize(threads);
        executor.setMaxPoolSize(threads);
        executor.setQueueCapacity(50);
        // AbortPolicy(기본값) — 넘친 호출은 거절돼 에이전트가 그 day(또는 Planner)를 폴백으로 처리한다.
        // CallerRunsPolicy 면 요청 스레드가 LLM 호출을 직접 돌려, 예산 시계를 보며 기다리는 스레드가
        // 호출에 묶여 마감 판정도 취소도 못 하게 된다.
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setThreadNamePrefix("ai-agent-");
        executor.initialize();
        return executor;
    }

    /**
     * 인증 메일 <b>SMTP 발송 전용</b> 풀 (#221). 요청 스레드는 제출만 하고 바로 응답한다.
     *
     * <p><b>왜 필요한가.</b> 개선 전에는 Tomcat 워커가 SMTP 응답을 기다렸다. SMTP가 5초씩 느려진 상태에서 분당
     * 144통이 들어오자 워커 32개가 전부 SMTP·커넥션 대기로 묶여 메일과 무관한 API까지 멈췄다.
     * 근거: {@code docs/tasks/mail-async/measurement.md}
     *
     * <ul>
     *   <li><b>스레드 4 (core = max)</b> — 정상 발송이 1초 안팎이면 초당 4통이라 가입 트래픽보다 한참 크다. core와 max를
     *       나누지 않는다: {@code ThreadPoolExecutor}는 큐가 다 차야 core를 넘기므로 max가 사실상 쓰이지 않는다(#177)</li>
     *   <li><b>큐 50</b> — 줄 선 메일의 최대 대기가 정상 약 12초(50 × 1초 ÷ 4), SMTP 5초 지연에도 약 62초로 인증번호
     *       유효시간 5분 안에 든다. 무한 큐면 SMTP 장애가 소리 없이 쌓이기만 한다</li>
     *   <li><b>{@code AbortPolicy}</b> (기본값) — 넘치면 {@code MailService}가 503으로 돌려보낸다. {@code CallerRunsPolicy}면
     *       넘친 메일을 Tomcat 워커가 직접 보내 이 풀의 목적이 사라진다</li>
     *   <li><b>종료 시 30초까지 큐를 비운다</b> — 배포 중 접수된 메일의 유실을 막는다. 웹 요청 정리(기본 30초)와 합쳐도
     *       운영 systemd의 종료 한도(기본 90초) 안이다. 그 안에 못 끝낸 메일은 유실된다(설계 README 2-2절 ⓐ)</li>
     * </ul>
     */
    @Bean(name = "mailExecutor")
    public ThreadPoolTaskExecutor mailExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(MAIL_THREADS);
        executor.setMaxPoolSize(MAIL_THREADS);
        executor.setQueueCapacity(MAIL_QUEUE_CAPACITY);
        executor.setThreadNamePrefix("mail-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }

    static final int MAIL_THREADS = 4;
    static final int MAIL_QUEUE_CAPACITY = 50;

    /**
     * AI 코스 생성의 <b>장소 API 호출 전용</b> 풀 — 카카오·네이버·TourAPI가 <b>공유</b>한다.
     *
     * <p>provider별로 나누지 않는 이유: 셋 다 짧은 I/O이고 파이프라인에서 단계별로 순차 실행돼
     * 동시에 경합하지 않는다(후보 공급 → 그라운딩). 나누면 유휴 스레드만 늘어난다.
     *
     * <p><b>{@code CallerRunsPolicy}를 쓰는 판단 근거.</b> 이 레포에는 caller-runs가 응답 경로에서
     * 역효과였던 실측 선례가 있다 — 과거 {@code cloudFrontSigningExecutor}가 요청 스레드까지 서명
     * <b>CPU</b>를 떠안으면서 커넥션 점유가 오히려 악화됐다. 여기서 가져올 교훈은 정책 이름이 아니라
     * 판단 기준이다: caller-runs가 이득인지 손해인지는 그 작업이 CPU냐 I/O냐로 갈린다. 장소 API는
     * I/O라 "거부보다 느린 성공"이 낫다. 다만 요청 스레드가 I/O를 직접 수행하면 사실상 순차 실행으로
     * 퇴화하므로, "무한정 느린 성공"이 되는 것은 파이프라인 하드 데드라인이 막는다(ROADMAP 5-5).
     *
     * <p><b>큐 대기와 caller-runs를 잰다.</b> #229에서 후보 공급이 예산 안에 끝나지 못한 원인이 이 풀의
     * 포화인지 가르지 못했다. 그래서 정책은 그대로 두고 시간만 재는 래퍼를 씌운다
     * ({@link PlaceTaskInstrumentation}).
     */
    @Bean(name = "placeGroundingExecutor")
    public ThreadPoolTaskExecutor placeGroundingExecutor(MeterRegistry meterRegistry) {
        PlaceTaskInstrumentation instrumentation = new PlaceTaskInstrumentation(meterRegistry);
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        // 요청 하나가 장소 API 호출 수십 건으로 fan-out된다(후보 공급 ~30 + 검증 ~15). 입장 제한이 없어
        // 동시 요청이 늘 수 있으므로 core = max 로 16 을 처음부터 둔다 — ThreadPoolExecutor 는 큐 200 이 다
        // 차야 core 를 넘기므로 core 8 / max 16 은 max 가 사실상 쓰이지 않았다(#177 과 같은 함정).
        executor.setCorePoolSize(16);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(200);
        executor.setTaskDecorator(instrumentation.decorator());
        executor.setRejectedExecutionHandler(instrumentation.callerRunsPolicy());
        executor.setThreadNamePrefix("place-grounding-");
        executor.initialize();
        return executor;
    }
}
