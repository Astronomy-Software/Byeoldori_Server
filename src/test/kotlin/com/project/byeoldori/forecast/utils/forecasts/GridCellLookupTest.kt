package com.project.byeoldori.forecast.utils.forecasts

import latLonToGrid
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** 위경도 → 격자 좌표 → 셀 조회가 기상청 격자 방향(첫 값이 남서쪽)과 맞는지 확인한다. */
class GridCellLookupTest {

    // 2026-12-01 21시 실황 기온. 기상청 지점 조회 API(getUltraSrtNcst) 값이고 격자 응답의 같은 칸 값과 일치했다
    private val observed = mapOf(
        (60 to 127) to 6.4,   // 서울
        (98 to 76) to 12.6,   // 부산
        (52 to 38) to 15.3,   // 제주
        (92 to 131) to 8.4,   // 강릉
        (89 to 130) to 2.7,   // 대관령
    )

    /** 기상청 응답과 같은 순서(남서쪽부터 동쪽으로, 그다음 북쪽 행)로 만든 본문을 파싱한다. 나머지 칸은 결측(NaN) */
    private fun parsed(values: Map<Pair<Int, Int>, Double>): List<List<Double>> {
        val body = (1..253).flatMap { y -> (1..149).map { x -> values[x to y]?.toString() ?: "-99.00" } }.joinToString(",")
        return GridDataParser.parseGridData(body).map { row -> row.map { it ?: Double.NaN } }
    }

    private fun find(grid: List<List<Double>>, x: Int, y: Int) = GridCellLookup.nearest(grid, x, y) { !it.isNaN() }

    @Test
    fun `격자 좌표의 셀은 기상청 지점 조회 값과 같다`() {
        val grid = parsed(observed)
        observed.forEach { (xy, value) ->
            assertThat(find(grid, xy.first, xy.second)).`as`("격자 %s", xy).isEqualTo(value)
        }
    }

    @Test
    fun `위경도로 찾아도 같은 도시의 값이 나온다`() {
        val grid = parsed(observed)
        val (seoulX, seoulY) = latLonToGrid(37.5665, 126.9780)
        val (busanX, busanY) = latLonToGrid(35.1796, 129.0756)

        assertThat(find(grid, seoulX, seoulY)).isEqualTo(6.4)
        assertThat(find(grid, busanX, busanY)).isEqualTo(12.6)
    }

    @Test
    fun `네 모서리 셀도 범위를 벗어나지 않고 찾는다`() {
        val corners = mapOf((1 to 1) to 1.0, (149 to 1) to 2.0, (1 to 253) to 3.0, (149 to 253) to 4.0)
        val grid = parsed(corners)
        corners.forEach { (xy, value) -> assertThat(find(grid, xy.first, xy.second)).isEqualTo(value) }
    }

    @Test
    fun `값이 없으면 대각선보다 가까운 옆 셀을 고르고, 5칸 밖은 쓰지 않는다`() {
        assertThat(find(parsed(mapOf((49 to 49) to 1.0, (51 to 50) to 2.0)), 50, 50)).isEqualTo(2.0)
        assertThat(find(parsed(mapOf((56 to 50) to 1.0)), 50, 50)).isNull()
    }
}
