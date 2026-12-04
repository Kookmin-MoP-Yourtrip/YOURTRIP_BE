#!/usr/bin/env bash
# 장애 격리 주실험(#197) — 회차 하나를 처음부터 끝까지 돌린다. 개발 PC(Git Bash)에서 실행한다.
#
# 설계: docs/tasks/ai-bulkhead-loadtest/README.md 10-4절. 순서:
#   1. 토큰 발급(서버와 같은 1시간짜리 — 회차마다 새로)
#   2. SSM artifact_key 를 그 회차 버전으로 → instance refresh → Successful · 타깃 healthy 대기
#      (매 회차 새 인스턴스. 같은 버전이 연속돼도 교체한다 — 5-6절)
#   3. 새 인스턴스 점검: 의도한 JAR 이 떴는가, 관리 포트(8081)가 따로 떴는가, ReplaceUnhealthy 가 멈춰 있는가
#   4. 캐시 키만 삭제 → 서버 쪽 수집 시작
#   5. k6 EC2 에서 회차 실행(약 15분)
#   6. 수집 종료 → 자료 회수 → ALB CloudWatch 지표 → 집계·판정
#
# 사용:  bash scripts/loadtest/bulkhead-round.sh <A|B|C|D|E|F|G|H|I|N|P|V|R> <분당 도착률> <반복 번호>
#   R 은 AI 코스 요청 흐름 재설계(#228) — 입장 제한 없이 요청 풀 포화 시에만 429. 설계: docs/tasks/ai-course-redesign/loadtest.md
#   I 는 R 과 같은 동작에 후보 공급 병목 진단 계측만 더한 JAR. 설계: docs/tasks/ai-course-redesign/bottleneck-diagnosis.md
#   N 은 논블로킹 전환 뒤 현재 dev(#232 머지) — 한계 탐색 A부. 설계: docs/tasks/ai-async-llm-calls/loadtest.md
#   예:  bash scripts/loadtest/bulkhead-round.sh A 40 1      → results/ai-bulkhead/r40-A1/
#   외부 API 를 스텁으로 돌리고 요청 풀 크기를 정하려면(ai-async-llm-calls/loadtest.md 4-3절. 네이버·OpenAI 호출 0건):
#        STUB=1 POOL_SIZE=64 bash scripts/loadtest/bulkhead-round.sh N 100 s64   → r100-Ns64/
#        (스텁 지연은 STUB_ARGS="--openai-curator-ms 7500 --naver-ms 150" 처럼 넘긴다. STUB 을 비우면 실호출이다)
#   D 는 일수 가중 입장(#200)이다. 여행 일수를 섞으려면 DAYS_MIX 를 환경변수로 넘긴다(비우면 3일 고정):
#        DAYS_MIX=1:20,2:20,3:20,4:20,5:20 bash scripts/loadtest/bulkhead-round.sh D 40 m1
# 설정:  results/ai-bulkhead/config.env (scripts/loadtest/bulkhead.env.example 참고)
#
# 이 스크립트가 하지 않는 것: 인프라 생성·철거, SSM env/ 설정, health_check_path 변경, ASG 프로세스 중지.
# 그것들은 회차가 아니라 측정 전체의 앞뒤에 한 번씩 하는 일이다(10-2·10-5절).
set -euo pipefail

ARM="${1:?A|B|C|D|E|F|G|H|I|N|P|V|R}"
RATE="${2:?분당 도착률}"
REP="${3:?반복 번호}"
case "$ARM" in A|B|C|D|E|F|G|H|I|N|P|V|R) ;; *) echo "arm 은 A~I·P·V·R 중 하나(C 는 비교 실험 #201, D 는 일수 가중 입장 #200, E·F·G·H·P·V 는 async-variant.md, R 은 재설계 loadtest.md, I 는 bottleneck-diagnosis.md)" >&2; exit 2 ;; esac
# 본 도착의 여행 일수 분포(ai-bulkhead.js 의 DAYS_MIX). 같은 시드면 일수 순서도 같아 arm 끼리 그대로 비교된다.
DAYS_MIX="${DAYS_MIX:-}"

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
CONFIG="$REPO/results/ai-bulkhead/config.env"
[ -f "$CONFIG" ] || { echo "설정 파일이 없다: $CONFIG" >&2; exit 2; }
# shellcheck disable=SC1090
set -a; . "$CONFIG"; set +a
# Git Bash 의 HOME 이 실제 사용자 홈과 다를 수 있어 AWS 설정 파일 위치를 명시한다.
export AWS_CONFIG_FILE="${AWS_CONFIG_FILE:-$USERPROFILE/.aws/config}"
export AWS_SHARED_CREDENTIALS_FILE="${AWS_SHARED_CREDENTIALS_FILE:-$USERPROFILE/.aws/credentials}"
export AWS_PROFILE AWS_REGION AWS_DEFAULT_REGION="$AWS_REGION"
# Git Bash 는 '/' 로 시작하는 인자(와 'Key=/...' 의 값)를 Windows 경로로 바꿔 Windows 실행 파일에 넘긴다.
# 그러면 aws 가 SSM 이름 /yourtrip/prod/... 를 'C:/Program Files/Git/yourtrip/...' 로 받아 ParameterNotFound 가
# 난다(실제로 겪었다). 그래서 변환을 끄고, Windows 실행 파일(python·aws file://)에 넘기는 로컬 경로만 win() 으로
# 직접 바꾼다. ssh·scp·tar 는 Git Bash 자체 도구라 /c/... 를 그대로 이해한다 — 오히려 C:/... 로 넘기면
# 'C:' 를 원격 호스트로 읽는다.
export MSYS_NO_PATHCONV=1
win() { cygpath -m "$1"; }

LABEL="r${RATE}-${ARM}${REP}"
# 같은 단계의 A·B 는 같은 시드 — 정확히 같은 도착을 받는다.
SEED=$((197000 + RATE))
OUT="$REPO/results/ai-bulkhead/$LABEL"
[ ! -e "$OUT" ] || { echo "이미 있다: $OUT — 다시 재려면 디렉터리 이름을 바꿔 보관한 뒤 실행한다" >&2; exit 2; }
mkdir -p "$OUT"
LOG="$OUT/round.log"
log() { echo "[$(date '+%H:%M:%S')] $*" | tee -a "$LOG"; }

case "$ARM" in
  A) KEY="$ARTIFACT_KEY_A" ;;
  B) KEY="$ARTIFACT_KEY_B" ;;
  C) KEY="${ARTIFACT_KEY_C:?config.env 에 ARTIFACT_KEY_C 가 없다(비교 실험 #201)}" ;;
  D) KEY="${ARTIFACT_KEY_D:?config.env 에 ARTIFACT_KEY_D 가 없다(일수 가중 입장 #200)}" ;;
  P) KEY="${ARTIFACT_KEY_P:?config.env 에 ARTIFACT_KEY_P 가 없다(async-variant.md 3-4절)}" ;;
  R) KEY="${ARTIFACT_KEY_R:?config.env 에 ARTIFACT_KEY_R 가 없다(재설계 loadtest.md — dev 의 #228 머지 커밋 JAR)}" ;;
  I) KEY="${ARTIFACT_KEY_I:?config.env 에 ARTIFACT_KEY_I 가 없다(bottleneck-diagnosis.md — 진단 계측 JAR)}" ;;
  N) KEY="${ARTIFACT_KEY_N:?config.env 에 ARTIFACT_KEY_N 가 없다(ai-async-llm-calls/loadtest.md — #232 머지 커밋 JAR)}" ;;
  E|F|G|H|V) KEY="${ARTIFACT_KEY_ASYNC:?config.env 에 ARTIFACT_KEY_ASYNC 가 없다(async-variant.md)}" ;;
esac
# E·F·G·H·V 는 JAR 이 하나고 arm 을 환경변수로 고른다. 값은 부팅 때 SSM env/ 에서 .env 로 떨어진다(async-variant.md 1절).
# 앞 회차의 값이 남지 않도록 네 값을 매번 모두 덮어쓴다. 피닝 추적은 V 에서만 켠다.
# shellcheck disable=SC1091
. "$REPO/scripts/loadtest/ssm-arm-env.sh"
KNOWN="$OUT/known_hosts"
SSH_OPTS=(-o StrictHostKeyChecking=accept-new -o UserKnownHostsFile="$KNOWN" -o ConnectTimeout=30 -o ServerAliveInterval=30)
# 앱 인스턴스는 공인 IP·보안그룹이 아니라 SSM 세션으로 SSH 를 터널링한다(호스트 자리에 인스턴스 ID).
# 운영 보안그룹의 SSH 허용 IP 를 바꾸려면 terraform apply 가 필요한데, 그 apply 는 CLI 로 멈춘
# ASG 프로세스(ReplaceUnhealthy·AlarmNotification)를 drift 로 보고 되살린다 — 측정 중에는 운영 apply 를 하지 않는다.
APP_PROXY=(-o "ProxyCommand=aws ssm start-session --target %h --document-name AWS-StartSSHSession --parameters portNumber=%p")
app_ssh() { ssh "${SSH_OPTS[@]}" "${APP_PROXY[@]}" -i "$REPO/$PROD_SSH_KEY" "$SSH_USER@$INSTANCE_ID" "$@"; }
# SSM 터널 위 scp 는 가끔 전송 도중 멈춘 채 끝나지 않는다(r40-A1: 9.8MB 중 4.1MB 에서 45분 정지, 다시 받으니
# 수 초 만에 끝났다). ServerAlive 는 터널 프로세스가 살아 있어 이를 못 잡는다. 그래서 시간 제한을 두고 다시 받는다.
app_scp() {
  local i
  for i in 1 2 3; do
    timeout 180 scp -q "${SSH_OPTS[@]}" "${APP_PROXY[@]}" -i "$REPO/$PROD_SSH_KEY" "$@" && return 0
    echo "scp 실패·시간 초과(시도 $i/3) — 다시 받는다" >&2
  done
  return 1
}
k6_ssh() { ssh "${SSH_OPTS[@]}" -i "$REPO/$K6_SSH_KEY" "$SSH_USER@$K6_HOST" "$@"; }
k6_scp() { scp -q "${SSH_OPTS[@]}" -i "$REPO/$K6_SSH_KEY" "$@"; }

log "회차 $LABEL 시작 — arm $ARM ($KEY), 분당 $RATE 건, seed $SEED, 일수 분포 ${DAYS_MIX:-3일 고정}"

# ── 0. 전제 확인 ─────────────────────────────────────────────────────────────
ASG_COUNT=$(aws autoscaling describe-auto-scaling-groups --auto-scaling-group-names "$ASG_NAME" \
  --query 'length(AutoScalingGroups)' --output text)
[ "$ASG_COUNT" = "1" ] || { log "중단: 운영 ASG($ASG_NAME)가 없다 — terraform/prod 를 먼저 올린다"; exit 3; }
SUSPENDED=$(aws autoscaling describe-auto-scaling-groups --auto-scaling-group-names "$ASG_NAME" \
  --query 'AutoScalingGroups[0].SuspendedProcesses[].ProcessName' --output text)
# ReplaceUnhealthy: 헬스체크 실패로 인스턴스가 교체되면 회차가 끊긴다(교체는 시연 측정에서만 본다).
# AlarmNotification: 요청 수 기반 확장 정책(aws_autoscaling_policy.request_count)이 부하에 반응해 2대로 늘리면
# '서버 1대' 전제가 측정 도중에 깨진다. instance refresh 는 이 둘과 무관하게 동작한다.
for proc in ReplaceUnhealthy AlarmNotification; do
  grep -qw "$proc" <<< "$SUSPENDED" \
    || { log "중단: $proc 가 일시 중지돼 있지 않다(본측정 전제, 설계 문서 10-2)"; exit 3; }
done

# ── 1. 토큰 ──────────────────────────────────────────────────────────────────
# 비밀키는 SSM 에서 읽어 gradle 프로세스 환경에만 넘긴다. 화면·파일·로그에 남기지 않는다.
log "토큰 발급(사용자 $LOADTEST_USER_ID)"
TOKEN_FILE="$OUT/jwt.txt"
( cd "$REPO" && JWT_SECRET="$(aws ssm get-parameter --name "$SSM_JWT_SECRET_PARAM" --with-decryption \
      --query Parameter.Value --output text)" \
    LOADTEST_TOKEN_FILE="$(win "$TOKEN_FILE")" \
    ./gradlew benchmarkTest --tests '*LoadTestTokenIssuer*' --rerun -q ) >> "$LOG" 2>&1
[ -s "$TOKEN_FILE" ] || { log "중단: 토큰 파일이 비었다"; exit 3; }
chmod 600 "$TOKEN_FILE" 2>/dev/null || true

# ── 2. 배포 ──────────────────────────────────────────────────────────────────
case "$ARM" in
  E) set_arm_env false 100000 100000 false ;;
  F) set_arm_env true 100000 100000 false ;;
  G) set_arm_env false 16 8 false ;;
  H) set_arm_env true 16 8 false ;;
  V) set_arm_env false 100000 100000 true ;;
  *) clear_arm_env ;;
esac
# 외부 API 스텁(STUB=1)과 요청 풀 크기(POOL_SIZE)는 arm 과 별개 축이다 — 앞 회차 값이 남지 않게 매번 정리하고 다시 넣는다.
# 스텁 회차는 라벨의 반복 번호에 구성을 적는다(예: ... N 100 s64 → r100-Ns64). 설계: ai-async-llm-calls/loadtest.md B부.
clear_stub_env
if [ "${STUB:-0}" = 1 ]; then set_stub_env; fi
if [ -n "${POOL_SIZE:-}" ]; then set_pool_env "$POOL_SIZE"; else clear_pool_env; fi
if [ "${STUB:-0}" = 1 ]; then API_MODE="스텁"; else API_MODE="실호출"; fi
log "구성: 외부 API $API_MODE · 요청 풀 ${POOL_SIZE:-기본값}"
log "artifact_key → $KEY, instance refresh 시작"
aws ssm put-parameter --name "$SSM_ARTIFACT_KEY_PARAM" --value "$KEY" --type String --overwrite >/dev/null
REFRESH_ID=$(aws autoscaling start-instance-refresh --auto-scaling-group-name "$ASG_NAME" \
  --preferences "file://$(win "$REPO/deploy/prod/instance-refresh-preferences.json")" \
  --query InstanceRefreshId --output text)
# 진행 중인 refresh 는 취소하지 않는다(docs/guide/cd.md — 취소가 정상 인스턴스를 죽인 사고가 있었다).
DEADLINE=$(( $(date +%s) + 1500 ))
while :; do
  STATUS=$(aws autoscaling describe-instance-refreshes --auto-scaling-group-name "$ASG_NAME" \
    --instance-refresh-ids "$REFRESH_ID" --query 'InstanceRefreshes[0].Status' --output text)
  case "$STATUS" in
    Successful) break ;;
    Failed|Cancelled|RollbackFailed|RollbackSuccessful) log "중단: instance refresh $STATUS"; exit 3 ;;
  esac
  [ "$(date +%s)" -lt "$DEADLINE" ] || { log "중단: refresh 25분 초과(취소하지 않았다 — 상태를 직접 확인한다)"; exit 3; }
  sleep 15
done
log "instance refresh Successful"

INSTANCE_ID=$(aws autoscaling describe-auto-scaling-groups --auto-scaling-group-names "$ASG_NAME" \
  --query "AutoScalingGroups[0].Instances[?LifecycleState=='InService'].InstanceId | [0]" --output text)
TG_ARN=$(aws autoscaling describe-auto-scaling-groups --auto-scaling-group-names "$ASG_NAME" \
  --query 'AutoScalingGroups[0].TargetGroupARNs[0]' --output text)
# refresh 가 끝나도 타깃이 healthy 가 못 되면(앱 기동 실패 등) 회차를 멈춘다 — 무한 대기하면 plan 도 같이 멈춘다
HEALTH_DEADLINE=$(( $(date +%s) + 600 ))
until [ "$(aws elbv2 describe-target-health --target-group-arn "$TG_ARN" \
    --query "TargetHealthDescriptions[?Target.Id=='$INSTANCE_ID'].TargetHealth.State | [0]" --output text)" = healthy ]; do
  [ "$(date +%s)" -lt "$HEALTH_DEADLINE" ] || { log "중단: 타깃 healthy 대기 10분 초과 — $INSTANCE_ID"; exit 3; }
  sleep 10
done
log "타깃 healthy — $INSTANCE_ID"

# ── 3. 새 인스턴스 점검 ──────────────────────────────────────────────────────
DEPLOYED=$(app_ssh "sudo grep -h 'downloaded artifact:' /var/log/cloud-init-output.log | tail -1")
case "$DEPLOYED" in
  *"$KEY"*) log "배포 확인: $DEPLOYED" ;;
  *) log "중단: 의도한 JAR 이 아니다 — $DEPLOYED"; exit 3 ;;
esac
# 헬스체크는 #216 이후 관리 포트(8081)의 liveness 그룹이다 — 앱 포트(8080)의 /actuator 는 열려 있지 않다.
# 전체 health 면 DB 순간 장애에 교체 폭풍이 되므로, liveness 가 DB·Redis 를 담지 않는지까지 본다.
LIVENESS=$(app_ssh "curl -sf http://localhost:8081/actuator/health/liveness" || true)
app_ssh "curl -sf -o /dev/null http://localhost:8081/actuator/prometheus"   && grep -q '"livenessState":{"status":"UP"}' <<< "$LIVENESS"   && ! grep -qiE '"(db|redis|diskSpace)"' <<< "$LIVENESS"   || { log "중단: 관리 포트(8081) 지표 또는 liveness 그룹이 기대와 다르다: $LIVENESS (설계 문서 6-2)"; exit 3; }

# V 는 피닝 추적 옵션이 JVM 에 실제로 실렸는지 기동 로그로 확인한다. r40-V 는 수집 로그에 기동 구간이 없어
# 피닝 0건이 "없었다"인지 "추적이 꺼져 있었다"인지 가르지 못했다(measurement.md 8-4).
if [ "$ARM" = V ]; then
  PICKED=$(app_ssh "sudo journalctl -u yourtrip-app --no-pager | grep -m1 'Picked up JAVA_TOOL_OPTIONS'" || true)
  case "$PICKED" in
    *tracePinnedThreads*) log "피닝 추적 적용 확인: ${PICKED##*: }" ;;
    *) log "중단: 피닝 추적 옵션이 JVM 에 실리지 않았다 — $PICKED"; exit 3 ;;
  esac
fi

# ── 4. 캐시 삭제 · 수집 시작 ─────────────────────────────────────────────────
app_ssh "mkdir -p /tmp/bulkhead"
app_scp "$REPO/scripts/loadtest/bulkhead-collect.sh" "$REPO/scripts/loadtest/poll-metrics.sh" \
  "$REPO/scripts/loadtest/bulkhead-cache-evict.py" "$SSH_USER@$INSTANCE_ID:/tmp/bulkhead/"
app_ssh "sudo python3 /tmp/bulkhead/bulkhead-cache-evict.py" | tee -a "$LOG"
# 외부 API 스텁은 앱이 부팅한 뒤에 띄운다 — 앱은 요청이 올 때만 외부를 부르므로 그 사이 연결 거부를 보지 않는다.
# systemd-run 이라 ssh 세션이 끝나도 살아 있고, 로그는 journalctl -u yourtrip-stub 로 본다.
if [ "${STUB:-0}" = 1 ]; then
  app_scp "$REPO/scripts/loadtest/stub-external-apis.py" "$SSH_USER@$INSTANCE_ID:/tmp/bulkhead/"
  app_ssh "sudo systemd-run --quiet --unit=yourtrip-stub python3 /tmp/bulkhead/stub-external-apis.py --port $STUB_PORT ${STUB_ARGS:-}"
  STUB_UP=""
  for _ in 1 2 3 4 5 6 7 8 9 10; do
    STUB_UP=$(app_ssh "curl -sf http://127.0.0.1:$STUB_PORT/__stats" || true)
    [ -n "$STUB_UP" ] && break
    sleep 1
  done
  [ -n "$STUB_UP" ] || { log "중단: 외부 API 스텁이 뜨지 않았다"; exit 3; }
  log "스텁 기동: ${STUB_ARGS:-기본 지연}"
fi
REMOTE_OUT="/var/tmp/bulkhead/$LABEL"
app_ssh "sudo mkdir -p /var/tmp/bulkhead && sudo bash /tmp/bulkhead/bulkhead-collect.sh start $REMOTE_OUT" | tee -a "$LOG"

# ── 5. k6 ────────────────────────────────────────────────────────────────────
# k6 EC2 의 저장소를 이 회차의 스크립트 버전으로 맞춘다. 부팅 때 한 번 clone 한 뒤로는 갱신되지 않아,
# 측정 도중 스크립트를 고치면 k6 EC2 만 옛 버전으로 돌게 된다.
k6_ssh "cd /opt/app && sudo git fetch -q --depth 1 origin '$K6_GIT_REF' && sudo git checkout -q FETCH_HEAD && sudo git log -1 --format='k6 스크립트 버전 %h'" | tee -a "$LOG"
# push 하지 않은 k6 스크립트로 잴 때 쓴다. 어떤 내용으로 쟀는지는 결과와 함께 커밋해 남긴다.
if [ "${K6_LOCAL_SCRIPTS:-0}" = 1 ]; then
  # && 로 묶으면 앞 명령이 실패해도 set -e 가 멈추지 않아, 옛 스크립트로 회차가 돈다. 문장을 나눈다.
  k6_ssh "rm -rf /tmp/k6-local"
  k6_scp -r "$REPO/scripts/k6" "$SSH_USER@$K6_HOST:/tmp/k6-local"
  k6_ssh "sudo cp -r /tmp/k6-local/. /opt/app/scripts/k6/"
  log "k6 스크립트를 로컬 사본으로 덮어썼다"
fi
log "k6 실행(약 12분)"
k6_scp "$TOKEN_FILE" "$SSH_USER@$K6_HOST:/tmp/$LABEL.jwt"
k6_ssh "chmod 600 /tmp/$LABEL.jwt"
START_EPOCH=$(date +%s)
set +e
k6_ssh "ulimit -n 200000 2>/dev/null; cd /opt/app && k6 run -q -e BASE_URL='$BASE_URL' -e JWT=\"\$(cat /tmp/$LABEL.jwt)\" \
  -e RATE_PER_MIN=$RATE -e SEED=$SEED -e LABEL=$LABEL -e DAYS_MIX='$DAYS_MIX' \
  -e BG_POPULAR_RPS=${BG_POPULAR_RPS:-10} -e BG_DETAIL_RPS=${BG_DETAIL_RPS:-10} -e BG_MINE_RPS=${BG_MINE_RPS:-0} -e BG_TIMEOUT_SEC=${BG_TIMEOUT_SEC:-10} \
  -e DETAIL_ID_MIN=$DETAIL_ID_MIN -e DETAIL_ID_MAX=$DETAIL_ID_MAX \
  --summary-export=/tmp/$LABEL.summary.json scripts/k6/ai-bulkhead.js 2> /tmp/$LABEL.k6.log > /dev/null"
K6_EXIT=$?
set -e
END_EPOCH=$(date +%s)
k6_ssh "rm -f /tmp/$LABEL.jwt"
log "k6 종료(exit $K6_EXIT)"

# r70-F1 은 도착이 끝난 뒤 밀린 일이 모두 끝날 때까지 수집을 이어 간다(async-variant.md 2절). 기본은 기다리지 않는다.
# 상한까지 기다리되, 처리 중 AI 요청이 0 이 되면 일찍 끝낸다(r70-V, async-variant.md 3-6절).
if [ "${DRAIN_WAIT_SEC:-0}" -gt 0 ]; then
  log "수집을 유지한 채 최대 ${DRAIN_WAIT_SEC}초 더 관측(처리 중 AI 요청이 0 이 되면 종료)"
  DRAIN_DEADLINE=$(( $(date +%s) + DRAIN_WAIT_SEC ))
  while [ "$(date +%s)" -lt "$DRAIN_DEADLINE" ]; do
    sleep 60
    INFL=$(app_ssh "curl -sf http://localhost:8081/actuator/prometheus | awk '/^executor_active_threads\{.*aiRequestExecutor/{print \$2}'" || true)
    log "  처리 중 AI 요청 ${INFL:-?}"
    case "$INFL" in 0|0.0) log "잔여 작업 소진 — 관측 종료"; sleep 10; break ;; esac
  done
fi

# ── 6. 회수 · 판정 ───────────────────────────────────────────────────────────
# 스텁 회차는 스텁이 네 종류 호출을 실제로 받았는지 확인한다. 받지 못했다면 환경변수 오버라이드가 먹히지 않은 것이고,
# 앱은 실제 네이버·OpenAI 를 불렀다 — 그 회차는 스텁 측정이 아니므로 버린다.
if [ "${STUB:-0}" = 1 ]; then
  app_ssh "curl -sf http://127.0.0.1:$STUB_PORT/__stats" > "$OUT/stub-stats.json" || true
  log "스텁 통계: $(cat "$OUT/stub-stats.json")"
  python -c "
import json, sys
s = json.load(open(sys.argv[1]))
missing = [k for k in ('naver', 'kakao', 'openai_planner', 'openai_curator') if s.get(k, 0) <= 0]
sys.exit(1 if missing else 0)
" "$(win "$OUT/stub-stats.json")" || { log "중단: 스텁이 네이버·카카오·OpenAI 호출을 모두 받지 못했다 — base-url 오버라이드가 앱에 적용되지 않았다(이 회차는 실호출을 섞었을 수 있다)"; exit 3; }
fi
app_ssh "sudo bash /tmp/bulkhead/bulkhead-collect.sh stop $REMOTE_OUT" | tee -a "$LOG"
app_scp "$SSH_USER@$INSTANCE_ID:$REMOTE_OUT.tar.gz" "$OUT/server.tar.gz"
tar -xzf "$OUT/server.tar.gz" -C "$OUT"
k6_scp "$SSH_USER@$K6_HOST:/tmp/$LABEL.k6.log" "$SSH_USER@$K6_HOST:/tmp/$LABEL.summary.json" "$OUT/"
rm -f "$TOKEN_FILE"
# 제한 없는 arm 은 사용자가 떠난 뒤에도 밀린 일을 계속 처리해 다음 인스턴스 교체까지 LLM·네이버를 쓴다.
# 관측 창이 끝났으므로 앱을 내려 그 비용을 막는다. 교체 자체는 다음 회차가 instance refresh 로 한다.
if [ "${STOP_APP_AFTER_ROUND:-0}" = 1 ]; then
  app_ssh "sudo systemctl stop yourtrip-app.service" || log "앱 중지 실패 — 다음 교체까지 잔여 작업이 돈다"
  log "관측 종료 — 앱 중지"
fi

# ALB 지표(1분 단위). 집계기가 아니라 사람이 보는 보조 자료다 — 헬스체크 판정(J5)의 근거.
LB_DIM=$(aws elbv2 describe-target-groups --target-group-arns "$TG_ARN" \
  --query 'TargetGroups[0].LoadBalancerArns[0]' --output text | sed 's#.*:loadbalancer/##')
TG_DIM=$(echo "$TG_ARN" | sed 's#.*:##')
CW_START=$(date -u -d "@$((START_EPOCH - 60))" +%Y-%m-%dT%H:%M:%SZ)
CW_END=$(date -u -d "@$((END_EPOCH + 120))" +%Y-%m-%dT%H:%M:%SZ)
for spec in "UnHealthyHostCount Maximum tg" "HealthyHostCount Minimum tg" \
            "HTTPCode_ELB_5XX_Count Sum lb" "HTTPCode_Target_5XX_Count Sum tg"; do
  set -- $spec
  DIMS="Name=LoadBalancer,Value=$LB_DIM"
  [ "$3" = tg ] && DIMS="$DIMS Name=TargetGroup,Value=$TG_DIM"
  aws cloudwatch get-metric-statistics --namespace AWS/ApplicationELB --metric-name "$1" \
    --dimensions $DIMS --start-time "$CW_START" --end-time "$CW_END" --period 60 --statistics "$2" \
    --output json > "$OUT/cw-$1.json"
done

set +e
python "$(win "$REPO/scripts/loadtest/aggregate-bulkhead.py")" \
  --k6-log "$(win "$OUT/$LABEL.k6.log")" --k6-summary "$(win "$OUT/$LABEL.summary.json")" \
  --poll "$(win "$OUT/$LABEL/metrics.prom")" --dumps-dir "$(win "$OUT/$LABEL/dumps")" \
  --journal "$(win "$OUT/$LABEL/app.log")" --label "$LABEL" --out-json "$(win "$OUT/result.json")" | tee -a "$LOG"
AGG_EXIT=${PIPESTATUS[0]}
set -e
UNHEALTHY_MAX=$(python -c "import json,sys;d=json.load(open(sys.argv[1]));print(max([p['Maximum'] for p in d['Datapoints']] or [0]))" "$(win "$OUT/cw-UnHealthyHostCount.json")")
log "UnHealthyHostCount 최대 $UNHEALTHY_MAX (J5)"
printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$(date '+%F %T')" "$LABEL" "$ARM" "$RATE" "$AGG_EXIT" "$UNHEALTHY_MAX" \
  >> "$REPO/results/ai-bulkhead/index.tsv"
if [ "$AGG_EXIT" -eq 5 ]; then
  log "회차 $LABEL 무효 — 외부 API 일별 한도 소진. 다시 재도 풀리지 않아 멈춘다"
  exit 5
fi
if [ "$AGG_EXIT" -ne 0 ]; then
  log "회차 $LABEL 무효 — 같은 자리에서 다시 잰다(설계 문서 9-1)"
  exit 4
fi
log "회차 $LABEL 완료"
