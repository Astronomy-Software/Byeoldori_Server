package com.project.byeoldori.forecast.utils.score

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * AstroCalculator 순수 천문 계산 검증 (Spring 컨텍스트 불필요).
 * 기준 신월: 2000-01-06 18:14 UTC, 평균 삭망월 29.53058867일.
 */
class AstroCalculatorTest {

    private val calc = AstroCalculator()
    private val utc = ZoneOffset.UTC

    @Test
    fun `조도 비율은 항상 0과 1 사이이다`() {
        val samples = listOf(
            LocalDateTime.of(2024, 1, 1, 0, 0),
            LocalDateTime.of(2024, 3, 15, 12, 0),
            LocalDateTime.of(2024, 7, 20, 6, 30),
            LocalDateTime.of(2025, 12, 31, 23, 59)
        )
        samples.forEach { dt ->
            val f = calc.getMoonIlluminatedFraction(dt, utc)
            assertThat(f).`as`("조도(%s)", dt).isBetween(0.0, 1.0)
        }
    }

    @Test
    fun `신월 시점의 조도는 0에 가깝다`() {
        val newMoon = LocalDateTime.of(2000, 1, 6, 18, 14)
        val f = calc.getMoonIlluminatedFraction(newMoon, utc)
        assertThat(f).isCloseTo(0.0, org.assertj.core.data.Offset.offset(0.01))
    }

    @Test
    fun `반 삭망월 뒤 보름 시점의 조도는 1에 가깝다`() {
        // 신월 + (29.53058867/2)일 ≈ 21262분 → 보름
        val fullMoon = LocalDateTime.of(2000, 1, 6, 18, 14).plusMinutes(21262)
        val f = calc.getMoonIlluminatedFraction(fullMoon, utc)
        assertThat(f).isCloseTo(1.0, org.assertj.core.data.Offset.offset(0.01))
    }

    @Test
    fun `달의 고도는 -90도에서 90도 범위 안에 있다`() {
        // 서울 좌표
        val lat = 37.5665
        val lon = 126.9780
        val samples = listOf(
            LocalDateTime.of(2024, 1, 1, 0, 0),
            LocalDateTime.of(2024, 6, 21, 12, 0),
            LocalDateTime.of(2025, 9, 10, 21, 0)
        )
        samples.forEach { dt ->
            val alt = calc.getMoonAltitude(dt, lat, lon, utc)
            assertThat(alt).`as`("고도(%s)", dt).isBetween(-90.0, 90.0)
        }
    }

    // 태양 고도(도) — 천문력의 저정밀 태양 위치식(오차 0.1° 안쪽). 달 계산과 독립된 기준값으로만 쓴다.
    private fun sunAltitude(dt: LocalDateTime, lat: Double, lon: Double): Double {
        val n = dt.toInstant(utc).toEpochMilli() / 86_400_000.0 + 2440587.5 - 2451545.0
        val rad = Math.PI / 180.0
        val g = (357.528 + 0.9856003 * n) * rad
        val lambda = (280.460 + 0.9856474 * n + 1.915 * Math.sin(g) + 0.020 * Math.sin(2 * g)) * rad
        val eps = (23.439 - 0.0000004 * n) * rad
        val ra = Math.atan2(Math.cos(eps) * Math.sin(lambda), Math.cos(lambda))
        val dec = Math.asin(Math.sin(eps) * Math.sin(lambda))
        val ha = (280.46061837 + 360.98564736629 * n + lon) * rad - ra
        return Math.asin(Math.sin(dec) * Math.sin(lat * rad) + Math.cos(dec) * Math.cos(lat * rad) * Math.cos(ha)) / rad
    }

    @Test
    fun `개기일식 순간에는 달 고도가 태양 고도와 거의 같다(달 위치식의 기준일 검증)`() {
        // 개기일식이 보인 곳·시각에는 달이 태양을 가리므로 두 고도가 같아야 한다.
        // 궤도 요소의 일수 기준(1999-12-31 0h UT)을 J2000.0 으로 잘못 쓰면 달 경도가 약 20° 어긋나 이 검증이 깨진다.
        val cases = listOf(
            Triple(LocalDateTime.of(2024, 4, 8, 18, 42), 32.7767, -96.7970),   // 댈러스
            Triple(LocalDateTime.of(2017, 8, 21, 18, 27), 36.1627, -86.7816),  // 내슈빌
        )
        cases.forEach { (dt, lat, lon) ->
            val moon = calc.getMoonAltitude(dt, lat, lon, utc)
            val sun = sunAltitude(dt, lat, lon)
            assertThat(moon).`as`("달 고도(%s) vs 태양 고도 %.1f", dt, sun).isCloseTo(sun, org.assertj.core.data.Offset.offset(4.0))
        }
    }
}
