package com.project.byeoldori.user.service

import com.project.byeoldori.common.exception.ConflictException
import com.project.byeoldori.common.exception.UnauthorizedException
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.security.CurrentUserResolver
import com.project.byeoldori.security.JwtUtil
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
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import java.util.Optional

/**
 * 소셜 로그인: 제공자 호출(토큰 교환·사용자 정보)은 트랜잭션 밖에서, 계정 찾기·만들기와 토큰 발급만 트랜잭션 안에서 한다.
 * 응답과 오류(401·409)는 예전과 같아야 하고, 같은 계정의 첫 로그인이 동시에 와서 UNIQUE 에 걸리면 먼저 만들어진 계정으로 로그인한다.
 * 제공자는 실제 WebClient 에 가짜 응답 함수를 붙여 흉내 낸다.
 */
class OAuthLoginTransactionTest {

    private val tx = NoopTransactionManager()
    private val userRepository = mock(UserRepository::class.java)
    private val refreshTokenRepo = mock(RefreshTokenRepository::class.java)
    private val jwt = JwtUtil("test-secret-key-for-unit-tests-1234567890", 3_600_000, 1_209_600_000)

    // 제공자 호출을 기록한다: (메서드 URL, 호출 시점에 트랜잭션 안이었는지)
    private val calls = mutableListOf<Pair<String, Boolean>>()
    @Volatile private var tokenStatus = HttpStatus.OK
    @Volatile private var userInfoJson = """{"id":"g-1","email":"new@test.com","name":"새사용자","verified_email":true}"""

    private val web = WebClient.builder().exchangeFunction { req ->
        calls += "${req.method()} ${req.url()}" to tx.active
        val (status, body) = when {
            req.method() == HttpMethod.POST -> tokenStatus to (if (tokenStatus.isError) """{"error":"invalid_grant"}""" else """{"access_token":"provider-at"}""")
            else -> HttpStatus.OK to userInfoJson
        }
        Mono.just(ClientResponse.create(status).header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE).body(body).build())
    }.build()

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
        passwordEncoder = mock(PasswordEncoder::class.java),
        jwt = jwt,
        emailService = mock(EmailService::class.java),
        cachedUserLookupService = mock(CachedUserLookupService::class.java),
        passwordResetTokenRepo = mock(PasswordResetTokenRepository::class.java),
        accountDataPurgeService = mock(AccountDataPurgeService::class.java),
        oauthWebClient = web,
        transactionManager = tx,
    )

    // 저장 시점에 트랜잭션 안이었는지 기록
    private val savedInTx = mutableListOf<Boolean>()

    @BeforeEach
    fun setUp() {
        // 로그인 시각 갱신은 확인한 비밀번호 해시가 그대로일 때만 1(UserRepository.updateLastLoginAt)
        `when`(userRepository.updateLastLoginAt(org.mockito.ArgumentMatchers.anyLong(), any(java.time.LocalDateTime::class.java) ?: java.time.LocalDateTime.MIN, anyString())).thenReturn(1)
        `when`(userRepository.findByEmail(anyString())).thenReturn(Optional.empty())
        `when`(userRepository.save(any(User::class.java))).thenAnswer { savedInTx += tx.active; it.getArgument(0) }
        `when`(refreshTokenRepo.save(any(RefreshToken::class.java))).thenAnswer { savedInTx += tx.active; it.getArgument(0) }
    }

    @Test
    fun `제공자 호출은 트랜잭션 밖, 계정 저장과 토큰 발급은 트랜잭션 안에서 한 번에 한다`() {
        val res = service.loginWithGoogle("code", "https://byeoldori.com/auth/callback")

        assertThat(calls).hasSize(2)
        assertThat(calls.map { it.second }).containsOnly(false)            // 두 외부 호출 모두 트랜잭션 밖
        assertThat(savedInTx).isNotEmpty.containsOnly(true)                // 사용자·refresh 저장은 트랜잭션 안
        assertThat(tx.begun).isEqualTo(1)
        assertThat(tx.committed).isEqualTo(1)
        assertThat(tx.rolledBack).isZero()
        // 응답 형식은 예전과 같다(우리 서버가 발급한 access/refresh, 만료 시각)
        assertThat(jwt.isTokenType(res.accessToken, "access")).isTrue()
        assertThat(jwt.isTokenType(res.refreshToken, "refresh")).isTrue()
        assertThat(jwt.extractEmail(res.accessToken)).isEqualTo("new@test.com")
    }

    @Test
    fun `제공자가 토큰 교환을 거절하면 예전처럼 401 이고 트랜잭션은 열지 않는다`() {
        tokenStatus = HttpStatus.BAD_REQUEST

        assertThatThrownBy { service.loginWithGoogle("bad", "https://byeoldori.com/auth/callback") }
            .isInstanceOf(UnauthorizedException::class.java)
            .hasMessageContaining("OAuth 토큰 교환 실패")
        assertThat(tx.begun).isZero()
    }

    @Test
    fun `사용자 정보에 id 가 없으면 예전처럼 401 이고 트랜잭션은 열지 않는다`() {
        userInfoJson = """{"email":"new@test.com"}"""

        assertThatThrownBy { service.loginWithGoogle("code", "https://byeoldori.com/auth/callback") }
            .isInstanceOf(UnauthorizedException::class.java)
        assertThat(tx.begun).isZero()
    }

    @Test
    fun `제공자 오류 본문은 응답 메시지와 로그에 들어가지 않고, 로그에는 제공자와 상태 코드만 남는다`() {
        tokenStatus = HttpStatus.BAD_REQUEST
        val logger = org.slf4j.LoggerFactory.getLogger(UserService::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            assertThatThrownBy { service.loginWithGoogle("bad", "https://byeoldori.com/auth/callback") }
                .isInstanceOf(UnauthorizedException::class.java)
                .hasMessage("OAuth 토큰 교환 실패")
        } finally {
            logger.detachAppender(appender)
        }
        val logs = appender.list.map { it.formattedMessage }
        assertThat(logs).noneMatch { it.contains("invalid_grant") }
        assertThat(logs).anyMatch { it.contains("oauth2.googleapis.com") && it.contains("400") }
    }

    @Test
    fun `다른 방식으로 가입된 이메일이면 예전처럼 409 이고 트랜잭션은 롤백된다`() {
        val kakaoUser = User(id = 5, email = "new@test.com", passwordHash = "x", name = "기존", phone = "").apply { provider = "kakao"; providerId = "k-9" }
        `when`(userRepository.findByEmail("new@test.com")).thenReturn(Optional.of(kakaoUser))

        assertThatThrownBy { service.loginWithGoogle("code", "https://byeoldori.com/auth/callback") }
            .isInstanceOf(ConflictException::class.java)
        assertThat(tx.begun).isEqualTo(1)
        assertThat(tx.rolledBack).isEqualTo(1)
    }

    @Test
    fun `같은 계정의 첫 로그인이 동시에 와서 UNIQUE 에 걸리면 먼저 만들어진 계정으로 로그인한다`() {
        val created = User(id = 77, email = "new@test.com", passwordHash = "OAUTH2:google:g-1", name = "새사용자", phone = "")
            .apply { provider = "google"; providerId = "g-1" }
        // 첫 시도: 아직 없음 → 저장에서 UNIQUE 충돌. 다시 시도: 다른 요청이 만든 계정이 보인다
        `when`(userRepository.findByProviderAndProviderId("google", "g-1")).thenReturn(null, created)
        `when`(userRepository.save(any(User::class.java))).thenThrow(DataIntegrityViolationException("Duplicate entry for key email"))

        val res = service.loginWithGoogle("code", "https://byeoldori.com/auth/callback")

        assertThat(jwt.extractEmail(res.accessToken)).isEqualTo("new@test.com")
        assertThat(tx.begun).isEqualTo(2)
        assertThat(tx.rolledBack).isEqualTo(1)
        assertThat(tx.committed).isEqualTo(1)
        assertThat(calls).hasSize(2)                                        // 제공자는 다시 부르지 않는다(인가 코드는 한 번만 쓸 수 있음)
    }

    @Test
    fun `UNIQUE 충돌 뒤에도 계정을 찾지 못하면(다른 이유의 충돌) 원래 예외를 그대로 던진다`() {
        `when`(userRepository.findByProviderAndProviderId("google", "g-1")).thenReturn(null)
        `when`(userRepository.save(any(User::class.java))).thenThrow(DataIntegrityViolationException("Duplicate entry for key nickname"))

        assertThatThrownBy { service.loginWithGoogle("code", "https://byeoldori.com/auth/callback") }
            .isInstanceOf(DataIntegrityViolationException::class.java)
        assertThat(tx.rolledBack).isEqualTo(2)
    }

    @Test
    fun `DB 단계가 다른 이유로 실패하면 롤백하고 다시 시도하지 않는다`() {
        `when`(userRepository.save(any(User::class.java))).thenThrow(IllegalStateException("db down"))

        assertThatThrownBy { service.loginWithGoogle("code", "https://byeoldori.com/auth/callback") }
            .isInstanceOf(IllegalStateException::class.java)
        assertThat(tx.begun).isEqualTo(1)
        assertThat(tx.rolledBack).isEqualTo(1)
    }

    @Test
    fun `카카오·네이버도 같은 방식이다`() {
        userInfoJson = """{"id":"k-1","kakao_account":{"email":"k@test.com","is_email_verified":true},"properties":{"nickname":"카"}}"""
        assertThat(jwt.extractEmail(service.loginWithKakao("code", "https://byeoldori.com/auth/callback").accessToken)).isEqualTo("k@test.com")

        userInfoJson = """{"response":{"id":"n-1","email":"n@test.com","nickname":"네"}}"""
        assertThat(jwt.extractEmail(service.loginWithNaver("code", "https://byeoldori.com/auth/callback").accessToken)).isEqualTo("n@test.com")

        assertThat(calls.map { it.second }).containsOnly(false)
        assertThat(tx.committed).isEqualTo(2)
    }
}
