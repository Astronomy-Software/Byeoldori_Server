package com.project.byeoldori.ai.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.ai.dto.StarmapStep
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class StarmapStepSanitizerTest {

    private val mapper = ObjectMapper()
    private fun steps(json: String, max: Int = 12): List<StarmapStep> =
        StarmapStepSanitizer.sanitize(mapper.readTree(json), max)

    @Test
    fun `허용 목록 밖의 type 과 객체가 아닌 항목은 버린다`() {
        val result = steps(
            """[{"type":"show-image","imageUrl":"http://x"},{"type":"quiz"},"camera-move",42,null,
                {"type":"camera-move","target":"Rigel"},{"target":"Rigel"},{"type":"CLEAR-OVERLAYS"}]"""
        )
        assertThat(result).containsExactly(StarmapStep(type = "camera-move", target = "Rigel"))
    }

    @Test
    fun `여섯 가지 동작을 엔진 필드 이름 그대로 통과시킨다`() {
        val result = steps(
            """[
              {"type":"clear-overlays"},
              {"type":"camera-move","target":"Betelgeuse","duration":2.5},
              {"type":"highlight-stars","stars":["Betelgeuse","Rigel"],"color":[1,0.3,0.1,1]},
              {"type":"draw-line","from":"Betelgeuse","to":"Rigel","lineColor":[0.3,0.6,1,0.9]},
              {"type":"toggle-constellation","constellationLines":true,"constellationLabels":false},
              {"type":"set-time","time":"2026-12-24T21:00:00+09:00"}
            ]"""
        )
        assertThat(result).containsExactly(
            StarmapStep(type = "clear-overlays"),
            StarmapStep(type = "camera-move", target = "Betelgeuse", duration = 2.5),
            StarmapStep(type = "highlight-stars", stars = listOf("Betelgeuse", "Rigel"), color = listOf(1.0, 0.3, 0.1, 1.0)),
            StarmapStep(type = "draw-line", from = "Betelgeuse", to = "Rigel", lineColor = listOf(0.3, 0.6, 1.0, 0.9)),
            StarmapStep(type = "toggle-constellation", constellationLines = true, constellationLabels = false),
            StarmapStep(type = "set-time", time = "2026-12-24T12:00:00Z"),
        )
    }

    @Test
    fun `set-time 은 브라우저가 읽는 UTC 형식(Z)으로 바꾼다`() {
        val result = steps(
            """[{"type":"set-time","time":"2026-12-24T21:00:00.5+09:00"},{"type":"set-time","time":"2026-12-24T21:00:00+09:00:30"},
                {"type":"set-time","time":"2026-12-24T12:00:00Z"}]"""
        )
        assertThat(result.map { it.time }).containsExactly("2026-12-24T12:00:00.500Z", "2026-12-24T11:59:30Z", "2026-12-24T12:00:00Z")
    }

    @Test
    fun `문자열은 공백·제어 문자를 정리하고 40자로 자른다`() {
        val long = "A".repeat(100)
        val result = steps("""[{"type":"camera-move","target":"  Bet\u0000el\ngeuse  "},{"type":"camera-move","target":"$long"},{"type":"camera-move","target":"   "}]""")
        assertThat(result.map { it.target }).containsExactly("Betelgeuse", "A".repeat(40))
    }

    @Test
    fun `색은 0~1 로 맞추고 3개면 불투명도 1 을 붙이며 형식이 틀리면 색만 뺀다`() {
        val result = steps(
            """[
              {"type":"highlight-stars","stars":["Vega"],"color":[2,-1,0.5,9]},
              {"type":"highlight-stars","stars":["Vega"],"color":[0.2,0.4,0.6]},
              {"type":"highlight-stars","stars":["Vega"],"color":[1,"red",0,1]},
              {"type":"highlight-stars","stars":["Vega"],"color":[1,1]},
              {"type":"draw-line","from":"Vega","to":"Deneb","lineColor":[5,5,5,5]}
            ]"""
        )
        assertThat(result.map { it.color }).containsExactly(
            listOf(1.0, 0.0, 0.5, 1.0), listOf(0.2, 0.4, 0.6, 1.0), null, null, null,
        )
        assertThat(result[4].lineColor).containsExactly(1.0, 1.0, 1.0, 1.0)
    }

    @Test
    fun `이동 시간은 범위 안으로 맞추고 숫자가 아니면 뺀다`() {
        val result = steps(
            """[{"type":"camera-move","target":"Vega","duration":999},{"type":"camera-move","target":"Vega","duration":0},
                {"type":"camera-move","target":"Vega","duration":"3"}]"""
        )
        assertThat(result.map { it.duration }).containsExactly(StarmapStepSanitizer.MAX_DURATION, StarmapStepSanitizer.MIN_DURATION, null)
    }

    @Test
    fun `동작은 최대 개수까지, 별 목록은 12개까지 중복 없이`() {
        val many = (1..20).joinToString(",") { """{"type":"camera-move","target":"Star$it"}""" }
        assertThat(steps("[$many]")).hasSize(12)
        assertThat(steps("[$many]", max = 3)).hasSize(3)

        val stars = (1..20).joinToString(",") { "\"S$it\"" }
        val highlighted = steps("""[{"type":"highlight-stars","stars":["S1",$stars]}]""").single().stars!!
        assertThat(highlighted).hasSize(12).doesNotHaveDuplicates().startsWith("S1", "S2")
    }

    @Test
    fun `필수 값이 빠지거나 비면 동작을 버린다`() {
        val result = steps(
            """[
              {"type":"camera-move"},
              {"type":"highlight-stars","stars":[]},
              {"type":"highlight-stars","stars":[1,2," "]},
              {"type":"draw-line","from":"Vega"},
              {"type":"toggle-constellation"},
              {"type":"set-time","time":"내일 밤"},
              {"type":"set-time","time":"2026-12-24T21:00:00"},
              {"type":"set-time","time":"9999-12-24T21:00:00+09:00"}
            ]"""
        )
        assertThat(result).isEmpty()
    }

    @Test
    fun `camera-move 의 fov 는 1~120도로 묶고 숫자가 아니면 뺀다`() {
        val result = steps(
            """[{"type":"camera-move","target":"Jupiter","fov":2.5},{"type":"camera-move","target":"Jupiter","fov":0},
                {"type":"camera-move","target":"Jupiter","fov":500},{"type":"camera-move","target":"Jupiter","fov":"10"}]"""
        )
        assertThat(result.map { it.fov }).containsExactly(2.5, StarmapStepSanitizer.MIN_FOV, StarmapStepSanitizer.MAX_FOV, null)
        assertThat(result).allMatch { it.target == "Jupiter" }
    }

    @Test
    fun `look-at 은 방위각을 0~360 으로 돌려 맞추고 고도·시야를 범위로 묶는다`() {
        val result = steps(
            """[
              {"type":"look-at","az":180,"alt":30,"fov":90},
              {"type":"look-at","az":-90,"alt":120},
              {"type":"look-at","az":720,"alt":-100,"fov":0.1},
              {"type":"look-at","az":360.5,"alt":0,"fov":1000}
            ]"""
        )
        assertThat(result).containsExactly(
            StarmapStep(type = "look-at", az = 180.0, alt = 30.0, fov = 90.0),
            StarmapStep(type = "look-at", az = 270.0, alt = 90.0),
            StarmapStep(type = "look-at", az = 0.0, alt = -90.0, fov = StarmapStepSanitizer.MIN_FOV),
            StarmapStep(type = "look-at", az = 0.5, alt = 0.0, fov = StarmapStepSanitizer.MAX_FOV),
        )
    }

    @Test
    fun `look-at 은 방위각이나 고도가 숫자로 없으면 버린다`() {
        val result = steps(
            """[{"type":"look-at","alt":30},{"type":"look-at","az":180},{"type":"look-at","az":"남","alt":30},
                {"type":"look-at","az":180,"alt":null},{"type":"look-at","target":"Vega"}]"""
        )
        assertThat(result).isEmpty()
    }

    @Test
    fun `방위각 정규화는 늘 0 이상 360 미만`() {
        listOf(-1e-20, -0.0, 0.0, 359.999, 360.0, -360.0, 1e12, -1e12).forEach {
            assertThat(StarmapStepSanitizer.normalizeAzimuth(it)).describedAs("$it").isGreaterThanOrEqualTo(0.0).isLessThan(360.0)
        }
        assertThat(StarmapStepSanitizer.normalizeAzimuth(-0.0)).isEqualTo(0.0)
        assertThat(1.0 / StarmapStepSanitizer.normalizeAzimuth(-0.0)).isPositive() // -0.0 이 아니다
    }

    @Test
    fun `set-time 은 now 프리셋과 시간 배속을 받고 배속은 ±3600 으로 묶는다`() {
        val result = steps(
            """[
              {"type":"set-time","time":"now"},
              {"type":"set-time","time":" NOW ","timeSpeed":1},
              {"type":"set-time","timeSpeed":600},
              {"type":"set-time","timeSpeed":99999},
              {"type":"set-time","timeSpeed":-99999},
              {"type":"set-time","timeSpeed":0},
              {"type":"set-time","time":"2026-12-24T21:00:00+09:00","timeSpeed":60}
            ]"""
        )
        assertThat(result).containsExactly(
            StarmapStep(type = "set-time", time = "now"),
            StarmapStep(type = "set-time", time = "now", timeSpeed = 1.0),
            StarmapStep(type = "set-time", timeSpeed = 600.0),
            StarmapStep(type = "set-time", timeSpeed = StarmapStepSanitizer.MAX_TIME_SPEED),
            StarmapStep(type = "set-time", timeSpeed = -StarmapStepSanitizer.MAX_TIME_SPEED),
            StarmapStep(type = "set-time", timeSpeed = 0.0),
            StarmapStep(type = "set-time", time = "2026-12-24T12:00:00Z", timeSpeed = 60.0),
        )
    }

    @Test
    fun `set-time 은 엔진에 없는 프리셋·잘못된 시각·빈 동작을 버린다`() {
        val result = steps(
            """[
              {"type":"set-time"},
              {"type":"set-time","time":null},
              {"type":"set-time","timeSpeed":"600"},
              {"type":"set-time","time":"sunset"},
              {"type":"set-time","time":"night","timeSpeed":60},
              {"type":"set-time","time":"nowhere"},
              {"type":"set-time","time":123,"timeSpeed":60}
            ]"""
        )
        assertThat(result).isEmpty()
    }

    @Test
    fun `새 동작이 섞여도 동작은 최대 개수까지`() {
        val many = (1..20).joinToString(",") { """{"type":"look-at","az":$it,"alt":10}""" }
        assertThat(steps("[$many]")).hasSize(12)
    }

    @Test
    fun `steps 가 배열이 아니면 빈 목록`() {
        assertThat(StarmapStepSanitizer.sanitize(null, 12)).isEmpty()
        assertThat(StarmapStepSanitizer.sanitize(mapper.readTree("""{"type":"clear-overlays"}""") as JsonNode, 12)).isEmpty()
    }
}
