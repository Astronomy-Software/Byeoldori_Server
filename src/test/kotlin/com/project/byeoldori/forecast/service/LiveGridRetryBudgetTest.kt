package com.project.byeoldori.forecast.service

import com.project.byeoldori.forecast.api.KmaLoadGovernor
import com.project.byeoldori.forecast.api.KmaReachability
import com.project.byeoldori.forecast.api.KmaRetryBudgets
import com.project.byeoldori.forecast.api.WeatherData
import com.project.byeoldori.forecast.config.WeatherApiProperties
import com.project.byeoldori.forecast.snapshot.ForecastSnapshotKind
import com.project.byeoldori.forecast.snapshot.ForecastSnapshotStore
import com.project.byeoldori.forecast.snapshot.ForecastSnapshotTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import reactor.core.publisher.Mono
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * 실황 수집(LiveGridForecastService)을 실제 WeatherData·재시도 예산과 함께 돌린다(기상청 응답만 흉내).
 * - 기상청이 모든 요소에 504 를 주면 주기 전체 재요청은 예산(최소 5건) 안에서 멈추고(7 + 5 = 12건, 예산 없으면 21건),
 *   주기는 실패로 끝나며 직전 실황 캐시와 Redis 스냅샷은 그대로다.
 * - 응답이 모두 비면(0행) 예외 없이 건너뛰고, 직전 캐시·스냅샷을 빈 격자로 덮어쓰지 않는다.
 */
class LiveGridRetryBudgetTest {

    private enum class Mode { OK, GATEWAY_TIMEOUT, EMPTY }

    @Volatile private var mode = Mode.OK
    @Volatile private var value = 7
    private val calls = AtomicInteger()

    private fun body() = (0 until 149 * 2).joinToString(",") { "$value.0" }

    private val client = WebClient.builder().baseUrl("https://apihub.kma.go.kr").exchangeFunction { _ ->
        calls.incrementAndGet()
        Mono.just(
            when (mode) {
                Mode.OK -> ClientResponse.create(HttpStatus.OK).body(body()).build()
                Mode.EMPTY -> ClientResponse.create(HttpStatus.OK).body("").build()
                Mode.GATEWAY_TIMEOUT -> ClientResponse.create(HttpStatus.GATEWAY_TIMEOUT).build()
            }
        )
    }.build()

    // 혼잡 판단은 하지 않게(표본 하한을 크게) 두고, 다시 보내는 간격은 줄인다
    private val governor = KmaLoadGovernor(minSamples = 1000)
    private val weatherData = WeatherData(client, WeatherApiProperties("test-key"), governor).also {
        it.transientRetryDelay = Duration.ofMillis(1)
        it.busyRetryDelay = Duration.ofMillis(1)
    }
    private val blobs = ForecastSnapshotTest.MemoryBlobStore()
    private val store = ForecastSnapshotStore(blobs)
    private val live = LiveGridForecastService(weatherData, store, KmaReachability(), KmaRetryBudgets(loadGovernor = governor))

    private fun snapshotTmfc() = store.load(ForecastSnapshotKind.LIVE, LiveGridCellCodec)?.tmfc

    @Test
    fun `모든 요소가 504 면 재요청은 주기 예산에서 멈추고 실패로 끝나며 직전 캐시·스냅샷을 지킨다`() {
        live.updateLiveData("202612070800").block()
        assertThat(live.getLiveDataForCell(0, 0)?.t1h).isEqualTo(7)
        assertThat(snapshotTmfc()).isEqualTo("202612070800")

        mode = Mode.GATEWAY_TIMEOUT
        value = 9
        calls.set(0)
        val error = catchThrowable { live.updateLiveData("202612070900").block() }

        // 7요소 첫 요청 7건 + 예산 max(5, 7 x 20%) = 5건. 요소마다 2번씩 다시 보냈다면 21건이었다
        assertThat(calls.get()).isEqualTo(12)
        assertThat(error).isInstanceOf(WebClientResponseException.GatewayTimeout::class.java)
        assertThat(live.getLiveDataForCell(0, 0)?.t1h).isEqualTo(7)
        assertThat(live.getLiveDataForCell(0, 0)?.sky).isEqualTo(7)
        assertThat(snapshotTmfc()).isEqualTo("202612070800")

        // 예산은 주기마다 새로 시작한다: 다음 주기에서 회복하면 정상 갱신
        mode = Mode.OK
        calls.set(0)
        live.updateLiveData("202612070900").block()
        assertThat(live.getLiveDataForCell(0, 0)?.t1h).isEqualTo(9)
        assertThat(snapshotTmfc()).isEqualTo("202612070900")
    }

    @Test
    fun `기동 직후(직전 캐시 없음)에도 504 재요청은 예산을 넘지 않고, 캐시·스냅샷을 만들지 않는다`() {
        mode = Mode.GATEWAY_TIMEOUT

        assertThat(catchThrowable { live.updateLiveData("202612070900").block() }).isNotNull()

        assertThat(calls.get()).isEqualTo(12)
        assertThat(live.getLiveDataForCell(0, 0)).isNull()
        assertThat(blobs.data).isEmpty()
    }

    @Test
    fun `모든 요소 응답이 비면 예외 없이 건너뛰고 스냅샷을 빈 격자로 덮어쓰지 않는다`() {
        // 직전 캐시가 없을 때: 아무것도 저장하지 않는다
        mode = Mode.EMPTY
        assertThat(catchThrowable { live.updateLiveData("202612070700").block() }).isNull()
        assertThat(live.getLiveDataForCell(0, 0)).isNull()
        assertThat(blobs.data).isEmpty()
        assertThat(calls.get()).`as`("빈 응답은 다시 보내지 않는다").isEqualTo(7)

        mode = Mode.OK
        live.updateLiveData("202612070800").block()
        assertThat(snapshotTmfc()).isEqualTo("202612070800")

        // 직전 캐시가 있을 때: 캐시·스냅샷 모두 직전 발표분 그대로
        mode = Mode.EMPTY
        value = 9
        assertThat(catchThrowable { live.updateLiveData("202612070900").block() }).isNull()
        assertThat(live.getLiveDataForCell(0, 0)?.t1h).isEqualTo(7)
        assertThat(snapshotTmfc()).isEqualTo("202612070800")
    }
}
