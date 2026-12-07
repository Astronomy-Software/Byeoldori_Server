package com.project.byeoldori.community

import com.project.byeoldori.common.exception.NotFoundException
import com.project.byeoldori.community.comment.domain.Comment
import com.project.byeoldori.community.comment.repository.CommentRepository
import com.project.byeoldori.community.comment.service.CommentService
import com.project.byeoldori.community.common.domain.EducationStatus
import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.community.like.repository.CommentLikeRepository
import com.project.byeoldori.community.like.repository.LikeRepository
import com.project.byeoldori.community.post.domain.CommunityPost
import com.project.byeoldori.community.post.domain.EducationPost
import com.project.byeoldori.community.post.repository.*
import com.project.byeoldori.community.post.service.PostService
import com.project.byeoldori.education.program.repository.EducationProgramRepository
import com.project.byeoldori.notification.service.NotificationService
import com.project.byeoldori.observationsites.repository.ObservationSiteRepository
import com.project.byeoldori.star.service.ContentTargetService
import com.project.byeoldori.user.entity.User
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.PageImpl
import java.util.Optional

/** 비로그인 공개 조회: 프로필 사진 URL 비노출, 작성 중 교육글의 댓글 목록 비공개. */
class PublicReadPrivacyTest {

    private fun anyPageable(): Pageable { any(Pageable::class.java); return Pageable.unpaged() }
    private fun <T> eqK(v: T): T { org.mockito.ArgumentMatchers.eq(v); return v }

    private val photo = "https://example.com/p.png"
    private val author = User(id = 1, email = "a@test.com", passwordHash = "x", name = "a", phone = "010", nickname = "작성자", profileImageUrl = photo)
    private val other = User(id = 2, email = "b@test.com", passwordHash = "x", name = "b", phone = "011", nickname = "남")

    private val postRepo = mock(CommunityPostRepository::class.java)
    private val eduRepo = mock(EducationPostRepository::class.java)
    private val commentRepo = mock(CommentRepository::class.java)
    private val imgRepo = mock(PostImageRepository::class.java)
    private val likeRepo = mock(LikeRepository::class.java)

    private val postService = PostService(
        postRepo, mock(ReviewPostRepository::class.java), eduRepo, imgRepo, mock(FreePostRepository::class.java),
        mock(ObservationSiteRepository::class.java), likeRepo, mock(EducationRatingRepository::class.java),
        mock(StorageService::class.java), mock(ContentTargetService::class.java),
        mock(EducationProgramRepository::class.java), mock(UploadedFileService::class.java),
        mock(com.project.byeoldori.community.post.service.PostViewCounter::class.java),
    )
    private val commentService = CommentService(
        postRepo, commentRepo, mock(CommentLikeRepository::class.java), mock(NotificationService::class.java), eduRepo
    )

    private fun free(id: Long = 10) = CommunityPost(id = id, author = author, type = PostType.FREE, title = "글", content = "본문")

    @Test
    fun `글 상세 - 비로그인은 프로필 사진이 null, 로그인은 유지`() {
        val p = free()
        `when`(postRepo.findById(10L)).thenReturn(Optional.of(p))
        `when`(postRepo.increaseViewCount(10L)).thenReturn(1)
        `when`(eduRepo.findById(10L)).thenReturn(Optional.empty())

        assertThat(postService.detail(10, null).authorProfileImageUrl).isNull()
        assertThat(postService.detail(10, null).authorId).isEqualTo(1L)
        assertThat(postService.detail(10, other).authorProfileImageUrl).isEqualTo(photo)
    }

    @Test
    fun `글 목록 요약 - 비로그인은 프로필 사진이 null, 로그인은 유지`() {
        val p = PostListRow(
            id = 10, type = PostType.FREE, title = "글", authorId = 1, authorNickname = "작성자", authorProfileImageUrl = photo,
            viewCount = 0, likeCount = 0, commentCount = 0, createdAt = null, contentHead = "본문",
        )
        `when`(postRepo.findTopVisibleByType(eqK(PostType.REVIEW), anyPageable())).thenReturn(listOf(p))
        `when`(imgRepo.findByPostIdInOrderByPostIdAscSortOrderAsc(listOf(10L))).thenReturn(emptyList())

        assertThat(postService.getRecentReviews(null).single().authorProfileImageUrl).isNull()
        assertThat(postService.getRecentReviews(other).single().authorProfileImageUrl).isEqualTo(photo)
    }

    @Test
    fun `댓글 목록 - 비로그인은 프로필 사진이 null, 로그인은 유지`() {
        val c = Comment(id = 100, post = free(), author = author, content = "댓글")
        `when`(eduRepo.findById(10L)).thenReturn(Optional.empty())
        `when`(commentRepo.findByPostId(anyLong(), anyPageable())).thenReturn(PageImpl(listOf(c)))

        assertThat(commentService.list(10, 0, 20, null).content.single().authorProfileImageUrl).isNull()
        assertThat(commentService.list(10, 0, 20, other).content.single().authorProfileImageUrl).isEqualTo(photo)
    }

    @Test
    fun `삭제된 댓글은 로그인 여부와 상관없이 작성자 id·닉네임·프로필 사진을 내보내지 않는다`() {
        val gone = Comment(id = 101, post = free(), author = author, content = "삭제된 댓글입니다.").apply { deleted = true }
        val alive = Comment(id = 102, post = free(), author = author, content = "남은 댓글")
        `when`(eduRepo.findById(10L)).thenReturn(Optional.empty())
        `when`(commentRepo.findByPostId(anyLong(), anyPageable())).thenReturn(PageImpl(listOf(gone, alive)))

        for (viewer in listOf(null, other, author)) {
            val (d, a) = commentService.list(10, 0, 20, viewer).content
            assertThat(d.deleted).isTrue()
            assertThat(d.authorId).isEqualTo(CommentService.DELETED_AUTHOR_ID)
            assertThat(d.authorNickname).isNull()
            assertThat(d.authorProfileImageUrl).isNull()
            assertThat(d.content).isEqualTo("삭제된 댓글입니다.")
            assertThat(a.authorId).isEqualTo(1L)
            assertThat(a.authorNickname).isEqualTo("작성자")
        }
    }

    private fun education(status: EducationStatus): CommunityPost {
        val post = CommunityPost(id = 20, author = author, type = PostType.EDUCATION, title = "교육", content = "본문")
        `when`(eduRepo.findById(20L)).thenReturn(Optional.of(EducationPost(id = 20, post = post, status = status)))
        `when`(commentRepo.findByPostId(anyLong(), anyPageable())).thenReturn(PageImpl(emptyList()))
        return post
    }

    @Test
    fun `작성 중 교육글의 댓글 - 비로그인과 타인은 404, 작성자는 200`() {
        education(EducationStatus.DRAFT)

        assertThatThrownBy { commentService.list(20, 0, 20, null) }.isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { commentService.list(20, 0, 20, other) }.isInstanceOf(NotFoundException::class.java)
        assertThat(commentService.list(20, 0, 20, author).content).isEmpty()
    }

    private val notificationService = mock(NotificationService::class.java)
    private val writeCommentService = CommentService(
        postRepo, commentRepo, mock(CommentLikeRepository::class.java), notificationService, eduRepo
    )
    private val commentLikeRepo = mock(CommentLikeRepository::class.java)
    private val likeService = com.project.byeoldori.community.like.service.LikeService(
        likeRepo, commentRepo, postRepo, commentLikeRepo, notificationService,
        mock(org.springframework.data.redis.core.StringRedisTemplate::class.java), eduRepo,
    )

    @Test
    fun `작성 중 교육글에 남은 댓글을 달 수 없다(404, 저장·알림 없음)`() {
        val post = education(EducationStatus.DRAFT)
        `when`(postRepo.findByIdForUpdate(20L)).thenReturn(post)

        assertThatThrownBy { writeCommentService.write(20, other, "댓글") }.isInstanceOf(NotFoundException::class.java)
        org.mockito.Mockito.verify(postRepo, org.mockito.Mockito.never()).addCommentCount(anyLong(), anyLong())
        org.mockito.Mockito.verifyNoInteractions(notificationService)
    }

    @Test
    fun `작성 중 교육글의 글·댓글 좋아요 - 타인은 404, 작성자는 누를 수 있다`() {
        val post = education(EducationStatus.DRAFT)
        `when`(postRepo.findByIdForUpdate(20L)).thenReturn(post)
        val comment = Comment(id = 5, post = post, author = author, content = "작성자 댓글")
        `when`(commentRepo.findByIdForUpdate(5L)).thenReturn(comment)

        assertThatThrownBy { likeService.toggleAndCount(20, other) }.isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { likeService.toggleCommentLike(20, 5, other) }.isInstanceOf(NotFoundException::class.java)
        org.mockito.Mockito.verify(likeRepo, org.mockito.Mockito.never()).insertIgnore(anyLong(), anyLong())
        org.mockito.Mockito.verify(commentLikeRepo, org.mockito.Mockito.never()).existsByCommentIdAndUserId(anyLong(), anyLong())

        assertThat(likeService.toggleAndCount(20, author).liked).isTrue()
    }

    @Test
    fun `작성 중 교육글의 삭제된 댓글·다른 글 경로로 눌러도 타인에게는 댓글 상태(400) 대신 404 다`() {
        val post = education(EducationStatus.DRAFT)
        val deleted = Comment(id = 6, post = post, author = author, content = "삭제됨").apply { this.deleted = true }
        `when`(commentRepo.findByIdForUpdate(6L)).thenReturn(deleted)

        assertThatThrownBy { likeService.toggleCommentLike(20, 6, other) }.isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { likeService.toggleCommentLike(999, 6, other) }.isInstanceOf(NotFoundException::class.java)
        // 작성자에게는 지금처럼 댓글 상태를 알려 준다
        assertThatThrownBy { likeService.toggleCommentLike(20, 6, author) }
            .isInstanceOf(com.project.byeoldori.common.exception.InvalidInputException::class.java)
    }

    @Test
    fun `작성 중으로 돌아간 교육글의 댓글은 글 작성자가 아니면 고치거나 지울 때 404 다(권한 403·글 불일치보다 먼저)`() {
        val post = education(EducationStatus.DRAFT)
        val mine = Comment(id = 7, post = post, author = other, content = "발행 때 단 댓글")
        `when`(commentRepo.findById(7L)).thenReturn(Optional.of(mine))
        `when`(commentRepo.findByIdForUpdate(7L)).thenReturn(mine)
        val third = User(id = 3, email = "c@test.com", passwordHash = "x", name = "c", phone = "012", nickname = "셋")

        assertThatThrownBy { writeCommentService.update(20, 7, other, "수정") }.isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { writeCommentService.update(20, 7, third, "수정") }.isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { writeCommentService.update(999, 7, third, "수정") }.isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { writeCommentService.delete(20, 7, other) }.isInstanceOf(NotFoundException::class.java)
        assertThat(mine.content).isEqualTo("발행 때 단 댓글")
        assertThat(mine.deleted).isFalse()
    }

    @Test
    fun `발행된 교육글은 타인도 좋아요를 누를 수 있다`() {
        val post = education(EducationStatus.PUBLISHED)
        `when`(postRepo.findByIdForUpdate(20L)).thenReturn(post)
        assertThat(likeService.toggleAndCount(20, other).liked).isTrue()
    }

    @Test
    fun `발행된 교육글의 댓글은 비로그인도 조회된다`() {
        education(EducationStatus.PUBLISHED)

        assertThat(commentService.list(20, 0, 20, null).content).isEmpty()
    }
}
