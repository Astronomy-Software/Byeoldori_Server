package com.project.byeoldori.common.cache

import com.project.byeoldori.community.common.domain.PostSearchBy
import com.project.byeoldori.community.common.domain.PostSortBy
import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.common.dto.PageResponse
import com.project.byeoldori.community.like.repository.CommentLikeRepository
import com.project.byeoldori.community.like.repository.LikeRepository
import com.project.byeoldori.community.like.service.LikeService
import com.project.byeoldori.community.comment.repository.CommentRepository
import com.project.byeoldori.community.post.controller.PostController
import com.project.byeoldori.community.post.domain.CommunityPost
import com.project.byeoldori.community.post.repository.CommunityPostRepository
import com.project.byeoldori.community.post.repository.EducationPostRepository
import com.project.byeoldori.community.post.service.PostService
import com.project.byeoldori.community.post.service.PostViewCounter
import com.project.byeoldori.notification.service.NotificationService
import com.project.byeoldori.observationsites.controller.ObservationSiteController
import com.project.byeoldori.observationsites.dto.ObservationSiteDto
import com.project.byeoldori.observationsites.dto.ObservationSiteResponseDto
import com.project.byeoldori.observationsites.entity.ObservationSite
import com.project.byeoldori.observationsites.repository.ObservationSiteRepository
import com.project.byeoldori.observationsites.repository.UserSavedSiteRepository
import com.project.byeoldori.observationsites.service.ObservationSiteService
import com.project.byeoldori.support.RecordingListCache
import com.project.byeoldori.user.entity.User
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable

/** 어느 요청이 공개 목록 캐시를 쓰고(비로그인·검색어 없음·앞쪽 페이지, 관측지 목록) 어느 변경이 무엇을 비우는지. */
class PublicListCacheUsageTest {

    private val cache = RecordingListCache()
    private val user = User(id = 1, email = "c@test.com", passwordHash = "x", name = "c", phone = "010")

    private var serviceCalls = 0
    private val postService: PostService = mock(PostService::class.java) { inv ->
        if (inv.method.name == "list") serviceCalls++
        if (inv.method.returnType == PageResponse::class.java) PageResponse<Any>(emptyList(), 0, 20, 0, 0) else null
    }
    private val controller = PostController(postService, mock(LikeService::class.java), mock(PostViewCounter::class.java), cache)

    private fun list(
        user: User? = null, keyword: String? = null, page: Int = 0, sortBy: PostSortBy = PostSortBy.LATEST, type: PostType = PostType.FREE,
    ) = controller.list(type, page, 20, sortBy, keyword, PostSearchBy.TITLE, user)

    private val latestKey = "createdAt.DESC.cs.NATIVE,id.DESC.cs.NATIVE"

    @Test
    fun `비로그인·검색어 없는 앞쪽 페이지만 캐시를 쓰고, 키는 타입·페이지·크기·전체 정렬(방향·대소문자·null 순서)`() {
        list(sortBy = PostSortBy.VIEWS, page = 2)
        list(keyword = "   ")  // 공백뿐인 검색어는 검색이 아니다(서비스와 같은 판정)
        list(type = PostType.REVIEW)
        assertThat(cache.lookups).containsExactly(
            "community:FREE" to "2:20:viewCount.DESC.cs.NATIVE,id.DESC.cs.NATIVE",
            "community:FREE" to "0:20:$latestKey",
            "community:REVIEW" to "0:20:$latestKey",
        )
        assertThat(serviceCalls).isEqualTo(3)
    }

    @Test
    fun `교육글 목록은 작성 중 전환이 공개 여부를 바꾸므로 비로그인이어도 캐시하지 않는다`() {
        list(type = PostType.EDUCATION)
        assertThat(cache.lookups).isEmpty()
        assertThat(serviceCalls).isEqualTo(1)
    }

    @Test
    fun `정렬 키는 대소문자 무시·null 순서가 다르면 달라진다`() {
        val base = org.springframework.data.domain.Sort.Order.asc("name")
        val keys = listOf(base, base.ignoreCase(), base.nullsFirst(), base.nullsLast(), org.springframework.data.domain.Sort.Order.desc("name"))
            .map { PublicListCache.sortKey(org.springframework.data.domain.Sort.by(it)) }
        assertThat(keys).doesNotHaveDuplicates()
        assertThat(PublicListCache.sortKey(org.springframework.data.domain.Sort.unsorted())).isEqualTo("unsorted")
    }

    @Test
    fun `로그인·검색어·깊은 페이지 요청은 캐시를 거치지 않는다`() {
        list(user = user)                 // 좋아요 여부·프로필 사진이 사람마다 다르다
        list(keyword = "별")
        list(page = PostController.CACHED_PAGES)
        assertThat(cache.lookups).isEmpty()
        assertThat(serviceCalls).isEqualTo(3)
    }

    @Test
    fun `관측지 목록은 정리한 페이지·정렬로 캐시하고, 등록·수정·삭제가 비운다`() {
        val siteService = mock(ObservationSiteService::class.java)
        `when`(siteService.getAllSites(any(Pageable::class.java) ?: Pageable.unpaged()))
            .thenReturn(PageImpl(listOf(ObservationSiteResponseDto(1, "별마로", 37.0, 128.0, 4.5))))
        val siteController = ObservationSiteController(siteService, postService, cache)

        val res = siteController.getAll(PageRequest.of(0, 500, org.springframework.data.domain.Sort.by("password")), 0)
        assertThat(res.content.single().name).isEqualTo("별마로")
        assertThat(cache.lookups.single()).isEqualTo("sites" to "0:100:name.ASC.cs.NATIVE")
        siteController.getAll(PageRequest.of(0, 20, org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Order.asc("name").ignoreCase())), 0)
        assertThat(cache.lookups[1]).isEqualTo("sites" to "0:20:name.ASC.ic.NATIVE")

        val siteRepo = mock(ObservationSiteRepository::class.java)
        val site = ObservationSite(id = 5, name = "천문대", latitude = 37.0, longitude = 127.0)
        `when`(siteRepo.save(any(ObservationSite::class.java) ?: site)).thenReturn(site)
        `when`(siteRepo.findById(5L)).thenReturn(java.util.Optional.of(site))
        val service = ObservationSiteService(
            siteRepo, mock(UserSavedSiteRepository::class.java),
            mock(com.project.byeoldori.community.post.repository.ReviewPostRepository::class.java),
            mock(CommunityPostRepository::class.java),
            mock(com.project.byeoldori.calendar.repository.ObservationEventRepository::class.java),
            cache,
        )
        service.createObservationSite(ObservationSiteDto(name = "천문대", latitude = 37.0, longitude = 127.0))
        service.updateSiteById(5, ObservationSiteDto(name = "천문대2", latitude = 37.0, longitude = 127.0))
        service.deleteSiteById(5)
        assertThat(cache.invalidated).containsExactly("sites", "sites", "sites")
    }

    @Test
    fun `좋아요 수가 바뀌면 그 글 타입의 목록을 비우고, 바뀌지 않으면 그대로 둔다`() {
        val postRepo = mock(CommunityPostRepository::class.java)
        val likeRepo = mock(LikeRepository::class.java)
        val post = CommunityPost(id = 10, author = user, type = PostType.REVIEW, title = "t", content = "c")
        `when`(postRepo.findByIdForUpdate(10L)).thenReturn(post)
        `when`(likeRepo.insertIgnore(anyLong(), anyLong())).thenReturn(1, 0)
        val likeService = LikeService(
            likeRepo, mock(CommentRepository::class.java), postRepo, mock(CommentLikeRepository::class.java),
            mock(NotificationService::class.java), mock(org.springframework.data.redis.core.StringRedisTemplate::class.java),
            mock(EducationPostRepository::class.java), cache,
        )

        likeService.toggleAndCount(10, user)   // 실제로 늘었다
        likeService.toggleAndCount(10, user)   // 겹친 요청이라 바뀐 행 없음
        assertThat(cache.invalidated).containsExactly("community:REVIEW")
    }

    @Test
    fun `교육글 좋아요는 캐시가 없으므로 비우지 않는다`() {
        val postRepo = mock(CommunityPostRepository::class.java)
        val likeRepo = mock(LikeRepository::class.java)
        `when`(postRepo.findByIdForUpdate(11L)).thenReturn(CommunityPost(id = 11, author = user, type = PostType.EDUCATION, title = "t", content = "c"))
        `when`(likeRepo.insertIgnore(anyLong(), anyLong())).thenReturn(1)
        val eduRepo = mock(EducationPostRepository::class.java)
        `when`(eduRepo.findById(11L)).thenReturn(java.util.Optional.empty())
        LikeService(
            likeRepo, mock(CommentRepository::class.java), postRepo, mock(CommentLikeRepository::class.java),
            mock(NotificationService::class.java), mock(org.springframework.data.redis.core.StringRedisTemplate::class.java),
            eduRepo, cache,
        ).toggleAndCount(11, user)
        assertThat(cache.invalidated).isEmpty()
    }
}
