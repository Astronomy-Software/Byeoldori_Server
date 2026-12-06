package com.project.byeoldori.ai

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.ai.client.StarmapAiRequest
import com.project.byeoldori.ai.client.StarmapAiResult
import com.project.byeoldori.ai.client.StarmapAiTurn
import com.project.byeoldori.ai.config.StarmapAiConfig
import com.project.byeoldori.ai.config.StarmapAiProperties
import com.project.byeoldori.ai.service.StarmapAiQuota
import com.project.byeoldori.ai.service.StarmapAiService
import com.project.byeoldori.ai.service.StarmapStepSanitizer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mockito.Mockito.mock
import java.io.File
import java.time.ZonedDateTime

/**
 * 실제 Claude API 를 부르는 수동 점검. ANTHROPIC_LIVE_TEST=1 이고 ANTHROPIC_API_KEY 가 있을 때만 돈다(CI·평소 테스트에서는 건너뜀).
 * 운영과 같은 설정(StarmapAiConfig.createClient, 기본 StarmapAiProperties)으로 두 질문을 차례로 보낸다.
 *
 * 출력은 stop_reason, 답변 길이와 앞 80자, step 종류, 토큰 사용량만. 키·헤더·답변 전문은 출력하지 않는다.
 * 결과는 표준 출력과 build/reports/starmap-ai-live.txt 에 쓴다.
 */
@EnabledIfEnvironmentVariable(named = "ANTHROPIC_LIVE_TEST", matches = "1")
class StarmapAiLiveSmokeTest {

    @Test
    fun `실제 API 로 두 질문`() {
        val key = StarmapAiConfig.apiKey()
        assertThat(key).describedAs("ANTHROPIC_API_KEY 환경변수가 필요합니다").isNotNull()

        val props = StarmapAiProperties()
        // parse 만 쓴다(한도·Redis 는 쓰지 않음)
        val parser = StarmapAiService(null, mock(StarmapAiQuota::class.java), props, ObjectMapper())
        val report = StringBuilder()
        val history = mutableListOf<StarmapAiTurn>()

        try {
          StarmapAiConfig.createClient(key!!, props).use { client ->
            listOf("오리온자리 설명해줘", "북극성은 어디 있어?").forEachIndexed { i, question ->
                val started = System.nanoTime()
                val result = client.ask(StarmapAiRequest(question, history.toList(), ZonedDateTime.now(StarmapAiQuota.KST)))
                val ms = (System.nanoTime() - started) / 1_000_000
                val u = result.usage
                report.appendLine("Q${i + 1} stop_reason=${u.stopReason} model=${u.servedBy} durationMs=$ms")
                report.appendLine(
                    "   usage input=${u.inputTokens} output=${u.outputTokens} cache_read=${u.cacheReadTokens} cache_creation=${u.cacheWriteTokens}"
                )

                assertThat(result).describedAs("Q${i + 1} stop_reason=${u.stopReason}").isInstanceOf(StarmapAiResult.Completed::class.java)
                val parsed = parser.parse((result as StarmapAiResult.Completed).json)
                assertThat(parsed).describedAs("Q${i + 1} 응답 JSON 파싱").isNotNull()
                val types = parsed!!.steps.map { it.type }
                report.appendLine("   answer_len=${parsed.answer.length} answer_head=${parsed.answer.take(80).replace('\n', ' ')}")
                report.appendLine("   steps=${types.size} types=$types")
                assertThat(types).allMatch { it in StarmapStepSanitizer.ALLOWED_TYPES }

                history += StarmapAiTurn(StarmapAiTurn.Role.USER, question)
                history += StarmapAiTurn(StarmapAiTurn.Role.ASSISTANT, parsed.answer)
            }
          }
        } finally {
            print(report)
            File("build/reports").mkdirs()
            File("build/reports/starmap-ai-live.txt").writeText(report.toString())
        }
    }
}
