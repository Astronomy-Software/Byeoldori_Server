package com.project.byeoldori.forecast.service

import com.project.byeoldori.forecast.api.KmaReachability
import com.project.byeoldori.forecast.api.WeatherData
import com.project.byeoldori.forecast.snapshot.ForecastSnapshotStore
import com.project.byeoldori.forecast.snapshot.ForecastSnapshotTest
import com.project.byeoldori.forecast.utils.forecasts.ForecastElement
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import reactor.core.publisher.Mono

/**
 * 초단기·단기도 한 tmef 의 요소 하나가 비면(0행) 그 tmef 만 건너뛰고 나머지 tmef 는 반영한다.
 * 실황(#179)과 같은 크기 검사를 결합 전에 해서, 인덱스 예외 대신 이유가 담긴 실패로 처리한다.
 */
class TmefIncompleteGridTest {

    private val full get() = (0 until 149 * 2).joinToString(",") { value }
    @Volatile private var badTmef = "202611060300"
    @Volatile private var badShortTmef = "2026110604"
    @Volatile private var value = "3.0"
    private val ultraTmefs = (0 until 6).map { "2026110603%02d".format(it * 10) }
    private val shortTmefs = listOf("2026110603", "2026110604", "2026110605")

    private val weatherData: WeatherData = mock(WeatherData::class.java).also {
        `when`(it.fetchUltraShortForecast(anyString(), anyString(), anyString())).thenAnswer { inv ->
            val tmef = inv.getArgument<String>(1); val vars = inv.getArgument<String>(2)
            Mono.just(if (tmef == badTmef && vars == ForecastElement.VEC) "" else full)
        }
        `when`(it.fetchShortForecast(anyString(), anyString(), anyString())).thenAnswer { inv ->
            val tmef = inv.getArgument<String>(1); val vars = inv.getArgument<String>(2)
            Mono.just(if (tmef == badShortTmef && vars == ForecastElement.SNO) "" else full)
        }
    }
    private fun store() = ForecastSnapshotStore(ForecastSnapshotTest.MemoryBlobStore())

    @Test
    fun `초단기 한 tmef 의 요소가 비면 그 tmef 만 빠지고 주기는 성공한다`() {
        val ultra = UltraGridForecastService(weatherData, store(), KmaReachability())

        val error = catchThrowable { ultra.updateAllUltraTMEFData("202611060230", ultraTmefs).block() }

        assertThat(error).isNull()
        assertThat(ultra.getDataCount()).isEqualTo(ultraTmefs.size - 1)
    }

    @Test
    fun `단기 한 tmef 의 요소가 비면 그 tmef 만 빠지고 주기는 성공한다`() {
        val short = ShortGridForecastService(weatherData, store(), KmaReachability())

        val error = catchThrowable { short.updateAllShortTMEFData("2026110602", shortTmefs).block() }

        assertThat(error).isNull()
        assertThat(short.getDataCount()).isEqualTo(shortTmefs.size - 1)
    }

    @Test
    fun `초단기에서 이번 주기에 못 받은 시각은 직전 값을 유지하고, 지난 시각은 버린다`() {
        val ultra = UltraGridForecastService(weatherData, store(), KmaReachability())
        badTmef = "none"
        ultra.updateAllUltraTMEFData("202611060230", ultraTmefs).block()
        assertThat(ultra.getDataCount()).isEqualTo(6)

        // 다음 주기: 값이 9 로 바뀌었고, 목록은 한 칸 밀렸으며(첫 시각은 지남), 한 시각은 못 받았다
        value = "9.0"
        badTmef = ultraTmefs[2]
        val next = ultraTmefs.drop(1) + "202611060400"
        ultra.updateAllUltraTMEFData("202611060300", next).block()

        val cells = ultra.getAllUltraTMEFDataForCell(0, 0)
        assertThat(cells.map { it.tmef }).containsExactlyElementsOf(next.sorted())   // 지난 시각은 없고 못 받은 시각은 남는다
        assertThat(cells.first { it.tmef == ultraTmefs[2] }.t1h).isEqualTo(3)         // 못 받은 시각은 직전 값
        assertThat(cells.first { it.tmef == ultraTmefs[3] }.t1h).isEqualTo(9)         // 받은 시각은 새 값
    }

    @Test
    fun `값이 모두 0 인 격자(제공하지 않는 시각)는 예보로 쓰지 않는다`() {
        value = "0.0"
        badTmef = "none"
        badShortTmef = "none"
        val ultra = UltraGridForecastService(weatherData, store(), KmaReachability())
        ultra.updateAllUltraTMEFData("202611060230", ultraTmefs).block()
        assertThat(ultra.getDataCount()).isZero()

        val short = ShortGridForecastService(weatherData, store(), KmaReachability())
        short.updateAllShortTMEFData("2026110602", shortTmefs).block()
        assertThat(short.getDataCount()).isZero()
    }

    @Test
    fun `단기에서 이번 주기에 못 받은 시각은 직전 값을 유지한다`() {
        val short = ShortGridForecastService(weatherData, store(), KmaReachability())
        badShortTmef = "none"
        short.updateAllShortTMEFData("2026110602", shortTmefs).block()

        value = "9.0"
        badShortTmef = shortTmefs[1]
        short.updateAllShortTMEFData("2026110605", shortTmefs).block()

        val cells = short.getAllShortTMEFDataForCell(0, 0)
        assertThat(cells.map { it.tmef.take(10) }).containsExactlyInAnyOrderElementsOf(shortTmefs)
        assertThat(cells.first { it.tmef.startsWith(shortTmefs[1]) }.tmp).isEqualTo(3)
        assertThat(cells.first { it.tmef.startsWith(shortTmefs[0]) }.tmp).isEqualTo(9)
    }
}
