package com.project.byeoldori.education.program.service

import com.project.byeoldori.admin.service.SystemConfigService
import com.project.byeoldori.community.post.repository.EducationPostRepository
import com.project.byeoldori.education.program.domain.EducationProgram
import com.project.byeoldori.education.program.domain.ProgramStatus
import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.education.program.dto.UpdateProgramRequest
import com.project.byeoldori.education.program.migration.LegacyEducationMigration
import com.project.byeoldori.star.repository.ContentTargetRepository
import org.springframework.boot.DefaultApplicationArguments
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import com.project.byeoldori.education.program.repository.EducationProgramRepository
import com.project.byeoldori.education.program.repository.QuizAttemptRepository
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.bson.Document
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.MongoMappingContext
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import java.util.Optional

/**
 * 교육 프로그램(Mongo)의 읽고-고쳐-저장이 겹칠 때: @Version 으로 늦은 쪽이 충돌(409)로 끝나고,
 * 지운 문서가 저장으로 되살아나지 않으며, version 이 없는 예전 문서도 고칠 수 있다.
 * 실제 version 비교·upsert 금지는 Spring Data MongoDB 가 하므로 여기서는 매핑과 서비스의 흐름을 확인한다.
 */
class EducationProgramConcurrencyTest {

    private val repo = mock(EducationProgramRepository::class.java)
    private val systemConfig = mock(SystemConfigService::class.java)
    private val mongoTemplate = mock(MongoTemplate::class.java)
    private val quizAttemptRepo = mock(QuizAttemptRepository::class.java)
    private val educationPostRepo = mock(EducationPostRepository::class.java)
    private val service = EducationProgramService(
        repo, systemConfig, mongoTemplate, quizAttemptRepo, educationPostRepo, mock(UserRepository::class.java)
    )

    private val author = User(id = 1, email = "a@test.com", passwordHash = "x", name = "작성자", phone = "010", nickname = "작성자")
    private val admin = User(id = 3, email = "m@test.com", passwordHash = "x", name = "관리자", phone = "010", nickname = "관리자")
        .apply { roles = mutableSetOf("USER", "ADMIN") }

    private fun program(status: ProgramStatus, version: Long?) =
        EducationProgram(id = "prog-1", title = "여름철 별자리", authorId = author.id, status = status, version = version)
            .also { `when`(repo.findById("prog-1")).thenReturn(Optional.of(it)) }

    @Test
    fun `교육 프로그램은 버전 관리 문서다(save·delete 가 version 을 조건으로 건다)`() {
        // 운영처럼 날짜 타입(LocalDateTime)을 단순 타입으로 보는 변환 설정을 붙인다(Boot 가 하는 일)
        val context = MongoMappingContext().apply {
            setSimpleTypeHolder(org.springframework.data.mongodb.core.convert.MongoCustomConversions(emptyList<Any>()).simpleTypeHolder)
        }
        val entity = context.getRequiredPersistentEntity(EducationProgram::class.java)
        assertThat(entity.hasVersionProperty()).isTrue()
        assertThat(entity.requiredVersionProperty.name).isEqualTo("version")
    }

    @Test
    fun `version 이 없는 예전 문서는 고치기 전에 0 으로 채워 insert(_id 중복)가 아니라 조건부 갱신이 되게 한다`() {
        program(ProgramStatus.DRAFT, version = null)
        val saved = ArgumentCaptor.forClass(EducationProgram::class.java)
        `when`(repo.save(saved.capture())).thenAnswer { it.arguments[0] }

        service.update("prog-1", UpdateProgramRequest(title = "새 제목"), author)

        val query = ArgumentCaptor.forClass(Query::class.java)
        val update = ArgumentCaptor.forClass(Update::class.java)
        verify(mongoTemplate).updateFirst(query.capture(), update.capture(), org.mockito.Mockito.eq(EducationProgram::class.java))
        assertThat(query.value.queryObject).isEqualTo(Document("_id", "prog-1").append("version", null))
        assertThat(update.value.updateObject).isEqualTo(Document("\$set", Document("version", 0L)))
        assertThat(saved.value.version).isEqualTo(0L)
        assertThat(saved.value.title).isEqualTo("새 제목")
    }

    @Test
    fun `권한·상태 확인에서 거절되는 요청은 예전 문서에 version 을 채우지 않는다`() {
        val other = User(id = 2, email = "o@test.com", passwordHash = "x", name = "타인", phone = "010", nickname = "타인")
        `when`(systemConfig.moderationRequired()).thenReturn(true)

        program(ProgramStatus.DRAFT, version = null)
        assertThatThrownBy { service.update("prog-1", UpdateProgramRequest(title = "x"), other) }   // 남의 글
        assertThatThrownBy { service.publish("prog-1", admin) }                                    // DRAFT 는 발행 불가
        assertThatThrownBy { service.reject("prog-1", other, null) }                               // 관리자만 반려
        program(ProgramStatus.PUBLISHED, version = null)
        assertThatThrownBy { service.submit("prog-1", author) }                                    // DRAFT 에서만 검수 요청
        assertThatThrownBy { service.update("prog-1", UpdateProgramRequest(title = " "), author) }  // 발행된 글은 수정 불가

        verify(mongoTemplate, never()).updateFirst(any(Query::class.java), any(Update::class.java), org.mockito.Mockito.eq(EducationProgram::class.java))
        verify(repo, never()).save(any(EducationProgram::class.java))
    }

    @Test
    fun `기동 시 URL 치환 이관도 version 이 없는 예전 문서를 채운 뒤 저장한다(insert 로 _id 중복이 나지 않게)`() {
        val legacy = EducationProgram(
            id = "legacy-1", title = "옛 프로그램", authorId = 1, version = null,
            steps = listOf(Document("image", "https://byeoldori.duckdns.org/files/a.png")),
        )
        `when`(repo.findAll()).thenReturn(listOf(legacy))
        val saved = ArgumentCaptor.forClass(EducationProgram::class.java)
        `when`(repo.save(saved.capture())).thenAnswer { it.arguments[0] }
        val systemConfig = mock(SystemConfigService::class.java)
        // URL 치환만 아직 안 한 상태
        `when`(systemConfig.getBool(anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(true)
        `when`(systemConfig.getBool(LegacyEducationMigration.DUCKDNS_KEY, false)).thenReturn(false)
        val migration = LegacyEducationMigration(
            eduRepo = educationPostRepo,
            programRepo = repo,
            targetRepo = mock(ContentTargetRepository::class.java),
            systemConfig = systemConfig,
            jdbc = mock(JdbcTemplate::class.java),
            tx = TransactionTemplate(com.project.byeoldori.user.service.NoopTransactionManager()),
            objectMapper = ObjectMapper(),
            baseDir = "build/tmp",
            publicBaseUrl = "https://api.byeoldori.com/files",
            mongoTemplate = mongoTemplate,
        )

        migration.run(DefaultApplicationArguments())

        verify(mongoTemplate).updateFirst(any(Query::class.java), any(Update::class.java), org.mockito.Mockito.eq(EducationProgram::class.java))
        assertThat(saved.value.version).isEqualTo(0L)
        assertThat(saved.value.steps.single().getString("image")).isEqualTo("https://api.byeoldori.com/files/files/a.png")
        verify(systemConfig).set(LegacyEducationMigration.DUCKDNS_KEY, "true")
    }

    @Test
    fun `version 이 있는 문서는 채우지 않고 읽은 version 그대로 저장한다`() {
        program(ProgramStatus.PREVIEW, version = 4)
        `when`(systemConfig.moderationRequired()).thenReturn(true)
        val saved = ArgumentCaptor.forClass(EducationProgram::class.java)
        `when`(repo.save(saved.capture())).thenAnswer { it.arguments[0] }

        service.publish("prog-1", admin)

        verify(mongoTemplate, never()).updateFirst(any(Query::class.java), any(Update::class.java), org.mockito.Mockito.eq(EducationProgram::class.java))
        assertThat(saved.value.version).isEqualTo(4L)
        assertThat(saved.value.status).isEqualTo(ProgramStatus.PUBLISHED)
    }

    @Test
    fun `발행·반려·수정이 다른 요청과 겹쳐 저장이 충돌하면 그대로 409 로 올린다(조용히 덮지 않음)`() {
        `when`(systemConfig.moderationRequired()).thenReturn(true)
        `when`(repo.save(any(EducationProgram::class.java))).thenThrow(OptimisticLockingFailureException("version mismatch"))

        program(ProgramStatus.PREVIEW, version = 2)
        assertThatThrownBy { service.publish("prog-1", admin) }.isInstanceOf(OptimisticLockingFailureException::class.java)
        program(ProgramStatus.PREVIEW, version = 2)
        assertThatThrownBy { service.reject("prog-1", admin, "사유") }.isInstanceOf(OptimisticLockingFailureException::class.java)
        program(ProgramStatus.DRAFT, version = 2)
        // 그사이 삭제된 문서도 save 가 upsert 하지 않고 충돌로 끝난다(되살아나지 않음)
        assertThatThrownBy { service.update("prog-1", UpdateProgramRequest(title = "x"), author) }
            .isInstanceOf(OptimisticLockingFailureException::class.java)
    }

    @Test
    fun `그사이 고쳐진 프로그램은 지우지 않고, 응시 기록·게시글 연결도 그대로 둔다`() {
        val p = program(ProgramStatus.PUBLISHED, version = 1)
        org.mockito.Mockito.doThrow(OptimisticLockingFailureException("version mismatch")).`when`(repo).delete(p)

        assertThatThrownBy { service.delete("prog-1", author) }.isInstanceOf(OptimisticLockingFailureException::class.java)

        verify(quizAttemptRepo, never()).deleteByProgramId(anyString())
        verify(educationPostRepo, never()).clearProgramId(anyString())
    }
}
