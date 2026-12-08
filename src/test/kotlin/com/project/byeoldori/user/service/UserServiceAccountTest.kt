package com.project.byeoldori.user.service

import com.project.byeoldori.common.exception.ConflictException
import com.project.byeoldori.common.exception.ForbiddenException
import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.security.CurrentUserResolver
import com.project.byeoldori.security.JwtUtil
import com.project.byeoldori.user.dto.LoginRequestDto
import com.project.byeoldori.user.dto.SignupRequestDto
import com.project.byeoldori.user.dto.UserUpdateRequestDto
import com.project.byeoldori.user.entity.EmailVerificationToken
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
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.reactive.function.client.WebClient
import java.time.LocalDateTime
import java.util.Optional

/**
 * 회원 관련 수정 검증(스프링 컨텍스트 없이 mock):
 * 닉네임 빈 값 저장, 탈퇴 계정의 이메일 점유·토큰·프로필 사진 정리, 미인증 가입의 이메일 영구 점유,
 * 아이디 찾기 이메일 원문 노출, 로그인 응답 차이로 인한 계정 열거.
 */
class UserServiceAccountTest {

    private val currentUserResolver = mock(CurrentUserResolver::class.java)
    private val userRepository = mock(UserRepository::class.java)
    private val passwordEncoder = mock(PasswordEncoder::class.java)
    private val cachedUserLookupService = mock(CachedUserLookupService::class.java)
    private val storage = mock(StorageService::class.java)
    private val emailTokenRepo = mock(EmailVerificationTokenRepository::class.java)
    private val refreshTokenRepo = mock(RefreshTokenRepository::class.java)
    private val passwordResetTokenRepo = mock(PasswordResetTokenRepository::class.java)
    private val emailService = mock(EmailService::class.java)
    private val accountDataPurgeService = mock(AccountDataPurgeService::class.java)
    private val listCache = com.project.byeoldori.support.RecordingListCache()

    private val service = UserService(
        publicBaseUrl = "http://localhost:8080/files",
        googleClientId = "g", googleClientSecret = "g",
        kakaoClientId = "k", kakaoClientSecret = "k",
        naverClientId = "n", naverClientSecret = "n",
        currentUserResolver = currentUserResolver,
        storage = storage,
        userRepository = userRepository,
        emailTokenRepo = emailTokenRepo,
        refreshTokenRepo = refreshTokenRepo,
        passwordEncoder = passwordEncoder,
        jwt = mock(JwtUtil::class.java),
        emailService = emailService,
        cachedUserLookupService = cachedUserLookupService,
        passwordResetTokenRepo = passwordResetTokenRepo,
        accountDataPurgeService = accountDataPurgeService,
        oauthWebClient = mock(WebClient::class.java),
        transactionManager = NoopTransactionManager(),
        listCache = listCache,
    )

    private fun user(id: Long = 7, email: String = "star@gmail.com", nickname: String? = "별지기") =
        User(id = id, email = email, passwordHash = "hash", name = "홍길동", phone = "01012345678", nickname = nickname)

    // ── 닉네임 ──

    @Test
    fun `닉네임을 빈 값으로 바꾸면 저장하지 않고 400`() {
        val me = user()
        `when`(currentUserResolver.getUser()).thenReturn(me)

        assertThatThrownBy { service.updateMe(UserUpdateRequestDto(nickname = "   ")) }
            .isInstanceOf(InvalidInputException::class.java)
        assertThat(me.nickname).isEqualTo("별지기")
    }

    @Test
    fun `닉네임은 앞뒤 공백을 지워 저장하고 20자를 넘으면 400`() {
        val me = user()
        `when`(currentUserResolver.getUser()).thenReturn(me)

        service.updateMe(UserUpdateRequestDto(nickname = "  새별  "))
        assertThat(me.nickname).isEqualTo("새별")

        assertThatThrownBy { service.updateMe(UserUpdateRequestDto(nickname = "가".repeat(21))) }
            .isInstanceOf(InvalidInputException::class.java)
        assertThat(me.nickname).isEqualTo("새별")
    }

    @Test
    fun `같은 닉네임을 다시 보내면 중복 검사 없이 통과(기존 긴 닉네임 사용자도 다른 항목 수정 가능)`() {
        val long = "가".repeat(25)
        val me = user(nickname = long)
        `when`(currentUserResolver.getUser()).thenReturn(me)

        service.updateMe(UserUpdateRequestDto(nickname = long, phone = "01099998888"))
        assertThat(me.phone).isEqualTo("01099998888")
        verify(userRepository, never()).existsByNickname(long)
    }

    @Test
    fun `생년월일은 보내도 저장하지 않는다(수집 중단, 기존 앱 호환으로 400 은 내지 않음)`() {
        val me = user()
        `when`(currentUserResolver.getUser()).thenReturn(me)

        service.updateMe(UserUpdateRequestDto(birthdate = java.time.LocalDate.of(2000, 1, 1), phone = "01011112222"))

        assertThat(me.birthdate).isNull()
        assertThat(me.phone).isEqualTo("01011112222")
    }

    @Test
    fun `닉네임을 바꾸면 비로그인 목록 캐시(후기·자유)를 비우고, 같은 닉네임이면 비우지 않는다`() {
        val me = user()
        `when`(currentUserResolver.getUser()).thenReturn(me)

        service.updateMe(UserUpdateRequestDto(nickname = "별지기", phone = "01000000000"))
        assertThat(listCache.invalidated).isEmpty()
        service.updateMe(UserUpdateRequestDto(nickname = "새별"))
        assertThat(listCache.invalidated).containsExactlyInAnyOrder("community:REVIEW", "community:FREE")
    }

    @Test
    fun `탈퇴하면 남은 글의 닉네임이 사라지므로 비로그인 목록 캐시를 비운다`() {
        `when`(currentUserResolver.getUser()).thenReturn(user())
        service.deleteAccount()
        assertThat(listCache.invalidated).containsExactlyInAnyOrder("community:REVIEW", "community:FREE")
    }

    @Test
    fun `이미 쓰는 닉네임이면 409`() {
        `when`(currentUserResolver.getUser()).thenReturn(user())
        `when`(userRepository.existsByNickname("남의별")).thenReturn(true)

        assertThatThrownBy { service.updateMe(UserUpdateRequestDto(nickname = "남의별")) }
            .isInstanceOf(ConflictException::class.java)
    }

    // ── 탈퇴 ──

    @Test
    fun `탈퇴하면 이메일·실명을 자리표시자로 바꿔 원래 이메일이 풀린다`() {
        val me = user(id = 42)
        `when`(currentUserResolver.getUser()).thenReturn(me)

        service.deleteAccount()

        assertThat(me.email).isEqualTo("deleted+42@deleted.byeoldori")
        assertThat(me.name).isEqualTo("탈퇴한 사용자")
        assertThat(me.deletedAt).isNotNull()
        verify(cachedUserLookupService).evictByEmail("star@gmail.com")
    }

    @Test
    fun `탈퇴하면 모든 토큰을 지우고 소셜 연결을 끊는다`() {
        val me = user(id = 42).apply { provider = "kakao"; providerId = "123" }
        `when`(currentUserResolver.getUser()).thenReturn(me)

        service.deleteAccount()

        verify(refreshTokenRepo).deleteByUserId(42)
        verify(emailTokenRepo).deleteAllByUserId(42)
        verify(passwordResetTokenRepo).deleteAllByUserId(42)
        assertThat(me.provider).isNull()
        assertThat(me.providerId).isNull()
        assertThat(me.passwordHash).isEqualTo("DELETED")
    }

    @Test
    fun `탈퇴하면 본인만 보던 개인 데이터(일정·사진·즐겨찾기·알림·퀴즈 기록)를 지운다`() {
        `when`(currentUserResolver.getUser()).thenReturn(user(id = 42))

        service.deleteAccount()

        verify(accountDataPurgeService).purgePrivateData(42)
    }

    @Test
    fun `탈퇴하면 우리 저장소의 프로필 사진 파일을 지우고 외부 URL 은 건드리지 않는다`() {
        val internal = user(id = 42).apply { profileImageUrl = "http://localhost:8080/files/2026/10/20/p.png" }
        `when`(currentUserResolver.getUser()).thenReturn(internal)
        service.deleteAccount()
        verify(storage).deleteImageByUrl("http://localhost:8080/files/2026/10/20/p.png")
        assertThat(internal.profileImageUrl).isNull()

        val external = user(id = 43).apply { profileImageUrl = "https://k.kakaocdn.net/dn/abc/profile.jpg" }
        `when`(currentUserResolver.getUser()).thenReturn(external)
        service.deleteAccount()
        verify(storage, never()).deleteImageByUrl("https://k.kakaocdn.net/dn/abc/profile.jpg")
    }

    @Test
    fun `탈퇴 시 프로필 사진은 커밋이 성공한 뒤에 지운다`() {
        val me = user(id = 42).apply { profileImageUrl = "http://localhost:8080/files/2026/10/20/p.png" }
        `when`(currentUserResolver.getUser()).thenReturn(me)
        TransactionSynchronizationManager.initSynchronization()
        try {
            service.deleteAccount()
            verify(storage, never()).deleteImageByUrl("http://localhost:8080/files/2026/10/20/p.png")

            TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCommit() }
            verify(storage).deleteImageByUrl("http://localhost:8080/files/2026/10/20/p.png")
        } finally {
            TransactionSynchronizationManager.clearSynchronization()
        }
    }

    @Test
    fun `프로필 사진을 바꾸면 이전 파일은 커밋이 성공한 뒤에 지우고, 롤백되면 지우지 않는다`() {
        val old = "http://localhost:8080/files/2026/10/20/old.png"
        val new = "http://localhost:8080/files/2026/12/02/new.png"
        val image = org.springframework.mock.web.MockMultipartFile("image", "a.png", "image/png", byteArrayOf(1, 2, 3))
        `when`(storage.storeImage(image)).thenReturn(new)

        val me = user(id = 42).apply { profileImageUrl = old }
        `when`(currentUserResolver.getUser()).thenReturn(me)
        TransactionSynchronizationManager.initSynchronization()
        try {
            assertThat(service.updateProfileImage(image)).isEqualTo(new)
            assertThat(me.profileImageUrl).isEqualTo(new)
            verify(storage, never()).deleteImageByUrl(old)          // 커밋 전에는 지우지 않는다

            TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCommit() }
            verify(storage).deleteImageByUrl(old)
        } finally {
            TransactionSynchronizationManager.clearSynchronization()
        }

        // 롤백: afterCommit 이 불리지 않으면 이전 파일은 그대로다
        val other = user(id = 43).apply { profileImageUrl = "http://localhost:8080/files/2026/10/20/keep.png" }
        `when`(currentUserResolver.getUser()).thenReturn(other)
        TransactionSynchronizationManager.initSynchronization()
        try {
            service.updateProfileImage(image)
            TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCompletion(org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK) }
            verify(storage, never()).deleteImageByUrl("http://localhost:8080/files/2026/10/20/keep.png")
        } finally {
            TransactionSynchronizationManager.clearSynchronization()
        }
    }

    @Test
    fun `프로필 사진을 바꿀 때 이전 사진이 외부 URL 이면 지우지 않는다`() {
        val image = org.springframework.mock.web.MockMultipartFile("image", "a.png", "image/png", byteArrayOf(1))
        `when`(storage.storeImage(image)).thenReturn("http://localhost:8080/files/2026/12/02/n.png")
        val me = user(id = 44).apply { profileImageUrl = "https://k.kakaocdn.net/dn/abc/profile.jpg" }
        `when`(currentUserResolver.getUser()).thenReturn(me)

        service.updateProfileImage(image)   // 트랜잭션 동기화가 없으면 바로 실행되는 경로

        verify(storage, never()).deleteImageByUrl(anyString())
    }

    // ── 가입 ──

    private fun signupReq(email: String = "new@gmail.com", password: String = "Passw0rd!", name: String = "새사람") =
        SignupRequestDto(
            email = email, password = password, passwordConfirm = password,
            name = name, phone = "01055556666", nickname = null
        )

    private fun anyTime(): LocalDateTime = any(LocalDateTime::class.java) ?: LocalDateTime.MIN

    @Test
    fun `인증 링크가 모두 만료된 미인증 가입은 새 가입으로 덮어쓰고 인증 메일을 다시 보낸다`() {
        val pending = user(id = 5, email = "new@gmail.com", nickname = null).apply { emailVerified = false }
        `when`(userRepository.findByEmail("new@gmail.com")).thenReturn(Optional.of(pending))
        `when`(emailTokenRepo.existsUsableByUserId(eq(5L), anyTime())).thenReturn(false)
        `when`(passwordEncoder.encode("Passw0rd!")).thenReturn("newHash")
        `when`(userRepository.overwriteAbandonedSignup(5L, "hash", "newHash", "새사람", "01055556666", null)).thenReturn(1)
        `when`(emailTokenRepo.save(any(EmailVerificationToken::class.java))).thenAnswer { it.getArgument(0) }

        service.signup(signupReq().copy(birthdate = java.time.LocalDate.of(2001, 2, 3)))

        // 읽은 해시("hash")를 조건으로 건 UPDATE 로 덮어쓴다(생년월일은 쿼리에서 null)
        verify(userRepository).overwriteAbandonedSignup(5L, "hash", "newHash", "새사람", "01055556666", null)
        verify(userRepository, never()).save(any(User::class.java))
        // 덮어쓰기에 이긴 뒤에 옛 인증 링크를 무효화하고 새 링크를 보낸다
        val order = inOrder(userRepository, emailTokenRepo)
        order.verify(userRepository).overwriteAbandonedSignup(5L, "hash", "newHash", "새사람", "01055556666", null)
        order.verify(emailTokenRepo).deleteAllByUserId(5)
        order.verify(emailTokenRepo).save(any(EmailVerificationToken::class.java))
        verify(emailService).sendEmailVerification(eq("new@gmail.com") ?: "", anyString())
    }

    @Test
    fun `같은 이메일 가입이 동시에 들어와 덮어쓰기에 지면 409 이고 상대의 인증 링크를 지우지 않는다`() {
        val pending = user(id = 5, email = "new@gmail.com", nickname = null).apply { emailVerified = false }
        `when`(userRepository.findByEmail("new@gmail.com")).thenReturn(Optional.of(pending))
        `when`(emailTokenRepo.existsUsableByUserId(eq(5L), anyTime())).thenReturn(false)
        `when`(passwordEncoder.encode("Passw0rd!")).thenReturn("newHash")
        // 다른 요청이 먼저 해시를 바꿔 조건이 맞지 않음
        `when`(userRepository.overwriteAbandonedSignup(5L, "hash", "newHash", "새사람", "01055556666", null)).thenReturn(0)

        assertThatThrownBy { service.signup(signupReq()) }.isInstanceOf(ConflictException::class.java)
        verify(emailTokenRepo, never()).deleteAllByUserId(5)
        verify(emailService, never()).sendEmailVerification(anyString(), anyString())
    }

    // ── 인증 메일 재발송 ──

    @Test
    fun `미인증 로컬 가입이면 옛 링크를 지우고 새 인증 메일을 보낸다`() {
        val pending = user(id = 5, email = "new@gmail.com").apply { emailVerified = false }
        `when`(userRepository.findByEmail("new@gmail.com")).thenReturn(Optional.of(pending))
        `when`(emailTokenRepo.existsUnusedExpiringAfter(eq(5L), anyTime())).thenReturn(false)
        `when`(emailTokenRepo.save(any(EmailVerificationToken::class.java))).thenAnswer { it.getArgument(0) }

        service.resendVerificationEmail(" new@gmail.com ")

        val order = inOrder(emailTokenRepo)
        order.verify(emailTokenRepo).deleteAllByUserId(5)
        order.verify(emailTokenRepo).save(any(EmailVerificationToken::class.java))
        verify(emailService).sendEmailVerification(eq("new@gmail.com") ?: "", anyString())
    }

    @Test
    fun `60초 안에 이미 보냈으면 다시 보내지 않는다`() {
        val pending = user(id = 5, email = "new@gmail.com").apply { emailVerified = false }
        `when`(userRepository.findByEmail("new@gmail.com")).thenReturn(Optional.of(pending))
        `when`(emailTokenRepo.existsUnusedExpiringAfter(eq(5L), anyTime())).thenReturn(true)

        service.resendVerificationEmail("new@gmail.com")

        verify(emailTokenRepo, never()).deleteAllByUserId(5)
        verify(emailService, never()).sendEmailVerification(anyString(), anyString())
    }

    @Test
    fun `없는 이메일·인증된 계정·소셜·탈퇴 계정이면 아무것도 보내지 않고 조용히 넘어간다`() {
        `when`(userRepository.findByEmail("none@gmail.com")).thenReturn(Optional.empty())
        `when`(userRepository.findByEmail("b@gmail.com")).thenReturn(Optional.of(user(id = 6, email = "b@gmail.com").apply { emailVerified = true }))
        `when`(userRepository.findByEmail("d@gmail.com")).thenReturn(Optional.of(
            user(id = 8, email = "d@gmail.com").apply { emailVerified = false; provider = "naver"; providerId = "n1" }))
        `when`(userRepository.findByEmail("w@gmail.com")).thenReturn(Optional.of(
            user(id = 9, email = "w@gmail.com").apply { emailVerified = false; deletedAt = LocalDateTime.now() }))

        listOf("none@gmail.com", "b@gmail.com", "d@gmail.com", "w@gmail.com").forEach { service.resendVerificationEmail(it) }

        verify(emailService, never()).sendEmailVerification(anyString(), anyString())
        verify(emailTokenRepo, never()).save(any(EmailVerificationToken::class.java))
    }

    @Test
    fun `재발송 메일 발송이 실패해도 예외를 밖으로 내지 않는다(계정 존재가 500 으로 새지 않게)`() {
        val pending = user(id = 5, email = "new@gmail.com").apply { emailVerified = false }
        `when`(userRepository.findByEmail("new@gmail.com")).thenReturn(Optional.of(pending))
        `when`(emailTokenRepo.existsUnusedExpiringAfter(eq(5L), anyTime())).thenReturn(false)
        `when`(emailTokenRepo.save(any(EmailVerificationToken::class.java))).thenAnswer { it.getArgument(0) }
        org.mockito.Mockito.doThrow(RuntimeException("smtp down")).`when`(emailService).sendEmailVerification(anyString(), anyString())

        service.resendVerificationEmail("new@gmail.com")
    }

    @Test
    fun `인증 링크가 살아 있거나 인증·로그인한 계정·소셜 계정이면 가입은 409`() {
        val stillPending = user(id = 5, email = "a@gmail.com").apply { emailVerified = false }
        `when`(userRepository.findByEmail("a@gmail.com")).thenReturn(Optional.of(stillPending))
        `when`(emailTokenRepo.existsUsableByUserId(eq(5L), anyTime())).thenReturn(true)

        val verified = user(id = 6, email = "b@gmail.com").apply { emailVerified = true }
        `when`(userRepository.findByEmail("b@gmail.com")).thenReturn(Optional.of(verified))

        val loggedIn = user(id = 7, email = "c@gmail.com").apply { emailVerified = false; lastLoginAt = LocalDateTime.now() }
        `when`(userRepository.findByEmail("c@gmail.com")).thenReturn(Optional.of(loggedIn))

        val social = user(id = 8, email = "d@gmail.com").apply { emailVerified = false; provider = "naver"; providerId = "n1" }
        `when`(userRepository.findByEmail("d@gmail.com")).thenReturn(Optional.of(social))

        listOf("a@gmail.com", "b@gmail.com", "c@gmail.com", "d@gmail.com").forEach { email ->
            assertThatThrownBy { service.signup(signupReq(email = email)) }.isInstanceOf(ConflictException::class.java)
        }
        assertThat(stillPending.passwordHash).isEqualTo("hash")
        verify(emailService, never()).sendEmailVerification(anyString(), anyString())
    }

    @Test
    fun `내부 전용 도메인 이메일로는 가입할 수 없다`() {
        listOf("deleted+1@deleted.byeoldori", "kakao.1@NOEMAIL.byeoldori").forEach { email ->
            val req = SignupRequestDto(
                email = email, password = "Passw0rd!", passwordConfirm = "Passw0rd!",
                name = "n", phone = "010", nickname = null
            )
            assertThatThrownBy { service.signup(req) }.isInstanceOf(InvalidInputException::class.java)
        }
    }

    // ── 아이디 찾기 ──

    @Test
    fun `아이디 찾기는 마스킹한 이메일만 돌려주고 탈퇴 계정은 뺀다`() {
        val active = user(id = 1, email = "beom710@gmail.com")
        val deleted = user(id = 2, email = "old@naver.com").apply { deletedAt = LocalDateTime.now() }
        `when`(userRepository.findAllByName("홍길동")).thenReturn(listOf(active, deleted))

        assertThat(service.findEmailsByNameAndPhone("홍길동", "01012345678")).containsExactly("be***@gm***.com")
    }

    @Test
    fun `아이디 찾기는 전화번호의 하이픈·국가번호 표기가 달라도 찾고, 번호가 다르면 찾지 않는다`() {
        val hyphen = User(id = 3, email = "first@test.com", passwordHash = "hash", name = "홍길동", phone = "010-1234-5678")
        val other = User(id = 4, email = "second@test.com", passwordHash = "hash", name = "홍길동", phone = "010-9999-0000")
        `when`(userRepository.findAllByName("홍길동")).thenReturn(listOf(hyphen, other))

        assertThat(service.findEmailsByNameAndPhone("홍길동", "01012345678")).containsExactly("fi***@te***.com")
        assertThat(service.findEmailsByNameAndPhone(" 홍길동 ", "+82 10-1234-5678")).containsExactly("fi***@te***.com")
        assertThat(service.findEmailsByNameAndPhone("홍길동", "010-5555-5555")).isEmpty()
    }

    @Test
    fun `아이디 찾기에 숫자가 없는 전화번호를 넣으면 빈 목록이고 조회하지 않는다`() {
        assertThat(service.findEmailsByNameAndPhone("홍길동", "---")).isEmpty()
        verify(userRepository, never()).findAllByName(anyString())
    }

    // ── 로그인 ──

    @Test
    fun `미가입 이메일과 틀린 비밀번호는 같은 예외·메시지`() {
        `when`(userRepository.findByEmail("none@test.com")).thenReturn(Optional.empty())
        val exists = user(email = "star@gmail.com")
        `when`(userRepository.findByEmail("star@gmail.com")).thenReturn(Optional.of(exists))
        `when`(passwordEncoder.matches("wrong", "hash")).thenReturn(false)

        val notFound = runCatching { service.login(LoginRequestDto("none@test.com", "wrong")) }.exceptionOrNull()
        val wrongPw = runCatching { service.login(LoginRequestDto("star@gmail.com", "wrong")) }.exceptionOrNull()

        assertThat(notFound).isInstanceOf(InvalidInputException::class.java)
        assertThat(wrongPw).isInstanceOf(InvalidInputException::class.java)
        assertThat(notFound!!.message).isEqualTo(wrongPw!!.message)
    }

    @Test
    fun `소셜 연동 계정도 틀린 비밀번호에는 일반 실패 메시지이고 안내는 비밀번호가 맞을 때만 나온다`() {
        val social = user(email = "social@gmail.com").apply { provider = "google" }
        `when`(userRepository.findByEmail("social@gmail.com")).thenReturn(Optional.of(social))
        `when`(passwordEncoder.matches("wrong", "hash")).thenReturn(false)
        `when`(passwordEncoder.matches("right", "hash")).thenReturn(true)

        val wrong = runCatching { service.login(LoginRequestDto("social@gmail.com", "wrong")) }.exceptionOrNull()
        assertThat(wrong).isInstanceOf(InvalidInputException::class.java)
        assertThat(wrong!!.message).doesNotContain("google").isEqualTo("이메일 또는 비밀번호가 올바르지 않습니다.")
        assertThatThrownBy { service.login(LoginRequestDto("social@gmail.com", "right")) }
            .isInstanceOf(ConflictException::class.java).hasMessageContaining("google")
    }

    @Test
    fun `이메일 미인증 안내는 비밀번호가 맞을 때만 나온다`() {
        val unverified = user(email = "new@gmail.com").apply { emailVerified = false }
        `when`(userRepository.findByEmail("new@gmail.com")).thenReturn(Optional.of(unverified))
        `when`(passwordEncoder.matches("wrong", "hash")).thenReturn(false)
        `when`(passwordEncoder.matches("right", "hash")).thenReturn(true)

        assertThatThrownBy { service.login(LoginRequestDto("new@gmail.com", "wrong")) }
            .isInstanceOf(InvalidInputException::class.java)
        assertThatThrownBy { service.login(LoginRequestDto("new@gmail.com", "right")) }
            .isInstanceOf(ForbiddenException::class.java)
    }

    // ── 비밀번호 변경 ──

    @Test
    fun `비밀번호 변경은 가입과 같은 규칙을 쓴다(가입에서 허용한 - 도 허용, 특수문자 없으면 400)`() {
        val me = user(id = 50)
        `when`(currentUserResolver.getUser()).thenReturn(me)
        `when`(passwordEncoder.matches("Current1!", "hash")).thenReturn(true)
        `when`(passwordEncoder.encode("Abcd1234-")).thenReturn("newhash")

        service.changePassword(com.project.byeoldori.user.dto.ChangePasswordRequest("Current1!", "Abcd1234-", "Abcd1234-"))
        assertThat(me.passwordHash).isEqualTo("newhash")

        val other = user(id = 51)
        `when`(currentUserResolver.getUser()).thenReturn(other)
        assertThatThrownBy {
            service.changePassword(com.project.byeoldori.user.dto.ChangePasswordRequest("Current1!", "Abcd12345", "Abcd12345"))
        }.isInstanceOf(InvalidInputException::class.java)
        assertThat(other.passwordHash).isEqualTo("hash")
    }

    // ── 토큰 버전(이미 발급된 access 토큰 끊기) ──

    @Test
    fun `비밀번호를 바꾸면 토큰 버전을 올리고, 실패하면 올리지 않는다`() {
        `when`(passwordEncoder.matches("Current1!", "hash")).thenReturn(true)
        `when`(passwordEncoder.encode("Abcd1234-")).thenReturn("newhash")
        `when`(currentUserResolver.getUser()).thenReturn(user(id = 50))
        service.changePassword(com.project.byeoldori.user.dto.ChangePasswordRequest("Current1!", "Abcd1234-", "Abcd1234-"))
        verify(userRepository).bumpTokenVersion(50)

        `when`(currentUserResolver.getUser()).thenReturn(user(id = 51))
        assertThatThrownBy {
            service.changePassword(com.project.byeoldori.user.dto.ChangePasswordRequest("Wrong1!", "Abcd1234-", "Abcd1234-"))
        }.isInstanceOf(InvalidInputException::class.java)
        verify(userRepository, never()).bumpTokenVersion(51)
    }

    @Test
    fun `비밀번호 재설정을 마치면 토큰 버전을 올린다`() {
        val owner = user(id = 60)
        val token = com.project.byeoldori.user.entity.PasswordResetToken(user = owner)
        `when`(passwordResetTokenRepo.findByIdAndUsedAtIsNull(token.id)).thenReturn(Optional.of(token))
        `when`(passwordResetTokenRepo.consume(eq(token.id) ?: "", any(LocalDateTime::class.java) ?: LocalDateTime.MIN)).thenReturn(1)
        `when`(passwordEncoder.encode("Abcd1234-")).thenReturn("newhash")

        service.confirmPasswordReset(com.project.byeoldori.user.dto.PasswordResetConfirmDto(token.id, "Abcd1234-", "Abcd1234-"))

        verify(refreshTokenRepo).deleteByUserId(60)
        verify(userRepository).bumpTokenVersion(60)
    }

    @Test
    fun `탈퇴하면 토큰 버전을 올린다`() {
        `when`(currentUserResolver.getUser()).thenReturn(user(id = 42))
        service.deleteAccount()
        verify(userRepository).bumpTokenVersion(42)
    }
}
