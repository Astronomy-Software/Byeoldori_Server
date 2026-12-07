#!/usr/bin/env bash
# 이미 저장된 업로드 원본 이미지에서 EXIF(촬영 위치 GPS·기기·촬영 시각)·XMP·주석을 지운다. 1회성 운영 작업.
#
# 업로드할 때 메타데이터를 지우기 전에 올라온 사진(/data/uploads/yyyy/MM/dd/<uuid>.<ext>)이 대상이다.
# 썸네일·첨부·json 은 건드리지 않는다. 실제 처리는 앱 jar 안의 ExistingImageMetadataCleaner 가 하며,
# 업로드 경로와 같은 코드(ImageMetadataStripper)를 쓴다. 기본은 dry-run(바뀔 파일 수만 출력)이다.
# 회전 정보(Orientation)가 있는 JPEG 는 회전을 픽셀에 적용해 다시 인코딩하고(1200만 화소 이하), 나머지는 무손실로 메타데이터만 뺀다.
#
# --apply 에는 호스트 백업 폴더(--backup-dir)가 꼭 있어야 한다. 도구는 바꾸기 전 원본을 컨테이너의 임시 백업 폴더에 복사하고,
# 끝나면 이 스크립트가 그 폴더를 호스트 백업 폴더로 꺼낸 뒤 컨테이너 안에서 지운다(백업에는 GPS 가 남아 있으므로
# 공개 서빙되는 /data/uploads 안에는 두지 않는다. 다 확인한 뒤 호스트 백업도 지운다).
#
# 사용(VM 에서):
#   bash scripts/strip-existing-exif.sh                                          # 확인만(dry-run)
#   bash scripts/strip-existing-exif.sh --apply --backup-dir ~/exif-backup-$(date +%Y%m%d)   # 실제로 바꿈
#   APP_CONTAINER=app-green bash scripts/strip-existing-exif.sh                  # 컨테이너 직접 지정
#
# 종료 코드: 0 성공, 1 처리하지 못한 파일이 있음(백업은 꺼냄), 2 인자 오류, 3 컨테이너 없음, 4 임시 백업 만들기·꺼내기 실패.
# 이미지 첨부(attach/ 의 jpg·jpeg·png·gif·webp, 내용이 이미지인 것)도 대상이다.
# 바꾼 뒤 Cloudflare 캐시에 예전 파일이 남아 있을 수 있으므로 /files/* 캐시 비우기(purge)를 함께 한다.
set -euo pipefail

APPLY=0
HOST_BACKUP=""
while [ $# -gt 0 ]; do
  case "$1" in
    --apply) APPLY=1 ;;
    --backup-dir) shift; HOST_BACKUP="${1:-}" ;;
    *) echo "알 수 없는 인자: $1 (--apply, --backup-dir <폴더> 만 받는다)" >&2; exit 2 ;;
  esac
  shift
done
if [ "$APPLY" = 1 ] && [ -z "$HOST_BACKUP" ]; then
  echo "--apply 에는 --backup-dir <호스트 폴더> 가 필요하다" >&2; exit 2
fi
if [ "$APPLY" = 1 ] && [ -e "$HOST_BACKUP" ] && [ -n "$(ls -A "$HOST_BACKUP" 2>/dev/null)" ]; then
  echo "백업 폴더가 비어 있지 않다: $HOST_BACKUP (새 폴더를 지정한다)" >&2; exit 2
fi

DOCKER="${DOCKER:-docker}"
BASE_DIR="${STORAGE_LOCAL_BASE_DIR:-/data/uploads}"
MAIN_CLASS="com.project.byeoldori.community.common.tools.StripExistingImageMetadataKt"

# 지금 떠 있는 앱 컨테이너(블루/그린 중 하나, 예전 단일 구성은 app)를 고른다
container="${APP_CONTAINER:-}"
if [ -z "$container" ]; then
  for c in app-blue app-green app; do
    if [ "$("$DOCKER" inspect -f '{{.State.Running}}' "$c" 2>/dev/null || true)" = "true" ]; then
      container="$c"; break
    fi
  done
fi
[ -n "$container" ] || { echo "실행 중인 앱 컨테이너를 찾지 못했다(app-blue/app-green/app). APP_CONTAINER 로 지정한다." >&2; exit 3; }

args=("$BASE_DIR")
TMP_BACKUP=""
if [ "$APPLY" = 1 ]; then
  # 실행마다 겹치지 않는 컨테이너 임시 백업 폴더(mktemp -d). 동시에 두 번 돌려도 서로의 백업을 지우지 않는다
  TMP_BACKUP="$("$DOCKER" exec "$container" mktemp -d /tmp/exif-backup.XXXXXXXX)" || TMP_BACKUP=""
  case "$TMP_BACKUP" in
    /tmp/exif-backup.?*) ;;
    *) echo "컨테이너에 임시 백업 폴더를 만들지 못했다" >&2; exit 4 ;;
  esac
  args+=(--apply "--backup-dir=$TMP_BACKUP")
fi

echo "컨테이너: $container, 대상: $BASE_DIR, 모드: $([ "$APPLY" = 1 ] && echo "apply(백업 → $HOST_BACKUP)" || echo dry-run)"
# 별도 JVM 으로 띄운다(운영 앱 JVM 과 힙을 나누지 않음). 큰 사진 재인코딩을 위해 힙 상한을 둔다.
set +e
"$DOCKER" exec "$container" java -Xmx512m -Djava.awt.headless=true \
  -cp /app/app.jar -Dloader.main="$MAIN_CLASS" \
  org.springframework.boot.loader.launch.PropertiesLauncher "${args[@]}"
rc=$?
set -e

if [ -n "$TMP_BACKUP" ]; then
  # 이 실행이 만든 폴더라 항상 있다(바꾼 파일이 없으면 비어 있다). 꺼내지 못하면 성공으로 끝내지 않는다
  mkdir -p "$(dirname "$HOST_BACKUP")"
  if "$DOCKER" cp "$container:$TMP_BACKUP" "$HOST_BACKUP"; then
    "$DOCKER" exec "$container" rm -rf -- "$TMP_BACKUP"
    echo "원본 백업: $HOST_BACKUP"
  else
    echo "백업 꺼내기 실패 — 컨테이너의 $TMP_BACKUP 에 남아 있다(컨테이너를 다시 만들기 전에 직접 꺼낸다)" >&2
    exit 4
  fi
fi
exit "$rc"
