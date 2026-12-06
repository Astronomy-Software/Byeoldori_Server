package com.project.byeoldori.ai.service

import com.project.byeoldori.ai.config.StarmapAiProperties
import com.project.byeoldori.common.exception.AiQuotaExceededException
import com.project.byeoldori.common.exception.AiUnavailableException
import com.project.byeoldori.common.exception.ErrorCode
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.http.HttpStatus
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class StarmapAiQuotaTest {

    private val redis = mock(StringRedisTemplate::class.java)
    private val props = StarmapAiProperties(userDailyLimit = 30, globalDailyLimit = 500)
    // UTC 12/05 15:30 = KST 12/06 00:30 → 날짜 키는 KST 기준 20261206
    private val clock = Clock.fixed(Instant.parse("2026-12-05T15:30:00Z"), ZoneOffset.UTC)
    private val quota = StarmapAiQuota(redis, props, clock)

    private val keys = listOf("ai:starmap:u:7:20261206", "ai:starmap:all:20261206")

    private fun stubScript(result: Long?) {
        `when`(redis.execute(eq(StarmapAiQuota.CHECK_AND_INCR), eq(keys), eq("30"), eq("500"), eq("172800"))).thenReturn(result)
    }

    @Test
    fun `키는 KST 날짜를 쓰고 이틀 TTL 을 건다`() {
        assertThat(quota.keys(7)).isEqualTo(keys[0] to keys[1])
        stubScript(5)
        assertThat(quota.consume(7)).isEqualTo(25)
    }

    @Test
    fun `사용자 한도에 걸리면 429 와 한국어 안내`() {
        stubScript(StarmapAiQuota.USER_LIMITED)
        val e = assertThrows<AiQuotaExceededException> { quota.consume(7) }
        assertThat(e.message).contains("30회")
        assertThat(e.errorCode.status).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
    }

    @Test
    fun `전체 한도에 걸리면 429`() {
        stubScript(StarmapAiQuota.GLOBAL_LIMITED)
        assertThatThrownBy { quota.consume(7) }
            .isInstanceOf(AiQuotaExceededException::class.java)
            .hasMessageContaining("내일")
    }

    @Test
    fun `Redis 가 실패하면 통과시키지 않고 503`() {
        `when`(redis.execute(eq(StarmapAiQuota.CHECK_AND_INCR), anyList(), anyString(), anyString(), anyString()))
            .thenThrow(RedisConnectionFailureException("down"))
        val e = assertThrows<AiUnavailableException> { quota.consume(7) }
        assertThat(e.errorCode).isEqualTo(ErrorCode.AI_UNAVAILABLE)
        assertThat(ErrorCode.AI_UNAVAILABLE.status).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
    }

    @Test
    fun `스크립트 결과가 없으면 503`() {
        stubScript(null)
        assertThatThrownBy { quota.consume(7) }.isInstanceOf(AiUnavailableException::class.java)
    }

    @Test
    fun `남은 횟수는 사용자·전체 한도 중 작은 쪽, 읽기 실패면 null`() {
        @Suppress("UNCHECKED_CAST")
        val ops = mock(ValueOperations::class.java) as ValueOperations<String, String>
        `when`(redis.opsForValue()).thenReturn(ops)

        `when`(ops.multiGet(keys)).thenReturn(listOf("4", "10"))
        assertThat(quota.remaining(7)).isEqualTo(26)

        `when`(ops.multiGet(keys)).thenReturn(listOf("4", "499"))
        assertThat(quota.remaining(7)).isEqualTo(1)

        `when`(ops.multiGet(keys)).thenReturn(listOf(null, "600"))
        assertThat(quota.remaining(7)).isEqualTo(0)

        `when`(ops.multiGet(keys)).thenReturn(listOf(null, null))
        assertThat(quota.remaining(7)).isEqualTo(30)

        `when`(ops.multiGet(keys)).thenThrow(RedisConnectionFailureException("down"))
        assertThat(quota.remaining(7)).isNull()
    }

    @Test
    fun `스크립트는 두 한도를 먼저 확인하고 함께 올리며 TTL 없는 키에 TTL 을 건다`() {
        val script = StarmapAiQuota.CHECK_AND_INCR.scriptAsString
        assertThat(script.indexOf("return -1")).isLessThan(script.indexOf("INCR'"))
        assertThat(script.indexOf("return -2")).isLessThan(script.indexOf("INCR'"))
        assertThat(script).contains("EXPIRE").contains("TTL")
        assertThat(StarmapAiQuota.CHECK_AND_INCR.resultType).isEqualTo(java.lang.Long::class.java)
    }
}
