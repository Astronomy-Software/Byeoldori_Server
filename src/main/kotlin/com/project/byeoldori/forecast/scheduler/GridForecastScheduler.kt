package com.project.byeoldori.forecast.scheduler

import com.project.byeoldori.forecast.api.KmaFailures
import com.project.byeoldori.forecast.config.RetryProperties
import com.project.byeoldori.forecast.service.*
import com.project.byeoldori.forecast.snapshot.SnapshotRestore
import com.project.byeoldori.forecast.utils.forecasts.ForecastTimeUtil
import com.project.byeoldori.forecast.utils.forecasts.ForecastTimeUtil.getTMEFTimesForShortForecast
import com.project.byeoldori.forecast.utils.forecasts.ForecastTimeUtil.getTMFCTimeForShort
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import jakarta.annotation.PreDestroy
import org.springframework.stereotype.Component
import reactor.core.Disposable
import reactor.core.Disposables
import reactor.core.publisher.Mono
import reactor.core.scheduler.Scheduler
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@Component
class GridForecastScheduler(
    private val ultraGridForecastService: UltraGridForecastService,
    private val shortGridForecastService: ShortGridForecastService,
    private val liveGridForecastService: LiveGridForecastService,
    private val retryProperties: RetryProperties,
    private val midForecastService: MidForecastService,
    private val midTempForecastService: MidTempForecastService,
    private val midCombinedForecastService: MidCombinedForecastService

    ) {
    // 단 , 이파일에서 getTMFCTimeUltra 이런친구들은 외부로 보내도됨.
    private val logger = LoggerFactory.getLogger(this::class.java)

    private val maxRetryAttempts = retryProperties.attempts
    private val retryDelayMillis = retryProperties.delay * 1000L

    // 태그별 적재 주기 번호. 새 주기가 시작되면 이전 주기의 남은 재시도는 버린다(지수 간격이 cron 간격보다 길어져도 겹치지 않게).
    private val generations = ConcurrentHashMap<String, AtomicLong>()

    // 태그별로 재시도까지 다 쓰고 실패한 주기가 연속 몇 번인지(성공하면 0).
    private val failedCycles = ConcurrentHashMap<String, AtomicInteger>()

    // 예약된 재시도(종료할 때 한 번에 취소). 재시도를 기다리는 스케줄러는 테스트에서 가상 시간으로 바꾼다.
    private val pendingRetries: Disposable.Composite = Disposables.composite()
    internal var retryScheduler: Scheduler = Schedulers.boundedElastic()

    // 중기 수집이 지금 돌고 있는지(한 번에 하나만, collectMidExclusively)
    private val midCollecting = AtomicBoolean(false)

    // 서버 시작 시 실황/초단기/단기 데이터 즉시 로드 (메모리 초기화)
    // 배포마다 기상청에서 전부 다시 받지 않도록, Redis 스냅샷이 같은 발표(tmfc)면 그것을 올리고 기상청 호출을 건너뛴다.
    // Redis GET·gzip 해제는 boundedElastic 에서 해, Redis 가 죽어 있어도 기동 이벤트 스레드를 Lettuce 시간 초과만큼 붙잡지 않는다.
    // 복원·적재가 끝나기 전에는 메모리가 비어 있어 warm 헬스가 WARMING 이므로 블루그린 전환은 그대로 적재를 기다린다.
    @EventListener(ApplicationReadyEvent::class)
    fun initOnStartup() {
        logger.info("[시작] 서버 기동 후 실황/초단기/단기 예보 즉시 로드 시작")
        startupLoad()
            .doOnError { e -> logger.error("[시작] 예보 초기 로드 실패", e) }
            .onErrorResume { Mono.empty() }
            .subscribe()
    }

    fun startupLoad(): Mono<Void> =
        Mono.fromRunnable<Void> {
            restoreOrFetch("실황", { liveGridForecastService.restoreSnapshot(ForecastTimeUtil.getStableLiveTmfc()) }) { clockForLiveForecast() }
            restoreOrFetch("초단기예보", { ultraGridForecastService.restoreSnapshot(ForecastTimeUtil.getStableUltraTmfc()) }) { clockForUltraForecast() }
            restoreOrFetch("단기예보", { shortGridForecastService.restoreSnapshot(getTMFCTimeForShort()) }) { clockForShortForecast() }
            catchUpMidForecastIfStale()
        }.subscribeOn(Schedulers.boundedElastic())

    // 중기 예보는 하루 두 번(06:10·18:10)만 받아, 수집이 며칠 실패한 뒤 고쳐 배포해도 다음 정기 시각까지 묵은 값이 남는다.
    // 기동 때 24시간 안에 저장한 묶음이 없으면 한 번 바로 받는다(정상일 땐 DB 조회 1회뿐, 기상청 호출 없음).
    private fun catchUpMidForecastIfStale() {
        val fresh = try {
            midCombinedForecastService.hasFreshData()
        } catch (e: Exception) {
            logger.warn("[시작] 중기 예보 최신 여부 확인 실패, 보충 수집은 건너뜁니다: ${e.message}")
            return
        }
        if (fresh) return
        logger.info("[시작] 최근 24시간 안에 저장한 중기 예보가 없어 지금 바로 받습니다")
        collectMidCombinedDirect()
    }

    private fun restoreOrFetch(tag: String, restore: () -> SnapshotRestore, fetch: () -> Unit) {
        val result = try {
            restore()
        } catch (e: Exception) {
            logger.warn("[$tag] 스냅샷 복원 실패, 기상청에서 받습니다: ${e.message}")
            SnapshotRestore.NONE
        }
        when (result) {
            SnapshotRestore.FRESH -> logger.info("[$tag] Redis 스냅샷이 현재 발표와 같아 기상청 재적재를 건너뜁니다 (다음 정기 갱신에서 새로 받음)")
            SnapshotRestore.STALE -> {
                logger.info("[$tag] 이전 발표 스냅샷을 대체값으로 올리고 기상청에서 새로 받습니다")
                fetch()
            }
            SnapshotRestore.NONE -> fetch()
        }
    }

    // 매 10분 + 1분 간격으로 실황 데이터 갱신
    @Scheduled(cron = "0 1/10 * * * *", zone = "Asia/Seoul")
    fun clockForLiveForecast() {
        logger.info("실황 데이터 받아오는중...")
        fetchWithRetry(
            tag = "실황",
            fetchFunction = {
                val tmfc = ForecastTimeUtil.getStableLiveTmfc()
                liveGridForecastService.updateLiveData(tmfc)
            }
        )
    }

    // 특정시각마다 업데이트가 많이 느릴때가있음. 시간을 잘 조정해봐야할것으로 보임.
    // 매 10분 + 3분 간격으로 실행
    @Scheduled(cron = "0 3/10 * * * *", zone = "Asia/Seoul")
    fun clockForUltraForecast() {
        logger.info("초단기예보 및 실황정보 받아오는중...")

        fetchWithRetry(
            tag = "초단기예보",
            fetchFunction = {
                val tmfc = ForecastTimeUtil.getStableUltraTmfc()  // ← 60분 전 기준 안정적 tmfc
                val tmefList = ForecastTimeUtil.getUltraTmefs(tmfc)
                ultraGridForecastService.updateAllUltraTMEFData(tmfc, tmefList)
            }
        )
    }

    // 2시 15분부터 3시간 간격으로 실행 -> 단기예보
    @Scheduled(cron = "0 15 2/3 * * *", zone = "Asia/Seoul")
    fun clockForShortForecast() {
        logger.info("단기예보 받아오는중...")

        fetchWithRetry(
            tag = "단기예보",
            fetchFunction = {
                // 발표시각과 요청 시각 목록은 같은 순간을 기준으로 정한다(사이에 발표가 바뀌면 서로 어긋난다)
                val now = LocalDateTime.now()
                shortGridForecastService.updateAllShortTMEFData(getTMFCTimeForShort(now), getTMEFTimesForShortForecast(now))
            }
        )
    }

    // 단기예보 보충: 정규 수집(02:15부터 3시간마다) 뒤 1시간·2시간째(xx:20)에, 직전 수집에서 못 받은 시각만 같은 발표로 다시 받는다.
    // 기상청이 느린 날 못 받은 시각이 다음 발표까지 3시간 동안 이전 발표 값으로 남는 것을 줄인다. 재시도 없이 한 번씩만(주기당 최대 2번).
    @Scheduled(cron = "0 20 0,1,3,4,6,7,9,10,12,13,15,16,18,19,21,22 * * *", zone = "Asia/Seoul")
    fun refillShortForecast() {
        shortGridForecastService.refillMissing(getTMFCTimeForShort(LocalDateTime.now()))
            .subscribe(null) { e -> logger.warn("[단기 보충] 오류: ${KmaFailures.describe(e)}") }
    }

    // 중기 예보 수집·병합·저장. 기상청은 2026-11-26 부터 18시 하루 한 번 발표한다(ForecastTimeUtil.getExpectedMidTmfc).
    // 발표 직후에는 아직 없어서 18:40 에 받고, 없으면 19:40 에 한 번 더 받는다. 기대한 발표분이 이미 있으면 기상청을 부르지 않는다.
    // 06:40·07:40 은 전날 저녁 수집이 모두 실패했을 때 다시 받는 자리다(전날 18시분이 있으면 그냥 건너뛴다).
    @Scheduled(cron = "0 40 6,7,18,19 * * *", zone = "Asia/Seoul")
    fun collectMidCombinedScheduled() {
        val expected = ForecastTimeUtil.getExpectedMidTmfc()
        val already = try {
            midCombinedForecastService.hasIssue(expected)
        } catch (e: Exception) {
            logger.warn("[중기예보] 당일 발표분(tmFc=$expected) 저장 여부 확인 실패, 수집은 그대로 진행: ${e.message}")
            false
        }
        if (already) {
            logger.info("[중기예보] 당일 발표분(tmFc=$expected)이 이미 있어 수집을 건너뜁니다")
            return
        }
        collectMidCombinedDirect()
    }

    fun collectMidCombinedDirect() {
        // 수집 중에 새 주기를 시작하면 진행 중인 수집의 재시도를 버리게 되므로, 돌고 있으면 주기를 시작하지 않는다
        if (midCollecting.get()) {
            logger.info("[중기예보] 이미 수집 중이라 이번 수집은 건너뜁니다")
            return
        }
        logger.info("중기 예보 수집·병합·저장 시작...")
        fetchWithRetry(tag = "중기예보", fetchFunction = { collectMidExclusively() })
    }

    /**
     * 중기 수집은 한 번에 하나만 돈다(기동 보충·정기 cron·재시도 모두 여기를 지난다).
     * 저장은 키마다 읽고-지우고-다시 넣어, 두 묶음이 겹치면 이미 지운 행을 지우거나 유니크 키가 충돌해 한쪽이 롤백됐다.
     * 수집은 동기(기상청 응답·저장까지 끝나야 반환)라 이 플래그가 묶음 전체를 덮는다.
     */
    private fun collectMidExclusively(): Mono<Void> {
        if (!midCollecting.compareAndSet(false, true)) {
            logger.info("[중기예보] 다른 수집이 진행 중이라 이번 시도는 건너뜁니다")
            return Mono.empty()
        }
        try {
            midCombinedForecastService.fetchAndSaveFromApi()
        } finally {
            midCollecting.set(false)
        }
        return Mono.empty()
    }

    // 정리는 수집(06:40·18:40, 재시도 최대 5분)이 끝난 뒤에 돈다. 수집보다 먼저 돌면 새 묶음이 없는 상태에서 정리하게 된다.
    // 06:50 / 18:50 — 24시간 지난 중기 육상 예보 삭제
    @Scheduled(cron = "0 50 6,18 * * *", zone = "Asia/Seoul")
    fun deleteOldMidForecasts() {
        logger.info("24시간 지난 중기 육상 데이터 삭제 시작")
        midForecastService.deleteOldForecasts()
    }

    // 06:51 / 18:51 — 24시간 지난 중기 기온 예보 삭제
    @Scheduled(cron = "0 51 6,18 * * *", zone = "Asia/Seoul")
    fun deleteOldMidTempForecasts() {
        logger.info("24시간 지난 중기 기온 데이터 삭제 시작")
        midTempForecastService.deleteOldForecasts()
    }

    // 06:55 / 18:55 — 24시간 지난 중기 통합 예보 삭제(새 묶음이 없으면 지우지 않음, MidCombinedForecastService.deleteOldForecasts)
    @Scheduled(cron = "0 55 6,18 * * *", zone = "Asia/Seoul")
    fun deleteOldMidCombinedForecasts() {
        logger.info("24시간 지난 중기 병합 예보 삭제 시작")
        midCombinedForecastService.deleteOldForecasts()
    }

    // 공통 재시도 fetch 처리 (attempt=1 이면 새 주기를 시작한다)
    fun fetchWithRetry(
        tag: String,
        attempt: Int = 1,
        fetchFunction: () -> Mono<Void>,
    ) {
        val generation = if (attempt == 1) nextGeneration(tag) else currentGeneration(tag)
        runAttempt(tag, attempt, generation, fetchFunction)
    }

    private fun runAttempt(tag: String, attempt: Int, generation: Long, fetchFunction: () -> Mono<Void>) {
        logger.info("[$tag][$attempt/$maxRetryAttempts] 실행 시도 중...")
        try {
            // 실패는 subscribe 의 에러 콜백에서 받는다. doOnError + 인자 없는 subscribe() 는 에러를 처리하지 않은 것으로 보여
            // Reactor 가 "Operator called default onErrorDropped" ERROR 를 한 번 더 찍었다(기상청 504 한 번에 ERROR 3건).
            // 재시도로 회복될 수 있는 실패는 WARN 한 줄, 끝내 실패하면 retry() 가 ERROR 를 남긴다.
            fetchFunction().subscribe(
                null,
                { e ->
                    logger.warn("[$tag][$attempt] 오류 발생: ${KmaFailures.describe(e)}")
                    retry(tag, attempt, generation, fetchFunction, e)
                },
                { failedCycles[tag]?.set(0) }
            )
        } catch (e: Exception) {
            logger.warn("[$tag][$attempt] 예외 발생: ${KmaFailures.describe(e)}")
            retry(tag, attempt, generation, fetchFunction, e)
        }
    }

    /** 재시도를 예약했으면 true. 최대 횟수를 넘었거나 같은 태그의 새 주기가 이미 시작됐으면 false. */
    fun retry(tag: String, currentAttempt: Int, generation: Long, fetchFunction: () -> Mono<Void>, error: Throwable?): Boolean {
        if (currentAttempt >= maxRetryAttempts) {
            val cause = error?.let { ": ${KmaFailures.describe(it)}" } ?: ""
            val failed = failedCycles.computeIfAbsent(tag) { AtomicInteger() }.incrementAndGet()
            if (isWorthError(tag, failed)) {
                logger.error("[$tag] 최대 재시도 횟수($maxRetryAttempts) 초과 → 중단(연속 ${failed}주기째)$cause", error)
            } else {
                logger.warn("[$tag] 최대 재시도 횟수($maxRetryAttempts) 초과 → 이번 주기 중단(연속 ${failed}주기째, 직전 값 유지·다음 주기에 다시 받음)$cause")
            }
            return false
        }
        if (generation != currentGeneration(tag)) {
            logger.info("[$tag][$currentAttempt] 새 주기가 이미 시작돼 이전 주기 재시도를 중단합니다")
            return false
        }
        val delay = retryDelayMillis(currentAttempt, error)
        logger.info("[$tag][$currentAttempt] ${delay / 1000}초 후 재시도 예정")
        // 예전에는 재시도마다 new Timer() 로 non-daemon 스레드를 새로 만들었고, 종료할 때 취소하지 않아 컨텍스트가 닫힌 뒤에도 돌 수 있었다.
        // boundedElastic 에서 기다린다(중기 수집은 기상청 응답을 동기로 기다리므로 parallel 스케줄러에서는 block 이 막힌다).
        val pending = AtomicReference<Disposable>()
        val task = Mono.delay(Duration.ofMillis(delay), retryScheduler).subscribe(
            {
                pending.get()?.let { pendingRetries.remove(it) }
                if (generation == currentGeneration(tag)) {
                    runAttempt(tag, currentAttempt + 1, generation, fetchFunction)
                }
            },
            { e -> logger.warn("[$tag][$currentAttempt] 재시도 예약 실패: ${e.message}") }
        )
        pending.set(task)
        pendingRetries.add(task)
        if (task.isDisposed) pendingRetries.remove(task)  // 지연이 0 이라 이미 끝났으면 바로 뺀다
        return true
    }

    /** 종료할 때 예약된 재시도를 취소한다(닫히는 커넥션 풀·Redis 를 쓰지 않게). */
    @PreDestroy
    fun cancelPendingRetries() {
        pendingRetries.dispose()
    }

    internal fun pendingRetryCount(): Int = pendingRetries.size()

    /**
     * 기상청에 연결조차 못 한 실패(연결 거부·시간 초과·회로 차단)는 간격을 지수적으로 늘린다(기본 60s → 120s → 240s …, 상한 30분).
     * 그 밖의 실패는 기존처럼 고정 간격.
     */
    fun retryDelayMillis(currentAttempt: Int, error: Throwable?): Long {
        if (!KmaFailures.isNetworkFailure(error)) return retryDelayMillis
        val shift = (currentAttempt - 1).coerceIn(0, 10)
        return (retryDelayMillis shl shift).coerceAtMost(MAX_RETRY_DELAY_MILLIS)
    }

    /**
     * 주기 전체 실패를 ERROR 로 남길지. 10분마다 도는 실황·초단기예보는 한두 주기 실패해도 직전 값이 그대로 쓰이고
     * 다음 주기에 회복되므로 WARN, 연속 [ERROR_AFTER_FAILED_CYCLES] 주기(30분) 실패부터 ERROR.
     * 하루 몇 번뿐인 단기·중기예보는 한 번 실패해도 다음 기회가 멀어 바로 ERROR.
     */
    fun isWorthError(tag: String, consecutiveFailedCycles: Int): Boolean =
        tag !in FREQUENT_TAGS || consecutiveFailedCycles >= ERROR_AFTER_FAILED_CYCLES

    fun nextGeneration(tag: String): Long = generations.computeIfAbsent(tag) { AtomicLong() }.incrementAndGet()

    fun currentGeneration(tag: String): Long = generations[tag]?.get() ?: 0L

    companion object {
        private const val MAX_RETRY_DELAY_MILLIS = 30 * 60 * 1000L
        private val FREQUENT_TAGS = setOf("실황", "초단기예보")
        private const val ERROR_AFTER_FAILED_CYCLES = 3
    }
}