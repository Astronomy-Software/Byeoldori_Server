package com.project.byeoldori.ai.client

import com.anthropic.client.AnthropicClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicException
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.RateLimitException
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaMessage
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import com.project.byeoldori.ai.config.StarmapAiProperties

/**
 * Claude API(Messages, 비스트리밍)로 별지도 질문을 보낸다.
 *
 * - 응답 형식은 구조화 출력(output_config.format, JSON 스키마)으로 고정한다. 이 모델은 tool_choice 강제를 받지 않는다.
 * - 시스템 프롬프트(고정)에 cache_control 을 걸고, 바뀌는 현재 시각은 그 뒤 블록에 둔다.
 * - temperature/top_p 는 보내지 않는다. effort 는 low(짧은 대화형 답변).
 * - 안전 분류기가 거절하면 서버 측 대체 모델(fallbacks: "default", beta server-side-fallback-2026-07-01)이 한 번 더 시도한다.
 *   그래도 거절이면 stop_reason=refusal 로 온다.
 * - SDK 예외는 종류만 [StarmapAiCallException] 으로 바꿔 던진다(외부 오류 원문은 로그·응답에 남기지 않는다).
 */
class AnthropicStarmapAiClient(
    private val client: AnthropicClient,
    private val props: StarmapAiProperties,
) : StarmapAiClient, AutoCloseable {

    override fun ask(request: StarmapAiRequest): StarmapAiResult {
        val message = try {
            client.beta().messages().create(buildParams(request, props))
        } catch (e: RateLimitException) {
            throw StarmapAiCallException("rate_limited")
        } catch (e: AnthropicServiceException) {
            throw StarmapAiCallException("status_${e.statusCode()}")
        } catch (e: AnthropicIoException) {
            throw StarmapAiCallException("connection")
        } catch (e: AnthropicException) {
            throw StarmapAiCallException("sdk_${e.javaClass.simpleName}")
        }
        return toResult(message)
    }

    override fun close() = client.close()

    companion object {
        const val FALLBACK_BETA = "server-side-fallback-2026-07-01"

        fun buildParams(request: StarmapAiRequest, props: StarmapAiProperties): MessageCreateParams {
            val builder = MessageCreateParams.builder()
                .model(props.model)
                .maxTokens(props.maxTokens)
                .systemOfBetaTextBlockParams(
                    listOf(
                        BetaTextBlockParam.builder()
                            .text(StarmapAiPrompt.SYSTEM)
                            .cacheControl(BetaCacheControlEphemeral.builder().build())
                            .build(),
                        BetaTextBlockParam.builder()
                            .text(StarmapAiPrompt.contextBlock(request.now))
                            .build(),
                    )
                )
                .outputConfig(
                    BetaOutputConfig.builder()
                        .effort(BetaOutputConfig.Effort.LOW)
                        .format(
                            BetaJsonOutputFormat.builder()
                                .schema(
                                    BetaJsonOutputFormat.Schema.builder()
                                        .putAllAdditionalProperties(StarmapAiPrompt.RESPONSE_SCHEMA.mapValues { JsonValue.from(it.value) })
                                        .build()
                                )
                                .build()
                        )
                        .build()
                )
                .addBeta(FALLBACK_BETA)
                .fallbacksDefault()

            request.history.forEach { turn ->
                when (turn.role) {
                    StarmapAiTurn.Role.USER -> builder.addUserMessage(turn.text)
                    StarmapAiTurn.Role.ASSISTANT -> builder.addAssistantMessage(turn.text)
                }
            }
            builder.addUserMessage(request.message)
            return builder.build()
        }

        fun toResult(message: BetaMessage): StarmapAiResult {
            val u = message.usage()
            val usage = StarmapAiUsage(
                inputTokens = u.inputTokens(),
                outputTokens = u.outputTokens(),
                cacheReadTokens = u.cacheReadInputTokens().orElse(0L),
                cacheWriteTokens = u.cacheCreationInputTokens().orElse(0L),
                servedBy = message.model().asString(),
            )
            val stop = message.stopReason().orElse(null)
            return when (stop) {
                BetaStopReason.REFUSAL -> StarmapAiResult.Refused(usage)
                BetaStopReason.END_TURN, BetaStopReason.STOP_SEQUENCE -> {
                    // 블록은 종류로 읽는다(생각 블록·대체 모델 전환 블록이 앞에 올 수 있다)
                    val text = message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("")
                    StarmapAiResult.Completed(text, usage)
                }
                else -> StarmapAiResult.Truncated(stop?.asString() ?: "none", usage)
            }
        }
    }
}
