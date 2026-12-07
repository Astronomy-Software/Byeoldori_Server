package com.project.byeoldori.user.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * MailDispatcher 의 발송 스레드·대기열 처리.
 * (커밋 뒤 발송·롤백 시 미발송·발송 실패 WARN 은 PasswordResetConcurrencyTest 가 본다)
 * - 커밋 콜백은 작업을 넘기기만 하고 SMTP 를 기다리지 않는다.
 * - 대기열이 가득 차면 요청을 실패시키지 않고 WARN 한 줄만 남긴다.
 * - 기본 실행기는 데몬 스레드 2개·대기 200건이고, 종료할 때 남은 발송을 마저 끝낸다.
 */
class MailDispatcherTest {

    private val logger = LoggerFactory.getLogger(MailDispatcher::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun attach() { appender.start(); logger.addAppender(appender) }

    @AfterEach
    fun detach() {
        logger.detachAppender(appender)
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization()
    }

    @Test
    fun `트랜잭션 밖이면 바로 실행기에 넘긴다`() {
        val submitted = mutableListOf<Runnable>()
        var sent = 0
        MailDispatcher { submitted += it }.sendAfterCommit("가입 인증") { sent++ }

        assertThat(submitted).hasSize(1)
        assertThat(sent).isZero() // 보내는 건 실행기 스레드에서
        submitted.single().run()
        assertThat(sent).isEqualTo(1)
    }

    @Test
    fun `커밋 콜백은 메일 발송(SMTP 대기)을 기다리지 않고 바로 돌아간다`() {
        val dispatcher = MailDispatcher(MailDispatcher.defaultExecutor())
        val smtp = CountDownLatch(1)
        val sentOn = Collections.synchronizedList(mutableListOf<String>())
        val done = CountDownLatch(1)
        try {
            TransactionSynchronizationManager.initSynchronization()
            dispatcher.sendAfterCommit("비밀번호 재설정") {
                smtp.await(5, TimeUnit.SECONDS)
                sentOn += Thread.currentThread().name
                done.countDown()
            }
            val syncs = TransactionSynchronizationManager.getSynchronizations()
            assertThat(syncs).hasSize(1)

            val started = System.nanoTime()
            syncs.forEach(TransactionSynchronization::afterCommit)
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1_000)
            assertThat(sentOn).isEmpty()

            smtp.countDown()
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue()
            assertThat(sentOn.single()).startsWith("mail-").isNotEqualTo(Thread.currentThread().name)
        } finally {
            dispatcher.shutdown()
        }
    }

    @Test
    fun `대기열이 가득 차 거절되면 예외 없이 WARN 만 남긴다(트랜잭션 밖·커밋 뒤 모두)`() {
        val dispatcher = MailDispatcher { throw RejectedExecutionException("full") }

        dispatcher.sendAfterCommit("가입 인증") { error("보내면 안 됨") }

        TransactionSynchronizationManager.initSynchronization()
        dispatcher.sendAfterCommit("비밀번호 재설정") { error("보내면 안 됨") }
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit)

        assertThat(appender.list.map { it.level to it.formattedMessage }).containsExactly(
            Level.WARN to "가입 인증 메일 발송 대기열이 가득 차 보내지 못했습니다",
            Level.WARN to "비밀번호 재설정 메일 발송 대기열이 가득 차 보내지 못했습니다",
        )
    }

    @Test
    fun `기본 실행기는 데몬 스레드 2개와 대기 200건, 넘치면 거절한다`() {
        val executor = MailDispatcher.defaultExecutor() as ThreadPoolExecutor
        val release = CountDownLatch(1)
        val running = CountDownLatch(2)
        val daemon = Collections.synchronizedList(mutableListOf<Boolean>())
        try {
            assertThat(executor.corePoolSize).isEqualTo(2)
            assertThat(executor.maximumPoolSize).isEqualTo(2)
            repeat(2) {
                executor.execute { daemon += Thread.currentThread().isDaemon; running.countDown(); release.await(5, TimeUnit.SECONDS) }
            }
            assertThat(running.await(5, TimeUnit.SECONDS)).isTrue()
            assertThat(daemon).containsExactly(true, true)
            repeat(200) { executor.execute { } }
            assertThat(executor.queue).hasSize(200)

            // 디스패처를 거치면 넘친 1건은 WARN 으로 끝난다
            val dispatcher = MailDispatcher(executor)
            dispatcher.sendAfterCommit("가입 인증") { }
            assertThat(appender.list.single().formattedMessage).contains("대기열이 가득 차")
        } finally {
            release.countDown()
            executor.shutdown()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `종료할 때 이미 넘긴 발송은 마저 보내고, 실행기가 ExecutorService 가 아니면 아무것도 하지 않는다`() {
        val executor = MailDispatcher.defaultExecutor()
        val dispatcher = MailDispatcher(executor)
        val sent = AtomicInteger()
        repeat(5) { dispatcher.sendAfterCommit("가입 인증") { Thread.sleep(20); sent.incrementAndGet() } }

        dispatcher.shutdown()

        assertThat(executor.isTerminated).isTrue()
        assertThat(sent.get()).isEqualTo(5)

        MailDispatcher(Executor { it.run() }).shutdown() // 예외 없음
    }
}
