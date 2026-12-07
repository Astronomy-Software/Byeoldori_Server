package com.project.byeoldori.forecast.scheduler

import com.project.byeoldori.forecast.config.RetryProperties
import com.project.byeoldori.forecast.service.LiveGridForecastService
import com.project.byeoldori.forecast.service.MidCombinedForecastService
import com.project.byeoldori.forecast.service.MidForecastService
import com.project.byeoldori.forecast.service.MidTempForecastService
import com.project.byeoldori.forecast.service.ShortGridForecastService
import com.project.byeoldori.forecast.service.UltraGridForecastService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import reactor.core.publisher.Mono
import reactor.test.scheduler.VirtualTimeScheduler
import java.io.File
import java.time.Duration
import java.util.Properties

/**
 * 재시도 예약: 예전에는 재시도마다 new Timer() 로 non-daemon 스레드를 만들었고 종료할 때 취소하지 않았다.
 * 이제 Reactor 지연(boundedElastic, 테스트는 가상 시간)으로 기다리고, 종료할 때 남은 재시도를 취소한다.
 */
class GridForecastSchedulerRetryTest {

    private fun scheduler(attempts: Int, vts: VirtualTimeScheduler) = GridForecastScheduler(
        mock(UltraGridForecastService::class.java), mock(ShortGridForecastService::class.java),
        mock(LiveGridForecastService::class.java), RetryProperties(delay = 60, attempts = attempts),
        mock(MidForecastService::class.java), mock(MidTempForecastService::class.java),
        mock(MidCombinedForecastService::class.java),
    ).apply { retryScheduler = vts }

    @Test
    fun `실패하면 지정한 간격 뒤에 다시 시도하고, 끝나면 예약 목록에서 빠진다`() {
        val vts = VirtualTimeScheduler.create()
        val s = scheduler(attempts = 3, vts)
        var calls = 0
        val threadsBefore = Thread.getAllStackTraces().keys.count { it.name.startsWith("Timer-") }

        s.fetchWithRetry("단기예보") { calls++; Mono.error(IllegalStateException("504 Gateway Timeout")) }
        assertThat(calls).isEqualTo(1)
        assertThat(s.pendingRetryCount()).isEqualTo(1)

        vts.advanceTimeBy(Duration.ofSeconds(59))
        assertThat(calls).isEqualTo(1)
        vts.advanceTimeBy(Duration.ofSeconds(1))
        assertThat(calls).isEqualTo(2)
        vts.advanceTimeBy(Duration.ofSeconds(60))
        assertThat(calls).isEqualTo(3)                  // 최대 3회에서 멈춘다
        vts.advanceTimeBy(Duration.ofMinutes(10))
        assertThat(calls).isEqualTo(3)
        assertThat(s.pendingRetryCount()).isZero()

        assertThat(Thread.getAllStackTraces().keys.count { it.name.startsWith("Timer-") }).isEqualTo(threadsBefore)
    }

    @Test
    fun `종료할 때 예약된 재시도를 취소해 컨텍스트가 닫힌 뒤에 돌지 않는다`() {
        val vts = VirtualTimeScheduler.create()
        val s = scheduler(attempts = 5, vts)
        var calls = 0
        s.fetchWithRetry("중기예보") { calls++; Mono.error(IllegalStateException("504")) }
        assertThat(s.pendingRetryCount()).isEqualTo(1)

        s.cancelPendingRetries()
        vts.advanceTimeBy(Duration.ofHours(1))

        assertThat(calls).isEqualTo(1)
    }

    @Test
    fun `중기 수집은 한 번에 하나만 돈다(수집 중 들어온 cron·기동 보충은 건너뛰고, 끝나면 다시 받을 수 있다)`() {
        val mid = mock(MidCombinedForecastService::class.java)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        `when`(mid.fetchAndSaveFromApi()).thenAnswer {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)   // 기상청 응답을 기다리는 중
            }
            "ok"
        }
        val s = GridForecastScheduler(
            mock(UltraGridForecastService::class.java), mock(ShortGridForecastService::class.java),
            mock(LiveGridForecastService::class.java), RetryProperties(delay = 60, attempts = 3),
            mock(MidForecastService::class.java), mock(MidTempForecastService::class.java), mid,
        ).apply { retryScheduler = VirtualTimeScheduler.create() }

        val first = Thread { s.collectMidCombinedDirect() }.apply { start() }
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()

        s.collectMidCombinedDirect()            // 정기 cron
        s.collectMidCombinedDirect()            // 기동 보충
        assertThat(calls.get()).isEqualTo(1)

        release.countDown()
        first.join(5_000)
        s.collectMidCombinedDirect()            // 앞 수집이 끝났으면 다시 받는다
        assertThat(calls.get()).isEqualTo(2)
        verify(mid, times(2)).fetchAndSaveFromApi()
    }

    @Test
    fun `스케줄 스레드는 여러 개라 중기 수집이 기상청을 기다리는 동안 다른 cron 이 밀리지 않는다`() {
        val props = Properties().apply { File("src/main/resources/application.properties").reader(Charsets.UTF_8).use { load(it) } }
        assertThat(props.getProperty("spring.task.scheduling.pool.size")?.toInt()).isGreaterThanOrEqualTo(3)
    }
}
