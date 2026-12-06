package com.project.byeoldori.forecast.service

import com.project.byeoldori.forecast.api.KmaCallCircuit
import com.project.byeoldori.forecast.api.KmaFailures
import com.project.byeoldori.forecast.api.KmaLoadGovernor
import com.project.byeoldori.forecast.api.KmaReachability
import com.project.byeoldori.forecast.api.KmaRetryBudgets
import com.project.byeoldori.forecast.api.KmaUnreachableException
import com.project.byeoldori.forecast.api.WeatherData
import com.project.byeoldori.forecast.dto.ShortForecastResponseDTO
import com.project.byeoldori.forecast.snapshot.ForecastSnapshotKind
import com.project.byeoldori.forecast.snapshot.ForecastSnapshotStore
import com.project.byeoldori.forecast.snapshot.GridCellCodec
import com.project.byeoldori.forecast.snapshot.SnapshotRestore
import com.project.byeoldori.forecast.utils.forecasts.ForecastElement
import com.project.byeoldori.forecast.utils.forecasts.GridCellLookup
import com.project.byeoldori.forecast.utils.forecasts.GridDataParser
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

// 단일 격자 셀 구조 (ShortGridCell)
// TMP: 기온, TMX: 최고기온, TMN: 최저기온, VEC: 풍향, WSD: 풍속,
// SKY: 하늘상태, PTY: 강수형태, POP: 강수유무, PCP: 1시간 강수량,
// SNO: 1시간 적설량, REH: 상대습도
data class ShortGridCell(
    val tmp: Int?,
    val tmx: Int?,
    val tmn: Int?,
    val vec: Float?,
    val wsd: Float?,
    val sky: Int?,
    val pty: Int?,
    val pop: Int?,
    val pcp: Float?,
    val sno: Float?,
    val reh: Int?
) {
    // 셀에 유효한 데이터가 있는지 확인하는 헬퍼 함수
    fun hasData(): Boolean {
        return tmp != null || tmx != null || tmn != null || vec != null || wsd != null ||
                sky != null || pty != null || pop != null || pcp != null || sno != null || reh != null
    }
}

// Redis 스냅샷 직렬화용 필드 순서(바꾸면 ForecastSnapshotCodec.SCHEMA_VERSION 을 올린다)
object ShortGridCellCodec : GridCellCodec<ShortGridCell> {
    override val fieldCount = 11
    override fun field(cell: ShortGridCell, index: Int): Float? = when (index) {
        0 -> cell.tmp?.toFloat(); 1 -> cell.tmx?.toFloat(); 2 -> cell.tmn?.toFloat()
        3 -> cell.vec; 4 -> cell.wsd; 5 -> cell.sky?.toFloat(); 6 -> cell.pty?.toFloat()
        7 -> cell.pop?.toFloat(); 8 -> cell.pcp; 9 -> cell.sno; 10 -> cell.reh?.toFloat()
        else -> null
    }
    override fun cell(values: FloatArray) = ShortGridCell(
        tmp = values[0].intOrNull(), tmx = values[1].intOrNull(), tmn = values[2].intOrNull(),
        vec = values[3].orNull(), wsd = values[4].orNull(), sky = values[5].intOrNull(),
        pty = values[6].intOrNull(), pop = values[7].intOrNull(), pcp = values[8].orNull(),
        sno = values[9].orNull(), reh = values[10].intOrNull()
    )
}

@Service
class ShortGridForecastService(
    private val weatherData: WeatherData,
    private val snapshotStore: ForecastSnapshotStore,
    private val reachability: KmaReachability = KmaReachability(),
    private val loadGovernor: KmaLoadGovernor = KmaLoadGovernor(),
    private val retryBudgets: KmaRetryBudgets = KmaRetryBudgets(loadGovernor = loadGovernor),
) {

    /**
     * tmef -> 2차원 ShortGridCell 매핑
     * 여러 tmef에 대한 격자를 저장해둠
     */
    // 불변 스냅샷을 @Volatile 참조로 보관 → 갱신 시 새 Map을 만들어 참조만 한 번에 교체(원자적 swap)
    @Volatile
    private var shortTMEFGridMap: Map<String, MutableList<MutableList<ShortGridCell>>> = emptyMap()
    // tmef -> 그 격자를 받은 발표시각(yyyyMMddHH). 격자 참조와 따로 바뀌므로 교체 순간의 조회 하나는 표시가 한 주기 어긋날 수 있다
    @Volatile
    private var shortTMEFIssue: Map<String, String> = emptyMap()
    private val logger = LoggerFactory.getLogger(this::class.java)

    // 직전 정규 주기의 발표시각, 요청한 시각 목록, 그중 못 받은 시각. 보충 수집(refillMissing)이 못 받은 시각만 같은 발표로 다시 받는다.
    // busySkips: 이 발표의 보충을 기상청 혼잡 모드라 건너뛴 횟수
    private data class LastCycle(val tmfc: String, val wanted: List<String>, val missing: List<String>, val busySkips: Int = 0)
    @Volatile
    private var lastCycle: LastCycle? = null
    // 정규 주기와 보충 수집이 같은 맵을 읽고-고쳐-바꾸므로, 합치는 순간은 하나씩만 한다(서로의 결과를 덮어쓰지 않게)
    private val mergeLock = Any()
    private val cycleRunning = AtomicBoolean(false)
    private val refillRunning = AtomicBoolean(false)

    /**
     * (1) 단일 tmef에 대한 단기예보 격자 데이터 가져오기
     * - 11개 변수(TMP, TMX, TMN, VEC, WSD, SKY, PTY, POP, PCP, SNO, REH)를 병렬 호출 후,
     *   2차원 ShortGridCell로 결합하여 Mono로 반환함
     *
     * ★ 수정된 부분 ★
     * 기존의 Mono.zip(11개 인자)를 사용하는 대신, 11개의 Mono를 리스트로 묶어 zipMonos 헬퍼를 사용합니다.
     */
    fun fetchShortGrid(
        tmfc: String,
        tmef: String
    ): Mono<MutableList<MutableList<ShortGridCell>>> {
        val monos = listOf(
            weatherData.fetchShortForecast(tmfc, tmef, ForecastElement.TMP),
            weatherData.fetchShortForecast(tmfc, tmef, ForecastElement.TMX),
            weatherData.fetchShortForecast(tmfc, tmef, ForecastElement.TMN),
            weatherData.fetchShortForecast(tmfc, tmef, ForecastElement.VEC),
            weatherData.fetchShortForecast(tmfc, tmef, ForecastElement.WSD),
            weatherData.fetchShortForecast(tmfc, tmef, ForecastElement.SKY),
            weatherData.fetchShortForecast(tmfc, tmef, ForecastElement.PTY),
            weatherData.fetchShortForecast(tmfc, tmef, ForecastElement.POP),
            weatherData.fetchShortForecast(tmfc, tmef, ForecastElement.PCP),
            weatherData.fetchShortForecast(tmfc, tmef, ForecastElement.SNO),
            weatherData.fetchShortForecast(tmfc, tmef, ForecastElement.REH)
        )
        return zipMonos(monos) { results ->
            // 결과는 List<Any>로 전달되므로, 각 결과를 적절히 캐스팅하여 사용합니다.
            val tmpData = results[0]
            val tmxData = results[1]
            val tmnData = results[2]
            val vecData = results[3]
            val wsdData = results[4]
            val skyData = results[5]
            val ptyData = results[6]
            val popData = results[7]
            val pcpData = results[8]
            val snoData = results[9]
            val rehData = results[10]

            // 각 데이터 파싱 (격자 데이터 파싱)
            val tmpGrid = GridDataParser.parseGridData(tmpData)
            val tmxGrid = GridDataParser.parseGridData(tmxData)
            val tmnGrid = GridDataParser.parseGridData(tmnData)
            val vecGrid = GridDataParser.parseGridData(vecData)
            val wsdGrid = GridDataParser.parseGridData(wsdData)
            val skyGrid = GridDataParser.parseGridData(skyData)
            val ptyGrid = GridDataParser.parseGridData(ptyData)
            val popGrid = GridDataParser.parseGridData(popData)
            val pcpGrid = GridDataParser.parseGridData(pcpData)
            val snoGrid = GridDataParser.parseGridData(snoData)
            val rehGrid = GridDataParser.parseGridData(rehData)

            // 한 요소라도 비었거나 크기가 다르면 합치다 인덱스 예외가 나므로, 이유를 담아 이 tmef 만 실패시킨다(상위에서 건너뜀)
            val incomplete = GridDataParser.incompleteGrids(linkedMapOf(
                ForecastElement.TMP to tmpGrid, ForecastElement.TMX to tmxGrid, ForecastElement.TMN to tmnGrid,
                ForecastElement.VEC to vecGrid, ForecastElement.WSD to wsdGrid, ForecastElement.SKY to skyGrid,
                ForecastElement.PTY to ptyGrid, ForecastElement.POP to popGrid, ForecastElement.PCP to pcpGrid,
                ForecastElement.SNO to snoGrid, ForecastElement.REH to rehGrid,
            ))
            check(incomplete.isEmpty()) { "격자 요소 $incomplete 가 비었거나 크기가 다름 (tmfc=$tmfc, tmef=$tmef)" }
            // 제공하지 않는 시각은 오류 대신 값이 모두 0 인 격자로 온다. 전국 습도가 0% 일 수는 없으므로 습도로 가려낸다(초단기와 같음)
            check(rehGrid.any { row -> row.any { it != null && it != 0.0 } }) {
                "습도가 전부 0 — 기상청이 제공하지 않는 시각 (tmfc=$tmfc, tmef=$tmef)"
            }

            // 2차원 ShortGridCell 리스트 결합
            val combinedGrid = combineShortGrids(
                tmpGrid, tmxGrid, tmnGrid,
                vecGrid, wsdGrid, skyGrid,
                ptyGrid, popGrid, pcpGrid,
                snoGrid, rehGrid
            )

            // (디버깅) 중앙 셀 출력
            printCenterShortGridCell(combinedGrid)

            combinedGrid
        }
    }

    /**
     * (2) 여러 tmef를 병렬로 처리하여, 각 tmef의 2차원 ShortGridCell 리스트를 모은다.
     * - Mono<List<Pair<tmef, 2차원 ShortGridCell>>> 형태로 반환함
     */
    fun fetchShortGrids(
        tmfc: String,
        tmefList: List<String>,
        tag: String = "단기",
    ): Mono<List<Pair<String, MutableList<MutableList<ShortGridCell>>>>> {
        // 아직 성공한 tmef 가 없는데 연결 단계 실패가 이어지면 남은 tmef 는 호출하지 않고 이번 주기를 중단한다(재시도는 스케줄러가 간격을 늘려서).
        // 하나라도 성공했으면 실패한 tmef 만 건너뛰고 부분 결과를 반영한다.
        val circuit = KmaCallCircuit()
        return Flux.fromIterable(tmefList)
            .flatMap({ tmef ->
                if (circuit.isOpen) return@flatMap Mono.empty<Pair<String, MutableList<MutableList<ShortGridCell>>>>()
                fetchShortGrid(tmfc, tmef)
                    .map { grid -> Pair(tmef, grid) }
                    .doOnNext { circuit.onSuccess(); reachability.onSuccess() }
                    .onErrorResume { e ->
                        circuit.onFailure(e)
                        // 이 tmef 만 건너뛰고 나머지는 반영하는 처리된 실패라 WARN(주기 전체 실패는 updateAll 에서 ERROR)
                        logger.warn("$tag tmef=$tmef 로드 실패, 건너뜀: ${KmaFailures.describe(e)}")
                        Mono.empty()
                    }
            }, loadGovernor.concurrency(5))  // KMA API 과부하 방지: 최대 5개 tmef 동시 처리(기상청이 혼잡하면 절반)
            .collectList()
            .flatMap { list ->
                if (circuit.isOpen) {
                    Mono.error(KmaUnreachableException("$tag: 기상청 연결 실패가 이어져 이번 주기 중단 (성공 ${list.size}/${tmefList.size})"))
                } else {
                    Mono.just(list)
                }
            }
    }

    /**
     * 상위 레벨에서 모든 데이터를 수집한 후, 일괄 업데이트하는 메서드
     */
    fun getDataCount(): Int = shortTMEFGridMap.size

    /**
     * 완료를 기다릴 수 있도록 Mono<Void>를 반환한다(호출자가 성공/실패를 관찰·재시도 가능).
     * 갱신은 새 Map을 완성한 뒤 참조를 원자적으로 교체하며, 결과가 비면 기존 캐시를 보존한다.
     */
    fun updateAllShortTMEFData(tmfc: String, tmefList: List<String>): Mono<Void> {
        // 직전 주기가 기상청 연결 실패로 끝났으면 어차피 보낼 첫 요청(첫 tmef 의 TMP) 1건으로 먼저 떠본다
        // 응답 지연으로 다시 보내는 요청은 이 주기 첫 요청 수에 비례한 예산 안에서만(KmaRetryBudget)
        return retryBudgets.withBudget("단기", tmefList.size * ELEMENTS_PER_TMEF) {
            reachability.probeThen(
                "단기",
                probe = { weatherData.fetchShortForecast(tmfc, tmefList.first(), ForecastElement.TMP) },
                cycle = { fetchShortGrids(tmfc, tmefList) }
            )
        }
            .doOnSubscribe { cycleRunning.set(true) }
            .doFinally { cycleRunning.set(false) }
            .flatMap { listOfGrids ->
                if (listOfGrids.isEmpty()) {
                    logger.warn("단기 전체 데이터가 비어 있어 기존 캐시를 유지합니다.")
                    return@flatMap Mono.empty<Void>()
                }
                // 이번 주기에 못 받은 시각은 직전에 받아 둔 값을 유지한다. 받은 것만으로 통째로 바꾸면 그 시각이 응답에서 사라진다
                // (2026-11-30 기상청 504 가 잦은 동안 초단기 6시간 중 2시간만 내려갔다). 요청 목록에 없는 지난 시각은 버린다.
                val fetched = listOfGrids.toMap()
                val wanted = tmefList.distinct()
                val kept = ArrayList<String>()
                val newMap = LinkedHashMap<String, MutableList<MutableList<ShortGridCell>>>(wanted.size)
                synchronized(mergeLock) {
                    val previous = shortTMEFGridMap
                    val previousIssue = shortTMEFIssue
                    val newIssue = HashMap<String, String>(wanted.size)
                    wanted.forEach { tmef ->
                        val grid = fetched[tmef] ?: previous[tmef]?.also { kept += tmef } ?: return@forEach
                        newMap[tmef] = grid
                        (if (tmef in fetched) tmfc else previousIssue[tmef])?.let { newIssue[tmef] = it }
                    }
                    shortTMEFGridMap = newMap  // 원자적 참조 교체
                    shortTMEFIssue = newIssue
                    lastCycle = LastCycle(tmfc, wanted, wanted.filter { it !in fetched })
                }
                logger.info("모든 short tmef 데이터 업데이트 완료. 결과 개수: ${listOfGrids.size}")
                if (kept.isNotEmpty()) {
                    logger.warn("단기 {}개 시각을 이번 주기에 못 받아 직전 값을 유지합니다: {}", kept.size, kept)
                }
                // 다음 배포의 새 컨테이너가 기상청 재적재 없이 올릴 수 있게 Redis 에 남긴다
                // 일부 tmef 가 빠졌으면 complete=false 로 남겨, 다음 기동에서 같은 발표여도 기상청에서 다시 받게 한다
                // 직전 값으로 유지한 시각이 있어도 complete=false (이번 발표분으로 받은 것이 아니다)
                val complete = fetched.size >= wanted.size
                snapshotStore.saveAsync(ForecastSnapshotKind.SHORT, tmfc, newMap, ShortGridCellCodec, complete)
            }
            .doOnError { e ->
                reachability.onCycleError(e)
                logger.warn("단기 전체 데이터 업데이트 실패: ${KmaFailures.describe(e)}")  // 재시도·최종 실패 ERROR 는 GridForecastScheduler 가 남긴다
            }
            .then()
    }

    /**
     * 직전 정규 주기에 못 받은 시각만 같은 발표(tmfc)로 한 번 더 받는다(주기 사이에 스케줄러가 정해진 횟수만 부른다).
     * - 직전 주기의 발표가 [expectedTmfc] 와 다르면(새 발표를 아직 못 받았거나 이미 지난 발표) 하지 않는다.
     * - 정규 주기가 도는 중이거나 다른 보충이 도는 중이면 하지 않는다.
     * - 기상청 혼잡 모드(KmaLoadGovernor)거나 최근 기상청 실패 비율이 [skipRatio] 이상이면 하지 않는다(부담을 늘리지 않게).
     *   혼잡으로 건너뛴 횟수는 직전 주기 기록(lastCycle)에 남긴다. 동시 수·재요청 간격·재요청 예산은 정규 주기와 같은 규칙.
     * - 위 조건은 모두 구독할 때 본다.
     * - 받은 시각에는 그 발표시각을 붙이고, 그 사이 정규 주기가 새 발표를 반영했으면 결과를 버린다.
     * 반환: 이번에 채운 시각 수.
     */
    fun refillMissing(
        expectedTmfc: String,
        now: LocalDateTime = LocalDateTime.now(),
        skipRatio: Double = REFILL_SKIP_RATIO,
    ): Mono<Int> = Mono.defer {
        // 조건은 구독하는 순간의 상태로 본다(Mono 를 만든 뒤 구독 전에 혼잡 모드에 들어가거나 다른 보충이 시작될 수 있다)
        // 정규 수집이 길어져(기상청이 느린 날 1시간 넘게) 아직 도는 중이면 건너뛴다. 이 경우 직전 발표가 기대와 달라 조용히 끝나므로 먼저 본다
        if (cycleRunning.get()) {
            logger.info("[단기 보충] 정규 수집이 도는 중이라 건너뜀")
            return@defer Mono.just(0)
        }
        val cycle = lastCycle ?: return@defer Mono.just(0)
        if (cycle.tmfc != expectedTmfc) return@defer Mono.just(0)
        // 이미 지난 시각은 응답에서 빠지므로 받지 않는다(지금 정시는 받는다)
        val thisHour = now.format(HOUR_KEY)
        val targets = cycle.missing.filter { it >= thisHour }
        if (targets.isEmpty()) return@defer Mono.just(0)
        // 혼잡 모드 중(들어간 뒤 실패 비율이 15% 아래로 내려가기 전)에는 건너뛴다. 실패가 잦을 때 같은 시각을 또 요청하면
        // 타임아웃만 늘고 채우는 시각은 적었다(2026-12-05~06 보충 회수율 14~22%, 보충 자체도 ReadTimeout).
        // 실패 비율 기준보다 먼저 봐서, 혼잡 모드 중에 건너뛴 보충은 모두 이 로그로 남긴다(ops-summary 의 혼잡 모드 수)
        if (loadGovernor.isBusy) {
            val skips = synchronized(mergeLock) {
                lastCycle?.takeIf { it.tmfc == cycle.tmfc }?.let { lastCycle = it.copy(busySkips = it.busySkips + 1) }
                lastCycle?.busySkips ?: 0
            }
            logger.info("[단기 보충] 기상청 혼잡 모드라 건너뜀(못 받은 시각 {}개, tmfc={} 보충을 혼잡으로 건너뛴 {}번째)", targets.size, cycle.tmfc, skips)
            return@defer Mono.just(0)
        }
        val ratio = loadGovernor.recentBadRatio()
        if (ratio != null && ratio >= skipRatio) {
            logger.info("[단기 보충] 최근 기상청 실패 비율 {}% 라 건너뜀(못 받은 시각 {}개)", (ratio * 100).toInt(), targets.size)
            return@defer Mono.just(0)
        }
        if (!refillRunning.compareAndSet(false, true)) return@defer Mono.just(0)
        logger.info("[단기 보충] 시작: tmfc={}, 못 받은 시각 {}개, 기상청 요청 {}건", cycle.tmfc, targets.size, targets.size * ELEMENTS_PER_TMEF)
        retryBudgets.withBudget("단기 보충", targets.size * ELEMENTS_PER_TMEF) { fetchShortGrids(cycle.tmfc, targets, "단기 보충") }
            .map { got -> mergeRefill(cycle.tmfc, got) }
            .onErrorResume { e ->
                logger.warn("[단기 보충] 실패: {}", KmaFailures.describe(e))
                Mono.just(0)
            }
            .doFinally { refillRunning.set(false) }
    }

    /** 직전 정규 주기 발표의 보충을 기상청 혼잡 모드라 건너뛴 횟수. */
    internal fun refillBusySkips(): Int = lastCycle?.busySkips ?: 0

    private fun mergeRefill(tmfc: String, got: List<Pair<String, MutableList<MutableList<ShortGridCell>>>>): Int {
        val newMap: LinkedHashMap<String, MutableList<MutableList<ShortGridCell>>>
        val remaining: List<String>
        val filled: Map<String, MutableList<MutableList<ShortGridCell>>>
        synchronized(mergeLock) {
            val cycle = lastCycle
            if (cycle == null || cycle.tmfc != tmfc) {
                logger.info("[단기 보충] 그 사이 새 발표({})를 반영해 tmfc={} 보충 결과는 버림", cycle?.tmfc, tmfc)
                return 0
            }
            filled = got.toMap().filterKeys { it in cycle.missing }
            if (filled.isEmpty()) {
                logger.info("[단기 보충] tmfc={}: {}개 중 0개 채움, 남은 {}개", tmfc, cycle.missing.size, cycle.missing.size)
                return 0
            }
            val current = shortTMEFGridMap
            val issue = HashMap(shortTMEFIssue)
            newMap = LinkedHashMap(cycle.wanted.size)
            cycle.wanted.forEach { tmef -> (filled[tmef] ?: current[tmef])?.let { newMap[tmef] = it } }
            filled.keys.forEach { issue[it] = tmfc }
            shortTMEFGridMap = newMap
            shortTMEFIssue = issue
            remaining = cycle.missing.filter { it !in filled }
            lastCycle = cycle.copy(missing = remaining)
            logger.info("[단기 보충] tmfc={}: {}개 중 {}개 채움, 남은 {}개", tmfc, cycle.missing.size, filled.size, remaining.size)
        }
        snapshotStore.saveAsync(ForecastSnapshotKind.SHORT, tmfc, newMap, ShortGridCellCodec, remaining.isEmpty())
        return filled.size
    }

    /**
     * 기동 시 Redis 스냅샷을 메모리에 올린다(메모리가 비어 있을 때만).
     * 같은 발표(tmfc)이고 모든 tmef 를 담았으면 FRESH(기상청 재적재 생략),
     * 이전 발표이거나 일부 tmef 만 담긴 스냅샷이면 STALE(대체값으로 두고 기상청에서 새로 받음).
     */
    fun restoreSnapshot(expectedTmfc: String): SnapshotRestore {
        if (shortTMEFGridMap.isNotEmpty()) return SnapshotRestore.NONE
        val snapshot = snapshotStore.load(ForecastSnapshotKind.SHORT, ShortGridCellCodec) ?: return SnapshotRestore.NONE
        if (snapshot.slots.isEmpty()) return SnapshotRestore.NONE
        shortTMEFGridMap = snapshot.slots
        // 모든 시각을 그 발표로 받은 스냅샷만 발표시각을 안다. 일부를 이전 값으로 채운 스냅샷은 시각별 발표를 모르니 비워 둔다
        shortTMEFIssue = if (snapshot.complete) snapshot.slots.keys.associateWith { snapshot.tmfc } else emptyMap()
        val result = if (snapshot.tmfc == expectedTmfc && snapshot.complete) SnapshotRestore.FRESH else SnapshotRestore.STALE
        logger.info("[스냅샷] 단기 복원 {} (tmfc={}, 기대 tmfc={}, slot={}, complete={}, 저장 {})",
            result, snapshot.tmfc, expectedTmfc, snapshot.slots.size, snapshot.complete, snapshot.savedAt)
        return result
    }

    /**
     * shortTMEFGridMap에서, 모든 tmef에 대해 (x, y) 좌표 셀 정보를 조회하여 반환
     * 조회 작업은 readLock을 사용하여 여러 스레드가 동시에 접근 가능하도록 함
     */
    fun getAllShortTMEFDataForCell(x: Int, y: Int): List<ShortForecastResponseDTO> {
        // 가장 가까운 유효 데이터를 찾는 로직 호출
        val nearestCellData = findNearestDataForEachTmef(x, y)
        val issue = shortTMEFIssue

        return nearestCellData.map { (tmef, cell) ->
            ShortForecastResponseDTO(
                // 내부 키는 기상청 호출용 10자리(yyyyMMddHH). 응답은 초단기와 같은 12자리(yyyyMMddHHmm)로 맞춘다.
                tmef = if (tmef.length == 10) "${tmef}00" else tmef,
                tmp = cell.tmp,
                tmx = cell.tmx,
                tmn = cell.tmn,
                vec = cell.vec,
                wsd = cell.wsd,
                sky = cell.sky,
                pty = cell.pty,
                pcp = cell.pcp,
                pop = cell.pop,
                sno = cell.sno,
                reh = cell.reh,
                // 발표시각도 tmef 와 같이 응답에서는 12자리로 맞춘다
                tmfc = issue[tmef]?.let { if (it.length == 10) "${it}00" else it }
            )
        }.sortedBy { it.tmef }
    }

    private fun findNearestDataForEachTmef(x: Int, y: Int): List<Pair<String, ShortGridCell>> =
        // 현재 스냅샷 참조를 한 번만 읽어 일관성 보장
        shortTMEFGridMap.mapNotNull { (tmef, grid) ->
            GridCellLookup.nearest(grid, x, y) { it.hasData() }?.let { tmef to it }
        }

    /**
     * 격자 결합 로직
     */
    private fun combineShortGrids(
        tmpGrid: MutableList<MutableList<Double?>>,
        tmxGrid: MutableList<MutableList<Double?>>,
        tmnGrid: MutableList<MutableList<Double?>>,
        vecGrid: MutableList<MutableList<Double?>>,
        wsdGrid: MutableList<MutableList<Double?>>,
        skyGrid: MutableList<MutableList<Double?>>,
        ptyGrid: MutableList<MutableList<Double?>>,
        popGrid: MutableList<MutableList<Double?>>,
        pcpGrid: MutableList<MutableList<Double?>>,
        snoGrid: MutableList<MutableList<Double?>>,
        rehGrid: MutableList<MutableList<Double?>>
    ): MutableList<MutableList<ShortGridCell>> {
        val numRows = tmpGrid.size
        val numCols = if (numRows > 0) tmpGrid[0].size else 0
        val combined = mutableListOf<MutableList<ShortGridCell>>()
        for (i in 0 until numRows) {
            val row = mutableListOf<ShortGridCell>()
            for (j in 0 until numCols) {
                row.add(
                    ShortGridCell(
                        tmp = tmpGrid[i][j]?.toInt(),
                        tmx = tmxGrid[i][j]?.toInt(),
                        tmn = tmnGrid[i][j]?.toInt(),
                        vec = vecGrid[i][j]?.toFloat(),
                        wsd = wsdGrid[i][j]?.toFloat(),
                        sky = skyGrid[i][j]?.toInt(),
                        pty = ptyGrid[i][j]?.toInt(),
                        pop = popGrid[i][j]?.toInt(),
                        pcp = pcpGrid[i][j]?.toFloat(),
                        sno = snoGrid[i][j]?.toFloat(),
                        reh = rehGrid[i][j]?.toInt()
                    )
                )
            }
            combined.add(row)
        }
        return combined
    }

    private fun printCenterShortGridCell(grid: MutableList<MutableList<ShortGridCell>>) {
        if (!logger.isDebugEnabled) return
        val numRows = grid.size
        val numCols = if (numRows > 0) grid[0].size else 0
        if (numRows == 0 || numCols == 0) {
            logger.debug("격자 데이터가 비어있습니다.")
            return
        }
        val centerRow = (numRows - 1) / 2
        val centerCol = (numCols - 1) / 2
        logger.debug("중앙 셀 (x: $centerCol , y: $centerRow): ${grid[centerRow][centerCol]}")
    }

    /**
     * Iterable 버전의 zip 헬퍼 함수
     * 여러 Mono의 결과를 List로 결합한 후 combinator 함수를 통해 최종 결과를 생성합니다.
     */
    companion object {
        // 최근 5분 응답의 혼잡 신호 비율이 이 이상이면 보충 수집을 건너뛴다(혼잡 모드 진입 기준 30% 보다 높을 때만)
        const val REFILL_SKIP_RATIO = 0.5
        private const val ELEMENTS_PER_TMEF = 11
        private val HOUR_KEY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHH")
    }

    private fun <T, R> zipMonos(
        monos: Iterable<Mono<T>>,
        combinator: (List<T>) -> R
    ): Mono<R> {
        return Mono.zip(monos) { results ->
            // 결과는 Array<Any?> 타입이므로, 안전하게 캐스팅 후 List로 변환합니다.
            val list = results.map { it as T }
            combinator(list)
        }
    }
}