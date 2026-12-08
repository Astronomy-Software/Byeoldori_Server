package com.project.byeoldori.community.common.service

import com.project.byeoldori.calendar.repository.CalendarImageRepository
import com.project.byeoldori.calendar.repository.ObservationEventRepository
import com.project.byeoldori.common.exception.NotFoundException
import com.project.byeoldori.community.common.repository.UploadedFileRepository
import com.project.byeoldori.community.common.util.PhotoLocationReader.PhotoLocation
import com.project.byeoldori.community.post.repository.PostImageRepository
import com.project.byeoldori.education.program.repository.QuizAttemptRepository
import com.project.byeoldori.notification.repository.NotificationRepository
import com.project.byeoldori.observationsites.repository.UserSavedSiteRepository
import com.project.byeoldori.star.repository.ContentTargetRepository
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.UserRepository
import com.project.byeoldori.user.service.AccountDataPurgeService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager
import org.springframework.test.context.ActiveProfiles
import java.io.File
import java.math.BigDecimal
import java.time.LocalDateTime

/**
 * 사진 촬영 위치 보관(uploaded_file.latitude·longitude·taken_at): 저장, 올린 본인만 조회, 파일 기록 삭제·탈퇴 시 함께 사라짐,
 * V14 마이그레이션. 실제 JPA(H2 MySQL 모드). 좌표는 가짜 값이다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class PhotoLocationStorageTest @Autowired constructor(
    private val em: TestEntityManager,
    private val uploadedRepo: UploadedFileRepository,
    private val imgRepo: PostImageRepository,
    private val calendarImageRepo: CalendarImageRepository,
    private val userRepo: UserRepository,
    private val events: ObservationEventRepository,
    private val targetRepo: ContentTargetRepository,
    private val savedSites: UserSavedSiteRepository,
    private val notifications: NotificationRepository,
) {
    private val storage: StorageService = mock(StorageService::class.java)
    private lateinit var service: UploadedFileService

    private val base = "http://localhost:8080/files/2026/12/08"
    private val here = PhotoLocation(BigDecimal("37.566633"), BigDecimal("126.978000"), LocalDateTime.of(2026, 11, 30, 21, 15, 42))

    @BeforeEach
    fun setUp() {
        service = UploadedFileService(uploadedRepo, imgRepo, calendarImageRepo, userRepo, storage, maxFilesPerHour = 100, maxBytesPerDay = 1_000_000)
    }

    private fun user(n: Int) = em.persist(
        User(email = "loc$n@test.com", passwordHash = "x", name = "u$n", phone = "010", nickname = "위치$n")
    )

    private fun reload() { em.flush(); em.clear() }

    @Test
    fun `업로드 기록에 위치·촬영 시각을 소수 6자리로 저장하고 위치가 없으면 null 이다`() {
        val me = user(1)
        service.record("$base/a.jpg", me.id, 10, here)
        service.record("$base/b.jpg", me.id, 10, null)
        service.record("$base/c.jpg", me.id, 10)
        reload()

        val a = uploadedRepo.findByUrl("$base/a.jpg")!!
        assertThat(a.latitude).isEqualByComparingTo("37.566633")
        assertThat(a.longitude).isEqualByComparingTo("126.978000")
        assertThat(a.takenAt).isEqualTo(here.takenAt)
        for (u in listOf("b", "c")) {
            val r = uploadedRepo.findByUrl("$base/$u.jpg")!!
            assertThat(listOf(r.latitude, r.longitude, r.takenAt)).describedAs(u).containsOnlyNulls()
        }
    }

    @Test
    fun `위치는 올린 본인만 조회한다 - 남의 파일·없는 파일은 404`() {
        val me = user(2)
        val other = user(3)
        service.record("$base/mine.jpg", me.id, 10, here)
        service.record("$base/theirs.jpg", other.id, 10, here)
        service.record("$base/nogps.jpg", me.id, 10, null)
        reload()

        val mine = service.photoLocationOf("$base/mine.jpg", me.id)
        assertThat(mine.latitude).isEqualByComparingTo("37.566633")
        assertThat(mine.longitude).isEqualByComparingTo("126.978000")
        assertThat(mine.takenAt).isEqualTo(here.takenAt)
        assertThat(service.photoLocationOf("$base/nogps.jpg", me.id).latitude).isNull()

        assertThatThrownBy { service.photoLocationOf("$base/theirs.jpg", me.id) }.isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { service.photoLocationOf("$base/none.jpg", me.id) }.isInstanceOf(NotFoundException::class.java)

        val list = service.myPhotoLocations(me.id, 0, 100)
        assertThat(list.content.map { it.url }).containsExactly("$base/mine.jpg")
        assertThat(list.size).isEqualTo(50) // 최대 50
        assertThat(service.myPhotoLocations(other.id, 0, 20).content.map { it.url }).containsExactly("$base/theirs.jpg")
    }

    @Test
    fun `사진(파일 기록)을 지우면 위치도 함께 사라진다`() {
        val me = user(4)
        service.record("$base/del.jpg", me.id, 10, here)
        reload()

        service.deleteOwnedUnreferencedAfterCommit(listOf("$base/del.jpg"), me.id)
        reload()

        assertThat(uploadedRepo.findByUrl("$base/del.jpg")).isNull()
        assertThatThrownBy { service.photoLocationOf("$base/del.jpg", me.id) }.isInstanceOf(NotFoundException::class.java)
    }

    @Test
    fun `탈퇴하면 본인이 올린 파일의 위치·촬영 시각만 비우고 업로더 기록과 남의 위치는 남긴다`() {
        val me = user(5)
        val other = user(6)
        service.record("$base/me1.jpg", me.id, 10, here)
        service.record("$base/me2.jpg", me.id, 10, here)
        service.record("$base/other.jpg", other.id, 10, here)
        reload()

        AccountDataPurgeService(
            events, calendarImageRepo, targetRepo, service, savedSites, notifications, mock(QuizAttemptRepository::class.java),
        ).purgePrivateData(me.id)
        reload()

        for (u in listOf("me1", "me2")) {
            val r = uploadedRepo.findByUrl("$base/$u.jpg")
            assertThat(r).describedAs(u).isNotNull()
            assertThat(listOf(r!!.latitude, r.longitude, r.takenAt)).describedAs(u).containsOnlyNulls()
        }
        assertThat(uploadedRepo.findByUrl("$base/other.jpg")!!.latitude).isEqualByComparingTo("37.566633")
        assertThat(service.myPhotoLocations(me.id, 0, 20).content).isEmpty()
    }

    @Test
    fun `탈퇴한 사용자의 업로드는 업로더 기록만 남기고 위치는 넣지 않는다(시차는 촬영 시각이 있을 때만)`() {
        val gone = user(8).apply { deletedAt = LocalDateTime.now() }
        val me = user(9)
        reload()

        service.record("$base/late.jpg", gone.id, 10, here)
        service.record("$base/offset.jpg", me.id, 10, here.copy(takenAtOffset = "+09:00"))
        service.record("$base/offset-no-time.jpg", me.id, 10, here.copy(takenAt = null, takenAtOffset = "+09:00"))
        reload()

        val late = uploadedRepo.findByUrl("$base/late.jpg")!!
        assertThat(late.uploaderId).isEqualTo(gone.id)
        assertThat(listOf(late.latitude, late.longitude, late.takenAt, late.takenAtOffset)).containsOnlyNulls()
        assertThat(service.photoLocationOf("$base/offset.jpg", me.id).takenAtOffset).isEqualTo("+09:00")
        assertThat(uploadedRepo.findByUrl("$base/offset-no-time.jpg")!!.takenAtOffset).isNull()
    }

    @Test
    fun `V14 는 기존 행의 위치를 NULL 로 두고 컬럼을 추가한다`() {
        val sql = File("src/main/resources/db/migration/V14__uploaded_file_photo_location.sql").readLines()
            .filterNot { it.trimStart().startsWith("--") }
            .joinToString("\n").split(";").map { it.trim() }.filter { it.isNotEmpty() }
        assertThat(sql).hasSize(4)

        val me = user(7)
        service.record("$base/old.jpg", me.id, 10)
        reload()
        // 운영처럼 컬럼이 없던 상태를 만든 뒤 V14 를 돌린다(테스트 스키마는 엔티티에서 와서 이미 있다)
        listOf("latitude", "longitude", "taken_at", "taken_at_offset").forEach {
            em.entityManager.createNativeQuery("ALTER TABLE uploaded_file DROP COLUMN $it").executeUpdate()
        }
        sql.forEach { em.entityManager.createNativeQuery(it).executeUpdate() }

        val r = uploadedRepo.findByUrl("$base/old.jpg")!!
        assertThat(listOf(r.latitude, r.longitude, r.takenAt)).containsOnlyNulls()
        service.record("$base/new.jpg", me.id, 10, here)
        reload()
        assertThat(uploadedRepo.findByUrl("$base/new.jpg")!!.longitude).isEqualByComparingTo("126.978000")
    }
}
