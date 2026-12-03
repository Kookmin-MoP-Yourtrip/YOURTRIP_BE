"""후보 공급 병목 진단 — 회차 하나의 서버 지표와 앱 로그에서 504 원인 후보 ①~④를 가른다.

설계와 판정 기준: docs/tasks/ai-course-redesign/bottleneck-diagnosis.md (측정 전에 고정했다).

aggregate-bulkhead.py 와 따로 두는 이유:
  - 그 집계기는 메모리 때문에 히스토그램 버킷을 버린다(r70-V 관측 70분). 여기서는 p50·p95 가 필요해
    관심 지표 몇 개의 버킷만 골라 읽는다. 파일을 한 줄씩 흘려 읽고 첫·마지막 스냅샷만 남기므로 메모리가 작다
  - 504 요청별 대조는 앱 로그를 스레드 단위로 따라가야 해서 회차 판정과 관심사가 다르다

입력:
  --poll     회차 디렉터리의 metrics.prom(poll-metrics.sh 형식: '# ts=<epoch>' 뒤에 Prometheus 텍스트)
  --journal  회차 디렉터리의 app.log
지표가 없는 옛 JAR(#229 arm R)에 돌리면 새 지표 칸은 '-' 로 나온다 — 집계기 검증과 R과의 대조에 쓴다.

JAR 세대에 따라 ①·②를 읽는 지표가 다르다(설계 문서 3-1절). 스크립트가 지표 존재로 알아서 가른다.
  - pool        : 장소 API 풀 시절(기준선 4cff651). ai.place.task.* 로 ①·②를 본다
  - nonblocking : 논블로킹 전환 뒤. 풀이 없으므로 ①은 커넥션 풀 지표로 보고 ②는 해당 없음이다
  - legacy      : 둘 다 없는 옛 JAR(#229 arm R)
"""
import argparse
import json
import math
import re
import sys
from collections import defaultdict

# 판정 기준(설계 문서 4절). 측정 뒤에 고치지 않는다.
LATE_START_MS = 5_000          # ④ 후보 공급 진입 잔여 예산이 이보다 작으면 '늦은 시작'
POOL_QUEUE_P95_SEC = 1.0       # ① 장소 풀 큐 대기 p95 가 이 이상이면 '풀 포화'
THROTTLE_SHARE = 0.20          # ② 제한기 대기 합 / 풀 작업 실행 합이 이 이상이면 '제한기 대기가 풀을 점유'
NAVER_RATE_CEILING = 24.0      # ③ 최대 1분 평균 호출률(건/초)이 이 이상이면 '한도에 붙었다'(상한 25의 95%)
# ① 전환 뒤: 커넥션을 기다린 최대 시간이 이 이상이면 '동시 호출 포화'. 풀 시절 큐 대기 p95 기준과 같은 값이다.
# Reactor Netty 의 대기 타이머는 히스토그램이 없어(summary, 버킷 없음) p95 를 낼 수 없으므로 최대로 본다 —
# 더 민감한 쪽이라, 이 기준으로 거짓이면 p95 기준으로도 거짓이다.
CONN_PENDING_MAX_SEC = 1.0
PROVIDERS = ('kakao', 'naver', 'tour')

LINE_RE = re.compile(r'^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{[^}]*\})?\s+(\S+)')
LABEL_RE = re.compile(r'(\w+)="((?:[^"\\]|\\.)*)"')
# 운영 로그: '2026-12-03T01:12:47.394Z  WARN 10384 --- [  ai-request-23] logger : message'
LOG_RE = re.compile(r'^(\S+)\s+\w+\s+\d+\s+---\s+\[\s*([^\]]+?)\]\s+\S+\s*:\s(.*)$')
DIAG_RE = re.compile(r'후보 공급 진단: 진입 잔여 예산 (\d+)ms, 지오코딩 (\d+)ms, 호출 대기 (\d+)ms, '
                     r'미완료 시더 (\d+)/(\d+)·TourAPI (\d+)/(\d+)')
ENTRY_EXPIRED = '후보 공급 진입 전에 예산이 소진됐다'
TIMEOUT_504 = '전 day 의 장소가 0개이고 예산도 소진됐다'
PLANNER_FALLBACK = 'Planner 가 실패해 결정론적 기본 플랜으로 진행한다'
# 전송 실패(TRANSPORT_ERROR) 로그. 커넥션 획득 실패도 여기로 오지만 그 몫은 지표(status=ERROR)로 따로 센다.
TRANSPORT_LOGS = {
    'kakao': 'Kakao search API request failed',
    'naver': '네이버 지역검색 호출 실패:',
    'tour': 'TourAPI 전송 실패',
}

PREFIXES = (
    'ai_place_task_',
    'ai_course_stage_budget_remaining_seconds',
    'ai_course_pipeline_duration_seconds',
    'naver_local_throttle_wait_seconds',
    'executor_queued_tasks',
    'executor_active_threads',
    'reactor_netty_connection_provider_',
)
GAUGES = ('executor_queued_tasks', 'executor_active_threads')
CONN = 'reactor_netty_connection_provider_'
CONN_GAUGES = (CONN + 'pending_connections', CONN + 'active_connections')


def labels_of(raw):
    return dict(LABEL_RE.findall(raw or ''))


def read_poll(path):
    """첫·마지막 스냅샷의 관심 지표와, 장소 풀 게이지·_max 의 회차 최댓값을 돌려준다.

    Micrometer 의 _max 는 최근 창(기본 2분)의 최댓값이라 시간이 지나면 0 으로 내려간다. 마지막
    스냅샷 값을 쓰면 회복 관측 뒤라 0 이 나오므로, 모든 스냅샷에서 키별 최댓값을 따로 들고 있는다.
    """
    first, last, current = None, None, {}
    gauge_max = defaultdict(float)
    window_max = defaultdict(float)
    naver_sent = []  # (ts, 제한기를 통과해 HTTP 로 나간 누적 건수)
    snapshots = 0
    ts = None

    conn_sum = defaultdict(float)

    def close():
        nonlocal first, last, snapshots
        for key, v in conn_sum.items():
            gauge_max[key] = max(gauge_max.get(key, 0.0), v)
        conn_sum.clear()
        if current:
            snapshots += 1
            if first is None:
                first = dict(current)
            last = dict(current)
            sent = [v for (n, raw), v in current.items()
                    if n == 'naver_local_throttle_wait_seconds_count' and labels_of(raw).get('result') == 'acquired']
            if sent and ts is not None:
                naver_sent.append((ts, sum(sent)))

    with open(path, encoding='utf-8', errors='replace') as f:
        for line in f:
            if line.startswith('# ts='):
                close()
                current = {}
                ts = float(line[5:].strip())
                continue
            if not line.startswith(PREFIXES):
                continue
            m = LINE_RE.match(line)
            if not m:
                continue
            name, raw, value = m.group(1), m.group(2) or '', m.group(3)
            try:
                v = float(value)
            except ValueError:
                continue
            key = (name, raw)
            current[key] = v
            if name.endswith('_max'):
                window_max[key] = max(window_max[key], v)
            if name in GAUGES and labels_of(raw).get('name') == 'placeGroundingExecutor':
                gauge_max[name] = max(gauge_max[name], v)
            if name in CONN_GAUGES:
                # 같은 provider 라도 원격 주소별로 줄이 갈린다. 스냅샷 안에서 provider별로 합친 뒤
                # close() 에서 회차 최댓값을 갱신한다.
                conn_sum[(name, labels_of(raw).get('name'))] += v
    close()
    if last is not None:
        last.update(window_max)
    return first or {}, last or {}, dict(gauge_max), snapshots, peak_rate(naver_sent, 60)


def peak_rate(series, window_sec):
    """누적 카운터 시계열에서 길이 window_sec 창의 최대 평균 증가율(건/초)."""
    best, j = None, 0
    for i, (t0, v0) in enumerate(series):
        j = max(j, i)
        while j + 1 < len(series) and series[j + 1][0] - t0 <= window_sec:
            j += 1
        t1, v1 = series[j]
        if t1 - t0 >= window_sec * 0.9:
            rate = (v1 - v0) / (t1 - t0)
            best = rate if best is None else max(best, rate)
    return best


def delta(first, last, name, pred=lambda l: True):
    total, found = 0.0, False
    for (n, raw), v in last.items():
        if n == name and pred(labels_of(raw)):
            found = True
            total += v - first.get((n, raw), 0.0)
    return total if found else None


def peak_max(last, name, pred=lambda l: True):
    vals = [v for (n, raw), v in last.items() if n == name and pred(labels_of(raw))]
    return max(vals) if vals else None


def quantile(first, last, base, q, pred=lambda l: True):
    """회차 증가분 히스토그램의 분위수. Prometheus histogram_quantile 과 같은 선형 보간이다."""
    buckets = defaultdict(float)
    for (n, raw), v in last.items():
        if n != base + '_bucket':
            continue
        labels = labels_of(raw)
        le = labels.pop('le', None)
        if le is None or not pred(labels):
            continue
        buckets[math.inf if le == '+Inf' else float(le)] += v - first.get((n, raw), 0.0)
    if not buckets:
        return None
    bounds = sorted(buckets)
    total = buckets[bounds[-1]]
    if total <= 0:
        return None
    rank = q * total
    prev_bound, prev_count = 0.0, 0.0
    for b in bounds:
        c = buckets[b]
        if c >= rank:
            if b == math.inf:
                return prev_bound
            if c == prev_count:
                return b
            return prev_bound + (b - prev_bound) * (rank - prev_count) / (c - prev_count)
        prev_bound, prev_count = b, c
    return prev_bound


def conn_pool(first, last, gauge_max):
    """provider별 커넥션 풀 — 전환 뒤 ①의 신호. 대기 타이머는 커넥션을 실제로 기다린 획득만 센다."""
    pools = {}
    for provider in PROVIDERS:
        is_provider = lambda l, p=provider: l.get('name') == p  # noqa: E731
        status = lambda st, p=provider: (lambda l: l.get('name') == p and l.get('status') == st)  # noqa: E731
        base = CONN + 'pending_connections_time_seconds'
        waits = delta(first, last, base + '_count', status('SUCCESS'))
        if waits is None and (CONN + 'pending_connections', provider) not in gauge_max:
            continue
        pools[provider] = {
            'pendingMax': gauge_max.get((CONN + 'pending_connections', provider)),
            'activeMax': gauge_max.get((CONN + 'active_connections', provider)),
            'maxConnections': peak_max(last, CONN + 'max_connections', is_provider),
            'waits': waits,
            'waitSumSec': delta(first, last, base + '_sum', status('SUCCESS')),
            'waitMaxSec': peak_max(last, base + '_max', status('SUCCESS')),
            'acquireFailures': delta(first, last, base + '_count', status('ERROR')),
        }
    return pools


def summarize_metrics(path):
    first, last, gauge_max, snapshots, naver_peak_rate = read_poll(path)
    is_stage = lambda s: (lambda l: l.get('stage') == s)  # noqa: E731
    is_mode = lambda m: (lambda l: l.get('mode') == m)  # noqa: E731
    is_result = lambda r: (lambda l: l.get('result') == r)  # noqa: E731

    def timer(base, pred=lambda l: True):
        count = delta(first, last, base + '_count', pred)
        return {
            'count': count,
            'sumSec': delta(first, last, base + '_sum', pred),
            'p50Sec': quantile(first, last, base, 0.50, pred),
            'p95Sec': quantile(first, last, base, 0.95, pred),
            'maxSec': peak_max(last, base + '_max', pred),
        }

    return {
        'snapshots': snapshots,
        'retrievalEntryRemaining': timer('ai_course_stage_budget_remaining_seconds',
                                         is_stage('candidate_retrieval')),
        'curatorEntryRemaining': timer('ai_course_stage_budget_remaining_seconds', is_stage('curator')),
        'retrievalDuration': timer('ai_course_pipeline_duration_seconds', is_stage('candidate_retrieval')),
        'plannerDuration': timer('ai_course_pipeline_duration_seconds', is_stage('planner')),
        'placeQueueWait': timer('ai_place_task_queue_wait_seconds'),
        'placeRunPooled': timer('ai_place_task_run_seconds', is_mode('pooled')),
        'placeRunCallerRuns': timer('ai_place_task_run_seconds', is_mode('caller_runs')),
        'placeQueuedMax': gauge_max.get('executor_queued_tasks'),
        'placeActiveMax': gauge_max.get('executor_active_threads'),
        'naverThrottleAcquired': timer('naver_local_throttle_wait_seconds', is_result('acquired')),
        'naverThrottleRejected': timer('naver_local_throttle_wait_seconds', is_result('rejected')),
        'naverPeakRatePerSec': naver_peak_rate,
        'connPool': conn_pool(first, last, gauge_max),
    }


def read_journal(path):
    """스레드별로 마지막 후보 공급 기록을 따라가며, 504 를 낸 요청의 후보 공급 상태를 짚는다.

    요청 스레드(ai-request-N)는 요청을 하나씩 순서대로 처리하므로, 504 로그 직전에 같은 스레드가 남긴
    후보 공급 기록(진단 줄 또는 진입 전 소진 경고)이 그 요청의 것이다.
    """
    diag_all, timeouts = [], []
    transport = defaultdict(int)
    last_candidate = {}
    planner_fallback = {}
    with open(path, encoding='utf-8', errors='replace') as f:
        for line in f:
            m = LOG_RE.match(line.rstrip('\n'))
            if not m:
                continue
            ts, thread, msg = m.groups()
            for provider, marker in TRANSPORT_LOGS.items():
                if marker in msg:
                    transport[provider] += 1
            if PLANNER_FALLBACK in msg:
                planner_fallback[thread] = True
            d = DIAG_RE.search(msg)
            if d:
                vals = [int(x) for x in d.groups()]
                rec = {'ts': ts, 'thread': thread, 'entryRemainingMs': vals[0], 'geocodeMs': vals[1],
                       'callsMs': vals[2], 'seedUnfinished': vals[3], 'seedTotal': vals[4],
                       'tourUnfinished': vals[5], 'tourTotal': vals[6],
                       'plannerFallback': planner_fallback.pop(thread, False)}
                diag_all.append(rec)
                last_candidate[thread] = rec
            elif ENTRY_EXPIRED in msg:
                last_candidate[thread] = {'ts': ts, 'thread': thread, 'entryExpired': True,
                                          'plannerFallback': planner_fallback.pop(thread, False)}
            elif TIMEOUT_504 in msg:
                timeouts.append(last_candidate.pop(thread, {'ts': ts, 'thread': thread, 'unmatched': True}))
    return diag_all, timeouts, dict(transport)


def classify(rec):
    """504 요청 하나의 후보 공급이 어디서 막혔는가(설계 문서 4-2)."""
    if rec.get('unmatched'):
        return 'unmatched'
    if rec.get('entryExpired') or rec['entryRemainingMs'] < LATE_START_MS:
        return 'late_start'
    # 순서는 설계 4-2절 표 순서다 — 지오코딩이 예산 절반을 먹었으면 호출이 다 끝났어도 geocode_bound 다.
    if rec['seedTotal'] + rec['tourTotal'] == 0 or rec['geocodeMs'] * 2 >= rec['entryRemainingMs']:
        return 'geocode_bound'
    if rec['seedUnfinished'] + rec['tourUnfinished'] == 0:
        return 'finished'
    return 'calls_bound'


def median(values):
    s = sorted(values)
    if not s:
        return None
    mid = len(s) // 2
    return s[mid] if len(s) % 2 else (s[mid - 1] + s[mid]) / 2


def generation(metrics):
    """JAR 세대. ①·②를 어느 지표로 읽을지가 여기서 갈린다(모듈 설명 참고)."""
    if metrics['placeQueueWait']['count'] is not None:
        return 'pool'
    if metrics['connPool']:
        return 'nonblocking'
    return 'legacy'


def conn_saturated(pools):
    """전환 뒤 ① — 커넥션 획득이 한 번이라도 실패했거나, 커넥션을 1초 이상 기다린 호출이 있었다."""
    if not pools:
        return None
    return any((p['acquireFailures'] or 0) > 0 or (p['waitMaxSec'] or 0) >= CONN_PENDING_MAX_SEC
               for p in pools.values())


def judge(metrics, timeouts):
    """원인 후보별 신호(설계 문서 4-1). 여러 개가 동시에 참일 수 있다."""
    gen = generation(metrics)
    qw = metrics['placeQueueWait']
    cr = metrics['placeRunCallerRuns']
    acq = metrics['naverThrottleAcquired']
    pooled = metrics['placeRunPooled']
    rej = metrics['naverThrottleRejected']
    share = None
    if acq['sumSec'] is not None and pooled['sumSec'] and cr['sumSec'] is not None:
        share = acq['sumSec'] / (pooled['sumSec'] + cr['sumSec'])
    late = sum(1 for t in timeouts if classify(t) == 'late_start')
    if gen == 'nonblocking':
        # 대기가 스레드를 쥐지 않으므로 "풀을 점유했는가"라는 질문 자체가 없다.
        saturated, occupies = conn_saturated(metrics['connPool']), 'n/a'
    else:
        saturated = None if qw['count'] is None else bool(
            (qw['p95Sec'] or 0) >= POOL_QUEUE_P95_SEC or (cr['count'] or 0) > 0)
        occupies = None if share is None else share >= THROTTLE_SHARE
    return {
        'generation': gen,
        'poolSaturated': saturated,
        'throttleShare': share,
        'throttleOccupiesPool': occupies,
        'naverLimitHit': None if rej['count'] is None else bool(
            (rej['count'] or 0) > 0 or (metrics['naverPeakRatePerSec'] or 0) >= NAVER_RATE_CEILING),
        'lateStartIn504': f'{late}/{len(timeouts)}' if timeouts else '0/0',
    }


def fmt_sec(v, unit='ms'):
    if v is None:
        return '-'
    return f'{v * 1000:.0f}ms' if unit == 'ms' else f'{v:.1f}s'


def fmt_rate(v):
    return '-' if v is None else f'{v:.1f}건/s'


def fmt_n(v):
    return '-' if v is None else f'{v:.0f}'


def print_report(label, m, diag_all, timeouts, transport, verdict):
    print(f'== {label} 후보 공급 진단 (스냅샷 {m["snapshots"]}, 세대 {verdict["generation"]})')
    er, rd = m['retrievalEntryRemaining'], m['retrievalDuration']
    print(f'단계: Planner p50 {fmt_sec(m["plannerDuration"]["p50Sec"])} p95 {fmt_sec(m["plannerDuration"]["p95Sec"])} · '
          f'후보 공급 p50 {fmt_sec(rd["p50Sec"])} p95 {fmt_sec(rd["p95Sec"])} 최대 {fmt_sec(rd["maxSec"])}')
    print(f'④ 후보 공급 진입 잔여 예산: {fmt_n(er["count"])}건 p50 {fmt_sec(er["p50Sec"])} '
          f'p95 {fmt_sec(er["p95Sec"])} · Curator 진입 잔여 p50 {fmt_sec(m["curatorEntryRemaining"]["p50Sec"])}')
    qw, pr, cr = m['placeQueueWait'], m['placeRunPooled'], m['placeRunCallerRuns']
    for provider, p in m['connPool'].items():
        print(f'① 커넥션 풀 {provider}: 대기 중 최대 {fmt_n(p["pendingMax"])} · 활성 최대 {fmt_n(p["activeMax"])}'
              f'/{fmt_n(p["maxConnections"])} · 기다린 획득 {fmt_n(p["waits"])}건 합 {fmt_sec(p["waitSumSec"], "s")} '
              f'최대 {fmt_sec(p["waitMaxSec"])} · 획득 실패 {fmt_n(p["acquireFailures"])}건 · '
              f'전송 실패 로그 {transport.get(provider, 0)}건')
    if verdict['generation'] != 'nonblocking':  # 전환 뒤에는 장소 풀이 없어 전부 '-' 다
        print(f'① 장소 풀: 큐 대기 {fmt_n(qw["count"])}건 p50 {fmt_sec(qw["p50Sec"])} p95 {fmt_sec(qw["p95Sec"])} '
              f'최대 {fmt_sec(qw["maxSec"])} · 큐 최대 {fmt_n(m["placeQueuedMax"])} · 활성 최대 {fmt_n(m["placeActiveMax"])}')
        print(f'   caller-runs {fmt_n(cr["count"])}건 합 {fmt_sec(cr["sumSec"], "s")} · '
              f'풀 실행 {fmt_n(pr["count"])}건 p50 {fmt_sec(pr["p50Sec"])} p95 {fmt_sec(pr["p95Sec"])} 합 {fmt_sec(pr["sumSec"], "s")}')
    acq, rej = m['naverThrottleAcquired'], m['naverThrottleRejected']
    share = verdict['throttleShare']
    print(f'②③ 네이버 제한기: 통과 {fmt_n(acq["count"])}건 대기 합 {fmt_sec(acq["sumSec"], "s")} '
          f'p95 {fmt_sec(acq["p95Sec"])} 최대 {fmt_sec(acq["maxSec"])} · 거절 {fmt_n(rej["count"])}건 · '
          f'풀 실행 대비 대기 {"-" if share is None else f"{share:.0%}"} · '
          f'최대 1분 호출률 {fmt_rate(m["naverPeakRatePerSec"])}')
    if diag_all:
        unfinished = sum(1 for d in diag_all if d['seedUnfinished'] + d['tourUnfinished'] > 0)
        print(f'진단 로그 {len(diag_all)}건: 진입 잔여 중앙값 {median([d["entryRemainingMs"] for d in diag_all])}ms · '
              f'지오코딩 중앙값 {median([d["geocodeMs"] for d in diag_all])}ms · '
              f'호출 대기 중앙값 {median([d["callsMs"] for d in diag_all])}ms · 미완료 남은 요청 {unfinished}')
    counts = defaultdict(int)
    for t in timeouts:
        counts[classify(t)] += 1
    print(f'504 {len(timeouts)}건 분류: ' + (', '.join(f'{k} {v}' for k, v in sorted(counts.items())) or '-'))
    for t in timeouts:
        if 'entryRemainingMs' in t:
            print(f'   {t["ts"]} [{t["thread"]}] {classify(t)}: 진입 잔여 {t["entryRemainingMs"]}ms · 지오코딩 '
                  f'{t["geocodeMs"]}ms · 호출 대기 {t["callsMs"]}ms · 미완료 시더 {t["seedUnfinished"]}/'
                  f'{t["seedTotal"]} TourAPI {t["tourUnfinished"]}/{t["tourTotal"]}'
                  f'{" · Planner 폴백" if t["plannerFallback"] else ""}')
        else:
            print(f'   {t["ts"]} [{t["thread"]}] {classify(t)}'
                  f'{" · Planner 폴백" if t.get("plannerFallback") else ""}')
    print(f'판정 신호: ① 풀 포화 {verdict["poolSaturated"]} · ② 제한기 점유 {verdict["throttleOccupiesPool"]} · '
          f'③ 네이버 한도 {verdict["naverLimitHit"]} · ④ 504 중 늦은 시작 {verdict["lateStartIn504"]}')


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument('--poll', required=True)
    ap.add_argument('--journal', required=True)
    ap.add_argument('--label', required=True)
    ap.add_argument('--out-json')
    args = ap.parse_args()
    sys.stdout.reconfigure(encoding='utf-8')

    metrics = summarize_metrics(args.poll)
    diag_all, timeouts, transport = read_journal(args.journal)
    verdict = judge(metrics, timeouts)
    print_report(args.label, metrics, diag_all, timeouts, transport, verdict)
    if args.out_json:
        with open(args.out_json, 'w', encoding='utf-8') as f:
            json.dump({'label': args.label, 'metrics': metrics, 'transportFailures': transport,
                       'diagnosis': diag_all,
                       'timeouts': [dict(t, cause=classify(t)) for t in timeouts], 'verdict': verdict},
                      f, ensure_ascii=False, indent=2, default=lambda v: None)


if __name__ == '__main__':
    main()
