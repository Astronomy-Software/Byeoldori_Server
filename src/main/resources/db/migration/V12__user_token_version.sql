-- V12: access 토큰 버전(users.token_version).
-- access 토큰에 tv 클레임으로 넣고 JwtAuthenticationFilter 가 이 값과 비교한다. 로그아웃·비밀번호 변경·재설정·탈퇴 때
-- 1 씩 올려, 그 전에 발급된 access 토큰(최대 1시간 유효)을 바로 끊는다. tv 가 없는 기존 토큰은 0 으로 보므로
-- 배포 직후 지금 로그인된 세션은 그대로 쓰인다.
-- 엔티티: user/entity/User.kt (ddl-auto=validate 이므로 컬럼 이름·타입을 그대로 맞출 것)
-- (V10 은 커뮤니티 인덱스, V11 은 users 낙관적 잠금(@Version) 작업이 쓴다)
ALTER TABLE users ADD COLUMN token_version INT NOT NULL DEFAULT 0;
