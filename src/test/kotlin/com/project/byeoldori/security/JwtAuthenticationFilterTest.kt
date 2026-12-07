package com.project.byeoldori.security

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.service.CachedUserLookupService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.CannotCreateTransactionException

/**
 * JWT 필터의 실패 응답 구분: 토큰 문제는 401, 사용자 조회 중 DB 장애는 503.
 * 예전에는 DB 장애도 401 로 응답해, 웹이 재발급까지 실패하면 로그인 상태를 지워 사용자가 전부 로그아웃됐다.
 */
class JwtAuthenticationFilterTest {

    private val jwt = JwtUtil("test-secret-key-for-unit-tests-1234567890", accessExpMs = 3_600_000, refreshExpMs = 1_209_600_000)
    private val lookup = mock(CachedUserLookupService::class.java)
    private val filter = JwtAuthenticationFilter(jwt, lookup, ObjectMapper(), ClientIpResolver(""))

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    private fun run(token: String): Pair<MockHttpServletResponse, MockFilterChain> {
        val req = MockHttpServletRequest("GET", "/users/me").apply { addHeader("Authorization", "Bearer $token") }
        val res = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(req, res, chain)
        return res to chain
    }

    @Test
    fun `정상 토큰이면 인증을 등록하고 다음 필터로 넘긴다`() {
        val user = User(id = 1, email = "u@test.com", passwordHash = "x", name = "u", phone = "010")
        `when`(lookup.findByEmail("u@test.com")).thenReturn(user)
        val (res, chain) = run(jwt.generateAccessToken("u@test.com"))
        assertThat(res.status).isEqualTo(200)
        assertThat(chain.request).isNotNull()
        assertThat(SecurityContextHolder.getContext().authentication?.principal).isEqualTo(user)
    }

    @Test
    fun `사용자 조회 중 DB 장애는 401 이 아니라 503 으로 응답한다`() {
        `when`(lookup.findByEmail("u@test.com")).thenThrow(DataAccessResourceFailureException("db down"))
        val (res, chain) = run(jwt.generateAccessToken("u@test.com"))
        assertThat(res.status).isEqualTo(503)
        assertThat(chain.request).isNull()
    }

    @Test
    fun `커넥션을 얻지 못한 경우(트랜잭션 시작 실패)도 503 으로 응답한다`() {
        `when`(lookup.findByEmail("u@test.com")).thenThrow(CannotCreateTransactionException("no connection"))
        val (res, _) = run(jwt.generateAccessToken("u@test.com"))
        assertThat(res.status).isEqualTo(503)
    }

    @Test
    fun `공개 조회 주소에서 잘못된 토큰이어도 다음 필터는 한 번만 호출되고 그 예외는 그대로 전파된다`() {
        val expired = JwtUtil("test-secret-key-for-unit-tests-1234567890", -10_000, 1_209_600_000).generateAccessToken("u@test.com")
        listOf(jwt.generateRefreshToken("u@test.com"), expired, "not-a-jwt").forEach { token ->
            var calls = 0
            val throwingChain = jakarta.servlet.FilterChain { _, _ ->
                calls++
                throw IllegalStateException("downstream failure")
            }
            val req = MockHttpServletRequest("GET", "/community/posts/1").apply { addHeader("Authorization", "Bearer $token") }
            val res = MockHttpServletResponse()

            org.assertj.core.api.Assertions.assertThatThrownBy { filter.doFilter(req, res, throwingChain) }
                .isInstanceOf(IllegalStateException::class.java).hasMessage("downstream failure")
            assertThat(calls).describedAs(token.take(10)).isEqualTo(1)
            assertThat(res.contentAsString).isEmpty()
        }
    }

    private fun runAt(method: String, path: String, token: String): Triple<MockHttpServletResponse, MockFilterChain, MockHttpServletRequest> {
        val req = MockHttpServletRequest(method, path).apply { addHeader("Authorization", "Bearer $token") }
        val res = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(req, res, chain)
        return Triple(res, chain, req)
    }

    private val alice = User(id = 1, email = "u@test.com", passwordHash = "x", name = "u", phone = "010")
    private val expiredToken get() = JwtUtil("test-secret-key-for-unit-tests-1234567890", -10_000, 1_209_600_000).generateAccessToken("u@test.com")
    private val forgedToken get() = JwtUtil("another-secret-key-for-unit-tests-0987654321", 3_600_000, 1_209_600_000).generateAccessToken("u@test.com")

    @Test
    fun `공개 GET 에서 만료·위조·깨진·refresh 토큰은 비로그인으로 다음 필터에 넘어간다(사용자가 있어도 인증·currentUser 없음)`() {
        `when`(lookup.findByEmail("u@test.com")).thenReturn(alice)
        listOf(
            "만료" to expiredToken, "위조" to forgedToken, "깨짐" to "not-a-jwt",
            "refresh" to jwt.generateRefreshToken("u@test.com"),
        ).forEach { (kind, token) ->
            listOf("/community/posts/1", "/observationsites/1/reviews").forEach { path ->
                SecurityContextHolder.clearContext()
                val (res, chain, req) = runAt("GET", path, token)
                assertThat(res.status).describedAs("$kind $path").isEqualTo(200)
                assertThat(res.contentAsString).describedAs("$kind $path").isEmpty()
                assertThat(chain.request).describedAs("$kind $path").isNotNull()
                assertThat(SecurityContextHolder.getContext().authentication).describedAs("$kind $path").isNull()
                assertThat(req.getAttribute("currentUser")).describedAs("$kind $path").isNull()
            }
        }
    }

    @Test
    fun `공개 주소여도 GET 이 아니거나 커뮤니티 홈이면 거부된 토큰은 401 이다`() {
        val refresh = jwt.generateRefreshToken("u@test.com")
        listOf(
            "POST" to "/community/posts/1/comments", "PUT" to "/community/posts/1", "DELETE" to "/community/posts/1",
            "PATCH" to "/observationsites/1",
            "GET" to "/community/home/reviews", "GET" to "/community/home",
        ).forEach { (method, path) ->
            val (res, chain, _) = runAt(method, path, refresh)
            assertThat(res.status).describedAs("$method $path").isEqualTo(401)
            assertThat(chain.request).describedAs("$method $path").isNull()
        }
    }

    @Test
    fun `공개 GET 에서 사용자 조회 중 알 수 없는 오류는 비로그인으로 넘기고, 공개가 아니면 401 이다`() {
        `when`(lookup.findByEmail("u@test.com")).thenThrow(IllegalStateException("boom"))
        val token = jwt.generateAccessToken("u@test.com")

        val (publicRes, publicChain, _) = runAt("GET", "/community/posts/1", token)
        assertThat(publicRes.status).isEqualTo(200)
        assertThat(publicChain.request).isNotNull()
        assertThat(SecurityContextHolder.getContext().authentication).isNull()

        val (privateRes, privateChain, _) = runAt("GET", "/users/me", token)
        assertThat(privateRes.status).isEqualTo(401)
        assertThat(privateChain.request).isNull()
    }

    @Test
    fun `공개 GET 이어도 사용자 조회 중 DB 장애는 비로그인으로 넘기지 않고 503 이다`() {
        `when`(lookup.findByEmail("u@test.com")).thenThrow(DataAccessResourceFailureException("db down"))
        val (res, chain, _) = runAt("GET", "/community/posts/1", jwt.generateAccessToken("u@test.com"))
        assertThat(res.status).isEqualTo(503)
        assertThat(chain.request).isNull()
    }

    @Test
    fun `거부 로그의 IP 는 클라이언트가 정하는 X-Forwarded-For 맨 왼쪽이 아니라 nginx 가 본 주소다`() {
        val logger = org.slf4j.LoggerFactory.getLogger(JwtAuthenticationFilter::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val req = MockHttpServletRequest("GET", "/users/me").apply {
                remoteAddr = "127.0.0.1"
                addHeader("X-Forwarded-For", "198.51.100.66, 203.0.113.9")
                // refresh 토큰으로 인증 시도 → IP 를 남기는 거부 로그가 나온다(만료 토큰은 validateToken 이 조용히 거른다)
                addHeader("Authorization", "Bearer ${jwt.generateRefreshToken("u@test.com")}")
            }
            filter.doFilter(req, MockHttpServletResponse(), MockFilterChain())
        } finally {
            logger.detachAppender(appender)
        }
        val logs = appender.list.map { it.formattedMessage }
        assertThat(logs).anyMatch { it.contains("203.0.113.9") }
        assertThat(logs).noneMatch { it.contains("198.51.100.66") }
    }

    @Test
    fun `refresh 토큰은 여전히 401 이고 위조 토큰은 인증 없이 통과시킨다(기존 동작)`() {
        assertThat(run(jwt.generateRefreshToken("u@test.com")).first.status).isEqualTo(401)

        val forged = JwtUtil("another-secret-key-for-unit-tests-0987654321", 3_600_000, 1_209_600_000)
            .generateAccessToken("u@test.com")
        val (res, chain) = run(forged)
        assertThat(res.status).isEqualTo(200)
        assertThat(chain.request).isNotNull()
        assertThat(SecurityContextHolder.getContext().authentication).isNull()
    }
}
