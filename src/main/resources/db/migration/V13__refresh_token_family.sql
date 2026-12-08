-- V13: 리프레시 세션의 고정 식별자(refresh_tokens.family_id).
-- 재발급(회전)은 같은 행의 token_hash 만 바꾸므로, 로그아웃이 회전 전 토큰을 들고 오면 해시로는 그 세션을 찾지 못했다.
-- 이제 refresh 토큰에 fid 클레임(이 값)을 넣고, 회전해도 같은 값을 이어 준다. 로그아웃은 fid 로 그 세션을 지운다.
-- 기존 행은 자기 id 로 채운다(그 행의 다음 회전부터 새 refresh 토큰에 fid 가 들어간다). 새 행은 UUID 를 쓴다.
-- 엔티티: user/entity/RefreshToken.kt (컬럼·인덱스 이름을 그대로 맞출 것)
ALTER TABLE refresh_tokens ADD COLUMN family_id VARCHAR(64) NULL;
UPDATE refresh_tokens SET family_id = CONCAT('legacy-', id) WHERE family_id IS NULL;
CREATE INDEX idx_refresh_tokens_family_id ON refresh_tokens (family_id);
