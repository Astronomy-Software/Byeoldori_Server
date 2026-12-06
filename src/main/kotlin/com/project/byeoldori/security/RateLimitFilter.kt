package com.project.byeoldori.security

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.common.web.ApiResponse
import com.project.byeoldori.user.utils.TokenHasher
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequestWrapper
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
    private val clientIpResolver: ClientIpResolver,
    private val jwtUtil: JwtUtil,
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
            limitPublicRead(request, response, filterChain, path)
            return
        }

        val ip = clientIpResolver.resolve(request)
        // 토큰 재발급은 서명이 맞는 refresh 토큰이면 토큰(해시)별로 센다. IP 로만 세면 통신사 공용 IP 처럼 여러 사용자가 한 IP 를
        // 쓸 때 한도를 나눠 써서, 재발급이 429 로 실패한 앱이 토큰을 지우고 로그아웃될 수 있다. 토큰이 없거나 서명이 틀리면 IP 로 센다.
        // 토큰 원문은 키·로그에 남기지 않는다(SHA-256 해시만).
        var req: HttpServletRequest = request
        var subject = ip
        if (path == TOKEN_PATH) {
            val (wrapped, token) = refreshTokenOf(request)
            req = wrapped
            if (token != null && jwtUtil.validateToken(token) && jwtUtil.isTokenType(token, "refresh")) {
                subject = "rt:" + TokenHasher.sha256Hex(token)
            }
        }
        val key = "rate:$path:$subject"

        // INCR 와 EXPIRE 를 한 번의 Lua 스크립트로 원자 실행한다. 따로 호출하면 INCR 만 성공하고 EXPIRE 가
        // 실패(일시 오류·종료)했을 때 TTL 없는 키가 남아 그 IP(웹은 Worker IP 공유)가 영구히 429 를 받았다.
        // TTL 이 없으면(-1) 매번 다시 걸어, 예전에 남은 TTL 없는 키도 스스로 복구된다.
        // Redis 가 응답하지 않으면(재시작·일시 단절) 예외가 필터 밖으로 나가 로그인·가입·재발급이 전부 500 이 됐다.
        // 그동안은 한도 검사 없이 통과시키고(fail-open) 경고를 남긴다. 계정 보호는 비밀번호 검증과 토큰 서명에 맡긴다.
        val count = increment(key, rule, path) ?: run {
            filterChain.doFilter(req, response)
            return
        }

        if (count > rule.limit) {
            log.warn("Rate limit 초과 - IP: $ip, URI: $path ($count/${rule.limit}${if (subject != ip) ", refresh 토큰 기준" else ""})")
            sendTooManyRequests(response)
            return
        }

        filterChain.doFilter(req, response)
    }

    /**
     * 로그인 없이 부를 수 있는 공개 조회(PublicReadPaths)의 IP별 한도. 규칙이 없는 그 밖의 경로는 그대로 통과한다.
     * - 일반 조회 120회/분, keyword 가 있는 검색 20회/분(FULLTEXT·count 쿼리라 더 비싸다).
     * - Cloudflare 대역(웹 Worker 의 서버 렌더링)은 IP 하나에 여러 방문자가 몰리므로 따로 600회/분.
     *   브라우저가 웹 /api 프록시로 부른 요청은 프록시 비밀이 맞으면 ClientIpResolver 가 실제 사용자 IP 를 주므로 일반 한도로 센다.
     * - 로그인 요청(서명·만료가 맞는 access 토큰)은 이 한도에서 뺀다.
     */
    private fun limitPublicRead(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain, path: String) {
        if (!PublicReadPaths.matchesPath(request.method, path) || hasValidAccessToken(request)) {
            filterChain.doFilter(request, response)
            return
        }
        val ip = clientIpResolver.resolve(request)
        val (bucket, rule) = when {
            CloudflareIpRanges.contains(ip) -> "public-cf" to PUBLIC_READ_CLOUDFLARE
            !request.getParameter("keyword").isNullOrBlank() -> "public-search" to PUBLIC_SEARCH
            else -> "public" to PUBLIC_READ
        }
        val count = increment("rate:$bucket:$ip", rule, path) ?: run {
            filterChain.doFilter(request, response)
            return
        }
        if (count > rule.limit) {
            // 몰아서 긁는 요청이면 매 요청 로그가 쌓이므로 창마다 처음 넘었을 때만 남긴다
            if (count == rule.limit + 1) {
                log.warn("Rate limit 초과 - IP: $ip, URI: $path ($bucket ${rule.limit}/${rule.window.seconds}s)")
            }
            sendTooManyRequests(response)
            return
        }
        filterChain.doFilter(request, response)
    }

    // INCR 와 EXPIRE 를 한 번의 Lua 스크립트로 원자 실행한다(INCR_WITH_TTL).
    // Redis 가 응답하지 않으면 null — 호출한 쪽은 한도 검사 없이 통과시킨다(fail-open).
    private fun increment(key: String, rule: RateRule, path: String): Long? = try {
        redisTemplate.execute(INCR_WITH_TTL, listOf(key), rule.window.seconds.toString()) ?: 1L
    } catch (e: Exception) {
        log.warn("Rate limit 확인 실패, 한도 검사 없이 통과 - URI: {} ({})", path, e.javaClass.simpleName)
        null
    }

    // 로그인 요청인지. 서명·만료·종류(access)만 본다(사용자 조회는 JWT 필터가 한다). 만료·위조 토큰은 비로그인으로 센다.
    private fun hasValidAccessToken(request: HttpServletRequest): Boolean {
        val header = request.getHeader("Authorization") ?: return false
        if (!header.startsWith("Bearer ")) return false
        val token = header.substring(7).trim()
        if (token.isEmpty()) return false
        return try {
            jwtUtil.validateToken(token) && jwtUtil.isTokenType(token, "access")
        } catch (e: Exception) {
            false
        }
    }

    // 웹은 httpOnly 쿠키, 앱은 JSON 본문({"refreshToken": ...})으로 보낸다(AuthController.reissue 와 같은 순서).
    // 본문을 여기서 읽으면 컨트롤러가 다시 읽을 수 없으므로, 읽은 바이트를 그대로 다시 내주는 요청으로 감싸서 넘긴다.
    // 길이를 모르거나 큰 본문은 읽지 않는다(IP 로 센다).
    private fun refreshTokenOf(request: HttpServletRequest): Pair<HttpServletRequest, String?> {
        request.cookies?.firstOrNull { it.name == REFRESH_COOKIE }?.value?.takeIf { it.isNotBlank() }
            ?.let { return request to it }
        val len = request.contentLengthLong
        val isJson = request.contentType?.lowercase()?.contains("json") == true
        if (!isJson || len <= 0 || len > MAX_TOKEN_BODY) return request to null
        val bytes = request.inputStream.readNBytes(len.toInt())
        val token = try {
            objectMapper.readTree(bytes)?.get("refreshToken")?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
        return CachedBodyRequest(request, bytes) to token
    }

    private class CachedBodyRequest(request: HttpServletRequest, private val body: ByteArray) : HttpServletRequestWrapper(request) {
        override fun getInputStream(): ServletInputStream {
            val input = body.inputStream()
            return object : ServletInputStream() {
                override fun read(): Int = input.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = input.read(b, off, len)
                override fun isFinished(): Boolean = input.available() == 0
                override fun isReady(): Boolean = true
                override fun setReadListener(listener: ReadListener?) = throw UnsupportedOperationException()
            }
        }
        override fun getReader() = java.io.BufferedReader(java.io.InputStreamReader(getInputStream(), characterEncoding ?: "UTF-8"))
        override fun getContentLength(): Int = body.size
        override fun getContentLengthLong(): Long = body.size.toLong()
    }

    // 퍼센트 디코딩·세미콜론 파라미터 제거(UrlPathHelper) 뒤 끝 슬래시를 떼고 소문자로 맞춘다.
    private fun normalizedPath(request: HttpServletRequest): String =
        UrlPathHelper.defaultInstance.getPathWithinApplication(request)
            .trimEnd('/')
            .lowercase()

    companion object {
        private const val TOKEN_PATH = "/auth/token"
        private const val REFRESH_COOKIE = "refreshToken"
        private const val MAX_TOKEN_BODY = 16 * 1024L
        internal val PUBLIC_READ = RateRule(120, Duration.ofMinutes(1))
        internal val PUBLIC_SEARCH = RateRule(20, Duration.ofMinutes(1))
        internal val PUBLIC_READ_CLOUDFLARE = RateRule(600, Duration.ofMinutes(1))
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
