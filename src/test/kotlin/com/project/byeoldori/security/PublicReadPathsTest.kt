package com.project.byeoldori.security

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest

/**
 * 로그인 없이 열람하는 조회 주소 판단(JWT 필터가 잘못된 토큰을 비로그인으로 넘길지 정하는 기준).
 * GET 만, 정해진 모양의 주소만 공개다. 홈·내 정보·쓰기 계열은 공개가 아니다.
 */
class PublicReadPathsTest {

    private fun matches(method: String, uri: String, contextPath: String = ""): Boolean =
        PublicReadPaths.matches(MockHttpServletRequest(method, uri).apply {
            this.contextPath = contextPath
            requestURI = uri
        })

    private val publicGets = listOf(
        "/observationsites", "/observationsites/1", "/observationsites/1/reviews", "/observationsites/name",
        "/community/REVIEW/posts", "/community/posts/1", "/community/posts/1/comments",
    )

    @Test
    fun `공개 조회 주소 7곳의 GET 은 공개다`() {
        publicGets.forEach { assertThat(matches("GET", it)).describedAs(it).isTrue() }
    }

    @Test
    fun `GET 이 아닌 요청은 같은 주소여도 공개가 아니다`() {
        listOf("POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "get").forEach { method ->
            publicGets.forEach { assertThat(matches(method, it)).describedAs("$method $it").isFalse() }
        }
    }

    @Test
    fun `커뮤니티 홈과 내 정보, 그 밖의 주소는 공개가 아니다`() {
        listOf(
            "/community/home", "/community/home/reviews", "/community/home/free",
            "/me/saved-sites", "/users/me", "/community/posts", "/community/posts/1/likes",
            "/observationsites/1/reviews/2", "/community/posts/1/comments/2", "/files/upload", "/",
        ).forEach { assertThat(matches("GET", it)).describedAs(it).isFalse() }
    }

    @Test
    fun `끝에 슬래시가 붙은 개별 주소는 공개 목록과 다르게 보고 공개로 치지 않는다`() {
        listOf(
            "/observationsites/1/", "/observationsites/1/reviews/", "/community/REVIEW/posts/",
            "/community/posts/1/", "/community/posts/1/comments/",
        ).forEach { assertThat(matches("GET", it)).describedAs(it).isFalse() }
    }

    @Test
    fun `인코딩된 주소는 디코딩하지 않은 그대로 비교한다`() {
        // 인코딩된 'home' 은 홈 주소로도, 공개 목록으로도 풀리지 않는다
        assertThat(matches("GET", "/community/%68ome/reviews")).isFalse()
        assertThat(matches("GET", "/me%2Fsaved-sites")).isFalse()
        // 경로 구분자를 인코딩해 세그먼트 수를 속여도 공개 목록 모양이 되지 않는다
        assertThat(matches("GET", "/community%2Fposts%2F1")).isFalse()
        // 숫자 하나를 인코딩한 것은 같은 공개 주소 모양이다(풀어도 같은 글)
        assertThat(matches("GET", "/community/posts/%31")).isTrue()
    }

    @Test
    fun `점 세그먼트로 다른 주소를 가리키면 공개가 아니다`() {
        listOf(
            "/community/posts/1/../../home/reviews",
            "/observationsites/1/../../me/saved-sites",
        ).forEach { assertThat(matches("GET", it)).describedAs(it).isFalse() }
    }

    @Test
    fun `컨텍스트 경로를 뺀 나머지로 판단한다`() {
        assertThat(matches("GET", "/api/community/posts/1", contextPath = "/api")).isTrue()
        assertThat(matches("GET", "/api/community/home/reviews", contextPath = "/api")).isFalse()
    }
}
