package com.project.byeoldori.ai.controller

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.ai.dto.StarmapChatRequest
import com.project.byeoldori.ai.dto.StarmapChatResponse
import com.project.byeoldori.ai.dto.StarmapStatusResponse
import com.project.byeoldori.ai.dto.StarmapStep
import com.project.byeoldori.ai.service.StarmapAiService
import com.project.byeoldori.common.exception.AiQuotaExceededException
import com.project.byeoldori.common.exception.AiUnavailableException
import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.common.web.GlobalExceptionHandler
import com.project.byeoldori.config.SecurityConfig
import com.project.byeoldori.security.ClientIpResolver
import com.project.byeoldori.security.JwtAuthenticationFilter
import com.project.byeoldori.security.JwtUtil
import com.project.byeoldori.security.RateLimitFilter
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.service.CachedUserLookupService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers
import org.mockito.Mockito.mock
import org.mockito.Mockito.reset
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext

/** 실제 SecurityConfig·JWT 필터·예외 처리기를 올리고 서비스만 mock 으로 둔다. */
@SpringBootTest(
    classes = [StarmapAiAccessTest.TestApp::class],
    properties = ["cors.allowed-origins=http://localhost"]
)
class StarmapAiAccessTest {

    @ImportAutoConfiguration(
        JacksonAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        WebMvcAutoConfiguration::class
    )
    @Import(
        SecurityConfig::class, JwtAuthenticationFilter::class, RateLimitFilter::class, ClientIpResolver::class,
        StarmapAiController::class, GlobalExceptionHandler::class
    )
    class TestApp {
        @Bean
        fun jwtUtil() = JwtUtil(SECRET, accessExpMs = 3_600_000, refreshExpMs = 1_209_600_000)

        @Bean
        fun redis(): StringRedisTemplate = mock(StringRedisTemplate::class.java)
    }

    @MockitoBean lateinit var service: StarmapAiService
    @MockitoBean lateinit var userLookup: CachedUserLookupService

    @Autowired lateinit var context: WebApplicationContext
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var jwt: JwtUtil

    private lateinit var mvc: MockMvc
    private val alice = User(id = 7, email = "alice@test.com", passwordHash = "x", name = "앨리스", phone = "010")
    private lateinit var token: String

    @Suppress("UNCHECKED_CAST")
    private fun <T> anyK(): T { ArgumentMatchers.any<T>(); return null as T }

    @BeforeEach
    fun setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply<DefaultMockMvcBuilder>(springSecurity()).build()
        reset(service, userLookup)
        `when`(userLookup.findByEmail("alice@test.com")).thenReturn(alice)
        token = jwt.generateAccessToken("alice@test.com")
    }

    private fun chat(body: String, auth: Boolean = true): MockHttpServletResponse =
        mvc.perform(post("/ai/starmap/chat").contentType(MediaType.APPLICATION_JSON).content(body)
            .apply { if (auth) header("Authorization", "Bearer $token") })
            .andReturn().response.also { it.characterEncoding = "UTF-8" }

    @Test
    fun `비로그인은 상태·질문 모두 401`() {
        assertThat(mvc.perform(get("/ai/starmap/status")).andReturn().response.status).isEqualTo(401)
        assertThat(chat("""{"message":"오리온자리"}""", auth = false).status).isEqualTo(401)
    }

    @Test
    fun `상태 - 로그인 사용자 id 로 조회하고 null 도 그대로 내보낸다`() {
        `when`(service.status(7)).thenReturn(StarmapStatusResponse(enabled = false, remainingToday = null))
        val res = mvc.perform(get("/ai/starmap/status").header("Authorization", "Bearer $token")).andReturn().response
        assertThat(res.status).isEqualTo(200)
        val data = objectMapper.readTree(res.contentAsByteArray)["data"]
        assertThat(data["enabled"].asBoolean()).isFalse()
        assertThat(data.has("remainingToday")).isTrue()
        assertThat(data["remainingToday"].isNull).isTrue()
    }

    @Test
    fun `질문 - ApiResponse data 에 answer·steps·remainingToday, 쓰지 않는 step 필드는 빠진다`() {
        `when`(service.chat(ArgumentMatchers.eq(7L), anyK<StarmapChatRequest>())).thenReturn(
            StarmapChatResponse("겨울철 별자리예요.", listOf(StarmapStep(type = "camera-move", target = "Rigel")), 29)
        )
        val res = chat("""{"message":"오리온자리","history":[{"role":"user","text":"안녕"},{"role":"assistant","text":"안녕하세요"}]}""")
        assertThat(res.status).isEqualTo(200)
        val root = objectMapper.readTree(res.contentAsByteArray)
        assertThat(root["success"].asBoolean()).isTrue()
        assertThat(root["data"]["answer"].asText()).isEqualTo("겨울철 별자리예요.")
        assertThat(root["data"]["remainingToday"].asInt()).isEqualTo(29)
        val step = root["data"]["steps"][0]
        assertThat(step.fieldNames().asSequence().toList()).containsExactly("type", "target")
    }

    @Test
    fun `오류 상태 - 400 입력, 429 한도, 503 꺼짐·실패(한국어 메시지)`() {
        `when`(service.chat(ArgumentMatchers.eq(7L), anyK<StarmapChatRequest>()))
            .thenThrow(InvalidInputException("질문을 입력해주세요."))
            .thenThrow(AiQuotaExceededException())
            .thenThrow(AiUnavailableException())

        listOf(400 to "질문을 입력해주세요.", 429 to "내일", 503 to "AI 도우미").forEach { (status, text) ->
            val res = chat("""{"message":"x"}""")
            assertThat(res.status).isEqualTo(status)
            assertThat(objectMapper.readTree(res.contentAsByteArray)["message"].asText()).contains(text)
        }
    }

    @Test
    fun `깨진 JSON 본문은 400`() {
        assertThat(chat("{not json").status).isEqualTo(400)
    }

    companion object {
        const val SECRET = "test-secret-key-for-unit-tests-1234567890"
    }
}
