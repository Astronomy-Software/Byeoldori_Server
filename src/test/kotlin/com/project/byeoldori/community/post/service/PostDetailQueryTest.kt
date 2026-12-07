package com.project.byeoldori.community.post.service

import com.project.byeoldori.common.exception.NotFoundException
import com.project.byeoldori.community.common.domain.EducationStatus
import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.community.like.repository.LikeRepository
import com.project.byeoldori.community.post.domain.CommunityPost
import com.project.byeoldori.community.post.domain.EducationPost
import com.project.byeoldori.community.post.domain.ReviewPost
import com.project.byeoldori.community.post.repository.*
import com.project.byeoldori.education.program.repository.EducationProgramRepository
import com.project.byeoldori.observationsites.repository.ObservationSiteRepository
import com.project.byeoldori.star.service.ContentTargetService
import com.project.byeoldori.user.entity.User
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.time.LocalDateTime
import java.util.Optional

/**
 * 글 상세의 조회 횟수: 글은 한 번만 읽고(조회수 증가 뒤 다시 읽지 않음), 교육·후기 부가 정보는 그 타입 글일 때 한 번만 읽는다.
 * 조회수를 센 요청의 응답에는 이번 조회가 들어간다(+1).
 */
class PostDetailQueryTest {

    private val author = User(id = 1, email = "a@test.com", passwordHash = "x", name = "a", phone = "010", nickname = "작성자")
    private val other = User(id = 2, email = "b@test.com", passwordHash = "x", name = "b", phone = "011", nickname = "남")

    private val postRepo = mock(CommunityPostRepository::class.java)
    private val reviewRepo = mock(ReviewPostRepository::class.java)
    private val eduRepo = mock(EducationPostRepository::class.java)
    private val viewCounter = mock(PostViewCounter::class.java)
    private val service = PostService(
        postRepo, reviewRepo, eduRepo, mock(PostImageRepository::class.java),
        mock(FreePostRepository::class.java), mock(ObservationSiteRepository::class.java), mock(LikeRepository::class.java),
        mock(EducationRatingRepository::class.java), mock(StorageService::class.java), mock(ContentTargetService::class.java),
        mock(EducationProgramRepository::class.java), mock(UploadedFileService::class.java), viewCounter,
    )

    // DB 행: 증가 UPDATE 가 원자적으로 1 을 더하고, findRowById 는 그 행의 현재 값을 돌려준다
    private var dbViews = 0L
    private var dbTitle = "t"

    private fun row() = object : PostRowView {
        override val title get() = dbTitle
        override val content = "c"
        override val viewCount get() = dbViews
        override val likeCount = 0L
        override val commentCount = 0L
        override val updatedAt: LocalDateTime = LocalDateTime.of(2026, 12, 7, 0, 0)
    }

    private fun post(type: PostType, views: Long = 41) =
        CommunityPost(id = 10, author = author, type = type, title = "t", content = "c", viewCount = views).also { p ->
            dbViews = views
            `when`(postRepo.findById(10L)).thenReturn(Optional.of(p))
            doAnswer { dbViews += 1; 1 }.`when`(postRepo).increaseViewCount(10L)
            doAnswer { row() }.`when`(postRepo).findRowById(10L)
        }

    @Test
    fun `센 조회는 증가 뒤 글 행만 다시 읽어 응답에 반영하고, 글을 다시 조회하지는 않는다`() {
        post(PostType.FREE)
        `when`(viewCounter.firstView(10L, "a:x")).thenReturn(true)

        assertThat(service.detail(10, null, "a:x").viewCount).isEqualTo(42)
        verify(postRepo, times(1)).increaseViewCount(10L)
        verify(postRepo, times(1)).findRowById(10L)
        verify(postRepo, times(1)).findById(10L)
    }

    @Test
    fun `처음 읽은 뒤 다른 요청이 올린 조회수도 응답에 들어간다(같은 값을 읽은 두 조회가 같은 수를 돌려주지 않는다)`() {
        post(PostType.FREE)
        `when`(viewCounter.firstView(anyLong(), anyString())).thenReturn(true)
        // 처음 읽은 뒤 다른 조회자의 증가와 제목 수정이 먼저 커밋됨
        doAnswer { dbViews += 2; dbTitle = "고친 제목"; 1 }.`when`(postRepo).increaseViewCount(10L)

        val res = service.detail(10, null, "a:x")
        assertThat(res.viewCount).isEqualTo(43)
        assertThat(res.title).isEqualTo("고친 제목")
    }

    @Test
    fun `세지 않은 조회(24시간 중복·조회자 없음·작성자 본인)는 저장된 조회수 그대로다`() {
        post(PostType.FREE)
        `when`(viewCounter.firstView(10L, "a:x")).thenReturn(false)

        assertThat(service.detail(10, null, "a:x").viewCount).isEqualTo(41)
        assertThat(service.detail(10, null, null).viewCount).isEqualTo(41)
        assertThat(service.detail(10, author, "u:1").viewCount).isEqualTo(41)
        verify(postRepo, never()).increaseViewCount(anyLong())
        verify(postRepo, never()).findRowById(anyLong())
    }

    @Test
    fun `자유글은 교육·후기 부가 정보를 조회하지 않는다`() {
        post(PostType.FREE)
        val res = service.detail(10, other, "u:2")
        assertThat(res.review).isNull()
        assertThat(res.education).isNull()
        verify(eduRepo, never()).findById(anyLong())
        verify(reviewRepo, never()).findById(anyLong())
    }

    @Test
    fun `후기글은 후기 정보만 한 번 읽는다`() {
        val p = post(PostType.REVIEW)
        `when`(reviewRepo.findById(10L)).thenReturn(Optional.of(ReviewPost(id = 10, post = p, score = 4)))

        assertThat(service.detail(10, other, null).review!!.score).isEqualTo(4)
        verify(reviewRepo, times(1)).findById(10L)
        verify(eduRepo, never()).findById(anyLong())
    }

    @Test
    fun `교육글은 교육 정보를 한 번만 읽고, 작성 중이면 작성자 외에는 404 이며 조회수도 세지 않는다`() {
        val p = post(PostType.EDUCATION)
        `when`(eduRepo.findById(10L)).thenReturn(Optional.of(EducationPost(id = 10, post = p, status = EducationStatus.DRAFT)))
        `when`(viewCounter.firstView(anyLong(), anyString())).thenReturn(true)

        assertThatThrownBy { service.detail(10, null, "a:x") }.isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { service.detail(10, other, "u:2") }.isInstanceOf(NotFoundException::class.java)
        verify(viewCounter, never()).firstView(anyLong(), anyString())

        val mine = service.detail(10, author, "u:1")
        assertThat(mine.education!!.status).isEqualTo(EducationStatus.DRAFT)
        assertThat(mine.viewCount).isEqualTo(41)
        verify(eduRepo, times(3)).findById(10L)   // 상세 세 번 × 한 번씩
        verify(reviewRepo, never()).findById(anyLong())
        verify(postRepo, never()).increaseViewCount(anyLong())
    }

    @Test
    fun `발행된 교육글은 다른 사람이 보면 센다`() {
        val p = post(PostType.EDUCATION)
        `when`(eduRepo.findById(10L)).thenReturn(Optional.of(EducationPost(id = 10, post = p, status = EducationStatus.PUBLISHED)))
        `when`(viewCounter.firstView(10L, "u:2")).thenReturn(true)

        assertThat(service.detail(10, other, "u:2").viewCount).isEqualTo(42)
        verify(eduRepo, times(1)).findById(10L)
    }
}
