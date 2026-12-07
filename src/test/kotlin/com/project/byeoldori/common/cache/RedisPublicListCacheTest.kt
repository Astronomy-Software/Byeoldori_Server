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

/** 공개 목록 캐시: 적중·미스·무효화(커밋 뒤)·Redis 장애 시 DB 로 직접 읽기. Redis 는 메모리 맵으로 흉내 낸다. */
class RedisPublicListCacheTest {

    private val store = HashMap<String, String>()
    private val ttls = HashMap<String, Duration>()
    var broken = false
    var redisCalls = 0

    @Suppress("UNCHECKED_CAST")
    private val ops: ValueOperations<String, String> = mock(ValueOperations::class.java) as ValueOperations<String, String>
    private val redis = mock(StringRedisTemplate::class.java).also { `when`(it.opsForValue()).thenReturn(ops) }

    init {
        fun guard() { redisCalls++; if (broken) throw RedisConnectionFailureException("down") }
        doAnswer { guard(); store[it.arguments[0] as String] }.`when`(ops).get(anyString())
        doAnswer {
            guard()
            store[it.arguments[0] as String] = it.arguments[1] as String
            ttls[it.arguments[0] as String] = it.arguments[2] as Duration
            null
        }.`when`(ops).set(anyString(), anyString(), org.mockito.ArgumentMatchers.any(Duration::class.java) ?: Duration.ZERO)
        doAnswer {
            guard()
            val k = it.arguments[0] as String
            val n = (store[k]?.toLong() ?: 0) + 1
            store[k] = n.toString(); n
        }.`when`(ops).increment(anyString())
    }

    private var now = Instant.parse("2026-12-08T00:00:00Z")
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant() = now
    }

    // 운영 ObjectMapper 와 같은 설정(Kotlin·java.time, ISO 날짜)
    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val cache = RedisPublicListCache(redis, mapper, clock)

    private val type = object : TypeReference<PageResponse<PostSummaryResponse>>() {}
    private val ns = PublicListCache.communityNs(PostType.FREE)

    private fun response(title: String) = PageResponse(
        content = listOf(
            PostSummaryResponse(
                id = 1, type = PostType.FREE, title = title, authorId = 2, authorNickname = "별", contentSummary = "요약",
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
        val first = cache.getOrLoad(ns, "LATEST:0:20", type) { load() }
        val second = cache.getOrLoad(ns, "LATEST:0:20", type) { load("다른 값") }

        assertThat(loads).isEqualTo(1)
        assertThat(second).isEqualTo(first)  // 역직렬화한 값이 DB 응답과 같다(날짜·enum 포함)
        assertThat(ttls.values.single()).isEqualTo(Duration.ofSeconds(30))
        // 정렬·페이지·크기가 다르면 다른 항목
        cache.getOrLoad(ns, "VIEWS:0:20", type) { load() }
        assertThat(loads).isEqualTo(2)
    }

    @Test
    fun `무효화는 세대를 올려 이후 요청이 DB 로 다시 읽게 하고, 다른 타입은 그대로다`() {
        val review = PublicListCache.communityNs(PostType.REVIEW)
        cache.getOrLoad(ns, "LATEST:0:20", type) { load() }
        cache.getOrLoad(review, "LATEST:0:20", type) { load() }
        cache.invalidate(ns)

        assertThat(cache.getOrLoad(ns, "LATEST:0:20", type) { load("새 글") }.content.single().title).isEqualTo("새 글")
        cache.getOrLoad(review, "LATEST:0:20", type) { load() }
        assertThat(loads).isEqualTo(3)
    }

    @Test
    fun `트랜잭션 안의 무효화는 커밋 뒤에만 세대를 올린다(롤백이면 그대로)`() {
        cache.getOrLoad(ns, "LATEST:0:20", type) { load() }

        TransactionSynchronizationManager.initSynchronization()
        cache.invalidate(ns)
        assertThat(store["publist:$ns:gen"]).isNull()  // 커밋 전에는 아직 옛 캐시
        TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCompletion(1) }  // 롤백
        assertThat(store["publist:$ns:gen"]).isNull()
        TransactionSynchronizationManager.clearSynchronization()

        TransactionSynchronizationManager.initSynchronization()
        cache.invalidate(ns)  // 다음 트랜잭션 — 커밋
        TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCommit() }
        assertThat(store["publist:$ns:gen"]).isEqualTo("1")
    }

    @Test
    fun `Redis 장애면 DB 로 바로 읽고, 30초 동안은 Redis 를 건너뛴 뒤 다시 쓴다`() {
        broken = true
        assertThat(cache.getOrLoad(ns, "LATEST:0:20", type) { load("DB") }.content.single().title).isEqualTo("DB")
        val callsAfterFailure = redisCalls

        cache.getOrLoad(ns, "LATEST:0:20", type) { load("DB") }
        assertThat(redisCalls).isEqualTo(callsAfterFailure)  // 건너뜀(장애 중 요청마다 연결을 기다리지 않음)
        assertThat(loads).isEqualTo(2)

        broken = false
        now = now.plusSeconds(31)
        cache.getOrLoad(ns, "LATEST:0:20", type) { load() }
        cache.getOrLoad(ns, "LATEST:0:20", type) { load() }
        assertThat(loads).isEqualTo(3)  // 다시 캐시를 쓴다
    }

    @Test
    fun `저장이 실패해도 DB 응답을 돌려주고, DB 오류는 그대로 던진다`() {
        doAnswer { throw RedisConnectionFailureException("down") }
            .`when`(ops).set(anyString(), anyString(), org.mockito.ArgumentMatchers.any(Duration::class.java) ?: Duration.ZERO)
        assertThat(cache.getOrLoad(ns, "LATEST:0:20", type) { load("DB") }.content.single().title).isEqualTo("DB")

        now = now.plusSeconds(31)
        assertThatThrownBy { cache.getOrLoad(ns, "LATEST:0:20", type) { throw IllegalStateException("db down") } }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `깨진 캐시 값은 무시하고 DB 로 다시 읽어 덮어쓴다`() {
        store["publist:$ns:v0:LATEST:0:20"] = "{not json"
        assertThat(cache.getOrLoad(ns, "LATEST:0:20", type) { load("DB") }.content.single().title).isEqualTo("DB")
        assertThat(store["publist:$ns:v0:LATEST:0:20"]).contains("\"DB\"")
    }

    @Test
    fun `NONE 은 늘 DB 로 읽는다`() {
        PublicListCache.NONE.getOrLoad(ns, "x", type) { load() }
        PublicListCache.NONE.getOrLoad(ns, "x", type) { load() }
        assertThat(loads).isEqualTo(2)
    }
}
