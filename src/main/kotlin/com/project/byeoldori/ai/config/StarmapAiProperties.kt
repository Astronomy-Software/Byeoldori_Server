package com.project.byeoldori.ai.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * 별지도 AI 도우미 설정(app.ai.*).
 * API 키는 여기 두지 않는다. 키는 [StarmapAiConfig] 가 app.ai.api-key(= 환경변수 ANTHROPIC_API_KEY)에서
 * 직접 읽어 클라이언트를 만들 때만 쓴다. 이 객체가 로그나 actuator 에 찍혀도 키가 새지 않게 하려는 것이다.
 */
@Component
@ConfigurationProperties(prefix = "app.ai")
class StarmapAiProperties(
    var model: String = "claude-sonnet-5-5",
    /** 사용자 한 명이 하루(KST)에 보낼 수 있는 질문 수 */
    var userDailyLimit: Int = 30,
    /** 서비스 전체가 하루(KST)에 보낼 수 있는 질문 수. 비용 상한 역할 */
    var globalDailyLimit: Int = 500,
    /** 질문 최대 글자 수 */
    var maxInputChars: Int = 500,
    /** 함께 보내는 이전 대화 최대 개수(최근 것부터) */
    var maxHistoryTurns: Int = 6,
    /** 이전 대화 한 개의 최대 글자 수(넘으면 잘라서 보낸다) */
    var maxHistoryChars: Int = 1000,
    /** 응답에 담을 별지도 동작 최대 개수 */
    var maxSteps: Int = 12,
    /** Claude 응답 최대 토큰(생각 토큰 포함) */
    var maxTokens: Long = 1500,
    /** Claude 호출 한 번의 시간 제한(초) */
    var timeoutSeconds: Long = 30,
)
