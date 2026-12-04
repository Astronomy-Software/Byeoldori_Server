package com.project.byeoldori.forecast.api

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClientResponseException
import java.time.Clock
import java.time.Duration
import java.util.ArrayDeque

/**
 * 기상청이 혼잡한지(최근 응답 중 504·503·응답 시간 초과 비율) 보고, 혼잡하면 우리 요청을 덜 몰리게 한다.
 * 기상청 지연이 이틀째 이어지는 동안(하루 504 2,700건) 단기 수집은 한 번에 최대 55건, 실패마다 2초 뒤 두 번씩 다시 보냈다.
 * 혼잡할 때만: 동시에 처리하는 시각 수를 줄이고, 다시 보내는 간격을 늘린다(횟수는 그대로 — 다시 보내면 대부분 성공한다).
 * 판단: 최근 [window] 안의 응답이 [minSamples] 건 이상이고, 그중 혼잡 신호 비율이 [busyRatio] 이상이면 들어간다.
 * 나올 때는 기준을 낮춘다([exitRatio] 미만, 또는 [window] 동안 응답이 없을 때). 같은 기준을 쓰면 30% 근처에서
 * 몇 초 만에 들어갔다 나오기를 되풀이했다(2026-12-03 17:23 진입 → 2초 뒤 해제).
 */
@Component
class KmaLoadGovernor(
    private val clock: Clock = Clock.systemUTC(),
    private val window: Duration = Duration.ofMinutes(5),
    private val minSamples: Int = 20,
    private val busyRatio: Double = 0.3,
    private val exitRatio: Double = 0.15,
) {
    private val samples = ArrayDeque<Pair<Long, Boolean>>()   // (시각 ms, 혼잡 신호였는지)
    private val log = LoggerFactory.getLogger(KmaLoadGovernor::class.java)
    // 혼잡 상태가 바뀔 때만 로그를 남긴다(요청마다 찍지 않음). 진입 시각을 기억해 해제 때 머문 시간을 적는다.
    private var busyState = false
    private var busySince = 0L

    fun onSuccess() = record(false)

    /** 기상청 응답 실패 하나. 혼잡 신호(504·502·503·응답 시간 초과)만 센다. 연결 단계 실패는 [KmaReachability] 가 맡는다. */
    fun onFailure(error: Throwable) {
        if (isBusySignal(error)) record(true)
    }

    @get:Synchronized
    val isBusy: Boolean
        get() = evaluate(clock.millis())

    /** 최근 [window] 응답 중 혼잡 신호 비율. 응답이 [minSamples] 건보다 적으면 판단하지 않는다(null). */
    @Synchronized
    fun recentBadRatio(): Double? {
        val now = clock.millis()
        evaluate(now)
        val total = samples.size
        if (total < minSamples) return null
        return samples.count { it.second }.toDouble() / total
    }

    /** 동시에 처리할 수. 혼잡하면 절반(최소 1). */
    fun concurrency(base: Int): Int = if (isBusy) maxOf(1, base / 2) else base

    /** 다시 보내기 전 기다릴 시간. 혼잡하면 [busyDelay]. */
    fun retryDelay(normal: Duration, busyDelay: Duration = BUSY_RETRY_DELAY): Duration = if (isBusy) busyDelay else normal

    @Synchronized
    private fun record(busy: Boolean) {
        val now = clock.millis()
        samples.addLast(now to busy)
        while (samples.size > MAX_SAMPLES) samples.removeFirst()
        evaluate(now)
    }

    // 지금 혼잡한지 계산하고, 상태가 바뀌었으면 한 줄 남긴다(호출부가 동기화한다)
    private fun evaluate(now: Long): Boolean {
        prune(now)
        val total = samples.size
        val bad = samples.count { it.second }
        val ratio = if (total == 0) 0.0 else bad.toDouble() / total
        val busy = if (busyState) {
            // 혼잡 중: 응답이 없어졌거나(5분 동안 조용), 충분한 응답에서 비율이 나오는 기준 아래로 내려가야 나온다
            !(total == 0 || (total >= minSamples && ratio < exitRatio))
        } else {
            total >= minSamples && ratio >= busyRatio
        }
        if (busy != busyState) {
            if (busy) {
                busySince = now
                log.warn("기상청 혼잡 모드 진입: 최근 {}분 응답 {}건 중 혼잡 신호 {}건({}%) — 재요청 간격을 늘리고 동시 처리 수를 줄인다",
                    window.toMinutes(), total, bad, bad * 100 / total)
            } else {
                val stayed = (now - busySince) / 1000
                log.info("기상청 혼잡 모드 해제: 머문 시간 {}초, 최근 {}분 응답 {}건 중 혼잡 신호 {}건", stayed, window.toMinutes(), total, bad)
            }
            busyState = busy
        }
        return busy
    }

    private fun prune(now: Long) {
        val from = now - window.toMillis()
        while (samples.isNotEmpty() && samples.first().first < from) samples.removeFirst()
    }

    companion object {
        val BUSY_RETRY_DELAY: Duration = Duration.ofSeconds(8)
        private const val MAX_SAMPLES = 2000

        fun isBusySignal(error: Throwable?): Boolean =
            KmaFailures.isGatewayBusy(error) ||
                (error is WebClientResponseException && error.statusCode.value() == 503)
    }
}
