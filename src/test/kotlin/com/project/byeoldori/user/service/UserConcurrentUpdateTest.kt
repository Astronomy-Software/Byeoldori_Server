package com.project.byeoldori.user.service

import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.security.CurrentUserResolver
import com.project.byeoldori.security.JwtUtil
import com.project.byeoldori.user.dto.LoginRequestDto
import com.project.byeoldori.user.entity.PasswordResetToken
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.EmailVerificationTokenRepository
import com.project.byeoldori.user.repository.PasswordResetTokenRepository
import com.project.byeoldori.user.repository.RefreshTokenRepository
import com.project.byeoldori.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.reactive.function.client.WebClient
import java.time.LocalDateTime

/**
 * 같은 계정을 두 트랜잭션이 함께 고칠 때 앞서 커밋된 변경이 되돌아가지 않는지 실제 JPA(H2)로 확인한다.
 * 한 스레드에서 바깥 트랜잭션 도중에 REQUIRES_NEW 로 다른 트랜잭션을 커밋해 "그사이 다른 기기에서 커밋"을 재현한다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class UserConcurrentUpdateTest @Autowired constructor(
    private val users: UserRepository,
    private val refreshTokens: RefreshTokenRepository,
    private val resetTokens: PasswordResetTokenRepository,
    private val txManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(txManager)
    private val newTx = TransactionTemplate(txManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }
    private val passwordEncoder = mock(PasswordEncoder::class.java)

    private val service = UserService(
        publicBaseUrl = "http://localhost:8080/files",
        googleClientId = "g", googleClientSecret = "g",
        kakaoClientId = "k", kakaoClientSecret = "k",
        naverClientId = "n", naverClientSecret = "n",
        currentUserResolver = mock(CurrentUserResolver::class.java),
        storage = mock(StorageService::class.java),
        userRepository = users,
        emailTokenRepo = mock(EmailVerificationTokenRepository::class.java),
        refreshTokenRepo = refreshTokens,
        passwordEncoder = passwordEncoder,
        jwt = JwtUtil("test-secret-key-for-unit-tests-1234567890", 3_600_000, 1_209_600_000),
        emailService = mock(EmailService::class.java),
        cachedUserLookupService = mock(CachedUserLookupService::class.java),
        passwordResetTokenRepo = resetTokens,
        accountDataPurgeService = mock(AccountDataPurgeService::class.java),
        oauthWebClient = mock(WebClient::class.java),
        transactionManager = txManager,
    )

    @AfterEach
    fun cleanUp() {
        // 같은 H2 를 다른 테스트도 쓰므로 이 테스트가 만든 계정과 그 토큰만 지운다
        tx.executeWithoutResult {
            created.forEach { id ->
                resetTokens.deleteAllByUserId(id)
                refreshTokens.deleteByUserId(id)
                users.deleteById(id)
            }
        }
        created.clear()
    }

    private val created = mutableListOf<Long>()

    private fun newUser(email: String): User = users.save(
        User(email = email, passwordHash = "oldHash", name = "홍길동", phone = "01012345678", nickname = null)
            .apply { emailVerified = true }
    ).also { created += it.id }

    // 다른 기기에서 비밀번호 재설정이 커밋된 것처럼 별도 트랜잭션에서 해시를 바꾼다
    private fun commitPasswordResetElsewhere(userId: Long) {
        newTx.executeWithoutResult { users.findById(userId).get().passwordHash = "resetHash" }
    }

    @Test
    fun `로그인이 비밀번호를 확인하는 사이 재설정이 커밋되면 로그인은 실패하고 세션을 만들지 않으며 새 해시가 남는다`() {
        val u = newUser("login-race@test.com")
        // bcrypt 확인(약 100ms) 도중 다른 기기의 재설정이 커밋된다 → 옛 비밀번호로 새 세션이 생기면 안 된다
        `when`(passwordEncoder.matches(anyString(), anyString())).thenAnswer {
            commitPasswordResetElsewhere(u.id)
            true
        }

        assertThatThrownBy { tx.execute { service.login(LoginRequestDto(email = "login-race@test.com", password = "pw")) } }
            .isInstanceOf(InvalidInputException::class.java)
            .hasMessage("이메일 또는 비밀번호가 올바르지 않습니다.")   // 틀린 비밀번호와 같은 응답

        val saved = users.findById(u.id).get()
        assertThat(saved.passwordHash).isEqualTo("resetHash")
        assertThat(saved.lastLoginAt).isNull()
        assertThat(refreshTokens.findIdsByUserIdNewestFirst(u.id)).isEmpty()
    }

    @Test
    fun `그사이 탈퇴가 커밋돼도 로그인은 실패한다`() {
        val u = newUser("login-deleted@test.com")
        `when`(passwordEncoder.matches(anyString(), anyString())).thenAnswer {
            newTx.executeWithoutResult { users.findById(u.id).get().deletedAt = LocalDateTime.now() }
            true
        }

        assertThatThrownBy { tx.execute { service.login(LoginRequestDto(email = "login-deleted@test.com", password = "pw")) } }
            .isInstanceOf(InvalidInputException::class.java)
        assertThat(refreshTokens.findIdsByUserIdNewestFirst(u.id)).isEmpty()
    }

    @Test
    fun `겹치는 변경이 없으면 로그인 시각만 갱신하고 세션을 만든다`() {
        val u = newUser("login-ok@test.com")
        `when`(passwordEncoder.matches(anyString(), anyString())).thenReturn(true)

        val res = tx.execute { service.login(LoginRequestDto(email = "login-ok@test.com", password = "pw")) }!!

        assertThat(res.accessToken).isNotBlank()
        val saved = users.findById(u.id).get()
        assertThat(saved.lastLoginAt).isNotNull()
        assertThat(saved.passwordHash).isEqualTo("oldHash")
        assertThat(saved.version).isEqualTo(u.version)   // 로그인은 version 을 올리지 않는다
        assertThat(refreshTokens.findIdsByUserIdNewestFirst(u.id)).hasSize(1)
    }

    @Test
    fun `읽은 뒤 다른 트랜잭션이 고친 계정을 엔티티로 덮어쓰면 충돌로 끝나고 앞의 변경이 남는다`() {
        val u = newUser("stale-write@test.com")

        assertThatThrownBy {
            tx.executeWithoutResult {
                val stale = users.findById(u.id).get()
                commitPasswordResetElsewhere(u.id)
                stale.phone = "01099998888"   // 탈퇴·정보 수정처럼 엔티티를 고쳐 flush
            }
        }.isInstanceOf(OptimisticLockingFailureException::class.java)

        val saved = users.findById(u.id).get()
        assertThat(saved.passwordHash).isEqualTo("resetHash")
        assertThat(saved.phone).isEqualTo("01012345678")
    }

    @Test
    fun `바뀐 컬럼만 UPDATE 한다(DynamicUpdate)`() {
        val u = newUser("dynamic@test.com")
        tx.executeWithoutResult { users.findById(u.id).get().nickname = "별지기" }

        val saved = users.findById(u.id).get()
        assertThat(saved.nickname).isEqualTo("별지기")
        assertThat(saved.version).isEqualTo(u.version + 1)
        // 로그인 시각 갱신(벌크 UPDATE)은 version 을 올리지 않아 다른 변경과 충돌하지 않는다
        assertThat(tx.execute { users.updateLastLoginAt(u.id, LocalDateTime.now(), "oldHash") }).isEqualTo(1)
        assertThat(users.findById(u.id).get().version).isEqualTo(saved.version)
        // 확인한 해시가 이미 바뀌었으면 갱신하지 않는다(호출부가 로그인을 거부)
        assertThat(tx.execute { users.updateLastLoginAt(u.id, LocalDateTime.now(), "staleHash") }).isZero()
    }

    @Test
    fun `비밀번호 재설정 토큰은 한 번만 차지할 수 있고 만료된 토큰은 차지하지 못한다`() {
        val u = newUser("reset-token@test.com")
        val token = resetTokens.save(PasswordResetToken(user = u))
        val expired = resetTokens.save(PasswordResetToken(user = u, expiresAt = LocalDateTime.now().minusMinutes(1)))
        val now = LocalDateTime.now()

        assertThat(tx.execute { resetTokens.consume(token.id, now) }).isEqualTo(1)
        assertThat(tx.execute { resetTokens.consume(token.id, now) }).isZero()
        assertThat(tx.execute { resetTokens.consume(expired.id, now) }).isZero()
    }
}
