package com.project.byeoldori.common.web

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.assertj.core.api.Assertions.assertThat
import org.hibernate.StaleStateException
import org.slf4j.LoggerFactory
import org.junit.jupiter.api.Test
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver

/**
 * 동시 요청끼리의 충돌(낙관적 잠금 version 불일치·이미 지워진 행·락 대기 시간 초과·데드락)은
 * 서버 오류(500, ERROR)가 아니라 409 와 다시 시도하라는 고정 메시지로 응답한다.
 */
class ConcurrencyConflictHandlerTest {

    private val handler = GlobalExceptionHandler()
    private val resolver = ExceptionHandlerMethodResolver(GlobalExceptionHandler::class.java)

    // 사용자 데이터가 섞인 메시지(예외 메시지에는 엔티티 값이 들어갈 수 있다)
    private val conflicts = listOf(
        ObjectOptimisticLockingFailureException("com.project.byeoldori.user.entity.User", 7L, StaleStateException("star@gmail.com")),
        OptimisticLockingFailureException("Cannot save entity prog-1 with version 3"),
        CannotAcquireLockException("Lock wait timeout exceeded"),
        PessimisticLockingFailureException("Deadlock found when trying to get lock"),
    )

    @Test
    fun `낙관적·비관적 잠금 충돌은 캐치올이 아니라 409 핸들러로 간다`() {
        conflicts.forEach {
            assertThat(resolver.resolveMethod(it)?.name).describedAs(it.javaClass.simpleName).isEqualTo("handleConcurrencyConflict")
        }
    }

    @Test
    fun `409 와 고정 한국어 메시지를 주고 로그는 WARN 에 경로와 예외 종류만 남긴다`() {
        val logger = LoggerFactory.getLogger(GlobalExceptionHandler::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            conflicts.forEach {
                val res = handler.handleConcurrencyConflict(it, MockHttpServletRequest("PATCH", "/users/me"))
                assertThat(res.statusCode).isEqualTo(HttpStatus.CONFLICT)
                assertThat(res.body?.success).isFalse()
                assertThat(res.body?.message).isEqualTo("다른 요청과 겹쳐 처리하지 못했습니다. 잠시 후 다시 시도해주세요.")
            }
        } finally {
            logger.detachAppender(appender)
        }
        assertThat(appender.list).hasSize(conflicts.size)
        appender.list.forEach { event ->
            assertThat(event.level).isEqualTo(Level.WARN)
            assertThat(event.throwableProxy).isNull()
            assertThat(event.formattedMessage).doesNotContain("star@gmail.com", "prog-1", "Deadlock")
        }
    }
}
