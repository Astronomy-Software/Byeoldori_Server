package com.project.byeoldori.community.post.controller

import com.fasterxml.jackson.core.type.TypeReference
import com.project.byeoldori.common.cache.PublicListCache
import com.project.byeoldori.common.web.ApiResponse
import com.project.byeoldori.common.web.PublicListLimits
import com.project.byeoldori.community.common.domain.PostSearchBy
import com.project.byeoldori.community.common.domain.PostSortBy
import com.project.byeoldori.community.like.dto.*
import com.project.byeoldori.community.like.service.LikeService
import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.post.dto.*
import com.project.byeoldori.community.post.service.PostService
import com.project.byeoldori.community.post.service.PostViewCounter
import com.project.byeoldori.community.common.dto.PageResponse
import com.project.byeoldori.user.entity.User
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/community")
@Tag(name = "Post", description = "커뮤니티 게시글 API")
class PostController(
    private val service: PostService,
    private val likeService: LikeService,
    private val viewCounter: PostViewCounter,
    private val listCache: PublicListCache = PublicListCache.NONE,
) {
    companion object {
        // 비로그인 목록은 앞쪽 몇 페이지에 몰린다. 깊은 페이지(사이트맵 수집 등)는 되풀이가 드물어 캐시에 두지 않는다
        internal const val CACHED_PAGES = 10
        private val SUMMARY_PAGE = object : TypeReference<PageResponse<PostSummaryResponse>>() {}
    }

    @PostMapping("/{type}/posts")
    @Operation(summary = "게시글 생성")
    fun create(
        @PathVariable type: PostType,
        @Valid @RequestBody req: PostCreateRequest,
        @RequestAttribute("currentUser") user: User
    ): IdResponse = IdResponse(service.create(user, type, req))

    @GetMapping("/{type}/posts")
    @Operation(summary = "타입별 목록 조회", description = "최신순(LATEST), 조회순(VIEWS), 좋아요순(LIKES)으로 정렬 조회")
    fun list(
        @PathVariable type: PostType,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
        @RequestParam(defaultValue = "LATEST") sortBy: PostSortBy,
        @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false, defaultValue = "TITLE") searchBy: PostSearchBy,
        @RequestAttribute("currentUser", required = false) user: User?
    ): PageResponse<PostSummaryResponse> {

        // 같은 값(조회수·좋아요 수·작성 시각)끼리는 id 내림차순으로 순서를 고정한다. 없으면 정렬 방식(인덱스·filesort)에 따라
        // 동점 글의 순서가 바뀌어 페이지 경계에서 같은 글이 두 번 나오거나 빠진다. 인덱스 (type, 정렬 컬럼) 은 끝에 id 를 품는다
        val sort = Sort.by(Sort.Order.desc(sortBy.property), Sort.Order.desc("id"))
        // page 가 음수이거나 너무 크면 400(PublicListLimits). size<1 이면 PageRequest.of 가 IllegalArgumentException(→500)을
        // 던지고, 상한이 없으면 ?size=100000 한 번에 전체 글과 부가 쿼리를 메모리에 올린다. size 는 범위를 보정한다.
        val pageable = PageRequest.of(PublicListLimits.page(page), size.coerceIn(1, 50), sort)

        // 비로그인·검색어 없는 목록은 모두 같은 응답(좋아요 false, 프로필 사진 없음)이라 30초 캐시한다(PublicListCache).
        // 로그인 응답은 사람마다 다르므로 캐시하지 않는다
        // 교육글 목록은 작성 중(DRAFT) 전환이 공개 여부를 바꾸므로 캐시하지 않는다(PublicListCache.CACHED_POST_TYPES)
        if (user == null && keyword.isNullOrBlank() && pageable.pageNumber < CACHED_PAGES && type in PublicListCache.CACHED_POST_TYPES) {
            val variant = "${pageable.pageNumber}:${pageable.pageSize}:" + PublicListCache.sortKey(pageable.sort)
            return listCache.getOrLoad(PublicListCache.communityNs(type), variant, SUMMARY_PAGE) {
                service.list(type, pageable, searchBy, null, null)
            }
        }
        return service.list(type, pageable, searchBy, keyword, user)
    }

    @GetMapping("/posts/{postId}")
    @Operation(summary = "상세 조회")
    fun detail(
        @PathVariable postId: Long,
        @RequestAttribute("currentUser", required = false) user: User?,
        request: HttpServletRequest,
    ): PostResponse = service.detail(postId, user, viewCounter.viewerOf(request, user))

    @PatchMapping("/posts/{postId}")
    @Operation(summary = "수정")
    fun update(
        @PathVariable postId: Long,
        @Valid @RequestBody req: PostUpdateRequest,
        @RequestAttribute("currentUser") user: User
    ): ResponseEntity<ApiResponse<Unit>> {
        service.update(postId, req, user)
        return ResponseEntity.ok(ApiResponse.ok("게시글이 수정되었습니다."))
    }

    @DeleteMapping("/posts/{postId}")
    @Operation(summary = "삭제")
    fun delete(
        @PathVariable postId: Long,
        @RequestAttribute("currentUser") user: User
    ): ResponseEntity<ApiResponse<Unit>> {
        service.delete(postId, user)
        return ResponseEntity.ok(ApiResponse.ok("게시글이 삭제되었습니다."))
    }

    @PostMapping("/posts/{postId}/likes/toggle")
    @Operation(summary = "좋아요 토글", description = "이미 좋아요면 취소, 아니면 좋아요")
    fun toggleLike(
        @PathVariable postId: Long,
        @RequestAttribute("currentUser") user: User
    ): LikeToggleResponse = likeService.toggleAndCount(postId, user)

    @PostMapping("/posts/{postId}/evaluations")
    @Operation(summary = "교육 콘텐츠 평가", description = "별점(1~5) + 좋았던 점 + 개선해야 할 점을 등록/수정합니다.")
    fun evaluateEducation(
        @PathVariable postId: Long,
        @Valid @RequestBody req: EvaluateEducationRequest,
        @RequestAttribute("currentUser") user: User
    ): ResponseEntity<ApiResponse<Unit>> {
        service.evaluateEducationPost(postId, user, req)
        return ResponseEntity.ok(ApiResponse.ok("평가가 등록 되었습니다."))
    }

    @GetMapping("/home/reviews")
    @Operation(summary = "최신 관측 후기 게시글 홈 화면 조회", description = "커뮤니티 홈의 최신 리뷰 목록을 반환합니다.")
    fun getRecentReviews(
        @RequestAttribute("currentUser") user: User
    ): List<PostSummaryResponse> = service.getRecentReviews(user)

    @GetMapping("/home/educations")
    @Operation(summary = "최신 교육 게시글 홈 화면 조회", description = "커뮤니티 홈의 신규 교육 목록을 반환합니다.")
    fun getNewEducations(@RequestAttribute("currentUser") user: User
    ): List<PostSummaryResponse> = service.getNewEducations(user)

    @GetMapping("/home/free-posts")
    @Operation(summary = "인기 자유게시글 목록 조회", description = "커뮤니티 홈의 인기 자유게시글 목록을 반환합니다.")
    fun getPopularFreePosts(@RequestAttribute("currentUser") user: User
    ): List<PostSummaryResponse> = service.getPopularFreePosts(user)
}