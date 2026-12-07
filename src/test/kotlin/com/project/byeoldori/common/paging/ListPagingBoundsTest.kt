package com.project.byeoldori.common.paging

import com.project.byeoldori.community.comment.repository.CommentRepository
import com.project.byeoldori.community.comment.service.CommentService
import com.project.byeoldori.community.common.domain.PostSearchBy
import com.project.byeoldori.community.common.domain.PostSortBy
import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.common.dto.PageResponse
import com.project.byeoldori.community.like.repository.CommentLikeRepository
import com.project.byeoldori.community.like.service.LikeService
import com.project.byeoldori.community.post.controller.PostController
import com.project.byeoldori.community.post.repository.CommunityPostRepository
import com.project.byeoldori.community.post.service.PostService
import com.project.byeoldori.notification.controller.NotificationController
import com.project.byeoldori.notification.repository.NotificationRepository
import com.project.byeoldori.notification.service.NotificationService
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.common.web.PublicListLimits
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.Pageable

/**
 * 게시글·댓글·알림 목록의 page/size 보정.
 * 예전에는 page=-1·size=0 이 IllegalArgumentException(→500)이었고, size 상한이 없어 ?size=100000 이 그대로 통과했다.
 * Mockito 기본 응답(Answer)으로 넘어간 Pageable 만 붙잡는다(Kotlin 에서 matcher 없이 쓰기 위함).
 */
class ListPagingBoundsTest {

    private val user = User(id = 1, email = "p@test.com", passwordHash = "x", name = "p", phone = "010")

    private class Captured { var pageable: Pageable? = null }

    // 호출 인자 중 Pageable 을 붙잡고, 반환 타입에 맞는 빈 페이지를 돌려주는 mock
    private inline fun <reified T> capturingMock(captured: Captured): T = mock(T::class.java) { inv ->
        inv.arguments.filterIsInstance<Pageable>().firstOrNull()?.let { captured.pageable = it }
        when (inv.method.returnType) {
            PageResponse::class.java -> PageResponse<Any>(emptyList(), 0, 0, 0, 0)
            org.springframework.data.domain.Page::class.java ->
                PageImpl<Any>(emptyList(), captured.pageable ?: Pageable.unpaged(), 0)
            else -> null
        }
    }

    private fun assertBadPage(block: () -> Unit) {
        assertThatThrownBy { block() }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessageContaining("페이지 번호")
    }

    @Test
    fun `게시글 목록 - 0 size 는 보정, 큰 size 는 50 으로 제한`() {
        val captured = Captured()
        val controller = PostController(capturingMock<PostService>(captured), mock(LikeService::class.java), mock(com.project.byeoldori.community.post.service.PostViewCounter::class.java))

        controller.list(PostType.FREE, 0, 0, PostSortBy.LATEST, null, PostSearchBy.TITLE, user)
        assertThat(captured.pageable!!.pageNumber).isEqualTo(0)
        assertThat(captured.pageable!!.pageSize).isEqualTo(1)

        controller.list(PostType.FREE, 2, 100000, PostSortBy.LATEST, null, PostSearchBy.TITLE, user)
        assertThat(captured.pageable!!.pageNumber).isEqualTo(2)
        assertThat(captured.pageable!!.pageSize).isEqualTo(50)
    }

    @Test
    fun `게시글 목록 정렬은 고른 기준 내림차순 뒤에 id 내림차순으로 동점 순서를 고정한다`() {
        val captured = Captured()
        val controller = PostController(capturingMock<PostService>(captured), mock(LikeService::class.java), mock(com.project.byeoldori.community.post.service.PostViewCounter::class.java))

        for (sortBy in PostSortBy.entries) {
            controller.list(PostType.FREE, 0, 20, sortBy, null, PostSearchBy.TITLE, null)
            assertThat(captured.pageable!!.sort.toList()).describedAs(sortBy.name).containsExactly(
                org.springframework.data.domain.Sort.Order.desc(sortBy.property),
                org.springframework.data.domain.Sort.Order.desc("id"),
            )
        }
    }

    @Test
    fun `댓글 목록 - 범위 밖 값은 보정되고 응답에도 보정값이 실린다`() {
        val captured = Captured()
        val service = CommentService(
            mock(CommunityPostRepository::class.java),
            capturingMock<CommentRepository>(captured),
            mock(CommentLikeRepository::class.java),
            mock(NotificationService::class.java),
            mock(com.project.byeoldori.community.post.repository.EducationPostRepository::class.java),
        )

        val res = service.list(postId = 1, page = 0, size = 100000, user = null)
        assertThat(captured.pageable!!.pageNumber).isEqualTo(0)
        assertThat(captured.pageable!!.pageSize).isEqualTo(100)
        assertThat(res.page).isEqualTo(0)
        assertThat(res.size).isEqualTo(100)

        service.list(postId = 1, page = 0, size = -5, user = null)
        assertThat(captured.pageable!!.pageSize).isEqualTo(1)
    }

    // ── page 번호 상한: 음수·1000 초과는 500 대신 400 ──

    @Test
    fun `게시글 목록 - page 는 0~1000 만 받고 밖이면 400`() {
        val captured = Captured()
        val controller = PostController(capturingMock<PostService>(captured), mock(LikeService::class.java), mock(com.project.byeoldori.community.post.service.PostViewCounter::class.java))

        controller.list(PostType.FREE, PublicListLimits.MAX_PAGE, 20, PostSortBy.LATEST, null, PostSearchBy.TITLE, null)
        assertThat(captured.pageable!!.pageNumber).isEqualTo(1000)

        for (bad in listOf(-1, 1001, Int.MAX_VALUE)) {
            assertBadPage { controller.list(PostType.FREE, bad, 50, PostSortBy.LATEST, null, PostSearchBy.TITLE, null) }
        }
    }

    @Test
    fun `댓글 목록 - page 는 0~1000 만 받고 밖이면 400`() {
        val captured = Captured()
        val service = CommentService(
            mock(CommunityPostRepository::class.java),
            capturingMock<CommentRepository>(captured),
            mock(CommentLikeRepository::class.java),
            mock(NotificationService::class.java),
            mock(com.project.byeoldori.community.post.repository.EducationPostRepository::class.java),
        )
        assertThat(service.list(postId = 1, page = 1000, size = 15, user = null).page).isEqualTo(1000)
        for (bad in listOf(-3, 1001, Int.MAX_VALUE)) {
            assertBadPage { service.list(postId = 1, page = bad, size = 15, user = null) }
        }
    }

    @Test
    fun `관측지 후기 목록 - page 는 0~1000 만 받고 밖이면 400`() {
        val siteRepo = mock(com.project.byeoldori.observationsites.repository.ObservationSiteRepository::class.java)
        org.mockito.Mockito.`when`(siteRepo.existsById(1L)).thenReturn(true)
        val captured = Captured()
        val postService = PostService(
            capturingMock<CommunityPostRepository>(captured),
            mock(com.project.byeoldori.community.post.repository.ReviewPostRepository::class.java),
            mock(com.project.byeoldori.community.post.repository.EducationPostRepository::class.java),
            mock(com.project.byeoldori.community.post.repository.PostImageRepository::class.java),
            mock(com.project.byeoldori.community.post.repository.FreePostRepository::class.java),
            siteRepo,
            mock(com.project.byeoldori.community.like.repository.LikeRepository::class.java),
            mock(com.project.byeoldori.community.post.repository.EducationRatingRepository::class.java),
            mock(com.project.byeoldori.community.common.service.StorageService::class.java),
            mock(com.project.byeoldori.star.service.ContentTargetService::class.java),
            mock(com.project.byeoldori.education.program.repository.EducationProgramRepository::class.java),
            mock(com.project.byeoldori.community.common.service.UploadedFileService::class.java),
            mock(com.project.byeoldori.community.post.service.PostViewCounter::class.java),
        )
        postService.listReviewsBySite(1, 1000, 20, null)
        assertThat(captured.pageable!!.pageNumber).isEqualTo(1000)
        for (bad in listOf(-1, 1001, Int.MAX_VALUE)) {
            assertBadPage { postService.listReviewsBySite(1, bad, 20, null) }
        }
    }

    @Test
    fun `알림 목록 - 음수 page 는 500 대신 0, size 는 50 으로 제한`() {
        val captured = Captured()
        val controller = NotificationController(capturingMock<NotificationRepository>(captured))

        controller.list(user, -1, 100000)
        assertThat(captured.pageable!!.pageNumber).isEqualTo(0)
        assertThat(captured.pageable!!.pageSize).isEqualTo(50)
    }
}
