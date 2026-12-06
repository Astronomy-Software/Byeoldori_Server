package com.project.byeoldori.ai.client

import com.anthropic.client.AnthropicClient
import com.anthropic.core.JsonValue
import com.anthropic.core.jsonMapper
import com.anthropic.core.http.Headers
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.InternalServerException
import com.anthropic.errors.RateLimitException
import com.anthropic.models.beta.messages.BetaMessage
import com.anthropic.models.beta.messages.MessageCreateParams
import com.fasterxml.jackson.databind.JsonNode
import com.project.byeoldori.ai.config.StarmapAiProperties
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.ArgumentMatchers
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.time.ZonedDateTime

/** 네트워크 없이 요청 본문 모양과 응답·예외 처리만 확인한다. */
class AnthropicStarmapAiClientTest {

    private val props = StarmapAiProperties()
    private val request = StarmapAiRequest(
        message = "오리온자리 설명해줘",
        history = listOf(StarmapAiTurn(StarmapAiTurn.Role.USER, "안녕"), StarmapAiTurn(StarmapAiTurn.Role.ASSISTANT, "안녕하세요!")),
        now = ZonedDateTime.parse("2026-12-06T21:00:00+09:00[Asia/Seoul]"),
    )

    private fun body(params: MessageCreateParams): JsonNode = jsonMapper().valueToTree(params._body())

    @Test
    fun `요청 본문 - 모델, 토큰, effort low, 구조화 출력, 캐시 지점, 대체 모델, 샘플링 값 없음`() {
        val params = AnthropicStarmapAiClient.buildParams(request, props)
        val body = body(params)

        assertThat(body["model"].asText()).isEqualTo("claude-sonnet-5-5")
        assertThat(body["max_tokens"].asLong()).isEqualTo(1500)
        assertThat(body.has("temperature")).isFalse()
        assertThat(body.has("top_p")).isFalse()
        assertThat(body.has("tool_choice")).isFalse()
        assertThat(body.has("stream")).isFalse()

        // 고정 시스템 프롬프트에만 캐시 지점, 바뀌는 시각은 그 뒤 블록
        val system = body["system"]
        assertThat(system.size()).isEqualTo(2)
        assertThat(system[0]["text"].asText()).isEqualTo(StarmapAiPrompt.SYSTEM)
        assertThat(system[0]["cache_control"]["type"].asText()).isEqualTo("ephemeral")
        assertThat(system[1].has("cache_control")).isFalse()
        assertThat(system[1]["text"].asText()).contains("2026-12-06T21:00:00+09:00")

        val output = body["output_config"]
        assertThat(output["effort"].asText()).isEqualTo("low")
        assertThat(output["format"]["type"].asText()).isEqualTo("json_schema")
        val schema = output["format"]["schema"]
        assertThat(schema["additionalProperties"].asBoolean()).isFalse()
        assertThat(schema["required"].map { it.asText() }).containsExactly("answer", "steps")
        val variants = schema["properties"]["steps"]["items"]["anyOf"]
        assertThat(variants.map { it["properties"]["type"]["const"].asText() })
            .containsExactly("camera-move", "highlight-stars", "draw-line", "toggle-constellation", "set-time", "clear-overlays")
        variants.forEach { assertThat(it["additionalProperties"].asBoolean()).isFalse() }
        // 엔진(EduStep) 필드 이름
        assertThat(variants[2]["properties"].has("lineColor")).isTrue()
        assertThat(variants[3]["properties"].fieldNames().asSequence().toList())
            .containsExactlyInAnyOrder("type", "constellationLines", "constellationLabels", "constellationImages")
        assertThat(variants[4]["required"].map { it.asText() }).containsExactly("type", "time")

        assertThat(body["fallbacks"].asText()).isEqualTo("default")
        assertThat(params._headers().values("anthropic-beta").joinToString(",")).contains(AnthropicStarmapAiClient.FALLBACK_BETA)

        val messages = body["messages"]
        assertThat(messages.map { it["role"].asText() }).containsExactly("user", "assistant", "user")
        assertThat(messages.last()["content"].asText()).isEqualTo("오리온자리 설명해줘")
    }

    @Test
    fun `시스템 프롬프트는 요청마다 같다(캐시 적중)`() {
        val other = request.copy(message = "북극성은 어디 있어?", now = request.now.plusHours(3))
        val a = body(AnthropicStarmapAiClient.buildParams(request, props))["system"][0]
        val b = body(AnthropicStarmapAiClient.buildParams(other, props))["system"][0]
        assertThat(a).isEqualTo(b)
    }

    private fun message(stopReason: String, content: String): BetaMessage = jsonMapper().readValue(
        """{"id":"msg_1","type":"message","role":"assistant","model":"claude-sonnet-5-5","content":$content,
            "stop_reason":"$stopReason","stop_sequence":null,
            "usage":{"input_tokens":900,"output_tokens":120,"cache_read_input_tokens":800,"cache_creation_input_tokens":0}}""",
        BetaMessage::class.java
    )

    @Test
    fun `end_turn 은 텍스트 블록만 모아 돌려주고 사용량을 담는다`() {
        val result = AnthropicStarmapAiClient.toResult(
            message("end_turn", """[{"type":"thinking","thinking":"","signature":"sig"},{"type":"text","text":"{\"answer\":\"hi\",\"steps\":[]}"}]""")
        )
        assertThat(result).isInstanceOf(StarmapAiResult.Completed::class.java)
        assertThat((result as StarmapAiResult.Completed).json).isEqualTo("""{"answer":"hi","steps":[]}""")
        assertThat(result.usage).isEqualTo(StarmapAiUsage(900, 120, 800, 0, "claude-sonnet-5-5"))
    }

    @Test
    fun `refusal 은 거절, max_tokens 는 끊김`() {
        assertThat(AnthropicStarmapAiClient.toResult(message("refusal", "[]"))).isInstanceOf(StarmapAiResult.Refused::class.java)
        val cut = AnthropicStarmapAiClient.toResult(message("max_tokens", """[{"type":"text","text":"{\"answer\":\"오리"}]"""))
        assertThat(cut).isEqualTo(StarmapAiResult.Truncated("max_tokens", cut.usage))
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> anyK(): T { ArgumentMatchers.any<T>(); return null as T }

    private fun clientThrowing(e: Throwable): AnthropicStarmapAiClient {
        val sdk = mock(AnthropicClient::class.java, RETURNS_DEEP_STUBS)
        `when`(sdk.beta().messages().create(anyK<MessageCreateParams>())).thenThrow(e)
        return AnthropicStarmapAiClient(sdk, props)
    }

    @Test
    fun `SDK 예외는 종류만 남기고 원문은 버린다`() {
        val headers = Headers.builder().build()
        val body = JsonValue.from(mapOf("error" to mapOf("message" to "upstream secret")))
        val cases = mapOf(
            RateLimitException.builder().headers(headers).body(body).build() to "rate_limited",
            InternalServerException.builder().statusCode(529).headers(headers).body(body).build() to "status_529",
            AnthropicIoException("socket closed", null) to "connection",
        )
        cases.forEach { (thrown, reason) ->
            val e = assertThrows<StarmapAiCallException> { clientThrowing(thrown).ask(request) }
            assertThat(e.reason).isEqualTo(reason)
            assertThat(e.message).doesNotContain("secret").doesNotContain("socket")
            assertThat(e.cause).isNull()
        }
    }
}
