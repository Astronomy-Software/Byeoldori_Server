package com.project.byeoldori.forecast.controller

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.common.web.ApiResponseWrapperAdvice
import com.project.byeoldori.common.web.GlobalExceptionHandler
import com.project.byeoldori.forecast.service.ForeCastService
import com.project.byeoldori.forecast.service.LiveGridForecastService
import com.project.byeoldori.forecast.service.MidCombinedForecastService
import com.project.byeoldori.forecast.service.ShortGridForecastService
import com.project.byeoldori.forecast.service.UltraGridForecastService
import com.project.byeoldori.forecast.utils.score.AstroCalculator
import com.project.byeoldori.forecast.utils.score.LightPollution
import com.project.byeoldori.forecast.utils.score.WeatherScoreCalculator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/**
 * /weather/live·/ForecastData·/summary 입력 검증과 응답 봉투.
 * 컨트롤러와 ForeCastService(좌표 검사)는 실제로 두고 격자 캐시 서비스만 mock 으로 둔다.
 * - lat/lon 누락·숫자가 아님 → 400(고정 메시지).
 * - 한국 밖·NaN·무한대·격자 범위 밖(박스 남동쪽 모서리) → 418 OUT_OF_SERVICE_AREA(500 이 아님). 격자 캐시는 조회하지 않는다.
 * - 정상 좌표는 200 이고 ApiResponse 봉투(success=true, data)로 나간다. /ForecastData 도 봉투로 감싼다.
 */
class WeatherControllerTest {

    private val ultra = mock(UltraGridForecastService::class.java)
    private val short = mock(ShortGridForecastService::class.java)
    private val live = mock(LiveGridForecastService::class.java)
    private val mid = mock(MidCombinedForecastService::class.java)
    private val foreCastService = ForeCastService(
        ultra, short, live, mid, WeatherScoreCalculator(mock(AstroCalculator::class.java)), mock(LightPollution::class.java)
    )
    private val mvc = MockMvcBuilders.standaloneSetup(WeatherController(foreCastService, mid))
        .setControllerAdvice(GlobalExceptionHandler(), ApiResponseWrapperAdvice())
        .build()
    private val objectMapper = ObjectMapper()

    private val paths = listOf("/weather/live", "/weather/ForecastData", "/weather/summary")

    private fun call(path: String, vararg params: Pair<String, String>): MockHttpServletResponse =
        mvc.perform(get(path).apply { params.forEach { (k, v) -> param(k, v) } })
            .andReturn().response.also { it.characterEncoding = "UTF-8" }

    private fun MockHttpServletResponse.json(): JsonNode = objectMapper.readTree(contentAsByteArray)

    @Test
    fun `lat·lon 이 없거나 숫자가 아니면 400 과 고정 메시지`() {
        for (path in paths) {
            listOf(
                call(path),
                call(path, "lat" to "37.5"),
                call(path, "lon" to "127.0"),
                call(path, "lat" to "abc", "lon" to "127.0"),
                call(path, "lat" to "37.5", "lon" to ""),
            ).forEach { res ->
                assertThat(res.status).`as`(path).isEqualTo(400)
                assertThat(res.json()["success"].asBoolean()).isFalse()
                assertThat(res.json()["message"].asText()).isEqualTo("요청 값이 올바르지 않습니다.")
            }
        }
        verify(live, never()).getLiveDataForCell(anyInt(), anyInt())
        verify(ultra, never()).getAllUltraTMEFDataForCell(anyInt(), anyInt())
    }

    @Test
    fun `한국 밖·NaN·무한대·격자 범위 밖 좌표는 418 서비스 지역 밖이고 격자 캐시를 조회하지 않는다`() {
        val outside = listOf(
            "0" to "0",
            "35.0" to "140.0",       // 일본
            "NaN" to "127.0",
            "37.5" to "Infinity",
            "-37.5" to "127.0",
            "33.0" to "132.0",       // GeoBounds 박스 안이지만 기상청 격자 x 범위 밖
        )
        for (path in paths) {
            for ((lat, lon) in outside) {
                val res = call(path, "lat" to lat, "lon" to lon)
                assertThat(res.status).`as`("$path lat=$lat lon=$lon").isEqualTo(418)
                assertThat(res.json()["success"].asBoolean()).isFalse()
                assertThat(res.json()["message"].asText()).contains("한국 내 좌표만 지원합니다")
            }
        }
        verify(live, never()).getLiveDataForCell(anyInt(), anyInt())
        verify(ultra, never()).getAllUltraTMEFDataForCell(anyInt(), anyInt())
        verify(short, never()).getAllShortTMEFDataForCell(anyInt(), anyInt())
    }

    @Test
    fun `정상 좌표의 실황은 200 이고 서울은 격자 60·127 을 조회한다(캐시가 비어도 500 이 아님)`() {
        val res = call("/weather/live", "lat" to "37.5665", "lon" to "126.9780")

        assertThat(res.status).isEqualTo(200)
        assertThat(res.json()["success"].asBoolean()).isTrue()
        assertThat(res.json()["data"]["suitability"].asInt()).isEqualTo(0)
        verify(live).getLiveDataForCell(60, 127)
    }

    @Test
    fun `정상 좌표의 예보·요약도 200 이고 ApiResponse 봉투로 나간다`() {
        val forecast = call("/weather/ForecastData", "lat" to "37.5665", "lon" to "126.9780")
        val summary = call("/weather/summary", "lat" to "35.1796", "lon" to "129.0756")

        assertThat(forecast.status).isEqualTo(200)
        assertThat(forecast.json()["success"].asBoolean()).isTrue()
        assertThat(forecast.json()["data"].has("ultraForecastResponse")).isTrue()
        assertThat(summary.status).isEqualTo(200)
        assertThat(summary.json()["success"].asBoolean()).isTrue()
        verify(ultra).getAllUltraTMEFDataForCell(60, 127)
        verify(short).getAllShortTMEFDataForCell(98, 76)
    }
}
