#!/usr/bin/env bash
# 이미 저장된 업로드 원본 이미지에서 EXIF(촬영 위치 GPS·기기·촬영 시각)·XMP·주석을 지운다. 1회성 운영 작업.
#
# 업로드할 때 메타데이터를 지우기 전에 올라온 사진(/data/uploads/yyyy/MM/dd/<uuid>.<ext>)이 대상이다.
# 썸네일·첨부·json 은 건드리지 않는다. 실제 처리는 앱 jar 안의 ExistingImageMetadataCleaner 가 하며,
# 업로드 경로와 같은 코드(ImageMetadataStripper)를 쓴다. 기본은 dry-run(바뀔 파일 수만 출력), --apply 를 줘야 바꾼다.
# 회전 정보(Orientation)가 있는 JPEG 는 회전을 픽셀에 적용해 다시 인코딩하고, 나머지는 무손실로 메타데이터만 뺀다.
#
# 사용(VM 에서):
#   bash scripts/strip-existing-exif.sh                 # 확인만(dry-run)
#   bash scripts/strip-existing-exif.sh --apply         # 실제로 바꿈
#   APP_CONTAINER=app-green bash scripts/strip-existing-exif.sh   # 컨테이너 직접 지정
#
# 실행 전에 업로드 볼륨 백업을 확인한다. 바꾼 뒤 Cloudflare 캐시에 예전 파일이 남아 있을 수 있으므로
# /files/* 캐시 비우기(purge)를 함께 한다.
set -euo pipefail

APPLY_ARG=""
for a in "$@"; do
  case "$a" in
    --apply) APPLY_ARG="--apply" ;;
    *) echo "알 수 없는 인자: $a (--apply 만 받는다)" >&2; exit 2 ;;
  esac
done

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
[ -n "$container" ] || { echo "실행 중인 앱 컨테이너를 찾지 못했다(app-blue/app-green/app). APP_CONTAINER 로 지정한다." >&2; exit 1; }

echo "컨테이너: $container, 대상: $BASE_DIR, 모드: ${APPLY_ARG:-dry-run}"
# 별도 JVM 으로 띄운다(운영 앱 JVM 과 힙을 나누지 않음). 큰 사진 재인코딩을 위해 힙 상한을 둔다.
# shellcheck disable=SC2086
"$DOCKER" exec "$container" java -Xmx512m -Djava.awt.headless=true \
  -cp /app/app.jar -Dloader.main="$MAIN_CLASS" \
  org.springframework.boot.loader.launch.PropertiesLauncher "$BASE_DIR" $APPLY_ARG
