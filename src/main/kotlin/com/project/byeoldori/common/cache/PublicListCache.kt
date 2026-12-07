package com.project.byeoldori.common.cache

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.community.common.domain.PostType
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.Sort
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 공개 목록 응답의 짧은 캐시(Redis, TTL 30초). 사용자와 무관한 응답에만 쓴다.
 * - 커뮤니티 글 목록: 비로그인·검색어 없음·앞쪽 페이지만, 후기·자유글만(PostController). 교육글 목록은 작성 중(DRAFT)으로
 *   되돌린 글이 캐시에 남으면 안 되므로 캐시하지 않는다. 로그인 응답은 좋아요 여부·프로필 사진이 달라 캐시하지 않는다.
 * - 관측지 목록(ObservationSiteController).
 * 글 상세는 조회수를 세야 하므로 캐시하지 않는다. 같은 키의 동시 미스를 한 번으로 모으지는 않는다(single-flight 없음).
 *
 * 무효화: 이름공간(커뮤니티 글 타입별, 관측지)마다 세대 번호를 두고 키에 넣는다. 바뀌면 커밋 뒤에 세대를 올려
 * 이전 키를 더는 읽지 않게 한다(옛 키는 TTL 로 사라진다). 커밋 전 값을 읽은 요청이 늦게 저장해도 옛 세대 키라 새 요청에 보이지 않는다.
 * 세대 올리기는 쓰기 요청을 기다리게 하지 않도록 별도 스레드에서 짧은 제한 시간으로 하고 한 번 다시 시도한다.
 * 그래도 실패하면 이 인스턴스는 [DISABLE_ON_INVALIDATION_FAILURE] 동안 캐시를 읽지 않고, 다른 인스턴스도 그러도록
 * Redis 에 우회 표시([BYPASS_KEY])를 남긴다(최선 노력 — Redis 가 아예 안 되면 다른 인스턴스는 읽기 실패로 DB 를 읽는다).
 * 세대를 올리지 않는 변경(조회수·댓글 수)은 TTL 만큼 늦게 보인다.
 *
 * Redis 읽기가 실패하면 DB 로 바로 읽고, [BACKOFF] 동안 Redis 를 건너뛴다(장애 중 요청마다 연결 대기를 반복하지 않게).
 */
interface PublicListCache {
    /** [ns] 이름공간의 [variant] 응답을 캐시에서 찾고, 없으면 [loader] 로 읽어 저장한다. loader 의 예외는 그대로 던진다. */
    fun <T : Any> getOrLoad(ns: String, variant: String, type: TypeReference<T>, loader: () -> T): T

    /** [ns] 이름공간의 캐시를 비운다. 트랜잭션 안이면 커밋 뒤에, 아니면 바로(어느 쪽이든 호출자를 기다리게 하지 않는다). */
    fun invalidate(ns: String)

    /** 작성자 닉네임처럼 모든 커뮤니티 목록에 나오는 값이 바뀌었을 때 */
    fun invalidateCommunity() = CACHED_POST_TYPES.forEach { invalidate(communityNs(it)) }

    companion object {
        val TTL: Duration = Duration.ofSeconds(30)
        val BACKOFF: Duration = Duration.ofSeconds(30)
        val DISABLE_ON_INVALIDATION_FAILURE: Duration = Duration.ofSeconds(60)
        val COMMAND_TIMEOUT: Duration = Duration.ofMillis(200)
        const val BYPASS_KEY = "publist:bypass"

        /** 캐시하는 글 타입. 교육글은 작성 중(DRAFT) 전환이 공개 여부를 바꾸므로 넣지 않는다 */
        val CACHED_POST_TYPES: Set<PostType> = setOf(PostType.REVIEW, PostType.FREE)

        fun communityNs(type: PostType) = "community:${type.name}"
        const val SITES_NS = "sites"

        /** 정렬을 키 문자열로. 속성·방향·대소문자 무시·null 순서를 모두 넣어 다른 정렬이 같은 키를 쓰지 않게 한다 */
        fun sortKey(sort: Sort): String =
            if (sort.isUnsorted) "unsorted"
            else sort.joinToString(",") { "${it.property}.${it.direction}.${if (it.isIgnoreCase) "ic" else "cs"}.${it.nullHandling}" }

        /** 캐시를 쓰지 않는 구현(테스트·Redis 없는 조립용). 늘 loader 를 부른다. */
        val NONE: PublicListCache = object : PublicListCache {
            override fun <T : Any> getOrLoad(ns: String, variant: String, type: TypeReference<T>, loader: () -> T): T = loader()
            override fun invalidate(ns: String) {}
        }
    }
}

@Component
class RedisPublicListCache internal constructor(
    private val redis: StringRedisTemplate,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
    // 세대 올리기·우회 표시처럼 호출자를 기다리게 하지 않을 Redis 명령을 돌리는 작은 풀
    private val commands: ExecutorService,
    private val commandTimeout: Duration,
) : PublicListCache {
    @Autowired
    constructor(redis: StringRedisTemplate, objectMapper: ObjectMapper) :
        this(redis, objectMapper, Clock.systemUTC(), newCommandPool(), PublicListCache.COMMAND_TIMEOUT)

    private val log = LoggerFactory.getLogger(RedisPublicListCache::class.java)

    @Volatile
    private var skipUntilMillis = 0L

    private fun genKey(ns: String) = "publist:$ns:gen"
    private fun valueKey(ns: String, gen: String, variant: String) = "publist:$ns:v$gen:$variant"

    private fun redisAvailable() = clock.millis() >= skipUntilMillis

    private fun skipFor(d: Duration) {
        val until = clock.millis() + d.toMillis()
        if (until > skipUntilMillis) skipUntilMillis = until
    }

    override fun <T : Any> getOrLoad(ns: String, variant: String, type: TypeReference<T>, loader: () -> T): T {
        if (!redisAvailable()) return loader()
        val key = try {
            val ops = redis.opsForValue()
            // 우회 표시와 세대를 한 번에 읽는다
            val (bypass, gen) = ops.multiGet(listOf(PublicListCache.BYPASS_KEY, genKey(ns))).orEmpty().let { it.getOrNull(0) to it.getOrNull(1) }
            if (bypass != null) return loader()
            val k = valueKey(ns, gen ?: "0", variant)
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
            skipFor(PublicListCache.BACKOFF)
            log.warn("공개 목록 캐시 조회 실패, {}초 동안 DB 로 직접 읽음 ({})", PublicListCache.BACKOFF.seconds, e.javaClass.simpleName)
            return loader()
        }

        val value = loader()
        try {
            redis.opsForValue().set(key, objectMapper.writeValueAsString(value), PublicListCache.TTL)
        } catch (e: JsonProcessingException) {
            log.warn("공개 목록 캐시 저장용 직렬화 실패 - {}", ns)
        } catch (e: Exception) {
            skipFor(PublicListCache.BACKOFF)
            log.warn("공개 목록 캐시 저장 실패, {}초 동안 DB 로 직접 읽음 ({})", PublicListCache.BACKOFF.seconds, e.javaClass.simpleName)
        }
        return value
    }

    override fun invalidate(ns: String) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() {
                    bumpGeneration(ns)
                }
            })
        } else {
            bumpGeneration(ns)
        }
    }

    /** 세대를 올린다(비동기, 제한 시간 [commandTimeout], 실패하면 한 번 더). 반환값은 테스트가 끝을 기다리는 데 쓴다. */
    internal fun bumpGeneration(ns: String): CompletableFuture<*> =
        timed { redis.opsForValue().increment(genKey(ns)) }
            .exceptionallyCompose { timed { redis.opsForValue().increment(genKey(ns)) } }
            .handle { _, e ->
                if (e != null) onInvalidationFailure(ns, e)
                null
            }

    private fun onInvalidationFailure(ns: String, e: Throwable) {
        // 옛 목록(지운 글 등)을 내보내지 않도록 이 인스턴스는 캐시를 읽지 않는다(TTL 보다 길게)
        skipFor(PublicListCache.DISABLE_ON_INVALIDATION_FAILURE)
        log.warn(
            "공개 목록 캐시 무효화 실패({}), {}초 동안 캐시를 쓰지 않음 ({})",
            ns, PublicListCache.DISABLE_ON_INVALIDATION_FAILURE.seconds, (e.cause ?: e).javaClass.simpleName
        )
        // 다른 인스턴스도 읽지 않게 우회 표시를 남긴다(최선 노력)
        timed { redis.opsForValue().set(PublicListCache.BYPASS_KEY, "1", PublicListCache.DISABLE_ON_INVALIDATION_FAILURE) }
            .whenComplete { _, err -> if (err != null) log.warn("공개 목록 캐시 우회 표시 실패 ({})", (err.cause ?: err).javaClass.simpleName) }
    }

    private fun timed(command: () -> Unit): CompletableFuture<Void> = try {
        CompletableFuture.runAsync({ command() }, commands).orTimeout(commandTimeout.toMillis(), TimeUnit.MILLISECONDS)
    } catch (e: Exception) {
        // 풀이 가득 참(Redis 명령이 오래 멈춰 있음) 등
        CompletableFuture.failedFuture(e)
    }

    @PreDestroy
    fun shutdown() {
        commands.shutdownNow()
    }

    companion object {
        // Redis 가 멈춰 명령이 쌓여도 메모리·스레드가 늘지 않게 스레드 2개, 대기 256개로 둔다(넘치면 실패로 처리)
        private fun newCommandPool(): ExecutorService {
            val seq = AtomicInteger()
            return ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(256)) { r ->
                Thread(r, "publist-cache-${seq.incrementAndGet()}").apply { isDaemon = true }
            }
        }
    }
}
