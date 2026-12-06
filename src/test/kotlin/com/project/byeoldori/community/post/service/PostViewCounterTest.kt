package com.project.byeoldori.community.post.service

import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.community.like.repository.LikeRepository
import com.project.byeoldori.community.post.domain.CommunityPost
import com.project.byeoldori.community.post.repository.*
import com.project.byeoldori.education.program.repository.EducationProgramRepository
import com.project.byeoldori.observationsites.repository.ObservationSiteRepository
import com.project.byeoldori.security.ClientIpResolver
import com.project.byeoldori.star.service.ContentTargetService
import com.project.byeoldori.user.entity.User
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.mock.web.MockHttpServletRequest
import java.time.Duration
import java.util.Optional

/**
 * 조회수는 같은 조회자·같은 글 기준 24시간에 한 번만 센다(Redis SET NX EX 86400).
 * 봇 User-Agent, 웹 서버 렌더링(프록시 비밀 없이 Cloudflare 대역에서 온 요청), HEAD 는 세지 않는다.
 */
class PostViewCounterTest {

    @Suppress("UNCHECKED_CAST")
    private val ops = mock(ValueOperations::class.java) as ValueOperations<String, String>
    private val redis = mock(StringRedisTemplate::class.java).also { `when`(it.opsForValue()).thenReturn(ops) }
    private val counter = PostViewCounter(redis, ClientIpResolver("test-proxy-secret"))

    private val reader = User(id = 7, email = "r@test.com", passwordHash = "x", name = "r", phone = "010")
    private val browserUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0"

    private fun req(
        ip: String = "203.0.113.7",
        ua: String? = browserUa,
        method: String = "GET",
        proxied: Boolean = false,
    ) = MockHttpServletRequest(method, "/community/posts/1").apply {
        addHeader("X-Forwarded-For", ip)
        ua?.let { addHeader("User-Agent", it) }
        if (proxied) {
            addHeader(ClientIpResolver.PROXY_SECRET_HEADER, "test-proxy-secret")
            addHeader(ClientIpResolver.CLIENT_IP_HEADER, "198.51.100.9")
        }
    }

    // ── 조회자 키 ──

    @Test
    fun `로그인 사용자는 사용자 id, 비로그인은 IP 해시(IP 원문은 남기지 않고 User-Agent 는 넣지 않는다)`() {
        assertThat(counter.viewerOf(req(), reader)).isEqualTo("u:7")

        val anon = counter.viewerOf(req(), null)!!
        assertThat(anon).matches("a:[0-9a-f]{32}").doesNotContain("203.0.113.7")
        assertThat(counter.viewerOf(req(ip = "203.0.113.8"), null)).isNotEqualTo(anon)     // 다른 IP
        // User-Agent 를 바꾸거나 빼도 같은 조회자(UA 를 바꿔 가며 조회수를 올릴 수 없다)
        assertThat(counter.viewerOf(req(ua = "Mozilla/5.0 Firefox/133.0"), null)).isEqualTo(anon)
        assertThat(counter.viewerOf(req(ua = null), null)).isEqualTo(anon)
        // 같은 주소의 다른 표기도 같은 조회자
        assertThat(counter.viewerOf(req(ip = "::ffff:203.0.113.7"), null)).isEqualTo(anon)
    }

    @Test
    fun `봇 User-Agent 는 로그인 여부와 상관없이 세지 않는다`() {
        for (ua in listOf(
            "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)",
            "Mozilla/5.0 (compatible; bingbot/2.0)",
            "Mozilla/5.0 (compatible; Yahoo! Slurp)",
            "Mozilla/5.0 (compatible; Yeti/1.1; +http://naver.me/spd)",
            "Mozilla/5.0 (compatible; Daum/4.1; +http://cs.daum.net/)",
            "facebookexternalhit/1.1 Preview",
            "SomeCrawler/1.0", "BaiduSpider",
        )) {
            assertThat(counter.viewerOf(req(ua = ua), null)).describedAs(ua).isNull()
            assertThat(counter.viewerOf(req(ua = ua), reader)).describedAs(ua).isNull()
        }
    }

    @Test
    fun `HEAD 는 화면 조회가 아니라 세지 않는다`() {
        assertThat(counter.viewerOf(req(method = "HEAD"), null)).isNull()
    }

    @Test
    fun `웹 서버 렌더링(비밀 없이 Cloudflare 대역)은 세지 않고, 같은 대역이라도 프록시 비밀이 맞으면 실제 사용자 IP 로 센다`() {
        assertThat(counter.viewerOf(req(ip = "104.16.0.1"), null)).isNull()
        assertThat(counter.viewerOf(req(ip = "2606:4700:10::1"), null)).isNull()
        assertThat(counter.viewerOf(req(ip = "104.16.0.1"), reader)).isNull()

        // 브라우저가 /api 프록시로 부른 요청: 사용자 IP(198.51.100.9) 기준
        val proxied = counter.viewerOf(req(ip = "104.16.0.1", proxied = true), null)
        val direct = counter.viewerOf(req(ip = "198.51.100.9"), null)
        assertThat(proxied).isNotNull().isEqualTo(direct)
        assertThat(counter.viewerOf(req(ip = "104.16.0.1", proxied = true), reader)).isEqualTo("u:7")
    }

    // ── Redis NX ──

    @Test
    fun `처음 보는 조합만 true 이고 키는 view-글-조회자, 24시간 만료`() {
        `when`(ops.setIfAbsent("view:1:u:7", "1", Duration.ofHours(24))).thenReturn(true, false)
        assertThat(counter.firstView(1, "u:7")).isTrue()
        assertThat(counter.firstView(1, "u:7")).isFalse()
    }

    @Test
    fun `Redis 가 응답하지 않으면 세지 않고 예외도 내지 않는다`() {
        `when`(ops.setIfAbsent(anyString(), anyString(), eq(Duration.ofHours(24))))
            .thenThrow(RedisConnectionFailureException("down"))
        assertThat(counter.firstView(1, "a:abc")).isFalse()
    }

    // ── PostService.detail 과의 연결 ──

    private val author = User(id = 1, email = "a@test.com", passwordHash = "x", name = "a", phone = "010", nickname = "작성자")
    private val postRepo = mock(CommunityPostRepository::class.java)
    private val eduRepo = mock(EducationPostRepository::class.java)
    private val viewCounter = mock(PostViewCounter::class.java)
    private val service = PostService(
        postRepo, mock(ReviewPostRepository::class.java), eduRepo, mock(PostImageRepository::class.java),
        mock(FreePostRepository::class.java), mock(ObservationSiteRepository::class.java), mock(LikeRepository::class.java),
        mock(EducationRatingRepository::class.java), mock(StorageService::class.java), mock(ContentTargetService::class.java),
        mock(EducationProgramRepository::class.java), mock(UploadedFileService::class.java), viewCounter,
    )

    private fun stubPost() {
        `when`(postRepo.findById(10L)).thenReturn(Optional.of(CommunityPost(id = 10, author = author, type = PostType.FREE, title = "t", content = "c")))
        `when`(eduRepo.findById(10L)).thenReturn(Optional.empty())
        `when`(postRepo.increaseViewCount(10L)).thenReturn(1)
    }

    @Test
    fun `상세 - 24시간 안 첫 조회만 조회수를 올린다`() {
        stubPost()
        `when`(viewCounter.firstView(10L, "a:x")).thenReturn(true, false)
        service.detail(10, null, "a:x")
        service.detail(10, null, "a:x")
        verify(postRepo, times(1)).increaseViewCount(10L)
    }

    @Test
    fun `release 는 기록을 지우고, Redis 오류여도 예외를 내지 않는다`() {
        counter.release(1, "u:7")
        verify(redis).delete("view:1:u:7")
        `when`(redis.delete(anyString())).thenThrow(RedisConnectionFailureException("down"))
        counter.release(1, "u:7")
    }

    // Redis SET NX·DEL 을 흉내 낸 실제 PostViewCounter 로, 첫 시도가 실패하면 다시 볼 때 센다
    private fun inMemoryCounter(): PostViewCounter {
        val store = mutableSetOf<String>()
        @Suppress("UNCHECKED_CAST")
        val memOps = mock(ValueOperations::class.java) as ValueOperations<String, String>
        `when`(memOps.setIfAbsent(anyString(), anyString(), eq(Duration.ofHours(24)))).thenAnswer { store.add(it.getArgument(0)) }
        val memRedis = mock(StringRedisTemplate::class.java)
        `when`(memRedis.opsForValue()).thenReturn(memOps)
        `when`(memRedis.delete(anyString())).thenAnswer { store.remove(it.getArgument<String>(0)) }
        return PostViewCounter(memRedis, ClientIpResolver(""))
    }

    private fun serviceWith(counter: PostViewCounter) = PostService(
        postRepo, mock(ReviewPostRepository::class.java), eduRepo, mock(PostImageRepository::class.java),
        mock(FreePostRepository::class.java), mock(ObservationSiteRepository::class.java), mock(LikeRepository::class.java),
        mock(EducationRatingRepository::class.java), mock(StorageService::class.java), mock(ContentTargetService::class.java),
        mock(EducationProgramRepository::class.java), mock(UploadedFileService::class.java), counter,
    )

    @Test
    fun `상세 - 조회수 증가가 실패하면 기록을 지워, 다시 볼 때 센다`() {
        stubPost()
        `when`(postRepo.increaseViewCount(10L)).thenThrow(org.springframework.dao.QueryTimeoutException("db")).thenReturn(1)
        val svc = serviceWith(inMemoryCounter())

        org.assertj.core.api.Assertions.assertThatThrownBy { svc.detail(10, null, "a:x") }
            .isInstanceOf(org.springframework.dao.QueryTimeoutException::class.java)
        svc.detail(10, null, "a:x")   // 재시도는 센다
        svc.detail(10, null, "a:x")   // 그다음은 24시간 중복
        verify(postRepo, times(2)).increaseViewCount(10L)
    }

    @Test
    fun `상세 - 증가 뒤 트랜잭션이 롤백되면 기록을 지우고, 커밋되면 남긴다`() {
        stubPost()
        val svc = serviceWith(inMemoryCounter())
        fun inTransaction(status: Int) {
            org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization()
            try {
                svc.detail(10, null, "a:x")
                org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                    .forEach { it.afterCompletion(status) }
            } finally {
                org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization()
            }
        }
        inTransaction(org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK)
        inTransaction(org.springframework.transaction.support.TransactionSynchronization.STATUS_COMMITTED)   // 롤백분은 지워져 다시 센다
        inTransaction(org.springframework.transaction.support.TransactionSynchronization.STATUS_COMMITTED)   // 커밋분은 남아 중복
        verify(postRepo, times(2)).increaseViewCount(10L)
    }

    @Test
    fun `상세 - 조회자 키가 없거나(봇·SSR·HEAD) 작성자 본인이면 Redis 도 부르지 않는다`() {
        stubPost()
        service.detail(10, null, null)
        service.detail(10, author, "u:1")
        verify(viewCounter, never()).firstView(org.mockito.ArgumentMatchers.anyLong(), anyString())
        verify(postRepo, never()).increaseViewCount(10L)
    }
}
