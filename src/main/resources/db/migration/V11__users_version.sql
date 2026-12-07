-- V11: users 에 낙관적 잠금용 version 컬럼을 더한다(엔티티: user/entity/User.kt 의 @Version).
-- 같은 계정을 두 요청이 읽고 고치면 나중에 커밋하는 쪽이 앞의 변경(비밀번호 재설정·탈퇴 등)을 덮지 않고 충돌(409)로 끝난다.
-- 기존 행은 0 으로 시작한다. MySQL 8 은 기본값이 있는 컬럼 추가를 INSTANT 로 처리해 테이블을 다시 쓰지 않는다.
ALTER TABLE users ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
