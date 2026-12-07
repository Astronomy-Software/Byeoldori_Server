package com.project.byeoldori.community.post.repository

import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.post.domain.CommunityPost
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import jakarta.persistence.LockModeType

private const val VISIBLE =
    "(p.type <> com.project.byeoldori.community.common.domain.PostType.EDUCATION or exists (select 1 from EducationPost e where e.post = p and e.status = com.project.byeoldori.community.common.domain.EducationStatus.PUBLISHED))"

private const val NATIVE_VISIBLE =
    "(type <> 'EDUCATION' OR EXISTS (SELECT 1 FROM education_post e WHERE e.post_id = community.id AND e.status = 'PUBLISHED'))"

interface CommunityPostRepository : JpaRepository<CommunityPost, Long> {
    // 목록·홈·검색은 PostListRow(글 행 값 + 작성자 id·닉네임·프로필, 자유글만 본문 앞부분)만 읽는다.
    // 본문 LONGTEXT 전체와 User 엔티티(권한 포함)를 읽지 않는다. 정렬(Pageable 의 Sort)은 첫 별칭 p 기준으로 붙는다.

    // 공개 목록용 — 교육 게시글은 발행(PUBLISHED)된 것만. 작성 중(DRAFT)은 작성자 외에 보이면 안 된다.
    @Query(
        value = PostListRow.SELECT + "where p.type = :type and " + VISIBLE,
        countQuery = "select count(p) from CommunityPost p where p.type = :type and " + VISIBLE
    )
    fun findVisibleByType(@Param("type") type: PostType, pageable: Pageable): Page<PostListRow>

    // 홈 화면용 — 같은 조건이지만 전체 개수는 쓰지 않으므로 count 쿼리를 내지 않는다(List 반환)
    @Query(PostListRow.SELECT + "where p.type = :type and " + VISIBLE)
    fun findTopVisibleByType(@Param("type") type: PostType, pageable: Pageable): List<PostListRow>

    // FULLTEXT 검색 (MATCH-AGAINST, Boolean Mode) — native query는 Sort 미지원, ORDER BY 직접 명시.
    // 같은 작성 시각끼리는 id 내림차순으로 고정해 페이지 경계에서 글이 겹치거나 빠지지 않게 한다(게시판 목록과 같은 규칙).
    // 글 id 만 고르고(본문을 읽지 않음) 요약 행은 findRowsByIds 로 읽는다
    @Query(
        value = "SELECT id FROM community WHERE type = :type AND MATCH(title) AGAINST (:keyword IN BOOLEAN MODE) AND " + NATIVE_VISIBLE + " ORDER BY created_at DESC, id DESC",
        countQuery = "SELECT COUNT(*) FROM community WHERE type = :type AND MATCH(title) AGAINST (:keyword IN BOOLEAN MODE) AND " + NATIVE_VISIBLE,
        nativeQuery = true
    )
    fun searchByTitle(@Param("type") type: String, @Param("keyword") keyword: String, pageable: Pageable): Page<Long>

    @Query(
        value = "SELECT id FROM community WHERE type = :type AND MATCH(content) AGAINST (:keyword IN BOOLEAN MODE) AND " + NATIVE_VISIBLE + " ORDER BY created_at DESC, id DESC",
        countQuery = "SELECT COUNT(*) FROM community WHERE type = :type AND MATCH(content) AGAINST (:keyword IN BOOLEAN MODE) AND " + NATIVE_VISIBLE,
        nativeQuery = true
    )
    fun searchByContent(@Param("type") type: String, @Param("keyword") keyword: String, pageable: Pageable): Page<Long>

    // 검색 결과·천체 태그 글처럼 id 로 고른 글의 요약 행. 순서는 보장하지 않는다(호출자가 맞춘다)
    @Query(PostListRow.SELECT + "where p.id in :ids")
    fun findRowsByIds(@Param("ids") ids: Collection<Long>): List<PostListRow>

    // 본문 앞부분만으로 요약을 확정하지 못한 자유글의 본문 전체(LexicalPlainText.summarizeHead 가 null 인 드문 경우)
    @Query("select p.id as id, p.content as content from CommunityPost p where p.id in :ids")
    fun findContentsByIds(@Param("ids") ids: Collection<Long>): List<PostContentView>

    // 한 글자 검색어용 LIKE 대체(ngram FULLTEXT 는 2글자 미만을 못 찾음). pattern 은 SearchKeyword 가 이스케이프한 값.
    // 본문(LONGTEXT) LIKE 는 매번 전체 본문을 훑어서 두지 않는다 — 한 글자 본문 검색은 서비스에서 400
    @Query(
        value = PostListRow.SELECT + "where p.type = :type and p.title like concat('%', :pattern, '%') escape '!' and " + VISIBLE,
        countQuery = "select count(p) from CommunityPost p where p.type = :type and p.title like concat('%', :pattern, '%') escape '!' and " + VISIBLE
    )
    fun findVisibleByTypeAndTitleLike(@Param("type") type: PostType, @Param("pattern") pattern: String, pageable: Pageable): Page<PostListRow>

    // 닉네임 검색은 FULLTEXT 부적합 (짧은 값) → LIKE. nickname 은 SearchKeyword.escapeLike 로 이스케이프한 값
    @Query(
        value = PostListRow.SELECT + "where p.type = :type and a.nickname like concat('%', :nickname, '%') escape '!' and " + VISIBLE,
        countQuery = "select count(p) from CommunityPost p where p.type = :type and p.author.nickname like concat('%', :nickname, '%') escape '!' and " + VISIBLE
    )
    fun findVisibleByTypeAndAuthorNickname(@Param("type") type: PostType, @Param("nickname") nickname: String, pageable: Pageable): Page<PostListRow>

    // 관측지 상세의 후기 목록. review_post.observation_site_id 는 FK 인덱스가 있어 추가 인덱스는 두지 않는다.
    // exists 대신 내부 조인으로 써서 옵티마이저가 그 관측지의 후기(review_post)부터 좁혀 읽을 수 있게 한다
    // (review_post 의 PK 가 post_id 라 글 하나에 최대 한 행이어서 결과가 중복되지 않는다).
    // count 도 review_post 를 기준으로 센다. 정렬(Pageable 의 Sort)은 첫 별칭 p 기준으로 붙는다
    @Query(
        value = PostListRow.SELECT + "join ReviewPost r on r.post = p where r.observationSite.id = :siteId and p.type = com.project.byeoldori.community.common.domain.PostType.REVIEW",
        countQuery = "select count(r) from ReviewPost r where r.observationSite.id = :siteId and r.post.type = com.project.byeoldori.community.common.domain.PostType.REVIEW"
    )
    fun findReviewsBySiteId(@Param("siteId") siteId: Long, pageable: Pageable): Page<PostListRow>

    @Query("SELECT SUM(p.likeCount) FROM ReviewPost r JOIN r.post p WHERE r.observationSite.id = :siteId")
    fun sumLikesBySiteId(@Param("siteId") siteId: Long): Long?

    // 영속성 컨텍스트를 비우지 않는다(clearAutomatically 없음) — 비우면 상세 조회가 글·작성자·권한을 다시 읽어야 했다.
    // 그래서 이 트랜잭션에서 이미 읽은 엔티티는 증가 전 값이다. 호출자(PostService.detail)가 findRowById 로 글 행 값만 다시 읽는다.
    @Modifying(flushAutomatically = true)
    @Query("update CommunityPost p set p.viewCount = p.viewCount + 1 where p.id = :postId")
    fun increaseViewCount(@Param("postId") postId: Long): Int

    // 영속성 컨텍스트의 엔티티가 아닌 DB 의 현재 글 행 값(방금 올린 조회수 포함)을 읽는다. 작성자·댓글·좋아요·이미지는 읽지 않는다.
    // (EntityManager.refresh 는 cascade ALL 인 댓글·좋아요·이미지 컬렉션까지 모두 읽어 쓰지 않는다)
    @Query("select p.title as title, p.content as content, p.viewCount as viewCount, p.likeCount as likeCount, p.commentCount as commentCount, p.updatedAt as updatedAt from CommunityPost p where p.id = :postId")
    fun findRowById(@Param("postId") postId: Long): PostRowView?

    // 댓글·좋아요 수도 조회수처럼 원자적 증감으로만 바꾼다. 엔티티 필드를 고쳐 flush 하면
    // 트랜잭션 시작 때 읽은 값으로 행 전체를 다시 써서 동시에 올라간 다른 카운터를 덮어쓴다.
    // 0 아래로는 내려가지 않는다(이미 0 이면 0 행 갱신).
    @Modifying(flushAutomatically = true)
    @Query("update CommunityPost p set p.commentCount = p.commentCount + :delta where p.id = :postId and p.commentCount + :delta >= 0")
    fun addCommentCount(@Param("postId") postId: Long, @Param("delta") delta: Long): Int

    @Modifying(flushAutomatically = true)
    @Query("update CommunityPost p set p.likeCount = p.likeCount + :delta where p.id = :postId and p.likeCount + :delta >= 0")
    fun addLikeCount(@Param("postId") postId: Long, @Param("delta") delta: Long): Int

    // 좋아요·댓글 INSERT 는 FK 검사로 부모 게시글 행에 S 락을 잡고, 이어지는 카운터 UPDATE 는 X 락이 필요하다.
    // 서로 다른 사용자 두 명이 동시에 누르면 S 락을 쥔 채 서로의 X 락을 기다려 데드락(500)이 났다.
    // 트랜잭션 맨 앞에서 부모 행을 X 락(SELECT ... FOR UPDATE)으로 먼저 잡아 순서를 고정한다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from CommunityPost p where p.id = :postId")
    fun findByIdForUpdate(@Param("postId") postId: Long): CommunityPost?

    // 영속성 컨텍스트의 엔티티가 아닌 DB 의 현재 값(방금 원자적으로 바꾼 값 포함)을 읽는다
    @Query("select p.likeCount from CommunityPost p where p.id = :postId")
    fun findLikeCountById(@Param("postId") postId: Long): Long?
}