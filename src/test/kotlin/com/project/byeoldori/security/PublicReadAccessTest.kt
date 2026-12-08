package com.project.byeoldori.security

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.community.comment.controller.CommentController
import com.project.byeoldori.community.comment.dto.CommentResponse
import com.project.byeoldori.community.comment.service.CommentService
import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.common.dto.PageResponse
import com.project.byeoldori.community.like.service.LikeService
import com.project.byeoldori.community.post.controller.PostController
import com.project.byeoldori.community.post.dto.PostResponse
import com.project.byeoldori.community.post.dto.PostSummaryResponse
import com.project.byeoldori.community.post.service.PostService
import com.project.byeoldori.config.SecurityConfig
import com.project.byeoldori.observationsites.controller.ObservationSiteController
import com.project.byeoldori.observationsites.controller.UserSavedSiteController
import com.project.byeoldori.observationsites.dto.ObservationSiteDetailDto
import com.project.byeoldori.observationsites.dto.ObservationSiteResponseDto
import com.project.byeoldori.observationsites.service.ObservationSiteService
import com.project.byeoldori.observationsites.service.UserSavedSiteService
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.service.CachedUserLookupService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.reset
import org.mockito.Mockito.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpMethod
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import java.time.LocalDateTime

/**
 * 관측지·커뮤니티 조회 주소는 로그인 없이 열람할 수 있어야 한다(검색 엔진 색인용).
 * 실제 SecurityConfig·JWT 필터를 올리고 서비스만 mock 으로 둔다. 쓰기·홈·내 정보 계열은 계속 인증을 요구한다.
 */
@SpringBootTest(
    classes = [PublicReadAccessTest.TestApp::class],
    properties = ["cors.allowed-origins=http://localhost"]
)
class PublicReadAccessTest {

    @ImportAutoConfiguration(
        JacksonAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        WebMvcAutoConfiguration::class
    )
    @Import(
        SecurityConfig::class, JwtAuthenticationFilter::class, RateLimitFilter::class, ClientIpResolver::class,
        PublicReadRateLimitFilter::class, PublicReadRateLimitFilterRegistration::class,
        PostController::class, CommentController::class, ObservationSiteController::class, UserSavedSiteController::class,
        com.project.byeoldori.community.common.controller.PhotoLocationController::class,
        com.project.byeoldori.common.web.GlobalExceptionHandler::class,
    )
    @org.springframework.data.web.config.EnableSpringDataWebSupport
    class TestApp {
        @Bean
        fun jwtUtil() = JwtUtil(SECRET, accessExpMs = 3_600_000, refreshExpMs = 1_209_600_000)

        @Bean
        fun redis(): StringRedisTemplate = mock(StringRedisTemplate::class.java)
    }

    @MockitoBean lateinit var postService: PostService
    @MockitoBean lateinit var commentService: CommentService
    @MockitoBean lateinit var likeService: LikeService
    @MockitoBean lateinit var siteService: ObservationSiteService
    @MockitoBean lateinit var savedSiteService: UserSavedSiteService
    @MockitoBean lateinit var userLookup: CachedUserLookupService
    @MockitoBean lateinit var viewCounter: com.project.byeoldori.community.post.service.PostViewCounter
    @MockitoBean lateinit var uploadedFiles: com.project.byeoldori.community.common.service.UploadedFileService

    @Autowired lateinit var context: WebApplicationContext
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var jwt: JwtUtil
    @Autowired lateinit var redis: StringRedisTemplate

    private lateinit var mvc: MockMvc
    private val alice = User(id = 1, email = "alice@test.com", passwordHash = "x", name = "앨리스", phone = "010")

    // Kotlin 의 non-null 파라미터에 Mockito 매처를 쓰기 위한 도우미
    @Suppress("UNCHECKED_CAST")
    private fun <T> anyK(): T { ArgumentMatchers.any<T>(); return null as T }

    @BeforeEach
    fun setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply<org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder>(springSecurity()).build()
        reset(postService, commentService, siteService, userLookup, redis)
        `when`(userLookup.findByEmail("alice@test.com")).thenReturn(alice)

        val emptyPosts = PageResponse<PostSummaryResponse>(emptyList(), 0, 20, 0, 0)
        `when`(postService.list(anyK(), anyK(), anyK(), anyK(), anyK())).thenReturn(emptyPosts)
        `when`(postService.listReviewsBySite(ArgumentMatchers.anyLong(), ArgumentMatchers.anyInt(), ArgumentMatchers.anyInt(), anyK())).thenReturn(emptyPosts)
        `when`(postService.detail(ArgumentMatchers.anyLong(), anyK(), anyK())).thenReturn(samplePost())
        `when`(commentService.list(ArgumentMatchers.anyLong(), ArgumentMatchers.anyInt(), ArgumentMatchers.anyInt(), anyK()))
            .thenReturn(PageResponse<CommentResponse>(emptyList(), 0, 15, 0, 0))
        `when`(siteService.getAllSites(anyK())).thenReturn(org.springframework.data.domain.PageImpl(emptyList<ObservationSiteResponseDto>()))
        `when`(siteService.getSiteDetailById(ArgumentMatchers.anyLong())).thenReturn(ObservationSiteDetailDto(1, "관측지", 37.0, 127.0, 0, 0, 0.0))
        `when`(siteService.searchByName(anyK())).thenReturn(emptyList())
    }

    private fun samplePost() = PostResponse(
        id = 1, type = PostType.REVIEW, title = "t", content = "c", authorId = 1, authorNickname = "n",
        images = emptyList(), viewCount = 0, likeCount = 0, commentCount = 0,
        createdAt = LocalDateTime.now(), updatedAt = LocalDateTime.now()
    )

    private fun status(method: HttpMethod, path: String, token: String? = null): Int =
        mvc.perform(request(method, path).apply { token?.let { header("Authorization", "Bearer $it") } })
            .andReturn().response.status

    private val publicGets = listOf(
        "/observationsites", "/observationsites/1", "/observationsites/1/reviews", "/observationsites/name?keyword=a",
        "/community/REVIEW/posts", "/community/posts/1", "/community/posts/1/comments"
    )

    @Test
    fun `비로그인 GET 공개 주소 7곳은 200`() {
        publicGets.forEach { assertThat(status(HttpMethod.GET, it)).describedAs(it).isEqualTo(200) }
    }

    @Test
    fun `비로그인 HEAD 도 공개 주소 7곳은 GET 과 같이 200, 그 밖은 401`() {
        publicGets.forEach { assertThat(status(HttpMethod.HEAD, it)).describedAs(it).isEqualTo(200) }
        assertThat(status(HttpMethod.HEAD, "/community/posts/1", "not-a-jwt")).isEqualTo(200)
        assertThat(status(HttpMethod.HEAD, "/community/home/reviews")).isEqualTo(401)
        assertThat(status(HttpMethod.HEAD, "/me/saved-sites")).isEqualTo(401)
    }

    @Test
    fun `비로그인 POST 작성과 홈, 내 저장 관측지는 401`() {
        assertThat(status(HttpMethod.POST, "/community/REVIEW/posts")).isEqualTo(401)
        assertThat(status(HttpMethod.GET, "/community/home/reviews")).isEqualTo(401)
        assertThat(status(HttpMethod.GET, "/me/saved-sites")).isEqualTo(401)
    }

    @Test
    fun `만료된 토큰으로 공개 GET 은 200 이고 서비스에 user=null 이 넘어간다`() {
        val expired = JwtUtil(SECRET, accessExpMs = -10_000, refreshExpMs = 1_209_600_000).generateAccessToken("alice@test.com")
        publicGets.forEach { assertThat(status(HttpMethod.GET, it, expired)).describedAs(it).isEqualTo(200) }
        verify(postService).detail(ArgumentMatchers.eq(1L), ArgumentMatchers.isNull(), anyK())
        verify(commentService).list(ArgumentMatchers.eq(1L), ArgumentMatchers.anyInt(), ArgumentMatchers.anyInt(), ArgumentMatchers.isNull())

        // 공개 주소가 아닌 곳에서는 만료 토큰이 그대로 401
        assertThat(status(HttpMethod.GET, "/community/home/reviews", expired)).isEqualTo(401)
        assertThat(status(HttpMethod.GET, "/me/saved-sites", expired)).isEqualTo(401)
    }

    @Test
    fun `깨진 토큰으로도 공개 GET 은 200 이다`() {
        assertThat(status(HttpMethod.GET, "/community/posts/1", "not-a-jwt")).isEqualTo(200)
        assertThat(status(HttpMethod.GET, "/community/home/reviews", "not-a-jwt")).isEqualTo(401)
    }

    @Test
    fun `공개 주소여도 GET 이 아닌 비로그인 요청은 401 이다`() {
        listOf(
            HttpMethod.PUT to "/community/posts/1", HttpMethod.DELETE to "/community/posts/1",
            HttpMethod.POST to "/community/posts/1/comments", HttpMethod.POST to "/observationsites/1/reviews",
        ).forEach { (method, path) ->
            assertThat(status(method, path)).describedAs("$method $path").isEqualTo(401)
            assertThat(status(method, path, "not-a-jwt")).describedAs("$method $path 깨진 토큰").isEqualTo(401)
        }
    }

    @Test
    fun `인코딩된 경로 구분자로 공개 주소 모양을 흉내 내도 보안 필터에서 거부된다`() {
        fun rawStatus(uri: String, token: String? = null) =
            mvc.perform(request(HttpMethod.GET, java.net.URI(uri)).apply { token?.let { header("Authorization", "Bearer $it") } })
                .andReturn().response.status
        // 공개 주소(/community/posts/*) 모양이지만 풀면 커뮤니티 홈을 가리킨다 → 방화벽이 400 으로 막는다(200 이 되면 안 된다)
        listOf("/community/posts/1%2F..%2F..%2Fhome%2Freviews", "/community/posts/..%2Fhome").forEach { uri ->
            assertThat(rawStatus(uri)).describedAs(uri).isEqualTo(400)
            assertThat(rawStatus(uri, "not-a-jwt")).describedAs("$uri 깨진 토큰").isEqualTo(400)
        }
        // 인코딩된 'home' 은 디코딩해도 홈이라 공개가 아니다
        assertThat(rawStatus("/community/%68ome/reviews")).isEqualTo(401)
    }

    @Test
    fun `유효한 토큰으로 공개 GET 은 서비스에 그 사용자가 넘어간다`() {
        val token = jwt.generateAccessToken("alice@test.com")
        publicGets.forEach { assertThat(status(HttpMethod.GET, it, token)).describedAs(it).isEqualTo(200) }
        verify(postService).detail(ArgumentMatchers.eq(1L), ArgumentMatchers.eq(alice), anyK())
        verify(commentService).list(ArgumentMatchers.eq(1L), ArgumentMatchers.anyInt(), ArgumentMatchers.anyInt(), ArgumentMatchers.eq(alice))
    }

    @Test
    fun `아주 큰 page 는 비로그인 공개 목록에서 500 이 아니라 400 과 공통 오류 본문`() {
        for (path in listOf(
            "/community/EDUCATION/posts?page=2147483647&size=50",
            "/community/FREE/posts?page=-1",
            "/observationsites?page=2147483647",
            "/observationsites?page=1001",
            "/observationsites?page=-1",   // Pageable 이 0 으로 바꾸기 전 원래 값으로 거른다
        )) {
            val res = mvc.perform(request(HttpMethod.GET, path)).andReturn().response
            assertThat(res.status).describedAs(path).isEqualTo(400)
            val body = objectMapper.readTree(res.contentAsString)
            assertThat(body["success"].asBoolean()).describedAs(path).isFalse()
            assertThat(body["code"].asText()).describedAs(path).isEqualTo("INVALID_INPUT_VALUE")
            assertThat(body["message"].asText()).describedAs(path).contains("페이지 번호")
        }
        // 경계값은 정상
        assertThat(status(HttpMethod.GET, "/observationsites?page=1000")).isEqualTo(200)
        assertThat(status(HttpMethod.GET, "/community/FREE/posts?page=1000")).isEqualTo(200)
    }

    @Test
    fun `공개 조회 한도는 JWT 판정 뒤에 센다 - 활성 계정은 빼고, 서명만 맞는 탈퇴·없는 계정은 비로그인으로 센다`() {
        val key = listOf("rate:public:127.0.0.1")
        val incr = RateLimitFilter.INCR_WITH_TTL

        assertThat(status(HttpMethod.GET, "/community/posts/1", jwt.generateAccessToken("alice@test.com"))).isEqualTo(200)
        verify(redis, org.mockito.Mockito.never()).execute(ArgumentMatchers.eq(incr), ArgumentMatchers.eq(key), ArgumentMatchers.eq("60"))

        val gone = User(id = 9, email = "gone@test.com", passwordHash = "x", name = "g", phone = "019").apply { deletedAt = LocalDateTime.now() }
        `when`(userLookup.findByEmail("gone@test.com")).thenReturn(gone)
        assertThat(status(HttpMethod.GET, "/community/posts/1", jwt.generateAccessToken("gone@test.com"))).isEqualTo(200)
        assertThat(status(HttpMethod.GET, "/community/posts/1", jwt.generateAccessToken("nobody@test.com"))).isEqualTo(200)
        assertThat(status(HttpMethod.GET, "/community/posts/1")).isEqualTo(200)
        verify(redis, org.mockito.Mockito.times(3)).execute(ArgumentMatchers.eq(incr), ArgumentMatchers.eq(key), ArgumentMatchers.eq("60"))
        // 컨트롤러도 세 요청 모두 비로그인(user=null)으로 받았다
        verify(postService, org.mockito.Mockito.times(3)).detail(ArgumentMatchers.eq(1L), ArgumentMatchers.isNull(), anyK())
    }

    @Test
    fun `PostResponse·CommentResponse·PostSummaryResponse JSON 에 email·phone 필드가 없다`() {
        val now = LocalDateTime.now()
        val samples = listOf<Any>(
            samplePost(),
            CommentResponse(1, 1, "n", null, "c", now, null, 0, false, 0),
            PostSummaryResponse(1, PostType.REVIEW, "t", 1, "n", null, null, null, 0, 0, 0, now)
        )
        samples.forEach { sample ->
            val keys = mutableSetOf<String>()
            collectKeys(objectMapper.valueToTree(sample), keys)
            assertThat(keys.filter { it.contains("email", true) || it.contains("phone", true) })
                .describedAs(sample.javaClass.simpleName).isEmpty()
            // 실명 필드는 없고 닉네임만 노출한다
            assertThat(keys).describedAs(sample.javaClass.simpleName)
                .doesNotContain("name", "realName", "userName", "authorName")
                .contains("authorNickname")
        }
    }

    @Test
    fun `내 사진 촬영 위치는 비로그인·깨진 토큰이면 401, 로그인하면 본인 id 로만 조회한다`() {
        val fileUrl = "http://localhost:8080/files/2026/12/08/x.jpg"
        val one = "/users/me/photo-locations?url=$fileUrl"
        for (path in listOf("/users/me/photo-locations", one)) {
            assertThat(status(HttpMethod.GET, path)).describedAs(path).isEqualTo(401)
            assertThat(status(HttpMethod.GET, path, "not-a-jwt")).describedAs(path).isEqualTo(401)
        }
        org.mockito.Mockito.verifyNoInteractions(uploadedFiles)

        val token = jwt.generateAccessToken("alice@test.com")
        assertThat(status(HttpMethod.GET, one, token)).isEqualTo(200)
        verify(uploadedFiles).photoLocationOf(fileUrl, 1L)
        assertThat(status(HttpMethod.GET, "/users/me/photo-locations?page=0&size=20", token)).isEqualTo(200)
        verify(uploadedFiles).myPhotoLocations(1L, 0, 20)
    }

    @Test
    fun `공개 응답(글·댓글·목록) JSON 에 촬영 위치 필드가 없다`() {
        val now = LocalDateTime.now()
        listOf<Any>(
            samplePost(),
            CommentResponse(1, 1, "n", null, "c", now, null, 0, false, 0),
            PostSummaryResponse(1, PostType.REVIEW, "t", 1, "n", null, null, null, 0, 0, 0, now),
        ).forEach { sample ->
            val keys = mutableSetOf<String>()
            collectKeys(objectMapper.valueToTree(sample), keys)
            assertThat(keys).describedAs(sample.javaClass.simpleName)
                .doesNotContain("latitude", "longitude", "takenAt", "location")
        }
    }

    private fun collectKeys(node: JsonNode, out: MutableSet<String>) {
        node.fieldNames().forEach { out += it }
        node.forEach { collectKeys(it, out) }
    }

    companion object {
        const val SECRET = "test-secret-key-for-unit-tests-1234567890"
    }
}
