package com.project.byeoldori.community.post.service

import com.project.byeoldori.common.exception.ErrorCode
import com.project.byeoldori.common.exception.NotFoundException
import com.project.byeoldori.community.common.domain.EducationStatus
import com.project.byeoldori.community.post.repository.EducationPostRepository
import com.project.byeoldori.user.entity.User

/**
 * 작성 중(DRAFT) 교육글은 작성자 외에는 없는 글로 취급한다(404).
 * 글 상세·댓글 목록·댓글 작성·좋아요가 모두 같은 규칙을 쓴다 — id 만 알면 남의 작성 중 글에
 * 댓글·좋아요를 남기고 작성자에게 알림을 보낼 수 있으면 안 된다. 교육글이 아니면 아무것도 하지 않는다.
 */
fun EducationPostRepository.requireVisibleTo(postId: Long, user: User?) {
    findById(postId).orElse(null)?.let { ep ->
        if (ep.status == EducationStatus.DRAFT && ep.post.author.id != user?.id) {
            throw NotFoundException(ErrorCode.POST_NOT_FOUND)
        }
    }
}
