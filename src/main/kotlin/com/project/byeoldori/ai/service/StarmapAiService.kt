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
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * 별지도 AI 도우미. 입력 검증 → 기능 켜짐 확인 → 동시 호출 자리 확보 → 하루 한도 차감 → Claude 호출 → 응답(JSON) 검증.
 *
 * - 동시 호출은 [StarmapAiProperties.maxConcurrent] 개까지. 자리를 [StarmapAiProperties.acquireWaitMillis] 안에 못 얻으면
 *   한도를 쓰지 않고 503 으로 돌려보낸다(느린 외부 호출이 서블릿 스레드를 다 잡지 않게).
 * - 한도를 쓴 뒤 Claude 호출이 실패(시간 초과·5xx·연결·max_tokens·깨진 응답)하면 한도를 되돌린다. 거절·성공은 그대로 센다.
 * - 로그에는 질문·답변 원문과 API 키를 남기지 않는다. 사용자 id, 입력 길이, 토큰 사용량, 걸린 시간, 결과만 남긴다.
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
    private val slots = Semaphore(props.maxConcurrent.coerceAtLeast(1), true)

    val enabled: Boolean get() = client != null

    fun status(userId: Long): StarmapStatusResponse =
        if (!enabled) StarmapStatusResponse(enabled = false, remainingToday = null)
        else StarmapStatusResponse(enabled = true, remainingToday = quota.remaining(userId))

    fun chat(userId: Long, request: StarmapChatRequest): StarmapChatResponse {
        val (message, history) = normalize(request)
        val ai = client ?: throw AiUnavailableException("AI 도우미가 아직 준비되지 않았습니다.")

        val acquired = try {
            slots.tryAcquire(props.acquireWaitMillis, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) {
            log.warn("starmap-ai busy, rejected before quota - userId={}", userId)
            throw AiUnavailableException(BUSY_MESSAGE)
        }
        try {
            return callClaude(ai, userId, message, history)
        } finally {
            slots.release()
        }
    }

    private fun callClaude(ai: StarmapAiClient, userId: Long, message: String, history: List<StarmapAiTurn>): StarmapChatResponse {
        val remaining = quota.consume(userId)

        val started = System.nanoTime()
        fun fail(outcome: String, usage: StarmapAiUsage?): Nothing {
            quota.refund(userId)
            logOutcome(userId, message, history, "$outcome refunded", usage, started)
            throw AiUnavailableException()
        }

        val result = try {
            ai.ask(StarmapAiRequest(message, history, ZonedDateTime.now(clock.withZone(StarmapAiQuota.KST))))
        } catch (e: StarmapAiCallException) {
            fail("error:${e.reason}", null)
        } catch (e: Exception) {
            fail("error:${e.javaClass.simpleName}", null)
        }

        return when (result) {
            is StarmapAiResult.Refused -> {
                logOutcome(userId, message, history, "refused", result.usage, started)
                StarmapChatResponse(REFUSAL_ANSWER, emptyList(), remaining)
            }
            is StarmapAiResult.Truncated -> fail("truncated:${result.stopReason}", result.usage)
            is StarmapAiResult.Completed -> {
                val response = parse(result.json) ?: fail("invalid_json", result.usage)
                logOutcome(userId, message, history, "ok steps=${response.steps.size}", result.usage, started)
                response.copy(remainingToday = remaining)
            }
        }
    }

    /**
     * 질문과 이전 대화를 검증·정리한다. 형식이 틀리면(null 항목, 모르는 역할, 빠진 text) 400.
     * 이전 대화는 빈 것을 빼고 최근 [StarmapAiProperties.maxHistoryTurns] 개(메시지 수)만, 각각 글자 수 상한으로 잘라 쓴다.
     */
    internal fun normalize(request: StarmapChatRequest): Pair<String, List<StarmapAiTurn>> {
        val message = clean(request.message ?: "")
        if (message.isEmpty()) throw InvalidInputException("질문을 입력해주세요.")
        if (message.length > props.maxInputChars) {
            throw InvalidInputException("질문은 ${props.maxInputChars}자 이내로 입력해주세요.")
        }

        val raw = request.history.orEmpty()
        if (raw.size > HISTORY_HARD_CAP) throw InvalidInputException("이전 대화가 너무 깁니다.")
        val turns = raw.mapNotNull { turn ->
            if (turn == null) throw InvalidInputException(HISTORY_FORMAT_MESSAGE)
            val role = when (turn.role) {
                "user" -> StarmapAiTurn.Role.USER
                "assistant" -> StarmapAiTurn.Role.ASSISTANT
                else -> throw InvalidInputException(HISTORY_FORMAT_MESSAGE)
            }
            val text = clean(turn.text ?: throw InvalidInputException(HISTORY_FORMAT_MESSAGE))
            if (text.isEmpty()) null else StarmapAiTurn(role, text.take(props.maxHistoryChars))
        }.takeLast(props.maxHistoryTurns.coerceAtLeast(0))
        return message to turns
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
            "starmap-ai userId={} inputChars={} historyTurns={} outcome={} stop={} inTokens={} outTokens={} cacheRead={} cacheWrite={} model={} durationMs={}",
            userId, message.length, history.size, outcome, usage?.stopReason,
            usage?.inputTokens, usage?.outputTokens, usage?.cacheReadTokens, usage?.cacheWriteTokens, usage?.servedBy, ms,
        )
    }

    companion object {
        const val HISTORY_HARD_CAP = 50
        const val MAX_ANSWER_CHARS = 1500
        const val HISTORY_FORMAT_MESSAGE = "대화 기록 형식이 올바르지 않습니다."
        const val BUSY_MESSAGE = "지금 질문이 많아요. 잠시 후 다시 시도해 주세요."
        const val REFUSAL_ANSWER = "그 질문에는 답하기 어려워요. 별자리, 행성, 달처럼 밤하늘에 관한 질문을 해 주세요."
    }
}
