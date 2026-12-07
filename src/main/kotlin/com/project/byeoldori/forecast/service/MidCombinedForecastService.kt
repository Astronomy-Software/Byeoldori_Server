package com.project.byeoldori.forecast.service

import com.project.byeoldori.common.exception.InternalServerException
import com.project.byeoldori.forecast.api.WeatherData
import com.project.byeoldori.forecast.dto.MidCombinedForecastDTO
import com.project.byeoldori.forecast.entity.*
import com.project.byeoldori.forecast.utils.forecasts.MidForecastParser
import com.project.byeoldori.forecast.utils.forecasts.MidTempForecastParser
import com.project.byeoldori.forecast.utils.region.RegionMapper
import com.project.byeoldori.forecast.repository.MidCombinedForecastRepository
import com.project.byeoldori.forecast.utils.logging.LogMessages
import org.slf4j.LoggerFactory
import org.springframework.cache.annotation.CacheEvict
import org.springframework.cache.annotation.Cacheable
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import com.project.byeoldori.forecast.utils.forecasts.ForecastTimeUtil
import java.time.Duration
import java.time.LocalDateTime

@Service
class MidCombinedForecastService(
    private val midForecastParser: MidForecastParser,
    private val midTempForecastParser: MidTempForecastParser,
    private val combinedForecastRepository: MidCombinedForecastRepository,
    private val weatherData: WeatherData,
    // 저장 단계만 묶는 트랜잭션(없으면 트랜잭션 없이 저장 — 단위 테스트용)
    transactionManager: PlatformTransactionManager? = null,
) {

    private val logger = LoggerFactory.getLogger(this::class.java)
    private val saveTx: TransactionTemplate? = transactionManager?.let { TransactionTemplate(it) }
    // 기상청 요청 하나를 기다리는 상한(테스트에서 줄인다)
    internal var kmaCallTimeout: Duration = KMA_CALL_TIMEOUT

    /**
     * 기상청 호출 두 건은 트랜잭션 밖에서 시간 상한을 두고 기다리고, 저장만 짧은 트랜잭션으로 묶는다.
     * 예전에는 메서드 전체가 트랜잭션이라 기상청이 느리면 DB 커넥션을 최대 약 2분 쥐었다.
     * 저장이 커밋된 뒤 메서드가 끝나므로 캐시도 커밋 뒤에 비워진다(커밋 전에 비우면 옛 값이 다시 캐시될 수 있었다).
     */
    @CacheEvict(value = ["midForecast"], allEntries = true)
    fun fetchAndSaveFromApi(): String {
        // 최근 24시간 발표분(06시·18시 중 직전 것이 항상 포함)을 받는다. 두 발표분이 함께 와도 저장은 (tmFc, tmEf, siRegId) upsert 이고
        // 조회는 tmEf 별 최신 발표만 쓰므로 그대로 된다.
        val (tmfc1, tmfc2) = ForecastTimeUtil.getMidForecastTmfcWindow()
        val landResponse = weatherData.fetchMidLandForecast(tmfc1, tmfc2).block(kmaCallTimeout)
            ?: throw InternalServerException("기상청 중기 육상 예보 API 호출에 실패했습니다.")
        val tempResponse = weatherData.fetchMidTemperatureForecast(tmfc1, tmfc2).block(kmaCallTimeout)
            ?: throw InternalServerException("기상청 중기 기온 예보 API 호출에 실패했습니다.")

        val landList = midForecastParser.parse(landResponse)
        val tempList = midTempForecastParser.parse(tempResponse)

        val combinedList = mergeForecasts(landList, tempList)
        // 병합 결과가 비면(도 코드가 하나도 매핑되지 않음) 저장할 게 없으므로 성공으로 끝내지 않고 재시도하게 한다
        check(combinedList.isNotEmpty()) {
            "중기 예보 병합 결과가 비어 있습니다. (육상 ${landList.size}행, 기온 ${tempList.size}행, 육상 regId: ${landList.map { it.regId }.distinct().take(5)})"
        }
        // saveAll 을 this 로 부르면(자기 호출) @Transactional 이 적용되지 않으므로 템플릿으로 묶는다
        if (saveTx != null) saveTx.executeWithoutResult { saveAll(combinedList) } else saveAll(combinedList)

        return "기상청 API에서 데이터 수집 후 병합 및 저장 완료 (${combinedList.size}건)"
    }

    fun mergeForecasts(
        landList: List<MidForecast>,
        tempList: List<MidTempForecast>
    ): List<MidCombinedForecast> {

        // 기온 예보는 00시(TMEf = xxxx0000)만 존재 → 이를 기준으로 병합
        val tempMap = tempList
            .filter { it.tmEf.endsWith("0000") }
            .associateBy { Pair(it.tmEf, it.regId) } // (tmEf, siRegId) → MidTempForecast

        return landList.mapNotNull { land ->
            // 육상 예보는 도(regId) 기준 → 해당 도에 속하는 모든 시 리스트 조회
            val siList = RegionMapper.getSiListByDo(land.regId) ?: return@mapNotNull null

            // 시 단위로 반복하여 병합 예보 생성
            siList.mapNotNull { siRegId ->
                // 육상 예보의 날짜 (tmEf) 기반으로 00시 기온 참조
                val forecastDate = land.tmEf.substring(0, 8) + "0000"
                val temp = tempMap[Pair(forecastDate, siRegId)]

                MidCombinedForecast(
                    tmFc = land.tmFc,
                    tmEf = land.tmEf,
                    doRegId = land.regId,
                    siRegId = siRegId,
                    sky = land.sky,
                    pre = land.pre,
                    rnSt = land.rnSt,
                    min = temp?.min, // 없으면 null
                    max = temp?.max
                )
            }
        }.flatten()
    }

    @Transactional
    fun saveAll(forecastList: List<MidCombinedForecast>) {
        forecastList.forEach { forecast ->
            val existing = combinedForecastRepository
                .findByTmFcAndTmEfAndSiRegId(forecast.tmFc, forecast.tmEf, forecast.siRegId)

            if (existing != null) {
                combinedForecastRepository.delete(existing)
                // IDENTITY 키 save 는 INSERT 를 즉시 실행하지만 delete 는 flush 까지 미뤄진다.
                // 먼저 flush 하지 않으면 옛 행이 남은 채 같은 (tm_fc, tm_ef, si_reg_id) 를 넣어 유니크 키 충돌로 전체가 롤백된다.
                combinedForecastRepository.flush()
                logger.info(
                    String.format(LogMessages.DELETE_FORECAST, forecast.tmFc, forecast.tmEf, forecast.siRegId)
                )
            }

            combinedForecastRepository.save(forecast)
            logger.info(
                String.format(LogMessages.SAVE_FORECAST, forecast.tmFc, forecast.tmEf, forecast.siRegId)
            )
        }
    }

    @Transactional
    fun deleteOldForecasts(now: LocalDateTime = LocalDateTime.now()) {
        val cutoffTime = now.minusHours(24)
        // 그사이 수집이 모두 실패해(기상청 504 등) 새로 저장한 묶음이 없으면 지우지 않는다.
        // 지우면 다음 수집이 성공할 때까지 중기 예보가 통째로 빈다(11/20 06:10 수집 실패 → 18:35 삭제 위험).
        if (!combinedForecastRepository.existsByCreatedAtGreaterThanEqual(cutoffTime)) {
            logger.warn("최근 24시간 안에 새로 저장한 중기 예보가 없어 이전 예보를 지우지 않고 유지합니다")
            return
        }
        combinedForecastRepository.deleteByCreatedAtBefore(cutoffTime)
    }

    @Transactional(readOnly = true)
    fun count(): Long = combinedForecastRepository.count()

    /** 해당 발표시각(tmFc, yyyyMMddHHmm)의 중기 예보가 이미 저장돼 있는지(당일 발표분을 받았으면 추가 수집을 건너뛴다). */
    @Transactional(readOnly = true)
    fun hasIssue(tmFc: String): Boolean = combinedForecastRepository.existsByTmFc(tmFc)

    /** 최근 24시간 안에 저장한 중기 예보가 있는지(기동 시 수집을 보충할지 판단용, 정리 가드와 같은 기준). */
    @Transactional(readOnly = true)
    fun hasFreshData(now: LocalDateTime = LocalDateTime.now()): Boolean =
        combinedForecastRepository.existsByCreatedAtGreaterThanEqual(now.minusHours(24))

    @Transactional(readOnly = true)
    fun findAll(): List<MidCombinedForecastDTO> {
        return combinedForecastRepository.findAll().map { toDto(it) }
    }

    @Cacheable("midForecast", key = "#siRegId")
    @Transactional(readOnly = true)
    fun findBySiRegId(siRegId: String): List<MidCombinedForecastDTO> {
        // 수집은 12시간마다, 정리는 24시간 지난 행만 하므로 06시·18시 발표분이 함께 남는다.
        // 같은 tmEf 가 옛 발표와 새 발표로 두 번 나가지 않도록 tmEf 별로 최신 발표 하나만 남기고 tmEf 순으로 돌려준다.
        // (최신 발표에 없는 날짜는 직전 발표 값을 그대로 쓴다)
        return combinedForecastRepository.findBySiRegIdOrderByTmEfAscTmFcDesc(siRegId)
            .distinctBy { it.tmEf }
            .map { toDto(it) }
    }

    companion object {
        // 기상청 요청 하나의 상한: 연결 10초 + 응답 60초(WebClientConfig) + 여유 5초. 넘기면 예외 → 스케줄러가 재시도한다.
        val KMA_CALL_TIMEOUT: Duration = Duration.ofSeconds(75)
    }

    private fun toDto(forecast: MidCombinedForecast) = MidCombinedForecastDTO(
        tmFc = forecast.tmFc,
        tmEf = forecast.tmEf,
        doRegId = forecast.doRegId,
        siRegId = forecast.siRegId,
        sky = forecast.sky,
        pre = forecast.pre,
        rnSt = forecast.rnSt,
        min = forecast.min,
        max = forecast.max
    )
}