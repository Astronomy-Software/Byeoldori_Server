package com.project.byeoldori.community.post.repository

import com.project.byeoldori.community.common.domain.PostType
import java.time.LocalDateTime

/**
 * 목록·홈·검색 요약에 필요한 글 행 값. JPQL 생성자 식(select new ...)으로 읽는다.
 *
 * 본문(LONGTEXT) 전체와 작성자 엔티티(User·권한)는 읽지 않는다. 자유글만 요약을 만들려고 본문 앞부분
 * [contentHead](앞 [CONTENT_HEAD_SELECT]자, 다른 타입은 null)를 함께 읽는다.
 */
data class PostListRow(
    val id: Long,
    val type: PostType,
    val title: String,
    val authorId: Long,
    val authorNickname: String?,
    val authorProfileImageUrl: String?,
    val viewCount: Long,
    val likeCount: Long,
    val commentCount: Long,
    val createdAt: LocalDateTime?,
    val contentHead: String?,
) {
    /** 앞부분이 본문 전체인지 알 수 없을 만큼 길면 true(본문이 잘렸을 수 있음). */
    val contentHeadMaybeTruncated: Boolean get() = (contentHead?.length ?: 0) >= CONTENT_HEAD_SELECT

    companion object {
        /**
         * 쿼리가 읽는 본문 앞부분 글자 수. 이 길이를 다 채워 왔으면 잘렸을 수 있다고 본다.
         * MySQL SUBSTRING 은 코드포인트, H2 는 UTF-16 단위로 자르지만 둘 다 "본문이 이보다 짧으면 통째로 온다"는 같아,
         * 이 길이에 못 미치면 본문 전체다. 쿼리의 숫자(substring(p.content, 1, 4001))와 맞춘다.
         */
        const val CONTENT_HEAD_SELECT = 4001

        /** select new 에 쓰는 열 목록(별칭 p: CommunityPost, a: 작성자). */
        const val SELECT =
            "select new com.project.byeoldori.community.post.repository.PostListRow(" +
                "p.id, p.type, p.title, a.id, a.nickname, a.profileImageUrl, p.viewCount, p.likeCount, p.commentCount, p.createdAt, " +
                "case when p.type = com.project.byeoldori.community.common.domain.PostType.FREE then substring(p.content, 1, 4001) else null end) " +
                "from CommunityPost p join p.author a "
    }
}

/** 요약을 앞부분만으로 확정하지 못한 자유글의 본문 전체(드물다). */
interface PostContentView {
    val id: Long
    val content: String
}
