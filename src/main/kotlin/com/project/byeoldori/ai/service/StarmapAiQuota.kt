package com.project.byeoldori.ai.service

import com.project.byeoldori.ai.config.StarmapAiProperties
import com.project.byeoldori.common.exception.AiQuotaExceededException
import com.project.byeoldori.common.exception.AiUnavailableException
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 별지도 AI 도우미의 하루(KST) 사용 한도. 키는 ai:starmap:u:{userId}:{yyyyMMdd}, ai:starmap:all:{yyyyMMdd}.
 *
 * 사용자 한도(user-daily-limit)가 0 이하면 사용자별 한도 없이 전체 한도만 본다(사용자 카운터는 통계용으로 계속 올린다).
 * 두 한도를 Lua 스크립트 하나로 확인하고 함께 올린다(INCR + 이틀 TTL, RateLimitFilter 와 같은 방식).
 * 한도에 걸린 요청은 어느 카운터도 올리지 않는다. Redis 가 응답하지 않으면 통과시키지 않고 503 으로 막는다
 * (로그인 레이트리밋과 달리 여기서는 비용 상한이 가용성보다 중요하다).
 * Claude 호출이 실패하면 [refund] 로 두 카운터를 하나씩 되돌린다(0 아래로는 내리지 않는다).
 */
@Component
class StarmapAiQuota(
    private val redis: StringRedisTemplate,
    private val props: StarmapAiProperties,
    private val clock: Clock = Clock.system(KST),
) {
    private val log = LoggerFactory.getLogger(StarmapAiQuota::class.java)

    /** 한 번 쓴다. 쓴 뒤 남은 횟수(사용자·전체 중 작은 쪽)를 돌려준다. 한도면 429, Redis 오류면 503. */
    fun consume(userId: Long): Int {
        val (userKey, globalKey) = keys(userId)
        val result: Long? = try {
            redis.execute(
                CHECK_AND_INCR, listOf(userKey, globalKey),
                props.userDailyLimit.toString(), props.globalDailyLimit.toString(), TTL.seconds.toString(),
            )
        } catch (e: Exception) {
            log.warn("starmap-ai quota check failed, denying - userId={} ({})", userId, e.javaClass.simpleName)
            throw AiUnavailableException()
        }
        if (result == null) {
            log.warn("starmap-ai quota check returned null, denying - userId={}", userId)
            throw AiUnavailableException()
        }

        return when {
            result == USER_LIMITED -> throw AiQuotaExceededException(
                "오늘 AI 도우미 질문 ${props.userDailyLimit}회를 모두 사용했습니다. 내일 다시 이용해주세요."
            )
            result == GLOBAL_LIMITED -> {
                log.warn("starmap-ai global daily limit reached ({})", props.globalDailyLimit)
                throw AiQuotaExceededException("오늘은 AI 도우미 이용이 많아 더 받을 수 없습니다. 내일 다시 이용해주세요.")
            }
            else -> result.coerceAtLeast(0).toInt()
        }
    }

    /** Claude 호출이 실패했을 때 consume 한 한 번을 되돌린다. 실패해도 요청 결과는 바꾸지 않는다(로그만). */
    fun refund(userId: Long) {
        val (userKey, globalKey) = keys(userId)
        try {
            redis.execute(REFUND, listOf(userKey, globalKey))
        } catch (e: Exception) {
            log.warn("starmap-ai quota refund failed - userId={} ({})", userId, e.javaClass.simpleName)
        }
    }

    /** 오늘 남은 횟수(사용자 한도와 전체 한도 중 작은 쪽). Redis 오류면 503. */
    fun remaining(userId: Long): Int {
        val (userKey, globalKey) = keys(userId)
        val counts: List<String?>? = try {
            redis.opsForValue().multiGet(listOf(userKey, globalKey))
        } catch (e: Exception) {
            log.warn("starmap-ai quota read failed - userId={} ({})", userId, e.javaClass.simpleName)
            throw AiUnavailableException()
        }
        if (counts == null) throw AiUnavailableException()
        val used = counts.map { it?.toLongOrNull() ?: 0L }
        val globalLeft = props.globalDailyLimit - used.getOrElse(1) { 0L }
        if (props.userDailyLimit <= 0) return globalLeft.coerceAtLeast(0).toInt()
        val userLeft = props.userDailyLimit - used.getOrElse(0) { 0L }
        return minOf(userLeft, globalLeft).coerceAtLeast(0).toInt()
    }

    internal fun keys(userId: Long): Pair<String, String> {
        val day = LocalDate.now(clock.withZone(KST)).format(DAY)
        return "ai:starmap:u:$userId:$day" to "ai:starmap:all:$day"
    }

    companion object {
        val KST: ZoneId = ZoneId.of("Asia/Seoul")
        private val DAY = DateTimeFormatter.ofPattern("yyyyMMdd")
        private val TTL = Duration.ofDays(2)
        const val USER_LIMITED = -1L
        const val GLOBAL_LIMITED = -2L

        /**
         * KEYS[1]=사용자, KEYS[2]=전체 / ARGV[1]=사용자 한도, ARGV[2]=전체 한도, ARGV[3]=TTL(초).
         * 반환: 올린 뒤 남은 횟수 min(사용자, 전체)(0 이상), 또는 -1(사용자 한도)/-2(전체 한도).
         */
        internal val CHECK_AND_INCR: RedisScript<Long> = DefaultRedisScript(
            """
            local u = tonumber(redis.call('GET', KEYS[1]) or '0')
            if tonumber(ARGV[1]) > 0 and u >= tonumber(ARGV[1]) then return -1 end
            local g = tonumber(redis.call('GET', KEYS[2]) or '0')
            if g >= tonumber(ARGV[2]) then return -2 end
            local counts = {}
            for i = 1, 2 do
                counts[i] = redis.call('INCR', KEYS[i])
                if redis.call('TTL', KEYS[i]) < 0 then
                    redis.call('EXPIRE', KEYS[i], ARGV[3])
                end
            end
            local gLeft = tonumber(ARGV[2]) - counts[2]
            if tonumber(ARGV[1]) <= 0 then return gLeft end
            return math.min(tonumber(ARGV[1]) - counts[1], gLeft)
            """.trimIndent(),
            Long::class.javaObjectType
        )

        /** KEYS[1]=사용자, KEYS[2]=전체. 1 이상인 카운터만 하나씩 내린다. */
        internal val REFUND: RedisScript<Long> = DefaultRedisScript(
            """
            for i = 1, 2 do
                local v = tonumber(redis.call('GET', KEYS[i]) or '0')
                if v > 0 then redis.call('DECR', KEYS[i]) end
            end
            return 1
            """.trimIndent(),
            Long::class.javaObjectType
        )
    }
}
