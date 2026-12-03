package backend.yourtrip.global.ai.candidate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import backend.yourtrip.global.ai.AiCourseMetrics;
import backend.yourtrip.global.ai.route.GeoUtils;
import backend.yourtrip.global.ai.route.SlotType;
import backend.yourtrip.global.common.ApiFailureCause;
import backend.yourtrip.global.naver.NaverLocalClient;
import backend.yourtrip.global.naver.NaverLocalResult;
import backend.yourtrip.global.naver.NaverPlace;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;

@ExtendWith(MockitoExtension.class)
@DisplayName("NaverLocalSeedSource — 시더 응답을 후보로 (ROADMAP 5-8)")
class NaverLocalSeedSourceTest {

    private static final double ANCHOR_LAT = 35.8386877792;   // 천마총
    private static final double ANCHOR_LON = 129.2104983997;

    @Mock
    private NaverLocalClient naverLocalClient;

    /** 탈락 집계를 소스가 직접 올린다(이슈 #134). 대부분의 테스트는 쓰지 않고 {@code Observability} 만 검증한다. */
    @Mock
    private AiCourseMetrics metrics;

    @InjectMocks
    private NaverLocalSeedSource source;

    /** anchor 단계 — 3건에 못 미치면 탄다. */
    private static NaverLocalSeedSource.Fallback anchorRung(String area) {
        return new NaverLocalSeedSource.Fallback(area, 3, SeedScope.ANCHOR);
    }

    /** location 단계 — 0건일 때만 탄다. */
    private static NaverLocalSeedSource.Fallback cityRung(String area) {
        return new NaverLocalSeedSource.Fallback(area, 1, SeedScope.LOCATION);
    }

    private static NaverPlace attraction(String name, Double latitude, Double longitude,
        int seedRank) {
        return new NaverPlace(name, "여행,명소>관광,명소", "전남 순천시 순천만길 513", "전남 순천시 대대동",
            "", latitude, longitude, seedRank);
    }

    private static NaverPlace place(String name, Double latitude, Double longitude, int seedRank) {
        return new NaverPlace(name, "음식점>카페,디저트", "경북 경주시 포석로 1080", "경북 경주시 황남동",
            "", latitude, longitude, seedRank);
    }

    /**
     * MEAL 슬롯용 픽스처 — 기존 {@link #place}는 카테고리가 카페 고정이라 MEAL 로 물으면
     * <b>분류 불일치로 먼저 죽어</b> 거리 판정에 도달하지 못한다.
     */
    private static NaverPlace restaurant(String name, Double latitude, Double longitude,
        int seedRank) {
        return new NaverPlace(name, "음식점>한식", "충남 공주시 봉황산1길 1-2", "충남 공주시 봉황동",
            "", latitude, longitude, seedRank);
    }

    // ── 거리 픽스처 — 위도만 움직여 손으로 검산할 수 있게 한다 (위도 1도 = 111.19km) ──

    /** 천마총에서 약 5.6km. 전형적인 권역 안 후보. */
    private static final double NEAR_LAT = ANCHOR_LAT + 0.05;

    /**
     * 천마총에서 약 27.8km. <b>실측된 정상 후보 최대(제주 35.76km)보다는 가깝다</b> —
     * 상한을 정상 분포 아래로 조이면 이 후보가 먼저 죽는다.
     */
    private static final double WIDE_LAT = ANCHOR_LAT + 0.25;

    /** 천마총에서 약 111.2km. <b>순천 사고(102km)보다 멀다.</b> 반드시 탈락해야 한다. */
    private static final double FAR_LAT = ANCHOR_LAT + 1.0;

    // ── 공주 사고 재현용 좌표 (이슈 #134) ──

    private static final double GONGJU_LAT = 36.4667;    // 무령왕릉
    private static final double GONGJU_LON = 127.1181;
    private static final double GOMGOL_LAT = 36.4530;    // 곰골식당 — 무령왕릉에서 약 1.6km
    private static final double GOMGOL_LON = 127.1240;
    private static final double CHILGOK_LAT = 35.9954;   // 동명주말농장식당 — 약 127km
    private static final double CHILGOK_LON = 128.4014;

    @Nested
    @DisplayName("검색어 조립 — 4-3 실측 표기를 따른다")
    class QueryBuilding {

        @Test
        @DisplayName("기본 쿼리는 area 뒤에 슬롯 힌트를 붙인 것이다")
        void basicQuery() {
            assertThat(NaverLocalSeedSource.buildQuery("황리단길", SlotType.CAFE, null))
                .isEqualTo("황리단길 카페");
        }

        @Test
        @DisplayName("modifier 는 슬롯 힌트 앞에 온다 — 황리단길 루프탑 카페")
        void modifierPrecedesHint() {
            assertThat(NaverLocalSeedSource.buildQuery("황리단길", SlotType.CAFE, StyleTag.ROOFTOP))
                .isEqualTo("황리단길 루프탑 카페");
        }

        @Test
        @DisplayName("검색어가 죽은 태그는 수식어 없이 기본 쿼리가 된다 — 4-3에서 비운 표기들")
        void skipsTagWithoutSearchTerm() {
            // 통창은 3라운드 실측에서 결과가 무의미해 검색어를 비웠다. 그 태그가 정렬용으로
            // 흘러들어와도 쿼리를 망치지 않아야 한다.
            assertThat(NaverLocalSeedSource.buildQuery("황리단길", SlotType.CAFE,
                StyleTag.PANORAMIC_WINDOW)).isEqualTo("황리단길 카페");
        }

        @Test
        @DisplayName("area 가 비면 슬롯 힌트만 남는다 — Planner 폴백 경로")
        void blankArea() {
            assertThat(NaverLocalSeedSource.buildQuery("  ", SlotType.MEAL, null))
                .isEqualTo("맛집");
        }

        @Test
        @DisplayName("조립한 쿼리를 그대로 클라이언트에 넘긴다")
        void passesQueryToClient() {
            when(naverLocalClient.searchMono(anyString(), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Empty()));

            source.fetch("황리단길", List.of(), SlotType.CAFE, StyleTag.ROOFTOP, null, null).block();

            verify(naverLocalClient).searchMono(eq("황리단길 루프탑 카페"), eq(NaverLocalClient.MAX_DISPLAY));
        }
    }

    @Nested
    @DisplayName("응답 변환")
    class Mapping {

        @Test
        @DisplayName("시드 순위·출처·modifier 힌트를 실어 후보로 만든다")
        void mapsSeedFields() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(place("커피플레이스", 35.83, 129.21, 1)))));

            CandidateBatch batch =
                source.fetch("황리단길", List.of(), SlotType.CAFE, StyleTag.ROOFTOP, null, null).block();

            assertThat(batch.outcome()).isEqualTo(CandidateOutcome.HIT);
            PlaceCandidate candidate = batch.candidates().get(0);
            assertThat(candidate.source()).isEqualTo(CandidateSourceType.SEEDED);
            assertThat(candidate.seedRank()).isEqualTo(1);
            assertThat(candidate.matchedModifier()).isEqualTo(StyleTag.ROOFTOP);
            assertThat(candidate.styleTags()).containsExactly(StyleTag.ROOFTOP);
            assertThat(candidate.rawCategory()).isEqualTo("음식점>카페,디저트");
        }

        @Test
        @DisplayName("기본 쿼리 후보에는 스타일 표식이 붙지 않는다")
        void basicQueryHasNoStyleMark() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(place("커피플레이스", 35.83, 129.21, 1)))));

            PlaceCandidate candidate =
                source.fetch("황리단길", List.of(), SlotType.CAFE, null, null, null).block().candidates().get(0);

            assertThat(candidate.matchedModifier()).isNull();
            assertThat(candidate.styleTags()).isEmpty();
        }

        @Test
        @DisplayName("좌표 없는 항목은 후보가 되지 못한다 — 거르는 책임이 소스에 있다")
        void dropsPlacesWithoutCoordinates() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(
                    place("좌표없음", null, null, 1),
                    place("커피플레이스", 35.83, 129.21, 2)))));

            CandidateBatch batch = source.fetch("황리단길", List.of(), SlotType.CAFE, null, null, null).block();

            assertThat(batch.candidates()).extracting(PlaceCandidate::name)
                .containsExactly("커피플레이스");
        }

        @Test
        @DisplayName("좌표 있는 항목이 하나도 없으면 EMPTY 다 — 실패가 아니다")
        void allDroppedBecomesEmpty() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(place("좌표없음", null, null, 1)))));

            assertThat(source.fetch("황리단길", List.of(), SlotType.CAFE, null, null, null).block().outcome())
                .isEqualTo(CandidateOutcome.EMPTY);
        }

        @Test
        @DisplayName("anchor 좌표가 있으면 거리를 채운다")
        void fillsDistanceWhenAnchorKnown() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(
                    List.of(place("커피플레이스", ANCHOR_LAT, ANCHOR_LON, 1)))));

            PlaceCandidate candidate = source
                .fetch("황리단길", List.of(), SlotType.CAFE, null, ANCHOR_LAT, ANCHOR_LON).block()
                .candidates().get(0);

            assertThat(candidate.distanceKm()).isNotNull().isCloseTo(0.0, within(0.001));
        }

        @Test
        @DisplayName("매핑이 아는 분류가 슬롯과 어긋나면 후보가 되지 못한다 (ROADMAP 5-3)")
        void dropsCategoryMismatch() {
            // 카페를 물었는데 국밥집이 왔다. 풀에 넣으면 Curator 입력 토큰만 먹고,
            // 골라지면 "카페 자리에 국밥집"이 된다.
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(
                    new NaverPlace("황남국밥", "음식점>한식>국밥", "경북 경주시 포석로 1", "", "",
                        35.83, 129.21, 1),
                    place("커피플레이스", 35.83, 129.21, 2)))));

            assertThat(source.fetch("황리단길", List.of(), SlotType.CAFE, null, null, null).block().candidates())
                .extracting(PlaceCandidate::name).containsExactly("커피플레이스");
        }

        @Test
        @DisplayName("매핑에 없는 분류는 통과시킨다 — 하드 드롭은 매핑이 아는 것에만 건다")
        void passesUnmappedCategory() {
            // 주유소는 사전 어느 규칙에도 걸리지 않는다. 모르는 것을 불일치로 취급하면
            // 실존하는 장소가 이유 없이 탈락한다(4-4의 "통과시키되 표시한다").
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(
                    new NaverPlace("경주주유소", "자동차>주유소", "경북 경주시 포석로 1", "", "",
                        35.83, 129.21, 1)))));

            assertThat(source.fetch("황리단길", List.of(), SlotType.CAFE, null, null, null).block().candidates())
                .hasSize(1);
        }

        @Test
        @DisplayName("anchor 좌표가 없으면 거리를 비운다 — 모르는 것을 0으로 적지 않는다")
        void leavesDistanceNullWithoutAnchor() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(place("커피플레이스", 35.83, 129.21, 1)))));

            assertThat(source.fetch("황리단길", List.of(), SlotType.CAFE, null, null, null).block()
                .candidates().get(0).distanceKm()).isNull();
        }

        @Test
        @DisplayName("권역에서 상한을 넘게 떨어진 후보는 탈락한다 (이슈 #134)")
        void dropsPlacesTooFarFromAnchor() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(
                    place("목포 어딘가", FAR_LAT, ANCHOR_LON, 1),
                    place("커피플레이스", NEAR_LAT, ANCHOR_LON, 2)))));

            CandidateBatch batch =
                source.fetch("황리단길", List.of(), SlotType.CAFE, null, ANCHOR_LAT, ANCHOR_LON).block();

            assertThat(batch.candidates()).extracting(PlaceCandidate::name)
                .containsExactly("커피플레이스");
        }

        @Test
        @DisplayName("전부 권역 밖이면 EMPTY 다 — 실패가 아니다")
        void allTooFarBecomesEmpty() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(place("목포 어딘가", FAR_LAT, ANCHOR_LON, 1)))));

            assertThat(source
                .fetch("황리단길", List.of(), SlotType.CAFE, null, ANCHOR_LAT, ANCHOR_LON).block()
                .outcome()).isEqualTo(CandidateOutcome.EMPTY);
        }

        @Test
        @DisplayName("넓은 권역의 정상 후보는 자르지 않는다 — 제주 실측 35.76km 가 살아야 한다")
        void keepsWideRegionCandidate() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(place("먼 카페", WIDE_LAT, ANCHOR_LON, 1)))));

            assertThat(source
                .fetch("황리단길", List.of(), SlotType.CAFE, null, ANCHOR_LAT, ANCHOR_LON).block()
                .candidates()).extracting(PlaceCandidate::name).containsExactly("먼 카페");
        }

        @Test
        @DisplayName("anchor 좌표가 없으면 먼 후보도 살린다 — 모르는 것을 이탈로 판정하지 않는다")
        void keepsFarPlaceWhenAnchorUnknown() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(place("목포 어딘가", FAR_LAT, ANCHOR_LON, 1)))));

            assertThat(source.fetch("황리단길", List.of(), SlotType.CAFE, null, null, null).block()
                .candidates()).hasSize(1);
        }

        /**
         * <b>픽스처 가드다.</b> 상한을 111km 위나 27km 아래로 옮기면 위 테스트들이 조용히
         * 무의미해지는 대신 여기서 먼저 죽는다.
         */
        @Test
        @DisplayName("거리 픽스처가 상한을 사이에 두고 갈라져 있다")
        void distanceFixturesStraddleTheLimit() {
            double wide = GeoUtils.haversineKm(ANCHOR_LAT, ANCHOR_LON, WIDE_LAT, ANCHOR_LON);
            double far = GeoUtils.haversineKm(ANCHOR_LAT, ANCHOR_LON, FAR_LAT, ANCHOR_LON);

            assertThat(wide).isLessThan(SeedDistanceLimit.MAX_ANCHOR_DISTANCE_KM);
            assertThat(far).isGreaterThan(SeedDistanceLimit.MAX_ANCHOR_DISTANCE_KM);
        }
    }

    @Nested
    @DisplayName("실패는 값으로 돌려준다")
    class Failures {

        @Test
        @DisplayName("0건은 EMPTY — 그 지역·슬롯의 데이터가 얇다는 신호다")
        void emptyResult() {
            when(naverLocalClient.searchMono(anyString(), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Empty()));

            assertThat(source.fetch("황리단길", List.of(), SlotType.CAFE, null, null, null).block().outcome())
                .isEqualTo(CandidateOutcome.EMPTY);
        }

        @Test
        @DisplayName("쿼터 초과는 FAILED 로 사유까지 남긴다 — EMPTY 와 뭉치면 지표가 오염된다")
        void quotaExceeded() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Failed(ApiFailureCause.QUOTA_EXCEEDED, "429")));

            CandidateBatch batch = source.fetch("황리단길", List.of(), SlotType.CAFE, null, null, null).block();

            assertThat(batch.outcome()).isEqualTo(CandidateOutcome.FAILED);
            assertThat(batch.cause()).isEqualTo(ApiFailureCause.QUOTA_EXCEEDED);
            assertThat(batch.candidates()).isEmpty();
        }
    }
    @Nested
    @DisplayName("0건일 때 넓혀 다시 묻는다 (이슈 #110)")
    class Fallback {

        @Test
        @DisplayName("권역명이 결과를 주면 다시 묻지 않는다")
        void doesNotRetryWhenFound() {
            when(naverLocalClient.searchMono(eq("황리단길 카페"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Found(List.of(
                    place("카페 A", 35.83, 129.21, 1)))));

            source.fetch("황리단길·대릉원 일대", List.of(cityRung("경주")), SlotType.CAFE, null, null, null).block();

            verify(naverLocalClient, never()).searchMono(eq("경주 카페"), anyInt());
        }

        @Test
        @DisplayName("modifier 쿼리는 다시 묻지 않는다 — 기본이 0건이면 그쪽도 0건일 가능성이 높다")
        void doesNotRetryModifierQuery() {
            when(naverLocalClient.searchMono(anyString(), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Empty()));

            source.fetch("송산리고분군 일대", List.of(anchorRung("무령왕릉"), cityRung("공주")), SlotType.CAFE, StyleTag.ROOFTOP, null, null).block();

            verify(naverLocalClient).searchMono(eq("송산리고분군 루프탑 카페"), anyInt());
            verify(naverLocalClient, never()).searchMono(eq("공주 루프탑 카페"), anyInt());
        }

        @Test
        @DisplayName("호출 실패에는 다시 묻지 않는다 — '없더라'와 '못 물었다'는 다른 사건이다")
        void doesNotRetryOnFailure() {
            when(naverLocalClient.searchMono(anyString(), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Failed(ApiFailureCause.QUOTA_EXCEEDED, "429")));

            CandidateBatch batch =
                source.fetch("송산리고분군 일대", List.of(anchorRung("무령왕릉"), cityRung("공주")), SlotType.CAFE, null, null, null).block();

            assertThat(batch.outcome()).isEqualTo(CandidateOutcome.FAILED);
            verify(naverLocalClient).searchMono(eq("송산리고분군 카페"), anyInt());
            verify(naverLocalClient, never()).searchMono(eq("공주 카페"), anyInt());
        }

        @Test
        @DisplayName("업종 불일치로 전멸한 경우도 다시 묻는다 — 풀 입장에서는 0건인 것이 같다")
        void retriesWhenEveryPlaceIsFilteredOut() {
            when(naverLocalClient.searchMono(eq("송산리고분군 맛집"), anyInt()))
                // 5건이 왔지만 분류가 카페라 MEAL 슬롯에서 전부 탈락한다.
                .thenReturn(Mono.just(new NaverLocalResult.Found(List.of(
                    place("카페 A", 36.45, 127.12, 1)))));
            when(naverLocalClient.searchMono(eq("무령왕릉 맛집"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Empty()));
            when(naverLocalClient.searchMono(eq("공주 맛집"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Empty()));

            source.fetch("송산리고분군 일대", List.of(anchorRung("무령왕릉"), cityRung("공주")), SlotType.MEAL, null, null, null).block();

            verify(naverLocalClient).searchMono(eq("공주 맛집"), anyInt());
        }

        /**
         * 실측 근거: area 질의가 0건이던 4칸 중 <b>3칸이 anchor 에서 살아났다</b>. 그렇게 살아난
         * 후보는 권역 안에 머물러(거리 중앙값 0.61km) day 를 나눈 의미가 유지된다 — 곧장
         * location 으로 넓히면 6.2km 로 벌어진다.
         */
        /**
         * 실측 근거: 1단계만으로는 <b>96칸 중 24%가 3건에 못 미쳤다.</b> 그런 슬롯에서는 Curator 가
         * 3순위를 실존 후보로 채우지 못한다. anchor 로 채운 후보는 거리 중앙값 1.07km 로 1단계
         * (1.20km)와 다르지 않아 밀착도 손해 없이 메울 수 있다.
         */
        @Test
        @DisplayName("area 가 3건에 못 미치면 anchor 로 더 모은다")
        void fillsThinSlotFromAnchor() {
            when(naverLocalClient.searchMono(eq("송산리고분군 카페"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Found(List.of(
                    place("고분군 카페", 36.46, 127.11, 1)))));
            when(naverLocalClient.searchMono(eq("무령왕릉 카페"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Found(List.of(
                    place("루치아의 뜰", 36.45, 127.12, 1),
                    place("커피인터뷰", 36.44, 127.13, 2)))));

            CandidateBatch batch = source.fetch("송산리고분군·박물관 일대",
                List.of(anchorRung("무령왕릉"), cityRung("공주")), SlotType.CAFE, null, null, null).block();

            assertThat(batch.candidates()).extracting(PlaceCandidate::name)
                .containsExactly("고분군 카페", "루치아의 뜰", "커피인터뷰");
            verify(naverLocalClient, never()).searchMono(eq("공주 카페"), anyInt());
        }

        @Test
        @DisplayName("area 가 이미 3건이면 anchor 를 부르지 않는다")
        void leavesFullSlotAlone() {
            when(naverLocalClient.searchMono(eq("황리단길 카페"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Found(List.of(
                    place("카페 A", 35.83, 129.21, 1),
                    place("카페 B", 35.84, 129.22, 2),
                    place("카페 C", 35.85, 129.23, 3)))));

            source.fetch("황리단길·대릉원 일대",
                List.of(anchorRung("대릉원"), cityRung("경주")), SlotType.CAFE, null, null, null).block();

            verify(naverLocalClient).searchMono(eq("황리단길 카페"), anyInt());
            verify(naverLocalClient, times(1)).searchMono(anyString(), anyInt());
        }

        /**
         * <b>하한선은 anchor 단계까지만이다.</b> location 으로 채우면 거리 중앙값이 6.34km 로
         * 다섯 배가 되어 day 를 권역으로 나눈 의미가 사라진다 — 그래서 "없는 것보다 낫다"가
         * 성립하는 0건에만 쓴다.
         */
        @Test
        @DisplayName("anchor 까지 모아도 3건이 안 되면 location 으로는 채우지 않는다")
        void doesNotFillFromLocation() {
            when(naverLocalClient.searchMono(eq("송산리고분군 카페"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Found(List.of(
                    place("고분군 카페", 36.46, 127.11, 1)))));
            when(naverLocalClient.searchMono(eq("무령왕릉 카페"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Found(List.of(
                    place("루치아의 뜰", 36.45, 127.12, 1)))));

            CandidateBatch batch = source.fetch("송산리고분군·박물관 일대",
                List.of(anchorRung("무령왕릉"), cityRung("공주")), SlotType.CAFE, null, null, null).block();

            assertThat(batch.candidates()).hasSize(2);
            verify(naverLocalClient, never()).searchMono(eq("공주 카페"), anyInt());
        }

        @Test
        @DisplayName("겹치는 장소는 합치고 seedRank 는 가까운 질의의 것이 남는다")
        void keepsSeedRankOfTheNarrowerQuery() {
            when(naverLocalClient.searchMono(eq("송산리고분군 카페"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Found(List.of(
                    place("루치아의 뜰", 36.45, 127.12, 1)))));
            when(naverLocalClient.searchMono(eq("무령왕릉 카페"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Found(List.of(
                    place("루치아의 뜰", 36.45, 127.12, 4),
                    place("커피인터뷰", 36.44, 127.13, 5)))));

            CandidateBatch batch = source.fetch("송산리고분군·박물관 일대",
                List.of(anchorRung("무령왕릉"), cityRung("공주")), SlotType.CAFE, null, null, null).block();

            assertThat(batch.candidates()).extracting(PlaceCandidate::name)
                .containsExactly("루치아의 뜰", "커피인터뷰");
            assertThat(batch.candidates().getFirst().seedRank()).isEqualTo(1);
            // 순위와 단계는 한 쌍이다 — 좁은 질의의 1위에 넓은 질의의 단계가 붙으면
            // 이슈 #113 이 없애려던 오해가 반대 방향으로 생긴다.
            assertThat(batch.candidates().getFirst().seedScope()).isEqualTo(SeedScope.AREA);
            assertThat(batch.candidates().getLast().seedScope()).isEqualTo(SeedScope.ANCHOR);
        }

        @Test
        @DisplayName("area 가 0건이면 location 보다 anchor 를 먼저 물어본다")
        void triesAnchorBeforeLocation() {
            when(naverLocalClient.searchMono(eq("송산리고분군 카페"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Empty()));
            when(naverLocalClient.searchMono(eq("무령왕릉 카페"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Found(List.of(
                    place("루치아의 뜰", 36.45, 127.12, 1)))));

            CandidateBatch batch = source.fetch("송산리고분군·박물관 일대",
                List.of(anchorRung("무령왕릉"), cityRung("공주")), SlotType.CAFE, null, null, null).block();

            assertThat(batch.candidates()).extracting(PlaceCandidate::name)
                .containsExactly("루치아의 뜰");
            verify(naverLocalClient, never()).searchMono(eq("공주 카페"), anyInt());
        }

        @Test
        @DisplayName("anchor 로도 0건이면 그때 location 까지 내려간다")
        void fallsThroughToLocation() {
            when(naverLocalClient.searchMono(eq("원도심 관광명소"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Empty()));
            when(naverLocalClient.searchMono(eq("순천부읍성 관광명소"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Empty()));
            when(naverLocalClient.searchMono(eq("순천 관광명소"), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Found(List.of(
                    attraction("순천만습지", 34.88, 127.50, 1)))));

            CandidateBatch batch = source.fetch("원도심·문화의거리 일대",
                List.of(anchorRung("순천부읍성"), cityRung("순천")), SlotType.ATTRACTION, null, null, null).block();

            assertThat(batch.candidates()).extracting(PlaceCandidate::name)
                .containsExactly("순천만습지");
            // 이 후보의 seedRank 1 은 "순천 전역 1위"다 — 그 사실이 값으로 남아야
            // 목록에서 권역 1위와 구별된다(이슈 #113).
            assertThat(batch.candidates().getFirst().seedScope()).isEqualTo(SeedScope.LOCATION);
            assertThat(batch.candidates().getFirst().fromCityWideQuery()).isTrue();
        }

        @Test
        @DisplayName("anchor 가 정규화 결과와 같으면 건너뛴다 — 관측상 60%가 이 경우다")
        void skipsAnchorWhenItRepeatsTheAreaQuery() {
            when(naverLocalClient.searchMono(anyString(), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Empty()));

            source.fetch("안목해변·송정동 일대", List.of(anchorRung("안목해변"), cityRung("강릉")),
                SlotType.CAFE, null, null, null).block();

            verify(naverLocalClient).searchMono(eq("안목해변 카페"), anyInt());
            verify(naverLocalClient).searchMono(eq("강릉 카페"), anyInt());
            verify(naverLocalClient, times(2)).searchMono(anyString(), anyInt());
        }

        @Test
        @DisplayName("정규화 결과가 이미 넓은 지명과 같으면 다시 묻지 않는다 — 같은 쿼리를 두 번 던지는 셈이다")
        void doesNotRetryWhenQueryWouldRepeat() {
            when(naverLocalClient.searchMono(anyString(), anyInt()))
                .thenReturn(Mono.just(new NaverLocalResult.Empty()));

            source.fetch("공주 일대", List.of(anchorRung("무령왕릉"), cityRung("공주")), SlotType.CAFE, null, null, null).block();

            verify(naverLocalClient).searchMono(eq("공주 카페"), anyInt());
        }

        /**
         * <b>이슈 #134 공주 사건의 회귀 테스트다.</b>
         *
         * <p>실측에서 {@code "주말농장 맛집"}은 12건을 돌려줬는데 <b>전부 공주 밖</b>이었고(최소
         * 48km), 그 5건이 정원을 채워 {@code anchor} 단계가 아예 발동하지 않았다. 그렇게 들어온
         * 칠곡 식당이 day 하나를 무너뜨렸다 — 두 식사 사이 이동 9시간 25분.
         *
         * <p>거리 필터를 {@code toCandidates} 안에 두면 <b>재질의 조건이 자동으로 "권역 안 후보
         * 수"를 세게 되어</b> 이 사건이 풀린다. 그 인과를 증명하는 유일한 테스트다 —
         * {@code retriesWhenEveryPlaceIsFilteredOut}이 분류 불일치로 같은 메커니즘을 이미 고정하고
         * 있고, 여기서는 거리 축으로 성립하는지를 본다.
         */
        @Test
        @DisplayName("후보가 전부 권역 밖이면 anchor 로 다시 묻는다 — 이슈 #134 공주 사건")
        void retriesWhenEveryCandidateIsOutOfRegion() {
            when(naverLocalClient.searchMono(eq("주말농장 맛집"), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(
                    restaurant("동명주말농장식당", CHILGOK_LAT, CHILGOK_LON, 1)))));
            when(naverLocalClient.searchMono(eq("무령왕릉 맛집"), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(
                    restaurant("곰골식당", GOMGOL_LAT, GOMGOL_LON, 1)))));

            CandidateBatch batch = source.fetch("주말농장 일대",
                List.of(anchorRung("무령왕릉"), cityRung("공주")), SlotType.MEAL, null,
                GONGJU_LAT, GONGJU_LON).block();

            assertThat(batch.candidates()).extracting(PlaceCandidate::name)
                .containsExactly("곰골식당");
            verify(naverLocalClient).searchMono(eq("무령왕릉 맛집"), anyInt());
        }

        @Test
        @DisplayName("권역 안 후보가 충분하면 anchor 를 부르지 않는다 — 필터 과발동 대조군")
        void doesNotRetryWhenNearCandidatesAreEnough() {
            when(naverLocalClient.searchMono(eq("황리단길 카페"), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(
                    place("카페 A", NEAR_LAT, ANCHOR_LON, 1),
                    place("카페 B", NEAR_LAT, ANCHOR_LON, 2),
                    place("카페 C", WIDE_LAT, ANCHOR_LON, 3)))));

            source.fetch("황리단길·대릉원 일대", List.of(anchorRung("대릉원"), cityRung("경주")),
                SlotType.CAFE, null, ANCHOR_LAT, ANCHOR_LON).block();

            verify(naverLocalClient, times(1)).searchMono(anyString(), anyInt());
        }
    }

    @Nested
    @DisplayName("탈락 사유를 메트릭으로 올린다 (이슈 #134)")
    class Observability {

        @Test
        @DisplayName("권역 이탈 건수를 사유별로 센다")
        void countsOutOfRegionDropsAsMetric() {
            // 폴백 없는 단일 질의 경로에서만 단언한다 — 폴백이 도는 판에서는 단계마다
            // 발화하므로 호출 횟수 단언이 취약해진다.
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(
                    place("멀리 1", FAR_LAT, ANCHOR_LON, 1),
                    place("멀리 2", FAR_LAT, ANCHOR_LON, 2),
                    place("커피플레이스", NEAR_LAT, ANCHOR_LON, 3)))));

            source.fetch("황리단길", List.of(), SlotType.CAFE, null, ANCHOR_LAT, ANCHOR_LON).block();

            verify(metrics).candidateDropped(AiCourseMetrics.SOURCE_NAVER_LOCAL,
                CandidateDropReason.OUT_OF_REGION, 2);
        }

        @Test
        @DisplayName("기존 두 사유도 함께 센다 — 셋 중 하나만 관측 가능한 비대칭을 만들지 않는다")
        void countsExistingDropReasonsToo() {
            when(naverLocalClient.searchMono(anyString(), anyInt())).thenReturn(Mono.just(
                new NaverLocalResult.Found(List.of(
                    place("좌표없음", null, null, 1),
                    restaurant("카페 자리에 한식집", ANCHOR_LAT, ANCHOR_LON, 2)))));

            source.fetch("황리단길", List.of(), SlotType.CAFE, null, ANCHOR_LAT, ANCHOR_LON).block();

            verify(metrics).candidateDropped(AiCourseMetrics.SOURCE_NAVER_LOCAL,
                CandidateDropReason.NO_COORDINATES, 1);
            verify(metrics).candidateDropped(AiCourseMetrics.SOURCE_NAVER_LOCAL,
                CandidateDropReason.CATEGORY_MISMATCH, 1);
        }
    }
}
