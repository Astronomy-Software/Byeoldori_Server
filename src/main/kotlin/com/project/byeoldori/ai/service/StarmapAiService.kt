package com.project.byeoldori.ai.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.ai.client.StarmapAiCallException
import com.project.byeoldori.ai.client.StarmapAiClient
import com.project.byeoldori.ai.client.StarmapAiRequest
import com.project.byeoldori.ai.client.StarmapAiResult
import com.project.byeoldori.ai.client.StarmapAiTurn
import com.project.byeoldori.ai.client.StarmapAiUsage
import com.project.byeoldori.ai.config.StarmapAiProperties
import com.project.byeoldori.ai.dto.StarmapChatRequest
import com.project.byeoldori.ai.dto.StarmapChatResponse
import com.project.byeoldori.ai.dto.StarmapStatusResponse
import com.project.byeoldori.common.exception.AiUnavailableException
import com.project.byeoldori.common.exception.InvalidInputException
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.ZonedDateTime

/**
 * 별지도 AI 도우미. 입력 검증 → 기능 켜짐 확인 → 하루 한도 차감 → Claude 호출 → 응답(JSON) 검증 순서로 처리한다.
 *
 * 로그에는 질문·답변 원문과 API 키를 남기지 않는다. 사용자 id, 입력 길이, 토큰 사용량, 걸린 시간, 결과만 남긴다.
 */
@Service
class StarmapAiService(
    private val client: StarmapAiClient?,
    private val quota: StarmapAiQuota,
    private val props: StarmapAiProperties,
    private val objectMapper: ObjectMapper,
    private val clock: Clock = Clock.system(StarmapAiQuota.KST),
) {
    private val log = LoggerFactory.getLogger(StarmapAiService::class.java)

    val enabled: Boolean get() = client != null

    fun status(userId: Long): StarmapStatusResponse =
        if (!enabled) StarmapStatusResponse(enabled = false, remainingToday = null)
        else StarmapStatusResponse(enabled = true, remainingToday = quota.remaining(userId))

    fun chat(userId: Long, request: StarmapChatRequest): StarmapChatResponse {
        val (message, history) = normalize(request)
        val ai = client ?: throw AiUnavailableException("AI 도우미가 아직 준비되지 않았습니다.")
        val remaining = quota.consume(userId)

        val started = System.nanoTime()
        val result = try {
            ai.ask(StarmapAiRequest(message, history, ZonedDateTime.now(clock.withZone(StarmapAiQuota.KST))))
        } catch (e: StarmapAiCallException) {
            logOutcome(userId, message, history, "error:${e.reason}", null, started)
            throw AiUnavailableException()
        } catch (e: Exception) {
            logOutcome(userId, message, history, "error:${e.javaClass.simpleName}", null, started)
            throw AiUnavailableException()
        }

        return when (result) {
            is StarmapAiResult.Refused -> {
                logOutcome(userId, message, history, "refused", result.usage, started)
                StarmapChatResponse(REFUSAL_ANSWER, emptyList(), remaining)
            }
            is StarmapAiResult.Truncated -> {
                logOutcome(userId, message, history, "truncated:${result.stopReason}", result.usage, started)
                throw AiUnavailableException()
            }
            is StarmapAiResult.Completed -> {
                val response = parse(result.json)
                if (response == null) {
                    logOutcome(userId, message, history, "invalid_json", result.usage, started)
                    throw AiUnavailableException()
                }
                logOutcome(userId, message, history, "ok steps=${response.steps.size}", result.usage, started)
                response.copy(remainingToday = remaining)
            }
        }
    }

    /** 질문과 이전 대화를 검증·정리한다. 형식이 틀리면 400, 길이 상한을 넘는 이전 대화는 잘라서 쓴다. */
    internal fun normalize(request: StarmapChatRequest): Pair<String, List<StarmapAiTurn>> {
        val message = clean(request.message ?: "")
        if (message.isEmpty()) throw InvalidInputException("질문을 입력해주세요.")
        if (message.length > props.maxInputChars) {
            throw InvalidInputException("질문은 ${props.maxInputChars}자 이내로 입력해주세요.")
        }

        val raw = request.history.orEmpty()
        if (raw.size > HISTORY_HARD_CAP) throw InvalidInputException("이전 대화가 너무 깁니다.")
        val turns = raw.mapNotNull { turn ->
            val role = when (turn.role?.trim()?.lowercase()) {
                "user" -> StarmapAiTurn.Role.USER
                "assistant" -> StarmapAiTurn.Role.ASSISTANT
                else -> throw InvalidInputException("대화 기록 형식이 올바르지 않습니다.")
            }
            val text = clean(turn.text ?: throw InvalidInputException("대화 기록 형식이 올바르지 않습니다."))
            if (text.isEmpty()) null else StarmapAiTurn(role, text.take(props.maxHistoryChars))
        }.takeLast(props.maxHistoryTurns.coerceAtLeast(0))

        // 대화는 user 로 시작하고, 새 질문 바로 앞은 assistant 여야 한다(답을 못 받은 직전 질문은 버린다).
        // 같은 역할이 이어지면 하나로 합친다.
        val trimmed = turns.dropWhile { it.role == StarmapAiTurn.Role.ASSISTANT }
            .dropLastWhile { it.role == StarmapAiTurn.Role.USER }
        val merged = mutableListOf<StarmapAiTurn>()
        for (turn in trimmed) {
            val last = merged.lastOrNull()
            if (last != null && last.role == turn.role) {
                merged[merged.lastIndex] = last.copy(text = (last.text + "\n" + turn.text).take(props.maxHistoryChars))
            } else {
                merged += turn
            }
        }
        return message to merged
    }

    /** 모델 응답 JSON → 응답. 형식이 틀리거나 답변이 비면 null. */
    internal fun parse(json: String): StarmapChatResponse? {
        val root = try {
            objectMapper.readTree(json)
        } catch (e: Exception) {
            return null
        }
        if (root == null || !root.isObject) return null
        val answer = root.get("answer")?.takeIf { it.isTextual }?.asText()
            ?.let { clean(it).take(MAX_ANSWER_CHARS) }
            ?.takeIf { it.isNotEmpty() } ?: return null
        return StarmapChatResponse(answer, StarmapStepSanitizer.sanitize(root.get("steps"), props.maxSteps))
    }

    // 줄바꿈·탭을 뺀 제어 문자를 지우고 앞뒤 공백을 정리한다
    private fun clean(text: String): String =
        text.filter { it == '\n' || it == '\t' || !Character.isISOControl(it) }.trim()

    private fun logOutcome(
        userId: Long, message: String, history: List<StarmapAiTurn>, outcome: String, usage: StarmapAiUsage?, startedNanos: Long,
    ) {
        val ms = (System.nanoTime() - startedNanos) / 1_000_000
        log.info(
            "starmap-ai userId={} inputChars={} historyTurns={} outcome={} inTokens={} outTokens={} cacheRead={} cacheWrite={} model={} durationMs={}",
            userId, message.length, history.size, outcome,
            usage?.inputTokens, usage?.outputTokens, usage?.cacheReadTokens, usage?.cacheWriteTokens, usage?.servedBy, ms,
        )
    }

    companion object {
        const val HISTORY_HARD_CAP = 50
        const val MAX_ANSWER_CHARS = 1500
        const val REFUSAL_ANSWER = "그 질문에는 답하기 어려워요. 별자리, 행성, 달처럼 밤하늘에 관한 질문을 해 주세요."
    }
}
