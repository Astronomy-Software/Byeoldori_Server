package com.project.byeoldori.notification.repository

import com.project.byeoldori.notification.entity.Notification
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface NotificationRepository : JpaRepository<Notification, Long> {

    fun findByUserIdOrderByCreatedAtDesc(userId: Long, pageable: Pageable): Page<Notification>

    fun countByUserIdAndIsReadFalse(userId: Long): Long

    fun existsByIdAndUserId(id: Long, userId: Long): Boolean

    @Modifying
    @Query("UPDATE Notification n SET n.isRead = true WHERE n.id = :id AND n.user.id = :userId")
    fun markAsRead(id: Long, userId: Long): Int

    @Modifying
    @Query("UPDATE Notification n SET n.isRead = true WHERE n.user.id = :userId AND n.isRead = false")
    fun markAllAsRead(userId: Long): Int

    // 회원 탈퇴 시 받은 알림을 지운다
    @Modifying(flushAutomatically = true)
    @Query("DELETE FROM Notification n WHERE n.user.id = :userId")
    fun deleteAllByUserId(@Param("userId") userId: Long): Int
}
