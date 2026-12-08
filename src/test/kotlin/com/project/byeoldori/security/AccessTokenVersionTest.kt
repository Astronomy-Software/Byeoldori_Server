package com.project.byeoldori.security

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.service.CachedUserLookupService
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.SignatureAlgorithm
import io.jsonwebtoken.security.Keys
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Date

/**
 * access 토큰 버전(tv): 로그아웃·비밀번호 변경·재설정·탈퇴로 users.token_version 이 올라가면
 * 그 전에 발급된 access 토큰은 만료 전이어도 거부된다. tv 가 없는 예전 토큰은 0 으로 본다.
 */
class AccessTokenVersionTest {

    private val secret = "test-secret-key-for-unit-tests-1234567890"
    private val jwt = JwtUtil(secret, accessExpMs = 3_600_000, refreshExpMs = 1_209_600_000)
    private val lookup = mock(CachedUserLookupService::class.java)
    private val filter = JwtAuthenticationFilter(jwt, lookup, ObjectMapper(), ClientIpResolver(""))

    private fun user(version: Int) =
        User(id = 1, email = "u@test.com", passwordHash = "x", name = "u", phone = "010", tokenVersion = version)

    /** tv 클레임을 넣기 전(이번 변경 전)에 발급된 것과 같은 형태의 access 토큰 */
    private fun legacyAccessToken(): String {
        val key = Keys.hmacShaKeyFor(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(StandardCharsets.UTF_8)))
        return Jwts.builder()
            .setSubject("u@test.com")
            .setIssuedAt(Date())
            .setExpiration(Date(System.currentTimeMillis() + 3_600_000))
            .claim("typ", "access")
            .signWith(key, SignatureAlgorithm.HS256)
            .compact()
    }

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    private fun run(method: String, path: String, token: String): Pair<MockHttpServletResponse, MockFilterChain> {
        val req = MockHttpServletRequest(method, path).apply { addHeader("Authorization", "Bearer $token") }
        val res = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(req, res, chain)
        return res to chain
    }

    @Test
    fun `access 토큰에는 tv 가 들어가고 refresh 에는 없다, tv 가 없는 예전 토큰은 0`() {
        assertThat(jwt.extractTokenVersion(jwt.generateAccessToken("u@test.com", 5))).isEqualTo(5)
        assertThat(jwt.extractTokenVersion(jwt.generateAccessToken("u@test.com"))).isZero()
        assertThat(jwt.extractTokenVersion(jwt.generateRefreshToken("u@test.com"))).isZero()
        val refreshClaims = Jwts.parserBuilder()
            .setSigningKey(Keys.hmacShaKeyFor(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray())))
            .build().parseClaimsJws(jwt.generateRefreshToken("u@test.com")).body
        assertThat(refreshClaims).doesNotContainKey(JwtUtil.TOKEN_VERSION_CLAIM)
        assertThat(jwt.extractTokenVersion(legacyAccessToken())).isZero()
    }

    @Test
    fun `버전이 같으면 인증된다`() {
        val u = user(2)
        `when`(lookup.findByEmail("u@test.com")).thenReturn(u)
        val (res, chain) = run("GET", "/users/me", jwt.generateAccessToken("u@test.com", 2))
        assertThat(res.status).isEqualTo(200)
        assertThat(chain.request).isNotNull()
        assertThat(SecurityContextHolder.getContext().authentication?.principal).isSameAs(u)
    }

    @Test
    fun `버전이 올라간 뒤의 예전 access 토큰은 401 이다(클라이언트는 refresh 로 다시 받는다)`() {
        `when`(lookup.findByEmail("u@test.com")).thenReturn(user(1))
        val (res, chain) = run("GET", "/users/me", jwt.generateAccessToken("u@test.com", 0))
        assertThat(res.status).isEqualTo(401)
        assertThat(chain.request).isNull()
        assertThat(SecurityContextHolder.getContext().authentication).isNull()
    }

    @Test
    fun `공개 GET 에서는 버전이 다른 토큰을 비로그인으로 넘긴다(만료 토큰과 같은 규칙)`() {
        `when`(lookup.findByEmail("u@test.com")).thenReturn(user(1))
        val req = MockHttpServletRequest("GET", "/community/posts/1")
            .apply { addHeader("Authorization", "Bearer ${jwt.generateAccessToken("u@test.com", 0)}") }
        val res = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(req, res, chain)
        assertThat(res.status).isEqualTo(200)
        assertThat(chain.request).isNotNull()
        assertThat(SecurityContextHolder.getContext().authentication).isNull()
        assertThat(req.getAttribute("currentUser")).isNull()
    }

    @Test
    fun `배포 전에 발급된 tv 없는 토큰은 버전이 0 인 사용자에게 그대로 통하고, 한 번이라도 올라간 뒤에는 거부된다`() {
        `when`(lookup.findByEmail("u@test.com")).thenReturn(user(0))
        assertThat(run("GET", "/users/me", legacyAccessToken()).first.status).isEqualTo(200)

        SecurityContextHolder.clearContext()
        `when`(lookup.findByEmail("u@test.com")).thenReturn(user(1))
        assertThat(run("GET", "/users/me", legacyAccessToken()).first.status).isEqualTo(401)
    }

    @Test
    fun `uid 가 이메일로 찾은 계정과 다르면 거부한다(탈퇴 뒤 같은 이메일로 새로 만든 계정)`() {
        // id=1 이던 계정이 탈퇴하고 같은 이메일로 id=9 계정이 생긴 상황. 새 계정의 버전은 0 이라 tv 로는 못 거른다
        val replacement = User(id = 9, email = "u@test.com", passwordHash = "x", name = "새", phone = "010")
        `when`(lookup.findByEmail("u@test.com")).thenReturn(replacement)

        assertThat(run("GET", "/users/me", jwt.generateAccessToken("u@test.com", 0, userId = 1)).first.status).isEqualTo(401)
        SecurityContextHolder.clearContext()
        assertThat(run("GET", "/users/me", jwt.generateAccessToken("u@test.com", 0, userId = 9)).first.status).isEqualTo(200)
    }

    @Test
    fun `uid 가 없는 예전 토큰은 받되, 계정이 그 토큰보다 나중에 만들어졌으면 거부한다`() {
        val legacy = legacyAccessToken() // 지금 발급
        val older = user(0).apply { createdAt = java.time.LocalDateTime.now().minusDays(30) }
        `when`(lookup.findByEmail("u@test.com")).thenReturn(older)
        assertThat(run("GET", "/users/me", legacy).first.status).isEqualTo(200)

        SecurityContextHolder.clearContext()
        val newer = user(0).apply { createdAt = java.time.LocalDateTime.now().plusMinutes(5) }
        `when`(lookup.findByEmail("u@test.com")).thenReturn(newer)
        assertThat(run("GET", "/users/me", legacy).first.status).isEqualTo(401)
    }

    @Test
    fun `예전 토큰의 계정 생성 시각 비교는 초 단위로 엄격하다(같은 초까지만 받고 1초 뒤 계정은 거부)`() {
        val legacy = legacyAccessToken()
        val iat = jwt.extractIssuedAt(legacy)!! // 초 단위로 잘린 발급 시각
        fun createdAt(i: java.time.Instant) = java.time.LocalDateTime.ofInstant(i, java.time.ZoneId.systemDefault())

        `when`(lookup.findByEmail("u@test.com")).thenReturn(user(0).apply { createdAt = createdAt(iat.plusMillis(999)) })
        assertThat(run("GET", "/users/me", legacy).first.status).isEqualTo(200)

        SecurityContextHolder.clearContext()
        `when`(lookup.findByEmail("u@test.com")).thenReturn(user(0).apply { createdAt = createdAt(iat.plusSeconds(1)) })
        assertThat(run("GET", "/users/me", legacy).first.status).isEqualTo(401)
    }

    @Test
    fun `로그인·소셜 로그인·재발급·가입·재설정 주소는 끊긴 access 토큰이 함께 와도 필터에서 막지 않고 인증 없이 넘긴다`() {
        `when`(lookup.findByEmail("u@test.com")).thenReturn(user(1))
        val paths = listOf(
            "/auth/login", "/auth/token", "/auth/google", "/auth/kakao", "/auth/naver",
            "/auth/signup", "/auth/verify-email/resend", "/auth/find-email",
            "/auth/password/reset-request", "/auth/password/reset-confirm",
        )
        paths.forEach { path ->
            listOf(jwt.generateAccessToken("u@test.com", 0, userId = 1), "not-a-jwt").forEach { stale ->
                SecurityContextHolder.clearContext()
                val (res, chain) = run("POST", path, stale)
                assertThat(res.status).describedAs(path).isEqualTo(200)
                assertThat(chain.request).describedAs(path).isNotNull()
                assertThat(SecurityContextHolder.getContext().authentication).describedAs(path).isNull()
            }
        }
        // 정확히 그 주소만: 비슷한 주소·다른 메서드·로그인이 필요한 주소는 그대로 401
        val stale = jwt.generateAccessToken("u@test.com", 0, userId = 1)
        listOf("POST" to "/auth/token/other", "POST" to "/auth/login/", "PUT" to "/auth/login", "POST" to "/users/logout").forEach { (m, p) ->
            SecurityContextHolder.clearContext()
            assertThat(run(m, p, stale).first.status).describedAs("$m $p").isEqualTo(401)
        }
    }
}
