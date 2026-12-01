package com.project.byeoldori.forecast.utils.forecasts

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 기상청 발표시각(tmfc)·예보시각(tmef) 계산. 정각·30분 경계와 날짜 넘김을 고정 시각으로 확인하고,
 * 현재 시각에 기대는 단기예보 함수는 형식과 패턴 시각(2,5,...,23) 불변식만 본다.
 */
class ForecastTimeUtilTest {

    private val patternHours = setOf(2, 5, 8, 11, 14, 17, 20, 23)
    private val shortFmt = DateTimeFormatter.ofPattern("yyyyMMddHH")

    @Test
    fun `실황 tmfc 는 1시간 전 정각`() {
        assertThat(ForecastTimeUtil.getStableLiveTmfc(LocalDateTime.of(2026, 10, 20, 14, 37, 59)))
            .isEqualTo("202610201300")
        assertThat(ForecastTimeUtil.getStableLiveTmfc(LocalDateTime.of(2026, 10, 20, 14, 0, 0)))
            .isEqualTo("202610201300")
    }

    @Test
    fun `실황 tmfc 는 자정·월초를 넘어간다`() {
        assertThat(ForecastTimeUtil.getStableLiveTmfc(LocalDateTime.of(2026, 11, 1, 0, 10)))
            .isEqualTo("202610312300")
        assertThat(ForecastTimeUtil.getStableLiveTmfc(LocalDateTime.of(2027, 1, 1, 0, 0)))
            .isEqualTo("202612312300")
    }

    @Test
    fun `초단기 tmfc 는 60분 전을 30분 단위로 내림`() {
        assertThat(ForecastTimeUtil.getStableUltraTmfc(LocalDateTime.of(2026, 10, 20, 14, 29)))
            .isEqualTo("202610201300")
        assertThat(ForecastTimeUtil.getStableUltraTmfc(LocalDateTime.of(2026, 10, 20, 14, 30)))
            .isEqualTo("202610201330")
        assertThat(ForecastTimeUtil.getStableUltraTmfc(LocalDateTime.of(2026, 10, 20, 14, 59, 59)))
            .isEqualTo("202610201330")
        assertThat(ForecastTimeUtil.getStableUltraTmfc(LocalDateTime.of(2026, 10, 20, 0, 15)))
            .isEqualTo("202610192300")
    }

    @Test
    fun `초단기 tmef 는 발표가 제공하는 시각까지만 요청한다`() {
        // 30분 발표(21:30)는 03시까지
        assertThat(ForecastTimeUtil.getUltraTmefs("202612012130", LocalDateTime.of(2026, 12, 1, 22, 33)))
            .containsExactly("202612012300", "202612020000", "202612020100", "202612020200", "202612020300")
        // 정시 발표(21:00)는 02시까지
        assertThat(ForecastTimeUtil.getUltraTmefs("202612012100", LocalDateTime.of(2026, 12, 1, 22, 3)))
            .containsExactly("202612012300", "202612020000", "202612020100", "202612020200")
    }

    @Test
    fun `초단기 tmef 는 언제 수집해도 4~5개이고 현재 정각은 포함하지 않는다(연말 경계 포함)`() {
        val format = DateTimeFormatter.ofPattern("yyyyMMddHHmm")
        (0 until 24 * 6).map { LocalDateTime.of(2026, 12, 31, 0, 3).plusMinutes(it * 10L) }.forEach { now ->
            val list = ForecastTimeUtil.getUltraTmefs(ForecastTimeUtil.getStableUltraTmfc(now), now)
            assertThat(list.size).`as`("수집 시각 %s", now).isBetween(4, 5)
            assertThat(list.first()).isEqualTo(now.plusHours(1).withMinute(0).format(format))
        }
    }

    @Test
    fun `단기 tmfc 는 10자리이고 패턴 시각(2,5,8,11,14,17,20,23) 중 가장 최근 과거`() {
        val before = LocalDateTime.now()
        val tmfc = ForecastTimeUtil.getTMFCTimeForShort()
        val after = LocalDateTime.now()

        assertThat(tmfc).hasSize(10)
        val parsed = LocalDateTime.parse(tmfc, shortFmt)
        assertThat(parsed.hour).isIn(patternHours)
        assertThat(parsed).isBeforeOrEqualTo(after)
        // 발표시각은 3시간 주기이므로 현재보다 3시간 이상 이전일 수 없다
        assertThat(parsed).isAfter(before.minusHours(3).minusSeconds(1))
    }

    @Test
    fun `단기 tmef 목록은 언제 수집해도 tmfc 다음 시각부터 1시간 간격으로 발표별 마지막 자정에 끝난다`() {
        // 이틀(연말 경계 포함)을 10분 간격으로
        (0 until 48 * 6).map { LocalDateTime.of(2026, 12, 30, 0, 0).plusMinutes(it * 10L) }.forEach { now ->
            val tmfc = LocalDateTime.parse(ForecastTimeUtil.getTMFCTimeForShort(now), shortFmt)
            val times = ForecastTimeUtil.getTMEFTimesForShortForecast(now).map { LocalDateTime.parse(it, shortFmt) }

            assertThat(times.first()).`as`("수집 시각 %s", now).isEqualTo(tmfc.plusHours(1))
            times.zipWithNext().forEach { (a, b) -> assertThat(b).isEqualTo(a.plusHours(1)) }
            val days = if (tmfc.hour in setOf(2, 5, 8, 11, 14)) 3L else 4L
            assertThat(times.last()).`as`("수집 시각 %s", now).isEqualTo(tmfc.toLocalDate().plusDays(days).atStartOfDay())
        }
    }

    @Test
    fun `발표 직전 시간대에도 다음 발표의 목록을 요청하지 않는다`() {
        // 16:30 → 14시 발표. 예전에는 17시 발표의 목록(18시~12/5 00시)을 요청했다
        val now = LocalDateTime.of(2026, 12, 1, 16, 30)
        assertThat(ForecastTimeUtil.getTMFCTimeForShort(now)).isEqualTo("2026120114")
        val list = ForecastTimeUtil.getTMEFTimesForShortForecast(now)
        assertThat(list.first()).isEqualTo("2026120115")
        assertThat(list.last()).isEqualTo("2026120400")
    }
}
