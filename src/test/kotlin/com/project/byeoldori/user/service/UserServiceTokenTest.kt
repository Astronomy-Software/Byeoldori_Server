package com.project.byeoldori.user.service

import com.project.byeoldori.common.exception.UnauthorizedException
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.security.CurrentUserResolver
import com.project.byeoldori.security.JwtUtil
import com.project.byeoldori.user.dto.LoginRequestDto
import com.project.byeoldori.user.entity.RefreshToken
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.EmailVerificationTokenRepository
import com.project.byeoldori.user.repository.PasswordResetTokenRepository
import com.project.byeoldori.user.repository.RefreshTokenRepository
import com.project.byeoldori.user.repository.UserRepository
import com.project.byeoldori.user.utils.TokenHasher
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.security.crypto.password.PasswordEncoder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Optional

/**
 * 리프레시 토큰 발급·재발급(회전)·로그아웃 검증. 실제 JwtUtil + 메모리 목록으로 흉내 낸 refresh_tokens.
 * - 로그인마다 세션 행을 따로 만들어 다른 기기 로그인이 기존 세션을 끊지 않는다.
 * - 회전 직후 옛 토큰은 유예(30초) 안에서만 같은 후속 토큰을 받고, 지나면 401. access 토큰, 탈퇴 계정, 만료·폐기 행은 401.
 */
class UserServiceTokenTest {

    // 유예 시간을 넘기는 테스트용으로 손으로 돌리는 시계
    private class MutableClock(var now: Instant = Instant.parse("2026-11-19T00:00:00Z")) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant() = now
    }
    private val clock = MutableClock()

    private val jwt = JwtUtil("test-secret-key-for-unit-tests-1234567890", 3_600_000, 1_209_600_000)
    private val currentUserResolver = mock(CurrentUserResolver::class.java)
    private val userRepository = mock(UserRepository::class.java)
    private val refreshTokenRepo = mock(RefreshTokenRepository::class.java)
    private val passwordEncoder = mock(PasswordEncoder::class.java)

    private val service = UserService(
        publicBaseUrl = "http://localhost:8080/files",
        googleClientId = "g", googleClientSecret = "g",
        kakaoClientId = "k", kakaoClientSecret = "k",
        naverClientId = "n", naverClientSecret = "n",
        currentUserResolver = currentUserResolver,
        storage = mock(StorageService::class.java),
        userRepository = userRepository,
        emailTokenRepo = mock(EmailVerificationTokenRepository::class.java),
        refreshTokenRepo = refreshTokenRepo,
        passwordEncoder = passwordEncoder,
        jwt = jwt,
        emailService = mock(EmailService::class.java),
        cachedUserLookupService = mock(CachedUserLookupService::class.java),
        passwordResetTokenRepo = mock(PasswordResetTokenRepository::class.java),
        accountDataPurgeService = mock(AccountDataPurgeService::class.java),
        oauthWebClient = mock(org.springframework.web.reactive.function.client.WebClient::class.java),
        transactionManager = NoopTransactionManager(),
        rotationGrace = RefreshRotationGrace(clock, Duration.ofSeconds(30), 10_000),
    )

    // refresh_tokens 테이블 대역(삽입 순서 = id 순서)
    private val rows = mutableListOf<RefreshToken>()
    private var nextId = 1L
    private val me = User(id = 42, email = "star@gmail.com", passwordHash = "hash", name = "홍길동", phone = "010")
        .apply { emailVerified = true }

    @BeforeEach
    fun setUp() {
        // 로그인 시각 갱신은 확인한 비밀번호 해시가 그대로일 때만 1(UserRepository.updateLastLoginAt)
        `when`(userRepository.updateLastLoginAt(anyLong(), any(java.time.LocalDateTime::class.java) ?: java.time.LocalDateTime.MIN, anyString())).thenReturn(1)
        `when`(userRepository.findByEmail("star@gmail.com")).thenReturn(Optional.of(me))
        `when`(passwordEncoder.matches("pw", "hash")).thenReturn(true)
        `when`(currentUserResolver.getUser()).thenReturn(me)

        `when`(refreshTokenRepo.findByTokenHashForUpdate(anyString())).thenAnswer { inv ->
            Optional.ofNullable(rows.firstOrNull { it.tokenHash == inv.getArgument<String>(0) })
        }
        // IDENTITY 처럼 저장할 때 id 를 매긴다
        `when`(refreshTokenRepo.save(any(RefreshToken::class.java))).thenAnswer { inv ->
            val t = inv.getArgument<RefreshToken>(0)
            RefreshToken(id = nextId++, user = t.user, tokenHash = t.tokenHash, expiresAt = t.expiresAt, familyId = t.familyId).also { rows.add(it) }
        }
        `when`(refreshTokenRepo.findIdsByUserIdNewestFirst(anyLong())).thenAnswer { inv ->
            rows.filter { it.user.id == inv.getArgument<Long>(0) }.map { it.id }.reversed()
        }
        `when`(refreshTokenRepo.deleteByIdIn(anyCollection())).thenAnswer { inv ->
            val ids = inv.getArgument<Collection<Long>>(0).toSet()
            val before = rows.size
            rows.removeIf { it.id in ids }
            before - rows.size
        }
        `when`(refreshTokenRepo.deleteByUserIdAndFamilyId(anyLong(), anyString())).thenAnswer { inv ->
            val before = rows.size
            rows.removeIf { it.user.id == inv.getArgument<Long>(0) && it.familyId == inv.getArgument<String>(1) }
            before - rows.size
        }
        `when`(refreshTokenRepo.deleteByUserIdAndTokenHash(anyLong(), anyString())).thenAnswer { inv ->
            val removed = rows.removeIf { it.user.id == inv.getArgument<Long>(0) && it.tokenHash == inv.getArgument<String>(1) }
            if (removed) 1 else 0
        }
    }

    private fun login() = service.login(LoginRequestDto("star@gmail.com", "pw"))

    @Test
    fun `다른 기기에서 로그인해도 먼저 로그인한 기기의 refresh 가 계속 재발급된다`() {
        val pc = login()
        val phone = login()

        assertThat(rows).hasSize(2)
        assertThat(service.reissue(pc.refreshToken).accessToken).isNotBlank()
        assertThat(service.reissue(phone.refreshToken).accessToken).isNotBlank()
    }

    @Test
    fun `재발급은 그 세션의 해시만 회전시키고 유예가 지난 옛 refresh 는 거부한다`() {
        val first = login()
        val other = login()
        val otherHash = rows[1].tokenHash

        val renewed = service.reissue(first.refreshToken)

        assertThat(renewed.refreshToken).isNotEqualTo(first.refreshToken)
        assertThat(rows[0].tokenHash).isEqualTo(TokenHasher.sha256Hex(renewed.refreshToken))
        assertThat(rows[0].rotatedAt).isNotNull()
        assertThat(rows[1].tokenHash).isEqualTo(otherHash)
        clock.now = clock.now.plusSeconds(31)
        assertThatThrownBy { service.reissue(first.refreshToken) }.isInstanceOf(UnauthorizedException::class.java)
        assertThat(service.reissue(other.refreshToken).accessToken).isNotBlank()
    }

    @Test
    fun `두 탭이 같은 옛 refresh 로 거의 동시에 재발급하면 둘 다 같은 후속 토큰을 받는다`() {
        val auth = login()

        val tabA = service.reissue(auth.refreshToken)
        clock.now = clock.now.plusSeconds(5)
        val tabB = service.reissue(auth.refreshToken)

        assertThat(tabB.refreshToken).isEqualTo(tabA.refreshToken)
        assertThat(tabB.accessToken).isNotBlank()
        // 세션 행은 하나뿐이고 후속 토큰으로 계속 이어진다
        assertThat(rows).hasSize(1)
        assertThat(service.reissue(tabB.refreshToken).accessToken).isNotBlank()
    }

    @Test
    fun `유예 안이라도 후속 세션이 로그아웃으로 지워졌으면 옛 refresh 는 401`() {
        val auth = login()
        val renewed = service.reissue(auth.refreshToken)
        service.logout(renewed.refreshToken)

        assertThatThrownBy { service.reissue(auth.refreshToken) }.isInstanceOf(UnauthorizedException::class.java)
    }

    @Test
    fun `access 토큰을 refresh 로 보내면 401`() {
        val auth = login()
        assertThatThrownBy { service.reissue(auth.accessToken) }.isInstanceOf(UnauthorizedException::class.java)
    }

    @Test
    fun `탈퇴한 계정은 401 이고 토큰 행은 조회하지 않는다`() {
        val auth = login()
        me.deletedAt = LocalDateTime.now()

        assertThatThrownBy { service.reissue(auth.refreshToken) }.isInstanceOf(UnauthorizedException::class.java)
        verify(refreshTokenRepo, never()).findByTokenHashForUpdate(anyString())
    }

    @Test
    fun `탈퇴로 이메일이 바뀌어 계정을 찾을 수 없어도 404 가 아니라 401`() {
        val auth = login()
        `when`(userRepository.findByEmail("star@gmail.com")).thenReturn(Optional.empty())

        assertThatThrownBy { service.reissue(auth.refreshToken) }.isInstanceOf(UnauthorizedException::class.java)
        verify(refreshTokenRepo, never()).findByTokenHashForUpdate(anyString())
    }

    @Test
    fun `폐기됐거나 만료된 행이면 401`() {
        val revoked = login()
        rows[0].revokedAt = LocalDateTime.now()
        assertThatThrownBy { service.reissue(revoked.refreshToken) }.isInstanceOf(UnauthorizedException::class.java)

        val expired = login()
        rows.last().expiresAt = LocalDateTime.now().minusSeconds(1)
        assertThatThrownBy { service.reissue(expired.refreshToken) }.isInstanceOf(UnauthorizedException::class.java)
    }

    @Test
    fun `다른 사용자의 세션 행이면 401`() {
        val auth = login()
        val stranger = User(id = 99, email = "x@test.com", passwordHash = "h", name = "x", phone = "010")
        rows[0] = RefreshToken(user = stranger, tokenHash = rows[0].tokenHash, expiresAt = rows[0].expiresAt)

        assertThatThrownBy { service.reissue(auth.refreshToken) }.isInstanceOf(UnauthorizedException::class.java)
    }

    @Test
    fun `로그아웃은 현재 기기 세션만 지우고, 토큰이 없으면 모든 세션을 지운다`() {
        val pc = login()
        val phone = login()

        service.logout(pc.refreshToken)
        assertThat(rows.map { it.tokenHash }).containsExactly(TokenHasher.sha256Hex(phone.refreshToken))
        verify(refreshTokenRepo, never()).deleteByUserId(42)

        service.logout(null)
        verify(refreshTokenRepo).deleteByUserId(42)
    }

    @Test
    fun `세션이 상한을 넘으면 가장 오래된 세션부터 끝낸다`() {
        val oldest = login()
        repeat(10) { login() }

        assertThat(rows).hasSize(10)
        assertThat(rows.map { it.tokenHash }).doesNotContain(TokenHasher.sha256Hex(oldest.refreshToken))
        // 엔티티를 하나씩 지우지 않고 id 로 한 번에 지운다(동시 로그인 StaleStateException 방지)
        verify(refreshTokenRepo, never()).deleteAll(org.mockito.ArgumentMatchers.anyIterable())
        verify(refreshTokenRepo, org.mockito.Mockito.atLeastOnce())
            .deleteInactiveByUserId(org.mockito.ArgumentMatchers.eq(42L), any(LocalDateTime::class.java) ?: LocalDateTime.MIN)
    }

    @Test
    fun `로그인·재발급·유예 재발급의 access 토큰에는 잠금 읽기로 가져온 지금의 토큰 버전과 계정 id 가 들어간다`() {
        // 엔티티에 남은 값(트랜잭션 시작 때 읽은 값)이 아니라 잠금 읽기 결과를 써야 한다
        me.tokenVersion = 0
        `when`(userRepository.lockTokenVersion(42)).thenReturn(3)
        val auth = login()
        assertThat(jwt.extractTokenVersion(auth.accessToken)).isEqualTo(3)
        assertThat(jwt.extractUserId(auth.accessToken)).isEqualTo(42L)

        `when`(userRepository.lockTokenVersion(42)).thenReturn(4) // 다른 기기에서 로그아웃해 버전이 올라간 뒤의 재발급
        val renewed = service.reissue(auth.refreshToken)
        assertThat(jwt.extractTokenVersion(renewed.accessToken)).isEqualTo(4)
        assertThat(jwt.extractUserId(renewed.accessToken)).isEqualTo(42L)

        `when`(userRepository.lockTokenVersion(42)).thenReturn(5) // 같은 옛 토큰으로 다른 탭이 유예 안에 재발급
        val grace = service.reissue(auth.refreshToken)
        assertThat(grace.refreshToken).isEqualTo(renewed.refreshToken)
        assertThat(jwt.extractTokenVersion(grace.accessToken)).isEqualTo(5)
        verify(userRepository, org.mockito.Mockito.times(3)).lockTokenVersion(42)
    }

    @Test
    fun `로그아웃은 refresh 의 세션 식별자(fid)로 지워, 제시한 토큰이 여러 번 회전된 뒤여도 그 세션이 끝난다`() {
        val pc = login()
        val phone = login()
        val first = service.reissue(pc.refreshToken)
        clock.now = clock.now.plusSeconds(60) // 회전 유예(메모리 기록)가 지난 뒤
        val second = service.reissue(first.refreshToken)
        // 회전해도 fid 는 그대로
        assertThat(jwt.extractFamilyIdOrNull(second.refreshToken)).isEqualTo(jwt.extractFamilyIdOrNull(pc.refreshToken)).isNotNull()

        service.logout(pc.refreshToken) // 로그아웃은 두 번 회전되기 전의 토큰을 들고 옴

        assertThat(rows.map { it.tokenHash }).containsExactly(TokenHasher.sha256Hex(phone.refreshToken))
        assertThatThrownBy { service.reissue(second.refreshToken) }.isInstanceOf(UnauthorizedException::class.java)
    }

    @Test
    fun `잠금 순서는 어디서나 사용자 행 다음 세션 행이다(재발급·로그아웃·로그인·비밀번호 변경)`() {
        val auth = login()
        val loginOrder = org.mockito.Mockito.inOrder(userRepository, refreshTokenRepo)
        loginOrder.verify(userRepository).updateLastLoginAt(anyLong(), any(LocalDateTime::class.java) ?: LocalDateTime.MIN, anyString())
        loginOrder.verify(userRepository).lockTokenVersion(42)
        loginOrder.verify(refreshTokenRepo).deleteInactiveByUserId(anyLong(), any(LocalDateTime::class.java) ?: LocalDateTime.MIN)

        org.mockito.Mockito.clearInvocations(userRepository, refreshTokenRepo)
        service.reissue(auth.refreshToken)
        val reissueOrder = org.mockito.Mockito.inOrder(userRepository, refreshTokenRepo)
        reissueOrder.verify(userRepository).lockTokenVersion(42)
        reissueOrder.verify(refreshTokenRepo).findByTokenHashForUpdate(anyString())

        org.mockito.Mockito.clearInvocations(userRepository, refreshTokenRepo)
        service.logout(null)
        val logoutOrder = org.mockito.Mockito.inOrder(userRepository, refreshTokenRepo)
        logoutOrder.verify(userRepository).bumpTokenVersion(42)
        logoutOrder.verify(refreshTokenRepo).deleteByUserId(42)

        org.mockito.Mockito.clearInvocations(userRepository, refreshTokenRepo)
        `when`(passwordEncoder.matches("Current1!", "hash")).thenReturn(true)
        `when`(passwordEncoder.encode("Abcd1234-")).thenReturn("newhash")
        service.changePassword(com.project.byeoldori.user.dto.ChangePasswordRequest("Current1!", "Abcd1234-", "Abcd1234-"))
        val pwOrder = org.mockito.Mockito.inOrder(userRepository, refreshTokenRepo)
        pwOrder.verify(userRepository).bumpTokenVersion(42)
        pwOrder.verify(refreshTokenRepo).deleteByUserId(42)
        me.passwordHash = "hash"
    }

    @Test
    fun `로그아웃은 한 기기든 전체든 토큰 버전을 올린다`() {
        val pc = login()
        service.logout(pc.refreshToken)
        verify(userRepository).bumpTokenVersion(42)

        service.logout(null)
        verify(userRepository, org.mockito.Mockito.times(2)).bumpTokenVersion(42)
    }

    @Test
    fun `같은 초에 두 번 발급해도 refresh 토큰이 서로 다르다(jti)`() {
        assertThat(jwt.generateRefreshToken("a@b.c")).isNotEqualTo(jwt.generateRefreshToken("a@b.c"))
    }
}
