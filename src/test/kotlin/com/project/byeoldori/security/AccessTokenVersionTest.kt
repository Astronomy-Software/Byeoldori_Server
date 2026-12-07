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
}
