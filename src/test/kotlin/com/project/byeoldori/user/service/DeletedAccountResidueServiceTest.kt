package com.project.byeoldori.user.service

import com.project.byeoldori.calendar.repository.CalendarImageRepository
import com.project.byeoldori.community.common.domain.UploadedFile
import com.project.byeoldori.community.common.repository.UploadedFileRepository
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.community.post.repository.PostImageRepository
import com.project.byeoldori.education.program.repository.QuizAttemptRepository
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.mockito.ArgumentMatchers.anyCollection
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager
import org.springframework.test.context.ActiveProfiles
import java.time.LocalDateTime

/**
 * 탈퇴 뒤 남은 데이터 세기: 대상은 탈퇴한 계정(deletedAt 있음)의 것만, 파일은 그 계정이 올린 것(업로드 기록) 중 참조 없는 것만.
 * 아무것도 지우지 않는다. 대상 조건은 실제 JPA 쿼리(H2)로 고정하고, MongoDB 퀴즈 기록은 mock 으로 넘긴 id 를 본다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class DeletedAccountResidueServiceTest @Autowired constructor(
    private val em: TestEntityManager,
    private val users: UserRepository,
    private val uploaded: UploadedFileRepository,
    private val postImages: PostImageRepository,
    private val calendarImages: CalendarImageRepository,
) {
    private val quiz = mock(QuizAttemptRepository::class.java)
    private val storage = mock(StorageService::class.java)
    private val fileService = UploadedFileService(uploaded, postImages, calendarImages, users, storage, 120, 1_000_000_000)
    private val service = DeletedAccountResidueService(users, quiz, uploaded, fileService)

    private fun user(n: Int, deleted: Boolean, profile: String? = null) = em.persist(
        User(email = "r$n@test.com", passwordHash = "x", name = "u$n", phone = "010", nickname = "잔여$n").apply {
            if (deleted) deletedAt = LocalDateTime.now()
            profileImageUrl = profile
        }
    )

    private fun file(owner: User, name: String) =
        uploaded.save(UploadedFile(url = "http://localhost:8080/files/2026/12/02/$name.png", uploaderId = owner.id, sizeBytes = 1))

    @Test
    fun `탈퇴한 계정의 것만 센다 — 참조 없는 파일과 아직 참조 중인 파일을 나누고, 아무것도 지우지 않는다`() {
        val active = user(1, deleted = false)
        val gone = user(2, deleted = true)
        val gone2 = user(3, deleted = true)
        file(active, "active-own")                       // 활동 중인 계정 파일 → 대상 아님
        file(gone, "gone-orphan")                        // 탈퇴 계정, 참조 없음 → 대상
        val stillUsed = file(gone2, "gone-still-used")   // 탈퇴 계정이 올렸지만 다른 사용자가 프로필로 쓰는 중 → 참조 중
        user(4, deleted = false, profile = stillUsed.url)
        em.flush()
        val askedIds = mutableListOf<Long>()
        `when`(quiz.countByUserIdIn(anyCollection())).thenAnswer { askedIds += it.getArgument<Collection<Long>>(0); 5L }

        val r = service.scan()

        assertThat(r.deletedAccounts).isEqualTo(2)
        assertThat(r.unreferencedFiles).isEqualTo(1)
        assertThat(r.referencedFiles).isEqualTo(1)
        assertThat(r.quizAttempts).isEqualTo(5L)
        // 퀴즈 기록은 탈퇴 계정 id 로만 센다
        assertThat(askedIds).containsExactlyInAnyOrder(gone.id, gone2.id)
        // 지우지 않는다
        verify(quiz, never()).deleteByUserId(org.mockito.ArgumentMatchers.anyLong())
        verifyNoInteractions(storage)
        assertThat(uploaded.count()).isEqualTo(3)
    }

    @Test
    fun `탈퇴한 계정이 없으면 다른 저장소를 부르지 않는다`() {
        user(1, deleted = false)
        em.flush()

        assertThat(service.scan()).isEqualTo(DeletedAccountResidueService.Report(0, 0, 0, 0))
        verifyNoInteractions(quiz)
    }
}
