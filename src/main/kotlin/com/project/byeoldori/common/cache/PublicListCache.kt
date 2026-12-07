package com.project.byeoldori.common.cache

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.community.common.domain.PostType
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Duration

/**
 * 공개 목록 응답의 짧은 캐시(Redis, TTL 30초). 사용자와 무관한 응답에만 쓴다.
 * - 커뮤니티 글 목록: 비로그인·검색어 없음·앞쪽 페이지만(PostController). 로그인 응답은 좋아요 여부·프로필 사진이 달라 캐시하지 않는다.
 * - 관측지 목록(ObservationSiteController).
 * 글 상세는 조회수를 세야 하므로 캐시하지 않는다.
 *
 * 무효화: 이름공간(커뮤니티 글 타입별, 관측지)마다 세대 번호를 두고 키에 넣는다. 바뀌면 커밋 뒤에 세대를 올려
 * 이전 키를 더는 읽지 않게 한다(옛 키는 TTL 로 사라진다). 커밋 전 값을 읽은 요청이 늦게 저장해도 옛 세대 키라 새 요청에 보이지 않는다.
 * 세대를 올리지 않는 변경(조회수·댓글 수·교육 평점·닉네임 등)은 TTL 만큼 늦게 보인다.
 *
 * Redis 가 실패하면 DB 로 바로 읽고, [BACKOFF] 동안 Redis 를 건너뛴다(장애 중 요청마다 연결 대기를 반복하지 않게).
 */
interface PublicListCache {
    /** [ns] 이름공간의 [variant] 응답을 캐시에서 찾고, 없으면 [loader] 로 읽어 저장한다. loader 의 예외는 그대로 던진다. */
    fun <T : Any> getOrLoad(ns: String, variant: String, type: TypeReference<T>, loader: () -> T): T

    /** [ns] 이름공간의 캐시를 비운다. 트랜잭션 안이면 커밋 뒤에, 아니면 바로. */
    fun invalidate(ns: String)

    companion object {
        val TTL: Duration = Duration.ofSeconds(30)
        val BACKOFF: Duration = Duration.ofSeconds(30)

        fun communityNs(type: PostType) = "community:${type.name}"
        const val SITES_NS = "sites"

        /** 캐시를 쓰지 않는 구현(테스트·Redis 없는 조립용). 늘 loader 를 부른다. */
        val NONE: PublicListCache = object : PublicListCache {
            override fun <T : Any> getOrLoad(ns: String, variant: String, type: TypeReference<T>, loader: () -> T): T = loader()
            override fun invalidate(ns: String) {}
        }
    }
}

@Component
class RedisPublicListCache(
    private val redis: StringRedisTemplate,
    private val objectMapper: ObjectMapper,
    private val clock: Clock = Clock.systemUTC(),
) : PublicListCache {
    private val log = LoggerFactory.getLogger(this::class.java)

    @Volatile
    private var skipUntilMillis = 0L

    private fun genKey(ns: String) = "publist:$ns:gen"
    private fun valueKey(ns: String, gen: String, variant: String) = "publist:$ns:v$gen:$variant"

    private fun redisAvailable() = clock.millis() >= skipUntilMillis

    private fun markFailure(what: String, e: Exception) {
        skipUntilMillis = clock.millis() + PublicListCache.BACKOFF.toMillis()
        log.warn("공개 목록 캐시 {} 실패, {}초 동안 DB 로 직접 읽음 ({})", what, PublicListCache.BACKOFF.seconds, e.javaClass.simpleName)
    }

    override fun <T : Any> getOrLoad(ns: String, variant: String, type: TypeReference<T>, loader: () -> T): T {
        if (!redisAvailable()) return loader()
        val key = try {
            val ops = redis.opsForValue()
            val k = valueKey(ns, ops.get(genKey(ns)) ?: "0", variant)
            val cached = ops.get(k)
            if (cached != null) {
                try {
                    return objectMapper.readValue(cached, type)
                } catch (e: JsonProcessingException) {
                    // 응답 형식이 바뀐 배포 직후 등. 새로 읽어 덮어쓴다
                    log.warn("공개 목록 캐시 값을 읽지 못해 다시 조회 - {}", ns)
                }
            }
            k
        } catch (e: Exception) {
            markFailure("조회", e)
            return loader()
        }

        val value = loader()
        try {
            redis.opsForValue().set(key, objectMapper.writeValueAsString(value), PublicListCache.TTL)
        } catch (e: JsonProcessingException) {
            log.warn("공개 목록 캐시 저장용 직렬화 실패 - {}", ns)
        } catch (e: Exception) {
            markFailure("저장", e)
        }
        return value
    }

    override fun invalidate(ns: String) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() = bumpGeneration(ns)
            })
        } else {
            bumpGeneration(ns)
        }
    }

    private fun bumpGeneration(ns: String) {
        // 백오프 중에도 시도한다. 성공하면 Redis 가 돌아온 뒤 옛 응답을 TTL 동안 내보내지 않는다
        try {
            redis.opsForValue().increment(genKey(ns))
        } catch (e: Exception) {
            // 못 올리면 이 이름공간은 TTL(30초) 뒤에 바뀐 값이 보인다
            markFailure("무효화", e)
        }
    }
}
