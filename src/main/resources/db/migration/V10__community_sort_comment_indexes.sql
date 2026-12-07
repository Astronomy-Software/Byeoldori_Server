-- V10: 게시판 조회순·좋아요순 정렬과 댓글 목록 정렬용 인덱스.
-- 엔티티: community/post/domain/CommunityPost.kt, community/comment/domain/Comment.kt (인덱스 이름·컬럼을 그대로 맞출 것)
-- (H2 회귀 테스트 CommunitySortIndexMigrationTest 가 이 파일을 그대로 실행하므로 표준 SQL CREATE INDEX 로만 쓴다.
--  MySQL 8 은 이 문장을 ALTER TABLE ... ADD INDEX 와 같은 온라인 DDL(INPLACE, 잠금 없음)로 처리한다)
-- InnoDB 보조 인덱스는 끝에 PK(id)를 품고 있어, 같은 값끼리 id 순으로 정렬하는 쿼리도 이 인덱스 순서를 그대로 쓴다.

-- 1) 게시판 조회순·좋아요순(where type = ? order by view_count|like_count desc limit N)과 홈 인기 자유글(조회순).
--    인덱스가 (type, created_at) 뿐이라 해당 타입 글 전체를 읽고 filesort 했다.
CREATE INDEX idx_community_type_view ON community (type, view_count);
CREATE INDEX idx_community_type_like ON community (type, like_count);

-- 2) 댓글 목록(where post_id = ? order by created_at, id). post_id FK 인덱스만 있어 글의 댓글 전체를 filesort 했다.
CREATE INDEX idx_comment_post_created ON comment (post_id, created_at);
