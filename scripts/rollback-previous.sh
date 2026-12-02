#!/bin/bash
# 배포가 남긴 이전 이미지(byeoldori-server:previous 등)로 앱을 되돌린다. VM 에서 직접 실행한다.
#   bash scripts/rollback-previous.sh check  [태그]   이전 이미지로 대기 색을 띄워 health 만 확인하고 다시 내린다(트래픽은 그대로)
#   bash scripts/rollback-previous.sh switch [태그]   이전 이미지로 대기 색을 띄우고 nginx 를 그쪽으로 바꾼 뒤 지금 색을 내린다
# 태그 기본값은 previous. 이전 이미지가 없으면 아무것도 바꾸지 않고, revert 커밋을 다시 배포하라고 안내한다.
# 주의: 새 버전이 DB 마이그레이션(Flyway)을 적용한 뒤라면 이전 버전이 기동하지 못할 수 있다(그때는 health 에서 멈추고 지금 색을 유지).
set -euo pipefail
trap '' PIPE   # deploy-bluegreen.sh 와 같은 이유(PTY 없는 SSH 가 끊겨도 trap 으로 정리)

MODE="${1:-}"
TAG="${2:-previous}"
usage() { echo "사용법: bash scripts/rollback-previous.sh check|switch [태그(기본 previous)]"; }
case "$MODE" in check|switch) ;; *) usage; exit 2 ;; esac
[[ "$TAG" =~ ^[A-Za-z0-9_.-]{1,64}$ ]] || { echo "[RB] 태그 형식이 다름: $TAG"; exit 2; }

cd "${DEPLOY_DIR:-$HOME/byeoldori-server}"
# 경로는 테스트(scripts/tests/rollback_previous_test.sh)에서만 바꾼다.
UPSTREAM_CONF="${BG_UPSTREAM_CONF:-/etc/nginx/conf.d/byeoldori-upstream.conf}"
ACTIVE_FILE="${BG_ACTIVE_FILE:-/etc/nginx/byeoldori_active}"
LOCK="${BG_LOCK:-/tmp/byeoldori-deploy.lock}"
IMAGE="${BG_APP_REPO:-byeoldori-server}:$TAG"
COMPOSE=(docker compose -f docker-compose.oci.yml -f docker-compose.bluegreen.yml)

if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
  echo "[RB] 이전 이미지 $IMAGE 가 없어 빠르게 되돌릴 수 없음. 바꾼 것 없음."
  echo "[RB] 되돌리려면 문제 커밋을 revert 해 main 에 병합한다(자동 배포, 약 7분)."
  exit 3
fi

# 배포(deploy.yml)와 같은 잠금을 잡아 겹치지 않게 한다.
exec 9>"$LOCK"
flock -n 9 || { echo "[RB] 배포가 실행 중 — 끝난 뒤 다시 실행"; exit 4; }

# 서비스 중인 색은 nginx 가 실제로 읽는 upstream 포트로 정한다(deploy-bluegreen.sh 와 같음).
case "$(grep -oE '127\.0\.0\.1:808[01]' "$UPSTREAM_CONF" 2>/dev/null | head -1)" in
  *:8080) ACTIVE=blue; STANDBY=green; PORT=8081 ;;
  *:8081) ACTIVE=green; STANDBY=blue; PORT=8080 ;;
  *) echo "[RB] 서비스 중인 색을 읽지 못함($UPSTREAM_CONF). 바꾼 것 없음."; exit 5 ;;
esac
echo "[RB] 서비스 중=app-$ACTIVE → $IMAGE 로 app-$STANDBY(:$PORT) 를 띄운다(mode=$MODE)"

# 전환 전에 실패·중단되면 띄운 대기 색을 내린다(서비스 중인 색은 건드리지 않음). 전환 중 실패하면 upstream 을 되돌린다.
SWITCHING=0
cleanup() {
  local rc=$?
  if [ "$rc" -ne 0 ] && [ "$SWITCHING" = "0" ]; then
    echo "[RB] 실패(rc=$rc) — app-$STANDBY 정지(app-$ACTIVE 유지). 원인: docker logs app-$STANDBY" || true
    docker update --restart=no "app-$STANDBY" >/dev/null 2>&1 || true
    docker stop "app-$STANDBY" >/dev/null 2>&1 || true
  elif [ "$rc" -ne 0 ] && [ "$SWITCHING" = "1" ] && [ -f "$UPSTREAM_CONF.bak" ]; then
    echo "[RB] 전환 실패(rc=$rc) — upstream 을 app-$ACTIVE 로 되돌림" || true
    sudo cp -p "$UPSTREAM_CONF.bak" "$UPSTREAM_CONF" || true
    if sudo nginx -t; then sudo systemctl reload nginx || true; fi
  fi
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

docker rm -f "app-$STANDBY" >/dev/null 2>&1 || true
APP_IMAGE="$IMAGE" "${COMPOSE[@]}" up -d --no-deps --no-build "app-$STANDBY"

OK=0
for i in $(seq 1 "${BG_HEALTH_TRIES:-72}"); do
  if curl -sf "http://127.0.0.1:$PORT/actuator/health" | grep -q '"status":"UP"'; then OK=1; break; fi
  sleep 5
done
[ "$OK" = "1" ] || { echo "[RB] app-$STANDBY health 실패 — 전환하지 않음"; exit 1; }

if [ "$MODE" = "check" ]; then
  docker update --restart=no "app-$STANDBY" >/dev/null 2>&1 || true
  docker stop -t 35 "app-$STANDBY" >/dev/null 2>&1 || true
  echo "[RB] 확인 끝: $IMAGE 로 app-$STANDBY 가 기동됨(health UP). 트래픽은 옮기지 않았고 다시 내렸다."
  exit 0
fi

# switch: 예보 캐시가 적재될 때까지 기다린다(상한이 지나면 경고만 남기고 전환 — 되돌리기는 서비스 유지가 우선).
WARM=0
for i in $(seq 1 "${BG_WARM_TRIES:-60}"); do
  if curl -sf "http://127.0.0.1:$PORT/actuator/health/warm" | grep -q '"status":"UP"'; then WARM=1; break; fi
  sleep 5
done
[ "$WARM" = "1" ] || echo "[RB] 경고: 예보 캐시 적재를 상한 안에 확인 못 함 — 그대로 전환"

sudo rm -f "$UPSTREAM_CONF.bak"
sudo cp -p "$UPSTREAM_CONF" "$UPSTREAM_CONF.bak"
SWITCHING=1
echo "upstream byeoldori_backend { server 127.0.0.1:$PORT; }" | sudo tee "$UPSTREAM_CONF" >/dev/null
sudo nginx -t
sudo systemctl reload nginx
SWITCHING=2
echo "$STANDBY" | sudo tee "$ACTIVE_FILE" >/dev/null
docker update --restart=unless-stopped "app-$STANDBY" >/dev/null 2>&1 || true
sleep 2
docker update --restart=unless-stopped "app-$ACTIVE" >/dev/null 2>&1 || true
docker stop -t 35 "app-$ACTIVE" >/dev/null 2>&1 || true
echo "[RB] 되돌림: app-$STANDBY($IMAGE) 로 전환, app-$ACTIVE 정지. 원인을 고친 커밋을 배포하면 다시 새 버전이 된다."
