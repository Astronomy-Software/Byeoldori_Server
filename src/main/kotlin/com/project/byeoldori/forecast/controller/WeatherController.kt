package com.project.byeoldori.forecast.controller

import com.project.byeoldori.common.web.ApiResponse
import com.project.byeoldori.forecast.dto.*
import com.project.byeoldori.forecast.service.*
import io.swagger.v3.oas.annotations.Operation
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

/**
 * 앱·웹은 기기의 현재 위치로 이 API 를 부른다. 요청 좌표는 개인 위치정보라 로그에 남기지 않는다
 * (요청 수·지연은 HTTP 메트릭으로 본다).
 */
@RestController
@RequestMapping("/weather")
class WeatherController(
    private val foreCastService: ForeCastService,
    private val midCombinedForecastService: MidCombinedForecastService,
) {

    @Operation(
        summary = "실황 날씨 조회",
        description = "현재 시각의 실황 기상 데이터(기온, 풍향, 풍속, 강수형태, 강수량, 습도, 하늘상태)와 관측 적합도를 반환합니다."
    )
    @GetMapping("/live")
    fun getLiveWeather(
        @RequestParam lat: Double,
        @RequestParam lon: Double,
    ): ResponseEntity<ApiResponse<LiveForecastResponseDTO>> {
        return ResponseEntity.ok(ApiResponse.ok(foreCastService.getLiveWeather(lat, lon)))
    }

    @GetMapping("/ForecastData")
    fun getForecastData(
        @RequestParam lat: Double,
        @RequestParam lon: Double,
    ): ForecastResponseDTO {
        return foreCastService.getForecastDataByLocation(lat, lon)
    }

    @Operation(
        summary = "날씨 예보 요약",
        description = "현재 관측 적합도, 하늘 상태, 기온, 다음 관측 적합 시각을 요약하여 반환합니다."
    )
    @GetMapping("/summary")
    fun getSummary(
        @RequestParam lat: Double,
        @RequestParam lon: Double
    ): ResponseEntity<ApiResponse<WeatherSummaryDto>> {
        return ResponseEntity.ok(ApiResponse.ok(foreCastService.getWeatherSummary(lat, lon)))
    }
}