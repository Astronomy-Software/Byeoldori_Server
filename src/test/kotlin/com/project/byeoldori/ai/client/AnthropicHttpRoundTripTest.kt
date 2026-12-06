package com.project.byeoldori.ai.client

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.ai.config.StarmapAiConfig
import com.project.byeoldori.ai.config.StarmapAiProperties
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 실제 SDK(OkHttp + Jackson) 를 로컬 HTTP 서버에 붙여 요청 직렬화·응답 역직렬화를 확인한다.
 * 런타임 클래스패스의 Jackson 은 Spring Boot 가 고른 2.18.x(SDK 는 2.19.4 를 선언)라 실제로 오가는지 본다.
 */
class AnthropicHttpRoundTripTest {

    private lateinit var server: HttpServer
    private val lastBody = AtomicReference<String>()
    private val lastHeaders = AtomicReference<Map<String, List<String>>>()
    private val hits = AtomicInteger()
    private var status = 200
    private var response = ""

    private val props = StarmapAiProperties(timeoutSeconds = 5)
    private val request = StarmapAiRequest(
        message = "오리온자리 설명해줘",
        history = listOf(StarmapAiTurn(StarmapAiTurn.Role.USER, "안녕"), StarmapAiTurn(StarmapAiTurn.Role.ASSISTANT, "안녕하세요")),
        now = ZonedDateTime.parse("2026-12-06T21:00:00+09:00[Asia/Seoul]"),
    )

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            hits.incrementAndGet()
            lastBody.set(ex.requestBody.readAllBytes().toString(Charsets.UTF_8))
            lastHeaders.set(ex.requestHeaders.mapKeys { it.key.lowercase() })
            val bytes = response.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    private fun client() = StarmapAiConfig.createClient("test-key-not-real", props, "http://127.0.0.1:${server.address.port}")

    private fun messageJson(stop: String, text: String) = ObjectMapper().writeValueAsString(
        mapOf(
            "id" to "msg_1", "type" to "message", "role" to "assistant", "model" to "claude-sonnet-5-5",
            "content" to listOf(mapOf("type" to "thinking", "thinking" to "", "signature" to "sig"), mapOf("type" to "text", "text" to text)),
            "stop_reason" to stop, "stop_sequence" to null,
            "usage" to mapOf("input_tokens" to 1200, "output_tokens" to 150, "cache_read_input_tokens" to 900, "cache_creation_input_tokens" to 0),
        )
    )

    @Test
    fun `요청이 직렬화되어 가고 응답이 역직렬화되어 돌아온다`() {
        val answer = """{"answer":"오리온자리는 겨울 별자리예요.","steps":[{"type":"camera-move","target":"Betelgeuse"}]}"""
        response = messageJson("end_turn", answer)

        client().use { c ->
            val result = c.ask(request)
            assertThat(result).isEqualTo(
                StarmapAiResult.Completed(answer, StarmapAiUsage(1200, 150, 900, 0, "claude-sonnet-5-5", "end_turn"))
            )
        }

        assertThat(hits.get()).isEqualTo(1)
        val sent = ObjectMapper().readTree(lastBody.get())
        assertThat(sent["model"].asText()).isEqualTo("claude-sonnet-5-5")
        assertThat(sent["output_config"]["effort"].asText()).isEqualTo("low")
        assertThat(sent["output_config"]["format"]["type"].asText()).isEqualTo("json_schema")
        assertThat(sent["system"][0]["cache_control"]["type"].asText()).isEqualTo("ephemeral")
        assertThat(sent["messages"].size()).isEqualTo(1)
        assertThat(sent["messages"][0]["content"].asText()).contains("새 질문: 오리온자리 설명해줘")
        assertThat(sent.has("fallbacks")).isFalse()
        // SDK 3.x 는 설정한 키를 X-Api-Key 또는 Authorization: Bearer 로 보낸다. 다른 자격 증명(환경·프로필)이 아니라
        // 우리가 넣은 키가 실렸는지만 본다(값은 출력하지 않는다).
        val headers = lastHeaders.get()
        val viaApiKey = headers["x-api-key"] == listOf("test-key-not-real")
        val viaBearer = headers["authorization"] == listOf("Bearer test-key-not-real")
        assertThat(viaApiKey || viaBearer).describedAs("configured key sent (x-api-key=%s, bearer=%s)", viaApiKey, viaBearer).isTrue()
        assertThat(lastHeaders.get()["anthropic-beta"]).isNull()
    }

    @Test
    fun `refusal·max_tokens 응답도 읽힌다`() {
        response = messageJson("refusal", "")
        client().use { assertThat(it.ask(request)).isInstanceOf(StarmapAiResult.Refused::class.java) }
        response = messageJson("max_tokens", """{"answer":"오리""")
        client().use { assertThat(it.ask(request)).isInstanceOf(StarmapAiResult.Truncated::class.java) }
    }

    @Test
    fun `5xx 는 다시 보내지 않고(재시도 0) 상태 코드만 남긴다`() {
        status = 529
        response = """{"type":"error","error":{"type":"overloaded_error","message":"upstream secret detail"}}"""
        client().use { c ->
            val e = assertThrows<StarmapAiCallException> { c.ask(request) }
            assertThat(e.reason).isEqualTo("status_529")
            assertThat(e.message).doesNotContain("secret")
        }
        assertThat(hits.get()).isEqualTo(1)
    }

    @Test
    fun `런타임 Jackson 버전 기록`() {
        // SDK 가 선언한 2.19 보다 낮은 Boot 관리 버전으로도 위 왕복이 된다는 것을 이 테스트들이 보증한다
        val version = com.fasterxml.jackson.databind.cfg.PackageVersion.VERSION
        assertThat(version.majorVersion).isEqualTo(2)
        assertThat(version.minorVersion).isGreaterThanOrEqualTo(18)
    }
}
