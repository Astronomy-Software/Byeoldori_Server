package com.project.byeoldori.security

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.common.web.ApiResponse
import com.project.byeoldori.user.entity.User
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.util.AntPathMatcher
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.UrlPathHelper
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * 로그인 없이 부를 수 있는 공개 조회(PublicReadPaths)의 IP별 요청 한도.
 *
 * - 일반 조회 120회/분, 목록 검색(keyword) 20회/분(FULLTEXT·count 쿼리라 더 비싸다).
 * - Cloudflare 대역(웹 Worker 의 서버 렌더링)은 IP 하나에 여러 방문자가 몰리므로 따로 600회/분.
 *   브라우저가 웹 /api 프록시로 부른 요청은 프록시 비밀이 맞으면 ClientIpResolver 가 실제 사용자 IP 를 주므로 일반 한도로 센다.
 * - 로그인 사용자는 세지 않는다. 로그인 여부는 JWT 필터가 정한 currentUser(있고 탈퇴하지 않은 계정)로 본다.
 *   그래서 이 필터는 SecurityConfig 에서 JwtAuthenticationFilter 뒤에 둔다(서블릿 필터로는 따로 등록하지 않음).
 *   서명만 맞는 탈퇴 계정 토큰 등 컨트롤러가 비로그인으로 처리하는 요청은 비로그인 한도로 센다.
 * - Redis 장애 때는 /auth 레이트리밋(RateLimitFilter)과 같이 한도 검사 없이 통과시키고 경고를 남긴다.
 */
@Component
class PublicReadRateLimitFilter(
    private val redisTemplate: StringRedisTemplate,
    private val objectMapper: ObjectMapper,
    private val clientIpResolver: ClientIpResolver,
) : OncePerRequestFilter() {

    private val log = LoggerFactory.getLogger(this::class.java)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        // 퍼센트 인코딩·끝 슬래시·대소문자를 바꿔도 같은 주소로 센다(RateLimitFilter 와 같은 정규화)
        val path = UrlPathHelper.defaultInstance.getPathWithinApplication(request).trimEnd('/').lowercase()
        if (!PublicReadPaths.matchesPath(request.method, path) || isSignedIn(request)) {
            filterChain.doFilter(request, response)
            return
        }

        val ip = clientIpResolver.resolve(request)
        val (bucket, limit) = when {
            CloudflareIpRanges.contains(ip) -> "public-cf" to CLOUDFLARE_LIMIT
            isSearch(request, path) -> "public-search" to SEARCH_LIMIT
            else -> "public" to READ_LIMIT
        }
        val count = try {
            redisTemplate.execute(RateLimitFilter.INCR_WITH_TTL, listOf("rate:$bucket:$ip"), WINDOW.seconds.toString()) ?: 1L
        } catch (e: Exception) {
            log.warn("Rate limit 확인 실패, 한도 검사 없이 통과 - URI: {} ({})", path, e.javaClass.simpleName)
            filterChain.doFilter(request, response)
            return
        }
        if (count > limit) {
            // 몰아서 긁는 요청이면 매 요청 로그가 쌓이므로 창마다 처음 넘었을 때만 남긴다
            if (count == limit + 1) log.warn("Rate limit 초과 - IP: $ip, URI: $path ($bucket $limit/${WINDOW.seconds}s)")
            response.status = 429
            response.contentType = MediaType.APPLICATION_JSON_VALUE
            response.characterEncoding = StandardCharsets.UTF_8.name()
            objectMapper.writeValue(response.writer, ApiResponse.fail<Unit>("요청이 너무 많습니다. 잠시 후 다시 시도해주세요."))
            return
        }
        filterChain.doFilter(request, response)
    }

    private fun isSignedIn(request: HttpServletRequest): Boolean =
        (request.getAttribute("currentUser") as? User)?.let { it.deletedAt == null } == true

    // keyword 를 실제로 쓰는 목록 주소에서만 검색으로 본다. MVC 는 keyword 가 없으면 keyword[] 를 쓰고,
    // 값이 여럿이면 쉼표로 이어 붙이므로 두 이름의 값 중 하나라도 비어 있지 않으면 검색이다.
    private fun isSearch(request: HttpServletRequest, path: String): Boolean =
        SEARCH_PATHS.any { matcher.match(it, path) } &&
            KEYWORD_PARAMS.any { name -> request.getParameterValues(name).orEmpty().any { it.isNotBlank() } }

    companion object {
        val WINDOW: Duration = Duration.ofMinutes(1)
        const val READ_LIMIT = 120L
        const val SEARCH_LIMIT = 20L
        const val CLOUDFLARE_LIMIT = 600L
        private val SEARCH_PATHS = listOf("/community/*/posts", "/observationsites/name")
        private val KEYWORD_PARAMS = listOf("keyword", "keyword[]")
        private val matcher = AntPathMatcher()
    }
}

@Configuration(proxyBeanMethods = false)
class PublicReadRateLimitFilterRegistration {
    // @Component 필터는 Spring Boot 가 서블릿 필터로도 등록해 Security 보다 먼저(JWT 판정 전에) 돌린다.
    // 이 필터는 SecurityConfig 체인 안(JWT 필터 뒤)에서만 돌게 서블릿 등록을 끈다.
    @Bean
    fun publicReadRateLimitFilterServletRegistration(filter: PublicReadRateLimitFilter) =
        FilterRegistrationBean(filter).apply { isEnabled = false }
}
