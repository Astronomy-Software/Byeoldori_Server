package com.project.byeoldori.user.service

import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.security.CurrentUserResolver
import com.project.byeoldori.security.JwtUtil
import com.project.byeoldori.user.dto.PasswordResetConfirmDto
import com.project.byeoldori.user.dto.PasswordResetRequestDto
import com.project.byeoldori.user.entity.PasswordResetToken
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.EmailVerificationTokenRepository
import com.project.byeoldori.user.repository.PasswordResetTokenRepository
import com.project.byeoldori.user.repository.RefreshTokenRepository
import com.project.byeoldori.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.reactive.function.client.WebClient
import java.time.LocalDateTime
import java.util.Optional

/**
 * 비밀번호 재설정: 같은 링크로 동시에 두 번 확정해도 한 건만 반영되고, 재설정 메일은 토큰이 커밋된 뒤에 나간다.
 */
class PasswordResetConcurrencyTest {

    private val userRepository = mock(UserRepository::class.java)
    private val refreshTokenRepo = mock(RefreshTokenRepository::class.java)
    private val resetTokenRepo = mock(PasswordResetTokenRepository::class.java)
    private val passwordEncoder = mock(PasswordEncoder::class.java)
    private val emailService = mock(EmailService::class.java)

    private val service = UserService(
        publicBaseUrl = "http://localhost:8080/files",
        googleClientId = "g", googleClientSecret = "g",
        kakaoClientId = "k", kakaoClientSecret = "k",
        naverClientId = "n", naverClientSecret = "n",
        currentUserResolver = mock(CurrentUserResolver::class.java),
        storage = mock(StorageService::class.java),
        userRepository = userRepository,
        emailTokenRepo = mock(EmailVerificationTokenRepository::class.java),
        refreshTokenRepo = refreshTokenRepo,
        passwordEncoder = passwordEncoder,
        jwt = mock(JwtUtil::class.java),
        emailService = emailService,
        cachedUserLookupService = mock(CachedUserLookupService::class.java),
        passwordResetTokenRepo = resetTokenRepo,
        accountDataPurgeService = mock(AccountDataPurgeService::class.java),
        oauthWebClient = mock(WebClient::class.java),
        transactionManager = NoopTransactionManager(),
    )

    private val user = User(id = 7, email = "star@gmail.com", passwordHash = "oldHash", name = "홍길동", phone = "01012345678")
    private val token = PasswordResetToken(id = "tok-1", user = user)
    private val req = PasswordResetConfirmDto(token = "tok-1", newPassword = "newPass1!", confirmNewPassword = "newPass1!")

    @Test
    fun `같은 링크로 동시에 확정하면 토큰을 먼저 차지한 요청만 비밀번호를 바꾼다`() {
        // 두 요청 모두 "아직 안 쓴 토큰"을 읽었지만 조건부 UPDATE 는 먼저 온 한 건만 1 이다
        `when`(resetTokenRepo.findByIdAndUsedAtIsNull("tok-1")).thenReturn(Optional.of(token))
        `when`(resetTokenRepo.consume(eq("tok-1") ?: "", any(LocalDateTime::class.java) ?: LocalDateTime.MIN)).thenReturn(1, 0)
        `when`(passwordEncoder.encode("newPass1!")).thenReturn("hash-A", "hash-B")

        service.confirmPasswordReset(req)
        assertThat(user.passwordHash).isEqualTo("hash-A")

        assertThatThrownBy { service.confirmPasswordReset(req) }.isInstanceOf(InvalidInputException::class.java)
        assertThat(user.passwordHash).isEqualTo("hash-A")
        verify(refreshTokenRepo).deleteByUserId(7)   // 세션 정리도 한 번만
    }

    @Test
    fun `재설정 메일은 토큰이 커밋된 뒤에 보내고 롤백되면 보내지 않는다`() {
        `when`(userRepository.findByEmail("star@gmail.com")).thenReturn(Optional.of(user))
        `when`(resetTokenRepo.save(any(PasswordResetToken::class.java))).thenAnswer { it.arguments[0] }
        val dto = PasswordResetRequestDto(email = "star@gmail.com", name = "홍길동", phone = "010-1234-5678")

        TransactionSynchronizationManager.initSynchronization()
        try {
            service.resetPasswordByIdentity(dto)
            verify(emailService, never()).sendPasswordResetLink(anyString(), anyString(), anyString())

            TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCommit() }
            verify(emailService).sendPasswordResetLink(eq("star@gmail.com") ?: "", eq("홍길동") ?: "", anyString())
        } finally {
            TransactionSynchronizationManager.clearSynchronization()
        }

        val other = User(id = 8, email = "other@gmail.com", passwordHash = "h", name = "김별", phone = "01000000000")
        `when`(userRepository.findByEmail("other@gmail.com")).thenReturn(Optional.of(other))
        TransactionSynchronizationManager.initSynchronization()
        try {
            service.resetPasswordByIdentity(PasswordResetRequestDto(email = "other@gmail.com", name = "김별", phone = "01000000000"))
            TransactionSynchronizationManager.getSynchronizations()
                .forEach { it.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK) }
            verify(emailService, never()).sendPasswordResetLink(eq("other@gmail.com") ?: "", anyString(), anyString())
        } finally {
            TransactionSynchronizationManager.clearSynchronization()
        }
    }
}
