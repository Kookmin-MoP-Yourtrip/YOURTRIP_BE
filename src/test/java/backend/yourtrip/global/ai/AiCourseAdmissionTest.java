package backend.yourtrip.global.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import backend.yourtrip.domain.mycourse.dto.request.AICourseCreateRequest;
import backend.yourtrip.global.ai.config.AiAdmissionProperties;
import backend.yourtrip.global.exception.RetryLaterException;
import backend.yourtrip.global.exception.errorCode.AiCourseErrorCode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 입장 게이트의 계약 (#192, 작업 자리 단위는 #200) — 요청마다 자리 {@code 1 + 일수}개를 떼고, 모자라면 작업을
 * 실행하지 않고 거절하며, 자리는 그 자리를 묶은 LLM 작업이 끝날 때(묶이지 않은 몫은 요청이 끝날 때) 돌아간다.
 *
 * <p>동시성을 스레드로 재현하지 않는다. "자리를 쥔 채 다음 요청이 온다"는 <b>작업 안에서 다시 입장을 시도</b>해
 * 만들고, "기다림을 끊은 뒤에도 도는 LLM 호출"은 <b>직접 완료시키는 {@link CompletableFuture}</b>로 만든다.
 * 결과가 스케줄링에 좌우되지 않아 매번 같다.
 */
class AiCourseAdmissionTest {

    private static final int RETRY_AFTER_SECONDS = 5;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    /** 요청 수 상한이 넉넉한 게이트 — 작업 자리 계약만 볼 때 쓴다. */
    private AiCourseAdmission admissionOf(int maxWorkUnits) {
        return admissionOf(maxWorkUnits, 100);
    }

    private AiCourseAdmission admissionOf(int maxWorkUnits, int maxRequests) {
        return new AiCourseAdmission(
            new AiAdmissionProperties(maxWorkUnits, maxRequests, RETRY_AFTER_SECONDS),
            new AiCourseMetrics(registry));
    }

    @Test
    @DisplayName("요청 하나는 Planner 1 + day 마다 Curator 1 만큼의 자리를 뗀다")
    void unitsFor_IsOnePlusDays() {
        assertThat(AiCourseAdmission.unitsFor(1)).isEqualTo(2);
        assertThat(AiCourseAdmission.unitsFor(5)).isEqualTo(6);
    }

    @Test
    @DisplayName("비동기 입장은 호출 스레드에서 판정해, 자리가 모자라면 풀에 넘기지 않고 그 자리에서 거절한다")
    void admitAsync_WhenShort_RejectsOnCallerWithoutSubmitting() {
        AiCourseAdmission admission = admissionOf(1);
        AtomicBoolean submitted = new AtomicBoolean();

        assertThatThrownBy(() -> admission.admitAsync(3, () -> "코스", task -> submitted.set(true)))
            .isInstanceOf(RetryLaterException.class);

        assertThat(submitted).isFalse();
    }

    @Test
    @DisplayName("비동기 입장의 자리는 풀의 작업이 끝날 때 돌아온다")
    void admitAsync_ReleasesUnitsWhenWorkEnds() {
        AiCourseAdmission admission = admissionOf(4, 1);
        AtomicReference<Runnable> queued = new AtomicReference<>();

        CompletableFuture<String> first = admission.admitAsync(3, () -> "코스", queued::set);

        assertThatThrownBy(() -> admission.admitAsync(3, () -> "코스", Runnable::run))
            .as("앞 요청이 풀에 머무는 동안에는 자리가 없다")
            .isInstanceOf(RetryLaterException.class);

        queued.get().run();

        assertThat(first.join()).isEqualTo("코스");
        assertThat(admission.admitAsync(3, () -> "다음", Runnable::run).join()).isEqualTo("다음");
    }

    @Test
    @DisplayName("풀의 작업이 예외로 끝나도 자리가 돌아온다")
    void admitAsync_WorkThrows_ReleasesUnits() {
        AiCourseAdmission admission = admissionOf(4, 1);

        CompletableFuture<String> failed = admission.admitAsync(3, () -> {
            throw new IllegalStateException("실패");
        }, Runnable::run);

        assertThat(failed).isCompletedExceptionally();
        assertThat(admission.admitAsync(3, () -> "다음", Runnable::run).join()).isEqualTo("다음");
    }

    @Test
    @DisplayName("풀이 작업을 받지 못하면 자리를 돌려주고 재시도 안내로 거절한다")
    void admitAsync_PoolRejects_ReleasesUnitsAndRetryLater() {
        AiCourseAdmission admission = admissionOf(4, 1);

        assertThatThrownBy(() -> admission.admitAsync(3, () -> "코스", task -> {
            throw new RejectedExecutionException("가득 참");
        })).isInstanceOf(RetryLaterException.class);

        assertThat(admission.admitAsync(3, () -> "다음", Runnable::run).join()).isEqualTo("다음");
    }

    @Test
    @DisplayName("자리가 있으면 작업을 실행하고 그 결과를 돌려준다")
    void admit_WithinCapacity_RunsWork() {
        AiCourseAdmission admission = admissionOf(4);

        assertThat(admission.<String>admit(3, () -> "코스")).isEqualTo("코스");
        assertThat(count(AiCourseMetrics.ADMISSION_ADMITTED, 3)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("자리가 모자라면 기다리지 않고 AI_COURSE_BUSY 와 Retry-After 로 거절하며, 작업은 실행하지 않는다")
    void admit_WhenShort_RejectsWithoutRunningWork() {
        AiCourseAdmission admission = admissionOf(6);
        AtomicBoolean secondRan = new AtomicBoolean(false);

        // 3일 요청(4자리)이 쥔 동안 남은 2자리로는 2일 요청(3자리)이 들어오지 못한다
        admission.admit(3, () -> {
            assertThatThrownBy(() -> admission.admit(2, () -> {
                secondRan.set(true);
                return null;
            }))
                .isInstanceOfSatisfying(RetryLaterException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(AiCourseErrorCode.AI_COURSE_BUSY);
                    assertThat(e.getRetryAfterSeconds()).isEqualTo(RETRY_AFTER_SECONDS);
                });
            return null;
        });

        assertThat(secondRan).isFalse();
        assertThat(count(AiCourseMetrics.ADMISSION_REJECTED, 2)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("같은 남은 자리라도 짧은 요청은 들어가고 긴 요청은 거절된다 — 거절이 요청 수가 아니라 자리 수로 갈린다")
    void admit_RemainingUnits_AdmitShortRejectLong() {
        AiCourseAdmission admission = admissionOf(6);

        admission.admit(3, () -> {
            // 남은 자리 2: 1일(2자리)은 들어가고, 그 안에서 다시 온 1일은 0자리라 거절된다
            assertThat(admission.<String>admit(1, () -> "당일치기")).isEqualTo("당일치기");
            assertThatThrownBy(() -> admission.admit(2, () -> null))
                .isInstanceOf(RetryLaterException.class);
            return null;
        });

        assertThat(count(AiCourseMetrics.ADMISSION_ADMITTED, 1)).isEqualTo(1.0);
        assertThat(count(AiCourseMetrics.ADMISSION_REJECTED, 2)).isEqualTo(1.0);
        assertThat(inUse()).isZero();
    }

    @Test
    @DisplayName("작업이 예외로 끝나도 자리를 돌려준다 — 해제가 새면 총량만큼 쌓인 뒤 전면 429가 된다")
    void admit_WorkThrows_ReleasesUnits() {
        AiCourseAdmission admission = admissionOf(6);

        assertThatThrownBy(() -> admission.admit(5, () -> {
            throw new IllegalStateException("파이프라인 실패");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(admission.<String>admit(5, () -> "다음 요청")).isEqualTo("다음 요청");
        assertThat(inUse()).isZero();
    }

    @Test
    @DisplayName("점유 게이지는 작업 중 떼어 간 자리 수만큼 올라가고 끝나면 0으로 돌아온다")
    void admit_GaugeTracksUnitsInUse() {
        AiCourseAdmission admission = admissionOf(16);

        double during = admission.admit(3, () -> inUse());

        assertThat(during).isEqualTo(4.0);
        assertThat(inUse()).isZero();
    }

    @Test
    @DisplayName("요청 수 상한이 차면 작업 자리가 남아도 거절하고, 작업 자리를 건드리지 않는다")
    void admit_RequestCapFull_RejectsWithoutTakingUnits() {
        AiCourseAdmission admission = admissionOf(16, 1);

        admission.admit(1, () -> {
            assertThatThrownBy(() -> admission.admit(1, () -> null))
                .isInstanceOf(RetryLaterException.class);
            // 첫 요청의 2자리만 쥐어져 있다 — 거절된 요청이 자리를 뗐다가 흘리지 않았다
            assertThat(inUse()).isEqualTo(2.0);
            return null;
        });

        assertThat(requestsInUse()).isZero();
        assertThat(inUse()).isZero();
    }

    @Test
    @DisplayName("작업 자리가 모자라 거절되면 먼저 뗀 요청 자리를 돌려준다")
    void admit_UnitsShort_ReturnsRequestSeat() {
        AiCourseAdmission admission = admissionOf(6, 8);

        admission.admit(5, () -> {
            assertThatThrownBy(() -> admission.admit(1, () -> null))
                .isInstanceOf(RetryLaterException.class);
            assertThat(requestsInUse()).isEqualTo(1.0);
            return null;
        });

        assertThat(requestsInUse()).isZero();
    }

    @Test
    @DisplayName("요청이 끝날 때까지 요청 자리를 쥔다 — 후속 단계도 워커를 쓴다")
    void admit_AfterCallsDone_HoldsRequestSeatUntilWorkReturns() {
        AiCourseAdmission admission = admissionOf(16, 1);

        admission.admit(1, () -> {
            // 그라운딩·경로 단계에 해당하는 구간 — 요청 자리가 차 있어 새 요청은 들어오지 못한다
            assertThat(requestsInUse()).isEqualTo(1.0);
            assertThatThrownBy(() -> admission.admit(1, () -> null))
                .isInstanceOf(RetryLaterException.class);
            return null;
        });

        assertThat(requestsInUse()).isZero();
        assertThat(admission.<String>admit(1, () -> "다음 요청")).isEqualTo("다음 요청");
    }

    @Test
    @DisplayName("기동 직후 두 판정 결과 × 허용 일수 전부의 시계열이 0으로 존재한다 — '없음'과 '0'을 가르기 위해서다")
    void metrics_RegisterZeroSeriesAtStartup() {
        admissionOf(16);

        for (int days = 1; days <= AICourseCreateRequest.MAX_TRIP_DAYS; days++) {
            assertThat(count(AiCourseMetrics.ADMISSION_ADMITTED, days)).isZero();
            assertThat(count(AiCourseMetrics.ADMISSION_REJECTED, days)).isZero();
        }
    }

    private double count(String result, int days) {
        return registry.get(AiCourseMetrics.ADMISSION)
            .tag("result", result)
            .tag("days", String.valueOf(days))
            .counter().count();
    }

    private double requestsInUse() {
        return registry.get(AiCourseMetrics.ADMISSION_REQUESTS_IN_USE).gauge().value();
    }

    private double inUse() {
        return registry.get(AiCourseMetrics.ADMISSION_IN_USE).gauge().value();
    }
}
