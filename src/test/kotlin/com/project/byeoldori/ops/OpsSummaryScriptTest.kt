package com.project.byeoldori.ops

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.LoggingEvent
import com.project.byeoldori.forecast.api.KmaFailures
import io.netty.handler.timeout.ReadTimeoutException
import net.logstash.logback.encoder.LogstashEncoder
import net.logstash.logback.fieldnames.LogstashFieldNames
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.reactive.function.client.WebClientResponseException
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * scripts/ops-summary.sh 의 LogQL 줄 필터·정규식이 운영 로그(JSON, logback-spring.xml 의 prod 설정)를 제대로 세는지.
 *
 * 하네스: docker·curl 을 가짜로 바꾸고 스크립트를 두 번 돌린다.
 *  1) 첫 실행에서 스크립트가 Loki 에 보내는 LogQL 을 차례로 기록한다.
 *  2) 기록한 LogQL 을 작은 평가기(아래 [LogQl])로 표본 로그 줄에 돌려 Loki 응답(JSON)을 만든다.
 *  3) 두 번째 실행은 그 응답을 받아 요약을 찍고, 찍힌 숫자를 손으로 센 기대값과 비교한다.
 * 표본 로그 줄은 운영과 같은 LogstashEncoder 설정으로 만들고, 기상청 오류 문구는 실제 KmaFailures.describe 로 만든다.
 * 또 줄 필터 문구가 지금 코드의 로그 문구와 맞는지(로그 문구를 바꾸면 요약이 조용히 0 이 되는 것)도 확인한다.
 */
class OpsSummaryScriptTest {

    @TempDir lateinit var tmp: Path
    private lateinit var script: Path
    private lateinit var fakeBin: Path
    private lateinit var fakeDir: Path

    @BeforeEach
    fun setUp() {
        assumeTrue(ScriptRunner.bash != null, "bash 가 없어 운영 스크립트 테스트를 건너뜀")
        script = ScriptRunner.lfCopy("scripts/ops-summary.sh", Files.createDirectories(tmp.resolve("s")))
        fakeBin = tmp.resolve("bin")
        fakeDir = Files.createDirectories(tmp.resolve("fake"))
        ScriptRunner.writeFake(
            fakeBin, "docker",
            """
            echo "${'$'}*" >> "${'$'}FAKE_DIR/docker.log"
            echo "172.18.0.7 10.0.0.3 "
            """
        )
        ScriptRunner.writeFake(
            fakeBin, "curl",
            """
            n=${'$'}(cat "${'$'}FAKE_DIR/n" 2>/dev/null || echo 0); n=${'$'}((n+1)); echo "${'$'}n" > "${'$'}FAKE_DIR/n"
            while [ ${'$'}# -gt 0 ]; do
              case "${'$'}1" in
                --data-urlencode) shift; printf '%s' "${'$'}{1#query=}" > "${'$'}FAKE_DIR/q.${'$'}n" ;;
                http*) printf '%s' "${'$'}1" > "${'$'}FAKE_DIR/url.${'$'}n" ;;
              esac
              shift
            done
            if [ -f "${'$'}FAKE_DIR/r.${'$'}n" ]; then cat "${'$'}FAKE_DIR/r.${'$'}n"; else echo '{"status":"success","data":{"resultType":"vector","result":[]}}'; fi
            """
        )
    }

    private fun runScript(hours: String): ScriptRunner.Result {
        Files.deleteIfExists(fakeDir.resolve("n"))
        return ScriptRunner.run(script, listOf(hours), pathEnv = mapOf("FAKE_DIR" to fakeDir), fakeBin = fakeBin, workDir = tmp)
    }

    private fun recordedQueries(): List<String> =
        generateSequence(1) { it + 1 }.map { fakeDir.resolve("q.$it").toFile() }.takeWhile { it.exists() }
            .map { it.readText(Charsets.UTF_8) }.toList()

    // ───────────── 표본 로그 ─────────────

    private data class Line(val container: String, val json: String)

    private val ctx = org.slf4j.LoggerFactory.getILoggerFactory() as LoggerContext // MDC 어댑터가 붙은 실제 컨텍스트
    private val encoder = LogstashEncoder().apply {
        // logback-spring.xml 의 prod 설정과 같은 필드 이름
        fieldNames = LogstashFieldNames().apply {
            timestamp = "timestamp"; message = "message"; logger = "logger"; level = "severity"; thread = "thread"
        }
        context = ctx
        start()
    }

    private fun line(level: Level, logger: String, template: String, vararg args: Any?, container: String = "app-blue"): Line {
        val event = LoggingEvent("x", ctx.getLogger(logger), level, template, null, args)
        return Line(container, encoder.encode(event).toString(Charsets.UTF_8).trimEnd('\n', '\r'))
    }

    private fun MutableList<Line>.times(n: Int, l: Line) = repeat(n) { add(l) }

    private val gateway504 = KmaFailures.describe(
        WebClientResponseException.create(504, "Gateway Timeout", HttpHeaders.EMPTY, ByteArray(0), null)
    )
    private val readTimeout = KmaFailures.describe(
        WebClientRequestException(ReadTimeoutException.INSTANCE, HttpMethod.GET, URI("http://apihub.kma.go.kr/x"), HttpHeaders.EMPTY)
    )

    private fun sampleLogs(): List<Line> {
        val sch = "com.project.byeoldori.forecast.scheduler.GridForecastScheduler"
        val live = "com.project.byeoldori.forecast.service.LiveGridForecastService"
        val ultra = "com.project.byeoldori.forecast.service.UltraGridForecastService"
        val short = "com.project.byeoldori.forecast.service.ShortGridForecastService"
        val gov = "com.project.byeoldori.forecast.api.KmaLoadGovernor"
        val budget = "com.project.byeoldori.forecast.api.KmaRetryBudget"
        val i = Level.INFO; val w = Level.WARN; val e = Level.ERROR
        return mutableListOf<Line>().apply {
            // 실황: 주기 6, 성공 5, 요소 일부 실패 2(WARN, 504), 주기 전체 실패 1(ERROR, 504)
            times(6, line(i, sch, "실황 데이터 받아오는중..."))
            times(5, line(i, live, "실황 격자 데이터 업데이트 완료 (tmfc=202612081400)"))
            times(2, line(w, live, "실황 요소 요청 실패: {} (tmfc={})", "SKY($gateway504)", "202612081400"))
            times(1, line(e, sch, "[실황] 최대 재시도 횟수(3) 초과 → 중단(연속 3주기째): $gateway504"))
            // 초단기: 주기 4, 성공 3, 못 받은 시각 2(응답 시간 초과), 직전 값 유지 1, 전부 실패 1, 재시도 소진 1(WARN), 혼잡 건너뜀 1
            times(4, line(i, sch, "초단기예보 및 실황정보 받아오는중..."))
            times(3, line(i, ultra, "모든 tmef 데이터 업데이트 완료. 결과 개수: 6"))
            times(2, line(w, ultra, "초단기 tmef=202612081500 로드 실패, 건너뜀: $readTimeout"))
            times(1, line(w, ultra, "초단기 {}개 시각을 이번 주기에 못 받아 직전 값을 유지합니다: {}", 2, listOf("202612081500", "202612081600")))
            times(1, line(w, ultra, "초단기 전체 데이터가 비어 있어 기존 캐시를 유지합니다."))
            times(1, line(w, sch, "[초단기예보] 최대 재시도 횟수(3) 초과 → 이번 주기 중단(연속 1주기째, 직전 값 유지·다음 주기에 다시 받음): $readTimeout"))
            times(1, line(w, ultra, "초단기: 기상청 혼잡으로 직전 주기에 하나도 받지 못해 이번 주기는 건너뜁니다(받아 둔 값 유지)"))
            // 단기: 주기 2, 성공 1, 못 받은 시각 1, 직전 값 유지 1, 재시도 소진 1(ERROR)
            times(2, line(i, sch, "단기예보 받아오는중..."))
            times(1, line(i, short, "모든 short tmef 데이터 업데이트 완료. 결과 개수: 30"))
            times(1, line(w, short, "단기 tmef=202612081800 로드 실패, 건너뜀: $gateway504"))
            times(1, line(w, short, "단기 {}개 시각을 이번 주기에 못 받아 직전 값을 유지합니다: {}", 1, listOf("202612081800")))
            times(1, line(e, sch, "[단기예보] 최대 재시도 횟수(3) 초과 → 중단(연속 1주기째): $gateway504"))
            // 보충 수집의 tmef 실패는 정규 단기 "못 받은 시각"으로 세지 않는다
            times(1, line(w, short, "단기 보충 tmef=202612081800 로드 실패, 건너뜀: $gateway504"))
            // 중기: 수집 2, 재시도 소진 1
            times(2, line(i, sch, "중기 예보 수집·병합·저장 시작..."))
            times(1, line(e, sch, "[중기예보] 최대 재시도 횟수(3) 초과 → 중단(연속 1주기째): IllegalStateException: 파싱 실패"))
            // 혼잡 모드: 진입 2, 해제 2(머문 시간 300초 + 420초 = 12분)
            times(2, line(w, gov, "기상청 혼잡 모드 진입: 최근 {}분 응답 {}건 중 혼잡 신호 {}건({}%) — 재요청 간격을 늘리고 동시 처리 수를 줄인다", 10, 40, 20, 50))
            times(1, line(i, gov, "기상청 혼잡 모드 해제: 머문 시간 {}초, 최근 {}분 응답 {}건 중 혼잡 신호 {}건", 300, 10, 40, 2))
            times(1, line(i, gov, "기상청 혼잡 모드 해제: 머문 시간 {}초, 최근 {}분 응답 {}건 중 혼잡 신호 {}건", 420, 10, 50, 1))
            // 단기 보충: 실행 2(요청 21+14), 채움 2+0, 건너뜀 2(그중 혼잡 1). "정규 수집이 도는 중"은 건너뜀으로 세지 않는다
            times(1, line(i, short, "[단기 보충] 시작: tmfc={}, 못 받은 시각 {}개, 기상청 요청 {}건", "202612081100", 3, 21))
            times(1, line(i, short, "[단기 보충] 시작: tmfc={}, 못 받은 시각 {}개, 기상청 요청 {}건", "202612081400", 2, 14))
            times(1, line(i, short, "[단기 보충] tmfc={}: {}개 중 {}개 채움, 남은 {}개", "202612081100", 3, 2, 1))
            times(1, line(i, short, "[단기 보충] tmfc={}: {}개 중 0개 채움, 남은 {}개", "202612081400", 2, 2))
            times(1, line(i, short, "[단기 보충] 최근 기상청 실패 비율 {}% 라 건너뜀(못 받은 시각 {}개)", 60, 4))
            times(1, line(i, short, "[단기 보충] 기상청 혼잡 모드라 건너뜀(못 받은 시각 {}개, tmfc={} 보충을 혼잡으로 건너뛴 {}번째)", 4, "202612081700", 1))
            times(1, line(i, short, "[단기 보충] 정규 수집이 도는 중이라 건너뜀"))
            // 재시도 예산 소진 1
            times(1, line(i, budget, "[실황] 재시도 예산 소진: 첫 요청 기준 에서 거절 — 주기 합계 첫 요청 7건, 다시 보냄 5건, 다시 보내지 않고 실패 처리 2건(그 시각·요소는 직전 값 유지)"))
            // 앱이 아닌 컨테이너의 같은 문구는 세지 않는다
            times(3, line(i, sch, "실황 데이터 받아오는중...", container = "nginx"))
            times(1, line(e, sch, "[실황] 최대 재시도 횟수(3) 초과 → 중단 $gateway504", container = "nginx"))
        }
    }

    private fun lokiResponse(value: Long): String =
        if (value == 0L) """{"status":"success","data":{"resultType":"vector","result":[]}}"""
        else """{"status":"success","data":{"resultType":"vector","result":[{"metric":{},"value":[1765180800.123,"$value"]}]}}"""

    @Test
    fun `표본 로그를 수집기별로 정확히 세어 요약한다(앱 컨테이너만, 다른 수집기 문구와 섞이지 않음)`() {
        // 1) LogQL 기록
        val first = runScript("6")
        assertThat(first.code).describedAs(first.err).isZero()
        val queries = recordedQueries()
        assertThat(queries).hasSize(31)
        assertThat(fakeDir.resolve("url.1").toFile().readText()).isEqualTo("http://172.18.0.7:3100/loki/api/v1/query")
        assertThat(fakeDir.resolve("docker.log").toFile().readText()).contains("inspect loki")

        // 2) 표본 로그에 평가해 응답을 준비
        val logs = sampleLogs()
        queries.forEachIndexed { idx, q ->
            Files.writeString(fakeDir.resolve("r.${idx + 1}"), lokiResponse(LogQl.parse(q).evaluate(logs.map { it.container to it.json }, "6h")))
        }

        // 3) 요약
        val r = runScript("6")
        assertThat(r.code).describedAs(r.err).isZero()
        val out = r.out.trim().lines()
        assertThat(out.first()).startsWith("별도리 수집 요약 — 지난 6시간 (").endsWith("KST 기준)")
        assertThat(out.drop(1)).containsExactly(
            "실황    주기 6 / 성공 5 (83%) / 요소 일부 실패 2 / 주기 전체 실패 1",
            "초단기  주기 4 / 성공 3 (75%) / 못 받은 시각 2 / 직전 값 유지 1 / 전부 실패 1 / 재시도 소진 1",
            "단기    주기 2 / 성공 1 (50%) / 못 받은 시각 1 / 직전 값 유지 1 / 재시도 소진 1",
            "중기    수집 2 / 재시도 소진 1",
            "로그    ERROR 3 / WARN 13 / 기상청 504 6 / 응답 시간 초과 3 / 재시도 예산 소진 주기 1",
            "단기보충 실행 2 / 기상청 요청 35건 / 채운 시각 2 / 건너뜀 2(혼잡 모드 1)",
            "혼잡    진입 2 / 해제 2 / 머문 시간 합 12분(해제된 것만) / 초단기 주기 건너뜀 1",
        )
    }

    @Test
    fun `Loki 결과가 비었거나 응답이 없으면 0 과 '-' 로 찍고 실패하지 않는다`() {
        val r = runScript("24")

        assertThat(r.code).describedAs(r.err).isZero()
        val out = r.out.trim().lines()
        assertThat(out.first()).startsWith("별도리 수집 요약 — 지난 24시간")
        assertThat(out[1]).isEqualTo("실황    주기 0 / 성공 0 (-) / 요소 일부 실패 0 / 주기 전체 실패 0")
        assertThat(out.last()).isEqualTo("혼잡    진입 0 / 해제 0 / 머문 시간 합 0분(해제된 것만) / 초단기 주기 건너뜀 0")
        // 시간 인자가 모든 질의의 범위에 들어간다
        assertThat(recordedQueries()).isNotEmpty.allSatisfy { assertThat(it).endsWith("[24h]))") }
    }

    @Test
    fun `줄 필터 문구는 지금 코드의 로그 문구와 맞는다(로그 문구를 바꾸면 이 테스트가 깨져 요약도 같이 고치게 된다)`() {
        runScript("6")
        val filters = recordedQueries().flatMap { LogQl.parse(it).filters + listOfNotNull(LogQl.parse(it).extract?.let { re -> "|~" to re }) }
            .distinct()
            // 예외 문구·JSON 키는 코드 로그 문구가 아니다
            .filterNot { (_, s) -> s.contains("\"severity\"") || s == "504 Gateway Timeout" || s == "ReadTimeoutException" }
        assertThat(filters).hasSizeGreaterThan(20)

        val messages = sourceMessageSamples()
        filters.forEach { (op, s) ->
            val anchored = s.startsWith("\"message\":\"")
            val body = s.removePrefix("\"message\":\"")
            val ok = messages.any { m ->
                when (op) {
                    "|=" -> if (anchored) m.startsWith(body) else m.contains(body)
                    else -> Regex((if (anchored) "^" else "") + body.replace("(?P<", "(?<")).containsMatchIn(m)
                }
            }
            assertThat(ok).describedAs("ops-summary 필터 %s %s 에 맞는 로그 문구가 src/main 에 없다", op, s).isTrue()
        }
    }

    /** src/main 의 문자열 리터럴에서 자리표시자({}·${'$'}x·${'$'}{..})를 숫자로, ${'$'}tag 를 수집기 이름으로 바꾼 표본 문구. */
    private fun sourceMessageSamples(): List<String> {
        val literal = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")
        val tags = listOf("실황", "초단기예보", "단기예보", "중기예보", "단기") // "단기" 는 fetchShortGrids 의 기본 tag
        return File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }
            .flatMap { f -> f.readLines().flatMap { l -> literal.findAll(l).map { it.groupValues[1] }.toList() } }
            .flatMap { s -> if (s.contains("\$tag")) tags.map { s.replace("\$tag", it) } else listOf(s) }
            .map { s ->
                s.replace(Regex("\\$\\{[^}]*\\}"), "7").replace(Regex("\\$[A-Za-z_][A-Za-z0-9_]*"), "7").replace("{}", "7")
            }
            .toList()
    }
}

/**
 * ops-summary.sh 가 만드는 모양의 LogQL 만 다루는 작은 평가기.
 *   sum(count_over_time({container=~"app-.*"} <줄 필터…> [Nh]))
 *   sum(sum_over_time({container=~"app-.*"} <줄 필터…> | regexp "<정규식>" | unwrap <이름> [Nh]))
 * 줄 필터: |= "부분 문자열", |~ "RE2 정규식". 문자열은 LogQL(Go) 규칙대로 \" 와 \\ 만 풀고, 그 밖의 \x 는 Loki 가 거부하므로 오류로 본다.
 */
internal class LogQl private constructor(
    val aggregate: String,
    val selector: String,
    val filters: List<Pair<String, String>>,
    val extract: String?,
    val unwrap: String?,
    val range: String,
) {
    fun evaluate(lines: List<Pair<String, String>>, expectRange: String): Long {
        check(range == expectRange) { "범위 $range != $expectRange" }
        val m = Regex("""\{container=~"(.*)"}""").matchEntire(selector) ?: error("선택자 형식: $selector")
        val containerRe = Regex(m.groupValues[1])
        val matched = lines.filter { (c, _) -> containerRe.matches(c) }.map { it.second }.filter { l ->
            filters.all { (op, s) -> if (op == "|=") l.contains(s) else Regex(goRe(s)).containsMatchIn(l) }
        }
        return when (aggregate) {
            "count_over_time" -> matched.size.toLong()
            "sum_over_time" -> {
                val re = Regex(goRe(extract ?: error("regexp 없음")))
                matched.sumOf { l -> re.find(l)?.groups?.get(unwrap!!)?.value?.toLong() ?: 0L }
            }
            else -> error("집계 $aggregate")
        }
    }

    companion object {
        private fun goRe(s: String) = s.replace("(?P<", "(?<")

        fun parse(q: String): LogQl {
            val head = Regex("""^sum\((count_over_time|sum_over_time)\((\{[^}]*})""").find(q) ?: error("형식: $q")
            val tail = Regex("""\s*\[(\d+h)]\)\)$""").find(q) ?: error("범위 없음: $q")
            val body = q.substring(head.range.last + 1, tail.range.first)
            val filters = mutableListOf<Pair<String, String>>()
            var extract: String? = null
            var unwrap: String? = null
            var i = 0
            fun ws() { while (i < body.length && body[i] == ' ') i++ }
            fun str(): String {
                ws()
                check(body[i] == '"') { "문자열 아님: ${body.substring(i)}" }
                i++
                val sb = StringBuilder()
                while (true) {
                    val c = body[i++]
                    when (c) {
                        '"' -> return sb.toString()
                        '\\' -> {
                            val n = body[i++]
                            check(n == '"' || n == '\\') { "LogQL 이 거부하는 escape \\$n: $q" }
                            sb.append(n)
                        }
                        else -> sb.append(c)
                    }
                }
            }
            while (true) {
                ws()
                if (i >= body.length) break
                when {
                    body.startsWith("|=", i) || body.startsWith("|~", i) -> {
                        val op = body.substring(i, i + 2); i += 2; filters += op to str()
                    }
                    body.startsWith("| regexp", i) -> { i += 8; extract = str() }
                    body.startsWith("| unwrap", i) -> {
                        i += 8; ws()
                        val start = i
                        while (i < body.length && (body[i].isLetterOrDigit() || body[i] == '_')) i++
                        unwrap = body.substring(start, i)
                    }
                    else -> error("알 수 없는 단계: ${body.substring(i)}")
                }
            }
            val aggregate = head.groupValues[1]
            check((aggregate == "sum_over_time") == (extract != null && unwrap != null)) { "sum_over_time 은 regexp+unwrap 필요: $q" }
            extract?.let { check(Regex(goRe(it)).toPattern().matcher("").groupCount() >= 1 && it.contains("(?P<$unwrap>")) { "unwrap 이름 불일치: $q" } }
            return LogQl(aggregate, head.groupValues[2], filters, extract, unwrap, tail.groupValues[1])
        }
    }
}
