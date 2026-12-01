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
     * 지금 시각에 기대하는 가장 최근 중기 발표시각(tmFc, yyyyMMddHHmm). 중기 예보는 06시·18시에 발표된다.
     * 06:00~17:59 → 오늘 0600, 18:00~ → 오늘 1800, 00:00~05:59 → 어제 1800.
     */
    fun getExpectedMidTmfc(now: LocalDateTime = LocalDateTime.now()): String {
        val issue = when {
            now.hour >= 18 -> now.withHour(18)
            now.hour >= 6 -> now.withHour(6)
            else -> now.minusDays(1).withHour(18)
        }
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

    fun getTMFCTimeForShort(): String {
        val current = LocalDateTime.now()

        // 패턴 시간(2,5,8,11,14,17,20,23)
        val patternHours = setOf(2, 5, 8, 11, 14, 17, 20, 23)

        // 1) 분/초/나노초를 0으로 맞춤 (정시 기준)
        var dateTime = current
            .withMinute(0)
            .withSecond(0)
            .withNano(0)

        // 2) "가장 가까운" 패턴 시각으로 이동
        //    - 현재 시각의 시(hour)가 patternHours에 없다면, 1시간씩 더하며 맞춤
        while (dateTime.hour !in patternHours) {
            dateTime = dateTime.minusHours(1)
        }

        // 3) 포맷팅하여 반환
        return dateTime.format(shortFormatter)
    }

    fun getTMEFTimesForShortForecast(): List<String> {
        // 현재 시각
        var now = LocalDateTime.now()
        val patternHours = setOf(2, 5, 8, 11, 14, 17, 20, 23)

        // 1) 분(MM)이 0이 아니라면 다음 정시로 맞춤
        if (now.minute != 0) {
            now = now.plusHours(1).withMinute(0).withSecond(0).withNano(0)
        } else {
            // 이미 정각이라면, 초/나노초만 0으로 맞춤
            now = now.withSecond(0).withNano(0)
        }

        // 2) 가장 가까운 패턴 시각(2,5,8,11,14,17,20,23)을 찾을 때까지 1시간씩 증가
        while (now.hour !in patternHours) {
            now = now.minusHours(1)
        }

        // 3) 패턴에 따라 종료 시각 결정
        val set1 = setOf(2, 5, 8, 11, 14)   // +2일 자정
        val set2 = setOf(17, 20, 23)       // +3일 자정

        val endDateTime = if (now.hour in set1) {
            now.toLocalDate().plusDays(3).atStartOfDay()
        } else {
            now.toLocalDate().plusDays(4).atStartOfDay()
        }

        // ─────────────────────────────────────────────────────
        //        // 4) 1시간 후부터 리스트 생성
        // ─────────────────────────────────────────────────────
        // now가 "가장 가까운 패턴 시각"이므로, 거기서 +1시간 한 시점부터 시작
        var temp = now.plusHours(1).withMinute(0).withSecond(0).withNano(0)

        // 결과 리스트
        val result = mutableListOf<LocalDateTime>()

        // endDateTime까지 1시간 간격으로 추가
        while (!temp.isAfter(endDateTime)) {
            result.add(temp)
            temp = temp.plusHours(1)
        }

        return result.map { it.format(shortFormatter) }
    }
}