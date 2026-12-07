package com.project.byeoldori.community.common.util

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonToken

/**
 * 웹 에디터가 저장한 본문(Lexical editorState JSON 문자열)에서 평문 요약을 만든다.
 *
 * 예전엔 본문 앞 30자를 그대로 잘라 요약이 항상 `{"root":{"children":...` 같은 JSON 조각이었고,
 * 웹은 이를 감지해 모든 글을 "리치 텍스트 게시글"로 표시했다.
 * 목록 조회마다 호출되므로 트리 전체를 읽지 않고 스트리밍으로 필요한 글자 수만큼만 읽는다.
 */
object LexicalPlainText {
    private val factory = JsonFactory()
    private val WHITESPACE = Regex("\\s+")

    // 자식 뒤에 공백을 넣지 않는 인라인 노드(글자 사이에 끼어든다). 그 밖의 노드(문단·제목·줄바꿈 등)는 끝에 공백.
    private val inlineTypes = setOf("text", "link", "autolink", "hashtag", "code-highlight")

    /** Lexical JSON 이면 텍스트 노드를 이어 붙인 평문 앞 [limit]자, 아니면(평문·깨진 JSON) 원문 앞 [limit]자. */
    fun summarize(content: String, limit: Int): String {
        if (!content.trimStart().startsWith("{")) return content.clip(limit)
        return try {
            when (val r = extract(content, limit)) {
                NotLexical -> content.clip(limit)
                is Text -> r.value
            }
        } catch (e: Exception) {
            content.clip(limit)
        }
    }

    /**
     * 본문 앞부분 [head] 만으로 `summarize(본문 전체, limit)` 와 **같은 값**을 만든다. 목록 쿼리가 LONGTEXT 전체 대신
     * 앞부분만 읽도록 하기 위한 것이다. [maybeTruncated] 가 false 면 head 가 곧 본문 전체다.
     *
     * 잘렸을 수 있는 앞부분으로 같은 값임을 보장할 수 없으면 null 을 돌려주고, 호출자는 본문 전체로 summarize 한다.
     * 보장되는 경우는 셋이다.
     * - JSON 이 아닌 본문: 원문 앞 [limit]자는 앞부분의 앞 [limit]자와 같다(앞부분이 limit 보다 길다).
     * - JSON 이지만 Lexical 이 아님(첫 필드가 root 가 아님): 첫 두 토큰만 보고 정해지므로 같다.
     * - Lexical 이고 충분한 글자를 모아 중간에 멈춤: 멈출 때까지 읽은 토큰이 본문 전체를 읽을 때와 같다.
     * 끝까지 읽었거나(잘린 끝에서 JSON 이 끝남·깨짐) 예외가 나면 앞부분 때문인지 본문 때문인지 모르므로 null.
     */
    fun summarizeHead(head: String, maybeTruncated: Boolean, limit: Int): String? {
        if (!maybeTruncated) return summarize(head, limit)
        // 공백만 있으면 그 뒤에 '{' 가 오는지 알 수 없다
        if (head.isBlank() || head.length <= limit) return null
        if (!head.trimStart().startsWith("{")) return head.clip(limit)
        return try {
            when (val r = extract(head, limit)) {
                NotLexical -> head.clip(limit)
                is Text -> if (r.stoppedEarly) r.value else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private sealed interface Extracted
    private data object NotLexical : Extracted
    private class Text(val value: String, val stoppedEarly: Boolean) : Extracted

    private fun extract(content: String, limit: Int): Extracted {
        val sb = StringBuilder()
        var stoppedEarly = false
        factory.createParser(content).use { p ->
            if (p.nextToken() != JsonToken.START_OBJECT) return NotLexical
            if (p.nextToken() != JsonToken.FIELD_NAME || p.currentName() != "root") return NotLexical
            while (p.nextToken() != null) {
                if (p.currentToken != JsonToken.FIELD_NAME) continue
                when (p.currentName()) {
                    "text" -> if (p.nextToken() == JsonToken.VALUE_STRING) sb.append(p.text)
                    "type" -> if (p.nextToken() == JsonToken.VALUE_STRING && p.text !in inlineTypes) sb.append(' ')
                }
                // 공백 정리 후에도 충분히 모였으면 나머지는 읽지 않는다
                if (sb.length > limit * 2 + 64 && normalize(sb).length >= limit) {
                    stoppedEarly = true
                    break
                }
            }
        }
        return Text(normalize(sb).clip(limit), stoppedEarly)
    }

    /**
     * 앞 [limit]자(UTF-16 단위)를 자르되 이모지 같은 서로게이트 쌍을 가르지 않는다(마지막이 짝 잃은 앞쪽 서로게이트면 뺀다).
     * 갈린 반쪽 글자는 Redis(UTF-8) 캐시를 거치면 ? 로 바뀌어, 캐시 적중과 미스의 요약이 달라졌다.
     */
    internal fun String.clip(limit: Int): String {
        if (length <= limit) return this
        val end = if (limit > 0 && Character.isHighSurrogate(this[limit - 1])) limit - 1 else limit
        return substring(0, end)
    }

    private fun normalize(sb: CharSequence): String = sb.toString().replace(WHITESPACE, " ").trim()
}
