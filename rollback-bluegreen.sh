#!/bin/bash
# 직전 배포의 컨테이너(정지된 반대 색)를 다시 켜서 트래픽을 되돌린다. 새로 빌드하지 않는다.
#   VM 에서: bash rollback-bluegreen.sh <되돌릴 컨테이너의 전체 ID>
# 되돌릴 컨테이너의 ID 는 배포 전에 기록해 둔다(docker inspect -f '{{.Id}}' app-blue). 다른 컨테이너가 켜지는 것을 막는다.
# 순서: 컨테이너 확인 → 시작 → 상태 확인 → 예보 적재 확인 → 같은 컨테이너인지 확인 → nginx 전환 → 문제의 색 정지.
# nginx 전환 전에 실패하면 켠 컨테이너만 다시 멈추고, 지금 서비스 중인 색과 nginx 는 그대로 둔다.
# 보안 업데이트를 되돌리면 그 취약점도 돌아오므로 장애일 때만 쓴다.
set -euo pipefail
trap '' PIPE
cd "${DEPLOY_DIR:-$HOME/byeoldori-server}"
UPSTREAM_CONF="${BG_UPSTREAM_CONF:-/etc/nginx/conf.d/byeoldori-upstream.conf}"
ACTIVE_FILE="${BG_ACTIVE_FILE:-/etc/nginx/byeoldori_active}"
CMD_TIMEOUT="${BG_CMD_TIMEOUT:-20}"
WANT_ID="${1:-}"

# 배포와 동시에 돌지 않게 deploy.yml 과 같은 잠금을 쓴다.
exec 9>"${BG_LOCK_FILE:-/tmp/byeoldori-deploy.lock}"
flock -n 9 || { echo "[RB] 배포가 실행 중 — 되돌리지 않음"; exit 1; }

if ! [[ "$WANT_ID" =~ ^[0-9a-f]{64}$ ]]; then
  echo "[RB] 되돌릴 컨테이너의 전체 ID(64자)를 넣어야 함"; exit 1
fi
case "$(grep -oE '127\.0\.0\.1:808[01]' "$UPSTREAM_CONF" | head -1)" in
  *:8080) BAD=blue; BACK=green; PORT=8081 ;;
  *:8081) BAD=green; BACK=blue; PORT=8080 ;;
  *) echo "[RB] nginx upstream 에서 서비스 중인 색을 읽지 못함"; exit 1 ;;
esac

inspect() { timeout "$CMD_TIMEOUT" docker inspect -f "$1" "app-$BACK"; }
ID=$(inspect '{{.Id}}') || { echo "[RB] app-$BACK 이 없음 — 되돌리지 않음"; exit 1; }
RUNNING=$(inspect '{{.State.Running}}') || { echo "[RB] app-$BACK 상태를 읽지 못함"; exit 1; }
if [ "$ID" != "$WANT_ID" ] || [ "$RUNNING" != "false" ]; then
  echo "[RB] app-$BACK 이 기록한 컨테이너가 아니거나 이미 실행 중(id=$ID running=$RUNNING) — 되돌리지 않음"; exit 1
fi
echo "[RB] $BAD 에서 $BACK(:$PORT, id=$ID)로 되돌림"

SWITCHING=0
cleanup() {
  local rc=$?
  [ "$rc" -eq 0 ] && return
  if [ "$SWITCHING" = "0" ]; then
    echo "[RB] 실패(rc=$rc) — app-$BACK 만 다시 정지, $BAD 가 계속 서비스" || true
    docker stop -t 35 "$ID" >/dev/null 2>&1 || true
  elif [ "$SWITCHING" = "1" ]; then
    echo "[RB] nginx 전환 실패(rc=$rc) — upstream 을 $BAD 로 복구, 두 색 모두 유지" || true
    sudo cp -p "$UPSTREAM_CONF.rollback.bak" "$UPSTREAM_CONF" || true
    if sudo nginx -t; then sudo systemctl reload nginx || true; fi
  fi
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

timeout "$CMD_TIMEOUT" docker start "$ID" >/dev/null
STATE_FORMAT='{{.Id}} {{.State.Running}} {{.RestartCount}} {{.State.StartedAt}}'
STATE=$(inspect "$STATE_FORMAT")

wait_up() {   # $1: 경로, $2: 시도 횟수(5초 간격)
  local i body
  for ((i = 1; i <= $2; i++)); do
    body=$(curl -sf --max-time 10 "http://127.0.0.1:$PORT$1") || body=""
    [[ "$body" == *'"status":"UP"'* ]] && return 0
    sleep 5
  done
  return 1
}
wait_up /actuator/health "${BG_HEALTH_TRIES:-72}" || { echo "[RB] 상태 확인 실패"; exit 1; }
wait_up /actuator/health/warm "${BG_WARM_TRIES:-60}" || { echo "[RB] 예보 적재 확인 실패"; exit 1; }
wait_up /actuator/health 1 || { echo "[RB] 전환 직전 상태 확인 실패"; exit 1; }
NOW=$(inspect "$STATE_FORMAT")
[ "$NOW" = "$STATE" ] || { echo "[RB] 켠 컨테이너가 바뀌었거나 다시 시작함"; exit 1; }

sudo cp -p "$UPSTREAM_CONF" "$UPSTREAM_CONF.rollback.bak"
SWITCHING=1
echo "upstream byeoldori_backend { server 127.0.0.1:$PORT; }" | sudo tee "$UPSTREAM_CONF" >/dev/null
sudo nginx -t
sudo systemctl reload nginx
SWITCHING=2
echo "$BACK" | sudo tee "$ACTIVE_FILE" >/dev/null
sleep 2
# 문제의 색은 원인을 볼 수 있게 지우지 않고 정지만 한다.
docker stop -t 35 "app-$BAD" >/dev/null || echo "[RB] 경고: app-$BAD 정지 실패 — 두 색이 함께 돌고 있으니 직접 정지해야 함"
echo "[RB] 완료 → $BACK"
