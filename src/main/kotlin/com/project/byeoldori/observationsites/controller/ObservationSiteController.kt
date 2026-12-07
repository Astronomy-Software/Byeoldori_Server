package com.project.byeoldori.observationsites.controller

import com.fasterxml.jackson.core.type.TypeReference
import com.project.byeoldori.common.cache.PublicListCache
import com.project.byeoldori.common.web.ApiResponse
import com.project.byeoldori.common.web.PublicListLimits
import com.project.byeoldori.community.common.dto.PageResponse
import com.project.byeoldori.community.common.dto.toPageResponse
import com.project.byeoldori.community.post.dto.PostSummaryResponse
import com.project.byeoldori.community.post.service.PostService
import com.project.byeoldori.observationsites.dto.ObservationSiteDetailDto
import com.project.byeoldori.observationsites.dto.ObservationSiteDto
import com.project.byeoldori.observationsites.dto.ObservationSiteResponseDto
import com.project.byeoldori.observationsites.service.ObservationSiteService
import com.project.byeoldori.user.entity.User
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.data.web.PageableDefault
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.*

@Tag(name = "Observation Site", description = "관측지 API")
@RestController
@RequestMapping("/observationsites")
class ObservationSiteController(
    private val siteService: ObservationSiteService,
    private val postService: PostService,
    private val listCache: PublicListCache = PublicListCache.NONE,
) {
    @Operation(summary = "관측지 등록", description = "새로운 관측지 정보를 등록합니다. (ADMIN 전용)")
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping
    fun create(@RequestBody @Valid dto: ObservationSiteDto): ResponseEntity<ApiResponse<ObservationSiteResponseDto>> =
        ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(siteService.createObservationSite(dto)))

    @Operation(summary = "모든 관측지 조회", description = "등록된 관측지를 페이지 단위로 반환합니다. (기본 20개, name 정렬)")
    @GetMapping
    fun getAll(
        @PageableDefault(size = 20, sort = ["name"]) pageable: Pageable,
        // Pageable 변환 전 원래 값. Spring Data 는 음수를 0 으로 바꿔 넘기므로 여기서 먼저 검사한다(음수·1000 초과 → 400)
        @RequestParam(name = "page", required = false) page: Int?,
    ): PageResponse<ObservationSiteResponseDto> {
        page?.let { PublicListLimits.page(it) }
        val safe = sanitize(pageable)
        // 사용자와 무관한 응답이라 30초 캐시한다. 관측지 등록·수정·삭제와 후기 작성·수정·삭제(평균 점수) 때 비운다
        val variant = "${safe.pageNumber}:${safe.pageSize}:" + safe.sort.joinToString(",") { "${it.property}.${it.direction}" }
        return listCache.getOrLoad(PublicListCache.SITES_NS, variant, SITE_PAGE) {
            siteService.getAllSites(safe).toPageResponse()
        }
    }

    companion object {
        private val SORTABLE = setOf("name", "id")
        private const val MAX_SIZE = 100
        private val SITE_PAGE = object : TypeReference<PageResponse<ObservationSiteResponseDto>>() {}

        // 없는 속성으로 정렬(?sort=foo)하면 PropertyReferenceException 이 캐치올로 가 500 이었다.
        // 허용한 정렬 키만 남기고(없으면 name), size 는 다른 목록 API 처럼 상한을 둔다.
        // page 는 다른 공개 목록과 같은 상한(PublicListLimits.MAX_PAGE)을 넘으면 400. 음수는 getAll 이 원래 값으로 먼저 거른다.
        internal fun sanitize(pageable: Pageable): Pageable {
            val orders = pageable.sort.filter { it.property in SORTABLE }.toList()
            val sort = if (orders.isEmpty()) Sort.by("name") else Sort.by(orders)
            return PageRequest.of(PublicListLimits.page(pageable.pageNumber), pageable.pageSize.coerceIn(1, MAX_SIZE), sort)
        }
    }

    @Operation(summary = "관측지 단건 조회(ID)", description = "하나의 관측지를 조회합니다.")
    @GetMapping("/{id}")
    fun getOne(@PathVariable id: Long): ResponseEntity<ApiResponse<ObservationSiteDetailDto>> =
        ResponseEntity.ok(ApiResponse.ok(siteService.getSiteDetailById(id)))

    @Operation(summary = "관측지 후기 목록", description = "이 관측지에 연결된 관측 후기를 최신순으로 반환합니다. (기본 20개, 최대 50개)")
    @GetMapping("/{id}/reviews")
    fun getReviews(
        @PathVariable id: Long,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
        @RequestAttribute("currentUser", required = false) user: User?
    ): PageResponse<PostSummaryResponse> = postService.listReviewsBySite(id, page, size, user)

    @Operation(summary = "관측지 검색", description = "키워드가 포함된 관측지 이름으로 검색합니다.")
    @GetMapping("/name")
    fun searchByName(@RequestParam keyword: String): ResponseEntity<List<ObservationSiteResponseDto>> =
        ResponseEntity.ok(siteService.searchByName(keyword))

    @Operation(summary = "관측지 수정 (ID)", description = "ADMIN 전용")
    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/{id}")
    fun updateById(
        @PathVariable id: Long,
        @RequestBody @Valid dto: ObservationSiteDto
    ): ResponseEntity<ApiResponse<ObservationSiteResponseDto>> =
        ResponseEntity.ok(ApiResponse.ok(siteService.updateSiteById(id, dto)))

    @Operation(summary = "관측지 삭제 (ID)", description = "ADMIN 전용")
    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/{id}")
    fun deleteById(@PathVariable id: Long): ResponseEntity<ApiResponse<Unit>> {
        siteService.deleteSiteById(id)
        return ResponseEntity.ok(ApiResponse.ok("관측지가 삭제되었습니다."))
    }
}
