package com.project.byeoldori.security

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.common.web.ApiResponse
import com.project.byeoldori.user.service.CachedUserLookupService
import io.jsonwebtoken.ExpiredJwtException
import io.jsonwebtoken.MalformedJwtException
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.dao.DataAccessException
import org.springframework.http.MediaType
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionException
import org.springframework.web.filter.OncePerRequestFilter
import io.jsonwebtoken.security.SignatureException
import java.nio.charset.StandardCharsets

@Component
class JwtAuthenticationFilter(
    private val jwtUtil: JwtUtil,  // JWT 생성/검증 유틸리티 주입
    private val cachedUserLookupService: CachedUserLookupService,
    private val objectMapper: ObjectMapper,
    // 로그의 IP 는 클라이언트가 바꿀 수 없는 값(nginx 가 본 주소·검증된 프록시 헤더)으로 남긴다.
    // request.remoteAddr 는 ForwardedHeaderFilter 가 X-Forwarded-For 맨 왼쪽(클라이언트가 정하는 값)으로 바꿔 둔다.
    private val clientIpResolver: ClientIpResolver,
) : OncePerRequestFilter() {

    // 요청 헤더에서 JWT를 추출하고, 유효하면 SecurityContext에 인증 정보를 등록
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain
    ) {
        // 요청 헤더에서 Authorization 값을 가져옴.
        val authHeader = request.getHeader("Authorization")

        // 헤더에서 토큰을 추출 "Bearer eyJ..." 형식에서 토큰만 잘라냄
        // 로그인·소셜 로그인·토큰 재발급·가입·비밀번호 재설정처럼 인증 없이 쓰는 주소에서는 access 토큰을 보지 않는다.
        // 다른 기기의 로그아웃 등으로 끊긴 access 토큰이 함께 와도 여기서 401 로 막지 않는다
        // (인증 정보를 설정하지 않을 뿐이라 권한이 늘지는 않는다). 정확히 이 주소들만 해당한다.
        val token = if (isUnauthenticatedAuthRequest(request)) null else extractToken(authHeader)

        // 토큰이 존재할 경우에만 검증 시도
        // 토큰이 거부된 사유. 다음 필터 호출은 try 밖에서 한 번만 한다(다운스트림 예외가 JWT catch 에 걸리지 않도록).
        var rejection: String? = null
        if (token != null) {
            try {
                // 1. 유효성 검증을 시도하고, 만료 등 예외 발생 시 catch
                if (jwtUtil.validateToken(token)) {
                    // 2. typ 클레임이 access인지 검증. refresh 토큰으로는 인증 거부.
                    if (!jwtUtil.isTokenType(token, "access")) {
                        logger.warn("access 토큰이 아닌 토큰으로 인증 시도 - IP: ${clientIpResolver.resolve(request)}")
                        rejection = "유효하지 않은 토큰입니다."
                    } else {
                    val userEmail = jwtUtil.extractEmail(token)
                    val found = cachedUserLookupService.findByEmail(userEmail)?.takeIf { it.deletedAt == null }
                    // 로그아웃·비밀번호 변경·재설정 뒤에는 users.token_version 이 올라가 그 전에 발급된 access 토큰을 거부한다.
                    // 401 을 받은 클라이언트는 refresh 로 다시 받는다(그 기기 세션이 살아 있으면 새 버전으로, 끊겼으면 로그아웃).
                    // 사용자 조회는 요청마다 DB 를 보므로(CachedUserLookupService) 올린 값이 바로 반영된다.
                    if (found != null && jwtUtil.extractTokenVersion(token) != found.tokenVersion) {
                        logger.info("토큰 버전이 달라 access 토큰을 거부 - userId: ${found.id}")
                        rejection = "유효하지 않은 토큰입니다."
                    }
                    // uid(계정 id)가 이메일로 찾은 계정과 다르면 거부한다(탈퇴 뒤 같은 이메일로 새로 만든 계정 등).
                    // uid 가 없는 예전 토큰(배포 전 발급, 최대 1시간)은 받되, 계정이 그 토큰보다 나중에 만들어졌으면 거부한다.
                    if (found != null && rejection == null && !belongsTo(token, found)) {
                        logger.info("토큰의 계정이 달라 access 토큰을 거부 - userId: ${found.id}")
                        rejection = "유효하지 않은 토큰입니다."
                    }
                    found?.takeIf { rejection == null }
                        ?.let { user ->
                            val authorities = user.roles.map { SimpleGrantedAuthority("ROLE_$it") }
                            val authentication = UsernamePasswordAuthenticationToken(
                                user, null, authorities
                            )
                            authentication.details = WebAuthenticationDetailsSource().buildDetails(request)
                            SecurityContextHolder.getContext().authentication = authentication
                            request.setAttribute("currentUser", user)
                        }
                    }
                }
            } catch (e: ExpiredJwtException) {
                logger.warn("Access Token 만료 - IP: ${clientIpResolver.resolve(request)}")
                rejection = "Access Token이 만료되었습니다."
            } catch (e: SignatureException) {
                logger.warn("JWT 서명 오류 발생 - IP: ${clientIpResolver.resolve(request)}")
                rejection = "잘못된 서명입니다."
            } catch (e: MalformedJwtException) {
                logger.warn("JWT 형식 오류 발생 - IP: ${clientIpResolver.resolve(request)}")
                rejection = "잘못된 토큰 형식입니다."
            } catch (e: Exception) {
                // 사용자 조회 중 DB 장애(커넥션 풀 고갈·DB 재시작 등)는 토큰 문제가 아니다.
                // 401 로 답하면 웹이 재발급 실패 후 로그인 상태를 지워 버리므로 503 으로 구분한다.
                // (커넥션을 못 얻으면 DataAccessException 이 아니라 CannotCreateTransactionException 이 난다)
                if (e is DataAccessException || e is TransactionException) {
                    logger.error("JWT 인증 중 사용자 조회 실패(DB 장애) - IP: ${clientIpResolver.resolve(request)}", e)
                    sendErrorResponse(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "일시적인 서버 오류입니다. 잠시 후 다시 시도해주세요.")
                    return
                }
                logger.error("알 수 없는 JWT 인증 오류 - IP: ${clientIpResolver.resolve(request)}", e)
                rejection = "인증에 실패했습니다."
            }
        }
        if (rejection != null) {
            // 토큰이 만료·위조·형식 오류여도 공개 조회 주소(PublicReadPaths)에서는 비로그인으로 계속 진행한다.
            // 그 밖의 주소는 기존대로 401. (사용자 속성·인증 정보는 설정하지 않는다)
            SecurityContextHolder.clearContext()
            if (!PublicReadPaths.matches(request)) {
                sendErrorResponse(response, HttpServletResponse.SC_UNAUTHORIZED, rejection)
                return
            }
        }
        filterChain.doFilter(request, response)
    }

    private fun belongsTo(token: String, user: com.project.byeoldori.user.entity.User): Boolean {
        val uid = jwtUtil.extractUserId(token)
        if (uid != null) return uid == user.id
        val issuedAt = jwtUtil.extractIssuedAt(token) ?: return false
        // createdAt 은 JVM 기본 시간대의 LocalDateTime.now() 로 기록된다. iat 와 같은 초 단위로 맞춰
        // 계정이 토큰 발급 시각(초) 이전에 만들어졌을 때만 받는다(여유를 두지 않는다)
        val created = user.createdAt.atZone(java.time.ZoneId.systemDefault()).toInstant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        return !created.isAfter(issuedAt)
    }

    private fun isUnauthenticatedAuthRequest(request: HttpServletRequest): Boolean =
        request.method == "POST" && request.requestURI.removePrefix(request.contextPath ?: "") in UNAUTHENTICATED_AUTH_PATHS

    // 토큰 추출
    private fun extractToken(header: String?): String? {
        return if (header != null && header.startsWith("Bearer ")) {
            header.substring(7)
        } else null
    }

    private fun sendErrorResponse(response: HttpServletResponse, status: Int, message: String) {
        response.status = status
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = StandardCharsets.UTF_8.name()
        objectMapper.writeValue(response.writer, ApiResponse.fail<Unit>(message))
    }

    private companion object {
        // AuthController 의 POST 주소(모두 로그인 전에 쓰는 주소)
        val UNAUTHENTICATED_AUTH_PATHS = setOf(
            "/auth/login", "/auth/token",
            "/auth/google", "/auth/kakao", "/auth/naver",
            "/auth/signup", "/auth/verify-email/resend", "/auth/find-email",
            "/auth/password/reset-request", "/auth/password/reset-confirm",
        )
    }
}
