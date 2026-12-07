package com.project.byeoldori.community.comment.service

import com.project.byeoldori.common.exception.ErrorCode
import com.project.byeoldori.common.exception.ForbiddenException
import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.common.exception.NotFoundException
import com.project.byeoldori.community.comment.domain.Comment
import com.project.byeoldori.community.comment.repository.CommentRepository
import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.like.repository.CommentLikeRepository
import com.project.byeoldori.community.post.domain.CommunityPost
import com.project.byeoldori.community.post.repository.CommunityPostRepository
import com.project.byeoldori.community.post.repository.EducationPostRepository
import com.project.byeoldori.notification.service.NotificationService
import com.project.byeoldori.user.entity.User
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import java.util.Optional

/**
 * 댓글 작성·수정·삭제의 소유권과 글-댓글 연결 검사(스프링 컨텍스트 없이 mock).
 * - 수정은 작성자만(관리자도 403), 거부되면 내용이 그대로다. 삭제된 댓글·없는 댓글 수정은 404.
 * - 다른 글의 댓글 id 로 수정·삭제하면 400(해당 게시글에 속한 댓글이 아님).
 * - 답글의 부모가 다른 글의 댓글이거나 답글이면 400, 부모·글이 없으면 404. 거부되면 저장·카운터·알림이 없다.
 * (삭제의 잠금·관리자 허용은 CommentDeleteLockTest 가 본다)
 */
class CommentOwnershipTest {

    private val postRepo = mock(CommunityPostRepository::class.java)
    private val commentRepo = mock(CommentRepository::class.java)
    private val commentLikeRepo = mock(CommentLikeRepository::class.java)
    private val notificationService = mock(NotificationService::class.java)
    private val service = CommentService(
        postRepo, commentRepo, commentLikeRepo, notificationService, mock(EducationPostRepository::class.java)
    )

    private val author = User(id = 1, email = "a@test.com", passwordHash = "x", name = "a", phone = "010", nickname = "작성자")
    private val stranger = User(id = 2, email = "s@test.com", passwordHash = "x", name = "s", phone = "010", nickname = "타인")
    private val admin = User(id = 3, email = "m@test.com", passwordHash = "x", name = "m", phone = "010", nickname = "관리자")
        .apply { roles = mutableSetOf("USER", "ADMIN") }

    private val post = CommunityPost(id = 10, author = author, type = PostType.FREE, title = "글", content = "본문")
    private val otherPost = CommunityPost(id = 20, author = stranger, type = PostType.FREE, title = "다른 글", content = "본문")

    private fun comment(id: Long, on: CommunityPost = post, by: User = author, deleted: Boolean = false, parent: Comment? = null) =
        Comment(id = id, post = on, author = by, content = "원래 댓글", deleted = deleted, parent = parent, depth = if (parent != null) 1 else 0)

    private fun stubFind(c: Comment) {
        `when`(commentRepo.findById(c.id!!)).thenReturn(Optional.of(c))
        `when`(commentRepo.findByIdForUpdate(c.id!!)).thenReturn(c)
    }

    // ── 수정 ──

    @Test
    fun `작성자는 수정할 수 있고 앞뒤 공백은 지운다`() {
        val c = comment(100).also(::stubFind)

        val res = service.update(10, 100, author, "  고친 댓글  ")

        assertThat(c.content).isEqualTo("고친 댓글")
        assertThat(res.content).isEqualTo("고친 댓글")
    }

    @Test
    fun `남의 댓글 수정은 403 이고 관리자도 마찬가지다 - 내용은 그대로`() {
        val c = comment(101).also(::stubFind)

        assertThatThrownBy { service.update(10, 101, stranger, "탈취") }
            .isInstanceOf(ForbiddenException::class.java)
            .hasMessage(ErrorCode.OWN_COMMENT_ONLY.message)
        assertThatThrownBy { service.update(10, 101, admin, "관리자 수정") }
            .isInstanceOf(ForbiddenException::class.java)
        assertThat(c.content).isEqualTo("원래 댓글")
    }

    @Test
    fun `다른 글의 댓글 id 로 수정하면 작성자 본인이어도 400`() {
        val c = comment(102, on = otherPost, by = author).also(::stubFind)

        assertThatThrownBy { service.update(10, 102, author, "옮겨 쓰기") }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessage(ErrorCode.INVALID_COMMENT_FOR_POST.message)
        assertThat(c.content).isEqualTo("원래 댓글")
    }

    @Test
    fun `삭제된 댓글·없는 댓글 수정은 404`() {
        comment(103, deleted = true).also(::stubFind)
        `when`(commentRepo.findById(999)).thenReturn(Optional.empty())

        assertThatThrownBy { service.update(10, 103, author, "되살리기") }
            .isInstanceOf(NotFoundException::class.java)
            .hasMessage(ErrorCode.COMMENT_NOT_FOUND.message)
        assertThatThrownBy { service.update(10, 999, author, "x") }
            .isInstanceOf(NotFoundException::class.java)
    }

    @Test
    fun `공백뿐인 내용으로는 수정할 수 없다`() {
        val c = comment(104).also(::stubFind)

        assertThatThrownBy { service.update(10, 104, author, "   ") }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessage(ErrorCode.COMMENT_CONTENT_EMPTY.message)
        assertThat(c.content).isEqualTo("원래 댓글")
    }

    // ── 삭제 ──

    @Test
    fun `다른 글의 댓글 id 로 삭제하면 관리자여도 400 이고 카운터를 건드리지 않는다`() {
        val c = comment(105, on = otherPost, by = stranger).also(::stubFind)

        assertThatThrownBy { service.delete(10, 105, admin) }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessage(ErrorCode.INVALID_COMMENT_FOR_POST.message)
        assertThat(c.deleted).isFalse()
        verify(postRepo, never()).addCommentCount(anyLong(), anyLong())
    }

    // ── 작성(답글) ──

    @Test
    fun `답글의 부모가 다른 글의 댓글이면 400 이고 저장·카운터·알림이 없다`() {
        `when`(postRepo.findByIdForUpdate(10)).thenReturn(post)
        comment(106, on = otherPost, by = stranger).also(::stubFind)

        assertThatThrownBy { service.write(10, stranger, "답글", parentId = 106) }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessage(ErrorCode.INVALID_PARENT_COMMENT.message)
        verify(commentRepo, never()).save(any(Comment::class.java))
        verify(postRepo, never()).addCommentCount(anyLong(), anyLong())
        verifyNoInteractions(notificationService)
    }

    @Test
    fun `답글에는 다시 답글을 달 수 없다`() {
        `when`(postRepo.findByIdForUpdate(10)).thenReturn(post)
        val root = comment(107)
        comment(108, parent = root).also(::stubFind)

        assertThatThrownBy { service.write(10, stranger, "답글의 답글", parentId = 108) }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessage(ErrorCode.CANNOT_REPLY_TO_REPLY.message)
        verify(commentRepo, never()).save(any(Comment::class.java))
    }

    @Test
    fun `없는 글이나 없는 부모 댓글에는 쓸 수 없다(404)`() {
        `when`(postRepo.findByIdForUpdate(999)).thenReturn(null)
        `when`(postRepo.findByIdForUpdate(10)).thenReturn(post)
        `when`(commentRepo.findById(998)).thenReturn(Optional.empty())

        assertThatThrownBy { service.write(999, stranger, "댓글") }
            .isInstanceOf(NotFoundException::class.java)
            .hasMessage(ErrorCode.POST_NOT_FOUND.message)
        assertThatThrownBy { service.write(10, stranger, "답글", parentId = 998) }
            .isInstanceOf(NotFoundException::class.java)
        verify(commentRepo, never()).save(any(Comment::class.java))
        verify(postRepo, never()).addCommentCount(anyLong(), anyLong())
    }

    @Test
    fun `parentId 가 0 이하이면 일반 댓글로 저장하고, 남의 글이면 글쓴이에게 알린다`() {
        `when`(postRepo.findByIdForUpdate(10)).thenReturn(post)
        `when`(commentRepo.save(any(Comment::class.java))).thenAnswer { inv ->
            val c = inv.getArgument<Comment>(0)
            Comment(id = 200, post = c.post, author = c.author, content = c.content, parent = c.parent, depth = c.depth)
        }

        val res = service.write(10, stranger, "반가워요", parentId = 0)

        assertThat(res.depth).isEqualTo(0)
        assertThat(res.parentId).isNull()
        verify(postRepo).addCommentCount(10, 1)
        verify(notificationService).notifyNewComment(1, "타인", "반가워요")
    }
}
