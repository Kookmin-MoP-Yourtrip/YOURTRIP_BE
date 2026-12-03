package backend.yourtrip.global.ai.candidate;

import backend.yourtrip.global.ai.AiCourseMetrics;
import backend.yourtrip.global.ai.route.GeoUtils;
import backend.yourtrip.global.ai.route.SlotType;
import backend.yourtrip.global.naver.NaverLocalClient;
import backend.yourtrip.global.naver.NaverLocalResult;
import backend.yourtrip.global.naver.NaverPlace;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 네이버 지역검색 시더를 후보로 바꾸는 어댑터 — <b>전 슬롯의 인기 축</b> (ROADMAP 5-8).
 *
 * <p><b>호출 하나 = 반환 하나다.</b> 여러 쿼리를 묶어 던지거나 병렬로 돌리는 것은 이 클래스가
 * 하지 않는다 — 병렬화·데드라인·집계는 {@code CandidateRetrievalStage}의 일이고, 여기는 "쿼리
 * 하나를 후보 목록으로 바꾼다"만 안다. 그래야 스텁 테스트가 쿼리 단위로 단순해진다.
 *
 * <p><b>카카오로 다시 묻지 않는다.</b> 지역검색 응답에 좌표·주소·카테고리가 이미 들어 있으므로
 * 그대로 그라운딩 데이터로 쓴다 — 상호명으로 카카오에 다시 사러 가는 것은 후보가 전부
 * 파라메트릭이라 좌표를 얻을 곳이 카카오뿐이던 시절의 잔재다(설계).
 *
 * <p><b>탈락 집계는 여기서 직접 올린다</b>(이슈 #134). 5-6이 세운 "순수 클래스는 집계를 값으로
 * 돌려주고 레지스트리는 호출자가 만진다"는 관례는 {@code CuratedChoiceValidator} 같은 순수 함수에
 * 대한 것이고, 이쪽은 {@code @Component}로 외부 클라이언트를 부르는 어댑터다. 스테이지까지 값을
 * 실어 나르면 <b>데드라인에 잘린 호출의 탈락이 구조적으로 누락된다</b> —
 * {@code CandidateRetrievalStage}는 끝난 호출만 거두기 때문이다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class NaverLocalSeedSource {

    private final NaverLocalClient naverLocalClient;
    private final AiCourseMetrics metrics;

    /**
     * 후보 하나의 검색 단계. <b>지명이 넓어질수록 쓰는 기준이 엄격해진다.</b>
     *
     * @param area           넓혀서 물어볼 지명({@code anchor} 또는 사용자가 입력한 여행지)
     * @param minCandidates  현재 확보한 후보가 이 수에 못 미칠 때만 이 단계를 탄다.
     *                       {@code anchor}는 3(Curator가 슬롯당 3개를 고른다), {@code location}은
     *                       1(0건일 때만) — <b>근거는 실측이다.</b> anchor 로 채운 후보는 거리
     *                       중앙값 1.07km 로 1단계(1.20km)와 다르지 않은데, location 으로 채우면
     *                       6.34km 로 다섯 배가 되어 day 를 권역으로 나눈 의미가 사라진다
     * @param scope          이 단계에서 얻은 후보에 새길 지명 단계(이슈 #113). <b>여기서 실어 주지
     *                       않으면 도시 전역 질의의 1위가 권역 안 1위와 구별되지 않는다</b>
     */
    public record Fallback(String area, int minCandidates, SeedScope scope) {

        public Fallback {
            if (minCandidates < 1) {
                throw new IllegalArgumentException(
                    "minCandidates는 1 이상이어야 한다(1이면 0건일 때만): " + minCandidates);
            }
            if (scope == null) {
                throw new IllegalArgumentException(
                    "scope는 필수다 — 이 단계에서 온 후보를 나중에 구별할 유일한 통로다");
            }
        }
    }

    /**
     * {@code "{검색 가능한 지명} [{modifier}] {searchHint}"}로 물어 상위 5건을 후보로 만든다.
     * 권역 라벨을 지명으로 줄이는 것은 {@link AreaQueryNormalizer}다(이슈 #110).
     *
     * <h2>후보가 모자라면 지명을 넓혀 가며 <b>더 모은다</b></h2>
     * 표기 정규화만으로는 <b>상권이 없는 지명이 권역명일 때</b> 살아나지 않는다 — 실측에서
     * {@code 송산리 고분군} 권역의 MEAL·CAFE 가 0건이었다. 게다가 0건은 아니어도 <b>3건에 못 미치는
     * 칸이 24%</b>였는데, 그런 슬롯에서는 Curator 가 3순위를 실존 후보로 채우지 못한다.
     *
     * <p><b>단계마다 기준이 다르다.</b> {@code anchor}는 3건에 못 미치면 타고, {@code location}은
     * 0건일 때만 탄다({@link Fallback#minCandidates()}). 넓은 지명일수록 데려오는 후보가 멀어지기
     * 때문이다 — anchor 추가분 1.07km 대 location 추가분 6.34km.
     *
     * <p><b>어느 단계에서 왔는지는 후보에 새겨 나간다</b>({@link SeedScope}, 이슈 #113). 단계마다
     * 자기 응답 안에서 {@code seedRank}를 새로 낳으므로, 이 값이 없으면 도시 전역 질의의 1위가
     * 권역 안 1위와 같은 얼굴로 Curator 목록에 실린다.
     *
     * <p><b>겹치는 장소는 {@link CandidateMerger#dedupeWithinSource}가 합친다.</b> 앞 단계를 먼저
     * 넣으므로 <b>{@code seedRank}와 {@code seedScope}는 좁은 지명의 것이 남고</b>
     * {@code styleTags}는 합집합이 된다 — "먼저 만난 쪽이 이긴다"가 곧 "가까운 질의의 순위가
     * 남는다"가 되게 하는 순서다.
     *
     * <h2>여기서 세는 것은 <b>권역 안</b> 후보 수다 (이슈 #134)</h2>
     * {@link SeedDistanceLimit}의 판정이 {@code toCandidates}에서 이미 끝나므로, 아래 재질의 조건
     * ({@code merged.size() >= minCandidates})이 자동으로 <b>거리 상한을 통과한 후보만</b> 센다.
     * 별도의 거리 분기가 없는 것은 빠뜨린 것이 아니라 이 순서의 결과다.
     *
     * <p><b>이것이 이슈 #134의 사고를 푸는 지점이다.</b> 공주 {@code 주말농장} 질의는 12건을
     * 돌려줬는데 전부 공주 밖(최소 48km)이었고, 그 5건이 정원을 채워 {@code anchor} 단계가 아예
     * 발동하지 않았다. 필터가 앞에 있으면 그 12건이 0건이 되어 {@code 무령왕릉} 질의로 넘어가는데,
     * 실측에서 그쪽 후보는 <b>전부 1.53km 이내</b>였다.
     *
     * @param fallbacks 0건이거나 모자랄 때 차례로 시도할 단계. <b>{@code anchor} → {@code location}
     *                  순서</b>로 넣는다. 이미 물어본 지명은 건너뛴다(관측 30쌍 중 18쌍이 정규화
     *                  결과와 {@code anchor}가 같아, 그대로 두면 같은 질의를 두 번 던진다).
     *                  비어 있으면 재질의하지 않는다
     * @param modifier  스타일 수식어. <b>null이 아니면 재질의하지 않는다</b> — 부가 축이라 기본이
     *                  모자라면 그쪽도 모자랄 가능성이 높고, 전부 재질의하면 호출만 배로 늘어난다
     * @param anchorLatitude 권역 중심 좌표. null이면 {@code distanceKm}을 채우지 않는다
     */
    public Mono<CandidateBatch> fetch(String area, List<Fallback> fallbacks, SlotType slotType,
        StyleTag modifier, Double anchorLatitude, Double anchorLongitude) {
        return search(area, fallbacks, slotType, modifier, anchorLatitude, anchorLongitude)
            .map(BaseSeed::batch);
    }

    /**
     * 기본 질의(수식어 없음)의 결과와 <b>첫 응답이 꽉 찼는지</b> (이슈 #179).
     *
     * <p>스테이지가 이 값으로 같은 슬롯의 수식어 질의를 보낼지 정한다. 질의 감사(기준선 30요청)에서
     * 기본 질의 첫 응답이 5건에 못 미친 칸의 수식어 질의는 <b>100회 중 새 후보 0건</b>이었다 —
     * 데이터가 얇은 권역에서는 수식어를 붙여도 기본 질의가 이미 찾은 곳만 다시 나온다.
     *
     * <p><b>필터 전 건수로 판단한다.</b> 업종·거리 필터 뒤의 수는 "우리가 버린 것"까지 섞여, 네이버가
     * 그 권역에 데이터를 얼마나 갖고 있는지를 말하지 못한다. 재질의 결과도 보지 않는다 — 넓힌 지명의
     * 결과는 이 권역의 두께가 아니다.
     */
    public Mono<BaseSeed> fetchBase(String area, List<Fallback> fallbacks, SlotType slotType,
        Double anchorLatitude, Double anchorLongitude) {
        return search(area, fallbacks, slotType, null, anchorLatitude, anchorLongitude);
    }

    /**
     * @param fullPage 첫 응답이 {@link NaverLocalClient#MAX_DISPLAY}건을 꽉 채웠다 — 그 권역에 이
     *                 업종 데이터가 한 페이지 넘게 있다는 신호다
     */
    public record BaseSeed(CandidateBatch batch, boolean fullPage) {
    }

    /**
     * 기본 질의 1회 + 필요하면 재질의 캐스케이드.
     *
     * <p>{@code Mono.defer}로 감싸 <b>구독할 때마다 새 {@code asked} 집합</b>을 쓴다. 조립 시점에
     * 만들면 같은 Mono 를 두 번 구독했을 때 두 번째가 첫 번째의 기록을 보고 재질의를 건너뛴다.
     */
    private Mono<BaseSeed> search(String area, List<Fallback> fallbacks, SlotType slotType,
        StyleTag modifier, Double anchorLatitude, Double anchorLongitude) {
        return Mono.defer(() -> {
            Set<String> asked = new LinkedHashSet<>();
            String primary = AreaQueryNormalizer.toSearchTerm(area);
            markAsked(asked, primary);

            return searchOnce(primary, slotType, modifier, SeedScope.AREA,
                anchorLatitude, anchorLongitude).flatMap(first -> {
                    CandidateBatch batch = first.batch();
                    boolean fullPage = first.returned() >= NaverLocalClient.MAX_DISPLAY;
                    if (modifier != null || batch.outcome() == CandidateOutcome.FAILED
                        || fallbacks == null || fallbacks.isEmpty()) {
                        // FAILED 는 "물어보지 못했다"라 재질의 대상이 아니다 — "물어봤는데 없더라"와
                        // 다른 사건이고, 여기에 재질의를 걸면 네이버 장애 때 호출만 배로 늘어난다(4-1).
                        return Mono.just(new BaseSeed(batch, fullPage));
                    }
                    Widening widening = new Widening(area, fallbacks, slotType, asked,
                        anchorLatitude, anchorLongitude);
                    return widen(widening, 0,
                        CandidateMerger.dedupeWithinSource(batch.candidates()))
                        .map(merged -> new BaseSeed(CandidateBatch.of(merged), fullPage));
                });
        });
    }

    /** 재질의 캐스케이드 내내 변하지 않는 값. 재귀 호출마다 인자를 여섯 개씩 넘기지 않으려는 묶음이다. */
    private record Widening(String area, List<Fallback> fallbacks, SlotType slotType,
                            Set<String> asked, Double anchorLatitude, Double anchorLongitude) {
    }

    /**
     * {@code index}번째 단계부터 재질의한다. <b>앞 질의의 결과로 다음 질의 여부를 정하므로</b> 병렬로
     * 던지지 않고 {@code flatMap}으로 잇는다 — 동기 시절 반복문의 {@code break}·{@code continue}가
     * 각각 "현재 값으로 끝내기"·"다음 index 로 넘어가기"가 된다.
     *
     * <p>재질의에는 수식어가 붙지 않는다. 수식어 질의는 위에서 이미 재질의 없이 끝났다.
     */
    private Mono<List<PlaceCandidate>> widen(Widening w, int index,
        List<PlaceCandidate> merged) {
        if (index >= w.fallbacks().size()) {
            return Mono.just(merged);
        }
        Fallback fallback = w.fallbacks().get(index);
        if (merged.size() >= fallback.minCandidates()) {
            return Mono.just(merged);
        }
        String term = AreaQueryNormalizer.toSearchTerm(fallback.area());
        if (!markAsked(w.asked(), term)) {
            return widen(w, index + 1, merged);
        }
        log.debug("권역 '{}' 의 {} 후보가 {}건뿐이라 '{}' 로 더 모은다",
            w.area(), w.slotType(), merged.size(), term);

        return searchOnce(term, w.slotType(), null, fallback.scope(),
            w.anchorLatitude(), w.anchorLongitude()).flatMap(searched -> {
                CandidateBatch next = searched.batch();
                if (next.outcome() == CandidateOutcome.FAILED) {
                    // 여기까지 모은 것은 살린다. 실패를 돌려주면 앞 단계의 성과까지 버리게 된다.
                    log.debug("'{}' 재질의가 실패했다 — 지금까지 모은 {}건으로 진행한다",
                        term, merged.size());
                    return Mono.just(merged);
                }
                return widen(w, index + 1,
                    CandidateMerger.dedupeWithinSource(concat(merged, next.candidates())));
            });
    }

    /**
     * 아직 안 물어본 지명이면 표시하고 {@code true}.
     *
     * <p>공백과 대소문자를 무시하고 비교한다 — {@code 송산리 고분군}과 {@code 송산리고분군}은 같은
     * 곳을 가리키므로 둘 다 던질 이유가 없다.
     */
    private static boolean markAsked(Set<String> asked, String term) {
        if (term == null || term.isBlank()) {
            return false;
        }
        return asked.add(term.replace(" ", "").toLowerCase(Locale.ROOT));
    }

    private static List<PlaceCandidate> concat(List<PlaceCandidate> left,
        List<PlaceCandidate> right) {
        List<PlaceCandidate> all = new ArrayList<>(left.size() + right.size());
        all.addAll(left);
        all.addAll(right);
        return all;
    }

    /** 질의 한 번의 결과와 <b>필터 전에</b> 네이버가 돌려준 건수. */
    private record Searched(CandidateBatch batch, int returned) {
    }

    private Mono<Searched> searchOnce(String area, SlotType slotType, StyleTag modifier,
        SeedScope scope, Double anchorLatitude, Double anchorLongitude) {
        String query = buildQuery(area, slotType, modifier);
        return naverLocalClient.searchMono(query, NaverLocalClient.MAX_DISPLAY)
            .map(result -> switch (result) {
                case NaverLocalResult.Found found -> new Searched(CandidateBatch.of(toCandidates(
                    found.places(), slotType, modifier, scope, anchorLatitude, anchorLongitude)),
                    found.places().size());
                case NaverLocalResult.Empty ignored -> new Searched(CandidateBatch.empty(), 0);
                case NaverLocalResult.Failed failed ->
                    new Searched(CandidateBatch.failed(failed.cause()), 0);
            });
    }

    /**
     * 검색어 조립. <b>어순은 4-3 실측(3라운드·122회)으로 확정한 표기를 그대로 쓴다</b> —
     * {@code "황리단길 루프탑 카페"}처럼 수식어가 슬롯 힌트 앞에 온다.
     *
     * <p><b>{@code area}를 그대로 붙이지 않는다.</b> Planner가 내는 권역 라벨은 사람이 읽는
     * 문자열이라({@code "황리단길·대릉원 일대"}) 그대로 검색하면 <b>0건이 된다</b> — 실측에서
     * 12권역 × 3슬롯의 95%가 빈 결과였다(이슈 #110). {@link AreaQueryNormalizer}가 검색 가능한
     * 지명으로 줄인다. <b>{@code PlannerDayPlan.area} 필드 자체는 바꾸지 않는다</b> — Curator
     * 프롬프트와 로그가 읽는 값이라 사람이 읽는 형태로 남아야 한다.
     */
    static String buildQuery(String area, SlotType slotType, StyleTag modifier) {
        StringBuilder query = new StringBuilder();
        String searchTerm = AreaQueryNormalizer.toSearchTerm(area);
        if (searchTerm != null && !searchTerm.isBlank()) {
            query.append(searchTerm).append(' ');
        }
        if (modifier != null) {
            modifier.searchTerm().ifPresent(term -> query.append(term).append(' '));
        }
        return query.append(slotType.getSearchHint()).toString();
    }

    private List<PlaceCandidate> toCandidates(List<NaverPlace> places, SlotType slotType,
        StyleTag modifier, SeedScope scope, Double anchorLatitude, Double anchorLongitude) {
        List<PlaceCandidate> candidates = new ArrayList<>(places.size());
        int withoutCoordinates = 0;
        int categoryMismatched = 0;
        int outOfRegion = 0;
        for (NaverPlace place : places) {
            // 좌표 없는 후보는 풀에 넣어봐야 RouteOptimizer 에 못 들어간다. 거르는 책임이
            // 소스에 있다는 것이 PlaceCandidate 의 계약이다.
            if (!place.hasCoordinates()) {
                withoutCoordinates++;
                continue;
            }
            // 슬롯 힌트로 물었는데 다른 업종이 온 경우(5-3). 풀에 넣으면 Curator 입력 토큰만
            // 먹고, 골라지면 "카페 자리에 주유소"가 된다. 매핑에 없는 분류는 통과시킨다 —
            // 하드 드롭은 매핑이 아는 것에만 건다(4-4).
            if (!NaverCategoryMapper.isCompatibleWith(place.category(), slotType)) {
                categoryMismatched++;
                continue;
            }
            // 권역에서 상한을 넘게 떨어진 후보(이슈 #134). 시더는 텍스트 검색이라 질의가 지역
            // 한정자를 잃으면 전국이 딸려 온다. 판정을 맨 뒤에 두는 것이 의도다 — 그래야 이
            // 집계가 "그 밖에는 멀쩡했는데 순전히 멀어서 떨어진 후보"를 뜻한다.
            Double distanceKm = distanceKm(place, anchorLatitude, anchorLongitude);
            if (SeedDistanceLimit.isOutOfRegion(distanceKm)) {
                outOfRegion++;
                continue;
            }
            candidates.add(new PlaceCandidate(
                CandidateSourceType.SEEDED,
                place.name(),
                place.bestAddress(),
                place.latitude(),
                place.longitude(),
                slotType,
                // 스타일 쿼리에서 왔다는 것은 "검색이 그렇게 주장했다"는 힌트일 뿐 검증된
                // 속성이 아니다. 그 검증을 맡을 자리였던 4층은 V1에서 빠졌다.
                modifier == null ? Set.of() : Set.of(modifier),
                place.seedRank(),
                // 순위와 한 쌍이다 — 어느 질의의 순위인지를 여기서 새겨야 뒤에서 구별된다.
                scope,
                modifier,
                distanceKm,
                place.category()));
        }
        // 로그는 로컬 디버깅용으로 남기되 메트릭을 함께 올린다 — 운영 프로필은 INFO 라
        // 이 로그가 나오지 않아, 로그만으로는 운영에서 관측이 0이다(이슈 #134).
        if (withoutCoordinates > 0 || categoryMismatched > 0 || outOfRegion > 0) {
            log.debug("네이버 후보 제외: slot={}, 좌표없음={}건, 분류불일치={}건, 권역이탈={}건",
                slotType, withoutCoordinates, categoryMismatched, outOfRegion);
        }
        metrics.candidateDropped(AiCourseMetrics.SOURCE_NAVER_LOCAL,
            CandidateDropReason.NO_COORDINATES, withoutCoordinates);
        metrics.candidateDropped(AiCourseMetrics.SOURCE_NAVER_LOCAL,
            CandidateDropReason.CATEGORY_MISMATCH, categoryMismatched);
        metrics.candidateDropped(AiCourseMetrics.SOURCE_NAVER_LOCAL,
            CandidateDropReason.OUT_OF_REGION, outOfRegion);
        return candidates;
    }

    private static Double distanceKm(NaverPlace place, Double anchorLatitude,
        Double anchorLongitude) {
        if (anchorLatitude == null || anchorLongitude == null) {
            return null;
        }
        return GeoUtils.haversineKm(anchorLatitude, anchorLongitude,
            place.latitude(), place.longitude());
    }
}
