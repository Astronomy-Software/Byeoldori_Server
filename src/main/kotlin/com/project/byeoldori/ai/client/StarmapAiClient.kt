package com.project.byeoldori.ai.client

import java.time.ZonedDateTime

/**
 * 별지도 AI 도우미가 언어 모델에 묻는 통로. 운영은 [AnthropicStarmapAiClient], 테스트는 가짜 구현을 쓴다.
 * 구현은 외부 오류 원문을 밖으로 내보내지 않고 [StarmapAiCallException] 으로 바꿔 던진다.
 */
interface StarmapAiClient {
    fun ask(request: StarmapAiRequest): StarmapAiResult
}

data class StarmapAiTurn(val role: Role, val text: String) {
    enum class Role { USER, ASSISTANT }
}

/** 검증·정리를 마친 요청. history 는 클라이언트가 보낸 참고용 기록이다(모델에는 user 메시지 안의 인용으로만 간다). */
data class StarmapAiRequest(
    val message: String,
    val history: List<StarmapAiTurn>,
    val now: ZonedDateTime,
)

data class StarmapAiUsage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    /** 응답한 모델 id */
    val servedBy: String? = null,
    /** API 의 stop_reason 원문(end_turn, refusal, max_tokens …) */
    val stopReason: String? = null,
)

sealed interface StarmapAiResult {
    val usage: StarmapAiUsage

    /** 정상 종료. json 은 {answer, steps} 형식이어야 하지만 검증은 호출한 쪽이 한다. */
    data class Completed(val json: String, override val usage: StarmapAiUsage) : StarmapAiResult

    /** 모델(또는 안전 분류기)이 답하기를 거절했다. */
    data class Refused(override val usage: StarmapAiUsage) : StarmapAiResult

    /** max_tokens 등으로 응답이 중간에 끊겼다. JSON 이 완성되지 않았을 수 있다. */
    data class Truncated(val stopReason: String, override val usage: StarmapAiUsage) : StarmapAiResult
}

/** 호출 실패. reason 은 로그용 짧은 분류(rate_limited, status_500, connection …)이고 외부 오류 원문은 담지 않는다. */
class StarmapAiCallException(val reason: String) : RuntimeException("starmap ai call failed: $reason")
