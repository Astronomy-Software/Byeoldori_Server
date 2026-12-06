package com.project.byeoldori.forecast.api

import com.project.byeoldori.forecast.config.WeatherApiProperties
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.reactive.function.client.WebClientResponseException
import reactor.core.publisher.Mono
import java.net.ConnectException
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

/**
 * 기상청 혼잡 판단: 최근 5분 응답 중 504·502·503·응답 시간 초과가 30% 이상(20건 이상일 때)이면 혼잡.
 * 혼잡하면 동시 처리 수는 절반(최소 1), 다시 보내는 간격은 늘린다(횟수는 그대로).
 */
class KmaLoadGovernorTest {

    private class MutableClock(var now: Instant = Instant.parse("2026-12-03T01:00:00Z")) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant() = now
    }

    private fun status(code: Int) = WebClientResponseException.create(code, "x", HttpHeaders.EMPTY, ByteArray(0), null)
    private fun timeout() = WebClientRequestException(
        java.util.concurrent.TimeoutException("response timeout"), HttpMethod.GET, URI("https://apihub.kma.go.kr/x"), HttpHeaders(),
    )

    @Test
    fun `응답이 적으면 혼잡으로 보지 않고, 혼잡 신호가 30퍼센트를 넘으면 혼잡이다`() {
        val g = KmaLoadGovernor(MutableClock())
        repeat(19) { g.onFailure(status(504)) }
        assertThat(g.isBusy).`as`("19건뿐").isFalse()

        val h = KmaLoadGovernor(MutableClock())
        repeat(14) { h.onSuccess() }
        repeat(6) { h.onFailure(status(504)) }        // 20건 중 6건 = 30%
        assertThat(h.isBusy).isTrue()
        assertThat(h.concurrency(5)).isEqualTo(2)
        assertThat(h.concurrency(3)).isEqualTo(1)
        assertThat(h.concurrency(1)).isEqualTo(1)
        assertThat(h.retryDelay(Duration.ofSeconds(2))).isEqualTo(KmaLoadGovernor.BUSY_RETRY_DELAY)

        val calm = KmaLoadGovernor(MutableClock())
        repeat(15) { calm.onSuccess() }
        repeat(5) { calm.onFailure(status(504)) }     // 25%
        assertThat(calm.isBusy).isFalse()
        assertThat(calm.concurrency(5)).isEqualTo(5)
        assertThat(calm.retryDelay(Duration.ofSeconds(2))).isEqualTo(Duration.ofSeconds(2))
    }

    @Test
    fun `503 과 응답 시간 초과는 혼잡 신호이고, 500 과 연결 단계 실패는 아니다`() {
        val g = KmaLoadGovernor(MutableClock())
        repeat(10) { g.onFailure(status(503)) }
        repeat(10) { g.onFailure(timeout()) }
        assertThat(g.isBusy).isTrue()

        val n = KmaLoadGovernor(MutableClock())
        repeat(20) { n.onSuccess() }
        repeat(20) { n.onFailure(status(500)) }
        repeat(20) {
            n.onFailure(WebClientRequestException(ConnectException("refused"), HttpMethod.GET, URI("https://apihub.kma.go.kr/x"), HttpHeaders()))
        }
        assertThat(n.isBusy).`as`("성공 20건만 셈").isFalse()
    }

    @Test
    fun `30퍼센트 바로 아래(21건 중 6건)는 들어가지 않고, 502 도 혼잡 신호로 센다`() {
        val g = KmaLoadGovernor(MutableClock())
        repeat(15) { g.onSuccess() }
        repeat(6) { g.onFailure(status(504)) }           // 6/21 ≈ 28.6%
        assertThat(g.isBusy).isFalse()
        assertThat(g.recentBadRatio()).isLessThan(0.3)

        val h = KmaLoadGovernor(MutableClock())
        repeat(14) { h.onSuccess() }
        repeat(6) { h.onFailure(status(502)) }           // 6/20 = 30%
        assertThat(h.isBusy).isTrue()
    }

    @Test
    fun `5분 창 안에서 오래된 혼잡 신호가 빠지며 비율이 15퍼센트 아래로 내려가면 나온다`() {
        val clock = MutableClock()
        val g = KmaLoadGovernor(clock)
        repeat(10) { g.onFailure(status(504)) }           // 01:00:00 실패 10건
        clock.now = clock.now.plusSeconds(60)
        repeat(10) { g.onSuccess() }                       // 01:01:00 성공 10건 → 10/20 = 50%, 진입
        assertThat(g.isBusy).isTrue()
        clock.now = clock.now.plusSeconds(180)
        repeat(20) { g.onSuccess() }                       // 01:04:00 → 10/40 = 25%, 아직 혼잡
        assertThat(g.isBusy).isTrue()
        clock.now = clock.now.plusSeconds(61)              // 01:05:01 → 실패 10건이 창에서 빠져 0/30, 해제
        assertThat(g.isBusy).isFalse()
        assertThat(g.recentBadRatio()).isEqualTo(0.0)
    }

    @Test
    fun `5분이 지난 응답은 판단에서 빠진다`() {
        val clock = MutableClock()
        val g = KmaLoadGovernor(clock)
        repeat(20) { g.onFailure(status(504)) }
        assertThat(g.isBusy).isTrue()
        clock.now = clock.now.plusSeconds(301)
        assertThat(g.isBusy).isFalse()
    }

    @Test
    fun `혼잡하면 WeatherData 는 다시 보내는 간격을 늘리고 횟수는 그대로다`() {
        val calls = AtomicInteger()
        val times = mutableListOf<Long>()
        val client = WebClient.builder().baseUrl("https://apihub.kma.go.kr").exchangeFunction { _ ->
            times += System.nanoTime()
            if (calls.getAndIncrement() < 2) Mono.just(ClientResponse.create(HttpStatus.GATEWAY_TIMEOUT).build())
            else Mono.just(ClientResponse.create(HttpStatus.OK).body("ok").build())
        }.build()
        val busy = KmaLoadGovernor(MutableClock()).apply { repeat(20) { onFailure(status(504)) } }
        val wd = WeatherData(client, WeatherApiProperties("test-key"), busy).also {
            it.transientRetryDelay = Duration.ofMillis(5)
            it.busyRetryDelay = Duration.ofMillis(250)
        }

        assertThat(wd.fetchShortForecast("2026120302", "2026120303", "TMP").block()).isEqualTo("ok")
        assertThat(calls.get()).isEqualTo(3)                                   // 처음 + 다시 2번(횟수 그대로)
        val gaps = times.zipWithNext { a, b -> (b - a) / 1_000_000 }
        assertThat(gaps).allSatisfy { assertThat(it).isGreaterThanOrEqualTo(200) }   // 혼잡할 때의 간격
    }

    @Test
    fun `WeatherData 는 시도마다 결과를 기록한다(다시 보낸 요청도 각각)`() {
        val calls = AtomicInteger()
        val client = WebClient.builder().baseUrl("https://apihub.kma.go.kr").exchangeFunction { _ ->
            if (calls.getAndIncrement() < 2) Mono.just(ClientResponse.create(HttpStatus.GATEWAY_TIMEOUT).build())
            else Mono.just(ClientResponse.create(HttpStatus.OK).body("ok").build())
        }.build()
        val g = KmaLoadGovernor(MutableClock(), minSamples = 3, busyRatio = 0.6)
        val wd = WeatherData(client, WeatherApiProperties("test-key"), g).also { it.transientRetryDelay = Duration.ofMillis(5) }

        wd.fetchUltraShortForecast("202612030130", "202612030200", "T1H").block()

        assertThat(g.isBusy).`as`("3건 중 504 2건 = 67%").isTrue()
    }

    @Test
    fun `혼잡 모드에 들어가고 나올 때만 한 줄씩 남기고, 나올 때 머문 시간을 적는다`() {
        val logger = org.slf4j.LoggerFactory.getLogger(KmaLoadGovernor::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val clock = MutableClock()
            val g = KmaLoadGovernor(clock)
            repeat(14) { g.onSuccess() }
            repeat(6) { g.onFailure(status(504)) }       // 20건 중 6건 → 진입
            repeat(30) { g.onFailure(status(504)) }      // 계속 혼잡 → 더 남기지 않음
            assertThat(g.isBusy).isTrue()
            clock.now = clock.now.plusSeconds(301)       // 5분이 지나 표본이 빠짐 → 해제
            assertThat(g.isBusy).isFalse()
            assertThat(g.isBusy).isFalse()               // 다시 물어도 더 남기지 않음

            val msgs = appender.list.map { it.formattedMessage }
            assertThat(msgs).hasSize(2)
            assertThat(msgs[0]).startsWith("기상청 혼잡 모드 진입: 최근 5분 응답 20건 중 혼잡 신호 6건(30%)")
            assertThat(msgs[1]).startsWith("기상청 혼잡 모드 해제: 머문 시간 301초")
            assertThat(appender.list[0].level.toString()).isEqualTo("WARN")
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `한 번 들어가면 비율이 15퍼센트 아래로 내려가거나 응답이 없어져야 나온다(30퍼센트 근처에서 들락날락하지 않는다)`() {
        val clock = MutableClock()
        val g = KmaLoadGovernor(clock)
        repeat(14) { g.onSuccess() }
        repeat(6) { g.onFailure(status(504)) }          // 6/20 = 30% → 진입
        assertThat(g.isBusy).isTrue()
        repeat(4) { g.onSuccess() }                       // 6/24 = 25% → 아직 혼잡(예전 기준이면 해제)
        assertThat(g.isBusy).isTrue()
        repeat(16) { g.onSuccess() }                      // 6/40 = 15% → 아직 혼잡(15% 미만이어야 해제)
        assertThat(g.isBusy).isTrue()
        g.onSuccess()                                     // 6/41 ≈ 14.6% → 해제
        assertThat(g.isBusy).isFalse()
        repeat(4) { g.onFailure(status(504)) }            // 10/45 ≈ 22% → 들어가는 기준(30%) 미만이라 그대로
        assertThat(g.isBusy).isFalse()
    }

    // ── 수집 주기당 재시도 예산(KmaRetryBudget) ──

    private fun always504(calls: AtomicInteger) = WebClient.builder().baseUrl("https://apihub.kma.go.kr").exchangeFunction { _ ->
        calls.incrementAndGet()
        Mono.just(ClientResponse.create(HttpStatus.GATEWAY_TIMEOUT).build())
    }.build()

    private fun weatherData(client: WebClient, g: KmaLoadGovernor) = WeatherData(client, WeatherApiProperties("test-key"), g).also {
        it.transientRetryDelay = Duration.ofMillis(1)
        it.busyRetryDelay = Duration.ofMillis(1)
    }

    // 요청 n건을 차례로 보내고(실패는 삼킨다) 한 주기로 묶는다
    private fun cycle(budgets: KmaRetryBudgets, wd: WeatherData, n: Int, planned: Int = 0): List<Throwable> {
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        budgets.withBudget("단기", planned) {
            reactor.core.publisher.Flux.range(0, n)
                .concatMap { i -> wd.fetchShortForecast("2026120708", "2026120709", "V$i").onErrorResume { errors += it; Mono.empty() } }
                .then(Mono.just(true))
        }.block()
        return errors
    }

    @Test
    fun `주기 안에서 다시 보낸 요청이 예산(첫 요청의 20퍼센트, 최소 5건)에 닿으면 더 다시 보내지 않고 실패로 둔다`() {
        val logger = org.slf4j.LoggerFactory.getLogger(KmaRetryBudget::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val calls = AtomicInteger()
            val g = KmaLoadGovernor(MutableClock(), minSamples = 1000)   // 혼잡 판단은 하지 않게
            val errors = cycle(KmaRetryBudgets(loadGovernor = g), weatherData(always504(calls), g), n = 10)

            // 예산이 없으면 10 + 20(요청마다 2번) = 30건. 한도 max(5, 첫 요청 x 20%) = 5건만 다시 보낸다
            assertThat(calls.get()).isEqualTo(15)
            assertThat(errors).hasSize(10).allSatisfy {
                assertThat(it).isInstanceOf(WebClientResponseException.GatewayTimeout::class.java)   // 원래 실패 그대로 올라간다
            }
            val msgs = appender.list.map { it.formattedMessage }
            assertThat(msgs).`as`("주기당 한 줄").hasSize(1)
            // 처음 거절한 때(세 번째 요청의 두 번째 재요청)의 근거와 주기 합계
            assertThat(msgs[0]).isEqualTo(
                "[단기] 재시도 예산 소진: 한도 5건 = max(최소 5건, 그때까지 첫 요청 3건 x 20%) 에서 거절 — " +
                    "주기 합계 첫 요청 10건, 다시 보냄 5건, 다시 보내지 않고 실패 처리 8건(그 시각·요소는 직전 값 유지)"
            )

            // 예산은 주기마다 새로 시작한다
            calls.set(0)
            cycle(KmaRetryBudgets(loadGovernor = g), weatherData(always504(calls), g), n = 1)
            assertThat(calls.get()).isEqualTo(3)
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `실패가 드물면 예산에 닿지 않아 예전처럼 요청마다 2번까지 다시 보내고 로그도 남기지 않는다`() {
        val logger = org.slf4j.LoggerFactory.getLogger(KmaRetryBudget::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val calls = AtomicInteger()
            // 요청 20건 중 첫 두 요청만 504 두 번 뒤 성공(다시 보냄 4건 < 최소 한도 5건)
            val failFirst = setOf(0, 1, 3, 4)
            val client = WebClient.builder().baseUrl("https://apihub.kma.go.kr").exchangeFunction { _ ->
                if (calls.getAndIncrement() in failFirst) Mono.just(ClientResponse.create(HttpStatus.GATEWAY_TIMEOUT).build())
                else Mono.just(ClientResponse.create(HttpStatus.OK).body("ok").build())
            }.build()
            val g = KmaLoadGovernor(MutableClock(), minSamples = 1000)
            val errors = cycle(KmaRetryBudgets(loadGovernor = g), weatherData(client, g), n = 20, planned = 20)

            assertThat(errors).isEmpty()
            assertThat(calls.get()).isEqualTo(24)
            assertThat(appender.list).isEmpty()
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `예산 한도는 실제로 보낸 첫 요청 수의 20퍼센트(최소 5건)이고, 혼잡 모드면 10퍼센트다 — 예정 수는 한도에 쓰지 않는다`() {
        val calm = KmaLoadGovernor(MutableClock())
        val busy = KmaLoadGovernor(MutableClock()).apply { repeat(20) { onFailure(status(504)) } }
        assertThat(busy.isBusy).isTrue()

        fun granted(budgets: KmaRetryBudgets, first: Int, planned: Int = 0): Int {
            val b = budgets.newBudget("단기", planned)
            repeat(first) { b.onFirstCall() }
            var n = 0
            while (n < 1000 && b.tryRetry()) n++
            return n
        }
        assertThat(granted(KmaRetryBudgets(loadGovernor = calm), first = 100)).isEqualTo(20)
        assertThat(granted(KmaRetryBudgets(loadGovernor = busy), first = 100)).isEqualTo(10)
        assertThat(granted(KmaRetryBudgets(loadGovernor = calm), first = 7)).isEqualTo(5)    // 최소 5건
        assertThat(granted(KmaRetryBudgets(loadGovernor = busy), first = 7)).isEqualTo(5)
        // 회로 차단 등으로 예정 300건 중 30건만 보낸 주기: 한도는 30 x 20% = 6건(예정 수 기준 60건이 아님)
        assertThat(granted(KmaRetryBudgets(loadGovernor = calm), first = 30, planned = 300)).isEqualTo(6)

        // 설정으로 바꿀 수 있다(forecast.retry-budget.*)
        val props = com.project.byeoldori.forecast.config.KmaRetryBudgetProperties(ratio = 0.5, busyRatio = 0.25, minRetries = 2)
        assertThat(granted(KmaRetryBudgets(props, calm), first = 100)).isEqualTo(50)
        assertThat(granted(KmaRetryBudgets(props, busy), first = 100)).isEqualTo(25)
        assertThat(granted(KmaRetryBudgets(props, calm), first = 1)).isEqualTo(2)
    }

    @Test
    fun `혼잡 모드에서 예산을 다 쓰면 로그에 혼잡 모드 비율과 예정 수를 적는다`() {
        val logger = org.slf4j.LoggerFactory.getLogger(KmaRetryBudget::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val calls = AtomicInteger()
            val busy = KmaLoadGovernor(MutableClock()).apply { repeat(20) { onFailure(status(504)) } }
            cycle(KmaRetryBudgets(loadGovernor = busy), weatherData(always504(calls), busy), n = 4, planned = 60)

            // 한도 max(5, 4 x 10%) = 5 (예정 60건 x 10% = 6 이 아님) → 2 + 2 + 1, 세 번째의 두 번째와 네 번째는 거절
            assertThat(calls.get()).isEqualTo(9)
            assertThat(appender.list.map { it.formattedMessage }).containsExactly(
                "[단기] 재시도 예산 소진: 한도 5건 = max(최소 5건, 그때까지 첫 요청 3건 x 10%, 혼잡 모드) 에서 거절 — " +
                    "주기 합계 첫 요청 4건(예정 60건), 다시 보냄 5건, 다시 보내지 않고 실패 처리 2건(그 시각·요소는 직전 값 유지)"
            )
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `다시 보내기 전 기다리는 동안 취소된 요청은 예산을 쓰지 않는다`() {
        val calls = AtomicInteger()
        val g = KmaLoadGovernor(MutableClock(), minSamples = 1000)
        val wd = WeatherData(always504(calls), WeatherApiProperties("test-key"), g).also { it.transientRetryDelay = Duration.ofMillis(300) }
        val budget = KmaRetryBudgets(loadGovernor = g).newBudget("초단기")

        // 같은 시각의 다른 요소가 실패하면 Mono.zip 이 이 요청을 취소한다 — 첫 504 뒤 기다리는 중에 취소
        val subscription = wd.fetchUltraShortForecast("202612070600", "202612070700", "T1H")
            .contextWrite { it.put(KmaRetryBudget.CONTEXT_KEY, budget) }
            .subscribe({}, {})
        val deadline = System.currentTimeMillis() + 5000
        while (calls.get() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(5)
        Thread.sleep(50)
        subscription.dispose()
        Thread.sleep(400)

        assertThat(calls.get()).`as`("다시 보내지 않음").isEqualTo(1)
        var left = 0
        while (left < 100 && budget.tryRetry()) left++
        assertThat(left).`as`("첫 요청 1건 → 한도 5건이 그대로 남음").isEqualTo(5)
    }

    @Test
    fun `혼잡 중에 표본이 20건 아래로 줄어도 응답이 남아 있으면 나오지 않고, 5분 동안 응답이 없으면 나온다`() {
        val clock = MutableClock()
        val g = KmaLoadGovernor(clock)
        repeat(20) { g.onFailure(status(504)) }
        assertThat(g.isBusy).isTrue()
        clock.now = clock.now.plusSeconds(200)
        repeat(3) { g.onSuccess() }                       // 앞의 20건이 아직 창 안 → 23건, 혼잡
        clock.now = clock.now.plusSeconds(150)            // 앞의 20건이 빠지고 3건만 남음(20건 미만) → 판단 보류, 혼잡 유지
        assertThat(g.isBusy).isTrue()
        clock.now = clock.now.plusSeconds(301)            // 모두 빠짐 → 해제
        assertThat(g.isBusy).isFalse()
    }
}
