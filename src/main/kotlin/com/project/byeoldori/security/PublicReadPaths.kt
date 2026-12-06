package com.project.byeoldori.security

import jakarta.servlet.http.HttpServletRequest
import org.springframework.util.AntPathMatcher

/**
 * 로그인 없이 열람할 수 있는 조회(GET) 주소.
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

    private val matcher = AntPathMatcher()

    fun matches(request: HttpServletRequest): Boolean {
        if (request.method != "GET") return false
        val path = request.requestURI.removePrefix(request.contextPath ?: "")
        return PATTERNS.any { matcher.match(it, path) }
    }
}
