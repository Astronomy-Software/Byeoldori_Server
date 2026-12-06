package com.project.byeoldori.community.post.service

import com.project.byeoldori.security.ClientIpResolver
import com.project.byeoldori.security.CloudflareIpRanges
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.utils.TokenHasher
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * 게시글 조회수를 같은 사람·같은 글 기준 24시간에 한 번만 센다.
 *
 * 누구로 볼지(viewer)
 * - 로그인: 사용자 id
 * - 비로그인: 클라이언트 IP(정규화)의 SHA-256 앞 32자. IP 원문은 Redis 에 남기지 않는다.
 *   웹 프록시를 거친 요청은 ClientIpResolver 가 실제 사용자 IP(X-Byeoldori-Client-IP)를 준다.
 *   User-Agent 는 넣지 않는다 — 요청마다 바꿔 보내면 조회자와 Redis 키를 마음대로 늘릴 수 있다. 대신 통신사 NAT·회사망처럼
 *   한 IP 를 여럿이 쓰면 비로그인 조회는 글마다 24시간에 한 번으로 묶여 적게 센다(로그인 사용자는 id 로 따로 센다).
 *
 * 세지 않는 요청
 * - GET 이 아닌 요청(HEAD 등) — 화면 조회가 아니다.
 * - 봇 User-Agent(bot|crawl|spider|slurp|preview, 네이버 Yeti, 다음 Daum/)
 * - 웹의 서버 렌더링(SSR): 프록시 비밀 없이 Cloudflare 대역에서 온 요청.
 *   웹 상세 화면은 브라우저가 마운트 때 /api 프록시(비밀·사용자 IP 포함)로 같은 글을 한 번 더 받으므로,
 *   실제 화면 조회는 그쪽에서 한 번 센다. SSR 호출은 Next 캐시(revalidate 600초) 갱신·메타데이터 생성·
 *   검색엔진 방문 때 일어나 사람 수와 무관하다.
 */
@Component
class PostViewCounter(
    private val redis: StringRedisTemplate,
    private val clientIpResolver: ClientIpResolver,
) {
    private val log = LoggerFactory.getLogger(this::class.java)

    /** 이 요청을 누구의 조회로 볼지. null 이면 조회수에 넣지 않는다. */
    fun viewerOf(request: HttpServletRequest, user: User?): String? {
        if (request.method != "GET") return null
        val ua = request.getHeader("User-Agent").orEmpty()
        if (BOT_USER_AGENT.containsMatchIn(ua)) return null
        val ip = clientIpResolver.resolve(request)
        if (!clientIpResolver.isFromWebProxy(request) && CloudflareIpRanges.contains(ip)) return null
        if (user != null) return "u:${user.id}"
        return "a:" + TokenHasher.sha256Hex(ip).take(32)
    }

    /**
     * 같은 viewer 가 24시간 안에 이 글을 처음 본 것이면 true (Redis SET NX EX 86400).
     * Redis 가 응답하지 않으면 세지 않는다(false). 글 조회 자체는 실패시키지 않는다.
     */
    fun firstView(postId: Long, viewer: String): Boolean = try {
        redis.opsForValue().setIfAbsent(key(postId, viewer), "1", WINDOW) == true
    } catch (e: Exception) {
        log.warn("조회수 중복 확인 실패, 이번 조회는 세지 않음 - postId: {} ({})", postId, e.javaClass.simpleName)
        false
    }

    /**
     * firstView 로 잡은 기록을 지운다. 조회수 증가가 실패하거나 트랜잭션이 롤백됐을 때 부른다.
     * 지우지 않으면 실제로 세지 못한 조회 때문에 그 사람의 다음 조회가 24시간 동안 막힌다.
     */
    fun release(postId: Long, viewer: String) {
        try {
            redis.delete(key(postId, viewer))
        } catch (e: Exception) {
            log.warn("조회수 중복 기록 해제 실패 - postId: {} ({})", postId, e.javaClass.simpleName)
        }
    }

    private fun key(postId: Long, viewer: String) = "view:$postId:$viewer"

    companion object {
        val WINDOW: Duration = Duration.ofHours(24)
        internal val BOT_USER_AGENT = Regex("bot|crawl|spider|slurp|preview|yeti|daum/", RegexOption.IGNORE_CASE)
    }
}
