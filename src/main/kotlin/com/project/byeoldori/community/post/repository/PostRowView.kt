package com.project.byeoldori.community.post.repository

import java.time.LocalDateTime

/** 글 상세 응답에서 다른 요청이 바꿀 수 있는 글 행 값(작성자·연관 컬렉션 없이 community 한 행만 읽는다). */
interface PostRowView {
    val title: String
    val content: String
    val viewCount: Long
    val likeCount: Long
    val commentCount: Long
    val updatedAt: LocalDateTime
}
