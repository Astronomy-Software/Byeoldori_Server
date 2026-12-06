package com.project.byeoldori.forecast.service

import com.project.byeoldori.forecast.api.KmaLoadGovernor
import com.project.byeoldori.forecast.api.KmaReachability
import com.project.byeoldori.forecast.api.WeatherData
import com.project.byeoldori.forecast.snapshot.ForecastSnapshotStore
import com.project.byeoldori.forecast.snapshot.ForecastSnapshotTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.web.reactive.function.client.WebClientResponseException
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 단기예보 보충 수집: 직전 정규 주기에 못 받은 시각만 같은 발표로 다시 받는다.
 */
class ShortRefillTest {

    private val full = (0 until 149 * 2).joinToString(",") { "3.0" }
    // 실패시킬 (발표, 시각) 목록. 비어 있으면 모두 성공
    private val failing = ConcurrentHashMap.newKeySet<String>()
    // 이 발표의 요청은 gate 가 열릴 때까지 기다린다(보충과 정규 주기가 겹치는 상황)
    @Volatile private var gatedTmfc: String? = null
    private val gate = Sinks.one<Boolean>()
    private val calls = ConcurrentHashMap<String, AtomicInteger>()   // "tmfc/tmef" → 요소 호출 수

    private val weatherData: WeatherData = mock(WeatherData::class.java).also {
        `when`(it.fetchShortForecast(anyString(), anyString(), anyString())).thenAnswer { inv ->
            val tmfc = inv.getArgument<String>(0)
            val tmef = inv.getArgument<String>(1)
            calls.computeIfAbsent("$tmfc/$tmef") { AtomicInteger() }.incrementAndGet()
            val body = Mono.fromCallable { if ("$tmfc/$tmef" in failing) "" else full }
            if (tmfc == gatedTmfc) gate.asMono().then(body) else body
        }
    }
    private fun store() = ForecastSnapshotStore(ForecastSnapshotTest.MemoryBlobStore())
    private fun service(governor: KmaLoadGovernor = KmaLoadGovernor()) =
        ShortGridForecastService(weatherData, store(), KmaReachability(), governor)
    private fun issues(s: ShortGridForecastService) = s.getAllShortTMEFDataForCell(0, 0).associate { it.tmef to it.tmfc }
    private val at0820 = LocalDateTime.of(2026, 12, 5, 8, 20)

    private val wanted = listOf("2026120509", "2026120510", "2026120511", "2026120512")

    @Test
    fun `못 받은 시각만 같은 발표로 다시 받고 그 발표시각을 붙인다`() {
        val s = service()
        s.updateAllShortTMEFData("2026120505", wanted).block()            // 05시 발표로 모두 받음
        failing += setOf("2026120508/2026120511", "2026120508/2026120512")
        s.updateAllShortTMEFData("2026120508", wanted).block()            // 08시 발표에서 11·12시를 못 받음
        assertThat(issues(s)["202612051100"]).isEqualTo("202612050500")
        calls.clear()
        failing.clear()

        val filled = s.refillMissing("2026120508", at0820).block()

        assertThat(filled).isEqualTo(2)
        assertThat(issues(s)).containsExactlyInAnyOrderEntriesOf(mapOf(
            "202612050900" to "202612050800",
            "202612051000" to "202612050800",
            "202612051100" to "202612050800",
            "202612051200" to "202612050800",
        ))
        // 못 받은 2개 시각만 요청(요소 11개씩)
        assertThat(calls.keys).containsExactlyInAnyOrder("2026120508/2026120511", "2026120508/2026120512")
        assertThat(calls.values.sumOf { it.get() }).isEqualTo(22)
        // 다 채웠으면 다음 보충은 기상청을 부르지 않는다
        calls.clear()
        assertThat(s.refillMissing("2026120508", at0820).block()).isEqualTo(0)
        assertThat(calls).isEmpty()
    }

    @Test
    fun `보충에서도 못 받은 시각은 다음 보충 대상으로 남고 이전 발표 값을 그대로 둔다`() {
        val s = service()
        s.updateAllShortTMEFData("2026120505", wanted).block()
        failing += setOf("2026120508/2026120511", "2026120508/2026120512")
        s.updateAllShortTMEFData("2026120508", wanted).block()
        failing.remove("2026120508/2026120511")                          // 보충에서 11시만 받음

        assertThat(s.refillMissing("2026120508", at0820).block()).isEqualTo(1)
        assertThat(issues(s)["202612051100"]).isEqualTo("202612050800")
        assertThat(issues(s)["202612051200"]).isEqualTo("202612050500")

        calls.clear()
        failing.clear()
        assertThat(s.refillMissing("2026120508", at0820.plusHours(1)).block()).isEqualTo(1)
        assertThat(calls.keys).containsExactly("2026120508/2026120512")
        assertThat(issues(s)["202612051200"]).isEqualTo("202612050800")
    }

    @Test
    fun `직전 주기 발표가 기대한 발표와 다르거나 이미 지난 시각뿐이면 기상청을 부르지 않는다`() {
        val s = service()
        s.updateAllShortTMEFData("2026120505", wanted).block()
        failing += "2026120508/2026120509"
        s.updateAllShortTMEFData("2026120508", wanted).block()
        calls.clear()

        assertThat(s.refillMissing("2026120511", at0820).block()).isEqualTo(0)                 // 새 발표를 기대하는 때
        assertThat(s.refillMissing("2026120508", at0820.plusHours(2)).block()).isEqualTo(0)    // 10:20 — 09시는 이미 지남
        assertThat(calls).isEmpty()
    }

    @Test
    fun `최근 기상청 실패 비율이 높으면 보충을 건너뛴다`() {
        val clock = Clock.fixed(Instant.parse("2026-12-04T23:20:00Z"), ZoneId.of("UTC"))
        val governor = KmaLoadGovernor(clock)
        val s = service(governor)
        s.updateAllShortTMEFData("2026120505", wanted).block()
        failing += "2026120508/2026120512"
        s.updateAllShortTMEFData("2026120508", wanted).block()
        // 성공 응답 기록을 덮을 만큼 504 를 넣어 실패 비율을 50% 넘게 만든다
        val e504 = WebClientResponseException.create(504, "Gateway Timeout", org.springframework.http.HttpHeaders.EMPTY, ByteArray(0), StandardCharsets.UTF_8)
        repeat(200) { governor.onFailure(e504) }
        assertThat(governor.recentBadRatio()).isGreaterThanOrEqualTo(ShortGridForecastService.REFILL_SKIP_RATIO)
        calls.clear()

        assertThat(s.refillMissing("2026120508", at0820).block()).isEqualTo(0)
        assertThat(calls).isEmpty()
    }

    @Test
    fun `정규 수집이 도는 중이면 직전 발표가 기대와 같아도 보충하지 않는다`() {
        val s = service()
        s.updateAllShortTMEFData("2026120505", wanted).block()
        failing += "2026120508/2026120512"
        s.updateAllShortTMEFData("2026120508", wanted).block()
        failing.clear()

        gatedTmfc = "2026120511"                                          // 11시 발표 정규 수집이 gate 에서 멈춘 채 도는 중
        val regular = s.updateAllShortTMEFData("2026120511", wanted).toFuture()
        calls.clear()

        assertThat(s.refillMissing("2026120508", at0820).block()).isEqualTo(0)
        assertThat(calls.keys.filter { it.startsWith("2026120508/") }).isEmpty()

        gate.tryEmitValue(true)
        regular.get(5, TimeUnit.SECONDS)
        // 정규 수집이 끝나면 직전 발표가 11시라 08시 발표 보충은 여전히 하지 않는다
        assertThat(s.refillMissing("2026120508", at0820).block()).isEqualTo(0)
        assertThat(calls.keys.filter { it.startsWith("2026120508/") }).isEmpty()
    }

    @Test
    fun `다른 보충이 도는 중이면 겹쳐서 보충하지 않는다`() {
        val s = service()
        s.updateAllShortTMEFData("2026120505", wanted).block()
        failing += "2026120508/2026120512"
        s.updateAllShortTMEFData("2026120508", wanted).block()
        failing.clear()

        gatedTmfc = "2026120508"
        val first = s.refillMissing("2026120508", at0820).toFuture()
        calls.clear()
        assertThat(s.refillMissing("2026120508", at0820).block()).isEqualTo(0)
        assertThat(calls).isEmpty()

        gate.tryEmitValue(true)
        assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(1)
    }

    @Test
    fun `지금 정시의 시각은 아직 지나지 않은 것으로 보고 보충한다`() {
        val s = service()
        s.updateAllShortTMEFData("2026120505", wanted).block()
        failing += setOf("2026120508/2026120509", "2026120508/2026120510")
        s.updateAllShortTMEFData("2026120508", wanted).block()
        failing.clear()
        calls.clear()

        // 09:20 — 09시는 지금 정시라 받고, 10시도 받는다
        assertThat(s.refillMissing("2026120508", at0820.plusHours(1)).block()).isEqualTo(2)
        assertThat(calls.keys).containsExactlyInAnyOrder("2026120508/2026120509", "2026120508/2026120510")
    }

    @Test
    fun `실패 비율이 정확히 50퍼센트면 건너뛰고 그보다 낮으면 보충한다`() {
        val clock = Clock.fixed(Instant.parse("2026-12-04T23:20:00Z"), ZoneId.of("UTC"))
        val e504 = WebClientResponseException.create(504, "Gateway Timeout", org.springframework.http.HttpHeaders.EMPTY, ByteArray(0), StandardCharsets.UTF_8)
        fun prepared(successes: Int, failures: Int): ShortGridForecastService {
            val governor = KmaLoadGovernor(clock)
            val s = service(governor)
            s.updateAllShortTMEFData("2026120505", wanted).block()
            failing += "2026120508/2026120512"
            s.updateAllShortTMEFData("2026120508", wanted).block()
            failing.clear()
            repeat(successes) { governor.onSuccess() }
            repeat(failures) { governor.onFailure(e504) }
            calls.clear()
            return s
        }

        assertThat(prepared(successes = 10, failures = 10).refillMissing("2026120508", at0820).block()).isEqualTo(0)
        assertThat(calls).isEmpty()

        // 50% 아래여도 혼잡 모드(30% 이상에서 진입)면 건너뛴다 — 아래 혼잡 모드 테스트. 혼잡 모드가 아니면 보충한다
        assertThat(prepared(successes = 15, failures = 5).refillMissing("2026120508", at0820).block()).isEqualTo(1)
        assertThat(calls.keys).containsExactly("2026120508/2026120512")
    }

    @Test
    fun `기상청 혼잡 모드 중에는 실패 비율이 50퍼센트 아래여도 보충을 건너뛰고, 건너뛴 횟수를 직전 주기 기록에 남긴다`() {
        val logger = org.slf4j.LoggerFactory.getLogger(ShortGridForecastService::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        val clock = MutableClock(Instant.parse("2026-12-04T23:20:00Z"))
        val e504 = WebClientResponseException.create(504, "Gateway Timeout", org.springframework.http.HttpHeaders.EMPTY, ByteArray(0), StandardCharsets.UTF_8)
        val governor = KmaLoadGovernor(clock)
        val s = service(governor)
        s.updateAllShortTMEFData("2026120505", wanted).block()
        failing += setOf("2026120508/2026120511", "2026120508/2026120512")
        s.updateAllShortTMEFData("2026120508", wanted).block()
        failing.clear()
        repeat(11) { governor.onSuccess() }
        repeat(9) { governor.onFailure(e504) }                           // 9/20 = 45% → 혼잡 모드 진입(보충 기준 50% 아래)
        assertThat(governor.isBusy).isTrue()
        calls.clear()

        logger.addAppender(appender)
        try {
            assertThat(s.refillMissing("2026120508", at0820).block()).isEqualTo(0)
            repeat(25) { governor.onSuccess() }                          // 9/45 = 20% → 아직 혼잡(15% 미만이어야 해제)
            assertThat(governor.isBusy).isTrue()
            assertThat(s.refillMissing("2026120508", at0820.plusHours(1)).block()).isEqualTo(0)
        } finally {
            logger.detachAppender(appender)
        }
        assertThat(calls).isEmpty()
        assertThat(s.refillBusySkips()).isEqualTo(2)
        val skipped = appender.list.filter { it.formattedMessage.startsWith("[단기 보충]") }
        assertThat(skipped.map { it.formattedMessage }).containsExactly(
            "[단기 보충] 기상청 혼잡 모드라 건너뜀(못 받은 시각 2개, tmfc=2026120508 보충을 혼잡으로 건너뛴 1번째)",
            "[단기 보충] 기상청 혼잡 모드라 건너뜀(못 받은 시각 2개, tmfc=2026120508 보충을 혼잡으로 건너뛴 2번째)",
        )
        assertThat(skipped.map { it.level.toString() }).containsOnly("INFO")

        // 혼잡이 풀리면(5분 동안 응답이 없어 표본이 빠짐) 다음 보충은 그대로 돌고, 건너뛴 횟수는 남은 시각과 함께 유지된다
        clock.now = clock.now.plusSeconds(301)
        assertThat(governor.isBusy).isFalse()
        failing += "2026120508/2026120512"
        assertThat(s.refillMissing("2026120508", at0820).block()).isEqualTo(1)
        assertThat(calls.keys).containsExactlyInAnyOrder("2026120508/2026120511", "2026120508/2026120512")
        assertThat(s.refillBusySkips()).isEqualTo(2)

        // 새 발표의 정규 주기는 기록을 새로 시작한다
        s.updateAllShortTMEFData("2026120511", wanted).block()
        assertThat(s.refillBusySkips()).isEqualTo(0)
    }

    @Test
    fun `보충 조건은 구독할 때 보고, 혼잡 모드면 실패 비율이 50퍼센트 넘어도 혼잡 모드로 건너뛴 것으로 남긴다`() {
        val logger = org.slf4j.LoggerFactory.getLogger(ShortGridForecastService::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        val e504 = WebClientResponseException.create(504, "Gateway Timeout", org.springframework.http.HttpHeaders.EMPTY, ByteArray(0), StandardCharsets.UTF_8)
        val governor = KmaLoadGovernor(MutableClock(Instant.parse("2026-12-04T23:20:00Z")))
        val s = service(governor)
        s.updateAllShortTMEFData("2026120505", wanted).block()
        failing += "2026120508/2026120512"
        s.updateAllShortTMEFData("2026120508", wanted).block()
        failing.clear()
        calls.clear()

        val refill = s.refillMissing("2026120508", at0820)      // 만든 때는 혼잡이 아니다
        repeat(20) { governor.onFailure(e504) }                 // 구독 전에 혼잡 모드 진입(실패 비율 100%)
        logger.addAppender(appender)
        try {
            assertThat(refill.block()).isEqualTo(0)
        } finally {
            logger.detachAppender(appender)
        }
        assertThat(calls).isEmpty()
        assertThat(s.refillBusySkips()).isEqualTo(1)
        assertThat(appender.list.map { it.formattedMessage }.filter { it.startsWith("[단기 보충]") }).containsExactly(
            "[단기 보충] 기상청 혼잡 모드라 건너뜀(못 받은 시각 1개, tmfc=2026120508 보충을 혼잡으로 건너뛴 1번째)",
        )
    }

    private class MutableClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneId.of("UTC")
        override fun withZone(zone: ZoneId?) = this
        override fun instant() = now
    }

    @Test
    fun `보충이 도는 사이 정규 주기가 새 발표를 반영하면 보충 결과는 버리고 새 발표 값을 덮어쓰지 않는다`() {
        val s = service()
        s.updateAllShortTMEFData("2026120505", wanted).block()
        failing += "2026120508/2026120512"
        s.updateAllShortTMEFData("2026120508", wanted).block()
        failing.clear()

        gatedTmfc = "2026120508"                                          // 보충 요청은 gate 에서 멈춘다
        val refill = s.refillMissing("2026120508", at0820).toFuture()
        s.updateAllShortTMEFData("2026120511", wanted).block()            // 그 사이 11시 발표를 모두 받음
        gate.tryEmitValue(true)

        assertThat(refill.get(5, TimeUnit.SECONDS)).isEqualTo(0)
        assertThat(issues(s).values).containsOnly("202612051100")
    }

    @Test
    fun `보충으로 채운 시각을 다음 정규 주기가 또 못 받으면 보충한 발표 값과 발표시각을 유지한다`() {
        val s = service()
        s.updateAllShortTMEFData("2026120505", wanted).block()
        failing += "2026120508/2026120512"
        s.updateAllShortTMEFData("2026120508", wanted).block()
        failing.clear()
        s.refillMissing("2026120508", at0820).block(Duration.ofSeconds(5))

        failing += "2026120511/2026120512"
        s.updateAllShortTMEFData("2026120511", wanted).block()

        assertThat(issues(s)["202612051200"]).isEqualTo("202612050800")
        assertThat(issues(s)["202612051100"]).isEqualTo("202612051100")
    }
}
