package com.project.byeoldori.security

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.time.Duration

/**
 * 레이트리밋 카운터는 INCR 와 TTL 설정을 한 번의 Lua 스크립트로 원자 실행해야 한다.
 * 예전에는 INCR 뒤 count == 1 일 때만 따로 EXPIRE 를 걸어, EXPIRE 가 실패하면 TTL 없는 키가 남아 영구 429 가 됐다.
 */
class RateLimitFilterTest {

    private val redis = mock(StringRedisTemplate::class.java)
    private val jwt = JwtUtil("test-secret-key-for-unit-tests-1234567890", 3_600_000, 1_209_600_000)
    private val filter = RateLimitFilter(redis, ObjectMapper(), ClientIpResolver("test-proxy-secret"), jwt)

    private fun login(ip: String): MockHttpServletResponse {
        val req = MockHttpServletRequest("POST", "/auth/login").apply { remoteAddr = ip }
        val res = MockHttpServletResponse()
        filter.doFilter(req, res, MockFilterChain())
        return res
    }

    @Test
    fun `카운터는 스크립트 한 번으로 올리고 창 길이를 TTL 인자로 넘기며 한도를 넘으면 429`() {
        var count = 0L
        `when`(redis.execute(eq(RateLimitFilter.INCR_WITH_TTL), eq(listOf("rate:/auth/login:1.2.3.4")), eq("60")))
            .thenAnswer { ++count }

        repeat(10) { assertThat(login("1.2.3.4").status).isEqualTo(200) }
        assertThat(login("1.2.3.4").status).isEqualTo(429)

        // 따로 부르는 INCR·EXPIRE 경로는 더 이상 쓰지 않는다
        verify(redis, never()).opsForValue()
        verify(redis, never()).expire(anyString(), eq(Duration.ofMinutes(1)))
    }

    @Test
    fun `Redis 가 응답하지 않으면 500 대신 한도 검사 없이 통과시킨다`() {
        `when`(redis.execute(eq(RateLimitFilter.INCR_WITH_TTL), org.mockito.ArgumentMatchers.anyList(), anyString()))
            .thenThrow(org.springframework.data.redis.RedisConnectionFailureException("down"))
        for (path in listOf("/auth/login", "/auth/token")) {
            val chain = MockFilterChain()
            val res = MockHttpServletResponse()
            filter.doFilter(MockHttpServletRequest("POST", path).apply { remoteAddr = "9.9.9.9" }, res, chain)
            assertThat(res.status).`as`(path).isEqualTo(200)
            assertThat(chain.request).`as`(path).isNotNull   // 다음 단계(컨트롤러)로 넘어갔다
        }
    }

    @Test
    fun `토큰 재발급·비밀번호 재설정 확인·비밀번호 변경에도 IP별 한도가 있다`() {
        fun limitOf(method: String, path: String, window: String, ip: String): Int {
            var count = 0L
            `when`(redis.execute(eq(RateLimitFilter.INCR_WITH_TTL), eq(listOf("rate:$path:$ip")), eq(window)))
                .thenAnswer { ++count }
            var ok = 0
            while (ok < 100) {
                val res = MockHttpServletResponse()
                filter.doFilter(MockHttpServletRequest(method, path).apply { remoteAddr = ip }, res, MockFilterChain())
                if (res.status == 429) break
                ok++
            }
            return ok
        }
        assertThat(limitOf("POST", "/auth/token", "60", "10.0.0.1")).isEqualTo(30)
        assertThat(limitOf("POST", "/auth/password/reset-confirm", "60", "10.0.0.2")).isEqualTo(10)
        assertThat(limitOf("PATCH", "/users/password-change", "600", "10.0.0.3")).isEqualTo(5)
    }

    @Test
    fun `규칙이 없는 경로는 Redis 를 부르지 않는다`() {
        val res = MockHttpServletResponse()
        filter.doFilter(MockHttpServletRequest("GET", "/users/me").apply { remoteAddr = "10.0.0.9" }, res, MockFilterChain())
        assertThat(res.status).isEqualTo(200)
        verify(redis, never()).execute(eq(RateLimitFilter.INCR_WITH_TTL), org.mockito.ArgumentMatchers.anyList(), anyString())
    }

    @Test
    fun `스크립트는 TTL 이 없을 때마다 EXPIRE 를 다시 걸어 TTL 없는 키도 복구한다`() {
        val script = RateLimitFilter.INCR_WITH_TTL.scriptAsString
        assertThat(script).contains("redis.call('INCR', KEYS[1])")
        assertThat(script).contains("redis.call('TTL', KEYS[1]) < 0")
        assertThat(script).contains("redis.call('EXPIRE', KEYS[1], ARGV[1])")
        assertThat(RateLimitFilter.INCR_WITH_TTL.resultType).isEqualTo(java.lang.Long::class.java)
    }

    @Test
    fun `글자를 퍼센트 인코딩하거나 끝 슬래시·대소문자를 바꿔도 같은 규칙과 같은 카운터 키로 센다`() {
        var count = 0L
        `when`(redis.execute(eq(RateLimitFilter.INCR_WITH_TTL), eq(listOf("rate:/auth/login:5.6.7.8")), eq("60")))
            .thenAnswer { ++count }

        val variants = listOf("/auth/login", "/auth/%6Cogin", "/auth/%6c%6f%67%69%6e", "/auth/login/", "/auth/login;x=1", "/Auth/Login")
        repeat(10) { i ->
            val req = MockHttpServletRequest("POST", variants[i % variants.size]).apply { remoteAddr = "5.6.7.8" }
            val res = MockHttpServletResponse()
            filter.doFilter(req, res, MockFilterChain())
            assertThat(res.status).isEqualTo(200)
        }

        val req = MockHttpServletRequest("POST", "/auth/%6Cogin").apply { remoteAddr = "5.6.7.8" }
        val res = MockHttpServletResponse()
        filter.doFilter(req, res, MockFilterChain())
        assertThat(res.status).isEqualTo(429)
        assertThat(count).isEqualTo(11)
    }

    @Test
    fun `X-Forwarded-For 맨 왼쪽을 바꿔 가며 보내도 nginx 가 붙인 IP 하나로 센다`() {
        var count = 0L
        `when`(redis.execute(eq(RateLimitFilter.INCR_WITH_TTL), eq(listOf("rate:/auth/login:1.2.3.4")), eq("60")))
            .thenAnswer { ++count }

        repeat(11) { i ->
            val req = MockHttpServletRequest("POST", "/auth/login").apply {
                addHeader("X-Forwarded-For", "10.0.0.$i, 1.2.3.4")
            }
            val res = MockHttpServletResponse()
            filter.doFilter(req, res, MockFilterChain())
            assertThat(res.status).isEqualTo(if (i < 10) 200 else 429)
        }
    }

    @Test
    fun `웹 프록시가 비밀과 함께 넘긴 사용자 IP 별로 따로 센다`() {
        `when`(redis.execute(eq(RateLimitFilter.INCR_WITH_TTL), eq(listOf("rate:/auth/login:203.0.113.7")), eq("60")))
            .thenReturn(1L)

        val req = MockHttpServletRequest("POST", "/auth/login").apply {
            addHeader("X-Forwarded-For", "104.28.0.1")
            addHeader(ClientIpResolver.PROXY_SECRET_HEADER, "test-proxy-secret")
            addHeader(ClientIpResolver.CLIENT_IP_HEADER, "203.0.113.7")
        }
        val res = MockHttpServletResponse()
        filter.doFilter(req, res, MockFilterChain())

        assertThat(res.status).isEqualTo(200)
        verify(redis).execute(eq(RateLimitFilter.INCR_WITH_TTL), eq(listOf("rate:/auth/login:203.0.113.7")), eq("60"))
    }

    @Test
    fun `규칙이 없는 경로는 Redis 를 건드리지 않는다`() {
        val req = MockHttpServletRequest("GET", "/posts")
        val res = MockHttpServletResponse()
        filter.doFilter(req, res, MockFilterChain())
        assertThat(res.status).isEqualTo(200)
        verify(redis, never()).opsForValue()
    }

    // ── 토큰 재발급은 refresh 토큰(해시)별로 센다 ──

    private val counts = mutableMapOf<String, Long>()
    private fun countByKey() {
        `when`(redis.execute(eq(RateLimitFilter.INCR_WITH_TTL), org.mockito.ArgumentMatchers.anyList(), eq("60")))
            .thenAnswer { inv -> val k = inv.getArgument<List<String>>(1)[0]; counts.merge(k, 1L, Long::plus) }
    }

    private fun tokenBody(token: String) = "{\"refreshToken\":\"" + token + "\"}"

    private fun reissue(ip: String, bodyToken: String? = null, cookieToken: String? = null, chain: MockFilterChain = MockFilterChain()): Int {
        val req = MockHttpServletRequest("POST", "/auth/token").apply {
            remoteAddr = ip
            if (bodyToken != null) { contentType = "application/json"; setContent(tokenBody(bodyToken).toByteArray()) }
            if (cookieToken != null) setCookies(jakarta.servlet.http.Cookie("refreshToken", cookieToken))
        }
        val res = MockHttpServletResponse()
        filter.doFilter(req, res, chain)
        return res.status
    }

    @Test
    fun `같은 IP 라도 refresh 토큰이 다르면 한도를 따로 쓴다(공용 IP 사용자가 서로 막지 않는다)`() {
        countByKey()
        val a = jwt.generateRefreshToken("a@test.com")
        val b = jwt.generateRefreshToken("b@test.com")
        repeat(30) { assertThat(reissue("100.64.0.1", bodyToken = a)).isEqualTo(200) }
        assertThat(reissue("100.64.0.1", bodyToken = a)).isEqualTo(429)
        assertThat(reissue("100.64.0.1", bodyToken = b)).isEqualTo(200)   // 같은 IP, 다른 토큰
    }

    @Test
    fun `같은 refresh 토큰은 IP 가 바뀌어도 30번까지다`() {
        countByKey()
        val a = jwt.generateRefreshToken("a@test.com")
        repeat(30) { i -> assertThat(reissue("10.9.0." + (i + 1), bodyToken = a)).isEqualTo(200) }
        assertThat(reissue("10.9.1.1", bodyToken = a)).isEqualTo(429)
    }

    @Test
    fun `웹의 쿠키 토큰도 토큰별로 세고, 쿠키가 본문보다 먼저다`() {
        countByKey()
        val web = jwt.generateRefreshToken("w@test.com")
        val app = jwt.generateRefreshToken("p@test.com")
        reissue("10.8.0.1", bodyToken = app, cookieToken = web)
        assertThat(counts.keys).containsExactly("rate:/auth/token:rt:" + com.project.byeoldori.user.utils.TokenHasher.sha256Hex(web))
    }

    @Test
    fun `토큰이 없거나 서명이 틀리거나 access 토큰이면 IP 로 센다(아무 문자열로 한도를 피할 수 없다)`() {
        countByKey()
        reissue("10.7.0.1")
        reissue("10.7.0.1", bodyToken = "not-a-jwt")
        reissue("10.7.0.1", bodyToken = JwtUtil("other-secret-key-for-forging-123456789", 3_600_000, 1_209_600_000).generateRefreshToken("x@test.com"))
        reissue("10.7.0.1", bodyToken = jwt.generateAccessToken("x@test.com"))
        assertThat(counts).containsExactlyEntriesOf(mapOf("rate:/auth/token:10.7.0.1" to 4L))
    }

    @Test
    fun `Redis 키에 토큰 원문이 남지 않고, 다음 단계(컨트롤러)는 같은 본문을 읽는다`() {
        countByKey()
        val a = jwt.generateRefreshToken("a@test.com")
        val chain = MockFilterChain()
        reissue("10.6.0.1", bodyToken = a, chain = chain)

        assertThat(counts.keys.single()).doesNotContain(a).matches("rate:/auth/token:rt:[0-9a-f]{64}")
        val passed = chain.request as jakarta.servlet.http.HttpServletRequest
        assertThat(String(passed.inputStream.readAllBytes())).isEqualTo(tokenBody(a))
        assertThat(passed.contentLength).isEqualTo(tokenBody(a).toByteArray().size)
    }

    @Test
    fun `다른 경로의 본문은 읽지 않는다`() {
        countByKey()
        val req = MockHttpServletRequest("POST", "/auth/login").apply {
            remoteAddr = "10.5.0.1"; contentType = "application/json"; setContent(tokenBody("x").toByteArray())
        }
        val chain = MockFilterChain()
        filter.doFilter(req, MockHttpServletResponse(), chain)
        assertThat(chain.request).isSameAs(req)
        assertThat(counts.keys).containsExactly("rate:/auth/login:10.5.0.1")
    }
}
