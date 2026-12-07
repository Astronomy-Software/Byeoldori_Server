package com.project.byeoldori.common.cache

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.common.dto.PageResponse
import com.project.byeoldori.community.post.dto.PostSummaryResponse
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 공개 목록 캐시: 적중·미스·무효화(커밋 뒤, 비동기)·Redis 장애 시 DB 로 직접 읽기·무효화 실패 시 캐시 끄기와 우회 표시.
 * Redis 는 메모리 맵으로 흉내 낸다.
 */
class RedisPublicListCacheTest {

    private val store = ConcurrentHashMap<String, String>()
    private val ttls = ConcurrentHashMap<String, Duration>()
    @Volatile var broken = false
    @Volatile var incrDelayMillis = 0L
    @Volatile var redisCalls = 0
    @Volatile var incrCalls = 0
    @Volatile var incrDone = 0

    @Suppress("UNCHECKED_CAST")
    private val ops: ValueOperations<String, String> = mock(ValueOperations::class.java) as ValueOperations<String, String>
    private val redis = mock(StringRedisTemplate::class.java).also { `when`(it.opsForValue()).thenReturn(ops) }

    init {
        fun guard() { redisCalls++; if (broken) throw RedisConnectionFailureException("down") }
        doAnswer { guard(); store[it.arguments[0] as String] }.`when`(ops).get(anyString())
        doAnswer { inv -> guard(); (inv.arguments[0] as Collection<*>).map { store[it as String] } }.`when`(ops).multiGet(anyCollection())
        doAnswer {
            guard()
            store[it.arguments[0] as String] = it.arguments[1] as String
            ttls[it.arguments[0] as String] = it.arguments[2] as Duration
            null
        }.`when`(ops).set(anyString(), anyString(), org.mockito.ArgumentMatchers.any(Duration::class.java) ?: Duration.ZERO)
        doAnswer {
            incrCalls++
            try {
                if (incrDelayMillis > 0) Thread.sleep(incrDelayMillis)
                guard()
                val k = it.arguments[0] as String
                store.merge(k, "1") { old, _ -> (old.toLong() + 1).toString() }!!.toLong()
            } finally {
                incrDone++
            }
        }.`when`(ops).increment(anyString())
    }

    private var now = Instant.parse("2026-12-08T00:00:00Z")
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant() = now
    }

    /** 호출한 스레드에서 바로 실행(무효화 결과를 곧바로 확인하려고) */
    private class DirectExecutorService : AbstractExecutorService() {
        @Volatile private var down = false
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() { down = true }
        override fun shutdownNow(): MutableList<Runnable> { down = true; return mutableListOf() }
        override fun isShutdown() = down
        override fun isTerminated() = down
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    // 운영 ObjectMapper 와 같은 설정(Kotlin·java.time, ISO 날짜)
    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    private fun cacheWith(pool: ExecutorService = DirectExecutorService(), timeout: Duration = Duration.ofMillis(200)) =
        RedisPublicListCache(redis, mapper, clock, pool, timeout)

    private val cache = cacheWith()

    private val type = object : TypeReference<PageResponse<PostSummaryResponse>>() {}
    private val ns = PublicListCache.communityNs(PostType.FREE)

    private fun response(title: String) = PageResponse(
        content = listOf(
            PostSummaryResponse(
                id = 1, type = PostType.FREE, title = title, authorId = 2, authorNickname = "별", contentSummary = "요약🌟",
                viewCount = 3, likeCount = 4, commentCount = 5, createdAt = LocalDateTime.of(2026, 12, 8, 9, 30), score = 0.0,
            )
        ),
        page = 0, size = 20, totalElements = 1, totalPages = 1,
    )

    private var loads = 0
    private fun load(title: String = "글"): PageResponse<PostSummaryResponse> { loads++; return response(title) }

    @AfterEach
    fun cleanTx() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization()
    }

    @Test
    fun `미스면 DB 로 읽어 30초 TTL 로 저장하고, 다음 요청은 같은 값을 캐시에서 돌려준다`() {
        val first = cache.getOrLoad(ns, "0:20:s", type) { load() }
        val second = cache.getOrLoad(ns, "0:20:s", type) { load("다른 값") }

        assertThat(loads).isEqualTo(1)
        assertThat(second).isEqualTo(first)  // 역직렬화한 값이 DB 응답과 같다(날짜·enum·이모지 포함)
        assertThat(ttls.values.single()).isEqualTo(Duration.ofSeconds(30))
        cache.getOrLoad(ns, "1:20:s", type) { load() }
        assertThat(loads).isEqualTo(2)
    }

    @Test
    fun `무효화는 세대를 올려 이후 요청이 DB 로 다시 읽게 하고, 다른 이름공간은 그대로다`() {
        val review = PublicListCache.communityNs(PostType.REVIEW)
        cache.getOrLoad(ns, "0:20:s", type) { load() }
        cache.getOrLoad(review, "0:20:s", type) { load() }
        cache.invalidate(ns)

        assertThat(cache.getOrLoad(ns, "0:20:s", type) { load("새 글") }.content.single().title).isEqualTo("새 글")
        cache.getOrLoad(review, "0:20:s", type) { load() }
        assertThat(loads).isEqualTo(3)
    }

    @Test
    fun `커뮤니티 전체 무효화는 캐시하는 글 타입(후기·자유)을 모두 비운다`() {
        cache.invalidateCommunity()
        assertThat(store.keys).containsExactlyInAnyOrder("publist:community:REVIEW:gen", "publist:community:FREE:gen")
    }

    @Test
    fun `트랜잭션 안의 무효화는 커밋 뒤에만 세대를 올린다(롤백이면 그대로)`() {
        TransactionSynchronizationManager.initSynchronization()
        cache.invalidate(ns)
        assertThat(store["publist:$ns:gen"]).isNull()  // 커밋 전에는 아직 옛 캐시
        TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCompletion(1) }  // 롤백
        assertThat(store["publist:$ns:gen"]).isNull()
        TransactionSynchronizationManager.clearSynchronization()

        TransactionSynchronizationManager.initSynchronization()
        cache.invalidate(ns)
        TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCommit() }
        assertThat(store["publist:$ns:gen"]).isEqualTo("1")
    }

    @Test
    fun `세대 올리기가 멈춰도 호출자는 기다리지 않고, 제한 시간 뒤 한 번 더 시도하고 실패하면 캐시를 끄고 우회 표시를 남긴다`() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val c = cacheWith(pool, Duration.ofMillis(100))
            c.getOrLoad(ns, "0:20:s", type) { load() }
            incrDelayMillis = 1_000  // Redis 가 응답하지 않는 상황

            val started = System.nanoTime()
            val bump = c.bumpGeneration(ns)
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(50))  // 쓰기 요청은 기다리지 않는다

            bump.get(2, TimeUnit.SECONDS)
            assertThat(incrCalls).isEqualTo(2)  // 처음 + 다시 한 번
            // 우회 표시(다른 인스턴스용, 60초)
            val deadline = System.currentTimeMillis() + 2_000
            while (store[PublicListCache.BYPASS_KEY] == null && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertThat(store[PublicListCache.BYPASS_KEY]).isEqualTo("1")
            assertThat(ttls[PublicListCache.BYPASS_KEY]).isEqualTo(Duration.ofSeconds(60))

            // 늦게 끝나는 명령까지 기다린 뒤 센다
            while (incrDone < 2 && System.currentTimeMillis() < deadline + 2_000) Thread.sleep(10)
            // 이 인스턴스는 60초 동안 캐시를 읽지 않는다(옛 목록을 내보내지 않음)
            val callsBefore = redisCalls
            assertThat(c.getOrLoad(ns, "0:20:s", type) { load("DB") }.content.single().title).isEqualTo("DB")
            assertThat(redisCalls).isEqualTo(callsBefore)
            now = now.plusSeconds(59)
            c.getOrLoad(ns, "0:20:s", type) { load("DB") }
            assertThat(redisCalls).isEqualTo(callsBefore)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `우회 표시가 있으면 모든 인스턴스가 캐시를 읽지도 저장하지도 않는다`() {
        cache.getOrLoad(ns, "0:20:s", type) { load("옛 값") }
        store[PublicListCache.BYPASS_KEY] = "1"

        assertThat(cache.getOrLoad(ns, "0:20:s", type) { load("DB") }.content.single().title).isEqualTo("DB")
        assertThat(store.filterKeys { it.contains(":v") }.values.single()).contains("옛 값")  // 덮어쓰지도 않는다
    }

    @Test
    fun `Redis 읽기 장애면 DB 로 바로 읽고, 30초 동안은 Redis 를 건너뛴 뒤 다시 쓴다`() {
        broken = true
        assertThat(cache.getOrLoad(ns, "0:20:s", type) { load("DB") }.content.single().title).isEqualTo("DB")
        val callsAfterFailure = redisCalls

        cache.getOrLoad(ns, "0:20:s", type) { load("DB") }
        assertThat(redisCalls).isEqualTo(callsAfterFailure)
        assertThat(loads).isEqualTo(2)

        broken = false
        now = now.plusSeconds(31)
        cache.getOrLoad(ns, "0:20:s", type) { load() }
        cache.getOrLoad(ns, "0:20:s", type) { load() }
        assertThat(loads).isEqualTo(3)
    }

    @Test
    fun `저장이 실패해도 DB 응답을 돌려주고, DB 오류는 그대로 던진다`() {
        doAnswer { throw RedisConnectionFailureException("down") }
            .`when`(ops).set(anyString(), anyString(), org.mockito.ArgumentMatchers.any(Duration::class.java) ?: Duration.ZERO)
        assertThat(cache.getOrLoad(ns, "0:20:s", type) { load("DB") }.content.single().title).isEqualTo("DB")

        now = now.plusSeconds(31)
        assertThatThrownBy { cache.getOrLoad(ns, "0:20:s", type) { throw IllegalStateException("db down") } }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `깨진 캐시 값은 무시하고 DB 로 다시 읽어 덮어쓴다`() {
        store["publist:$ns:v0:0:20:s"] = "{not json"
        assertThat(cache.getOrLoad(ns, "0:20:s", type) { load("DB") }.content.single().title).isEqualTo("DB")
        assertThat(store["publist:$ns:v0:0:20:s"]).contains("\"DB\"")
    }

    @Test
    fun `NONE 은 늘 DB 로 읽는다`() {
        PublicListCache.NONE.getOrLoad(ns, "x", type) { load() }
        PublicListCache.NONE.getOrLoad(ns, "x", type) { load() }
        assertThat(loads).isEqualTo(2)
    }
}
