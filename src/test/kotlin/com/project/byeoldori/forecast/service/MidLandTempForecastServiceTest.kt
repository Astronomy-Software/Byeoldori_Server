package com.project.byeoldori.forecast.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.project.byeoldori.forecast.api.WeatherData
import com.project.byeoldori.forecast.dto.MidForecastResponseDTO
import com.project.byeoldori.forecast.dto.MidTempForecastResponseDTO
import com.project.byeoldori.forecast.entity.MidForecast
import com.project.byeoldori.forecast.entity.MidTempForecast
import com.project.byeoldori.forecast.repository.MidForecastRepository
import com.project.byeoldori.forecast.repository.MidTempForecastRepository
import com.project.byeoldori.forecast.utils.forecasts.MidForecastParser
import com.project.byeoldori.forecast.utils.forecasts.MidTempForecastParser
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager
import org.springframework.test.context.ActiveProfiles
import reactor.core.publisher.Mono
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 중기 육상(MidForecastService)·기온(MidTempForecastService) 서비스. 실제 JPA(H2)로 저장·중복 제외·24시간 정리를 본다.
 * 운영 스케줄러는 지금 deleteOldForecasts 만 부르지만(수집은 MidCombinedForecastService), 정리 기준이 틀리면
 * 표가 계속 커지거나 막 받은 행이 지워진다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class MidLandTempForecastServiceTest @Autowired constructor(
    private val em: TestEntityManager,
    private val landRepo: MidForecastRepository,
    private val tempRepo: MidTempForecastRepository,
) {
    private val weatherData = mock(WeatherData::class.java)
    private val landParser = mock(MidForecastParser::class.java)
    private val tempParser = mock(MidTempForecastParser::class.java)
    private val mapper: ObjectMapper = jacksonObjectMapper()
    private val land by lazy { MidForecastService(weatherData, landParser, landRepo, mapper) }
    private val temp by lazy { MidTempForecastService(weatherData, tempParser, tempRepo, mapper) }

    private fun landRow(reg: String, tmEf: String, tmFc: String = "202612071800", id: Long = 0) =
        MidForecast(id = id, regId = reg, tmFc = tmFc, tmEf = tmEf, sky = "WB01", pre = "WB00", rnSt = 10)

    private fun tempRow(reg: String, tmEf: String, tmFc: String = "202612071800", id: Long = 0) =
        MidTempForecast(id = id, regId = reg, tmFc = tmFc, tmEf = tmEf, min = -3, max = 6)

    private fun age(table: String, id: Long, hours: Long) {
        em.entityManager.createNativeQuery("UPDATE $table SET created_at = ? WHERE id = ?")
            .setParameter(1, LocalDateTime.now().minusHours(hours)).setParameter(2, id).executeUpdate()
    }

    @Test
    fun `육상 - 같은 발표·대상·지역 행은 다시 넣지 않고, 들어온 id 는 무시해 기존 행을 덮지 않는다`() {
        val existing = landRepo.save(landRow("11B00000", "202612100000"))
        em.flush()

        // 같은 키 1건 + 새 키 2건(그중 하나는 기존 행 id 를 달고 옴)
        val saved = land.saveAll(
            listOf(
                landRow("11B00000", "202612100000"),
                landRow("11D10000", "202612100000", id = existing.id),
                landRow("11B00000", "202612110000"),
            )
        )
        em.flush(); em.clear()

        assertThat(saved.map { it.regId to it.tmEf }).containsExactly("11D10000" to "202612100000", "11B00000" to "202612110000")
        val all = landRepo.findAll()
        assertThat(all).hasSize(3)
        // 기존 행은 그대로(지역이 바뀌지 않음)
        assertThat(all.first { it.id == existing.id }.regId).isEqualTo("11B00000")
        // 저장할 게 없으면 빈 목록
        assertThat(land.saveAll(listOf(landRow("11B00000", "202612100000")))).isEmpty()
    }

    @Test
    fun `기온 - 같은 키는 건너뛰고 새 행만 저장한다`() {
        tempRepo.save(tempRow("11B10101", "202612100000"))
        em.flush()

        val saved = temp.saveAll(listOf(tempRow("11B10101", "202612100000"), tempRow("11B10101", "202612110000", id = 77)))

        assertThat(saved).containsExactly(MidTempForecastResponseDTO("11B10101", "202612071800", "202612110000", -3, 6))
        assertThat(tempRepo.count()).isEqualTo(2)
    }

    @Test
    fun `24시간 지난 행만 지운다(막 받은 행은 남긴다)`() {
        val oldLand = landRepo.save(landRow("11B00000", "202612050000"))
        val freshLand = landRepo.save(landRow("11B00000", "202612100000"))
        val oldTemp = tempRepo.save(tempRow("11B10101", "202612050000"))
        val freshTemp = tempRepo.save(tempRow("11B10101", "202612100000"))
        val borderTemp = tempRepo.save(tempRow("11B10101", "202612110000"))
        em.flush()
        age("mid_forecast", oldLand.id, 25)
        age("mid_temp_forecast", oldTemp.id, 25)
        age("mid_temp_forecast", borderTemp.id, 23)
        em.clear()

        land.deleteOldForecasts()
        temp.deleteOldForecasts()
        em.flush(); em.clear()

        assertThat(landRepo.findAll().map { it.id }).containsExactly(freshLand.id)
        assertThat(tempRepo.findAll().map { it.id }).containsExactlyInAnyOrder(freshTemp.id, borderTemp.id)
    }

    @Test
    fun `수집은 지난 24시간 발표 창으로 요청하고, 파싱한 전체를 JSON 으로 돌려주며 새 행만 저장한다`() {
        val windows = mutableListOf<Pair<String, String>>()
        `when`(weatherData.fetchMidLandForecast(anyString(), anyString())).thenAnswer { inv ->
            windows += inv.getArgument<String>(0) to inv.getArgument<String>(1)
            Mono.just("LAND-RAW")
        }
        `when`(weatherData.fetchMidTemperatureForecast(anyString(), anyString())).thenAnswer { inv ->
            windows += inv.getArgument<String>(0) to inv.getArgument<String>(1)
            Mono.just("TEMP-RAW")
        }
        landRepo.save(landRow("11B00000", "202612100000"))
        em.flush()
        `when`(landParser.parse("LAND-RAW")).thenReturn(listOf(landRow("11B00000", "202612100000"), landRow("11B00000", "202612110000")))
        `when`(tempParser.parse("TEMP-RAW")).thenReturn(listOf(tempRow("11B10101", "202612100000")))

        val landJson = land.fetchParseSaveAndRespond().block()!!
        val tempJson = temp.fetchParseSaveAndRespond().block()!!

        // 응답은 파싱한 전체(이미 있던 행 포함)
        assertThat(mapper.readValue<List<MidForecastResponseDTO>>(landJson).map { it.tmEf }).containsExactly("202612100000", "202612110000")
        assertThat(mapper.readValue<List<MidTempForecastResponseDTO>>(tempJson).single().min).isEqualTo(-3)
        assertThat(landRepo.count()).isEqualTo(2)
        assertThat(tempRepo.count()).isEqualTo(1)

        val fmt = DateTimeFormatter.ofPattern("yyyyMMddHH")
        assertThat(windows).hasSize(2).allSatisfy { (from, to) ->
            assertThat(Duration.between(LocalDateTime.parse(from + "00", DateTimeFormatter.ofPattern("yyyyMMddHHmm")),
                LocalDateTime.parse(to + "00", DateTimeFormatter.ofPattern("yyyyMMddHHmm")))).isEqualTo(Duration.ofHours(24))
            assertThat(to).hasSize(10)
            assertThat(LocalDateTime.parse(to + "00", DateTimeFormatter.ofPattern("yyyyMMddHHmm")))
                .isBetween(LocalDateTime.now().minusHours(1), LocalDateTime.now())
            assertThat(fmt.parse(from)).isNotNull()
        }
    }

    @Test
    fun `기상청 응답이 비면(Mono empty) 아무것도 저장하지 않는다`() {
        `when`(weatherData.fetchMidLandForecast(anyString(), anyString())).thenReturn(Mono.empty())
        assertThat(land.fetchParseSaveAndRespond().block()).isNull()
        assertThat(landRepo.count()).isZero()
    }
}
