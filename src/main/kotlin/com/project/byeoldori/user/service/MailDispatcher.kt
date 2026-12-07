package com.project.byeoldori.user.service

import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 가입 인증·비밀번호 재설정 메일을 트랜잭션이 커밋된 뒤 별도 스레드에서 보낸다.
 * afterCommit 콜백 안에서 바로 보내면 Spring 이 트랜잭션 정리(커넥션 반납) 전에 콜백을 부르므로
 * SMTP 대기(5초 x 3) 동안 JDBC 커넥션을 계속 쥐었다. 여기서는 콜백이 작업을 넘기기만 하고 바로 돌아간다.
 * 롤백되면 보내지 않는다. 발송 실패는 요청 응답에 영향을 주지 않고 WARN 으로만 남긴다
 * (예외 메시지에는 받는 주소가 섞일 수 있어 종류만 적는다. 사용자는 재발송·재요청으로 다시 받는다).
 */
@Component
class MailDispatcher(private val executor: Executor = defaultExecutor()) {

    private val log = LoggerFactory.getLogger(MailDispatcher::class.java)

    /** 트랜잭션 안이면 커밋된 뒤에 보낸다. 트랜잭션 밖(테스트 등)이면 바로 보낸다. [kind] 는 로그용 메일 종류. */
    fun sendAfterCommit(kind: String, send: () -> Unit) {
        val task = Runnable {
            try {
                send()
            } catch (e: Exception) {
                log.warn("{} 메일 발송 실패: {}", kind, e.javaClass.simpleName)
            }
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            submit(kind, task)
            return
        }
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() = submit(kind, task)
        })
    }

    private fun submit(kind: String, task: Runnable) {
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            log.warn("{} 메일 발송 대기열이 가득 차 보내지 못했습니다", kind)
        }
    }

    @PreDestroy
    fun shutdown() {
        (executor as? ExecutorService)?.let {
            it.shutdown()
            it.awaitTermination(10, TimeUnit.SECONDS)
        }
    }

    companion object {
        // 스레드 2개, 대기 200건. 가입·재설정은 IP·이메일 단위 요청 한도가 있어 넘칠 일은 거의 없다.
        fun defaultExecutor(): ExecutorService {
            val seq = AtomicInteger()
            return ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, ArrayBlockingQueue(200)) { r ->
                Thread(r, "mail-${seq.incrementAndGet()}").apply { isDaemon = true }
            }
        }
    }
}
