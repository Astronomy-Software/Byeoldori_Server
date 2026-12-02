package com.project.byeoldori.forecast.service

import com.project.byeoldori.common.web.OutOfServiceAreaException
import com.project.byeoldori.forecast.dto.*
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import com.project.byeoldori.forecast.utils.region.GeoBounds
import com.project.byeoldori.forecast.utils.region.RegionMapper
import com.project.byeoldori.forecast.utils.score.WeatherScoreCalculator
import com.project.byeoldori.forecast.utils.score.LightPollution
import latLonToGrid
import org.springframework.stereotype.Service

@Service
class ForeCastService(
    private val ultraGridForecastService: UltraGridForecastService,
    private val shortGridForecastService: ShortGridForecastService,
    private val liveGridForecastService: LiveGridForecastService,
    private val midCombinedForecastService: MidCombinedForecastService,
    private val weatherScoreCalculator: WeatherScoreCalculator,
    private val lightPollution: LightPollution
) {
    fun getForecastDataByLocation(
        latitude: Double,
        longitude: Double,
        now: LocalDateTime = LocalDateTime.now(),
    ): ForecastResponseDTO {
        // 1) 위경도 -> 격자x 좌표 변환
        val (x, y) = toGridInServiceArea(latitude, longitude)

        // 1-2) 위경도 -> 좌표로 변환 후 시 지역 코드로 매핑
        val siRegId = RegionMapper.getSiByLatLon(latitude, longitude) ?: "UNKNOWN"

        // 2) 초단기, 단기 예보. 지금 정시보다 이른 시각은 뺀다.
        // 기상청 응답 지연으로 수집이 계속 실패하면 메모리의 격자가 그대로 남아, 이미 지난 시각이 응답에 섞여 나갔다(2026-12-02 오전).
        val currentHour = now.withMinute(0).withSecond(0).withNano(0).format(TMEF_FORMAT)
        // 단, 초단기가 모두 지난 시각이면 가장 최근 1개는 남긴다. 앱은 초단기 첫 항목을 "현재 날씨"로 쓰므로 비면 오류 문구가 뜬다.
        // 그 항목의 tmef·tmfc 로 지난 값임을 알 수 있다.
        val ultraAll = ultraGridForecastService.getAllUltraTMEFDataForCell(x, y)
        val ultraForecast: List<UltraForecastResponseDTO> = ultraAll.filter { it.tmef >= currentHour }
            .ifEmpty { listOfNotNull(ultraAll.maxByOrNull { it.tmef }) }
        val shortForecast: List<ShortForecastResponseDTO> = shortGridForecastService.getAllShortTMEFDataForCell(x, y)
            .filter { it.tmef >= currentHour }

        // 3) 중기 예보 조회 (siRegId 기준으로 DB에서 직접 조회)
        val midCombinedForecast = midCombinedForecastService.findBySiRegId(siRegId)

        // 4) 광공해 점수
        val lightScore = lightPollution.getLightPollutionScore(latitude, longitude)

        // 5) 예보별 관측적합도
        val ultraScored = ultraForecast.map { u ->
            val s = weatherScoreCalculator.suitabilityForUltra(u, lightScore)
            u.copy(suitability = s.total) }
        val shortScored = shortForecast.map { srt ->
            val s = weatherScoreCalculator.suitabilityForShort(srt, lightScore, latitude, longitude)
            srt.copy(suitability = s.total) }
        val midScored   = midCombinedForecast.map { m ->
            val s = weatherScoreCalculator.suitabilityForMid(m, lightScore, latitude, longitude)
            m.copy(suitability = s.total) }

        return ForecastResponseDTO(ultraScored, shortScored, midScored)
    }

    fun getLiveWeather(latitude: Double, longitude: Double): LiveForecastResponseDTO {
        val (x, y) = toGridInServiceArea(latitude, longitude)
        val lightScore = lightPollution.getLightPollutionScore(latitude, longitude)
        val live = liveGridForecastService.getLiveDataForCell(x, y)
            ?: LiveForecastResponseDTO(null, null, null, null, null, null, null)
        val ultraDto = UltraForecastResponseDTO(
            tmef = "", t1h = live.t1h, vec = live.vec, wsd = live.wsd,
            pty = live.pty, rn1 = live.rn1, reh = live.reh, sky = live.sky
        )
        val score = weatherScoreCalculator.suitabilityForUltra(ultraDto, lightScore)
        return live.copy(suitability = score.total)
    }

    // GeoBounds 박스 남동쪽 모서리(예: 33.0, 132.0)는 기상청 격자 x 범위(1~149) 밖이라 latLonToGrid 가
    // IllegalArgumentException 을 던져 500 이 됐다. 격자 밖도 서비스 지역 밖(418)으로 응답한다.
    private fun toGridInServiceArea(latitude: Double, longitude: Double): Pair<Int, Int> {
        if (!GeoBounds.isInKorea(latitude, longitude)) throw OutOfServiceAreaException()
        return try {
            latLonToGrid(latitude, longitude)
        } catch (e: IllegalArgumentException) {
            throw OutOfServiceAreaException()
        }
    }

    fun getWeatherSummary(latitude: Double, longitude: Double): WeatherSummaryDto {
        val full = getForecastDataByLocation(latitude, longitude)
        val fmt = DateTimeFormatter.ofPattern("yyyyMMddHHmm")
        val now = LocalDateTime.now()
        val nowStr = now.format(fmt)

        // 현재 이후 단기 예보 중 가장 가까운 시간대
        val current = full.shortForecastResponse
            .filter { it.tmef >= nowStr }
            .minByOrNull { it.tmef }
            ?: full.ultraForecastResponse
                .filter { it.tmef >= nowStr }
                .minByOrNull { it.tmef }
                ?.let { u ->
                    ShortForecastResponseDTO(
                        tmef = u.tmef, tmp = u.t1h, tmx = null, tmn = null,
                        vec = u.vec?.toFloat(), wsd = u.wsd, sky = u.sky,
                        pty = u.pty, pop = null, pcp = null, sno = null, reh = u.reh,
                        suitability = u.suitability
                    )
                }

        val skyText = when (current?.sky) {
            1 -> "맑음"; 2 -> "구름조금"; 3 -> "구름많음"; 4 -> "흐림"; else -> "정보없음"
        }

        // 다음 관측 적합 시각: 단기 또는 초단기에서 suitability >= 70 인 첫 번째 미래 시각
        val goodShort = full.shortForecastResponse
            .filter { it.tmef > nowStr && it.suitability >= 70 }
            .minByOrNull { it.tmef }?.tmef
        val goodUltra = full.ultraForecastResponse
            .filter { it.tmef > nowStr && it.suitability >= 70 }
            .minByOrNull { it.tmef }?.tmef
        val nextGoodTime = when {
            goodUltra != null && (goodShort == null || goodUltra < goodShort) -> goodUltra
            else -> goodShort
        }

        return WeatherSummaryDto(
            suitability = current?.suitability ?: 0,
            sky = skyText,
            temperature = current?.tmp,
            nextGoodTime = nextGoodTime
        )
    }

    private companion object {
        val TMEF_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmm")
    }
}