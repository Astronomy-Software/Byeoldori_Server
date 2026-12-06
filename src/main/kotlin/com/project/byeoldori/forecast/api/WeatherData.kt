package com.project.byeoldori.forecast.api

import com.project.byeoldori.forecast.config.WeatherApiProperties
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import reactor.util.retry.Retry
import org.slf4j.LoggerFactory
import java.time.Duration


@Component
class WeatherData(
    @Qualifier("weatherApiClient")
    private val weatherApiClient: WebClient,
    private val weatherApiProperties: WeatherApiProperties,  // API Key 주입
    private val loadGovernor: KmaLoadGovernor = KmaLoadGovernor(),
) {
    private val logger = LoggerFactory.getLogger(this::class.java)
    // AuthKey ".env"에서 가져옴
    private val weatherApiKey: String by lazy { weatherApiProperties.key }
    // 응답 도중 연결이 끊긴 요청을 다시 보내기까지 기다리는 시간(테스트에서 줄인다)
    internal var transientRetryDelay: Duration = Duration.ofSeconds(2)
    // 기상청이 혼잡할 때 다시 보내기까지 기다리는 시간(테스트에서 줄인다)
    internal var busyRetryDelay: Duration = KmaLoadGovernor.BUSY_RETRY_DELAY

    /**
     * 응답 도중 연결이 끊긴 경우(PrematureClose 등)만 잠깐 뒤 한 번 더 요청한다.
     * 운영에서 하루 수 건씩 tmef 하나가 이 이유로 통째로 빠졌고, 단기는 3시간 주기라 그 시각이 다음 발표까지 비었다.
     * 연결 단계 실패·시간 초과·HTTP 오류는 재시도하지 않는다(KmaFailures.isTransientReadFailure).
     */
    private fun Mono<String>.retryTransientOnce(label: String): Mono<String> =
        retryWhen(
            Retry.fixedDelay(1, transientRetryDelay)
                .filter(KmaFailures::isTransientReadFailure)
                .doBeforeRetry { logger.info("$label 응답 중 연결이 끊겨 한 번 더 요청합니다: ${KmaFailures.describe(it.failure())}") }
                .onRetryExhaustedThrow { _, signal -> signal.failure() }
        )

    /**
     * 기상청 게이트웨이가 응답을 못 준 요청(502·504, 응답 시간 초과)을 잠깐 뒤 최대 [GATEWAY_RETRIES]번 다시 보낸다.
     * 2026-12-01 09:46 지연 시간대 실측: 같은 요청을 순차로 보내도 7건 중 1~2건이 50초 뒤 504 였고, 곧바로 다시 보내면 0.2초에 왔다
     * (동시 21건도 전부 0.5초 — 동시 요청 수와 무관한, 요청 단위의 무작위 실패). 요청 하나가 실패하면 그 시각(tmef) 전체가 빠져
     * 초단기 시각 단위 실패가 45%였다. 그 밖의 HTTP 오류(500·503 등)와 연결 단계 실패는 다시 보내지 않는다.
     */
    // 기상청이 혼잡하면(KmaLoadGovernor) 다시 보내는 간격을 늘린다. 간격은 구독할 때 정한다.
    // 수집 주기가 예산(KmaRetryBudget, Reactor Context)을 붙였으면 간격을 기다린 뒤 다시 보내기 바로 직전에 예산을 한 건 쓴다
    // (기다리는 동안 같은 시각의 다른 요소가 실패해 취소되면 예산을 쓰지 않는다). 예산이 다 떨어졌으면 다시 보내지 않고
    // 그 실패를 그대로 올려 보낸다(그 시각·요소는 상위에서 건너뛰고 직전 값 유지). 횟수를 다 쓴 경우도 마지막 실패를 그대로 올린다.
    private fun Mono<String>.retryGatewayBusy(label: String): Mono<String> = Mono.deferContextual { ctx ->
        val budget: KmaRetryBudget? = if (ctx.hasKey(KmaRetryBudget.CONTEXT_KEY)) ctx.get(KmaRetryBudget.CONTEXT_KEY) else null
        budget?.onFirstCall()
        val delay = loadGovernor.retryDelay(transientRetryDelay, busyRetryDelay)
        retryWhen(Retry.from { signals ->
            signals.concatMap { signal ->
                // 신호 객체는 재사용될 수 있으므로 값을 먼저 꺼내 둔다
                val failure = signal.failure()
                val attempt = signal.totalRetries() + 1
                if (!KmaFailures.isGatewayBusy(failure) || attempt > GATEWAY_RETRIES) {
                    Mono.error<Long>(failure)
                } else {
                    Mono.delay(delay).flatMap {
                        if (budget != null && !budget.tryRetry()) {
                            Mono.error<Long>(failure)
                        } else {
                            logger.info("$label 기상청 응답 지연으로 다시 요청합니다($attempt/$GATEWAY_RETRIES): ${KmaFailures.describe(failure)}")
                            Mono.just(attempt)
                        }
                    }
                }
            }
        })
    }

    // 시도 하나마다 기상청 응답 결과를 기록한다(다시 보낸 요청도 각각 센다)
    private fun Mono<String>.recordLoad(): Mono<String> =
        doOnNext { loadGovernor.onSuccess() }.doOnError { loadGovernor.onFailure(it) }

    // 실황 조회
    fun fetchLiveWeather(tmfc: String, vars: String): Mono<String> {
        return weatherApiClient.get()
            .uri { builder ->
                builder.path("/cgi-bin/url/nph-dfs_odam_grd")
                    .queryParam("tmfc", tmfc)
                    .queryParam("vars", vars)
                    .queryParam("authKey", weatherApiKey)
                    .build()
            }
            .retrieve()
            .bodyToMono(String::class.java)
            .recordLoad()
            .retryGatewayBusy("실황 vars=$vars")
    }

    fun fetchUltraShortForecast(tmfc: String, tmef: String, vars: String): Mono<String> {
        return weatherApiClient.get()
            .uri { builder ->
                builder.path("/cgi-bin/url/nph-dfs_vsrt_grd")
                    .queryParam("tmfc", tmfc)
                    .queryParam("tmef", tmef)
                    .queryParam("vars", vars)
                    .queryParam("authKey", weatherApiKey)
                    .build()
            }
            .retrieve()
            .bodyToMono(String::class.java)
            .recordLoad()
            .retryTransientOnce("초단기예보 tmef=$tmef vars=$vars")
            .retryGatewayBusy("초단기예보 tmef=$tmef vars=$vars")
            // 구독 시작 시점에 로그
            .doOnSubscribe {
                logger.info("초단기예보 API 호출 시작 - tmfc=$tmfc, tmef=$tmef, vars=$vars")
            }
            // 성공 시점에 로그
            .doOnSuccess {
                logger.info("초단기예보 API 호출 성공 - tmfc=$tmfc, tmef=$tmef, vars=$vars")
            }
            // 에러 발생 시점에 로그. 호출한 서비스가 tmef 단위로 건너뛰거나 주기 실패로 다시 기록하므로 여기선 WARN 한 줄
            .doOnError { error ->
                logger.warn("초단기예보 API 호출 실패 - tmfc=$tmfc, tmef=$tmef, vars=$vars: ${KmaFailures.describe(error)}")
            }
    }


    // 단기 격자 예보조회
    fun fetchShortForecast(tmfc: String, tmef: String, vars: String): Mono<String> {
        return weatherApiClient.get()
            .uri { builder ->
                builder.path("/cgi-bin/url/nph-dfs_shrt_grd")
                    .queryParam("tmfc", tmfc)
                    .queryParam("tmef", tmef)
                    .queryParam("vars", vars)
                    .queryParam("authKey", weatherApiKey)
                    .build()
            }
            .retrieve()
            .bodyToMono(String::class.java)
            .recordLoad()
            .retryTransientOnce("단기예보 tmef=$tmef vars=$vars")
            .retryGatewayBusy("단기예보 tmef=$tmef vars=$vars")
            // 구독 시작 시점에 로그
            .doOnSubscribe {
                logger.info("단기예보 API 호출 시작 - tmfc=$tmfc, tmef=$tmef, vars=$vars")
            }
            // 성공 시점에 로그
            .doOnSuccess {
                logger.info("단기예보 API 호출 성공 - tmfc=$tmfc, tmef=$tmef, vars=$vars")
            }
            // 에러 발생 시점에 로그. 호출한 서비스가 tmef 단위로 건너뛰거나 주기 실패로 다시 기록하므로 여기선 WARN 한 줄
            .doOnError { error ->
                logger.warn("단기예보 API 호출 실패 - tmfc=$tmfc, tmef=$tmef, vars=$vars: ${KmaFailures.describe(error)}")
            }
    }

    // 중기 육상 예보 조회. tmfc1·tmfc2(발표시각 범위, yyyyMMddHH)는 둘 다 넘긴다 —
    // 2026-11-27 부터 기상청이 둘 중 하나라도 없으면 헤더만 돌려준다(그 전엔 없이도 최신 발표를 줬다).
    fun fetchMidLandForecast(tmfc1: String, tmfc2: String): Mono<String> {
        return weatherApiClient.get()
            .uri { builder ->
                builder.path("/url/fct_afs_wl.php")
                    .queryParam("tmfc1", tmfc1)
                    .queryParam("tmfc2", tmfc2)
                    .queryParam("authKey", weatherApiKey)
                    .build()
            }
            .retrieve()
            .bodyToMono(String::class.java)
            .doOnSubscribe { logger.info("중기 육상 예보 API 호출 시작 - tmfc=$tmfc1~$tmfc2") }
            .doOnSuccess { logger.info("중기 육상 예보 API 호출 성공 - tmfc=$tmfc1~$tmfc2") }
            // 스케줄러가 재시도하고 모두 실패할 때만 ERROR 를 남기므로 여기선 WARN 한 줄(#192 와 같은 기준)
            .doOnError { logger.warn("중기 육상 예보 API 호출 실패 - tmfc=$tmfc1~$tmfc2: ${KmaFailures.describe(it)}") }
    }

    // 중기 기온 예보 조회(위와 같은 범위 규칙)
    fun fetchMidTemperatureForecast(tmfc1: String, tmfc2: String): Mono<String> {
        return weatherApiClient.get()
            .uri { builder ->
                builder.path("/url/fct_afs_wc.php")
                    .queryParam("tmfc1", tmfc1)
                    .queryParam("tmfc2", tmfc2)
                    .queryParam("authKey", weatherApiKey)
                    .build()
            }
            .retrieve()
            .bodyToMono(String::class.java)
            .doOnSubscribe { logger.info("중기 기온 예보 API 호출 시작 - tmfc=$tmfc1~$tmfc2") }
            .doOnSuccess { logger.info("중기 기온 예보 API 호출 성공 - tmfc=$tmfc1~$tmfc2") }
            .doOnError { logger.warn("중기 기온 예보 API 호출 실패 - tmfc=$tmfc1~$tmfc2: ${KmaFailures.describe(it)}") }
    }

    companion object {
        const val GATEWAY_RETRIES = 2L
    }
}
