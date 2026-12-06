package com.project.byeoldori.forecast.service

import com.project.byeoldori.forecast.api.KmaCallCircuit
import com.project.byeoldori.forecast.api.KmaFailures
import com.project.byeoldori.forecast.api.KmaLoadGovernor
import com.project.byeoldori.forecast.api.KmaReachability
import com.project.byeoldori.forecast.api.KmaRetryBudgets
import com.project.byeoldori.forecast.api.KmaUnreachableException
import com.project.byeoldori.forecast.api.WeatherData
import com.project.byeoldori.forecast.dto.UltraForecastResponseDTO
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

// 단일 격자 셀 구조
data class UltraGridCell(
    val t1h: Int?,
    val vec: Int?,
    val wsd: Float?,
    val pty: Int?,
    val rn1: Float?,
    val reh: Int?,
    val sky: Int?
)

{
    // 셀에 유효한 데이터가 있는지 확인하는 헬퍼 함수
    fun hasData(): Boolean {
        return t1h != null || vec != null || wsd != null || pty != null || rn1 != null || reh != null || sky != null
    }
}

// Redis 스냅샷 직렬화용 필드 순서(바꾸면 ForecastSnapshotCodec.SCHEMA_VERSION 을 올린다)
object UltraGridCellCodec : GridCellCodec<UltraGridCell> {
    override val fieldCount = 7
    override fun field(cell: UltraGridCell, index: Int): Float? = when (index) {
        0 -> cell.t1h?.toFloat(); 1 -> cell.vec?.toFloat(); 2 -> cell.wsd; 3 -> cell.pty?.toFloat()
        4 -> cell.rn1; 5 -> cell.reh?.toFloat(); 6 -> cell.sky?.toFloat()
        else -> null
    }
    override fun cell(values: FloatArray) = UltraGridCell(
        t1h = values[0].intOrNull(), vec = values[1].intOrNull(), wsd = values[2].orNull(),
        pty = values[3].intOrNull(), rn1 = values[4].orNull(), reh = values[5].intOrNull(),
        sky = values[6].intOrNull()
    )
}

@Service
class UltraGridForecastService(
    private val weatherData: WeatherData,
    private val snapshotStore: ForecastSnapshotStore,
    private val reachability: KmaReachability = KmaReachability(),
    private val loadGovernor: KmaLoadGovernor = KmaLoadGovernor(),
    private val retryBudgets: KmaRetryBudgets = KmaRetryBudgets(loadGovernor = loadGovernor),
) {

    /**
     * tmef -> 2차원 GridCell 매핑
     * 여러 tmef에 대한 격자를 저장해둠
     */
    private val logger = LoggerFactory.getLogger(this::class.java)
    // 불변 스냅샷을 @Volatile 참조로 보관 → 갱신 시 새 Map을 만들어 참조만 한 번에 교체(원자적 swap)
    private val skipNextCycle = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var ultraTMEFGridMap: Map<String, MutableList<MutableList<UltraGridCell>>> = emptyMap()
    // tmef -> 그 격자를 받은 발표시각. 격자 참조와 따로 바뀌므로 교체 순간의 조회 하나는 표시가 한 주기 어긋날 수 있다(값 자체는 격자 참조로 일관)
    @Volatile
    private var ultraTMEFIssue: Map<String, String> = emptyMap()

    /**
     * (1) 단일 tmef에 대한 초단기예보 격자 데이터 가져오기
     * - 7개 변수(T1H, VEC, WSD, PTY, RN1, REH, SKY)를 병렬 호출 후, 2차원 GridCell로 결합
     * - Mono로 반환하여 비동기 체인에 연결 가능
     */
    fun fetchUltraShortGrid(
        tmfc: String,
        tmef: String
    ): Mono<MutableList<MutableList<UltraGridCell>>> {
        return Mono.zip(
            weatherData.fetchUltraShortForecast(tmfc, tmef, ForecastElement.T1H),
            weatherData.fetchUltraShortForecast(tmfc, tmef, ForecastElement.VEC),
            weatherData.fetchUltraShortForecast(tmfc, tmef, ForecastElement.WSD),
            weatherData.fetchUltraShortForecast(tmfc, tmef, ForecastElement.PTY),
            weatherData.fetchUltraShortForecast(tmfc, tmef, ForecastElement.RN1),
            weatherData.fetchUltraShortForecast(tmfc, tmef, ForecastElement.REH),
            weatherData.fetchUltraShortForecast(tmfc, tmef, ForecastElement.SKY),
        ).map { tuple7 ->
            // 응답 데이터 추출
            val t1hData = tuple7.t1
            val vecData = tuple7.t2
            val wsdData = tuple7.t3
            val ptyData = tuple7.t4
            val rn1Data = tuple7.t5
            val rehData = tuple7.t6
            val skyData = tuple7.t7

            // 각 데이터 파싱
            val t1hGrid = GridDataParser.parseGridData(t1hData)
            val vecGrid = GridDataParser.parseGridData(vecData)
            val wsdGrid = GridDataParser.parseGridData(wsdData)
            val ptyGrid = GridDataParser.parseGridData(ptyData)
            val rn1Grid = GridDataParser.parseGridData(rn1Data)
            val rehGrid = GridDataParser.parseGridData(rehData)
            val skyGrid = GridDataParser.parseGridData(skyData)

            // 한 요소라도 비었거나 크기가 다르면 합치다 인덱스 예외가 나므로, 이유를 담아 이 tmef 만 실패시킨다(상위에서 건너뜀)
            val incomplete = GridDataParser.incompleteGrids(linkedMapOf(
                ForecastElement.T1H to t1hGrid, ForecastElement.VEC to vecGrid, ForecastElement.WSD to wsdGrid,
                ForecastElement.PTY to ptyGrid, ForecastElement.RN1 to rn1Grid, ForecastElement.REH to rehGrid,
                ForecastElement.SKY to skyGrid,
            ))
            check(incomplete.isEmpty()) { "격자 요소 $incomplete 가 비었거나 크기가 다름 (tmfc=$tmfc, tmef=$tmef)" }
            // 제공 범위를 벗어난 시각은 오류 대신 값이 모두 0 인 격자로 온다. 전국 습도가 0% 일 수는 없으므로 습도로 가려낸다
            check(rehGrid.any { row -> row.any { it != null && it != 0.0 } }) {
                "습도가 전부 0 — 기상청이 제공하지 않는 시각 (tmfc=$tmfc, tmef=$tmef)"
            }

            // 2차원 GridCell 리스트 결합
            val combinedGrid = combineUltraGrids(
                t1hGrid, vecGrid, wsdGrid,
                ptyGrid, rn1Grid, rehGrid, skyGrid
            )

            // (디버깅) 중앙 셀 출력
            printCenterUltraGridCell(combinedGrid)

            // 각 tmef의 결과를 반환 (UltraTMEFGridMap 업데이트는 상위에서 진행)
            combinedGrid
        }
    }

    /**
     * (2) 여러 tmef를 병렬로 처리하여, 각 tmef의 2차원 GridCell 리스트를 모은다.
     * - Mono<List<Pair<tmef, 2차원 GridCell>> 형태로 반환
     */
    fun fetchUltraShortGrids(
        tmfc: String,
        tmefList: List<String>
    ): Mono<List<Pair<String, MutableList<MutableList<UltraGridCell>>>>> {
        // 아직 성공한 tmef 가 없는데 연결 단계 실패가 이어지면 남은 tmef 는 호출하지 않고 이번 주기를 중단한다(재시도는 스케줄러가 간격을 늘려서).
        // 하나라도 성공했으면 실패한 tmef 만 건너뛰고 부분 결과를 반영한다.
        val circuit = KmaCallCircuit()
        return Flux.fromIterable(tmefList)
            .flatMap({ tmef ->
                if (circuit.isOpen) return@flatMap Mono.empty<Pair<String, MutableList<MutableList<UltraGridCell>>>>()
                fetchUltraShortGrid(tmfc, tmef)
                    .map { grid -> Pair(tmef, grid) }
                    .doOnNext { circuit.onSuccess(); reachability.onSuccess() }
                    .onErrorResume { e ->
                        circuit.onFailure(e)
                        // 이 tmef 만 건너뛰고 나머지는 반영하는 처리된 실패라 WARN(주기 전체 실패는 updateAll 에서 ERROR)
                        logger.warn("초단기 tmef=$tmef 로드 실패, 건너뜀: ${KmaFailures.describe(e)}")
                        Mono.empty()
                    }
            }, loadGovernor.concurrency(3))  // KMA API 과부하 방지: 최대 3개 tmef 동시 처리(기상청이 혼잡하면 절반)
            .collectList()
            .flatMap { list ->
                if (circuit.isOpen) {
                    Mono.error(KmaUnreachableException("초단기: 기상청 연결 실패가 이어져 이번 주기 중단 (성공 ${list.size}/${tmefList.size})"))
                } else {
                    Mono.just(list)
                }
            }
    }

    /**
     * 상위 레벨에서 모든 데이터를 수집한 후, 일괄 업데이트하는 메서드
     */
    fun getDataCount(): Int = ultraTMEFGridMap.size

    /**
     * 완료를 기다릴 수 있도록 Mono<Void>를 반환한다(호출자가 성공/실패를 관찰·재시도 가능).
     * 갱신은 새 Map을 완성한 뒤 참조를 원자적으로 교체하며, 결과가 비면 기존 캐시를 보존한다.
     */
    fun updateAllUltraTMEFData(tmfc: String, tmefList: List<String>): Mono<Void> {
        // 기상청이 혼잡해 직전 주기에 하나도 받지 못했으면 이번 주기(10분)는 건너뛴다. 받아 둔 값은 그대로 쓰인다.
        if (skipNextCycle.getAndSet(false)) {
            logger.warn("초단기: 기상청 혼잡으로 직전 주기에 하나도 받지 못해 이번 주기는 건너뜁니다(받아 둔 값 유지)")
            return Mono.empty()
        }
        // 직전 주기가 기상청 연결 실패로 끝났으면 어차피 보낼 첫 요청(첫 tmef 의 T1H) 1건으로 먼저 떠본다
        // 응답 지연으로 다시 보내는 요청은 이 주기 첫 요청 수에 비례한 예산 안에서만(KmaRetryBudget). 시각마다 7요소
        return retryBudgets.withBudget("초단기", tmefList.size * 7) {
            reachability.probeThen(
                "초단기",
                probe = { weatherData.fetchUltraShortForecast(tmfc, tmefList.first(), ForecastElement.T1H) },
                cycle = { fetchUltraShortGrids(tmfc, tmefList) }
            )
        }
            .flatMap { listOfGrids ->
                if (listOfGrids.isEmpty()) {
                    logger.warn("초단기 전체 데이터가 비어 있어 기존 캐시를 유지합니다.")
                    // 혼잡해서 하나도 못 받았고 받아 둔 값이 있으면 다음 주기 하나를 쉰다(요청 42건 이상을 덜 보냄)
                    if (loadGovernor.isBusy && ultraTMEFGridMap.isNotEmpty()) skipNextCycle.set(true)
                    return@flatMap Mono.empty<Void>()
                }
                // 이번 주기에 못 받은 시각은 직전에 받아 둔 값을 유지한다. 받은 것만으로 통째로 바꾸면 그 시각이 응답에서 사라진다
                // (2026-11-30 기상청 504 가 잦은 동안 초단기 6시간 중 2시간만 내려갔다). 요청 목록에 없는 지난 시각은 버린다.
                val fetched = listOfGrids.toMap()
                val previous = ultraTMEFGridMap
                val previousIssue = ultraTMEFIssue
                val wanted = tmefList.distinct()
                val newMap = LinkedHashMap<String, MutableList<MutableList<UltraGridCell>>>(wanted.size)
                val newIssue = HashMap<String, String>(wanted.size)
                val kept = ArrayList<String>()
                wanted.forEach { tmef ->
                    val grid = fetched[tmef] ?: previous[tmef]?.also { kept += tmef } ?: return@forEach
                    newMap[tmef] = grid
                    (if (tmef in fetched) tmfc else previousIssue[tmef])?.let { newIssue[tmef] = it }
                }
                ultraTMEFGridMap = newMap  // 원자적 참조 교체
                ultraTMEFIssue = newIssue
                logger.info("모든 tmef 데이터 업데이트 완료. 결과 개수: ${listOfGrids.size}")
                if (kept.isNotEmpty()) {
                    logger.warn("초단기 {}개 시각을 이번 주기에 못 받아 직전 값을 유지합니다: {}", kept.size, kept)
                }
                // 다음 배포의 새 컨테이너가 기상청 재적재 없이 올릴 수 있게 Redis 에 남긴다
                // 일부 tmef 가 빠졌으면 complete=false 로 남겨, 다음 기동에서 같은 발표여도 기상청에서 다시 받게 한다
                // 직전 값으로 유지한 시각이 있어도 complete=false (이번 발표분으로 받은 것이 아니다)
                val complete = fetched.size >= wanted.size
                snapshotStore.saveAsync(ForecastSnapshotKind.ULTRA, tmfc, newMap, UltraGridCellCodec, complete)
            }
            .doOnError { e ->
                reachability.onCycleError(e)
                logger.warn("초단기 전체 데이터 업데이트 실패: ${KmaFailures.describe(e)}")  // 재시도·최종 실패 ERROR 는 GridForecastScheduler 가 남긴다
            }
            .then()
    }

    /**
     * 기동 시 Redis 스냅샷을 메모리에 올린다(메모리가 비어 있을 때만).
     * 같은 발표(tmfc)이고 모든 tmef 를 담았으면 FRESH(기상청 재적재 생략),
     * 이전 발표이거나 일부 tmef 만 담긴 스냅샷이면 STALE(대체값으로 두고 기상청에서 새로 받음).
     */
    fun restoreSnapshot(expectedTmfc: String): SnapshotRestore {
        if (ultraTMEFGridMap.isNotEmpty()) return SnapshotRestore.NONE
        val snapshot = snapshotStore.load(ForecastSnapshotKind.ULTRA, UltraGridCellCodec) ?: return SnapshotRestore.NONE
        if (snapshot.slots.isEmpty()) return SnapshotRestore.NONE
        ultraTMEFGridMap = snapshot.slots
        // 모든 시각을 그 발표로 받은 스냅샷만 발표시각을 안다. 일부를 이전 값으로 채운 스냅샷은 시각별 발표를 모르니 비워 둔다
        ultraTMEFIssue = if (snapshot.complete) snapshot.slots.keys.associateWith { snapshot.tmfc } else emptyMap()
        val result = if (snapshot.tmfc == expectedTmfc && snapshot.complete) SnapshotRestore.FRESH else SnapshotRestore.STALE
        logger.info("[스냅샷] 초단기 복원 {} (tmfc={}, 기대 tmfc={}, slot={}, complete={}, 저장 {})",
            result, snapshot.tmfc, expectedTmfc, snapshot.slots.size, snapshot.complete, snapshot.savedAt)
        return result
    }



    /**
     * tmef -> GridCell 2차원 리스트 맵에서
     * 모든 tmef에 대해 (x, y) 좌표 셀 정보를 조회하여 반환
     * 조회 작업은 readLock을 사용하여 여러 스레드가 동시에 접근 가능하도록 함
     */
    fun getAllUltraTMEFDataForCell(x: Int, y: Int): List<UltraForecastResponseDTO> {
        // 가장 가까운 유효 데이터를 찾는 로직 호출
        val nearestCellData = findNearestDataForEachTmef(x, y)
        val issue = ultraTMEFIssue

        return nearestCellData.map { (tmef, cell) ->
            UltraForecastResponseDTO(
                tmef = tmef,
                t1h = cell.t1h,
                vec = cell.vec,
                wsd = cell.wsd,
                pty = cell.pty,
                rn1 = cell.rn1,
                reh = cell.reh,
                sky = cell.sky,
                tmfc = issue[tmef]
            )
        }.sortedBy { it.tmef }
    }

    // 주변 탐색 로직 추가 -> 탐색 반경은 5칸(25km)
    private fun findNearestDataForEachTmef(x: Int, y: Int): List<Pair<String, UltraGridCell>> =
        // 현재 스냅샷 참조를 한 번만 읽어 일관성 보장
        ultraTMEFGridMap.mapNotNull { (tmef, grid) ->
            GridCellLookup.nearest(grid, x, y) { it.hasData() }?.let { tmef to it }
        }

    /**
     * 격자 결합 로직
     */
    private fun combineUltraGrids(
        t1hGrid: MutableList<MutableList<Double?>>,
        vecGrid: MutableList<MutableList<Double?>>,
        wsdGrid: MutableList<MutableList<Double?>>,
        ptyGrid: MutableList<MutableList<Double?>>,
        rn1Grid: MutableList<MutableList<Double?>>,
        rehGrid: MutableList<MutableList<Double?>>,
        skyGrid: MutableList<MutableList<Double?>>,
    ): MutableList<MutableList<UltraGridCell>> {
        val numRows = t1hGrid.size
        val numCols = if (numRows > 0) t1hGrid[0].size else 0
        val combined = mutableListOf<MutableList<UltraGridCell>>()

        for (i in 0 until numRows) {
            val row = mutableListOf<UltraGridCell>()
            for (j in 0 until numCols) {
                row.add(
                    UltraGridCell(
                        t1h = t1hGrid[i][j]?.toInt(),
                        vec = vecGrid[i][j]?.toInt(),
                        wsd = wsdGrid[i][j]?.toFloat(),
                        pty = ptyGrid[i][j]?.toInt(),
                        rn1 = rn1Grid[i][j]?.toFloat(),
                        reh = rehGrid[i][j]?.toInt(),
                        sky = skyGrid[i][j]?.toInt()
                    )
                )
            }
            combined.add(row)
        }
        return combined
    }

    private fun printCenterUltraGridCell(grid: MutableList<MutableList<UltraGridCell>>) {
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
}