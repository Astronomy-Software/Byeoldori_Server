package com.project.byeoldori.forecast.scheduler

import com.project.byeoldori.forecast.api.KmaUnreachableException
import com.project.byeoldori.forecast.config.RetryProperties
import com.project.byeoldori.forecast.service.LiveGridForecastService
import com.project.byeoldori.forecast.service.MidCombinedForecastService
import com.project.byeoldori.forecast.service.MidForecastService
import com.project.byeoldori.forecast.service.MidTempForecastService
import com.project.byeoldori.forecast.service.ShortGridForecastService
import com.project.byeoldori.forecast.service.UltraGridForecastService
import com.project.byeoldori.forecast.snapshot.SnapshotRestore
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.mockito.stubbing.Answer
import reactor.core.publisher.Mono
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 기동 시 Redis 스냅샷이 현재 발표면 기상청 재적재를 건너뛰고, 아니면 기존처럼 받는다(복원은 기동 스레드 밖에서).
 * 연결 실패 재시도는 간격을 지수적으로 늘리고, 새 주기가 시작되면 이전 주기의 재시도는 버린다.
 */
class GridForecastSchedulerTest {

    private val ultra = mock(UltraGridForecastService::class.java)
    private val short = mock(ShortGridForecastService::class.java)
    private val live = mock(LiveGridForecastService::class.java)
    private val mid = mock(MidCombinedForecastService::class.java)

    private fun scheduler(attempts: Int = 1) = GridForecastScheduler(
        ultra, short, live, RetryProperties(delay = 60, attempts = attempts),
        mock(MidForecastService::class.java), mock(MidTempForecastService::class.java), mid
    )

    private fun stubUpdates() {
        `when`(live.updateLiveData(anyString())).thenReturn(Mono.empty())
        `when`(ultra.updateAllUltraTMEFData(anyString(), anyList())).thenReturn(Mono.empty())
        `when`(short.updateAllShortTMEFData(anyString(), anyList())).thenReturn(Mono.empty())
    }

    @Test
    fun `스냅샷이 현재 발표(FRESH)면 기상청 적재를 건너뛴다`() {
        stubUpdates()
        `when`(live.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(ultra.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(short.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)

        scheduler().startupLoad().block()

        verify(live, never()).updateLiveData(anyString())
        verify(ultra, never()).updateAllUltraTMEFData(anyString(), anyList())
        verify(short, never()).updateAllShortTMEFData(anyString(), anyList())
    }

    @Test
    fun `스냅샷이 없거나(NONE) 낡았거나(STALE) 복원이 실패하면 기존처럼 기상청에서 받는다`() {
        stubUpdates()
        `when`(live.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.NONE)
        `when`(ultra.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.STALE)
        `when`(short.restoreSnapshot(anyString())).thenThrow(IllegalStateException("redis down"))

        scheduler().startupLoad().block()

        verify(live).updateLiveData(anyString())
        verify(ultra).updateAllUltraTMEFData(anyString(), anyList())
        verify(short).updateAllShortTMEFData(anyString(), anyList())
    }

    @Test
    fun `기동 이벤트 스레드는 스냅샷 복원(Redis)을 기다리지 않는다`() {
        stubUpdates()
        val release = CountDownLatch(1)
        val restoreAnswer = Answer<SnapshotRestore> { release.await(5, TimeUnit.SECONDS); SnapshotRestore.NONE }
        `when`(live.restoreSnapshot(anyString())).thenAnswer(restoreAnswer)
        `when`(ultra.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(short.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)

        val started = System.nanoTime()
        scheduler().initOnStartup()
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2))
        verify(live, never()).updateLiveData(anyString())

        // Redis 응답이 오면 이어서 복원·적재가 진행된다
        release.countDown()
        verify(live, timeout(5_000)).updateLiveData(anyString())
        verify(short, timeout(5_000)).restoreSnapshot(anyString())
        verify(short, never()).updateAllShortTMEFData(anyString(), anyList())
    }

    @Test
    fun `연결 실패는 재시도 간격을 지수적으로 늘리고, 그 밖의 실패는 고정 간격`() {
        val s = scheduler(attempts = 5)
        val unreachable = KmaUnreachableException("x")
        assertThat((1..4).map { s.retryDelayMillis(it, unreachable) }).containsExactly(60_000L, 120_000L, 240_000L, 480_000L)
        assertThat(s.retryDelayMillis(20, unreachable)).isEqualTo(30 * 60 * 1000L)
        assertThat(s.retryDelayMillis(3, IllegalStateException("parse"))).isEqualTo(60_000L)
    }

    @Test
    fun `새 주기가 시작되면 이전 주기의 재시도는 예약하지 않는다`() {
        val s = scheduler(attempts = 5)
        val old = s.nextGeneration("실황")
        s.nextGeneration("실황")  // 다음 cron 주기 시작

        assertThat(s.retry("실황", 1, old, { Mono.empty() }, KmaUnreachableException("x"))).isFalse()
    }

    @Test
    fun `최대 재시도 횟수를 넘으면 예약하지 않는다`() {
        val s = scheduler(attempts = 2)
        val gen = s.nextGeneration("단기예보")
        assertThat(s.retry("단기예보", 2, gen, { Mono.empty() }, null)).isFalse()
    }

    @Test
    fun `10분 주기 적재는 연속 3주기 실패부터 ERROR, 단기·중기는 한 번 실패도 ERROR`() {
        val s = scheduler()
        assertThat((1..4).map { s.isWorthError("실황", it) }).containsExactly(false, false, true, true)
        assertThat(s.isWorthError("초단기예보", 2)).isFalse()
        assertThat(s.isWorthError("단기예보", 1)).isTrue()
        assertThat(s.isWorthError("중기예보", 1)).isTrue()
    }

    @Test
    fun `적재 실패는 스케줄러가 처리해 Reactor onErrorDropped 로 새지 않는다`() {
        val dropped = mutableListOf<Throwable>()
        reactor.core.publisher.Hooks.onErrorDropped { dropped.add(it) }
        try {
            var calls = 0
            // 재시도 1회 한도라 타이머 없이 바로 끝난다
            scheduler(attempts = 1).fetchWithRetry("실황") { calls++; Mono.error(IllegalStateException("504 Gateway Timeout")) }

            assertThat(calls).isEqualTo(1)
            assertThat(dropped).isEmpty()
        } finally {
            reactor.core.publisher.Hooks.resetOnErrorDropped()
        }
    }

    private fun anyTime(): java.time.LocalDateTime =
        org.mockito.ArgumentMatchers.any(java.time.LocalDateTime::class.java) ?: java.time.LocalDateTime.MIN

    @Test
    fun `기동 때 24시간 안에 저장한 중기 예보가 없으면 바로 한 번 받는다`() {
        stubUpdates()
        `when`(live.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(ultra.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(short.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(mid.hasFreshData(anyTime())).thenReturn(false)

        scheduler().startupLoad().block()

        verify(mid).fetchAndSaveFromApi()
    }

    @Test
    fun `정기 중기 수집은 당일 발표분이 이미 있으면 기상청을 부르지 않고, 없으면 받는다`() {
        `when`(mid.hasIssue(anyString())).thenReturn(true)
        scheduler().collectMidCombinedScheduled()
        verify(mid, never()).fetchAndSaveFromApi()

        `when`(mid.hasIssue(anyString())).thenReturn(false)
        scheduler().collectMidCombinedScheduled()
        verify(mid).fetchAndSaveFromApi()
    }

    @Test
    fun `중기 수집은 06·18시 발표 30분 뒤와 1시간 뒤 보충, 정리는 그 뒤에 돈다`() {
        fun cron(name: String) = GridForecastScheduler::class.java.getMethod(name)
            .getAnnotation(org.springframework.scheduling.annotation.Scheduled::class.java).cron
        assertThat(cron("collectMidCombinedScheduled")).isEqualTo("0 40 6,7,18,19 * * *")
        // 수집(재시도 최대 5분)이 끝난 뒤에 정리
        assertThat(cron("deleteOldMidForecasts")).isEqualTo("0 50 6,18 * * *")
        assertThat(cron("deleteOldMidTempForecasts")).isEqualTo("0 51 6,18 * * *")
        assertThat(cron("deleteOldMidCombinedForecasts")).isEqualTo("0 55 6,18 * * *")
    }

    private fun cronOf(name: String) = org.springframework.scheduling.support.CronExpression.parse(
        GridForecastScheduler::class.java.getMethod(name)
            .getAnnotation(org.springframework.scheduling.annotation.Scheduled::class.java).cron
    )

    @Test
    fun `단기 보충은 정규 수집 1시간·2시간 뒤에만 돌고, 그때 기대하는 발표는 직전 정규 수집의 발표와 같다`() {
        val regular = cronOf("clockForShortForecast")
        val refill = cronOf("refillShortForecast")
        val dayStart = java.time.LocalDateTime.of(2026, 12, 5, 0, 0)
        val dayEnd = dayStart.plusDays(1)

        val refillTimes = generateSequence(refill.next(dayStart.minusSeconds(1))) { refill.next(it) }
            .takeWhile { it.isBefore(dayEnd) }.toList()
        assertThat(refillTimes).hasSize(16)                                   // 정규 8번 × 보충 2번
        refillTimes.forEach { t ->
            // 바로 앞의 정규 수집 시각(xx:15)
            val lastRegular = generateSequence(regular.next(t.minusHours(4))) { regular.next(it) }
                .takeWhile { it.isBefore(t) }.last()
            assertThat(Duration.between(lastRegular, t)).describedAs("$t")
                .isIn(Duration.ofMinutes(65), Duration.ofMinutes(125))
            assertThat(com.project.byeoldori.forecast.utils.forecasts.ForecastTimeUtil.getTMFCTimeForShort(t)).describedAs("$t")
                .isEqualTo(com.project.byeoldori.forecast.utils.forecasts.ForecastTimeUtil.getTMFCTimeForShort(lastRegular))
        }
        // 정규 수집 시각과 같은 시(02·05·…·23시)에는 보충하지 않는다
        assertThat(refillTimes.map { it.hour }).doesNotContainAnyElementsOf((2..23 step 3).toList())
    }

    @Test
    fun `단기 보충 스케줄은 지금 시각의 발표를 기대값으로 넘기고, 보충 오류는 onErrorDropped 로 새지 않는다`() {
        val dropped = mutableListOf<Throwable>()
        reactor.core.publisher.Hooks.onErrorDropped { dropped.add(it) }
        try {
            val passed = mutableListOf<String>()
            `when`(short.refillMissing(anyString(), anyTime(), org.mockito.ArgumentMatchers.anyDouble())).thenAnswer { inv ->
                passed += inv.getArgument<String>(0)
                Mono.error<Int>(IllegalStateException("504 Gateway Timeout"))
            }
            val before = com.project.byeoldori.forecast.utils.forecasts.ForecastTimeUtil.getTMFCTimeForShort(java.time.LocalDateTime.now())
            scheduler().refillShortForecast()
            val after = com.project.byeoldori.forecast.utils.forecasts.ForecastTimeUtil.getTMFCTimeForShort(java.time.LocalDateTime.now())

            assertThat(passed).hasSize(1)
            assertThat(passed.single()).isIn(before, after)
            assertThat(dropped).isEmpty()
        } finally {
            reactor.core.publisher.Hooks.resetOnErrorDropped()
        }
    }

    @Test
    fun `기동 때 중기 예보가 최신이면 기상청을 부르지 않는다`() {
        stubUpdates()
        `when`(live.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(ultra.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(short.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(mid.hasFreshData(anyTime())).thenReturn(true)

        scheduler().startupLoad().block()

        verify(mid, never()).fetchAndSaveFromApi()
    }
}
