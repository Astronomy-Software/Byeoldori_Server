package com.project.byeoldori.ai.config

import com.project.byeoldori.ai.client.AnthropicStarmapAiClient
import com.project.byeoldori.ai.client.StarmapAiClient
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner

/** 환경변수 ANTHROPIC_API_KEY 가 있을 때만 Claude 클라이언트를 만든다. 만들 때 네트워크는 쓰지 않는다. */
class StarmapAiConfigTest {

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(StarmapAiConfig::class.java, StarmapAiProperties::class.java)

    private fun withEnv(value: String?) {
        StarmapAiConfig.envReader = { name -> if (name == StarmapAiConfig.API_KEY_ENV) value else null }
    }

    @AfterEach
    fun restore() {
        StarmapAiConfig.envReader = { System.getenv(it) }
    }

    @Test
    fun `환경변수가 없거나 비어 있으면 클라이언트를 만들지 않는다`() {
        listOf(null, "", "   ").forEach { value ->
            withEnv(value)
            runner.run { assertThat(it).doesNotHaveBean(StarmapAiClient::class.java) }
        }
    }

    @Test
    fun `스프링 프로퍼티로는 켤 수 없다`() {
        withEnv(null)
        runner.withPropertyValues("app.ai.api-key=from-property", "ANTHROPIC_API_KEY=from-property")
            .run { assertThat(it).doesNotHaveBean(StarmapAiClient::class.java) }
    }

    @Test
    fun `환경변수가 있으면 Anthropic 클라이언트를 만든다`() {
        withEnv("test-key-not-real")
        runner.run {
            assertThat(it).hasSingleBean(StarmapAiClient::class.java)
            assertThat(it.getBean(StarmapAiClient::class.java)).isInstanceOf(AnthropicStarmapAiClient::class.java)
        }
    }

    @Test
    fun `application properties 에 키 항목이 없다`() {
        val text = StarmapAiConfigTest::class.java.getResourceAsStream("/application.properties")!!.readAllBytes().toString(Charsets.UTF_8)
        assertThat(text).doesNotContain("app.ai.api-key")
        assertThat(text).contains("app.ai.model=claude-sonnet-5-5")
    }
}
