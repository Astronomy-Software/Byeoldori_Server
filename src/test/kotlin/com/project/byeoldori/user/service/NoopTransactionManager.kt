package com.project.byeoldori.user.service

import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus

/**
 * 테스트용 트랜잭션 관리자. 실제 DB 없이 TransactionTemplate 블록을 실행하고,
 * 지금 트랜잭션 안인지(active)와 시작·커밋·롤백 횟수를 기록한다.
 */
class NoopTransactionManager : PlatformTransactionManager {
    @Volatile var active = false
        private set
    var begun = 0
        private set
    var committed = 0
        private set
    var rolledBack = 0
        private set

    override fun getTransaction(definition: TransactionDefinition?): TransactionStatus {
        begun++
        active = true
        return SimpleTransactionStatus()
    }

    override fun commit(status: TransactionStatus) {
        committed++
        active = false
    }

    override fun rollback(status: TransactionStatus) {
        rolledBack++
        active = false
    }
}
