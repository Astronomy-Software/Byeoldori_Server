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
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.function.client.WebClientResponseException
import reactor.core.publisher.Mono
import java.util.concurrent.atomic.AtomicInteger

/**
 * 기상청이 혼잡해 초단기 주기에서 하나도 받지 못했고 받아 둔 값이 있으면, 다음 주기 하나는 기상청을 부르지 않고 건너뛴다.
 * 혼잡하지 않거나 받아 둔 값이 없으면(기동 직후) 건너뛰지 않는다.
 */
class UltraBusySkipTest {

    private val full = (0 until 149 * 2).joinToString(",") { "3.0" }
    @Volatile private var fail = false
    private val calls = AtomicInteger()
    private val weatherData: WeatherData = mock(WeatherData::class.java).also {
        `when`(it.fetchUltraShortForecast(anyString(), anyString(), anyString())).thenAnswer {
            calls.incrementAndGet()
            if (fail) Mono.error(WebClientResponseException.create(503, "Service Unavailable", HttpHeaders.EMPTY, ByteArray(0), null))
            else Mono.just(full)
        }
    }
    private val tmefs = listOf("202612030200", "202612030300")
    private fun service(governor: KmaLoadGovernor) =
        UltraGridForecastService(weatherData, ForecastSnapshotStore(ForecastSnapshotTest.MemoryBlobStore()), KmaReachability(), governor)

    private fun busyGovernor() = KmaLoadGovernor().apply {
        repeat(20) { onFailure(WebClientResponseException.create(504, "x", HttpHeaders.EMPTY, ByteArray(0), null)) }
    }

    @Test
    fun `혼잡하고 하나도 못 받았으면 다음 주기 하나만 건너뛴다`() {
        val svc = service(busyGovernor())
        svc.updateAllUltraTMEFData("202612030130", tmefs).block()     // 받아 둔 값 만들기
        assertThat(svc.getDataCount()).isEqualTo(2)

        fail = true
        svc.updateAllUltraTMEFData("202612030140", tmefs).block()     // 모두 실패
        val afterFail = calls.get()

        svc.updateAllUltraTMEFData("202612030150", tmefs).block()     // 건너뜀
        assertThat(calls.get()).isEqualTo(afterFail)
        assertThat(svc.getDataCount()).isEqualTo(2)                   // 받아 둔 값 유지

        svc.updateAllUltraTMEFData("202612030200", tmefs).block()     // 그다음 주기는 다시 시도
        assertThat(calls.get()).isGreaterThan(afterFail)
    }

    @Test
    fun `혼잡하지 않으면 건너뛰지 않는다`() {
        val svc = service(KmaLoadGovernor())
        svc.updateAllUltraTMEFData("202612030130", tmefs).block()
        fail = true
        svc.updateAllUltraTMEFData("202612030140", tmefs).block()
        val afterFail = calls.get()
        svc.updateAllUltraTMEFData("202612030150", tmefs).block()
        assertThat(calls.get()).isGreaterThan(afterFail)
    }

    @Test
    fun `받아 둔 값이 없으면(기동 직후) 혼잡해도 건너뛰지 않는다`() {
        val svc = service(busyGovernor())
        fail = true
        svc.updateAllUltraTMEFData("202612030140", tmefs).block()
        val afterFail = calls.get()
        svc.updateAllUltraTMEFData("202612030150", tmefs).block()
        assertThat(calls.get()).isGreaterThan(afterFail)
    }
}
