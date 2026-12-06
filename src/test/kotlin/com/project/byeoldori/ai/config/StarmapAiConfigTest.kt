package com.project.byeoldori.ai.config

import com.project.byeoldori.ai.client.AnthropicStarmapAiClient
import com.project.byeoldori.ai.client.StarmapAiClient
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner

/** 키(app.ai.api-key = ANTHROPIC_API_KEY)가 있을 때만 Claude 클라이언트를 만든다. 만들 때 네트워크는 쓰지 않는다. */
class StarmapAiConfigTest {

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(StarmapAiConfig::class.java, StarmapAiProperties::class.java)

    @Test
    fun `키가 없거나 비어 있으면 클라이언트를 만들지 않는다`() {
        runner.run { assertThat(it).doesNotHaveBean(StarmapAiClient::class.java) }
        runner.withPropertyValues("app.ai.api-key=").run { assertThat(it).doesNotHaveBean(StarmapAiClient::class.java) }
        runner.withPropertyValues("app.ai.api-key=   ").run { assertThat(it).doesNotHaveBean(StarmapAiClient::class.java) }
    }

    @Test
    fun `키가 있으면 Anthropic 클라이언트를 만든다`() {
        runner.withPropertyValues("app.ai.api-key=test-key-not-real").run {
            assertThat(it).hasSingleBean(StarmapAiClient::class.java)
            assertThat(it.getBean(StarmapAiClient::class.java)).isInstanceOf(AnthropicStarmapAiClient::class.java)
        }
    }

    @Test
    fun `application properties 는 키를 환경변수 ANTHROPIC_API_KEY 에서만 읽고 기본값은 빈 값`() {
        val props = java.util.Properties().apply {
            StarmapAiConfigTest::class.java.getResourceAsStream("/application.properties")!!.reader(Charsets.UTF_8).use { load(it) }
        }
        assertThat(props.getProperty(StarmapAiConfig.API_KEY_PROPERTY)).isEqualTo("\${ANTHROPIC_API_KEY:}")
        assertThat(props.getProperty("app.ai.model")).isEqualTo("claude-sonnet-5-5")
    }
}
