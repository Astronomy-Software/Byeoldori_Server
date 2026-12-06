package com.project.byeoldori.common.web

import com.project.byeoldori.common.exception.InvalidInputException

/**
 * 로그인 없이 부를 수 있는 목록(게시글·댓글·관측지·관측지 후기)의 입력 상한.
 */
object PublicListLimits {
    /**
     * page 번호 상한(0부터 센다). 상한이 없으면 page=2147483647 처럼 offset(page×size)이 int 범위를 넘어
     * Spring Data·Hibernate 가 예외를 던지고 캐치올이 500 으로 답했다.
     * 웹 사이트맵 수집이 쓰는 안전 상한(SAFETY_MAX_PAGES=1000, 0~999쪽)보다 넉넉하다.
     */
    const val MAX_PAGE = 1000

    /** 검색어 최대 글자 수(앞뒤 공백 제외). */
    const val MAX_KEYWORD_LENGTH = 50

    /** 검색어 단어 수 상한. 넘는 단어는 버린다(FULLTEXT 항 수를 묶는다). */
    const val MAX_KEYWORD_WORDS = 5

    private val WHITESPACE = Regex("\\s+")

    /** 0..MAX_PAGE 가 아니면 400. 통과하면 그대로 돌려준다. */
    fun page(page: Int): Int {
        if (page < 0 || page > MAX_PAGE) {
            throw InvalidInputException("페이지 번호는 0 이상 $MAX_PAGE 이하로 입력해주세요.")
        }
        return page
    }

    /** 앞뒤 공백을 떼고 MAX_KEYWORD_LENGTH 를 넘으면 400. 비어 있으면 null. */
    fun keywordWithinLength(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.length > MAX_KEYWORD_LENGTH) {
            throw InvalidInputException("검색어는 ${MAX_KEYWORD_LENGTH}자 이하로 입력해주세요.")
        }
        return trimmed
    }

    /** keywordWithinLength 에 더해 공백을 하나로 모으고 앞의 MAX_KEYWORD_WORDS 단어만 남긴다. */
    fun keyword(raw: String?): String? =
        keywordWithinLength(raw)
            ?.split(WHITESPACE)
            ?.take(MAX_KEYWORD_WORDS)
            ?.joinToString(" ")
}
