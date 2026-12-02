package com.project.byeoldori.forecast.service

import com.project.byeoldori.forecast.api.KmaReachability
import com.project.byeoldori.forecast.api.WeatherData
import com.project.byeoldori.forecast.dto.ShortForecastResponseDTO
import com.project.byeoldori.forecast.dto.UltraForecastResponseDTO
import com.project.byeoldori.forecast.snapshot.ForecastSnapshotStore
import com.project.byeoldori.forecast.snapshot.ForecastSnapshotTest
import com.project.byeoldori.forecast.utils.score.AstroCalculator
import com.project.byeoldori.forecast.utils.score.LightPollution
import com.project.byeoldori.forecast.utils.score.WeatherScoreCalculator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import reactor.core.publisher.Mono
import java.time.LocalDateTime

/**
 * 기상청 응답이 늦어 수집이 이어서 실패해도
 * - 응답에는 지금 정시보다 이른 시각이 나가지 않고(지금 정시는 남는다)
 * - 각 시각에는 그 값을 받은 발표시각(tmfc)이 붙어, 이전 발표 값을 유지한 시각을 알 수 있다.
 */
class ForecastIssueTimeTest {

    // ── 발표시각 추적 ──

    private val full = (0 until 149 * 2).joinToString(",") { "3.0" }
    @Volatile private var failTmef = "none"
    private val weatherData: WeatherData = mock(WeatherData::class.java).also {
        `when`(it.fetchUltraShortForecast(anyString(), anyString(), anyString())).thenAnswer { inv ->
            Mono.just(if (inv.getArgument<String>(1) == failTmef) "" else full)
        }
        `when`(it.fetchShortForecast(anyString(), anyString(), anyString())).thenAnswer { inv ->
            Mono.just(if (inv.getArgument<String>(1) == failTmef) "" else full)
        }
    }
    private fun store() = ForecastSnapshotStore(ForecastSnapshotTest.MemoryBlobStore())

    @Test
    fun `초단기는 받은 시각에 이번 발표시각을, 못 받아 유지한 시각에는 이전 발표시각을 붙인다`() {
        val ultra = UltraGridForecastService(weatherData, store(), KmaReachability())
        val first = listOf("202612021000", "202612021100", "202612021200")
        ultra.updateAllUltraTMEFData("202612020930", first).block()
        assertThat(ultra.getAllUltraTMEFDataForCell(0, 0).map { it.tmfc }).containsOnly("202612020930")

        failTmef = "202612021200"
        ultra.updateAllUltraTMEFData("202612021030", listOf("202612021100", "202612021200", "202612021300")).block()

        val byTmef = ultra.getAllUltraTMEFDataForCell(0, 0).associate { it.tmef to it.tmfc }
        assertThat(byTmef).containsExactlyInAnyOrderEntriesOf(mapOf(
            "202612021100" to "202612021030",
            "202612021200" to "202612020930",   // 이번에 못 받아 이전 값을 유지 → 이전 발표시각
            "202612021300" to "202612021030",
        ))
    }

    @Test
    fun `단기 발표시각은 응답에서 tmef 처럼 12자리로 나간다`() {
        val short = ShortGridForecastService(weatherData, store(), KmaReachability())
        short.updateAllShortTMEFData("2026120208", listOf("2026120210", "2026120211")).block()

        failTmef = "2026120211"
        short.updateAllShortTMEFData("2026120211", listOf("2026120210", "2026120211")).block()

        val byTmef = short.getAllShortTMEFDataForCell(0, 0).associate { it.tmef to it.tmfc }
        assertThat(byTmef).containsExactlyInAnyOrderEntriesOf(mapOf(
            "202612021000" to "202612021100",
            "202612021100" to "202612020800",
        ))
    }

    @Test
    fun `스냅샷 복원 뒤에는 모든 시각을 받은 스냅샷만 발표시각을 붙이고, 일부만 받은 스냅샷은 비워 둔다`() {
        val complete = store()
        UltraGridForecastService(weatherData, complete, KmaReachability())
            .updateAllUltraTMEFData("202612020930", listOf("202612021000", "202612021100")).block()
        val restored = UltraGridForecastService(weatherData, complete, KmaReachability())
        restored.restoreSnapshot("202612020930")
        assertThat(restored.getAllUltraTMEFDataForCell(0, 0).map { it.tmfc }).containsOnly("202612020930")

        val partial = store()
        failTmef = "202612021100"
        UltraGridForecastService(weatherData, partial, KmaReachability())
            .updateAllUltraTMEFData("202612020930", listOf("202612021000", "202612021100", "202612021200")).block()
        val restoredPartial = UltraGridForecastService(weatherData, partial, KmaReachability())
        restoredPartial.restoreSnapshot("202612020930")
        val cells = restoredPartial.getAllUltraTMEFDataForCell(0, 0)
        assertThat(cells).isNotEmpty
        assertThat(cells.map { it.tmfc }).containsOnlyNulls()
    }

    // ── 지난 시각 제거 ──

    private val ultraSvc = mock(UltraGridForecastService::class.java)
    private val shortSvc = mock(ShortGridForecastService::class.java)
    private val midSvc = mock(MidCombinedForecastService::class.java)
    private val service = ForeCastService(
        ultraSvc, shortSvc, mock(LiveGridForecastService::class.java), midSvc,
        WeatherScoreCalculator(AstroCalculator()), mock(LightPollution::class.java),
    )

    private fun ultra(tmef: String) = UltraForecastResponseDTO(
        tmef = tmef, t1h = 10, vec = 180, wsd = 1.5f, pty = 0, rn1 = 0f, reh = 40, sky = 1, tmfc = "202612020830",
    )
    private fun short(tmef: String) = ShortForecastResponseDTO(
        tmef = tmef, tmp = 10, tmx = null, tmn = null, vec = null, wsd = 1.5f, sky = 1, pty = 0, pop = 0,
        pcp = null, sno = null, reh = 40, tmfc = "202612020800",
    )

    @Test
    fun `지금 정시보다 이른 시각은 초단기·단기 응답에서 빠지고, 지금 정시와 이후는 남는다`() {
        `when`(ultraSvc.getAllUltraTMEFDataForCell(anyInt(), anyInt())).thenReturn(
            listOf("202612020900", "202612021200", "202612021300", "202612021400").map(::ultra)
        )
        `when`(shortSvc.getAllShortTMEFDataForCell(anyInt(), anyInt())).thenReturn(
            listOf("202612021100", "202612021200", "202612031500").map(::short)
        )
        `when`(midSvc.findBySiRegId(anyString())).thenReturn(emptyList())

        val res = service.getForecastDataByLocation(37.5665, 126.978, LocalDateTime.of(2026, 12, 2, 12, 41))

        assertThat(res.ultraForecastResponse.map { it.tmef }).containsExactly("202612021200", "202612021300", "202612021400")
        assertThat(res.shortForecastResponse.map { it.tmef }).containsExactly("202612021200", "202612031500")
        // 점수를 매겨도 발표시각은 그대로 나간다
        assertThat(res.ultraForecastResponse.map { it.tmfc }).containsOnly("202612020830")
        assertThat(res.shortForecastResponse.map { it.tmfc }).containsOnly("202612020800")
    }

    @Test
    fun `초단기가 모두 지난 시각이면 가장 최근 1개만 남긴다(앱의 현재 날씨가 비지 않게)`() {
        `when`(ultraSvc.getAllUltraTMEFDataForCell(anyInt(), anyInt())).thenReturn(
            listOf("202612021000", "202612020900", "202612021100").map(::ultra)
        )
        `when`(shortSvc.getAllShortTMEFDataForCell(anyInt(), anyInt())).thenReturn(listOf(short("202612021300")))
        `when`(midSvc.findBySiRegId(anyString())).thenReturn(emptyList())

        val res = service.getForecastDataByLocation(37.5665, 126.978, LocalDateTime.of(2026, 12, 2, 12, 41))

        assertThat(res.ultraForecastResponse.map { it.tmef }).containsExactly("202612021100")
        assertThat(res.ultraForecastResponse.single().tmfc).isEqualTo("202612020830")
        assertThat(res.shortForecastResponse.map { it.tmef }).containsExactly("202612021300")
    }

    @Test
    fun `초단기가 아예 없으면 빈 목록이다`() {
        `when`(ultraSvc.getAllUltraTMEFDataForCell(anyInt(), anyInt())).thenReturn(emptyList())
        `when`(shortSvc.getAllShortTMEFDataForCell(anyInt(), anyInt())).thenReturn(emptyList())
        `when`(midSvc.findBySiRegId(anyString())).thenReturn(emptyList())

        val res = service.getForecastDataByLocation(37.5665, 126.978, LocalDateTime.of(2026, 12, 2, 12, 41))

        assertThat(res.ultraForecastResponse).isEmpty()
        assertThat(res.shortForecastResponse).isEmpty()
    }
}
