package backend.yourtrip.global.config;

import backend.yourtrip.global.ai.config.AiRequestPoolProperties;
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
 *   <li>{@code mailExecutor} — 인증 메일 SMTP 발송. Tomcat 워커를 SMTP 대기에서 뗀다 (#221)</li>
 * </ul>
 *
 * <p><b>외부 호출(장소 API·LLM)에는 풀이 없다.</b> 예전에는 호출 하나에 스레드 하나를 붙여 돌렸다 —
 * 장소 API는 {@code placeGroundingExecutor}(16스레드)가 네이버 제한기 대기까지 그 스레드 안에서 자서
 * #229 부하테스트에서 16스레드가 전부 대기에 묶였고, LLM은 {@code aiAgentExecutor}(슬롯 × 4)가 슬롯 대기와
 * HTTP 응답 대기를 스레드로 버텼다. 지금은 WebClient 의 {@code Mono}를 그대로 써서 대기는 타이머가, 응답
 * 대기는 Netty 이벤트 루프가 맡는다. LLM의 동시 호출 상한({@code llm.max-concurrent-calls})은 풀 크기가 아니라
 * 스레드 없는 게이트({@code AsyncPermitGate})가 정한다
 * (docs/tasks/ai-course-redesign/bottleneck-diagnosis.md, docs/tasks/ai-async-llm-calls/README.md).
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
}
