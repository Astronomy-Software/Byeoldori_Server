package com.project.byeoldori.ai.service

import com.fasterxml.jackson.databind.JsonNode
import com.project.byeoldori.ai.dto.StarmapStep
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * 모델이 만든 별지도 동작을 웹으로 보내기 전에 다시 거른다. 구조화 출력이 형식은 맞춰 주지만
 * 숫자 범위·문자열 길이는 보장하지 않고, 모델 출력은 신뢰할 입력이 아니기 때문이다.
 *
 * - 허용 목록 밖의 type, 필수 값이 빠진 동작은 버린다.
 * - 문자열은 앞뒤 공백·제어 문자를 지우고 [MAX_NAME] 자로 자른다.
 * - 숫자는 범위 안으로 맞추고(색 0~1, 이동 시간 [MIN_DURATION]~[MAX_DURATION]초, 시야 [MIN_FOV]~[MAX_FOV]도,
 *   방위각 0~360도(돌려 맞춤), 고도 -90~90도, 시간 배속 ±[MAX_TIME_SPEED]), 유한하지 않은 값은 버린다.
 * - set-time 의 time 은 오프셋이 있는 ISO 시각이나 [TIME_NOW](지금 시각으로 되돌림)만 받는다.
 * - 동작은 최대 maxSteps 개, 한 동작의 별은 최대 [MAX_STARS] 개.
 */
object StarmapStepSanitizer {
    const val MAX_NAME = 40
    const val MAX_STARS = 12
    const val MIN_DURATION = 0.5
    const val MAX_DURATION = 10.0
    const val MIN_FOV = 1.0
    const val MAX_FOV = 120.0
    const val MAX_TIME_SPEED = 3600.0
    /** 웹 교육 엔진이 아는 set-time 프리셋(지금 시각). 해 질 녘·밤 같은 프리셋은 엔진에 없다. */
    const val TIME_NOW = "now"
    private const val MIN_YEAR = 1800
    private const val MAX_YEAR = 2200

    val ALLOWED_TYPES = setOf(
        "camera-move", "look-at", "highlight-stars", "draw-line", "toggle-constellation", "set-time", "clear-overlays",
    )

    fun sanitize(steps: JsonNode?, maxSteps: Int): List<StarmapStep> {
        if (steps == null || !steps.isArray) return emptyList()
        return steps.asSequence()
            .mapNotNull { sanitizeOne(it) }
            .take(maxSteps.coerceAtLeast(0))
            .toList()
    }

    private fun sanitizeOne(node: JsonNode): StarmapStep? {
        if (!node.isObject) return null
        val type = node.get("type")?.takeIf { it.isTextual }?.asText()?.trim() ?: return null
        return when (type) {
            "camera-move" -> {
                val target = name(node.get("target")) ?: return null
                StarmapStep(
                    type = type,
                    target = target,
                    duration = number(node.get("duration"))?.coerceIn(MIN_DURATION, MAX_DURATION),
                    fov = fov(node.get("fov")),
                )
            }
            "look-at" -> {
                val az = number(node.get("az")) ?: return null
                val alt = number(node.get("alt")) ?: return null
                StarmapStep(type = type, az = normalizeAzimuth(az), alt = alt.coerceIn(-90.0, 90.0), fov = fov(node.get("fov")))
            }
            "highlight-stars" -> {
                val stars = node.get("stars")?.takeIf { it.isArray }
                    ?.mapNotNull { name(it) }?.distinct()?.take(MAX_STARS)
                    ?.takeIf { it.isNotEmpty() } ?: return null
                StarmapStep(type = type, stars = stars, color = color(node.get("color")))
            }
            "draw-line" -> {
                val from = name(node.get("from")) ?: return null
                val to = name(node.get("to")) ?: return null
                StarmapStep(type = type, from = from, to = to, lineColor = color(node.get("lineColor")))
            }
            "toggle-constellation" -> {
                val lines = bool(node.get("constellationLines"))
                val labels = bool(node.get("constellationLabels"))
                val images = bool(node.get("constellationImages"))
                if (lines == null && labels == null && images == null) return null
                StarmapStep(type = type, constellationLines = lines, constellationLabels = labels, constellationImages = images)
            }
            "set-time" -> {
                val timeNode = node.get("time")?.takeUnless { it.isNull }
                // time 을 적었는데 읽을 수 없으면(모델이 시각을 잘못 만든 것) 동작 전체를 버린다
                val time = if (timeNode == null) null else (presetOrIsoTime(timeNode) ?: return null)
                val speed = number(node.get("timeSpeed"))?.coerceIn(-MAX_TIME_SPEED, MAX_TIME_SPEED)
                if (time == null && speed == null) return null
                StarmapStep(type = type, time = time, timeSpeed = speed)
            }
            "clear-overlays" -> StarmapStep(type = type)
            else -> null
        }
    }

    /** 천체 이름: 문자열만, 제어 문자 제거·공백 정리 후 [MAX_NAME] 자까지. 비면 null. */
    internal fun name(node: JsonNode?): String? {
        if (node == null || !node.isTextual) return null
        val cleaned = node.asText()
            .filterNot { Character.isISOControl(it) }
            .trim()
            .replace(Regex("\\s+"), " ")
            .take(MAX_NAME)
            .trim()
        return cleaned.ifEmpty { null }
    }

    private fun number(node: JsonNode?): Double? =
        node?.takeIf { it.isNumber }?.asDouble()?.takeIf { it.isFinite() }

    private fun bool(node: JsonNode?): Boolean? = node?.takeIf { it.isBoolean }?.asBoolean()

    /** [r,g,b] 또는 [r,g,b,a]. 각 값은 0~1 로 맞추고, a 가 없으면 1. 형식이 다르면 색을 빼고(엔진 기본색) 동작은 살린다. */
    internal fun color(node: JsonNode?): List<Double>? {
        if (node == null || !node.isArray || node.size() !in 3..4) return null
        val values = node.map { number(it) ?: return null }.map { it.coerceIn(0.0, 1.0) }
        return if (values.size == 3) values + 1.0 else values
    }

    private fun fov(node: JsonNode?): Double? = number(node)?.coerceIn(MIN_FOV, MAX_FOV)

    /** 방위각을 0 이상 360 미만으로 돌려 맞춘다(-90 → 270, 360 → 0). */
    internal fun normalizeAzimuth(az: Double): Double {
        val r = az % 360.0
        val wrapped = if (r < 0) r + 360.0 else r + 0.0 // + 0.0: -0.0 을 0.0 으로
        return if (wrapped >= 360.0) 0.0 else wrapped // 아주 작은 음수 + 360 이 반올림되어 360 이 되는 경우
    }

    private fun presetOrIsoTime(node: JsonNode): String? {
        if (node.isTextual && node.asText().trim().equals(TIME_NOW, ignoreCase = true)) return TIME_NOW
        return isoTime(node)
    }

    /** 오프셋이 있는 ISO-8601 만 받는다(오프셋이 없으면 브라우저마다 해석이 달라진다). */
    private fun isoTime(node: JsonNode?): String? {
        val text = node?.takeIf { it.isTextual }?.asText()?.trim()?.takeIf { it.length <= MAX_NAME } ?: return null
        val parsed = try {
            OffsetDateTime.parse(text)
        } catch (e: DateTimeParseException) {
            return null
        }
        if (parsed.year !in MIN_YEAR..MAX_YEAR) return null
        // 브라우저 Date 가 늘 읽을 수 있는 UTC 형식(…Z)으로 내보낸다(초 단위 오프셋 등은 JS 표준 형식이 아니다)
        return parsed.toInstant().toString()
    }
}
