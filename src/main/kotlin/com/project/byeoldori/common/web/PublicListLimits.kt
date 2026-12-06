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

    /** 0..MAX_PAGE 가 아니면 400. 통과하면 그대로 돌려준다. */
    fun page(page: Int): Int {
        if (page < 0 || page > MAX_PAGE) {
            throw InvalidInputException("페이지 번호는 0 이상 $MAX_PAGE 이하로 입력해주세요.")
        }
        return page
    }
}
