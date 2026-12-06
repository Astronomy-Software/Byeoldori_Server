package com.project.byeoldori.forecast.api

import com.project.byeoldori.forecast.config.KmaRetryBudgetProperties
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono

/**
 * 한 수집 주기(실황·초단기·단기 정규 주기 한 번, 단기 보충 한 번) 안에서 응답 지연(502·504·응답 시간 초과)으로
 * 다시 보내는 요청의 총량 한도. 2026-12-05~06 기상청 지연이 심해지자 다시 보낸 요청이 하루 10.6k 로 첫 요청(13~14k)에
 * 맞먹어 실제 요청이 1.8배가 됐고, 이것이 기상청 부하를 더 키우는 것으로 의심됐다(ops/review/kma-trend-20261207.md).
 *
 * 한도 = max([minRetries], 지금까지 실제로 보낸 첫 요청 수 × [ratio]), 기상청 혼잡 모드면 [busyRatio]. 넘지 않는 상한이다
 * (회로 차단 등으로 주기가 일찍 끝나 첫 요청이 예정보다 적으면 한도도 그만큼 작다). [planned] 는 로그에만 적는다.
 * 한도를 넘으면 다시 보내지 않고 그 요청을 실패로 둔다 → 그 시각·요소는 기존처럼 건너뛰고 직전 값을 유지한다.
 * 실패가 드문 주기는 한도에 닿지 않으므로 동작이 그대로다.
 */
class KmaRetryBudget(
    val tag: String,
    private val ratio: Double,
    private val busyRatio: Double,
    private val minRetries: Int,
    private val planned: Int = 0,
    private val isBusy: () -> Boolean = { false },
) {
    private val log = LoggerFactory.getLogger(KmaRetryBudget::class.java)
    private var firstCalls = 0
    private var retries = 0
    private var denied = 0
    private var basis: String? = null   // 처음 거절했을 때의 한도 계산 근거
    private var reported = false

    /** 요청 하나를 처음 보낼 때(다시 보내는 것은 세지 않는다). */
    @Synchronized
    fun onFirstCall() {
        firstCalls++
    }

    /** 응답 지연으로 실패한 요청을 지금 다시 보내도 되는지. 되면 한 건을 쓴다(다시 보내기 바로 직전에 부른다). */
    fun tryRetry(): Boolean {
        val busy = isBusy()
        synchronized(this) {
            val limit = limit(busy)
            if (retries < limit) {
                retries++
                return true
            }
            denied++
            if (basis == null) {
                val pct = ((if (busy) busyRatio else ratio) * 100).toInt()
                basis = "한도 ${limit}건 = max(최소 ${minRetries}건, 그때까지 첫 요청 ${firstCalls}건 x $pct%${if (busy) ", 혼잡 모드" else ""})"
            }
            return false
        }
    }

    @Synchronized
    fun limit(busy: Boolean): Int =
        // 0.29 x 100 = 28.999… 처럼 소수 오차로 한 건 모자라지 않게 아주 작은 값을 더해 내린다
        maxOf(minRetries, (firstCalls * (if (busy) busyRatio else ratio) + 1e-9).toInt())

    /** 주기가 끝날 때 부른다. 한도 때문에 다시 보내지 않은 요청이 있었으면 그 주기에 한 줄만 남긴다. */
    fun finish() {
        val line = synchronized(this) {
            if (denied == 0 || reported) return
            reported = true
            val plannedNote = if (planned > 0) "(예정 ${planned}건)" else ""
            "[$tag] 재시도 예산 소진: $basis 에서 거절 — 주기 합계 첫 요청 ${firstCalls}건$plannedNote, 다시 보냄 ${retries}건, " +
                "다시 보내지 않고 실패 처리 ${denied}건(그 시각·요소는 직전 값 유지)"
        }
        log.info(line)
    }

    companion object {
        /** WeatherData 가 Reactor Context 에서 이 주기의 예산을 찾는 키. */
        val CONTEXT_KEY: Any = KmaRetryBudget::class.java
    }
}

/** 수집 주기마다 [KmaRetryBudget] 을 새로 만들어 그 주기의 기상청 요청에 붙인다. */
@Component
class KmaRetryBudgets(
    private val properties: KmaRetryBudgetProperties = KmaRetryBudgetProperties(),
    private val loadGovernor: KmaLoadGovernor = KmaLoadGovernor(),
) {
    fun newBudget(tag: String, planned: Int = 0) = KmaRetryBudget(
        tag, properties.ratio, properties.busyRatio, properties.minRetries, planned,
    ) { loadGovernor.isBusy }

    /**
     * [cycle] 안의 기상청 요청(WeatherData) 전체가 예산 하나를 나눠 쓰게 한다. 구독할 때마다 새 예산이다.
     * [planned] 는 이 주기에 처음 보낼 예정인 요청 수(로그에만 적는다, 모르면 0).
     */
    fun <T : Any> withBudget(tag: String, planned: Int, cycle: () -> Mono<T>): Mono<T> = Mono.defer {
        val budget = newBudget(tag, planned)
        Mono.defer(cycle)
            .contextWrite { it.put(KmaRetryBudget.CONTEXT_KEY, budget) }
            // 주기 결과를 아래로 넘기기 전에 남긴다(doFinally 는 넘긴 뒤라 순서가 섞인다). 한 번만 남기므로 둘 다 걸어도 된다
            .doOnTerminate { budget.finish() }
            .doOnCancel { budget.finish() }
    }
}
