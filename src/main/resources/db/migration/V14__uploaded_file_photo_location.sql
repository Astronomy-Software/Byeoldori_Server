-- V14: 사진 촬영 위치(uploaded_file.latitude·longitude·taken_at).
-- taken_at 은 카메라 현지 시각 그대로, taken_at_offset 은 EXIF OffsetTimeOriginal(예: +09:00, 없으면 NULL = 시간대 모름).
-- 사진을 올릴 때 원본 EXIF 에 GPS 좌표가 있으면 메타데이터를 지우기 전에 읽어 여기에 보관한다(관측지 위치 확인·보정용).
-- 공개 파일에서는 지금처럼 지우고, 이 값은 올린 본인(GET /users/me/photo-locations)과 서버 내부만 읽는다.
-- 파일 기록이 지워지면 함께 사라지고, 탈퇴하면 AccountDataPurgeService 가 비운다. 기존 행은 모두 NULL(위치 없음).
-- 모두 NULL 허용 컬럼이라 이전 버전 이미지로 되돌려도(ddl-auto=validate) 그대로 뜬다.
-- 엔티티: community/common/domain/UploadedFile.kt (컬럼 이름·타입을 그대로 맞출 것)
ALTER TABLE uploaded_file ADD COLUMN latitude DECIMAL(9,6) NULL;
ALTER TABLE uploaded_file ADD COLUMN longitude DECIMAL(9,6) NULL;
ALTER TABLE uploaded_file ADD COLUMN taken_at DATETIME(6) NULL;
ALTER TABLE uploaded_file ADD COLUMN taken_at_offset VARCHAR(6) NULL;
