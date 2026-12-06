package com.project.byeoldori.ai.dto

import com.fasterxml.jackson.annotation.JsonInclude

/**
 * POST /ai/starmap/chat 요청. 검증(길이·역할·null 항목)은 StarmapAiService 가 설정값으로 한다.
 * 본문 크기(16KB)는 컨트롤러가 JSON 으로 읽기 전에 막는다.
 */
data class StarmapChatRequest(
    val message: String? = null,
    // JSON 의 [null] 이 그대로 들어올 수 있으므로 항목도 nullable 로 받아 400 으로 거른다
    val history: List<StarmapChatTurn?>? = null,
)

data class StarmapChatTurn(
    /** "user" 또는 "assistant" */
    val role: String? = null,
    val text: String? = null,
)

data class StarmapChatResponse(
    val answer: String,
    val steps: List<StarmapStep>,
    /** 이 질문을 쓴 뒤 오늘 남은 질문 수(사용자 한도 기준) */
    val remainingToday: Int = 0,
)

data class StarmapStatusResponse(
    val enabled: Boolean,
    /** 오늘 남은 질문 수. 기능이 꺼졌거나 확인하지 못하면 null */
    val remainingToday: Int?,
)

/**
 * 웹 교육 엔진(EduStep)이 그대로 실행하는 별지도 동작. 쓰는 필드만 채우고 나머지는 JSON 에서 뺀다.
 * camera-move{target,duration} · highlight-stars{stars,color} · draw-line{from,to,lineColor}
 * · toggle-constellation{constellationLines,constellationLabels,constellationImages} · set-time{time} · clear-overlays{}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class StarmapStep(
    val type: String,
    val target: String? = null,
    val duration: Double? = null,
    val stars: List<String>? = null,
    val color: List<Double>? = null,
    val from: String? = null,
    val to: String? = null,
    val lineColor: List<Double>? = null,
    val time: String? = null,
    val constellationLines: Boolean? = null,
    val constellationLabels: Boolean? = null,
    val constellationImages: Boolean? = null,
)
