package com.project.byeoldori.security

import jakarta.servlet.http.HttpServletRequest
import org.springframework.util.AntPathMatcher

/**
 * 로그인 없이 열람할 수 있는 조회(GET·HEAD) 주소.
 * HEAD 는 링크 검사기·일부 크롤러가 쓰며 Spring MVC 가 같은 GET 핸들러로 처리한다(조회수는 세지 않음, PostViewCounter).
 * SecurityConfig 의 permitAll 과 JWT 필터의 "토큰이 잘못돼도 비로그인으로 계속 진행" 판단이 같은 목록을 쓴다.
 */
object PublicReadPaths {
    val PATTERNS = arrayOf(
        "/observationsites",
        "/observationsites/*",
        "/observationsites/*/reviews",
        "/observationsites/name",
        "/community/*/posts",
        "/community/posts/*",
        "/community/posts/*/comments",
    )

    val METHODS = setOf("GET", "HEAD")

    private val matcher = AntPathMatcher()

    fun matches(request: HttpServletRequest): Boolean {
        if (request.method !in METHODS) return false
        val path = request.requestURI.removePrefix(request.contextPath ?: "")
        return PATTERNS.any { matcher.match(it, path) }
    }

    /**
     * 이미 디코딩·정규화한 경로로 판단한다(레이트리밋 필터용: 퍼센트 인코딩으로 바꾼 경로도 같은 주소로 본다).
     * 필터는 경로를 소문자로 맞추므로 PATTERNS 의 고정 부분은 소문자로만 쓴다.
     */
    fun matchesPath(method: String, path: String): Boolean =
        method in METHODS && PATTERNS.any { matcher.match(it, path) }
}
