package backend.yourtrip.global.ai.pipeline;

import backend.yourtrip.global.ai.candidate.CandidateMatcher;
import backend.yourtrip.global.ai.candidate.CandidatePool;
import backend.yourtrip.global.ai.candidate.PlaceCandidate;
import backend.yourtrip.global.ai.route.SlotType;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;

/**
 * Curator가 비운 슬롯을 <b>후보 목록에서 결정론적으로 채운다</b> (ROADMAP 7-3).
 *
 * <p>설계의 degrade 표가 "Curator 일부/전 day 실패 → 정렬된 목록의 상위 3개"라고 규정한 자리다.
 * LLM을 다시 부르지 않는다 — 이 폴백이 발동한 상황은 대개 LLM이 느리거나 죽은 상황이고,
 * 거기서 같은 것을 한 번 더 부르면 남은 예산만 태운다.
 *
 * <h2>슬롯 구조를 다시 만들지 않는다</h2>
 * {@code CuratedChoiceValidator}가 이미 <b>Planner의 자리 구성 그대로</b> {@code CuratedSlot}을
 * 만들어 두고, 선택이 없는 자리는 빈 {@code choices}로 남긴다(그 코드의 주석이 "7-3의 결정론적
 * 채움이 그 자리를 메운다"고 지목한다). 그래서 여기서 {@code PlannerPlan}을 다시 받아 자리를
 * 재구성하면 <b>같은 책임을 두 곳이 갖게 된다</b> — 이 함수는 자리 구성이 아니라 <b>빈 자리의
 * 내용물</b>만 소유한다.
 *
 * <h2>외부 호출을 늘리지 않는다</h2>
 * 채워 넣는 후보는 전부 {@code SEEDED}·{@code LISTED}라 좌표·주소를 코드가 승계한다 —
 * {@code GroundingStage}에서 <b>카카오를 한 번도 부르지 않고</b> 통과한다. 폴백이 장애 상황에서
 * 오히려 외부 호출을 늘리는 흔한 실수를 구조적으로 피한다.
 *
 * <h2>후보마저 없으면 빈 채로 둔다</h2>
 * 설계는 여기서 카카오 카테고리 검색으로 한 번 더 보충하라고 했으나 <b>보류했다</b> —
 * 5-9 실측에서 빈 슬롯이 0%였다. 같은 이유로 "0건일 때만 카카오" 폴백이 이미 조건 미발동으로
 * 기각된 선례가 있고(5-9), 발동하지 않는 경로는 테스트로만 살아 있게 된다.
 *
 * <h2>집계를 값으로 돌려준다</h2>
 * 순수 함수로 남기 위해 {@code MeterRegistry}를 만지지 않고 {@link Filled#slotCounts()}로
 * 넘긴다 — 6-7의 {@code CuratedChoiceValidator}가 강등 집계에 대해 세운 패턴 그대로다.
 * 기록은 호출자인 {@code AiCoursePipeline}이 한다.
 */
@Slf4j
public final class DeterministicCuration {

    /**
     * 슬롯당 채우는 최대 개수. {@code CuratedChoiceValidator}의 같은 상수와 맞춘 값이다 —
     * 후보 3개는 1순위가 그라운딩에서 탈락했을 때 2·3순위가 승격하기 위한 것이라, 폴백으로
     * 채운 자리도 같은 여유를 가져야 한다.
     */
    static final int MAX_CHOICES = 3;

    private DeterministicCuration() {
    }

    /**
     * 채움 결과와 슬롯 집계.
     *
     * @param slotCounts {@link SlotFillOutcome}별 슬롯 수. <b>세 값이 전체를 나누므로 분모를 따로
     *                   들고 다닐 필요가 없다</b> — 이 맵의 합이 곧 전체 슬롯 수다
     */
    public record Filled(List<CuratedDay> days, Map<SlotFillOutcome, Integer> slotCounts) {

        public Filled {
            days = days == null ? List.of() : List.copyOf(days);
            slotCounts = slotCounts == null ? Map.of() : Map.copyOf(slotCounts);
        }

        /** 폴백이 채운 슬롯 수. 0이면 Curator가 자기 몫을 다 했다는 뜻이다. */
        public int fallbackSlots() {
            return slotCounts.getOrDefault(SlotFillOutcome.FALLBACK, 0);
        }
    }

    /**
     * 선택이 비어 있는 슬롯만 후보 목록에서 채우되, <b>한 후보를 한 슬롯에만</b> 준다.
     *
     * <p>목록 순서를 그대로 쓰는 것은 그대로다 — 5-8이 이미 사전식으로 정렬해 시드 그룹을 앞에
     * 뒀으므로 앞에서부터 고르면 자연히 인기 후보가 온다. 여기서 다시 점수를 매기면 <b>정렬 규칙이
     * 두 곳으로 갈린다</b>.
     *
     * <h3>왜 슬롯마다 상위 3개를 독립적으로 자르면 안 되는가</h3>
     * 후보 풀은 (day, 슬롯 종류) 단위라 같은 종류의 슬롯은 같은 목록을 본다(전 day 가 같은 권역이면
     * day 가 달라도 그렇다). 각자 상위 3개를 가져가면 <b>모든 슬롯의 1순위가 같은 후보</b>가 되고,
     * {@code GroundingStage} 가 전 day 중복 제거로 첫 슬롯만 남기고 나머지를 죽인다 — 3일 기본 플랜이
     * 15칸이 아니라 3곳짜리 코스가 되는 결함이었다.
     *
     * <h3>분배 방식</h3>
     * 빈 슬롯 전체가 {@code used} 집합 하나를 공유하고, <b>라운드 단위</b>로 돈다. 1라운드에서 모든
     * 슬롯이 자기 1순위(이미 쓰인 후보는 건너뜀)를 받고, 2라운드부터 예비 후보를 받는다. 중복을 막는
     * 것은 {@code used} 집합이고 라운드는 <b>후보가 모자랄 때 누가 먼저 가져가는가</b>만 정한다 —
     * 라운드가 없으면 앞 슬롯이 예비 후보까지 다 가져가 뒤 슬롯이 1순위조차 못 받는다. 키는
     * {@code GroundingStage} 와 같은 {@link CandidateMatcher#dedupeKey} 라야 이쪽에서 겹치지 않다고
     * 본 것이 저쪽에서 겹쳐 죽는 일이 없다. Curator 가 이미 고른 후보도 {@code used} 로 시작한다.
     *
     * @param curated Curator 결과. 자리 구성은 이미 확정돼 있고 일부 자리의 선택이 비어 있다
     * @param pool    후보 풀. {@code null}이거나 비어 있으면 채울 것이 없어 입력이 그대로 나온다
     * @return 같은 day 수·같은 자리 구성의 새 목록과 슬롯 집계
     */
    public static Filled fill(List<CuratedDay> curated, CandidatePool pool) {
        if (curated == null || curated.isEmpty()) {
            return new Filled(List.of(), Map.of());
        }
        CandidatePool candidatePool = pool == null ? CandidatePool.empty() : pool;

        Set<String> used = new HashSet<>();
        List<SlotFill> fills = new ArrayList<>();
        for (CuratedDay day : curated) {
            for (CuratedSlot slot : day.slots()) {
                if (slot.choices().isEmpty()) {
                    fills.add(new SlotFill(day.day(), slot.slotType(), candidatePool));
                } else {
                    markUsed(used, candidatePool, day.day(), slot);
                }
            }
        }

        for (int round = 0; round < MAX_CHOICES; round++) {
            for (SlotFill fill : fills) {
                fill.takeNext(used);
            }
        }

        Map<SlotFillOutcome, Integer> counts = new EnumMap<>(SlotFillOutcome.class);
        List<CuratedDay> result = new ArrayList<>(curated.size());
        int next = 0;
        for (CuratedDay day : curated) {
            List<CuratedSlot> slots = new ArrayList<>(day.slots().size());
            for (CuratedSlot slot : day.slots()) {
                if (!slot.choices().isEmpty()) {
                    count(counts, SlotFillOutcome.CURATOR);
                    slots.add(slot);
                    continue;
                }
                CuratedSlot filled = new CuratedSlot(slot.slotType(), fills.get(next++).choices);
                count(counts, filled.choices().isEmpty()
                    ? SlotFillOutcome.UNFILLED : SlotFillOutcome.FALLBACK);
                slots.add(filled);
            }
            result.add(new CuratedDay(day.day(), slots));
        }

        Filled filled = new Filled(result, counts);
        if (filled.fallbackSlots() > 0) {
            log.warn("Curator 가 비운 슬롯 {}개를 후보 목록에서 중복 없이 채웠다 (ROADMAP 7-3). 집계: {}",
                filled.fallbackSlots(), counts);
        }
        return filled;
    }

    /** Curator 가 고른 후보 중 목록에서 온 것을 {@code used} 에 올린다 — 폴백이 같은 장소를 또 주지 않게. */
    private static void markUsed(Set<String> used, CandidatePool pool, int day, CuratedSlot slot) {
        List<PlaceCandidate> candidates = pool.findOrEmpty(day, slot.slotType()).candidates();
        for (CuratedPlace choice : slot.choices()) {
            Integer index = choice.listIndex();
            // SUGGESTED 는 목록 밖이라 주소를 모른다 — 키를 만들 수 없어 건너뛴다(최선 노력).
            if (index != null && index >= 0 && index < candidates.size()) {
                PlaceCandidate candidate = candidates.get(index);
                used.add(CandidateMatcher.dedupeKey(candidate.name(), candidate.address()));
            }
        }
    }

    /** 빈 슬롯 하나의 진행 상태 — 목록 커서와 지금까지 받은 선택. */
    private static final class SlotFill {

        private final List<PlaceCandidate> candidates;
        private final List<CuratedPlace> choices = new ArrayList<>(MAX_CHOICES);
        private int cursor = 0;

        SlotFill(int day, SlotType slotType, CandidatePool pool) {
            this.candidates = pool.findOrEmpty(day, slotType).candidates();
        }

        /** 아직 쓰이지 않은 다음 후보 하나를 받는다. 없으면 아무것도 하지 않는다. */
        void takeNext(Set<String> used) {
            if (choices.size() >= MAX_CHOICES) {
                return;
            }
            while (cursor < candidates.size()) {
                // listIndex 는 0-based 리스트 인덱스 그대로여야 한다 — CandidateSlot.at 의 계약이고,
                // 어긋나면 GroundingStage 가 좌표를 승계하지 못해 이 후보가 SUGGESTED 로 강등된다.
                int listIndex = cursor++;
                PlaceCandidate candidate = candidates.get(listIndex);
                if (used.add(CandidateMatcher.dedupeKey(candidate.name(), candidate.address()))) {
                    choices.add(new CuratedPlace(candidate.source(), listIndex, candidate.name()));
                    return;
                }
            }
        }
    }

    private static void count(Map<SlotFillOutcome, Integer> counts, SlotFillOutcome outcome) {
        counts.merge(outcome, 1, Integer::sum);
    }
}
