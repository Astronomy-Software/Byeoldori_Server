package com.project.byeoldori.forecast.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * 기상청 응답 지연(502·504·응답 시간 초과)으로 다시 보내는 요청의 수집 주기당 한도(KmaRetryBudget).
 * 한도 = max([minRetries], 그 주기 첫 요청 수 × [ratio]), 기상청 혼잡 모드일 때는 [ratio] 대신 [busyRatio].
 */
@Component
@ConfigurationProperties(prefix = "forecast.retry-budget")
data class KmaRetryBudgetProperties(
    var ratio: Double = 0.2,
    var busyRatio: Double = 0.1,
    var minRetries: Int = 5,
)
