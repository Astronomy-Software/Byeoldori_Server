#!/bin/bash
# scripts/rollback-previous.sh 테스트. docker·sudo·nginx·systemctl·curl·flock 을 가짜 명령으로 바꿔 VM 없이 돈다.
#   bash scripts/tests/rollback_previous_test.sh
set -euo pipefail
SCRIPT="$(cd "$(dirname "$0")/.." && pwd)/rollback-previous.sh"
FAILS=0

setup() {   # $1: upstream 포트(없으면 파일 없음)
  T=$(mktemp -d)
  mkdir -p "$T/bin" "$T/deploy" "$T/nginx/conf.d"
  [ -n "${1:-}" ] && echo "upstream byeoldori_backend { server 127.0.0.1:$1; }" > "$T/nginx/conf.d/byeoldori-upstream.conf"
  echo blue > "$T/nginx/byeoldori_active"
  cat > "$T/bin/docker" <<'EOF'
#!/bin/bash
echo "APP_IMAGE=${APP_IMAGE:-} $*" >> "$FAKE_LOG/docker.log"
case "$*" in "image inspect "*) [ -n "${FAKE_NO_IMAGE:-}" ] && exit 1 ;; esac
exit 0
EOF
  printf '#!/bin/bash\nexec "$@"\n' > "$T/bin/sudo"
  printf '#!/bin/bash\n[ -n "${FAKE_NGINX_FAIL:-}" ] && exit 1\nexit 0\n' > "$T/bin/nginx"
  printf '#!/bin/bash\necho "$*" >> "$FAKE_LOG/systemctl.log"\n' > "$T/bin/systemctl"
  printf '#!/bin/bash\n[ -n "${FAKE_LOCK_BUSY:-}" ] && exit 1\nexit 0\n' > "$T/bin/flock"
  cat > "$T/bin/curl" <<'EOF'
#!/bin/bash
url="${@: -1}"
echo "$url" >> "$FAKE_LOG/curl.log"
[ -n "${FAKE_HEALTH_FAIL:-}" ] && exit 22
case "$url" in */actuator/health/warm) [ -n "${FAKE_WARM_FAIL:-}" ] && exit 22 ;; esac
echo '{"status":"UP"}'
EOF
  printf '#!/bin/bash\nexit 0\n' > "$T/bin/sleep"
  chmod +x "$T/bin/"*
  : > "$T/docker.log"; : > "$T/curl.log"
}

run_rb() {
  set +e
  PATH="$T/bin:$PATH" FAKE_LOG="$T" DEPLOY_DIR="$T/deploy" BG_LOCK="$T/lock" \
    BG_UPSTREAM_CONF="$T/nginx/conf.d/byeoldori-upstream.conf" BG_ACTIVE_FILE="$T/nginx/byeoldori_active" \
    BG_HEALTH_TRIES=3 BG_WARM_TRIES=3 bash "$SCRIPT" "$@" > "$T/out.log" 2>&1
  RC=$?
  set -e
}
upstream_port() { grep -oE '808[01]' "$T/nginx/conf.d/byeoldori-upstream.conf"; }
check() {
  if eval "$2"; then echo "  ok: $1"; else echo "  FAIL: $1"; FAILS=$((FAILS + 1)); sed 's/^/    | /' "$T/out.log"; fi
}

echo "[1] 이전 이미지가 없으면 아무것도 바꾸지 않고 revert 재배포를 안내한다"
setup 8080
FAKE_NO_IMAGE=1 run_rb check
check "종료 코드 3" '[ "$RC" -eq 3 ]'
check "안내 문구" 'grep -q "revert" "$T/out.log" && grep -q "byeoldori-server:previous 가 없어" "$T/out.log"'
check "컨테이너를 만들거나 내리지 않음" '! grep -qE " (up|rm|stop|update) " "$T/docker.log"'
check "upstream 그대로" '[ "$(upstream_port)" = "8080" ]'
rm -rf "$T"

echo "[2] check: 이전 이미지로 대기 색을 띄워 health 를 보고 다시 내린다(트래픽은 그대로)"
setup 8080
run_rb check
check "성공 코드" '[ "$RC" -eq 0 ]'
check "대기 색(green)을 previous 이미지로, 빌드 없이 띄움" 'grep -q "^APP_IMAGE=byeoldori-server:previous compose .* up -d --no-deps --no-build app-green" "$T/docker.log"'
check "대기 색 포트(8081) health 확인" 'grep -q "127.0.0.1:8081/actuator/health$" "$T/curl.log"'
check "대기 색을 다시 내림" 'grep -q "stop -t 35 app-green" "$T/docker.log"'
check "서비스 중인 blue 는 건드리지 않음" '! grep -qE " (rm|stop|update)[^|]*app-blue" "$T/docker.log"'
check "upstream 그대로" '[ "$(upstream_port)" = "8080" ] && [ ! -f "$T/systemctl.log" ]'
rm -rf "$T"

echo "[3] switch: 대기 색으로 nginx 를 바꾸고 지금 색을 내린다"
setup 8081
run_rb switch
check "성공 코드" '[ "$RC" -eq 0 ]'
check "blue 를 previous 로 띄움" 'grep -q "^APP_IMAGE=byeoldori-server:previous compose .* up -d --no-deps --no-build app-blue" "$T/docker.log"'
check "upstream 이 8080" '[ "$(upstream_port)" = "8080" ]'
check "active 가 blue" '[ "$(cat "$T/nginx/byeoldori_active")" = "blue" ]'
check "nginx reload" 'grep -q "reload nginx" "$T/systemctl.log"'
check "green 정지" 'grep -q "stop -t 35 app-green" "$T/docker.log"'
rm -rf "$T"

echo "[4] 대기 색 health 실패: 대기 색만 내리고 upstream 은 그대로"
setup 8080
FAKE_HEALTH_FAIL=1 run_rb switch
check "실패 코드" '[ "$RC" -ne 0 ]'
check "대기 색(green) 정지" 'grep -q "stop app-green" "$T/docker.log"'
check "upstream 8080 유지" '[ "$(upstream_port)" = "8080" ]'
check "blue 는 건드리지 않음" '! grep -qE " (rm|stop|update)[^|]*app-blue" "$T/docker.log"'
rm -rf "$T"

echo "[5] nginx -t 실패: upstream 을 되돌린다"
setup 8080
FAKE_NGINX_FAIL=1 run_rb switch
check "실패 코드" '[ "$RC" -ne 0 ]'
check "upstream 8080 으로 복구" '[ "$(upstream_port)" = "8080" ]'
check "blue 를 내리지 않음" '! grep -q "stop -t 35 app-blue" "$T/docker.log"'
rm -rf "$T"

echo "[6] 배포가 실행 중(잠금)이면 아무것도 하지 않는다"
setup 8080
FAKE_LOCK_BUSY=1 run_rb check
check "종료 코드 4" '[ "$RC" -eq 4 ]'
check "컨테이너를 만들지 않음" '! grep -q " up " "$T/docker.log"'
rm -rf "$T"

echo "[7] 서비스 중인 색을 못 읽으면 아무것도 하지 않는다"
setup ""
run_rb check
check "종료 코드 5" '[ "$RC" -eq 5 ]'
check "컨테이너를 만들지 않음" '! grep -q " up " "$T/docker.log"'
rm -rf "$T"

echo "[8] 인자 검사: 모드가 없거나 태그 형식이 다르면 멈춘다, 다른 태그도 쓸 수 있다"
setup 8080
run_rb
check "모드 없음 → 2" '[ "$RC" -eq 2 ]'
run_rb check 'bad tag;rm'
check "태그 형식 오류 → 2" '[ "$RC" -eq 2 ]'
run_rb check prev-20261202050000
check "prev-시각 태그로 확인" '[ "$RC" -eq 0 ] && grep -q "^APP_IMAGE=byeoldori-server:prev-20261202050000 compose" "$T/docker.log"'
rm -rf "$T"

[ "$FAILS" -eq 0 ] && echo "rollback_previous_test: 모두 통과" || { echo "rollback_previous_test: 실패 $FAILS 건"; exit 1; }
