package com.project.byeoldori.forecast.utils.forecasts

/**
 * 기상청 격자 좌표(x: 1~149 서→동, y: 1~253 남→북)로 파싱된 격자에서 셀을 찾는다.
 * 격자 응답은 남서쪽 (1,1)부터 동쪽으로, 한 행이 끝나면 북쪽으로 이어진다 → (x, y) 는 grid[y-1][x-1].
 *
 * 2026-12-01 까지는 파서가 행을 뒤집고 1부터 세는 좌표를 0부터 세는 인덱스로 그대로 써서 남북이 뒤집힌 위치의 값을 내보냈다
 * (21시 실황: 부산·제주는 값 없음, 강릉 8.4℃ → 4℃). 기상청 지점 조회 API 와 비교해 확정했다(실황·단기 5개 도시 모두 일치).
 */
object GridCellLookup {
    private const val MAX_RADIUS = 5  // 5칸 = 25km

    // 가까운 순서(유클리드 거리)로 정렬한 이웃 위치. (0,0) 자신이 가장 먼저다
    private val OFFSETS: List<Pair<Int, Int>> =
        (-MAX_RADIUS..MAX_RADIUS).flatMap { dy -> (-MAX_RADIUS..MAX_RADIUS).map { dx -> dx to dy } }
            .sortedBy { (dx, dy) -> dx * dx + dy * dy }

    /** (x, y) 셀에 값이 없으면 사방 5칸 안에서 값이 있는 가장 가까운 셀. 없으면 null. */
    fun <C : Any> nearest(grid: List<List<C>>, x: Int, y: Int, hasData: (C) -> Boolean): C? =
        OFFSETS.firstNotNullOfOrNull { (dx, dy) ->
            grid.getOrNull(y - 1 + dy)?.getOrNull(x - 1 + dx)?.takeIf(hasData)
        }
}
