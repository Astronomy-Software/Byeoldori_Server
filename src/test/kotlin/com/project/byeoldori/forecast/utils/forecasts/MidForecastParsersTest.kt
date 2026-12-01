package com.project.byeoldori.forecast.utils.forecasts

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * 기상청 중기 육상·기온 예보 텍스트 파서. 공백 구분 컬럼에서 regId/tmFc/tmEf 와 값 컬럼을 뽑는다.
 * 주석(#)·빈 줄은 건너뛰고, 숫자가 아닌 값은 0 으로 둔다.
 */
class MidForecastParsersTest {

    private val land = MidForecastParser()
    private val temp = MidTempForecastParser()

    // 기상청 응답 형식: REG_ID TM_FC TM_EF MOD STN C SKY PRE CONF WF RN_ST
    private val landBody = """
        #START7777
        # REG_ID     TM_FC        TM_EF        MOD STN C  SKY  PRE  CONF WF      RN_ST
        11B10101  202610200600 202610230000 A02  109 1  WB01 WB00 WB40 맑음      10
        11B20201  202610200600 202610231200 A02  109 1  WB03 WB09 WB40 구름많고비 60

        11H20201  202610200600 202610240000 A02  159 1  WB04 WB00 WB40 흐림      abc
        #7777END
    """.trimIndent()

    @Test
    fun `육상예보 - 주석과 빈 줄을 건너뛰고 컬럼을 매핑한다`() {
        val rows = land.parse(landBody)

        assertThat(rows).hasSize(3)
        val seoul = rows[0]
        assertThat(seoul.regId).isEqualTo("11B10101")
        assertThat(seoul.tmFc).isEqualTo("202610200600")
        assertThat(seoul.tmEf).isEqualTo("202610230000")
        assertThat(seoul.sky).isEqualTo("WB01")
        assertThat(seoul.pre).isEqualTo("WB00")
        assertThat(seoul.rnSt).isEqualTo(10)

        assertThat(rows[1].sky).isEqualTo("WB03")
        assertThat(rows[1].pre).isEqualTo("WB09")
        assertThat(rows[1].rnSt).isEqualTo(60)
    }

    @Test
    fun `육상예보 - 강수확률이 숫자가 아니면 0`() {
        val rows = land.parse(landBody)
        assertThat(rows[2].rnSt).isEqualTo(0)
    }

    @Test
    fun `육상예보 - 앞뒤 공백·탭이 섞여도 같은 결과`() {
        val tabbed = "\t 11B10101\t202610200600  202610230000\tA02 109 1 WB01 WB00 WB40 맑음 10   \r\n"
        val rows = land.parse(tabbed)
        assertThat(rows).hasSize(1)
        assertThat(rows[0].regId).isEqualTo("11B10101")
        assertThat(rows[0].rnSt).isEqualTo(10)
    }

    @Test
    fun `육상예보 - 빈 응답·주석만 있는 응답은 예외(재시도 대상)이고 본문 앞부분을 메시지에 남긴다`() {
        // 2026-11-27 06:11 기상청이 200 으로 빈 본문을 줘 저장 0건이 "성공"으로 끝났다. 빈 목록 대신 예외로 두어 재시도한다
        assertThatThrownBy { land.parse("") }
            .isInstanceOf(IllegalStateException::class.java).hasMessageContaining("(빈 응답)")
        assertThatThrownBy { land.parse("#START7777\n# dfs_file_read error (-1)\n#7777END\n") }
            .isInstanceOf(IllegalStateException::class.java).hasMessageContaining("dfs_file_read error")
        assertThatThrownBy { land.parse("\n\n   \n") }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `응답 본문 요약은 공백을 정리하고 120자에서 끊는다`() {
        assertThat(ResponseBodySummary.of(null)).isEqualTo("(빈 응답)")
        assertThat(ResponseBodySummary.of("  a \n\t b  ")).isEqualTo("a b")
        val long = ResponseBodySummary.of("x".repeat(500))
        assertThat(long).hasSize(121).endsWith("…")
    }

    @Test
    fun `육상예보 - 저장 전 id 는 0 (DB 자동 생성)`() {
        assertThat(land.parse(landBody)).allSatisfy { assertThat(it.id).isEqualTo(0L) }
    }

    @Test
    fun `날씨 문구에 띄어쓰기가 있어도 강수확률을 마지막 열에서 읽는다`() {
        // 실제 응답(2026-11-30 18시 발표분). 문구가 따옴표로 묶여 오고 안에 공백이 있다
        val response = """
            # REG_ID TM_FC        TM_EF        MOD STN C SKY  PRE  CONF WF    RN_ST
            11B00000 202611301800 202612050000 A02 109 2 WB04 WB00 없음 "흐림" 10
            11B00000 202611301800 202612051200 A02 109 2 WB04 WB09 없음 "흐리고 비" 60
            11B00000 202611301800 202612061200 A02 109 2 WB03 WB09 없음 "구름많고 한때 비" 70
        """.trimIndent()

        val rows = MidForecastParser().parse(response)

        assertThat(rows.map { it.rnSt }).containsExactly(10, 60, 70)
        assertThat(rows.map { it.sky }).containsExactly("WB04", "WB04", "WB03")
        assertThat(rows.map { it.pre }).containsExactly("WB00", "WB09", "WB09")
    }

    // 기상청 응답 형식: REG_ID TM_FC TM_EF MOD STN C MIN MAX MIN_L MIN_H MAX_L MAX_H
    private val tempBody = """
        #START7777
        # REG_ID     TM_FC        TM_EF        MOD STN C  MIN MAX MIN_L MIN_H MAX_L MAX_H
        11B10101  202610200600 202610230000 A02  109 1   5  15  -1  1  -1  1
        11H20201  202610200600 202610230000 A02  159 1  -3   7  -1  1  -1  1
        11C20401  202610200600 202610230000 A02  133 1   -  -   -  -   -  -
        #7777END
    """.trimIndent()

    @Test
    fun `기온예보 - 최저·최고 기온을 정수로 읽고 음수도 처리한다`() {
        val rows = temp.parse(tempBody)

        assertThat(rows).hasSize(3)
        assertThat(rows[0].regId).isEqualTo("11B10101")
        assertThat(rows[0].min).isEqualTo(5)
        assertThat(rows[0].max).isEqualTo(15)
        assertThat(rows[1].min).isEqualTo(-3)
        assertThat(rows[1].max).isEqualTo(7)
    }

    @Test
    fun `기온예보 - 결측 표시(-)는 0`() {
        val rows = temp.parse(tempBody)
        assertThat(rows[2].min).isEqualTo(0)
        assertThat(rows[2].max).isEqualTo(0)
    }

    @Test
    fun `기온예보 - 빈 응답·주석만 있는 응답은 예외(재시도 대상)`() {
        assertThatThrownBy { temp.parse("") }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { temp.parse("# only comment") }
            .isInstanceOf(IllegalStateException::class.java).hasMessageContaining("only comment")
    }

    @Test
    fun `정상 줄이 하나도 없는 응답은 예외로 두어 스케줄러가 재시도하게 한다`() {
        // 오류 문구만 온 응답은 저장할 게 없으므로 빈 목록 대신 예외(재시도 대상)로 둔다 (#179)
        assertThatThrownBy { land.parse("Authentication failed") }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { temp.parse("11B10101 202610200600 202610230000") }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `컬럼이 부족한 줄은 건너뛰고 나머지는 파싱해야 한다`() {
        val mixed = "11B10101  202610200600 202610230000 A02 109 1 WB01 WB00 WB40 맑음 10\n" +
            "Service temporarily unavailable\n" +
            "11B20201  202610200600 202610231200 A02 109 1 WB03 WB09 WB40 구름많고비 60\n"
        assertThatCode { land.parse(mixed) }.doesNotThrowAnyException()
        assertThat(land.parse(mixed).map { it.regId }).containsExactly("11B10101", "11B20201")
    }
}
