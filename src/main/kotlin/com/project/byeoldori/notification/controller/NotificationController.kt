package com.project.byeoldori.notification.controller

import com.project.byeoldori.common.exception.ErrorCode
import com.project.byeoldori.common.exception.NotFoundException
import com.project.byeoldori.common.web.ApiResponse
import com.project.byeoldori.community.common.dto.PageResponse
import com.project.byeoldori.community.common.dto.toPageResponse
import com.project.byeoldori.notification.dto.NotificationResponse
import com.project.byeoldori.notification.dto.toResponse
import com.project.byeoldori.notification.repository.NotificationRepository
import com.project.byeoldori.user.entity.User
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.http.ResponseEntity
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/notifications")
class NotificationController(
    private val notificationRepository: NotificationRepository
) {

    @GetMapping
    fun list(
        @RequestAttribute("currentUser") user: User,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int
    ): PageResponse<NotificationResponse> {
        // require·PageRequest.of 의 IllegalArgumentException 은 500 이 되므로 범위를 보정한다(size 상한 포함).
        val pageable = PageRequest.of(page.coerceAtLeast(0), size.coerceIn(1, 50), Sort.by(Sort.Direction.DESC, "createdAt"))
        val result = notificationRepository.findByUserIdOrderByCreatedAtDesc(user.id, pageable)
        return result.map { it.toResponse() }.toPageResponse()
    }

    @GetMapping("/unread-count")
    fun unreadCount(@RequestAttribute("currentUser") user: User): ResponseEntity<ApiResponse<Long>> {
        val count = notificationRepository.countByUserIdAndIsReadFalse(user.id)
        return ResponseEntity.ok(ApiResponse.ok(count))
    }

    @Transactional
    @PatchMapping("/{id}/read")
    fun markAsRead(
        @RequestAttribute("currentUser") user: User,
        @PathVariable id: Long
    ): ResponseEntity<ApiResponse<Unit>> {
        // 없는 알림과 남의 알림은 같은 404 로 답한다(이미 읽은 내 알림은 그대로 200)
        if (!notificationRepository.existsByIdAndUserId(id, user.id)) throw NotFoundException(ErrorCode.NOTIFICATION_NOT_FOUND)
        notificationRepository.markAsRead(id, user.id)
        return ResponseEntity.ok(ApiResponse.ok(Unit))
    }

    @Transactional
    @PatchMapping("/read-all")
    fun markAllAsRead(@RequestAttribute("currentUser") user: User): ResponseEntity<ApiResponse<Unit>> {
        notificationRepository.markAllAsRead(user.id)
        return ResponseEntity.ok(ApiResponse.ok(Unit))
    }
}
