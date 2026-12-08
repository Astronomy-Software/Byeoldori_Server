package com.project.byeoldori.notification

import com.project.byeoldori.notification.controller.NotificationController
import com.project.byeoldori.notification.entity.Notification
import com.project.byeoldori.notification.entity.NotificationType
import com.project.byeoldori.notification.repository.NotificationRepository
import com.project.byeoldori.notification.service.DbNotificationService
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import com.project.byeoldori.common.exception.NotFoundException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager
import org.springframework.http.HttpStatus
import org.springframework.test.context.ActiveProfiles

/**
 * 알림 소유권(IDOR). 실제 JPA(H2 MySQL 모드)로 컨트롤러·저장소 쿼리를 확인한다.
 * - 남의 알림 id 로 읽음 처리해도 바뀌지 않는다(쿼리가 user_id 로 한정). 없는 알림과 같은 404 라 남의 알림이 있는지 드러나지 않는다.
 * - 모두 읽음·안 읽은 수·목록·탈퇴 시 삭제는 내 알림만.
 * - 알림 서비스는 받는 사람이 없으면 저장하지 않고, 종류·제목·본문을 정해진 형식으로 남긴다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class NotificationOwnershipTest @Autowired constructor(
    private val em: TestEntityManager,
    private val repo: NotificationRepository,
    private val users: UserRepository,
) {
    private val controller = NotificationController(repo)
    private val service by lazy { DbNotificationService(repo, users) }

    private fun user(n: Int) = em.persist(User(email = "noti$n@test.com", passwordHash = "x", name = "u$n", phone = "010", nickname = "알림$n"))

    private fun notification(owner: User, title: String, read: Boolean = false) =
        em.persist(Notification(user = owner, type = NotificationType.SYSTEM, title = title, body = "본문", isRead = read))

    private fun reload(n: Notification): Notification {
        em.flush(); em.clear()
        return repo.findById(n.id).orElseThrow()
    }

    @Test
    fun `남의 알림 id 로 읽음 처리해도 그 알림은 바뀌지 않고 응답으로 존재 여부가 드러나지 않는다`() {
        val me = user(1)
        val other = user(2)
        val theirs = notification(other, "남의 알림")
        val mine = notification(me, "내 알림")
        em.flush()

        val forOthers = assertThrows<NotFoundException> { controller.markAsRead(me, theirs.id) }
        val missing = assertThrows<NotFoundException> { controller.markAsRead(me, 999_999L) }

        assertThat(forOthers.errorCode).isEqualTo(missing.errorCode)
        assertThat(forOthers.message).isEqualTo(missing.message)
        assertThat(reload(theirs).isRead).isFalse()
        assertThat(repo.markAsRead(theirs.id, me.id)).isZero()

        assertThat(controller.markAsRead(me, mine.id).statusCode).isEqualTo(HttpStatus.OK)
        assertThat(reload(mine).isRead).isTrue()
        assertThat(controller.markAsRead(me, mine.id).statusCode).isEqualTo(HttpStatus.OK) // 이미 읽은 내 알림도 200
    }

    @Test
    fun `모두 읽음·안 읽은 수·목록은 내 알림만 다룬다`() {
        val me = user(3)
        val other = user(4)
        repeat(3) { notification(me, "내 $it") }
        notification(me, "이미 읽음", read = true)
        val theirs = (1..2).map { notification(other, "남 $it") }
        em.flush()

        assertThat(controller.unreadCount(me).body!!.data).isEqualTo(3)
        val page = controller.list(me, 0, 20)
        assertThat(page.content.map { it.title }).hasSize(4).noneMatch { it.startsWith("남") }

        controller.markAllAsRead(me)
        em.flush(); em.clear()

        assertThat(controller.unreadCount(me).body!!.data).isZero()
        assertThat(repo.countByUserIdAndIsReadFalse(other.id)).isEqualTo(2)
        theirs.forEach { assertThat(repo.findById(it.id).orElseThrow().isRead).isFalse() }
    }

    @Test
    fun `탈퇴 정리는 그 사용자의 알림만 지운다`() {
        val gone = user(5)
        val stay = user(6)
        repeat(2) { notification(gone, "지울 $it") }
        val kept = notification(stay, "남길")
        em.flush()

        assertThat(repo.deleteAllByUserId(gone.id)).isEqualTo(2)
        em.clear()
        assertThat(repo.findAll().map { it.id }).containsExactly(kept.id)
    }

    @Test
    fun `알림 서비스는 종류·제목·본문을 정해진 형식으로 저장하고, 없는 사용자 앞으로는 저장하지 않는다`() {
        val author = user(7)
        em.flush()

        service.notifyNewComment(author.id, "별지기", "멋진 사진이네요")
        service.notifyCommentLiked(author.id, "달토끼")
        service.sendToUser(author.id, "점검 안내", "오늘 밤 점검합니다")
        service.notifyNewComment(987_654L, "별지기", "없는 사람")
        em.flush(); em.clear()

        val saved = repo.findAll().sortedBy { it.id }
        assertThat(saved.map { Triple(it.type, it.title, it.body) }).containsExactly(
            Triple(NotificationType.NEW_COMMENT, "새 댓글", "별지기 님이 댓글을 남겼습니다: 멋진 사진이네요"),
            Triple(NotificationType.COMMENT_LIKED, "댓글 좋아요", "달토끼 님이 내 댓글을 좋아합니다."),
            Triple(NotificationType.SYSTEM, "점검 안내", "오늘 밤 점검합니다"),
        )
        assertThat(saved).allSatisfy {
            assertThat(it.user.id).isEqualTo(author.id)
            assertThat(it.isRead).isFalse()
        }
    }
}
