package backend.yourtrip.global.ai.grounding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import backend.yourtrip.global.ai.AiCourseMetrics;
import backend.yourtrip.global.ai.CourseDeadline;
import backend.yourtrip.global.ai.candidate.CandidatePool;
import backend.yourtrip.global.ai.candidate.CandidateSlot;
import backend.yourtrip.global.ai.candidate.CandidateSourceType;
import backend.yourtrip.global.ai.candidate.PlaceCandidate;
import backend.yourtrip.global.ai.candidate.StyleTag;
import backend.yourtrip.global.ai.pipeline.CuratedDay;
import backend.yourtrip.global.ai.pipeline.CuratedPlace;
import backend.yourtrip.global.ai.pipeline.CuratedSlot;
import backend.yourtrip.global.ai.route.SlotType;
import backend.yourtrip.global.common.ApiFailureCause;
import backend.yourtrip.global.kakao.KakaoLocalClient;
import backend.yourtrip.global.kakao.PlaceLookup;
import backend.yourtrip.global.kakao.dto.KakaoSearchResponse.Document;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;

/**
 * {@link GroundingStage} 단위 테스트 (ROADMAP 5-2).
 *
 * <p>확인하는 것은 <b>"누가 카카오를 부르고 누가 안 부르는가"</b>와 <b>"실패했을 때 무엇이
 * 남는가"</b>다. executor 는 {@code Runnable::run} 으로 바꿔 결정론을 확보한다.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("GroundingStage — 실존 확인과 좌표 확보 (ROADMAP 5-2)")
class GroundingStageTest {

    private static final double LAT = 35.8386877792;
    private static final double LON = 129.2104983997;

    @Mock
    private KakaoLocalClient kakaoLocalClient;

    private SimpleMeterRegistry meterRegistry;
    private GroundingStage stage;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        stage = new GroundingStage(kakaoLocalClient, new AiCourseMetrics(meterRegistry));
    }

    private double counted(String result, String source) {
        return meterRegistry.get(AiCourseMetrics.GROUNDING_MATCH)
            .tags("result", result, "source", source).counter().count();
    }

    private double relaxed(String reason) {
        return meterRegistry.get(AiCourseMetrics.GROUNDING_RELAXED)
            .tags("reason", reason).counter().count();
    }

    private double duplicated(String source) {
        return meterRegistry.get(AiCourseMetrics.GROUNDING_DUPLICATE)
            .tags("source", source).counter().count();
    }

    private double vacant(String reason, String slot) {
        return meterRegistry.get(AiCourseMetrics.SLOT_VACANT)
            .tags("reason", reason, "slot", slot).counter().count();
    }

    /** 네 사유의 합. 어느 갈래에도 안 들어간 빈 슬롯이 있으면 이 값이 실제보다 작아진다. */
    private double vacantTotal() {
        return meterRegistry.find(AiCourseMetrics.SLOT_VACANT).counters().stream()
            .mapToDouble(Counter::count).sum();
    }

    private static PlaceCandidate seededCafe(String name, String address) {
        return new PlaceCandidate(CandidateSourceType.SEEDED, name, address, LAT, LON,
            SlotType.CAFE, Set.of(StyleTag.ROOFTOP), 1, StyleTag.ROOFTOP, 0.4,
            "음식점>카페,디저트");
    }

    private static CandidatePool poolWith(PlaceCandidate... candidates) {
        return new CandidatePool(
            List.of(new CandidateSlot(1, SlotType.CAFE, List.of(candidates))));
    }

    private static CuratedDay curated(CuratedPlace... choices) {
        return new CuratedDay(1, List.of(new CuratedSlot(SlotType.CAFE, List.of(choices))));
    }

    private static CuratedDay curated(int day, SlotType slotType, CuratedPlace... choices) {
        return new CuratedDay(day, List.of(new CuratedSlot(slotType, List.of(choices))));
    }

    private static CuratedPlace fromList(int listIndex, String name) {
        return new CuratedPlace(CandidateSourceType.SEEDED, listIndex, name);
    }

    private static CuratedPlace suggested(String name) {
        return new CuratedPlace(CandidateSourceType.SUGGESTED, null, name);
    }

    private static Document document(String name, String x, String y) {
        return document(name, x, y, "CE7");
    }

    private static Document document(String name, String x, String y, String categoryGroupCode) {
        return new Document("1", name, "음식점 > 카페", categoryGroupCode, "카페", "",
            "경북 경주시 황남동", "경북 경주시 포석로 1080", x, y,
            "http://place.map.kakao.com/1", null);
    }

    @Nested
    @DisplayName("승계 — 목록 후보는 카카오를 부르지 않는다")
    class Inheritance {

        @Test
        @DisplayName("SEEDED 는 목록의 좌표·주소를 코드가 그대로 옮긴다")
        void inheritsFromCandidateList() {
            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(fromList(0, "커피플레이스"))),
                poolWith(seededCafe("커피플레이스", "경북 경주시 포석로 1080")),
                CourseDeadline.unbounded());

            GroundedPlace place = days.get(0).slots().get(0).preferred().orElseThrow();
            assertThat(place.name()).isEqualTo("커피플레이스");
            assertThat(place.latitude()).isEqualTo(LAT);
            assertThat(place.source()).isEqualTo(CandidateSourceType.SEEDED);
            // 스타일 쿼리 유래 표식이 살아 있어야 8-7의 삭제 로그가 SEO 편승을 잴 수 있다.
            assertThat(place.matchedModifier()).isEqualTo(StyleTag.ROOFTOP);
            verifyNoInteractions(kakaoLocalClient);
        }

        @Test
        @DisplayName("listIndex 가 범위를 벗어나면 카카오 검증 경로로 간다 — 버리지 않는다")
        void outOfRangeIndexFallsBackToLookup() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(document("커피플레이스", "129.21", "35.83"))));

            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(fromList(9, "커피플레이스"))),
                poolWith(seededCafe("커피플레이스", "경북 경주시 포석로 1080")),
                CourseDeadline.unbounded());

            verify(kakaoLocalClient).lookupBestPlaceMono(eq("커피플레이스"), eq("경주"));
            assertThat(days.get(0).slots().get(0).preferred().orElseThrow().source())
                .isEqualTo(CandidateSourceType.SUGGESTED);
        }

        @Test
        @DisplayName("후보 풀이 비어도 SUGGESTED 만으로 성립한다 — 초안 구조로 degrade")
        void emptyPoolStillWorks() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(document("황남빵", "129.21", "35.83"))));

            List<GroundedDay> days = stage.ground("경주", List.of(curated(suggested("황남빵"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).survivors()).hasSize(1);
        }
    }

    @Nested
    @DisplayName("SUGGESTED 검증 — 실패는 그 후보만 죽인다")
    class SuggestedVerification {

        @Test
        @DisplayName("검증에 성공하면 카카오 응답의 이름·좌표로 SUGGESTED 장소가 된다")
        void resolvesCoordinatesOnHit() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(document("황남빵", "129.21", "35.83"))));

            GroundedPlace place = stage.ground("경주", List.of(curated(suggested("황남빵"))),
                    CandidatePool.empty(), CourseDeadline.unbounded())
                .get(0).slots().get(0).preferred().orElseThrow();

            assertThat(place.name()).isEqualTo("황남빵");
            assertThat(place.longitude()).isEqualTo(129.21);
            assertThat(place.latitude()).isEqualTo(35.83);
            assertThat(place.source()).isEqualTo(CandidateSourceType.SUGGESTED);
        }

        @Test
        @DisplayName("이름이 안 맞으면 탈락하고 차순위가 올라온다")
        void nameMismatchFallsThroughToNextChoice() {
            when(kakaoLocalClient.lookupBestPlaceMono(eq("있을리없는집"), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.NameMismatch("전혀다른가게")));

            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(suggested("있을리없는집"), fromList(0, "커피플레이스"))),
                poolWith(seededCafe("커피플레이스", "경북 경주시 포석로 1080")),
                CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).survivors())
                .extracting(GroundedPlace::name).containsExactly("커피플레이스");
        }

        @Test
        @DisplayName("429 는 그 후보만 탈락시킨다 — 15건 중 하나가 죽었다고 코스를 죽이지 않는다")
        void quotaFailureDropsOnlyThatCandidate() {
            when(kakaoLocalClient.lookupBestPlaceMono(eq("황남빵"), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Failed(ApiFailureCause.QUOTA_EXCEEDED, "429")));
            when(kakaoLocalClient.lookupBestPlaceMono(eq("십원빵"), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(document("십원빵", "129.21", "35.83"))));

            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(suggested("황남빵"), suggested("십원빵"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).survivors())
                .extracting(GroundedPlace::name).containsExactly("십원빵");
        }

        @Test
        @DisplayName("좌표가 없는 응답은 탈락한다 — 0.0/0.0 으로 성공을 위장하지 않는다")
        void missingCoordinateDropsCandidate() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(document("황남빵", "", null))));

            List<GroundedDay> days = stage.ground("경주", List.of(curated(suggested("황남빵"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).isEmpty()).isTrue();
        }

        @Test
        @DisplayName("같은 이름을 여러 자리가 제안해도 카카오는 한 번만 부른다")
        void deduplicatesLookupsByName() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(document("황남빵", "129.21", "35.83"))));

            stage.ground("경주", List.of(
                    new CuratedDay(1, List.of(
                        new CuratedSlot(SlotType.CAFE, List.of(suggested("황남빵"))),
                        new CuratedSlot(SlotType.MEAL, List.of(suggested("황남빵")))))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            verify(kakaoLocalClient, times(1)).lookupBestPlaceMono(eq("황남빵"), anyString());
        }

        @Test
        @DisplayName("예산이 소진됐으면 검증을 아예 시작하지 않는다 — 승계 후보는 그대로 살아남는다")
        void expiredDeadlineSkipsLookups() {
            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(fromList(0, "커피플레이스"), suggested("황남빵"))),
                poolWith(seededCafe("커피플레이스", "경북 경주시 포석로 1080")),
                CourseDeadline.startingNow(java.time.Duration.ZERO));

            verify(kakaoLocalClient, never()).lookupBestPlaceMono(anyString(), anyString());
            assertThat(days.get(0).slots().get(0).survivors())
                .extracting(GroundedPlace::name).containsExactly("커피플레이스");
        }

        /**
         * 마감에 끊긴 검색의 구독이 취소돼야 커넥션이 돌아간다. 예전에는 끊긴 검색이 풀 스레드에서
         * 응답 제한(3초)까지 돌았다.
         */
        @Test
        @DisplayName("예산 안에 끝나지 않은 검증은 취소되고 승계 후보만 남는다")
        void cancelsLookupsAtDeadline() {
            java.util.concurrent.atomic.AtomicInteger cancelled =
                new java.util.concurrent.atomic.AtomicInteger();
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.<PlaceLookup>never().doOnCancel(cancelled::incrementAndGet));

            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(fromList(0, "커피플레이스"), suggested("황남빵"))),
                poolWith(seededCafe("커피플레이스", "경북 경주시 포석로 1080")),
                CourseDeadline.startingNow(java.time.Duration.ofMillis(200)));

            assertThat(cancelled).hasValue(1);
            assertThat(days.get(0).slots().get(0).survivors())
                .extracting(GroundedPlace::name).containsExactly("커피플레이스");
        }
    }

    @Nested
    @DisplayName("슬롯별 업종 제약 (ROADMAP 5-3) — 드롭이 아니라 슬롯 전멸 시 최후 구제다 (이슈 #147)")
    class CategoryConstraint {

        @Test
        @DisplayName("쓸 만한 동료 후보가 있으면 업종이 어긋난 쪽은 쓰지 않는다 — 무조건 완화가 아니다")
        void prefersMatchingCategoryWhenSlotSurvives() {
            when(kakaoLocalClient.lookupBestPlaceMono(eq("황남국밥"), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(
                    document("황남국밥", "129.21", "35.83", "FD6"))));
            when(kakaoLocalClient.lookupBestPlaceMono(eq("커피플레이스"), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(
                    document("커피플레이스", "129.21", "35.83", "CE7"))));

            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(suggested("황남국밥"), suggested("커피플레이스"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).survivors())
                .extracting(GroundedPlace::name).containsExactly("커피플레이스");
            assertThat(counted("category_mismatch", "suggested")).isEqualTo(1);
            assertThat(relaxed("category_last_resort")).isZero();
        }

        @Test
        @DisplayName("슬롯이 전멸하면 업종 불일치 후보를 구제한다 — 이름 게이트를 통과해 실존하는 장소다")
        void rescuesWhenSlotWouldBeEmpty() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(
                    document("황남국밥", "129.21", "35.83", "FD6"))));

            List<GroundedDay> days = stage.ground("경주", List.of(curated(suggested("황남국밥"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).preferred().orElseThrow().name())
                .isEqualTo("황남국밥");
            // 결말은 그대로 category_mismatch 다 — 게이트가 발동한 것은 구제 여부와 무관한 사실이고,
            // hit 으로 바꾸면 5-3 의 제약이 무엇을 걸렀는지를 영영 못 재게 된다.
            assertThat(counted("category_mismatch", "suggested")).isEqualTo(1);
            assertThat(counted("hit", "suggested")).isZero();
            assertThat(relaxed("category_last_resort")).isEqualTo(1);
        }

        @Test
        @DisplayName("앞 day 가 이미 쓴 장소는 구제하지 않는다 — 중복 제거가 구제보다 세다")
        void doesNotRescueDuplicateOfEarlierDay() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(
                    document("황남국밥", "129.21", "35.83", "FD6"))));

            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(1, SlotType.CAFE, suggested("황남국밥")),
                    curated(2, SlotType.CAFE, suggested("황남국밥"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).survivors()).hasSize(1);
            assertThat(days.get(1).slots().get(0).isEmpty()).isTrue();
            assertThat(relaxed("category_last_resort")).isEqualTo(1);
        }

        @Test
        @DisplayName("좌표가 없으면 구제 대상이 아니라 no_coordinate 로 간다")
        void classifiesAsNoCoordinateWhenBothBroken() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(document("황남국밥", "", null, "FD6"))));

            List<GroundedDay> days = stage.ground("경주", List.of(curated(suggested("황남국밥"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).isEmpty()).isTrue();
            assertThat(counted("no_coordinate", "suggested")).isEqualTo(1);
            assertThat(counted("category_mismatch", "suggested")).isZero();
            assertThat(relaxed("category_last_resort")).isZero();
        }

        @Test
        @DisplayName("회귀 — 제주 흑돼지거리(AT4)가 MEAL 슬롯에서 살아남는다")
        void rescuesHeukdwaejiStreet() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(
                    document("흑돼지거리", "126.52", "33.51", "AT4"))));

            List<GroundedDay> days = stage.ground("제주",
                List.of(curated(3, SlotType.MEAL, suggested("흑돼지거리"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).preferred().orElseThrow().name())
                .isEqualTo("흑돼지거리");
            assertThat(relaxed("category_last_resort")).isEqualTo(1);
        }

        @Test
        @DisplayName("허용 코드면 통과한다")
        void acceptsAllowedGroup() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(
                    document("커피플레이스", "129.21", "35.83", "CE7"))));

            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(suggested("커피플레이스"))), CandidatePool.empty(),
                CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).survivors()).hasSize(1);
        }

        @Test
        @DisplayName("그룹 코드가 없는 응답은 통과시킨다 — 모르는 것을 불일치로 취급하지 않는다")
        void passesWhenGroupCodeMissing() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(document("이름없는가게", "129.21", "35.83", ""))));

            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(suggested("이름없는가게"))), CandidatePool.empty(),
                CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).survivors()).hasSize(1);
        }
    }

    @Nested
    @DisplayName("메트릭 — 환각률의 운영 프록시 (ROADMAP 5-6)")
    class Metrics {

        @Test
        @DisplayName("순수 환각과 인프라 실패를 갈라 센다 — 뭉치면 카카오 장애 때 환각률이 부푼다")
        void separatesNoResultFromFailed() {
            when(kakaoLocalClient.lookupBestPlaceMono(eq("없는집"), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.NoResult()));
            when(kakaoLocalClient.lookupBestPlaceMono(eq("죽은집"), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Failed(ApiFailureCause.TRANSPORT_ERROR, "connect")));

            stage.ground("경주", List.of(curated(suggested("없는집"), suggested("죽은집"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(counted("no_result", "suggested")).isEqualTo(1.0);
            assertThat(counted("failed", "suggested")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("세탁 위험 구간을 따로 센다 — 이름 게이트가 몇 번 발동했는가")
        void countsNameMismatch() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.NameMismatch("전혀다른가게")));

            stage.ground("경주", List.of(curated(suggested("있을리없는집"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(counted("name_mismatch", "suggested")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("승계 성공은 출처 태그와 함께 센다 — 무인지 지역 가설의 검증 통로다")
        void tagsInheritedHitWithSource() {
            stage.ground("경주", List.of(curated(fromList(0, "커피플레이스"))),
                poolWith(seededCafe("커피플레이스", "경북 경주시 포석로 1080")),
                CourseDeadline.unbounded());

            assertThat(counted("hit", "seeded")).isEqualTo(1.0);
            assertThat(counted("hit", "suggested")).isZero();
        }
    }

    @Nested
    @DisplayName("전 day 중복 제거")
    class Deduplication {

        @Test
        @DisplayName("day 가 달라도 같은 장소는 한 번만 배치된다 — Curator 는 다른 day 를 모른다")
        void samePlaceAcrossDaysIsDroppedOnce() {
            CandidatePool pool = new CandidatePool(List.of(
                new CandidateSlot(1, SlotType.CAFE,
                    List.of(seededCafe("커피플레이스", "경북 경주시 포석로 1080"))),
                new CandidateSlot(2, SlotType.CAFE,
                    List.of(seededCafe("커피플레이스", "경북 경주시 포석로 1080")))));

            List<GroundedDay> days = stage.ground("경주", List.of(
                new CuratedDay(1, List.of(
                    new CuratedSlot(SlotType.CAFE, List.of(fromList(0, "커피플레이스"))))),
                new CuratedDay(2, List.of(
                    new CuratedSlot(SlotType.CAFE, List.of(fromList(0, "커피플레이스")))))
            ), pool, CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).survivors()).hasSize(1);
            assertThat(days.get(1).slots().get(0).isEmpty()).isTrue();
            // 결말은 그대로 hit 이다 — 카카오 검증(여기서는 목록 승계)은 실제로 통과했고,
            // duplicate 로 바꿔치면 환각률 프록시의 분모가 이동해 5·8단계와 비교가 깨진다.
            // 둘을 나누면 "hit 2건 중 1건은 코스에 못 실렸다" 가 그대로 나온다 (이슈 #149).
            assertThat(counted("hit", "seeded")).isEqualTo(2);
            assertThat(duplicated("seeded")).isEqualTo(1);
        }

        @Test
        @DisplayName("같은 상호라도 지점이 다르면 둘 다 남는다")
        void differentBranchesBothSurvive() {
            CandidatePool pool = new CandidatePool(List.of(
                new CandidateSlot(1, SlotType.CAFE, List.of(
                    seededCafe("스타벅스", "경북 경주시 포석로 1080"),
                    seededCafe("스타벅스", "경북 경주시 원화로 102")))));

            List<GroundedDay> days = stage.ground("경주", List.of(
                new CuratedDay(1, List.of(new CuratedSlot(SlotType.CAFE,
                    List.of(fromList(0, "스타벅스"), fromList(1, "스타벅스")))))
            ), pool, CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).survivors()).hasSize(2);
        }
    }

    @Nested
    @DisplayName("채우지 못한 슬롯 (이슈 #149) — 사유가 처방을 가른다")
    class Vacancy {

        @Test
        @DisplayName("후보가 전부 검증에서 죽으면 grounding 이다 — 고칠 곳은 검증 로직이다")
        void classifiesAsGroundingWhenAllVerificationsFail() {
            when(kakaoLocalClient.lookupBestPlaceMono(eq("없는집"), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.NoResult()));
            when(kakaoLocalClient.lookupBestPlaceMono(eq("있을리없는집"), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.NameMismatch("전혀다른가게")));

            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(suggested("없는집"), suggested("있을리없는집"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).isEmpty()).isTrue();
            assertThat(vacant("grounding", "cafe")).isEqualTo(1);
            assertThat(vacant("duplicate", "cafe")).isZero();
            assertThat(vacant("mixed", "cafe")).isZero();
            assertThat(vacant("no_candidate", "cafe")).isZero();
        }

        @Test
        @DisplayName("앞 day 가 다 선점하면 duplicate 다 — 고칠 곳은 후보 공급이다")
        void classifiesAsDuplicateWhenEarlierDayTookAll() {
            CandidatePool pool = new CandidatePool(List.of(
                new CandidateSlot(1, SlotType.CAFE,
                    List.of(seededCafe("커피플레이스", "경북 경주시 포석로 1080"))),
                new CandidateSlot(2, SlotType.CAFE,
                    List.of(seededCafe("커피플레이스", "경북 경주시 포석로 1080")))));

            List<GroundedDay> days = stage.ground("경주", List.of(
                new CuratedDay(1, List.of(
                    new CuratedSlot(SlotType.CAFE, List.of(fromList(0, "커피플레이스"))))),
                new CuratedDay(2, List.of(
                    new CuratedSlot(SlotType.CAFE, List.of(fromList(0, "커피플레이스")))))
            ), pool, CourseDeadline.unbounded());

            assertThat(days.get(1).slots().get(0).isEmpty()).isTrue();
            assertThat(vacant("duplicate", "cafe")).isEqualTo(1);
            assertThat(vacant("grounding", "cafe")).isZero();
            // 결말은 여전히 hit 2건이다. 셋을 같이 보면 "검증은 둘 다 통과했는데 하나만 실렸다"
            // 가 그대로 읽힌다 — 이것이 두 지표를 나눠 둔 이유다.
            assertThat(counted("hit", "seeded")).isEqualTo(2);
            assertThat(duplicated("seeded")).isEqualTo(1);
        }

        @Test
        @DisplayName("중복과 검증 실패가 섞이면 mixed 다 — 어느 쪽도 단독 원인이 아니다")
        void classifiesAsMixedWhenBothCausesAppear() {
            when(kakaoLocalClient.lookupBestPlaceMono(eq("있을리없는집"), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.NameMismatch("전혀다른가게")));
            CandidatePool pool = new CandidatePool(List.of(
                new CandidateSlot(1, SlotType.CAFE,
                    List.of(seededCafe("커피플레이스", "경북 경주시 포석로 1080"))),
                new CandidateSlot(2, SlotType.CAFE,
                    List.of(seededCafe("커피플레이스", "경북 경주시 포석로 1080")))));

            List<GroundedDay> days = stage.ground("경주", List.of(
                new CuratedDay(1, List.of(
                    new CuratedSlot(SlotType.CAFE, List.of(fromList(0, "커피플레이스"))))),
                new CuratedDay(2, List.of(new CuratedSlot(SlotType.CAFE,
                    List.of(fromList(0, "커피플레이스"), suggested("있을리없는집")))))
            ), pool, CourseDeadline.unbounded());

            assertThat(days.get(1).slots().get(0).isEmpty()).isTrue();
            assertThat(vacant("mixed", "cafe")).isEqualTo(1);
            assertThat(vacant("duplicate", "cafe")).isZero();
            assertThat(vacant("grounding", "cafe")).isZero();
        }

        @Test
        @DisplayName("후보 자체가 없으면 no_candidate 다 — 그라운딩은 아무 일도 하지 않았다")
        void classifiesAsNoCandidateWhenChoicesAreEmpty() {
            List<GroundedDay> days = stage.ground("경주",
                List.of(new CuratedDay(1, List.of(new CuratedSlot(SlotType.CAFE, List.of())))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(days.get(0).slots().get(0).isEmpty()).isTrue();
            assertThat(vacant("no_candidate", "cafe")).isEqualTo(1);
            verifyNoInteractions(kakaoLocalClient);
        }

        @Test
        @DisplayName("구제가 중복으로 실패한 슬롯은 duplicate 다 — 업종은 #147 이 이미 무력화한 사유다")
        void classifiesRescueBlockedByDuplicateAsDuplicate() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(
                    document("황남국밥", "129.21", "35.83", "FD6"))));

            List<GroundedDay> days = stage.ground("경주",
                List.of(curated(1, SlotType.CAFE, suggested("황남국밥")),
                    curated(2, SlotType.CAFE, suggested("황남국밥"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(days.get(1).slots().get(0).isEmpty()).isTrue();
            assertThat(vacant("duplicate", "cafe")).isEqualTo(1);
            assertThat(vacant("mixed", "cafe")).isZero();
            assertThat(vacant("grounding", "cafe")).isZero();
            // 구제 경로의 중복은 후보 카운터에 세지 않는다 — 그 후보의 결말은 hit 이 아니라
            // category_mismatch 라, 섞으면 match{hit} - duplicate 뺄셈이 깨진다.
            assertThat(duplicated("suggested")).isZero();
        }

        @Test
        @DisplayName("구제로 살아난 슬롯은 공석으로 세지 않는다")
        void rescuedSlotIsNotVacant() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.Found(
                    document("흑돼지거리", "126.52", "33.51", "AT4"))));

            stage.ground("제주", List.of(curated(1, SlotType.MEAL, suggested("흑돼지거리"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(relaxed("category_last_resort")).isEqualTo(1);
            assertThat(vacantTotal()).isZero();
        }

        @Test
        @DisplayName("슬롯 타입이 태그로 갈린다 — 저녁이 빠진 것과 산책이 빠진 것은 다른 사건이다")
        void tagsSlotType() {
            when(kakaoLocalClient.lookupBestPlaceMono(anyString(), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.NoResult()));

            stage.ground("경주", List.of(curated(1, SlotType.MEAL, suggested("없는집"))),
                CandidatePool.empty(), CourseDeadline.unbounded());

            assertThat(vacant("grounding", "meal")).isEqualTo(1);
            assertThat(vacant("grounding", "cafe")).isZero();
        }

        @Test
        @DisplayName("합계가 새지 않는다 — 채운 슬롯 + 공석 = 전체 슬롯")
        void vacancyTotalAccountsForEverySlot() {
            when(kakaoLocalClient.lookupBestPlaceMono(eq("없는집"), anyString()))
                .thenReturn(Mono.just(new PlaceLookup.NoResult()));
            CandidatePool pool = new CandidatePool(List.of(
                new CandidateSlot(1, SlotType.CAFE,
                    List.of(seededCafe("커피플레이스", "경북 경주시 포석로 1080"))),
                new CandidateSlot(2, SlotType.CAFE,
                    List.of(seededCafe("커피플레이스", "경북 경주시 포석로 1080")))));

            // 슬롯 4개 — day1 채움 / day1 검증실패 / day2 중복 / day2 후보없음
            List<GroundedDay> days = stage.ground("경주", List.of(
                new CuratedDay(1, List.of(
                    new CuratedSlot(SlotType.CAFE, List.of(fromList(0, "커피플레이스"))),
                    new CuratedSlot(SlotType.MEAL, List.of(suggested("없는집"))))),
                new CuratedDay(2, List.of(
                    new CuratedSlot(SlotType.CAFE, List.of(fromList(0, "커피플레이스"))),
                    new CuratedSlot(SlotType.STROLL, List.of())))
            ), pool, CourseDeadline.unbounded());

            long totalSlots = days.stream().mapToLong(day -> day.slots().size()).sum();
            long filled = days.stream().flatMap(day -> day.slots().stream())
                .filter(slot -> !slot.isEmpty()).count();

            assertThat(totalSlots).isEqualTo(4);
            assertThat(filled).isEqualTo(1);
            assertThat(vacantTotal()).isEqualTo(totalSlots - filled);
            assertThat(vacant("grounding", "meal")).isEqualTo(1);
            assertThat(vacant("duplicate", "cafe")).isEqualTo(1);
            assertThat(vacant("no_candidate", "stroll")).isEqualTo(1);
        }
    }
}
