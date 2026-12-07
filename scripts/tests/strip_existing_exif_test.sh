#!/bin/bash
# scripts/strip-existing-exif.sh 테스트. docker 를 가짜 명령으로 바꿔 VM 없이 돈다.
#   bash scripts/tests/strip_existing_exif_test.sh
set -euo pipefail
SCRIPT="$(cd "$(dirname "$0")/.." && pwd)/strip-existing-exif.sh"
FAILS=0

setup() {   # $1: 실행 중인 컨테이너 이름(없으면 아무것도 안 떠 있음)
  T=$(mktemp -d)
  mkdir -p "$T/bin"
  cat > "$T/bin/docker" <<'EOF'
#!/bin/bash
echo "$*" >> "$FAKE_LOG/docker.log"
if [ "$1" = "inspect" ]; then
  [ "${@: -1}" = "${FAKE_RUNNING:-}" ] && { echo true; exit 0; }
  exit 1
fi
exit 0
EOF
  chmod +x "$T/bin/docker"
  : > "$T/docker.log"
  RUNNING="${1:-}"
}

run_s() {
  set +e
  PATH="$T/bin:$PATH" FAKE_LOG="$T" FAKE_RUNNING="$RUNNING" bash "$SCRIPT" "$@" > "$T/out.log" 2>&1
  RC=$?
  set -e
}

check() {   # $1: 설명, $2: 조건
  if eval "$2"; then echo "  ok - $1"; else echo "  FAIL - $1"; FAILS=$((FAILS + 1)); cat "$T/out.log"; fi
}

echo "[1] 기본은 dry-run: --apply 없이 jar 안의 정리 도구를 실행한다"
setup app-green
run_s
check "종료 코드 0" '[ "$RC" -eq 0 ]'
check "떠 있는 컨테이너(app-green)에서 실행" 'grep -q "^exec app-green java " "$T/docker.log"'
check "PropertiesLauncher 와 정리 도구 main" 'grep -q "loader.main=com.project.byeoldori.community.common.tools.StripExistingImageMetadataKt" "$T/docker.log" && grep -q "PropertiesLauncher /data/uploads" "$T/docker.log"'
check "--apply 를 넘기지 않음" '! grep -q -- "--apply" "$T/docker.log"'
rm -rf "$T"

echo "[2] --apply 를 주면 그대로 넘긴다"
setup app-blue
run_s --apply
check "종료 코드 0" '[ "$RC" -eq 0 ]'
check "app-blue 에서 --apply 로 실행" 'grep -q "^exec app-blue java .* /data/uploads --apply$" "$T/docker.log"'
rm -rf "$T"

echo "[3] 앱 컨테이너가 없으면 실행하지 않는다"
setup ""
run_s
check "종료 코드 1" '[ "$RC" -eq 1 ]'
check "exec 하지 않음" '! grep -q "^exec " "$T/docker.log"'
rm -rf "$T"

echo "[4] 모르는 인자는 거부한다(오타로 실제 실행되지 않게)"
setup app-blue
run_s --aply
check "종료 코드 2" '[ "$RC" -eq 2 ]'
check "exec 하지 않음" '! grep -q "^exec " "$T/docker.log"'
rm -rf "$T"

[ "$FAILS" -eq 0 ] && echo "strip_existing_exif_test: 모두 통과" || { echo "strip_existing_exif_test: 실패 $FAILS 건"; exit 1; }
