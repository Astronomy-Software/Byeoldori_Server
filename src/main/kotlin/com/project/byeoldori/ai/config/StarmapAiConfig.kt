package com.project.byeoldori.ai.config

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.Timeout
import com.project.byeoldori.ai.client.AnthropicStarmapAiClient
import com.project.byeoldori.ai.client.StarmapAiClient
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.Configuration
import org.springframework.core.type.AnnotatedTypeMetadata
import java.time.Duration

/**
 * 환경변수 ANTHROPIC_API_KEY 가 있을 때만 Claude 클라이언트를 만든다. 스프링 프로퍼티(명령줄·프로필 등)로는 켤 수 없다.
 * 키가 비어 있으면 StarmapAiClient 빈이 없고, 서비스는 기능이 꺼진 것으로 본다(503).
 * (로컬 .env 는 ByeoldoriApplication 이 시스템 프로퍼티로 올리므로 여기서는 읽히지 않는다. 로컬에서 켜려면 환경변수로 준다.)
 */
@Configuration
class StarmapAiConfig {

    @Bean
    @Conditional(ApiKeyPresent::class)
    fun starmapAiClient(props: StarmapAiProperties): StarmapAiClient = createClient(apiKey()!!, props)

    class ApiKeyPresent : Condition {
        override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean = apiKey() != null
    }

    companion object {
        const val API_KEY_ENV = "ANTHROPIC_API_KEY"

        /** 테스트에서만 바꾼다. 운영은 늘 System.getenv. */
        @Volatile
        internal var envReader: (String) -> String? = { System.getenv(it) }

        fun apiKey(): String? = envReader(API_KEY_ENV)?.trim()?.takeIf { it.isNotEmpty() }

        /**
         * 재시도 없이(maxRetries=0) 한 번만 보내고, 연결부터 응답까지 전체 시간 상한(request timeout)을 둔다.
         * 한 질문이 여러 번 과금되지 않게 하고, 사용자가 기다리는 시간을 묶는다.
         */
        fun createClient(apiKey: String, props: StarmapAiProperties, baseUrl: String? = null): AnthropicStarmapAiClient {
            val deadline = Duration.ofSeconds(props.timeoutSeconds)
            val builder = AnthropicOkHttpClient.builder()
                .apiKey(apiKey)
                .maxRetries(0)
                .timeout(
                    Timeout.builder()
                        .connect(deadline.coerceAtMost(Duration.ofSeconds(5)))
                        .read(deadline)
                        .write(deadline)
                        .request(deadline)
                        .build()
                )
            baseUrl?.let { builder.baseUrl(it) }
            return AnthropicStarmapAiClient(builder.build(), props)
        }
    }
}
