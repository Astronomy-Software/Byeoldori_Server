package com.project.byeoldori.forecast.utils.score

import com.project.byeoldori.forecast.dto.ShortForecastResponseDTO
import com.project.byeoldori.forecast.dto.UltraForecastResponseDTO
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 관측 적합도 경계 사례(WeatherScoreCalculatorTest 가 보지 않는 부분).
 * - 광공해 점수가 0~1 밖으로 와도 total 은 0~100 안에 머문다.
 * - 달 점수: 높이 뜬 보름달은 하한 0.2, 낮게(30도 미만) 뜬 같은 달은 0.7 배만 깎인다.
 * - 초단기에서 하늘만 있고 나머지가 없으면 결측이 아니라 빈 요소를 중립으로 계산한다.
 */
class WeatherScoreEdgeCaseTest {

    private val astro = AstroCalculator()
    private val calc = WeatherScoreCalculator(astro)
    private val fmt = DateTimeFormatter.ofPattern("yyyyMMddHHmm")
    private val lat = 37.5665
    private val lon = 126.9780

    private fun short(tmef: String = "202610202100", sky: Int? = 1, pty: Int? = 0, pop: Int? = 0, pcp: Float? = null, wsd: Float? = 1.5f, reh: Int? = 40) =
        ShortForecastResponseDTO(tmef = tmef, tmp = 10, tmx = null, tmn = null, vec = null, wsd = wsd, sky = sky, pty = pty, pop = pop, pcp = pcp, sno = null, reh = reh)

    @Test
    fun `광공해 점수가 범위 밖이어도 total 은 0~100 안이다`() {
        // 모든 조건 최상 + 광공해 5.0 → 원점수 1 초과지만 100 에서 멈춘다
        val best = calc.suitabilityForShort(short(), 5.0, lat, lon)
        assertThat(best.total).isBetween(0, 100)

        // 모든 조건 최악 + 광공해 -50 → 원점수 음수지만 0 에서 멈춘다
        val worst = calc.suitabilityForShort(short(sky = 4, pty = 1, pcp = 3f, wsd = 15f, reh = 99), -50.0, lat, lon)
        assertThat(worst.total).isZero()

        // 중기도 같다
        val mid = com.project.byeoldori.forecast.dto.MidCombinedForecastDTO(
            tmFc = "202610200600", tmEf = "202610231200", doRegId = "11B00000", siRegId = "11B10101",
            sky = "WB04", pre = "WB09", rnSt = 100, min = 5, max = 15,
        )
        assertThat(calc.suitabilityForMid(mid, -50.0, lat, lon).total).isZero()
        assertThat(calc.suitabilityForMid(mid.copy(sky = "WB01", pre = "WB00", rnSt = 0), 50.0, lat, lon).total).isEqualTo(100)
    }

    /** 한 달을 1시간 간격으로 훑어 조명률이 가장 큰 밤 중, 조건에 맞는 고도의 시각을 찾는다. */
    private fun findMoon(altitude: (Double) -> Boolean): LocalDateTime {
        val start = LocalDateTime.of(2026, 10, 1, 0, 0)
        return (0 until 24 * 31).map { start.plusHours(it.toLong()) }
            .filter { astro.getMoonIlluminatedFraction(it) > 0.97 && altitude(astro.getMoonAltitude(it, lat, lon)) }
            .maxBy { astro.getMoonIlluminatedFraction(it) }
    }

    private fun moonScore(t: LocalDateTime) = calc.suitabilityForShort(short(tmef = t.format(fmt)), 0.0, lat, lon).components.moon

    @Test
    fun `높이 뜬 보름달은 하한 0_2 근처까지 깎이고, 낮게 뜬 보름달은 0_7 배만 깎인다`() {
        val high = findMoon { it >= 30 }
        val low = findMoon { it > 0 && it < 30 }

        val highIllum = astro.getMoonIlluminatedFraction(high)
        val lowIllum = astro.getMoonIlluminatedFraction(low)
        assertThat(moonScore(high)).isCloseTo((1.0 - 0.8 * highIllum).coerceAtLeast(0.2), within(1e-9)).isLessThan(0.25)
        assertThat(moonScore(low)).isCloseTo(1.0 - 0.8 * lowIllum * 0.7, within(1e-9)).isBetween(0.4, 0.5)
        // 같은 보름달이면 낮을수록 덜 깎인다
        assertThat(moonScore(low)).isGreaterThan(moonScore(high))
    }

    @Test
    fun `초단기에서 하늘만 있고 나머지가 비면 결측이 아니라 빈 요소를 중립으로 계산한다`() {
        val onlySky = UltraForecastResponseDTO(tmef = "202610202100", t1h = null, vec = null, wsd = null, pty = null, rn1 = null, reh = null, sky = 1)
        assertThat(calc.isUltraNoData(onlySky)).isFalse()

        val s = calc.suitabilityForUltra(onlySky, 0.0)
        assertThat(s.components.precipitation).isEqualTo(1.0)
        assertThat(s.components.wind).isEqualTo(0.5)
        assertThat(s.components.humidity).isEqualTo(0.5)
        // .65 + .20 + .5*.10 + .5*.05 = 0.925 → 0.925^0.97 ≈ 0.927 → 93
        assertThat(s.total).isEqualTo(93)
    }

    @Test
    fun `습도 101 이상은 결측 판정에선 비정상이지만, 다른 값이 유효하면 최저 습도 점수로 계산한다`() {
        val u = UltraForecastResponseDTO(tmef = "202610202100", t1h = 5, vec = 90, wsd = 2.5f, pty = 0, rn1 = 0f, reh = 120, sky = 1)
        assertThat(calc.isUltraNoData(u)).isFalse()
        assertThat(calc.suitabilityForUltra(u, 0.0).components.humidity).isEqualTo(0.18)
    }
}
