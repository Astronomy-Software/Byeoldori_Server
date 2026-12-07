package com.project.byeoldori.community.post.service

import com.project.byeoldori.common.cache.PublicListCache
import com.project.byeoldori.common.exception.*
import com.project.byeoldori.common.web.PublicListLimits
import com.project.byeoldori.community.common.domain.*
import com.project.byeoldori.community.common.dto.*
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.community.common.util.LexicalPlainText
import com.project.byeoldori.community.post.domain.*
import com.project.byeoldori.community.post.dto.*
import com.project.byeoldori.community.post.repository.*
import com.project.byeoldori.community.like.repository.LikeRepository
import com.project.byeoldori.observationsites.repository.ObservationSiteRepository
import com.project.byeoldori.star.service.ContentTargetService
import com.project.byeoldori.star.entity.ContentType
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.education.program.domain.ProgramStatus
import com.project.byeoldori.education.program.repository.EducationProgramRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.*
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

@Service
@Transactional
class PostService(
    private val postRepo: CommunityPostRepository,
    private val reviewRepo: ReviewPostRepository,
    private val eduRepo: EducationPostRepository,
    private val imgRepo: PostImageRepository,
    private val freePostRepo: FreePostRepository,
    private val siteRepo: ObservationSiteRepository,
    private val likeRepository: LikeRepository,
    private val educationRatingRepo: EducationRatingRepository,
    private val storage: StorageService,
    private val contentTargetService: ContentTargetService,
    private val educationProgramRepository: EducationProgramRepository,
    private val uploadedFiles: UploadedFileService,
    private val viewCounter: PostViewCounter,
    private val listCache: PublicListCache = PublicListCache.NONE,
) {
    /**
     * 비로그인 공개 목록 캐시(PublicListCache)를 커밋 뒤에 비운다. 후기는 관측지 목록의 평균 점수에도 들어가 관측지 목록도 비운다.
     * 조회수·댓글 수는 비우지 않는다(TTL 30초 동안 늦게 보임).
     */
    private fun invalidateLists(type: PostType) {
        listCache.invalidate(PublicListCache.communityNs(type))
        if (type == PostType.REVIEW) listCache.invalidate(PublicListCache.SITES_NS)
    }

    /**
     * 게시글에 연결하려는 교육 프로그램을 검증한다.
     *
     * 검증이 없으면 저작자가 임시저장(DRAFT)만 한 프로그램을 글에 연결해 게시할 수 있는데,
     * 미발행 프로그램은 작성자·관리자 외에는 조회가 403 이라 방문자에겐 '실행 버튼이
     * 아무 반응 없는' 상태가 된다. 작성자 본인 화면에서는 정상 동작해 발견되지도 않는다.
     * 삭제된 프로그램 id 를 남겨두는 고아 참조도 여기서 막는다.
     */
    private fun validateProgramId(programId: String) {
        val program = educationProgramRepository.findById(programId).orElseThrow {
            InvalidInputException("연결하려는 교육 프로그램을 찾을 수 없습니다.")
        }
        if (program.status != ProgramStatus.PUBLISHED) {
            throw InvalidInputException(
                "발행되지 않은 교육 프로그램은 게시글에 연결할 수 없습니다. 프로그램을 먼저 발행해주세요."
            )
        }
    }

    @Value("\${community.home.item-count:20}")
    private val homeItemCount: Int = 20

    @Transactional
    fun create(author: User, type: PostType, req: PostCreateRequest): Long {
        val post = postRepo.save(
            CommunityPost(author = author, type = type, title = req.title, content = req.content)
        )

        when (type) {
            PostType.REVIEW -> {
                val d = req.review ?: ReviewDto()

                val site = d.observationSiteId?.let { siteRepo.findById(it).orElse(null) }

                reviewRepo.save(
                    ReviewPost(
                        post = post,
                        observationSite = site,
                        location = d.location,
                        equipment = d.equipment,
                        observationDate = d.observationDate,
                        score = d.score
                    )
                )

                contentTargetService.upsertTargets(
                    ContentType.REVIEW,
                    post.id!!,
                    d.targets?: emptyList()
                )
            }

            PostType.EDUCATION -> {
                val d = req.education ?: EducationRequestDto()

                d.programId?.takeIf { it.isNotBlank() }?.let { validateProgramId(it) }
                val ep = EducationPost(
                    post = post,
                    difficulty = d.difficulty,
                    tags = d.tags,
                    // 웹에는 작성 중(DRAFT) 저장 UI 가 없다. 상태 누락 시 DRAFT 로 두면 목록에서 사라지므로 발행으로 본다
                    status = d.status ?: EducationStatus.PUBLISHED,
                    programId = d.programId?.takeIf { it.isNotBlank() },
                )

                rejectContentUrl(d.contentUrl)

                eduRepo.save(ep)

                contentTargetService.upsertTargets(
                    ContentType.EDUCATION,
                    post.id!!,
                    d.targets ?: emptyList(),
                )
            }

            PostType.FREE -> {
                freePostRepo.save(FreePost(post = post))
            }
        }

        validateImageUrls(req.imageUrls.orEmpty())
        req.imageUrls.orEmpty().forEachIndexed { idx, url ->
            imgRepo.save(PostImage(post = post, url = url, sortOrder = idx))
        }
        invalidateLists(type)
        return post.id!!
    }

    @Transactional(readOnly = true)
    fun getRecentReviews(user: User? = null): List<PostSummaryResponse> {
        val pageable = PageRequest.of(0, homeItemCount, Sort.by(Sort.Direction.DESC, "createdAt"))
        return mapToSummaryResponse(postRepo.findTopVisibleByType(PostType.REVIEW, pageable), user)
    }

    @Transactional(readOnly = true)
    fun getNewEducations(user: User? = null): List<PostSummaryResponse> {
        val pageable = PageRequest.of(0, homeItemCount, Sort.by(Sort.Direction.DESC, "createdAt"))
        return mapToSummaryResponse(postRepo.findTopVisibleByType(PostType.EDUCATION, pageable), user)
    }

    @Transactional(readOnly = true)
    fun getPopularFreePosts(user: User? = null): List<PostSummaryResponse> {
        val pageable = PageRequest.of(0, homeItemCount, Sort.by(Sort.Direction.DESC, "viewCount"))
        return mapToSummaryResponse(postRepo.findTopVisibleByType(PostType.FREE, pageable), user)
    }

    @Transactional(readOnly = true)
    fun list(
        type: PostType,
        pageable: Pageable,
        searchBy: PostSearchBy,
        keyword: String?,
        user: User? = null
    ): PageResponse<PostSummaryResponse> {

        // 앞뒤 공백 제거, 50자 초과는 400(PublicListLimits). 제목·본문은 SearchKeyword.plan 이 연산자를 지운 뒤
        // 앞의 5단어만 쓰고, 닉네임은 가운데 공백까지 글자 그대로 찾는다
        val term = PublicListLimits.keywordWithinLength(keyword)
        val postPage = if (term == null) {
            postRepo.findVisibleByType(type, pageable)
        } else if (searchBy == PostSearchBy.NICKNAME) {
            // % _ 가 와일드카드로 동작하지 않게 이스케이프한다(쿼리의 escape '!')
            postRepo.findVisibleByTypeAndAuthorNickname(type, SearchKeyword.escapeLike(term), pageable)
        } else {
            // native query는 ORDER BY를 직접 명시 → Sort 없는 Pageable 전달
            val unsorted = PageRequest.of(pageable.pageNumber, pageable.pageSize)
            when (val plan = SearchKeyword.plan(term)) {
                is SearchKeyword.FullText -> {
                    // native 검색은 글 id 만 고르고(본문을 읽지 않음), 요약 행은 JPQL 로 읽어 검색 순서(created_at desc)대로 맞춘다
                    val idPage = if (searchBy == PostSearchBy.TITLE) postRepo.searchByTitle(type.name, plan.against, unsorted)
                    else postRepo.searchByContent(type.name, plan.against, unsorted)
                    val rows = if (idPage.content.isEmpty()) emptyMap() else postRepo.findRowsByIds(idPage.content).associateBy { it.id }
                    // id 를 고른 뒤 행을 읽기 전에 지워진 글은 빠진다(이 페이지만 한 건 적게 보일 뿐 totalElements 는 검색 시점 값)
                    PageImpl(idPage.content.mapNotNull { rows[it] }, idPage.pageable, idPage.totalElements)
                }
                is SearchKeyword.Like ->
                    // 본문은 LONGTEXT 라 LIKE '%x%' 가 매번 전체 본문을 훑는다(count 쿼리까지 두 번).
                    // 한 글자 단어만으로 된 본문 검색은 받지 않고, 제목만 LIKE 로 찾는다.
                    if (searchBy == PostSearchBy.TITLE) postRepo.findVisibleByTypeAndTitleLike(type, plan.pattern, pageable)
                    else throw InvalidInputException(CONTENT_SEARCH_TOO_SHORT)
                SearchKeyword.Empty -> Page.empty(pageable)
            }
        }

        val summaryList = mapToSummaryResponse(postPage.content, user)
        return PageImpl(summaryList, postPage.pageable, postPage.totalElements).toPageResponse()
    }

    // 관측지 하나에 연결된 후기 목록(최신순). 응답은 후기 게시판 목록과 같은 요약 형식이다.
    @Transactional(readOnly = true)
    fun listReviewsBySite(siteId: Long, page: Int, size: Int, user: User? = null): PageResponse<PostSummaryResponse> {
        if (!siteRepo.existsById(siteId)) throw NotFoundException(ErrorCode.SITE_NOT_FOUND)
        // 같은 시각에 쓴 글끼리도 순서가 페이지마다 바뀌지 않도록 id 를 보조 정렬로 둔다
        val pageable = PageRequest.of(
            PublicListLimits.page(page), size.coerceIn(1, 50),
            Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"))
        )
        val postPage = postRepo.findReviewsBySiteId(siteId, pageable)
        val summaryList = mapToSummaryResponse(postPage.content, user)
        return PageImpl(summaryList, postPage.pageable, postPage.totalElements).toPageResponse()
    }

    @Transactional(readOnly = true)
    fun listAllByStar(
        type: PostType,
        starObjectName: String,
        user: User? = null
    ): List<PostSummaryResponse> {

        val ids: List<Long> = when (type) {
            PostType.REVIEW -> contentTargetService
                .findContentIdsByStar(ContentType.REVIEW, starObjectName, Pageable.unpaged())
                .content
            PostType.EDUCATION -> contentTargetService
                .findContentIdsByStar(ContentType.EDUCATION, starObjectName, Pageable.unpaged())
                .content
            PostType.FREE -> emptyList()
        }
        if (ids.isEmpty()) return emptyList()

        // 교육글은 발행(PUBLISHED)된 것만 노출
        val publishedEdu: Set<Long> = if (type == PostType.EDUCATION) {
            eduRepo.findAllById(ids).filter { it.status == EducationStatus.PUBLISHED }.mapNotNull { it.id }.toSet()
        } else emptySet()
        val posts = postRepo.findRowsByIds(ids)
            .filter { it.type == type }
            .filter { type != PostType.EDUCATION || it.id in publishedEdu }
            .sortedByDescending { it.createdAt }

        return mapToSummaryResponse(posts, user)
    }

    /**
     * firstView 로 Redis 에 기록을 잡은 뒤 DB 조회수를 올린다. 증가가 실패하거나 트랜잭션이 커밋되지 못하면
     * Redis 기록을 지워, 세지 못한 조회 때문에 같은 사람의 다음 조회가 24시간 동안 막히지 않게 한다.
     */
    private fun increaseViewCountOrRelease(postId: Long, viewer: String) {
        val inTransaction = TransactionSynchronizationManager.isSynchronizationActive()
        if (inTransaction) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCompletion(status: Int) {
                    if (status != TransactionSynchronization.STATUS_COMMITTED) viewCounter.release(postId, viewer)
                }
            })
        }
        try {
            if (postRepo.increaseViewCount(postId) == 0) throw NotFoundException(ErrorCode.POST_NOT_FOUND)
        } catch (e: Exception) {
            if (!inTransaction) viewCounter.release(postId, viewer)
            throw e
        }
    }

    /**
     * 글 상세. viewer 는 PostViewCounter.viewerOf 가 정한 조회자 키이며, null 이면(봇·SSR·HEAD) 조회수에 넣지 않는다.
     */
    @Transactional
    fun detail(postId: Long, user: User? = null, viewer: String? = null): PostResponse {
        val p = postRepo.findById(postId).orElseThrow { NotFoundException(ErrorCode.POST_NOT_FOUND) }
        // 글 타입은 작성 뒤 바뀌지 않고, 교육·후기 부가 정보는 그 타입 글에만 있다 — 다른 타입은 조회하지 않는다
        val eduPost = if (p.type == PostType.EDUCATION) eduRepo.findById(postId).orElse(null) else null
        // 작성 중(DRAFT) 교육글은 작성자 외에는 없는 글로 취급한다(조회수도 올리지 않음)
        if (eduPost != null && eduPost.status == EducationStatus.DRAFT && p.author.id != user?.id) {
            throw NotFoundException(ErrorCode.POST_NOT_FOUND)
        }
        // 작성자 본인 조회는 조회수에 넣지 않는다 — 웹 수정 화면이 폼을 채우려고 이 API 를 부르고
        // 저장 뒤 상세로 다시 오면서 수정 한 번에 +2 되어 인기글(viewCount 정렬) 순위가 올라갔다.
        // 같은 조회자는 24시간에 한 번만 센다(새로고침·반복 호출로 순위를 올리지 못하게). 글이 있는 것을 확인한 뒤에 기록한다.
        val counted = viewer != null && p.author.id != user?.id && viewCounter.firstView(postId, viewer)
        // 증가는 DB 에서 원자적으로 하고 영속성 컨텍스트는 비우지 않는다. 처음 읽은 p 는 증가 전 값이므로
        // 센 경우 글 행 값만 다시 읽어, 동시에 들어온 다른 조회·수정·좋아요·댓글 수까지 반영된 값을 돌려준다
        // (증가 UPDATE 가 최신 행 위에 쓰였으므로 같은 트랜잭션의 다시 읽기는 그 행을 본다). 작성자·연관 목록은 다시 읽지 않는다.
        val row: PostRowView? = if (counted) {
            increaseViewCountOrRelease(postId, viewer!!)
            // 증가 UPDATE 가 행 잠금을 쥐고 있어 트랜잭션 안에서 행이 사라지지 않는다. null 이면 처음 읽은 값을 쓴다
            postRepo.findRowById(postId)
        } else null
        val images = imgRepo.findAllByPostIdOrderBySortOrderAsc(postId).map { it.url }

        val review = (if (p.type == PostType.REVIEW) reviewRepo.findById(postId).orElse(null) else null)?.let {
            val targets: List<String> = contentTargetService
                .listTargetsOf(ContentType.REVIEW, postId)
                .sortedBy { t -> t.sortOrder }
                .map { t -> t.starObjectName }
                .filter { it.isNotBlank() }

            ReviewDto(
                location = it.location,
                observationSiteId = it.observationSite?.id,
                targets = targets,
                equipment = it.equipment,
                observationDate = it.observationDate,
                score = it.score
            )
        }
        val education = eduPost?.let { ep ->
            val targets = contentTargetService
                .listTargetsOf(ContentType.EDUCATION, postId)
                .sortedBy { t -> t.sortOrder }
                .map { t -> t.starObjectName }
                .filter { it.isNotBlank() }
            EducationResponseDto(
                difficulty = ep.difficulty,
                targets = targets, tags = ep.tags, status = ep.status, averageScore = ep.averageScore,
                contentUrl = ep.contentUrl, programId = ep.programId
            )
        }


        val liked = if (user != null) likeRepository.existsByPostIdAndUserId(postId, user.id) else false

        return PostResponse(
            id = p.id!!, type = p.type, title = row?.title ?: p.title, content = row?.content ?: p.content, authorId = p.author.id,
            authorNickname = p.author.nickname, authorProfileImageUrl = if (user != null) p.author.profileImageUrl else null, images = images,
            review = review, education = education, viewCount = row?.viewCount ?: p.viewCount, likeCount = row?.likeCount ?: p.likeCount,
            commentCount = row?.commentCount ?: p.commentCount, createdAt = p.createdAt, updatedAt = row?.updatedAt ?: p.updatedAt, liked = liked
        )
    }

    @Transactional
    fun update(postId: Long, req: PostUpdateRequest, user: User) {
        val p = postRepo.findById(postId).orElseThrow { NotFoundException(ErrorCode.POST_NOT_FOUND) }
        if (p.author.id != user.id) throw ForbiddenException()

        // 생성 때의 @NotBlank 와 같은 규칙: 보낸 값이 공백뿐이면 거부한다(null 은 "바꾸지 않음")
        req.title?.let {
            if (it.isBlank()) throw InvalidInputException("제목은 비워둘 수 없습니다.")
            p.title = it
        }
        req.content?.let {
            if (it.isBlank()) throw InvalidInputException("본문은 비워둘 수 없습니다.")
            p.content = it
        }

        when (p.type) {
            PostType.REVIEW    -> req.review?.let { updateReviewPost(postId, it) }
            PostType.EDUCATION -> req.education?.let { updateEducationPost(postId, it) }
            PostType.FREE -> { }
        }
        invalidateLists(p.type)

        req.imageUrls?.let { requestedUrls ->
            updatePostImages(p, requestedUrls, user.id)
        }

        when (p.type) {
            PostType.REVIEW -> {
                req.review?.let { r ->
                    contentTargetService.upsertTargets(
                        ContentType.REVIEW,
                        postId,
                        r.targets ?: emptyList()
                    )
                }
            }
            PostType.EDUCATION -> {
                req.education?.let { e ->
                    contentTargetService.upsertTargets(
                        ContentType.EDUCATION,
                        postId,
                        e.targets ?: emptyList()
                    )
                }
            }
            else -> {}
        }
    }

    @Transactional
    fun delete(postId: Long, user: User) {
        val p = postRepo.findById(postId).orElseThrow { NotFoundException(ErrorCode.POST_NOT_FOUND) }
        // 스팸·개인정보 노출 글을 운영자가 API 로 내릴 수 있도록 관리자(ADMIN)도 삭제를 허용한다
        if (p.author.id != user.id && !user.roles.contains("ADMIN")) throw ForbiddenException()

        when (p.type) {
            PostType.REVIEW -> {
                contentTargetService.upsertTargets(ContentType.REVIEW, postId, emptyList())
            }
            PostType.EDUCATION -> {
                contentTargetService.upsertTargets(ContentType.EDUCATION, postId, emptyList())
                // 평점 FK 에 cascade 가 없어 먼저 지우지 않으면 평점 달린 교육글은 삭제가 실패한다
                educationRatingRepo.deleteAllByPostId(postId)
            }
            else -> {}
        }

        val images = imgRepo.findAllByPostIdOrderBySortOrderAsc(p.id!!)
        val urls = images.map { it.url }

        if (images.isNotEmpty()) imgRepo.deleteAll(images)
        postRepo.delete(p)
        invalidateLists(p.type)

        // 파일 정리는 글 작성자 기준 — 관리자가 지워도 작성자가 올린 파일만 정리된다
        uploadedFiles.deleteOwnedUnreferencedAfterCommit(urls, p.author.id)
    }

    private fun updateReviewPost(postId: Long, reviewDto: ReviewDto) {
        val reviewPost = reviewRepo.findById(postId)
            .orElseThrow { NotFoundException(ErrorCode.POST_NOT_FOUND, "수정할 리뷰 정보를 찾을 수 없습니다.") }

        reviewDto.location?.let { reviewPost.location = it }
        reviewDto.equipment?.let { reviewPost.equipment = it }
        reviewDto.observationDate?.let { reviewPost.observationDate = it }
        reviewDto.score?.let { reviewPost.score = it }

        if (reviewDto.observationSiteId != null) {
            val site = siteRepo.findById(reviewDto.observationSiteId)
                .orElseThrow { NotFoundException(ErrorCode.SITE_NOT_FOUND, "연결할 관측지를 찾을 수 없습니다.") }
            reviewPost.observationSite = site
        } else {
            reviewPost.observationSite = null
        }
    }

    private fun updateEducationPost(postId: Long, educationDto: EducationRequestDto) {
        val educationPost = eduRepo.findById(postId)
            .orElseThrow { NotFoundException(ErrorCode.POST_NOT_FOUND, "수정할 교육 정보를 찾을 수 없습니다.") }

        educationDto.difficulty?.let { educationPost.difficulty = it }
        educationDto.tags?.let { educationPost.tags = it }
        educationDto.status?.let { educationPost.status = it }

        // 연결 프로그램 id (빈 문자열로 오면 연결 해제)
        educationDto.programId?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                educationPost.programId = null
            } else {
                validateProgramId(trimmed)
                educationPost.programId = trimmed
            }
        }

        // 예전 JSON 프로그램 연결은 빈 문자열로 해제만 허용한다
        if (educationDto.contentUrl != null) {
            rejectContentUrl(educationDto.contentUrl)
            educationPost.contentUrl = null
        }
    }

    /**
     * 교육 프로그램은 MongoDB(programId)로 일원화했다. JSON 파일(contentUrl) 연결은 더 이상 받지 않는다.
     * 기존 JSON 프로그램은 LegacyEducationMigration 이 Mongo 로 옮겼다.
     */
    private fun rejectContentUrl(contentUrl: String?) {
        if (!contentUrl.isNullOrBlank()) {
            throw InvalidInputException("JSON 파일 프로그램은 더 이상 지원하지 않습니다. 교육 프로그램(programId)을 연결해주세요.")
        }
    }

    /**
     * 이미지 URL 은 post_image.url 컬럼(512자)에 맞아야 하고 비어 있으면 안 된다(넘으면 DB 저장 단계 500).
     * 새로 붙이는 URL 은 우리 스토리지가 발급한 것만 받는다(외부 URL 은 트래킹 픽셀·업로드 검사 우회).
     * 이미 저장된 URL(alreadyAttached)은 예전 도메인일 수 있어 그대로 둔다 — 기존 글 수정이 깨지지 않게.
     */
    private fun validateImageUrls(urls: List<String>, alreadyAttached: Set<String> = emptySet()) {
        if (urls.size > POST_IMAGE_MAX_COUNT) {
            throw InvalidInputException("이미지는 최대 ${POST_IMAGE_MAX_COUNT}장까지 첨부할 수 있습니다.")
        }
        if (urls.any { it.isBlank() || it.length > 512 }) {
            throw InvalidInputException("이미지 URL 형식이 올바르지 않습니다.")
        }
        if (urls.any { it !in alreadyAttached && !storage.isOwnUrl(it) }) {
            throw InvalidInputException("업로드한 이미지만 첨부할 수 있습니다.")
        }
    }

    private fun updatePostImages(post: CommunityPost, requestedUrls: List<String>, actorId: Long) {
        val existingImages = imgRepo.findAllByPostIdOrderBySortOrderAsc(post.id!!)
        val existingImageMap = existingImages.associateBy { it.url }
        validateImageUrls(requestedUrls, existingImageMap.keys)

        val requestedUrlSet = requestedUrls.toSet()
        val imagesToDelete = existingImages.filter { it.url !in requestedUrlSet }
        val urlsToDelete = imagesToDelete.map { it.url }

        if (imagesToDelete.isNotEmpty()) {
            imgRepo.deleteAll(imagesToDelete)
        }

        val imagesToAdd = mutableListOf<PostImage>()
        requestedUrls.forEachIndexed { newOrder, url ->
            val existingImage = existingImageMap[url]
            if (existingImage == null) {
                imagesToAdd.add(PostImage(post = post, url = url, sortOrder = newOrder))
            } else if (existingImage.sortOrder != newOrder) {
                existingImage.sortOrder = newOrder
            }
        }
        if (imagesToAdd.isNotEmpty()) {
            imgRepo.saveAll(imagesToAdd)
        }
        // 빠진 URL 은 본인이 올렸고 더는 참조되지 않는 파일만 커밋 후 지운다(남의 파일 URL 삭제 방지)
        uploadedFiles.deleteOwnedUnreferencedAfterCommit(urlsToDelete, actorId)
    }

    private fun likedSet(user: User?, postIds: List<Long>): Set<Long> {
        if (user == null || postIds.isEmpty()) return emptySet()
        return likeRepository.findLikedPostIds(user.id, postIds).toSet()
    }

    private fun PostListRow.toSummaryResponse(
        summary: String?,
        observationSiteId: Long? = null,
        liked: Boolean = false,
        score: Double? = 0.0,
        thumbnailUrl: String? = null,
        exposeProfileImage: Boolean = true
    ): PostSummaryResponse {
        return PostSummaryResponse(
            id = this.id, type = this.type, title = this.title, authorId = this.authorId, authorNickname = this.authorNickname,
            authorProfileImageUrl = if (exposeProfileImage) this.authorProfileImageUrl else null,
            observationSiteId = observationSiteId, contentSummary = summary, viewCount = this.viewCount, likeCount = this.likeCount,
            commentCount = this.commentCount, createdAt = this.createdAt, liked = liked, score = score, thumbnailUrl = thumbnailUrl
        )
    }

    @Transactional
    fun evaluateEducationPost(postId: Long, user: User, req: EvaluateEducationRequest) {
        // 행 잠금으로 같은 글의 평가를 한 줄로 세운다
        val eduPost = eduRepo.findByIdForUpdate(postId)
            ?: throw NotFoundException(ErrorCode.POST_NOT_FOUND, "평가할 교육 게시글을 찾을 수 없습니다.")

        if (eduPost.post.author.id == user.id) {
            throw ForbiddenException("자신이 작성한 글에는 평점을 매길 수 없습니다.")
        }

        fun clean(s: String?): String? = s?.trim()?.takeIf { it.isNotBlank() }

        val key = EducationRatingId(postId, user.id)
        val existing = educationRatingRepo.findById(key).orElse(null)

        if (existing != null) {
            existing.score = req.score
            existing.pros = clean(req.pros)
            existing.cons = clean(req.cons)
        } else {
            educationRatingRepo.save(
                EducationRating(
                    educationPost = eduPost,
                    user = user,
                    score = req.score,
                    pros = clean(req.pros),
                    cons = clean(req.cons)
                )
            )
        }

        // 엔티티 필드를 바꾸지 않고(옛 값으로 행 전체를 다시 쓰는 것 방지) 원자적 UPDATE 로 다시 계산한다
        eduRepo.recalculateRating(postId)
        // 교육글 목록의 점수(averageScore)가 바뀐다
        invalidateLists(PostType.EDUCATION)
    }

    /**
     * 자유글 목록 요약(앞 SUMMARY_LENGTH 자). 웹 본문은 Lexical JSON 이라 텍스트 노드만 모아 평문 요약을 만든다(실패하면 원문 앞부분).
     * 목록 쿼리는 본문 앞부분(PostListRow.contentHead)만 읽으므로 그것으로 요약을 만들고, 앞부분만으로는 본문 전체로 만든
     * 요약과 같다고 보장할 수 없는 글(서식 노드가 많고 글자가 적은 긴 JSON 등)만 본문 전체를 한 번에 읽어 만든다.
     * 결과는 예전처럼 본문 전체로 summarize 한 값과 같다.
     */
    private fun freeSummaries(posts: List<PostListRow>): Map<Long, String> {
        val result = HashMap<Long, String>()
        val needFull = mutableListOf<Long>()
        posts.filter { it.type == PostType.FREE }.forEach { row ->
            val head = row.contentHead ?: ""
            val s = LexicalPlainText.summarizeHead(head, row.contentHeadMaybeTruncated, SUMMARY_LENGTH)
            if (s != null) result[row.id] = s else needFull += row.id
        }
        if (needFull.isNotEmpty()) {
            postRepo.findContentsByIds(needFull).forEach { result[it.id] = LexicalPlainText.summarize(it.content, SUMMARY_LENGTH) }
        }
        return result
    }

    private fun mapToSummaryResponse(posts: List<PostListRow>, user: User?): List<PostSummaryResponse> {
        if (posts.isEmpty()) return emptyList()

        val postIds = posts.map { it.id }
        val summaries = freeSummaries(posts)
        val likedPostIds = likedSet(user, postIds)

        val hasReview = posts.any { it.type == PostType.REVIEW }
        val hasEducation = posts.any { it.type == PostType.EDUCATION }

        val scoresMap = mutableMapOf<Long, Double>()
        if (hasReview) reviewRepo.findAllById(postIds).forEach { scoresMap[it.id!!] = it.score?.toDouble() ?: 0.0 }
        if (hasEducation) eduRepo.findAllById(postIds).forEach { scoresMap[it.id!!] = it.averageScore }

        val observationSiteIdMap = if (hasReview) {
            reviewRepo.findObservationSiteIdsByPostIds(postIds)
                .associate { (postId, siteId) -> (postId as Long) to (siteId as Long) }
        } else {
            emptyMap()
        }

        val thumbnailsMap = mutableMapOf<Long, String>()
        imgRepo.findByPostIdInOrderByPostIdAscSortOrderAsc(postIds).forEach { img ->
            val pid = img.post.id!!
            // 목록은 400px 썸네일을 쓴다(원본은 최대 20MB). 썸네일이 없는 예전 이미지는 원본으로 대체
            if (!thumbnailsMap.containsKey(pid)) thumbnailsMap[pid] = storage.thumbnailUrlOf(img.url) ?: img.url
        }

        return posts.map { post ->
            post.toSummaryResponse(
                summary = summaries[post.id],
                observationSiteId = observationSiteIdMap[post.id],
                liked = likedPostIds.contains(post.id),
                score = scoresMap[post.id] ?: 0.0,
                thumbnailUrl = thumbnailsMap[post.id],
                exposeProfileImage = user != null
            )
        }
    }

    companion object {
        // 자유글 목록 요약 글자 수
        internal const val SUMMARY_LENGTH = 30
        internal const val CONTENT_SEARCH_TOO_SHORT = "본문 검색어에는 2글자 이상인 단어가 하나 이상 있어야 합니다."
    }
}
