package com.project.byeoldori.user.controller

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.common.exception.ErrorCode
import com.project.byeoldori.common.exception.ForbiddenException
import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.common.exception.NotFoundException
import com.project.byeoldori.common.exception.UnauthorizedException
import com.project.byeoldori.common.web.GlobalExceptionHandler
import com.project.byeoldori.config.SecurityConfig
import com.project.byeoldori.security.ClientIpResolver
import com.project.byeoldori.security.JwtAuthenticationFilter
import com.project.byeoldori.security.JwtUtil
import com.project.byeoldori.security.PublicReadRateLimitFilter
import com.project.byeoldori.security.PublicReadRateLimitFilterRegistration
import com.project.byeoldori.security.RateLimitFilter
import com.project.byeoldori.user.dto.AuthResponseDto
import com.project.byeoldori.user.dto.LoginRequestDto
import com.project.byeoldori.user.dto.PasswordResetConfirmDto
import com.project.byeoldori.user.dto.PasswordResetRequestDto
import com.project.byeoldori.user.service.CachedUserLookupService
import com.project.byeoldori.user.service.UserService
import jakarta.servlet.http.Cookie
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.reset
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import java.time.Instant

/**
 * /auth 엔드포인트의 HTTP 동작: 상태 코드와 refresh 쿠키(HttpOnly·Secure·SameSite=Lax·Path=/·Max-Age, Domain 없음).
 * - 실패 응답에는 Set-Cookie 를 싣지 않는다.
 * - /auth/token 은 쿠키(웹)를 먼저 쓰고, 없거나 비었으면 본문(안드로이드)을 쓴다. 둘 다 없으면 서비스 호출 없이 401.
 * 실제 SecurityConfig·JWT·Rate limit 필터를 올리고 UserService 만 mock 으로 둔다(비로그인으로 접근 가능해야 한다).
 */
@SpringBootTest(
    classes = [AuthControllerHttpTest.TestApp::class],
    properties = ["cors.allowed-origins=http://localhost"]
)
class AuthControllerHttpTest {

    @ImportAutoConfiguration(
        JacksonAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        WebMvcAutoConfiguration::class
    )
    @Import(
        SecurityConfig::class, JwtAuthenticationFilter::class, RateLimitFilter::class, ClientIpResolver::class,
        PublicReadRateLimitFilter::class, PublicReadRateLimitFilterRegistration::class,
        AuthController::class, GlobalExceptionHandler::class
    )
    class TestApp {
        // refresh TTL 14일 → 쿠키 Max-Age 1209600
        @Bean
        fun jwtUtil() = JwtUtil(SECRET, accessExpMs = 3_600_000, refreshExpMs = 1_209_600_000)

        @Bean
        fun redis(): StringRedisTemplate = mock(StringRedisTemplate::class.java)
    }

    @MockitoBean lateinit var userService: UserService
    @MockitoBean lateinit var userLookup: CachedUserLookupService

    @Autowired lateinit var context: WebApplicationContext
    @Autowired lateinit var objectMapper: ObjectMapper

    private lateinit var mvc: MockMvc

    private val issued = AuthResponseDto.of("access-1", "refresh-1", Instant.parse("2026-12-07T01:00:00Z"), Instant.parse("2026-12-21T00:00:00Z"))
    private val renewed = AuthResponseDto.of("access-2", "refresh-2", Instant.parse("2026-12-07T02:00:00Z"), Instant.parse("2026-12-21T01:00:00Z"))

    @Suppress("UNCHECKED_CAST")
    private fun <T> anyK(): T { ArgumentMatchers.any<T>(); return null as T }

    @BeforeEach
    fun setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply<DefaultMockMvcBuilder>(springSecurity()).build()
        reset(userService, userLookup)
    }

    private fun perform(builder: MockHttpServletRequestBuilder): MockHttpServletResponse =
        mvc.perform(builder).andReturn().response.also { it.characterEncoding = "UTF-8" }

    private fun json(path: String, body: String) = post(path).contentType(MediaType.APPLICATION_JSON).content(body)

    private fun MockHttpServletResponse.json() = objectMapper.readTree(contentAsByteArray)

    private fun assertRefreshCookie(res: MockHttpServletResponse, value: String) {
        val cookies = res.getHeaders(HttpHeaders.SET_COOKIE)
        assertThat(cookies).hasSize(1)
        val parts = cookies[0].split(";").map { it.trim() }
        assertThat(parts[0]).isEqualTo("refreshToken=$value")
        assertThat(parts).contains("HttpOnly", "Secure", "SameSite=Lax", "Path=/", "Max-Age=1209600")
        // 프론트가 프록시를 거치므로 host-only 여야 한다
        assertThat(parts.none { it.startsWith("Domain", ignoreCase = true) }).isTrue()
    }

    @Test
    fun `로그인 성공 - 200, 본문에 토큰, refresh 는 HttpOnly·Secure·SameSite=Lax 쿠키로도 내려간다`() {
        `when`(userService.login(LoginRequestDto("a@test.com", "pw"))).thenReturn(issued)

        val res = perform(json("/auth/login", """{"email":"a@test.com","password":"pw"}"""))

        assertThat(res.status).isEqualTo(200)
        assertThat(res.json()["data"]["accessToken"].asText()).isEqualTo("access-1")
        assertRefreshCookie(res, "refresh-1")
    }

    @Test
    fun `로그인 실패 - 비밀번호 오류 400, 미인증 403, 둘 다 쿠키를 싣지 않는다`() {
        `when`(userService.login(LoginRequestDto("a@test.com", "bad")))
            .thenThrow(InvalidInputException("이메일 또는 비밀번호가 올바르지 않습니다."))
        `when`(userService.login(LoginRequestDto("new@test.com", "pw")))
            .thenThrow(ForbiddenException(ErrorCode.EMAIL_NOT_VERIFIED.message))

        val wrong = perform(json("/auth/login", """{"email":"a@test.com","password":"bad"}"""))
        val unverified = perform(json("/auth/login", """{"email":"new@test.com","password":"pw"}"""))

        assertThat(wrong.status).isEqualTo(400)
        assertThat(wrong.getHeaders(HttpHeaders.SET_COOKIE)).isEmpty()
        assertThat(unverified.status).isEqualTo(403)
        assertThat(unverified.getHeaders(HttpHeaders.SET_COOKIE)).isEmpty()
    }

    @Test
    fun `로그인 입력 검증 - 이메일 형식이 틀리거나 비밀번호가 비면 서비스까지 가지 않고 400`() {
        assertThat(perform(json("/auth/login", """{"email":"not-an-email","password":"pw"}""")).status).isEqualTo(400)
        assertThat(perform(json("/auth/login", """{"email":"a@test.com","password":""}""")).status).isEqualTo(400)
        assertThat(perform(json("/auth/login", "{broken")).status).isEqualTo(400)
        verifyNoInteractions(userService)
    }

    @Test
    fun `토큰 재발급 - 쿠키도 본문도 없으면 서비스 호출 없이 401`() {
        val none = perform(post("/auth/token"))
        val blank = perform(json("/auth/token", """{"refreshToken":"  "}""").cookie(Cookie("refreshToken", "")))

        assertThat(none.status).isEqualTo(401)
        assertThat(none.json()["message"].asText()).isEqualTo(ErrorCode.INVALID_TOKEN.message)
        assertThat(blank.status).isEqualTo(401)
        assertThat(none.getHeaders(HttpHeaders.SET_COOKIE)).isEmpty()
        verifyNoInteractions(userService)
    }

    @Test
    fun `토큰 재발급 - 쿠키가 있으면 본문보다 쿠키를 쓰고 새 refresh 쿠키를 내려준다`() {
        `when`(userService.reissue("cookie-refresh")).thenReturn(renewed)

        val res = perform(json("/auth/token", """{"refreshToken":"body-refresh"}""").cookie(Cookie("refreshToken", "cookie-refresh")))

        assertThat(res.status).isEqualTo(200)
        assertThat(res.json()["data"]["accessToken"].asText()).isEqualTo("access-2")
        assertRefreshCookie(res, "refresh-2")
        verify(userService).reissue("cookie-refresh")
    }

    @Test
    fun `토큰 재발급 - 쿠키가 없거나 비었으면 본문 refresh 를 쓴다(안드로이드)`() {
        `when`(userService.reissue("body-refresh")).thenReturn(renewed)

        assertThat(perform(json("/auth/token", """{"refreshToken":"body-refresh"}""")).status).isEqualTo(200)
        assertThat(perform(json("/auth/token", """{"refreshToken":"body-refresh"}""").cookie(Cookie("refreshToken", ""))).status)
            .isEqualTo(200)
        verify(userService, org.mockito.Mockito.times(2)).reissue("body-refresh")
    }

    @Test
    fun `토큰 재발급 - 서비스가 거부하면 401 이고 쿠키를 새로 싣지 않는다`() {
        `when`(userService.reissue("stale")).thenThrow(UnauthorizedException("리프레시 토큰이 일치하지 않습니다."))

        val res = perform(post("/auth/token").cookie(Cookie("refreshToken", "stale")))

        assertThat(res.status).isEqualTo(401)
        assertThat(res.json()["success"].asBoolean()).isFalse()
        assertThat(res.getHeaders(HttpHeaders.SET_COOKIE)).isEmpty()
    }

    @Test
    fun `소셜 로그인도 refresh 쿠키를 같은 속성으로 내려준다`() {
        `when`(userService.loginWithGoogle("code", "https://byeoldori.example/cb")).thenReturn(issued)

        val res = perform(json("/auth/google", """{"code":"code","redirectUri":"https://byeoldori.example/cb"}"""))

        assertThat(res.status).isEqualTo(200)
        assertRefreshCookie(res, "refresh-1")
    }

    @Test
    fun `비밀번호 재설정 요청 - 정보가 맞지 않으면 404, 맞으면 200`() {
        val mismatch = PasswordResetRequestDto("a@test.com", "다른이름", "010-0000-0000")
        doThrow(NotFoundException(ErrorCode.ACCOUNT_INFO_MISMATCH)).`when`(userService).resetPasswordByIdentity(mismatch)

        val bad = perform(json("/auth/password/reset-request", """{"email":"a@test.com","name":"다른이름","phone":"010-0000-0000"}"""))
        val ok = perform(json("/auth/password/reset-request", """{"email":"a@test.com","name":"홍길동","phone":"010-1234-5678"}"""))

        assertThat(bad.status).isEqualTo(404)
        assertThat(bad.json()["message"].asText()).isEqualTo(ErrorCode.ACCOUNT_INFO_MISMATCH.message)
        assertThat(ok.status).isEqualTo(200)
        verify(userService).resetPasswordByIdentity(PasswordResetRequestDto("a@test.com", "홍길동", "010-1234-5678"))
    }

    @Test
    fun `비밀번호 재설정 확인 - 잘못된·만료 토큰은 400, 빈 토큰은 서비스까지 가지 않고 400`() {
        doThrow(InvalidInputException("재설정 링크가 만료되었습니다."))
            .`when`(userService).confirmPasswordReset(PasswordResetConfirmDto("old", "Abcd1234!", "Abcd1234!"))

        val expired = perform(json("/auth/password/reset-confirm", """{"token":"old","newPassword":"Abcd1234!","confirmNewPassword":"Abcd1234!"}"""))
        assertThat(expired.status).isEqualTo(400)
        assertThat(expired.json()["message"].asText()).isEqualTo("재설정 링크가 만료되었습니다.")

        reset(userService)
        val blank = perform(json("/auth/password/reset-confirm", """{"token":"","newPassword":"Abcd1234!","confirmNewPassword":"Abcd1234!"}"""))
        assertThat(blank.status).isEqualTo(400)
        verifyNoInteractions(userService)
    }

    companion object {
        const val SECRET = "test-secret-key-for-unit-tests-1234567890"
    }
}
