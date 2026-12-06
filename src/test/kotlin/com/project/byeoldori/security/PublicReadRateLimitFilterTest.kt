package com.project.byeoldori.security

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.user.entity.User
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.time.LocalDateTime

/** 비로그인 공개 조회의 IP별 한도(일반 120, 검색 20, Cloudflare 대역 600 / 분). */
class PublicReadRateLimitFilterTest {

    private val redis = mock(StringRedisTemplate::class.java)
    private val filter = PublicReadRateLimitFilter(redis, ObjectMapper(), ClientIpResolver("test-proxy-secret"))
    private val counts = mutableMapOf<String, Long>()

    private fun counting() {
        `when`(redis.execute(eq(RateLimitFilter.INCR_WITH_TTL), anyList(), eq("60")))
            .thenAnswer { inv -> val k = inv.getArgument<List<String>>(1)[0]; counts.merge(k, 1L, Long::plus) }
    }

    private fun send(
        path: String, xff: String? = null, method: String = "GET", user: User? = null,
        proxied: String? = null, params: List<Pair<String, String>> = emptyList(),
    ): MockHttpServletResponse {
        val req = MockHttpServletRequest(method, path).apply {
            xff?.let { addHeader("X-Forwarded-For", it) }   // peer 는 기본 127.0.0.1(nginx)
            proxied?.let {
                addHeader(ClientIpResolver.PROXY_SECRET_HEADER, "test-proxy-secret")
                addHeader(ClientIpResolver.CLIENT_IP_HEADER, it)
            }
            user?.let { setAttribute("currentUser", it) }
            params.forEach { (k, v) -> addParameter(k, v) }
        }
        val res = MockHttpServletResponse()
        filter.doFilter(req, res, MockFilterChain())
        return res
    }

    private fun allowedBefore429(send: () -> MockHttpServletResponse): Int {
        var ok = 0
        while (ok < 1000 && send().status != 429) ok++
        return ok
    }

    @Test
    fun `비로그인 공개 GET 은 IP당 분당 120회, 넘으면 기존 레이트리밋과 같은 429 본문`() {
        counting()
        assertThat(allowedBefore429 { send("/community/FREE/posts", xff = "198.51.100.1") }).isEqualTo(120)
        val res = send("/observationsites/3", xff = "198.51.100.1")
        assertThat(res.status).isEqualTo(429)
        assertThat(res.contentAsString).contains("요청이 너무 많습니다. 잠시 후 다시 시도해주세요.").contains("\"success\":false")
        assertThat(send("/community/posts/1", xff = "198.51.100.2").status).isEqualTo(200)   // 다른 IP 는 따로
    }

    @Test
    fun `공개 주소 7곳과 인코딩·끝 슬래시 변형, HEAD 는 같은 버킷으로 센다`() {
        counting()
        val paths = listOf(
            "/observationsites", "/observationsites/1", "/observationsites/1/reviews", "/observationsites/name",
            "/community/REVIEW/posts", "/community/posts/1", "/community/posts/1/comments",
            "/community/%46REE/posts", "/%63ommunity/posts/1", "/community/posts/1/",
        )
        paths.forEach { assertThat(send(it, xff = "198.51.100.3").status).describedAs(it).isEqualTo(200) }
        send("/community/posts/1", xff = "198.51.100.3", method = "HEAD")
        assertThat(counts).containsExactlyEntriesOf(mapOf("rate:public:198.51.100.3" to paths.size + 1L))
    }

    @Test
    fun `keyword·keyword 배열 중 하나라도 값이 있으면 검색(분당 20회), 목록 주소에서만`() {
        counting()
        assertThat(allowedBefore429 {
            send("/community/FREE/posts", xff = "198.51.100.4", params = listOf("keyword" to "오리온"))
        }).isEqualTo(20)
        // MVC 가 받아 주는 다른 형태도 같은 검색 버킷
        assertThat(send("/community/FREE/posts", xff = "198.51.100.4", params = listOf("keyword[]" to "별")).status).isEqualTo(429)
        assertThat(send("/observationsites/name", xff = "198.51.100.4", params = listOf("keyword" to " ", "keyword" to "천문대")).status).isEqualTo(429)
        // 빈 값뿐이거나 keyword 를 쓰지 않는 주소는 일반 조회
        assertThat(send("/community/FREE/posts", xff = "198.51.100.4", params = listOf("keyword" to "  ", "keyword[]" to "")).status).isEqualTo(200)
        assertThat(send("/community/posts/1", xff = "198.51.100.4", params = listOf("keyword" to "별")).status).isEqualTo(200)
        assertThat(counts["rate:public:198.51.100.4"]).isEqualTo(2L)
    }

    @Test
    fun `Cloudflare 대역(웹 서버 렌더링)은 IP당 분당 600회로 따로 센다(IPv4-mapped 표기 포함)`() {
        counting()
        assertThat(allowedBefore429 { send("/community/posts/1", xff = "104.16.5.5") }).isEqualTo(600)
        assertThat(send("/community/posts/1", xff = "::ffff:104.16.5.5").status).isEqualTo(429)   // 같은 주소, 같은 키
        assertThat(counts.keys).containsOnly("rate:public-cf:104.16.5.5")
        send("/community/FREE/posts", xff = "2606:4700::6810:1", params = listOf("keyword" to "별"))
        assertThat(counts).containsKey("rate:public-cf:2606:4700:0:0:0:0:6810:1")
    }

    @Test
    fun `웹 프록시가 비밀과 함께 보낸 요청은 실제 사용자 IP 로 120회`() {
        counting()
        assertThat(allowedBefore429 { send("/community/posts/1", xff = "104.16.5.5", proxied = "203.0.113.50") }).isEqualTo(120)
        assertThat(counts.keys).containsOnly("rate:public:203.0.113.50")
    }

    @Test
    fun `JWT 필터가 정한 로그인 사용자는 세지 않고, 탈퇴 계정이면 비로그인으로 센다`() {
        counting()
        val active = User(id = 1, email = "a@test.com", passwordHash = "x", name = "a", phone = "010")
        val gone = User(id = 2, email = "b@test.com", passwordHash = "x", name = "b", phone = "011").apply { deletedAt = LocalDateTime.now() }
        repeat(200) { assertThat(send("/community/posts/1", xff = "198.51.100.5", user = active).status).isEqualTo(200) }
        assertThat(counts).isEmpty()
        send("/community/posts/1", xff = "198.51.100.5", user = gone)
        assertThat(counts).containsExactlyEntriesOf(mapOf("rate:public:198.51.100.5" to 1L))
    }

    @Test
    fun `공개 주소의 쓰기 요청과 공개가 아닌 GET 은 세지 않는다`() {
        counting()
        send("/community/FREE/posts", xff = "198.51.100.6", method = "POST")
        send("/community/home/reviews", xff = "198.51.100.6")
        send("/me/saved-sites", xff = "198.51.100.6")
        assertThat(counts).isEmpty()
    }

    @Test
    fun `Redis 장애면 한도 검사 없이 통과`() {
        `when`(redis.execute(eq(RateLimitFilter.INCR_WITH_TTL), anyList(), anyString()))
            .thenThrow(RedisConnectionFailureException("down"))
        val chain = MockFilterChain()
        val res = MockHttpServletResponse()
        filter.doFilter(MockHttpServletRequest("GET", "/community/posts/1"), res, chain)
        assertThat(res.status).isEqualTo(200)
        assertThat(chain.request).isNotNull
    }
}
