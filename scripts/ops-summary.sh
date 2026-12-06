#!/bin/bash
# 예보 수집 상태를 한눈에 보는 요약(읽기 전용). VM 에서 실행한다.
#   bash ~/byeoldori-server/scripts/ops-summary.sh [시간=24]
# 앱 로그는 배포 때마다 컨테이너가 바뀌어 docker logs 로는 이전 색의 기록을 못 본다 → Loki 에 쌓인 로그를 센다.
# 수집기별로 주기 수·성공·부분 실패·주기 전체 실패를 세고, ERROR 건수와 가장 많은 WARN 을 보여 준다.
set -euo pipefail
HOURS="${1:-24}"
LOKI_IP=$(docker inspect loki --format '{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}' | awk '{print $1}')
LOKI="http://${LOKI_IP}:3100/loki/api/v1/query"
SEL='{container=~"app-.*"}'

# count <LogQL 줄 필터>  → 지난 HOURS 시간의 건수
count() {
  curl -s --max-time 30 -G "$LOKI" --data-urlencode "query=sum(count_over_time(${SEL} $1 [${HOURS}h]))" \
    | grep -o '"value":\[[^]]*\]' | grep -o '"[0-9]*"\]' | tr -d '"]' | head -1 | grep . || echo 0
}
pct() { [ "$2" -gt 0 ] && echo "$(( $1 * 100 / $2 ))%" || echo "-"; }

live_cycles=$(count '|= "실황 데이터 받아오는중"')
live_ok=$(count '|= "실황 격자 데이터 업데이트 완료"')
live_partial=$(count '|= "실황 요소 요청 실패"')
live_fail=$(count '|= "[실황] 최대 재시도"')

ultra_cycles=$(count '|= "초단기예보 및 실황정보 받아오는중"')
ultra_ok=$(count '|= "모든 tmef 데이터 업데이트 완료"')
ultra_skip=$(count '|~ "초단기 tmef=[0-9]+ 로드 실패"')
ultra_kept=$(count '|~ "초단기 [0-9]+개 시각을 이번 주기에 못 받아"')
ultra_empty=$(count '|= "초단기 전체 데이터가 비어"')
ultra_fail=$(count '|= "[초단기예보] 최대 재시도"')

short_cycles=$(count '|= "\"message\":\"단기예보 받아오는중"')
short_ok=$(count '|= "모든 short tmef 데이터 업데이트 완료"')
short_skip=$(count '|~ "\"message\":\"단기 tmef=[0-9]+ 로드 실패"')
short_kept=$(count '|~ "\"message\":\"단기 [0-9]+개 시각을 이번 주기에 못 받아"')
short_fail=$(count '|= "[단기예보] 최대 재시도"')

mid_cycles=$(count '|= "중기 예보 수집·병합·저장 시작"')
mid_fail=$(count '|= "[중기예보] 최대 재시도"')

errors=$(count '|= "\"severity\":\"ERROR\""')
warns=$(count '|= "\"severity\":\"WARN\""')
kma_504=$(count '|= "504 Gateway Timeout"')
kma_timeout=$(count '|= "ReadTimeoutException"')

# 기상청 혼잡 모드(KmaLoadGovernor): 들어간 횟수, 나온 횟수, 나올 때 적은 머문 시간(초)의 합, 초단기 주기 건너뜀
busy_enter=$(count '|= "기상청 혼잡 모드 진입"')
busy_exit=$(count '|= "기상청 혼잡 모드 해제"')
busy_secs=$(curl -s --max-time 30 -G "$LOKI" \
  --data-urlencode "query=sum(sum_over_time(${SEL} |= \"기상청 혼잡 모드 해제\" | regexp \"머문 시간 (?P<sec>[0-9]+)초\" | unwrap sec [${HOURS}h]))" \
  | grep -o '"value":\[[^]]*\]' | grep -o '"[0-9.]*"\]' | tr -d '"]' | cut -d. -f1 | head -1 | grep . || echo 0)
busy_skip=$(count '|= "혼잡으로 직전 주기에 하나도 받지 못해"')

# 단기 보충 수집(정규 주기에 못 받은 시각만 다시 받음): 실행 횟수, 기상청 요청 수 합, 채운 시각 수 합,
# 건너뛴 횟수(최근 실패 비율이 높거나 혼잡 모드라서 — 괄호 안은 그중 혼잡 모드)
sumv() {   # sumv <줄 필터> <정규식(?P<v>..)>
  curl -s --max-time 30 -G "$LOKI" --data-urlencode "query=sum(sum_over_time(${SEL} $1 | regexp \"$2\" | unwrap v [${HOURS}h]))" \
    | grep -o '"value":\[[^]]*\]' | grep -o '"[0-9.]*"\]' | tr -d '"]' | cut -d. -f1 | head -1 | grep . || echo 0
}
refill_runs=$(count '|= "[단기 보충] 시작"')
refill_calls=$(sumv '|= "[단기 보충] 시작"' '기상청 요청 (?P<v>[0-9]+)건')
refill_filled=$(sumv '|= "개 채움"' '(?P<v>[0-9]+)개 채움')
refill_skip=$(count '|~ "\\[단기 보충\\] (최근 기상청 실패 비율|기상청 혼잡 모드라 건너뜀)"')
refill_busy=$(count '|= "[단기 보충] 기상청 혼잡 모드라 건너뜀"')
# 수집 주기 안에서 응답 지연 재요청 예산(KmaRetryBudget)을 다 써서 더 다시 보내지 않은 주기 수
retry_budget=$(count '|= "재시도 예산 소진"')

echo "별도리 수집 요약 — 지난 ${HOURS}시간 ($(TZ=Asia/Seoul date '+%F %H:%M') KST 기준)"
echo "실황    주기 ${live_cycles} / 성공 ${live_ok} ($(pct "$live_ok" "$live_cycles")) / 요소 일부 실패 ${live_partial} / 주기 전체 실패 ${live_fail}"
echo "초단기  주기 ${ultra_cycles} / 성공 ${ultra_ok} ($(pct "$ultra_ok" "$ultra_cycles")) / 못 받은 시각 ${ultra_skip} / 직전 값 유지 ${ultra_kept} / 전부 실패 ${ultra_empty} / 재시도 소진 ${ultra_fail}"
echo "단기    주기 ${short_cycles} / 성공 ${short_ok} ($(pct "$short_ok" "$short_cycles")) / 못 받은 시각 ${short_skip} / 직전 값 유지 ${short_kept} / 재시도 소진 ${short_fail}"
echo "중기    수집 ${mid_cycles} / 재시도 소진 ${mid_fail}"
echo "로그    ERROR ${errors} / WARN ${warns} / 기상청 504 ${kma_504} / 응답 시간 초과 ${kma_timeout} / 재시도 예산 소진 주기 ${retry_budget}"
echo "단기보충 실행 ${refill_runs} / 기상청 요청 ${refill_calls}건 / 채운 시각 ${refill_filled} / 건너뜀 ${refill_skip}(혼잡 모드 ${refill_busy})"
echo "혼잡    진입 ${busy_enter} / 해제 ${busy_exit} / 머문 시간 합 $(( busy_secs / 60 ))분(해제된 것만) / 초단기 주기 건너뜀 ${busy_skip}"
