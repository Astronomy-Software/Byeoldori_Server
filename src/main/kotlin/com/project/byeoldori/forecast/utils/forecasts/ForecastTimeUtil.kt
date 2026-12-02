package com.project.byeoldori.forecast.utils.forecasts

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

object ForecastTimeUtil {

    private val formatter = DateTimeFormatter.ofPattern("yyyyMMddHHmm")      // 초단기 tmfc용 (분 포함)
    private val shortFormatter = DateTimeFormatter.ofPattern("yyyyMMddHH")   // 단기 tmfc/tmef용 (분 없음)

    /**
     * 중기(육상·기온) 예보 API 에 넘길 발표시각 범위(tmfc1, tmfc2) — 지금 기준 지난 24시간(yyyyMMddHH).
     * 2026-11-27 부터 기상청이 두 값이 모두 없으면 헤더만 돌려준다. 24시간 창이면 직전 06시·18시 발표가 항상 들어온다.
     */
    fun getMidForecastTmfcWindow(now: LocalDateTime = LocalDateTime.now()): Pair<String, String> =
        now.minusHours(24).format(shortFormatter) to now.format(shortFormatter)

    /**
     * 지금 시각에 기대하는 가장 최근 중기 발표시각(tmFc, yyyyMMddHHmm).
     * 기상청은 2026-11-26 부터 중기예보를 18시 하루 한 번만 발표한다(그 전에는 06시·18시 두 번).
     * 그래서 06시 발표분을 기다리면 오전 수집(06:40·07:40)이 오지 않을 발표를 찾아 기상청을 두 번 더 불렀다.
     * 18:00~ → 오늘 1800, 그 전 → 어제 1800.
     */
    fun getExpectedMidTmfc(now: LocalDateTime = LocalDateTime.now()): String {
        val issue = if (now.hour >= 18) now.withHour(18) else now.minusDays(1).withHour(18)
        return issue.withMinute(0).withSecond(0).withNano(0).format(formatter)
    }

    /**
     * 실황 데이터의 발표시각(tmfc) — 현재 시각 기준 1시간 전 정각
     */
    fun getStableLiveTmfc(now: LocalDateTime = LocalDateTime.now()): String {
        val stable = now.minusHours(1).withMinute(0).withSecond(0).withNano(0)
        return stable.format(formatter)
    }

    /**
     * 초단기예보에서 유효한 발표시각(tmfc)을 계산
     * 현재 시각 기준 60분 전의 가장 가까운 30분 단위 시각을 반환
     */
    fun getStableUltraTmfc(now: LocalDateTime = LocalDateTime.now()): String {
        // 60분 전 기준으로 00 or 30분으로 맞춤
        val adjusted = now.minusMinutes(60)
        val minute = if (adjusted.minute < 30) 0 else 30
        val stable = adjusted.withMinute(minute).withSecond(0).withNano(0)
        return stable.format(formatter)
    }

    /**
     * 초단기예보 발표(tmfc)가 실제로 제공하는 시각 중 아직 지나지 않은 것(다음 정시부터).
     * 제공되는 마지막 시각은 정시 발표면 발표 시 +5시간, 30분 발표면 +6시간이다
     * (2026-12-01 실측: 21:00 → 02시, 21:30 → 03시, 22:00 → 03시). 그 뒤 시각을 요청하면 오류가 아니라 값이 모두 0 인
     * 격자가 와서 기온 0℃·습도 0% 인 예보로 나갔다. 그 뒤 시각은 단기예보에 있다.
     */
    fun getUltraTmefs(tmfc: String, now: LocalDateTime = LocalDateTime.now()): List<String> {
        val issued = LocalDateTime.parse(tmfc, formatter)
        val last = issued.withMinute(0).plusHours(if (issued.minute == 0) 5 else 6)
        val first = now.plusHours(1).withMinute(0).withSecond(0).withNano(0)
        return generateSequence(first) { it.plusHours(1) }
            .takeWhile { !it.isAfter(last) }
            .map { it.format(formatter) }
            .toList()
    }

    // 단기예보 발표 시각. 가장 최근에 지난 발표를 쓴다
    private val SHORT_ISSUE_HOURS = setOf(2, 5, 8, 11, 14, 17, 20, 23)

    private fun latestShortIssue(now: LocalDateTime): LocalDateTime =
        generateSequence(now.withMinute(0).withSecond(0).withNano(0)) { it.minusHours(1) }
            .first { it.hour in SHORT_ISSUE_HOURS }

    fun getTMFCTimeForShort(now: LocalDateTime = LocalDateTime.now()): String =
        latestShortIssue(now).format(shortFormatter)

    /**
     * 단기예보 요청 시각: 발표 1시간 뒤부터 1시간 간격. 02~14시 발표는 +3일 자정, 17~23시 발표는 +4일 자정까지.
     * 반드시 [getTMFCTimeForShort] 와 같은 발표를 기준으로 한다. 예전에는 분이 0 이 아니면 다음 정시로 올림해서,
     * 발표 직전 시간대(예: 16:30)에는 14시 발표에 17시 발표의 목록을 요청했다. 그러면 첫 몇 시각이 빠지고,
     * 제공하지 않는 시각은 값이 모두 0 인 격자로 왔다(2026-12-01 14시 발표의 12/4 23시로 확인).
     */
    fun getTMEFTimesForShortForecast(now: LocalDateTime = LocalDateTime.now()): List<String> {
        val issue = latestShortIssue(now)
        val end = issue.toLocalDate().plusDays(if (issue.hour <= 14) 3 else 4).atStartOfDay()
        return generateSequence(issue.plusHours(1)) { it.plusHours(1) }
            .takeWhile { !it.isAfter(end) }
            .map { it.format(shortFormatter) }
            .toList()
    }
}
