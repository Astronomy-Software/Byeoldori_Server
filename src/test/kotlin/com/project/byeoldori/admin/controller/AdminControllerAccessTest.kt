package com.project.byeoldori.admin.controller

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.admin.service.SystemConfigService
import com.project.byeoldori.common.web.GlobalExceptionHandler
import com.project.byeoldori.config.SecurityConfig
import com.project.byeoldori.security.ClientIpResolver
import com.project.byeoldori.security.JwtAuthenticationFilter
import com.project.byeoldori.security.JwtUtil
import com.project.byeoldori.security.PublicReadRateLimitFilter
import com.project.byeoldori.security.PublicReadRateLimitFilterRegistration
import com.project.byeoldori.security.RateLimitFilter
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.service.CachedUserLookupService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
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
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext

/**
 * 관리자 API(/admin/config) 권한: 비로그인 401, 일반 사용자 403(설정 조회·변경 모두 서비스까지 가지 않음), 관리자만 200.
 * 실제 SecurityConfig·JWT 필터·예외 처리기를 올리고 서비스만 mock 으로 둔다.
 */
@SpringBootTest(
    classes = [AdminControllerAccessTest.TestApp::class],
    properties = ["cors.allowed-origins=http://localhost"]
)
class AdminControllerAccessTest {

    @ImportAutoConfiguration(
        JacksonAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        WebMvcAutoConfiguration::class
    )
    @Import(
        SecurityConfig::class, JwtAuthenticationFilter::class, RateLimitFilter::class, ClientIpResolver::class,
        PublicReadRateLimitFilter::class, PublicReadRateLimitFilterRegistration::class,
        AdminController::class, GlobalExceptionHandler::class
    )
    class TestApp {
        @Bean
        fun jwtUtil() = JwtUtil(SECRET, accessExpMs = 3_600_000, refreshExpMs = 1_209_600_000)

        @Bean
        fun redis(): StringRedisTemplate = mock(StringRedisTemplate::class.java)
    }

    @MockitoBean lateinit var configService: SystemConfigService
    @MockitoBean lateinit var userLookup: CachedUserLookupService

    @Autowired lateinit var context: WebApplicationContext
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var jwt: JwtUtil

    private lateinit var mvc: MockMvc
    private val user = User(id = 1, email = "user@test.com", passwordHash = "x", name = "사용자", phone = "010")
    private val admin = User(id = 2, email = "admin@test.com", passwordHash = "x", name = "관리자", phone = "010")
        .apply { roles = mutableSetOf("USER", "ADMIN") }

    @BeforeEach
    fun setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply<DefaultMockMvcBuilder>(springSecurity()).build()
        reset(configService, userLookup)
        `when`(userLookup.findByEmail("user@test.com")).thenReturn(user)
        `when`(userLookup.findByEmail("admin@test.com")).thenReturn(admin)
        `when`(configService.getAll()).thenReturn(mapOf("moderation.required" to "true"))
    }

    private fun token(email: String) = jwt.generateAccessToken(email)

    private fun getConfig(token: String?): MockHttpServletResponse =
        mvc.perform(get("/admin/config").apply { token?.let { header("Authorization", "Bearer $it") } })
            .andReturn().response.also { it.characterEncoding = "UTF-8" }

    private fun putConfig(token: String?, body: String = """{"key":"moderation.required","value":"false"}"""): MockHttpServletResponse =
        mvc.perform(
            put("/admin/config").contentType(MediaType.APPLICATION_JSON).content(body)
                .apply { token?.let { header("Authorization", "Bearer $it") } }
        ).andReturn().response.also { it.characterEncoding = "UTF-8" }

    @Test
    fun `비로그인은 조회·변경 모두 401 이고 서비스까지 가지 않는다`() {
        val read = getConfig(null)
        val write = putConfig(null)

        assertThat(read.status).isEqualTo(401)
        assertThat(write.status).isEqualTo(401)
        assertThat(objectMapper.readTree(read.contentAsByteArray)["success"].asBoolean()).isFalse()
        verifyNoInteractions(configService)
    }

    @Test
    fun `위조·만료된 토큰도 401`() {
        val forged = JwtUtil("another-secret-key-for-unit-tests-0987654321", 3_600_000, 1_209_600_000)
            .generateAccessToken("admin@test.com")
        val expired = JwtUtil(SECRET, accessExpMs = -1_000, refreshExpMs = 1_209_600_000).generateAccessToken("admin@test.com")

        assertThat(getConfig(forged).status).isEqualTo(401)
        assertThat(putConfig(expired).status).isEqualTo(401)
        verifyNoInteractions(configService)
    }

    @Test
    fun `일반 사용자는 조회·변경 모두 403 이고 설정을 읽거나 바꾸지 않는다`() {
        val read = getConfig(token("user@test.com"))
        val write = putConfig(token("user@test.com"))

        assertThat(read.status).isEqualTo(403)
        assertThat(write.status).isEqualTo(403)
        assertThat(objectMapper.readTree(write.contentAsByteArray)["message"].asText()).isEqualTo("관리자 권한이 필요합니다.")
        verifyNoInteractions(configService)
    }

    @Test
    fun `관리자는 설정을 조회하고 변경할 수 있다`() {
        val read = getConfig(token("admin@test.com"))
        assertThat(read.status).isEqualTo(200)
        assertThat(read.contentAsString).contains("moderation.required")
        verify(configService).getAll()

        val write = putConfig(token("admin@test.com"))
        assertThat(write.status).isEqualTo(200)
        verify(configService).set("moderation.required", "false")
    }

    @Test
    fun `관리자라도 설정 키가 비어 있으면 400 이고 저장하지 않는다`() {
        val res = putConfig(token("admin@test.com"), """{"key":" ","value":"x"}""")

        assertThat(res.status).isEqualTo(400)
        verifyNoInteractions(configService)
    }

    companion object {
        const val SECRET = "test-secret-key-for-unit-tests-1234567890"
    }
}
