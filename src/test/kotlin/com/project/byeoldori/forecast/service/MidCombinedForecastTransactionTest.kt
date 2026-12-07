package com.project.byeoldori.forecast.service

import com.project.byeoldori.forecast.api.WeatherData
import com.project.byeoldori.forecast.entity.MidCombinedForecast
import com.project.byeoldori.forecast.repository.MidCombinedForecastRepository
import com.project.byeoldori.forecast.utils.forecasts.MidForecastParser
import com.project.byeoldori.forecast.utils.forecasts.MidTempForecastParser
import com.project.byeoldori.user.service.NoopTransactionManager
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import reactor.core.publisher.Mono
import java.time.Duration

/**
 * 중기 수집: 기상청 호출 두 건은 트랜잭션(DB 커넥션) 밖에서 시간 상한을 두고 기다리고, 저장만 트랜잭션으로 묶는다.
 * 예전에는 메서드 전체가 트랜잭션이라 기상청이 느리면 커넥션을 최대 약 2분 쥐었고, .block() 에 상한이 없었다.
 */
class MidCombinedForecastTransactionTest {

    private val repo = mock(MidCombinedForecastRepository::class.java)
    private val weatherData = mock(WeatherData::class.java)
    private val tx = NoopTransactionManager()
    private val service = MidCombinedForecastService(MidForecastParser(), MidTempForecastParser(), repo, weatherData, tx)

    private val landBody = """
        #START7777
        # REG_ID     TM_FC        TM_EF        MOD STN C  SKY  PRE  CONF WF      RN_ST
        11B00000  202611270600 202611300000 A02  109 1  WB01 WB00 WB40 맑음      10
        #7777END
    """.trimIndent()
    private val tempBody = """
        #START7777
        11B10101  202611270600 202611300000 A02  109 1   2  11  -1  1  -1  1
        #7777END
    """.trimIndent()

    @Test
    fun `기상청 호출은 트랜잭션 밖에서, 저장은 트랜잭션 하나 안에서 한다`() {
        val callInTx = mutableListOf<Boolean>()
        val saveInTx = mutableListOf<Boolean>()
        `when`(weatherData.fetchMidLandForecast(anyString(), anyString()))
            .thenReturn(Mono.fromCallable { callInTx += tx.active; landBody })
        `when`(weatherData.fetchMidTemperatureForecast(anyString(), anyString()))
            .thenReturn(Mono.fromCallable { callInTx += tx.active; tempBody })
        `when`(repo.findByTmFcAndTmEfAndSiRegId(anyString(), anyString(), anyString())).thenReturn(null)
        `when`(repo.save(any(MidCombinedForecast::class.java))).thenAnswer { saveInTx += tx.active; it.getArgument(0) }

        service.fetchAndSaveFromApi()

        assertThat(callInTx).containsExactly(false, false)
        assertThat(saveInTx).hasSize(35).containsOnly(true)
        assertThat(tx.begun).isEqualTo(1)
        assertThat(tx.committed).isEqualTo(1)
    }

    @Test
    fun `기상청이 응답하지 않으면 상한 시간 뒤 예외로 끝나 스케줄러가 재시도하고, 트랜잭션은 열지 않는다`() {
        service.kmaCallTimeout = Duration.ofMillis(200)
        `when`(weatherData.fetchMidLandForecast(anyString(), anyString())).thenReturn(Mono.never())

        val started = System.nanoTime()
        assertThatThrownBy { service.fetchAndSaveFromApi() }.isInstanceOf(IllegalStateException::class.java)
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5))

        assertThat(tx.begun).isZero()
        verify(weatherData, never()).fetchMidTemperatureForecast(anyString(), anyString())
        verify(repo, never()).save(any(MidCombinedForecast::class.java))
    }

    @Test
    fun `운영 상한은 다른 기상청 수집과 같은 기준(연결 10초 + 응답 60초 + 여유)이다`() {
        assertThat(MidCombinedForecastService.KMA_CALL_TIMEOUT).isEqualTo(Duration.ofSeconds(75))
    }
}
