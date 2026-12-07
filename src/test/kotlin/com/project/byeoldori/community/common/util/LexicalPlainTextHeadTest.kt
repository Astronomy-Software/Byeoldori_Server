package com.project.byeoldori.community.common.util

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * 목록 쿼리는 본문 앞부분만 읽는다. summarizeHead 가 값을 내면 그 값은 본문 전체로 만든 summarize 와 같아야 하고,
 * 같다고 보장할 수 없으면 null(호출자가 본문 전체를 읽음)이어야 한다.
 */
class LexicalPlainTextHeadTest {

    private fun textNode(t: String) =
        """{"detail":0,"format":0,"mode":"normal","style":"","text":"$t","type":"text","version":1}"""

    private fun paragraph(vararg texts: String) =
        """{"children":[${texts.joinToString(",") { textNode(it) }}],"direction":"ltr","format":"","indent":0,"type":"paragraph","version":1,"textFormat":0,"textStyle":""}"""

    private fun lexical(paragraphs: List<String>) =
        """{"root":{"children":[${paragraphs.joinToString(",")}],"direction":"ltr","format":"","indent":0,"type":"root","version":1}}"""

    private val samples: List<String> = listOf(
        "짧은 평문",
        "평문 " + "가나다라마바사".repeat(1000),
        "   \n  " + "앞 공백 뒤 평문".repeat(500),
        lexical(listOf(paragraph("안녕하세요"), paragraph("오늘 본 별"))),
        // 글자가 충분해 중간에 멈추는 긴 Lexical
        lexical((1..200).map { paragraph("오리온자리 관측 기록 $it 번째 문단입니다") }),
        // 서식 노드만 길고 글자가 적은 Lexical(앞부분만으로는 끝을 모른다)
        lexical((1..60).map { paragraph("") } + paragraph("마지막에만 글자가 있다")),
        // 짧은 글자 문단이 많은 Lexical
        lexical((1..300).map { paragraph("가") }),
        // root 가 아닌 JSON, 깨진 JSON
        """{"other":1,"text":"x"}""" + " ".repeat(5000),
        """{"root":{"children":[""" + "x".repeat(6000),
        // 서로게이트 쌍(이모지)이 들어간 본문
        lexical((1..200).map { paragraph("별🌟관측🔭 $it") }),
    )

    @Test
    fun `잘리지 않은 앞부분은 본문 전체와 같은 요약`() {
        for (s in samples) {
            assertThat(LexicalPlainText.summarizeHead(s, maybeTruncated = false, limit = 30))
                .isEqualTo(LexicalPlainText.summarize(s, 30))
        }
    }

    @Test
    fun `잘린 앞부분으로 낸 요약은 언제나 본문 전체 요약과 같고, 모르면 null`() {
        var decided = 0
        var undecided = 0
        for (s in samples) {
            val full = LexicalPlainText.summarize(s, 30)
            // 여러 위치에서 잘라 본다(따옴표·이스케이프·서로게이트 중간 포함)
            for (cut in (31..minOf(s.length - 1, 6000)) step 7) {
                val r = LexicalPlainText.summarizeHead(s.substring(0, cut), maybeTruncated = true, limit = 30)
                if (r == null) undecided++ else {
                    decided++
                    assertThat(r).describedAs("cut=$cut of ${s.take(40)}").isEqualTo(full)
                }
            }
        }
        // 대부분은 앞부분만으로 정해진다
        assertThat(decided).isGreaterThan(undecided)
    }

    @Test
    fun `글자가 충분한 긴 Lexical 은 4001자 앞부분만으로 정해진다`() {
        val s = lexical((1..200).map { paragraph("오리온자리 관측 기록 $it 번째 문단입니다") })
        assertThat(s.length).isGreaterThan(4001)
        assertThat(LexicalPlainText.summarizeHead(s.take(4001), true, 30)).isEqualTo(LexicalPlainText.summarize(s, 30))
    }

    @Test
    fun `공백만 있는 앞부분이나 끝까지 읽은 잘린 JSON 은 null`() {
        assertThat(LexicalPlainText.summarizeHead(" ".repeat(4001), true, 30)).isNull()
        val fewText = lexical((1..60).map { paragraph("") } + paragraph("마지막에만 글자가 있다"))
        assertThat(LexicalPlainText.summarizeHead(fewText.take(4001), true, 30)).isNull()
    }
}
