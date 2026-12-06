package com.project.byeoldori.ai.config

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.project.byeoldori.ai.client.AnthropicStarmapAiClient
import com.project.byeoldori.ai.client.StarmapAiClient
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.type.AnnotatedTypeMetadata
import java.time.Duration

/**
 * API 키(app.ai.api-key = 환경변수 ANTHROPIC_API_KEY)가 있을 때만 Claude 클라이언트를 만든다.
 * 키가 비어 있으면 StarmapAiClient 빈이 없고, 서비스는 기능이 꺼진 것으로 본다(503).
 */
@Configuration
class StarmapAiConfig {

    @Bean
    @Conditional(ApiKeyPresent::class)
    fun starmapAiClient(env: Environment, props: StarmapAiProperties): StarmapAiClient {
        val anthropic = AnthropicOkHttpClient.builder()
            .apiKey(apiKey(env)!!)
            .timeout(Duration.ofSeconds(props.timeoutSeconds))
            // 429·5xx·연결 오류는 SDK 가 한 번만 다시 보낸다(사용자가 기다리는 요청이라 길게 끌지 않는다)
            .maxRetries(1)
            .build()
        return AnthropicStarmapAiClient(anthropic, props)
    }

    class ApiKeyPresent : Condition {
        override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
            apiKey(context.environment) != null
    }

    companion object {
        const val API_KEY_PROPERTY = "app.ai.api-key"

        fun apiKey(env: Environment): String? = env.getProperty(API_KEY_PROPERTY)?.trim()?.takeIf { it.isNotEmpty() }
    }
}
