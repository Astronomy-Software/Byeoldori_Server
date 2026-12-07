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
case "$1" in
  inspect) [ "${@: -1}" = "${FAKE_RUNNING:-}" ] && { echo true; exit 0; }; exit 1 ;;
  exec)
    case "$*" in
      *" java "*) exit "${FAKE_JAVA_RC:-0}" ;;
      *" mktemp -d "*) [ -n "${FAKE_MKTEMP_FAIL:-}" ] && exit 1; n=$(cat "$FAKE_LOG/n" 2>/dev/null || echo 0); n=$((n+1)); echo $n > "$FAKE_LOG/n"; echo "/tmp/exif-backup.Ab12Cd3$n" ;;
    esac ;;
  cp) [ -n "${FAKE_CP_FAIL:-}" ] && exit 1; mkdir -p "$3"; touch "$3/copied" ;;
esac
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
check "PropertiesLauncher 와 정리 도구 main" 'grep -q "loader.main=com.project.byeoldori.community.common.tools.StripExistingImageMetadataKt" "$T/docker.log" && grep -q "PropertiesLauncher /data/uploads$" "$T/docker.log"'
check "--apply 를 넘기지 않음" '! grep -q -- "--apply" "$T/docker.log"'
rm -rf "$T"

echo "[2] --apply 는 백업 폴더가 없으면 실행하지 않는다"
setup app-blue
run_s --apply
check "종료 코드 2" '[ "$RC" -eq 2 ]'
check "exec 하지 않음" '! grep -q "^exec " "$T/docker.log"'
rm -rf "$T"

echo "[3] --apply --backup-dir: 컨테이너 임시 백업으로 실행하고 호스트로 꺼낸 뒤 지운다"
setup app-blue
run_s --apply --backup-dir "$T/host-backup"
check "종료 코드 0" '[ "$RC" -eq 0 ]'
check "mktemp -d 로 만든 임시 백업 폴더를 넘김" 'grep -q "^exec app-blue mktemp -d /tmp/exif-backup.XXXXXXXX$" "$T/docker.log" && grep -q "^exec app-blue java .* /data/uploads --apply --backup-dir=/tmp/exif-backup.Ab12Cd31$" "$T/docker.log"'
check "백업을 호스트로 꺼냄" '[ -f "$T/host-backup/copied" ]'
check "컨테이너 안의 백업은 지움" 'grep -q "^exec app-blue rm -rf -- /tmp/exif-backup.Ab12Cd31$" "$T/docker.log"'
rm -rf "$T"

echo "[4] 도구가 일부 파일을 처리하지 못하면(1) 백업은 꺼내고 종료 코드 1"
setup app-blue
FAKE_JAVA_RC=1 run_s --apply --backup-dir "$T/host-backup"
check "종료 코드 1" '[ "$RC" -eq 1 ]'
check "백업을 호스트로 꺼냄" '[ -f "$T/host-backup/copied" ]'
rm -rf "$T"

echo "[5] 백업 꺼내기가 실패하면 컨테이너 백업을 지우지 않고 종료 코드 4"
setup app-blue
FAKE_CP_FAIL=1 run_s --apply --backup-dir "$T/host-backup"
check "종료 코드 4" '[ "$RC" -eq 4 ]'
check "컨테이너 백업을 지우지 않음" '! grep -q "rm -rf" "$T/docker.log"'
rm -rf "$T"

echo "[5b] 컨테이너에 임시 백업 폴더를 만들지 못하면 도구를 실행하지 않고 4"
setup app-blue
FAKE_MKTEMP_FAIL=1 run_s --apply --backup-dir "$T/host-backup"
check "종료 코드 4" '[ "$RC" -eq 4 ]'
check "java 를 실행하지 않음" '! grep -q " java " "$T/docker.log"'
rm -rf "$T"

echo "[6] 비어 있지 않은 백업 폴더·모르는 인자는 거부하고, 앱 컨테이너가 없으면 실행하지 않는다"
setup app-blue
mkdir -p "$T/used"; touch "$T/used/x"
run_s --apply --backup-dir "$T/used"
check "비어 있지 않은 백업 폴더 → 2" '[ "$RC" -eq 2 ]'
run_s --aply
check "모르는 인자 → 2" '[ "$RC" -eq 2 ]'
check "exec 하지 않음" '! grep -q "^exec " "$T/docker.log"'
rm -rf "$T"
setup ""
run_s
check "컨테이너 없음 → 3" '[ "$RC" -eq 3 ]'
rm -rf "$T"

[ "$FAILS" -eq 0 ] && echo "strip_existing_exif_test: 모두 통과" || { echo "strip_existing_exif_test: 실패 $FAILS 건"; exit 1; }
