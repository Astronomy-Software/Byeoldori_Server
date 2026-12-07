package com.project.byeoldori.user.service

import com.project.byeoldori.common.exception.ErrorCode
import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.common.exception.NotFoundException
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.security.CurrentUserResolver
import com.project.byeoldori.security.JwtUtil
import com.project.byeoldori.user.dto.PasswordResetConfirmDto
import com.project.byeoldori.user.dto.PasswordResetRequestDto
import com.project.byeoldori.user.entity.EmailVerificationToken
import com.project.byeoldori.user.entity.PasswordResetToken
import com.project.byeoldori.user.entity.RefreshToken
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.EmailVerificationTokenRepository
import com.project.byeoldori.user.repository.PasswordResetTokenRepository
import com.project.byeoldori.user.repository.RefreshTokenRepository
import com.project.byeoldori.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.reactive.function.client.WebClient
import java.time.LocalDateTime

/**
 * 비밀번호 재설정(요청·확인)과 이메일 인증 토큰. 토큰 저장소는 실제 JPA(H2 MySQL 모드)를 써서
 * "한 번만 쓸 수 있다"(usedAt) 와 "새 요청이 옛 링크를 무효화한다"를 실제 쿼리로 확인한다.
 * - 잘못된 토큰·만료 토큰·이미 쓴 토큰은 400 이고 비밀번호를 바꾸지 않는다.
 * - 성공하면 비밀번호를 바꾸고 모든 refresh 세션을 지우며 사용자 캐시를 비운다.
 * - 재설정 요청은 없는 이메일과 이름·전화번호 불일치를 같은 404(같은 메시지)로 답하고 메일을 보내지 않는다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class UserServicePasswordResetTest @Autowired constructor(
    private val em: TestEntityManager,
    private val userRepository: UserRepository,
    private val emailTokenRepo: EmailVerificationTokenRepository,
    private val refreshTokenRepo: RefreshTokenRepository,
    private val passwordResetTokenRepo: PasswordResetTokenRepository,
) {
    private val emailService = mock(EmailService::class.java)
    private val mailTasks = ArrayDeque<Runnable>()
    private val cachedUserLookupService = mock(CachedUserLookupService::class.java)
    private val passwordEncoder = mock(PasswordEncoder::class.java).also {
        `when`(it.encode(anyString())).thenAnswer { inv -> "enc:" + inv.getArgument<String>(0) }
    }

    private val service by lazy {
        UserService(
            publicBaseUrl = "http://localhost:8080/files",
            googleClientId = "g", googleClientSecret = "g",
            kakaoClientId = "k", kakaoClientSecret = "k",
            naverClientId = "n", naverClientSecret = "n",
            currentUserResolver = mock(CurrentUserResolver::class.java),
            storage = mock(StorageService::class.java),
            userRepository = userRepository,
            emailTokenRepo = emailTokenRepo,
            refreshTokenRepo = refreshTokenRepo,
            passwordEncoder = passwordEncoder,
            jwt = JwtUtil("test-secret-key-for-unit-tests-1234567890", 3_600_000, 1_209_600_000),
            emailService = emailService,
            cachedUserLookupService = cachedUserLookupService,
            passwordResetTokenRepo = passwordResetTokenRepo,
            accountDataPurgeService = mock(AccountDataPurgeService::class.java),
            oauthWebClient = mock(WebClient::class.java),
            transactionManager = NoopTransactionManager(),
            // 메일은 커밋 뒤 메일 스레드로 넘어간다 → 넘겨진 작업을 모아 두고 테스트가 직접 실행한다
            mailDispatcher = MailDispatcher { mailTasks += it },
        )
    }

    private lateinit var me: User

    @BeforeEach
    fun setUp() {
        me = em.persist(
            User(email = "reset@test.com", passwordHash = "enc:Oldpass1!", name = "홍길동", phone = "010-1234-5678", nickname = "재설정")
                .apply { emailVerified = true }
        )
        em.flush()
    }

    private val newPw = "Newpass1!"
    private fun confirm(token: String, pw: String = newPw, again: String = pw) =
        service.confirmPasswordReset(PasswordResetConfirmDto(token, pw, again))

    private fun reload(): User { em.flush(); em.clear(); return userRepository.findById(me.id).get() }

    private fun session(hash: String) =
        em.persist(RefreshToken(user = me, tokenHash = hash, expiresAt = LocalDateTime.now().plusDays(14)))

    // ── 재설정 확인 ──

    @Test
    fun `유효한 토큰이면 비밀번호를 바꾸고 토큰을 사용 처리하며 모든 refresh 세션을 지운다`() {
        val token = passwordResetTokenRepo.save(PasswordResetToken(user = me))
        session("a".repeat(64)); session("b".repeat(64))
        em.flush()

        confirm(token.id)

        assertThat(reload().passwordHash).isEqualTo("enc:$newPw")
        assertThat(passwordResetTokenRepo.findById(token.id).get().usedAt).isNotNull()
        assertThat(refreshTokenRepo.findIdsByUserIdNewestFirst(me.id)).isEmpty()
        verify(cachedUserLookupService).evictByEmail("reset@test.com")
    }

    @Test
    fun `같은 링크는 한 번만 쓸 수 있다 - 두 번째는 400 이고 비밀번호가 다시 바뀌지 않는다`() {
        val token = passwordResetTokenRepo.save(PasswordResetToken(user = me))
        confirm(token.id)
        em.flush(); em.clear()

        assertThatThrownBy { confirm(token.id, "Another1!") }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessage(ErrorCode.INVALID_TOKEN.message)
        assertThat(reload().passwordHash).isEqualTo("enc:$newPw")
    }

    @Test
    fun `없는 토큰은 400 이고 아무것도 바꾸지 않는다`() {
        session("c".repeat(64))
        em.flush()

        assertThatThrownBy { confirm("no-such-token") }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessage(ErrorCode.INVALID_TOKEN.message)
        assertThat(reload().passwordHash).isEqualTo("enc:Oldpass1!")
        assertThat(refreshTokenRepo.findIdsByUserIdNewestFirst(me.id)).hasSize(1)
        verifyNoInteractions(cachedUserLookupService)
    }

    @Test
    fun `만료된 토큰은 400 이고 사용 처리하지 않으며 비밀번호도 그대로다`() {
        val token = passwordResetTokenRepo.save(PasswordResetToken(user = me, expiresAt = LocalDateTime.now().minusSeconds(1)))
        em.flush(); em.clear()

        assertThatThrownBy { confirm(token.id) }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessageContaining("만료")
        assertThat(reload().passwordHash).isEqualTo("enc:Oldpass1!")
        assertThat(passwordResetTokenRepo.findById(token.id).get().usedAt).isNull()
    }

    @Test
    fun `새 비밀번호가 확인과 다르거나 규칙에 맞지 않으면 토큰을 쓰지 않고 400`() {
        val token = passwordResetTokenRepo.save(PasswordResetToken(user = me))
        em.flush()

        assertThatThrownBy { confirm(token.id, newPw, "Different1!") }.isInstanceOf(InvalidInputException::class.java)
        assertThatThrownBy { confirm(token.id, "short") }.isInstanceOf(InvalidInputException::class.java)

        assertThat(passwordResetTokenRepo.findById(token.id).get().usedAt).isNull()
        confirm(token.id)   // 토큰은 여전히 쓸 수 있다
        assertThat(reload().passwordHash).isEqualTo("enc:$newPw")
    }

    // ── 재설정 요청 ──

    @Test
    fun `재설정 요청 - 정보가 맞으면 새 토큰으로 메일을 보내고, 이전 링크는 더 이상 쓸 수 없다`() {
        val old = passwordResetTokenRepo.save(PasswordResetToken(user = me))
        em.flush()

        // 전화번호 표기(하이픈 유무)·이름 대소문자·앞뒤 공백은 달라도 같은 사람으로 본다
        val before = TransactionSynchronizationManager.getSynchronizations().toSet()
        service.resetPasswordByIdentity(PasswordResetRequestDto("reset@test.com", " 홍길동 ", "01012345678"))
        em.flush(); em.clear()

        // 메일은 커밋된 뒤 메일 스레드에서 나간다: 커밋 전에는 보내지 않고, 커밋 콜백은 작업을 넘기기만 한다
        verify(emailService, never()).sendPasswordResetLink(anyString(), anyString(), anyString())
        (TransactionSynchronizationManager.getSynchronizations() - before).forEach { it.afterCommit() }
        verify(emailService, never()).sendPasswordResetLink(anyString(), anyString(), anyString())
        assertThat(mailTasks).hasSize(1)
        mailTasks.removeFirst().run()

        val captor = org.mockito.ArgumentCaptor.forClass(String::class.java)
        verify(emailService).sendPasswordResetLink(
            org.mockito.ArgumentMatchers.eq("reset@test.com") ?: "", org.mockito.ArgumentMatchers.eq("홍길동") ?: "", captor.capture() ?: ""
        )
        val issued = captor.value
        assertThat(issued).isNotEqualTo(old.id)
        assertThat(passwordResetTokenRepo.findById(old.id)).isEmpty

        assertThatThrownBy { confirm(old.id) }.isInstanceOf(InvalidInputException::class.java)
        confirm(issued)
        assertThat(reload().passwordHash).isEqualTo("enc:$newPw")
    }

    @Test
    fun `재설정 요청 - 없는 이메일과 이름·전화번호 불일치는 같은 404·같은 메시지이고 메일을 보내지 않는다`() {
        val unknown = runCatching { service.resetPasswordByIdentity(PasswordResetRequestDto("nobody@test.com", "홍길동", "01012345678")) }
            .exceptionOrNull()
        val wrongName = runCatching { service.resetPasswordByIdentity(PasswordResetRequestDto("reset@test.com", "김철수", "01012345678")) }
            .exceptionOrNull()
        val wrongPhone = runCatching { service.resetPasswordByIdentity(PasswordResetRequestDto("reset@test.com", "홍길동", "01099999999")) }
            .exceptionOrNull()

        listOf(unknown, wrongName, wrongPhone).forEach {
            assertThat(it).isInstanceOf(NotFoundException::class.java).hasMessage(ErrorCode.ACCOUNT_INFO_MISMATCH.message)
        }
        verify(emailService, never()).sendPasswordResetLink(anyString(), anyString(), anyString())
        assertThat(mailTasks).isEmpty()
        em.flush()
        assertThat(passwordResetTokenRepo.count()).isZero()
    }

    // ── 이메일 인증 ──

    @Test
    fun `이메일 인증 - 유효한 토큰은 한 번만 쓰이고, 두 번째는 400`() {
        val pending = em.persist(User(email = "verify@test.com", passwordHash = "x", name = "인증", phone = "010", nickname = "인증대기"))
        val token = emailTokenRepo.save(EmailVerificationToken(user = pending))
        em.flush(); em.clear()

        service.verifyEmail(token.id)
        em.flush(); em.clear()
        assertThat(userRepository.findById(pending.id).get().emailVerified).isTrue()
        assertThat(emailTokenRepo.findById(token.id).get().usedAt).isNotNull()

        assertThatThrownBy { service.verifyEmail(token.id) }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessage(ErrorCode.INVALID_TOKEN.message)
    }

    @Test
    fun `이메일 인증 - 없는 토큰·만료 토큰은 400 이고 인증 처리하지 않는다`() {
        val pending = em.persist(User(email = "late@test.com", passwordHash = "x", name = "지각", phone = "010", nickname = "지각생"))
        val expired = emailTokenRepo.save(EmailVerificationToken(user = pending, expiresAt = LocalDateTime.now().minusSeconds(1)))
        em.flush(); em.clear()

        assertThatThrownBy { service.verifyEmail("no-such-token") }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessage(ErrorCode.INVALID_TOKEN.message)
        assertThatThrownBy { service.verifyEmail(expired.id) }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessageContaining("만료")

        em.flush(); em.clear()
        assertThat(userRepository.findById(pending.id).get().emailVerified).isFalse()
        assertThat(emailTokenRepo.findById(expired.id).get().usedAt).isNull()
    }
}
