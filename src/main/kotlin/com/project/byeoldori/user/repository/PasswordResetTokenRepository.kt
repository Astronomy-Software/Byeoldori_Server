package com.project.byeoldori.user.repository

import com.project.byeoldori.user.entity.PasswordResetToken
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.LocalDateTime
import java.util.Optional

interface PasswordResetTokenRepository : JpaRepository<PasswordResetToken, String> {
    fun findByIdAndUsedAtIsNull(id: String): Optional<PasswordResetToken>
    fun deleteAllByUserId(userId: Long)

    /**
     * 아직 쓰지 않았고 만료되지 않은 토큰을 사용 처리한다. 1 이면 이 요청이 토큰을 차지한 것이다.
     * 같은 토큰으로 요청이 동시에 오면 둘째 UPDATE 는 첫째가 커밋할 때까지 기다렸다가 usedAt 이 채워진 것을 보고 0 이 된다.
     */
    @Modifying
    @Query("update PasswordResetToken t set t.usedAt = :now where t.id = :id and t.usedAt is null and t.expiresAt > :now")
    fun consume(@Param("id") id: String, @Param("now") now: LocalDateTime): Int
}
