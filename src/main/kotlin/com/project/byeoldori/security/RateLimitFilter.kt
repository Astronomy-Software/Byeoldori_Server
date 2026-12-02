package com.project.byeoldori.security

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.common.web.ApiResponse
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.UrlPathHelper
import java.nio.charset.StandardCharsets
import java.time.Duration

@Component
class RateLimitFilter(
    private val redisTemplate: StringRedisTemplate,
    private val objectMapper: ObjectMapper,
    private val clientIpResolver: ClientIpResolver
) : OncePerRequestFilter() {

    private val log = LoggerFactory.getLogger(this::class.java)

    data class RateRule(val limit: Long, val window: Duration)

    private val rules = mapOf(
        "/auth/login"                   to RateRule(10,  Duration.ofMinutes(1)),
        "/auth/signup"                  to RateRule(5,   Duration.ofMinutes(1)),
        "/auth/password/reset-request"  to RateRule(3,   Duration.ofHours(1)),
        "/auth/find-email"              to RateRule(10,  Duration.ofMinutes(1)),
        "/auth/verify-email/resend"     to RateRule(5,   Duration.ofHours(1)),
        "/auth/google"                  to RateRule(10,  Duration.ofMinutes(1)),
        "/auth/kakao"                   to RateRule(10,  Duration.ofMinutes(1)),
        "/auth/naver"                   to RateRule(10,  Duration.ofMinutes(1)),
        // 토큰 재발급: 정상 클라이언트는 액세스 토큰 만료(1시간) 때만 부른다. 여러 탭·기기를 감안해 넉넉히 둔다.
        "/auth/token"                   to RateRule(30,  Duration.ofMinutes(1)),
        "/auth/password/reset-confirm"  to RateRule(10,  Duration.ofMinutes(1)),
        // 비밀번호 변경은 현재 비밀번호를 확인하므로, 액세스 토큰만 가진 사람이 현재 비밀번호를 대입하지 못하게 좁힌다.
        "/users/password-change"        to RateRule(5,   Duration.ofMinutes(10)),
    )

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain
    ) {
        // 규칙 조회·카운터 키는 디코딩·정규화한 경로로 한다. 인코딩된 requestURI 그대로 보면
        // /auth/%6Cogin 처럼 글자 하나만 인코딩해도 같은 /auth/login 핸들러로 가면서 한도 검사를 건너뛴다.
        val path = normalizedPath(request)
        val rule = rules[path] ?: run {
            filterChain.doFilter(request, response)
            return
        }

        val ip = clientIpResolver.resolve(request)
        val key = "rate:$path:$ip"

        // INCR 와 EXPIRE 를 한 번의 Lua 스크립트로 원자 실행한다. 따로 호출하면 INCR 만 성공하고 EXPIRE 가
        // 실패(일시 오류·종료)했을 때 TTL 없는 키가 남아 그 IP(웹은 Worker IP 공유)가 영구히 429 를 받았다.
        // TTL 이 없으면(-1) 매번 다시 걸어, 예전에 남은 TTL 없는 키도 스스로 복구된다.
        val count = redisTemplate.execute(INCR_WITH_TTL, listOf(key), rule.window.seconds.toString()) ?: 1L

        if (count > rule.limit) {
            log.warn("Rate limit 초과 - IP: $ip, URI: $path ($count/${rule.limit})")
            sendTooManyRequests(response)
            return
        }

        filterChain.doFilter(request, response)
    }

    // 퍼센트 디코딩·세미콜론 파라미터 제거(UrlPathHelper) 뒤 끝 슬래시를 떼고 소문자로 맞춘다.
    private fun normalizedPath(request: HttpServletRequest): String =
        UrlPathHelper.defaultInstance.getPathWithinApplication(request)
            .trimEnd('/')
            .lowercase()

    companion object {
        internal val INCR_WITH_TTL: RedisScript<Long> = DefaultRedisScript(
            """
            local c = redis.call('INCR', KEYS[1])
            if redis.call('TTL', KEYS[1]) < 0 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            return c
            """.trimIndent(),
            Long::class.javaObjectType
        )
    }

    private fun sendTooManyRequests(response: HttpServletResponse) {
        response.status = 429
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = StandardCharsets.UTF_8.name()
        objectMapper.writeValue(response.writer, ApiResponse.fail<Unit>("요청이 너무 많습니다. 잠시 후 다시 시도해주세요."))
    }
}
