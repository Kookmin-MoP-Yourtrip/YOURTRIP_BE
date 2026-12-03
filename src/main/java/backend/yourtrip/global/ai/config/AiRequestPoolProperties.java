package backend.yourtrip.global.ai.config;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * AI 코스 생성 요청 풀의 크기와 포화 시 안내 (입장 제한을 대체한다).
 *
 * <p>이 값은 <b>입장 제어가 아니라 자원 보호 안전망</b>이다. 평소에는 닿지 않도록 넉넉히 두고,
 * 처리 중인 요청이 풀 크기만큼 쌓였을 때만 풀이 가득 차 429로 돌려보낸다(후속 단계 정체 여부와는 별개다). 몰림 자체는 LLM 슬롯 대기와
 * 예산, 그 뒤의 폴백(기본 플랜·결정론적 채움)이 흡수한다.
 *
 * @param size              동시에 처리하는 AI 코스 생성 요청 수 = 풀 스레드 수. 큐는 없다 — 대기열은 거절 경로가
 *                          아니라 요청 수명을 예산 밖으로 늘리는 경로이기 때문이다
 * @param retryAfterSeconds 포화 응답의 {@code Retry-After}. 클라이언트에게 주는 재시도 간격의 힌트다
 */
@Validated
@ConfigurationProperties(prefix = "ai.course.request-pool")
public record AiRequestPoolProperties(

    @Positive
    int size,

    @Positive
    int retryAfterSeconds
) {}
