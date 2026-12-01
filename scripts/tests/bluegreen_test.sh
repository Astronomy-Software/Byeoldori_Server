#!/bin/bash
# deploy-bluegreen.sh(전환 전 확인·전환 실패 처리)와 rollback-bluegreen.sh 테스트. docker·sudo·nginx·systemctl·curl 을 가짜 명령으로 바꿔 VM 없이 돈다.
#   bash scripts/tests/bluegreen_test.sh
# nginx 경로는 BG_UPSTREAM_CONF·BG_ACTIVE_FILE 로 임시 폴더를 가리킨다.
set -euo pipefail
SCRIPT="$(cd "$(dirname "$0")/../.." && pwd)/deploy-bluegreen.sh"
ROLLBACK="$(dirname "$SCRIPT")/rollback-bluegreen.sh"
FAILS=0
# 가짜 컨테이너: ID·시작 시각. 로그는 "시각 내용" 줄로 두고 docker logs 처럼 ID 와 --since 로 거른다.
NEW_ID=$(printf 'a%.0s' {1..64}); OLD_ID=$(printf 'b%.0s' {1..64})
STARTED=2026-01-02T00:00:00.5Z
GOOD='"message":"TOMCAT_RUNTIME version=10.1.62.0 maxPartHeaderSize=1024 maxPartCount=25","logger":"x"'
export NEW_ID OLD_ID STARTED
REAL_SLEEP=$(command -v sleep)
export REAL_SLEEP

setup() {   # $1: upstream 포트(없으면 파일 없음), $2: active 파일 내용(없으면 파일 없음)
  T=$(mktemp -d)
  mkdir -p "$T/bin" "$T/deploy" "$T/nginx/conf.d" "$T/logs"
  echo 'extra["tomcat.version"] = "10.1.62"' > "$T/deploy/build.gradle.kts"
  echo "2026-01-02T00:00:30Z $GOOD" > "$T/logs/$NEW_ID"
  [ -n "${1:-}" ] && echo "upstream byeoldori_backend { server 127.0.0.1:$1; }" > "$T/nginx/conf.d/byeoldori-upstream.conf"
  [ -n "${2:-}" ] && echo "$2" > "$T/nginx/byeoldori_active"
  cat > "$T/bin/docker" <<'EOF'
#!/bin/bash
echo "$*" >> "$FAKE_LOG/docker.log"
# 빌드가 오래 걸리는 상황(그 사이 SSH 가 끊김). 가짜 sleep 이 PATH 앞에 있어 진짜 sleep 경로를 받는다.
case "$*" in *" build "*) [ -n "${FAKE_BUILD_DELAY:-}" ] && "$REAL_SLEEP" "$FAKE_BUILD_DELAY" ;; esac
if [ "$1" = "inspect" ]; then
  n=$(( $(cat "$FAKE_LOG/inspects" 2>/dev/null || echo 0) + 1 )); echo "$n" > "$FAKE_LOG/inspects"
  [ "${FAKE_INSPECT_FAIL_AT:-0}" = "$n" ] && exit 1
  id=$NEW_ID; restarts=0; started=$STARTED; running=true
  case "$4" in app-blue) [ -n "${FAKE_ROLLBACK:-}" ] && { id=$OLD_ID; running=$(cat "$FAKE_LOG/old_running"); } ;; esac
  [ -n "${FAKE_NO_OLD:-}" ] && [ "$4" = "app-blue" ] && exit 1
  if [ "${FAKE_CHANGE_AT:-0}" = "$n" ]; then
    case "$FAKE_CHANGE" in
      id) id=$(printf 'c%.0s' {1..64}) ;;
      restart) restarts=1; started=2026-01-02T00:01:00Z ;;
      stopped) running=false ;;
    esac
  fi
  case "$3" in
    '{{.Id}}') echo "$id" ;;
    '{{.State.Running}}') echo "$running" ;;
    '{{.Id}} {{.State.Running}}'*) echo "$id $running $restarts $started" ;;
    *) echo "$id sha256:img running=$running restarts=$restarts $started" ;;
  esac
fi
if [ "$1" = "start" ]; then
  [ -n "${FAKE_START_FAIL:-}" ] && exit 1
  echo true > "$FAKE_LOG/old_running"
fi
if [ "$1" = "logs" ]; then
  [ -n "${FAKE_LOGS_FAIL:-}" ] && exit 1
  [ -n "${FAKE_LOGS_HANG:-}" ] && exec "$REAL_SLEEP" 5
  n=$(( $(cat "$FAKE_LOG/logs_calls" 2>/dev/null || echo 0) + 1 )); echo "$n" > "$FAKE_LOG/logs_calls"
  [ "$n" -le "${FAKE_LOGS_LATE:-0}" ] && exit 0
  since=""; [ "$2" = "--since" ] && { since=$3; shift 2; }
  [ -f "$FAKE_LOG/logs/$2" ] && awk -v s="$since" '$1 >= s { sub(/^[^ ]+ /, ""); print }' "$FAKE_LOG/logs/$2"
fi
exit 0
EOF
  cat > "$T/bin/sudo" <<'EOF'
#!/bin/bash
exec "$@"
EOF
  cat > "$T/bin/nginx" <<'EOF'
#!/bin/bash
[ -n "${FAKE_NGINX_FAIL:-}" ] && exit 1
exit 0
EOF
  cat > "$T/bin/systemctl" <<'EOF'
#!/bin/bash
[ -n "${FAKE_RELOAD_FAIL:-}" ] && exit 1
echo "$*" >> "$FAKE_LOG/systemctl.log"
EOF
  cat > "$T/bin/curl" <<'EOF'
#!/bin/bash
url="${@: -1}"
echo "$url" >> "$FAKE_LOG/curl.log"
[ -n "${FAKE_HEALTH_FAIL:-}" ] && exit 22
# warm 그룹: 예보 캐시 적재 전에는 503(curl -f 는 22 로 실패)
case "$url" in */actuator/health/warm) [ -n "${FAKE_WARM_FAIL:-}" ] && exit 22 ;; esac
# 처음에는 정상이다가 전환 직전에 상태 확인이 실패하는 상황
case "$url" in
  */actuator/health)
    [ -n "${FAKE_LATE_HEALTH_FAIL:-}" ] && [ "$(grep -c '/actuator/health$' "$FAKE_LOG/curl.log")" -gt 1 ] && exit 22 ;;
esac
echo '{"status":"UP"}'
EOF
  printf '#!/bin/bash\nexit 0\n' > "$T/bin/sleep"
  chmod +x "$T/bin/"*
  : > "$T/docker.log"
  : > "$T/curl.log"
}

run_bg() {
  set +e
  PATH="$T/bin:$PATH" FAKE_LOG="$T" DEPLOY_DIR="$T/deploy" \
    BG_UPSTREAM_CONF="$T/nginx/conf.d/byeoldori-upstream.conf" BG_ACTIVE_FILE="$T/nginx/byeoldori_active" \
    bash "$SCRIPT" > "$T/out.log" 2>&1
  RC=$?
  set -e
}

run_rb() {   # 인자: 되돌릴 컨테이너 ID
  echo false > "$T/old_running"
  set +e
  PATH="$T/bin:$PATH" FAKE_LOG="$T" FAKE_ROLLBACK=1 DEPLOY_DIR="$T/deploy" BG_LOCK_FILE="$T/lock" \
    BG_UPSTREAM_CONF="$T/nginx/conf.d/byeoldori-upstream.conf" BG_ACTIVE_FILE="$T/nginx/byeoldori_active" \
    bash "$ROLLBACK" "$@" > "$T/out.log" 2>&1
  RC=$?
  set -e
}

# 전환 전에 막힌 배포: 실패로 끝나고, nginx 는 건드리지 않고, 새 색(green)만 정지한다.
check_blocked() {   # $1: 막힌 이유로 출력돼야 하는 문구
  local reason=$1   # check 안의 eval 에서는 $1 이 다른 값이라 변수로 넘긴다
  check "실패 코드" '[ "$RC" -ne 0 ]'
  check "이유 출력: $reason" 'grep -qF "$reason" "$T/out.log"'
  check "upstream·active 그대로" '[ "$(cat "$T/nginx/conf.d/byeoldori-upstream.conf")" = "upstream byeoldori_backend { server 127.0.0.1:8080; }" ] && [ "$(active)" = "blue" ]'
  check "nginx reload 안 함" '[ ! -f "$T/systemctl.log" ]'
  check "새 색(green)만 정지, 구 색(blue)은 건드리지 않음" 'grep -q "^stop app-green" "$T/docker.log" && ! grep -q "app-blue" "$T/docker.log"'
}

upstream_port() { grep -oE '808[01]' "$T/nginx/conf.d/byeoldori-upstream.conf"; }
active() { cat "$T/nginx/byeoldori_active"; }

check() {
  if eval "$2"; then echo "  ok: $1"; else echo "  FAIL: $1"; FAILS=$((FAILS + 1)); sed 's/^/    | /' "$T/out.log"; fi
}

echo "[1] 정상 전환: blue → green"
setup 8080 blue
run_bg
check "성공 코드" '[ "$RC" -eq 0 ]'
check "upstream 이 8081" '[ "$(upstream_port)" = "8081" ]'
check "active 가 green" '[ "$(active)" = "green" ]'
check "구 색(blue) 정지(graceful 30초보다 긴 35초 대기)" 'grep -q "^stop -t 35 app-blue" "$T/docker.log"'
rm -rf "$T"

echo "[2] nginx -t 실패: upstream 을 되돌리고 active 는 그대로, 두 색 모두 유지"
setup 8080 blue
FAKE_NGINX_FAIL=1 run_bg
check "실패 코드" '[ "$RC" -ne 0 ]'
check "upstream 이 8080 으로 복구" '[ "$(upstream_port)" = "8080" ]'
check "active 는 blue" '[ "$(active)" = "blue" ]'
check "어느 색도 정지하지 않음" '! grep -q "^stop " "$T/docker.log"'
echo "    → nginx 를 고친 뒤 다음 배포는 다시 green 에 배포하고 blue 를 지우지 않는다"
: > "$T/docker.log"
run_bg
check "성공 코드" '[ "$RC" -eq 0 ]'
check "서비스 중인 blue 를 지우지 않음" '! grep -q "^rm -f app-blue" "$T/docker.log"'
check "upstream 이 8081" '[ "$(upstream_port)" = "8081" ]'
rm -rf "$T"

echo "[3] reload 실패: upstream 을 되돌린다"
setup 8081 green
FAKE_RELOAD_FAIL=1 run_bg
check "실패 코드" '[ "$RC" -ne 0 ]'
check "upstream 이 8081 로 복구" '[ "$(upstream_port)" = "8081" ]'
check "active 는 green" '[ "$(active)" = "green" ]'
rm -rf "$T"

echo "[4] active 파일이 upstream 과 어긋나면(reload 직후 중단) upstream 을 따른다"
setup 8081 blue
run_bg
check "성공 코드" '[ "$RC" -eq 0 ]'
check "서비스 중인 green 을 지우지 않음" '! grep -q "^rm -f app-green" "$T/docker.log"'
check "blue 에 배포" '[ "$(upstream_port)" = "8080" ] && [ "$(active)" = "blue" ]'
rm -rf "$T"

echo "[5] 헬스 게이트 실패: 새 색만 정지, upstream 은 그대로"
setup 8080 blue
FAKE_HEALTH_FAIL=1 run_bg
check "실패 코드" '[ "$RC" -ne 0 ]'
check "새 색(green) 정지" 'grep -q "^stop app-green" "$T/docker.log"'
check "upstream 이 8080 유지" '[ "$(upstream_port)" = "8080" ]'
rm -rf "$T"

echo "[6] 첫 배포(nginx 파일 없음): blue 에 배포"
setup "" ""
run_bg
check "성공 코드" '[ "$RC" -eq 0 ]'
check "upstream 이 8080, active 가 blue" '[ "$(upstream_port)" = "8080" ] && [ "$(active)" = "blue" ]'
rm -rf "$T"

echo "[7] 예보 캐시 적재 대기: 적재되면 경고 없이 전환"
setup 8080 blue
run_bg
check "성공 코드" '[ "$RC" -eq 0 ]'
check "새 색의 warm 그룹을 확인" 'grep -q "127.0.0.1:8081/actuator/health/warm" "$T/curl.log"'
check "경고 없음" '! grep -q "경고: 예보 캐시" "$T/out.log"'
rm -rf "$T"

echo "[8] 예보 캐시가 상한 안에 적재되지 않으면 전환하지 않는다. BG_ALLOW_COLD=1 일 때만 경고하고 전환한다"
setup 8080 blue
FAKE_WARM_FAIL=1 BG_WARM_TRIES=3 run_bg
check_blocked "예보 캐시 적재를 상한 안에 확인 못 함 — 전환 안 함"
rm -rf "$T"
setup 8080 blue
FAKE_WARM_FAIL=1 BG_WARM_TRIES=3 BG_ALLOW_COLD=1 run_bg
check "성공 코드" '[ "$RC" -eq 0 ]'
check "warm 을 상한(3회)까지만 확인" '[ "$(grep -c "/actuator/health/warm" "$T/curl.log")" = "3" ]'
check "경고 출력" 'grep -q "경고: 예보 캐시" "$T/out.log"'
check "upstream 이 8081, 구 색 정지" '[ "$(upstream_port)" = "8081" ] && grep -q "^stop -t 35 app-blue" "$T/docker.log"'
rm -rf "$T"

echo "[9] 첫 배포는 예보 캐시 적재를 기다리지 않는다"
setup "" ""
FAKE_WARM_FAIL=1 run_bg
check "성공 코드" '[ "$RC" -eq 0 ]'
check "warm 확인 안 함" '! grep -q "/actuator/health/warm" "$T/curl.log"'
rm -rf "$T"

echo "[10] 앱 포트는 루프백(127.0.0.1)에만 publish 한다(nginx 를 거치지 않은 외부 직접 접근 차단)"
setup "" ""
ROOT="$(cd "$(dirname "$SCRIPT")" && pwd)"
APP_PORTS=$(grep -hoE '"([0-9.]+:)?808[01]:8080"' "$ROOT/docker-compose.oci.yml" "$ROOT/docker-compose.bluegreen.yml")
echo "$APP_PORTS" > "$T/out.log"
check "app·app-blue·app-green 포트 3개 확인" '[ "$(echo "$APP_PORTS" | wc -l | tr -d " ")" = "3" ]'
check "모두 127.0.0.1 바인딩" '! echo "$APP_PORTS" | grep -vq "^\"127\.0\.0\.1:"'
rm -rf "$T"

echo "[11] 출력 파이프가 닫히면(PTY 없는 SSH 가 Actions 취소로 끊김) SIGPIPE 로 즉사하지 않고 trap 으로 새 색을 내린다"
setup 8080 blue
set +e
# 읽는 쪽이 첫 줄만 읽고 끝나 파이프가 닫힌다(빌드가 1초 걸리는 사이). 이후 echo 가 닫힌 파이프에 쓴다.
PATH="$T/bin:$PATH" FAKE_LOG="$T" DEPLOY_DIR="$T/deploy" FAKE_BUILD_DELAY=1   BG_UPSTREAM_CONF="$T/nginx/conf.d/byeoldori-upstream.conf" BG_ACTIVE_FILE="$T/nginx/byeoldori_active"   bash "$SCRIPT" 2>&1 | { read -r _; }
RC=${PIPESTATUS[0]}
set -e
: > "$T/out.log"
check "실패 코드(전환하지 않음)" '[ "$RC" -ne 0 ]'
check "새 색(green) 정지" 'grep -q "^stop app-green" "$T/docker.log"'
check "upstream 이 8080 유지" '[ "$(upstream_port)" = "8080" ]'
check "구 색(blue)은 정지하지 않음" '! grep -q "app-blue" "$T/docker.log"'
rm -rf "$T"

echo "[12] 전환 전 확인: 정상이면 값과 컨테이너를 출력하고 전환한다"
setup 8080 blue
run_bg
check "성공 코드" '[ "$RC" -eq 0 ]'
check "확인한 값 출력" 'grep -q "전환 전 확인: TOMCAT_RUNTIME version=10.1.62.0 maxPartHeaderSize=1024 maxPartCount=25" "$T/out.log"'
check "컨테이너 ID 와 이미지 기록" 'grep -q "새 컨테이너 id=$NEW_ID image=sha256:img" "$T/out.log"'
check "기록한 ID 와 시작 시각으로 로그를 읽음" 'grep -q "^logs --since $STARTED $NEW_ID" "$T/docker.log"'
rm -rf "$T"

echo "[13] 전환 전 확인: 정상 줄이 늦게 나오면 기다렸다가 전환한다"
setup 8080 blue
FAKE_LOGS_LATE=3 run_bg
check "성공 코드" '[ "$RC" -eq 0 ]'
check "4번째에 읽음" '[ "$(cat "$T/logs_calls")" = "4" ]'
check "upstream 이 8081" '[ "$(upstream_port)" = "8081" ]'
rm -rf "$T"

echo "[14] 전환 전 확인: 로그 값이 없거나 다르면 전환하지 않는다"
log_case() {   # $1: 설명, $2: 로그 파일 내용
  echo "  - $1"
  setup 8080 blue
  printf '%s\n' "$2" > "$T/logs/$NEW_ID"
  BG_RUNTIME_TRIES=3 run_bg
  check_blocked "Tomcat 확인 실패"
  rm -rf "$T"
}
AT=2026-01-02T00:00:30Z
log_case "줄이 없음" "$AT 다른 로그"
log_case "이전 실행의 로그만 있음" "2026-01-01T00:00:00Z $GOOD"
log_case "Tomcat 버전이 다름" "$AT ${GOOD/10.1.62/10.1.36}"
log_case "헤더 한도가 다름" "$AT ${GOOD/1024/512}"
log_case "파트 한도가 다름" "$AT ${GOOD/=25/=50}"
log_case "값이 빠짐(형식 오류)" "$AT ${GOOD/ maxPartCount=25/}"
log_case "뒤에 다른 글자가 붙음(형식 오류)" "$AT ${GOOD/=25/=250}"
log_case "같은 줄이 중복됨" "$AT $GOOD
$AT $GOOD"
log_case "서로 다른 줄이 함께 있음" "$AT $GOOD
$AT ${GOOD/1024/512}"

echo "  - 다른 컨테이너의 로그만 있음"
setup 8080 blue
mv "$T/logs/$NEW_ID" "$T/logs/$OLD_ID"
BG_RUNTIME_TRIES=3 run_bg
check_blocked "Tomcat 확인 실패"
rm -rf "$T"

echo "[15] 전환 전 확인: 명령 실패·시간 초과·상태 확인 실패면 전환하지 않는다"
block_case() {   # $1: 설명, $2: 이유 문구, 나머지: 환경 변수
  echo "  - $1"
  setup 8080 blue
  local reason=$2; shift 2
  export "$@"
  run_bg
  local v; for v in "$@"; do unset "${v%%=*}"; done
  check_blocked "$reason"
  rm -rf "$T"
}
block_case "로그를 읽지 못함" "로그를 읽지 못함" FAKE_LOGS_FAIL=1
block_case "로그 명령이 멈춤" "로그를 읽지 못함" FAKE_LOGS_HANG=1 BG_CMD_TIMEOUT=1
block_case "전환 직전 상태 확인 실패" "전환 직전 상태 확인 실패" FAKE_LATE_HEALTH_FAIL=1
block_case "전환 직전 상태를 읽지 못함" "새 컨테이너 상태를 읽지 못함" FAKE_INSPECT_FAIL_AT=2
block_case "컨테이너가 다시 시작함" "바뀌었거나 다시 시작함" FAKE_CHANGE=restart FAKE_CHANGE_AT=2
block_case "컨테이너 ID 가 바뀜" "바뀌었거나 다시 시작함" FAKE_CHANGE=id FAKE_CHANGE_AT=2
block_case "컨테이너가 멈춤" "바뀌었거나 다시 시작함" FAKE_CHANGE=stopped FAKE_CHANGE_AT=2
block_case "띄운 직후부터 재시작됨" "처음 실행 상태가 아님" FAKE_CHANGE=restart FAKE_CHANGE_AT=1

echo "  - 띄운 직후 컨테이너 정보를 읽지 못함"
setup 8080 blue
FAKE_INSPECT_FAIL_AT=1 run_bg
check_blocked "실패(rc="
rm -rf "$T"

echo "  - build.gradle.kts 에서 버전을 읽지 못함"
setup 8080 blue
echo 'extra["other.version"] = "1.0.0"' > "$T/deploy/build.gradle.kts"
run_bg
check_blocked "Tomcat 버전을 하나로 읽지 못함"
rm -rf "$T"

echo "[16] 막힌 배포 뒤에 정상 배포를 하면 전환된다"
setup 8080 blue
FAKE_LOGS_FAIL=1 run_bg
check_blocked "로그를 읽지 못함"
rm -f "$T/inspects"
run_bg
check "성공 코드" '[ "$RC" -eq 0 ]'
check "upstream 이 8081, active 가 green" '[ "$(upstream_port)" = "8081" ] && [ "$(active)" = "green" ]'
rm -rf "$T"

echo "[17] 실제 파일: 배포 스크립트가 버전을 읽을 수 있고, 기대하는 한도가 앱 설정과 같다"
setup "" ""
ROOT="$(cd "$(dirname "$SCRIPT")" && pwd)"
CONFIG="$ROOT/src/main/kotlin/com/project/byeoldori/config/TomcatMultipartConfig.kt"
VERSION=$(tr -d '\r' < "$ROOT/build.gradle.kts" | sed -nE 's/^extra\["tomcat\.version"\] = "([^"]*)"[[:space:]]*$/\1/p')
HEADER=$(tr -d '\r' < "$CONFIG" | sed -nE 's/^ *const val MAX_PART_HEADER_SIZE = ([0-9]+)$/\1/p')
PARTS=$(tr -d '\r' < "$CONFIG" | sed -nE 's/^ *const val MAX_PART_COUNT = ([0-9]+)$/\1/p')
echo "version=$VERSION header=$HEADER parts=$PARTS" > "$T/out.log"
check "Tomcat 버전 하나" '[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]'
check "한도가 같음" 'grep -q "^WANT_PART_LIMITS=\"maxPartHeaderSize=$HEADER maxPartCount=$PARTS\"" "$SCRIPT"'
rm -rf "$T"

echo "[18] 되돌리기: 정지된 구 색을 켜고 확인한 뒤 전환하고, 문제의 색을 정지한다"
setup 8081 green
run_rb "$OLD_ID"
check "성공 코드" '[ "$RC" -eq 0 ]'
check "upstream 이 8080, active 가 blue" '[ "$(upstream_port)" = "8080" ] && [ "$(active)" = "blue" ]'
check "상태와 예보 적재를 확인" 'grep -q "127.0.0.1:8080/actuator/health$" "$T/curl.log" && grep -q "127.0.0.1:8080/actuator/health/warm" "$T/curl.log"'
check "기록한 ID 를 켜고 문제의 색을 정지(지우지 않음)" 'grep -q "^start $OLD_ID" "$T/docker.log" && grep -q "^stop -t 35 app-green" "$T/docker.log" && ! grep -q "^rm " "$T/docker.log"'
check "빌드하지 않음" '! grep -q "build" "$T/docker.log"'
rm -rf "$T"

echo "[19] 되돌리기 실패: nginx 와 서비스 중인 색(green)은 그대로 둔다"
rb_case() {   # $1: 설명, $2: 이유 문구, $3: started|untouched, $4: 인자로 넘길 ID, 나머지: 환경 변수
  echo "  - $1"
  setup 8081 green
  local reason=$2 expect=$3 id=$4; shift 4
  [ "$#" -gt 0 ] && export "$@"
  BG_HEALTH_TRIES=2 BG_WARM_TRIES=2 run_rb "$id"
  local v; for v in "$@"; do unset "${v%%=*}"; done
  check "실패 코드" '[ "$RC" -ne 0 ]'
  check "이유 출력: $reason" 'grep -qF "$reason" "$T/out.log"'
  check "upstream 8081, active green 그대로" '[ "$(upstream_port)" = "8081" ] && [ "$(active)" = "green" ]'
  check "서비스 중인 green 을 정지하지 않음" '! grep -q "^stop.*app-green" "$T/docker.log"'
  if [ "$expect" = "started" ]; then
    check "켠 컨테이너만 다시 정지" 'grep -q "^stop -t 35 $OLD_ID" "$T/docker.log"'
  else
    check "아무 컨테이너도 켜지 않음" '! grep -q "^start" "$T/docker.log"'
  fi
  rm -rf "$T"
}
rb_case "ID 를 넣지 않음" "전체 ID" untouched ""
rb_case "기록한 컨테이너와 다름" "기록한 컨테이너가 아니거나" untouched "$NEW_ID"
rb_case "구 색이 없음" "app-blue 이 없음" untouched "$OLD_ID" FAKE_NO_OLD=1
rb_case "켜기 실패" "다시 정지" started "$OLD_ID" FAKE_START_FAIL=1
rb_case "상태 확인 실패" "상태 확인 실패" started "$OLD_ID" FAKE_HEALTH_FAIL=1
rb_case "예보 적재 실패" "예보 적재 확인 실패" started "$OLD_ID" FAKE_WARM_FAIL=1
rb_case "켠 뒤 다시 시작함" "바뀌었거나 다시 시작함" started "$OLD_ID" FAKE_CHANGE=restart FAKE_CHANGE_AT=4

echo "  - nginx reload 실패: upstream 을 되돌리고 두 색 모두 유지"
setup 8081 green
FAKE_RELOAD_FAIL=1 run_rb "$OLD_ID"
check "실패 코드" '[ "$RC" -ne 0 ]'
check "upstream 8081, active green 으로 복구" '[ "$(upstream_port)" = "8081" ] && [ "$(active)" = "green" ]'
check "어느 색도 정지하지 않음" '! grep -q "^stop" "$T/docker.log"'
rm -rf "$T"

echo "  - 배포가 실행 중이면 되돌리지 않음"
setup 8081 green
( exec 9>"$T/lock"; flock 9; "$REAL_SLEEP" 3 ) &
LOCK_PID=$!
"$REAL_SLEEP" 0.5
run_rb "$OLD_ID"
check "실패 코드" '[ "$RC" -ne 0 ]'
check "이유 출력" 'grep -q "배포가 실행 중" "$T/out.log"'
check "아무 컨테이너도 켜지 않음" '! grep -q "^start" "$T/docker.log"'
wait "$LOCK_PID"
rm -rf "$T"

[ "$FAILS" -eq 0 ] && echo "bluegreen_test: 모두 통과" || { echo "bluegreen_test: 실패 $FAILS 건"; exit 1; }
