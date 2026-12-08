package com.project.byeoldori.user.service

import com.project.byeoldori.common.cache.PublicListCache
import com.project.byeoldori.common.exception.*
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.security.CurrentUserResolver
import com.project.byeoldori.security.JwtUtil
import com.project.byeoldori.user.config.blockForOAuth
import com.project.byeoldori.user.dto.*
import com.project.byeoldori.user.entity.EmailVerificationToken
import com.project.byeoldori.user.entity.PasswordResetToken
import com.project.byeoldori.user.entity.RefreshToken
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.*
import com.project.byeoldori.user.utils.DeletedAccount
import com.project.byeoldori.user.utils.EmailMasker
import com.project.byeoldori.user.utils.NicknameRules
import com.project.byeoldori.user.utils.PasswordValidator
import com.project.byeoldori.user.utils.PhoneNormalizer
import com.project.byeoldori.user.utils.TokenHasher
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import java.net.URI
import java.time.LocalDateTime
import java.util.UUID

@Service
class UserService(
    @Value("\${storage.public-base-url}") private val publicBaseUrl: String,
    @Value("\${google.client-id}") private val googleClientId: String,
    @Value("\${google.client-secret}") private val googleClientSecret: String,
    @Value("\${kakao.client-id}") private val kakaoClientId: String,
    @Value("\${kakao.client-secret}") private val kakaoClientSecret: String,
    @Value("\${naver.client-id}") private val naverClientId: String,
    @Value("\${naver.client-secret}") private val naverClientSecret: String,
    private val currentUserResolver: CurrentUserResolver,
    private val storage: StorageService,
    private val userRepository: UserRepository,
    private val emailTokenRepo: EmailVerificationTokenRepository,
    private val refreshTokenRepo: RefreshTokenRepository,
    private val passwordEncoder: PasswordEncoder,
    private val jwt: JwtUtil,
    private val emailService: EmailService,
    private val cachedUserLookupService: CachedUserLookupService,
    private val passwordResetTokenRepo: PasswordResetTokenRepository,
    private val accountDataPurgeService: AccountDataPurgeService,
    @Qualifier("oauthWebClient") private val oauthWebClient: WebClient,
    transactionManager: PlatformTransactionManager,
    private val rotationGrace: RefreshRotationGrace = RefreshRotationGrace(),
    // 운영에서는 MailDispatcher 빈(커밋 후 별도 스레드)이 주입된다. 직접 만드는 단위 테스트는 호출 스레드에서 바로 보낸다.
    private val mailDispatcher: MailDispatcher = MailDispatcher { it.run() },
    // 닉네임은 비로그인 목록 캐시에도 들어 있다(바꾸거나 탈퇴하면 커밋 뒤에 비운다)
    private val listCache: PublicListCache = PublicListCache.NONE,
) {

    // 소셜 로그인은 외부 호출(토큰 교환·사용자 정보, 호출당 최대 10초)을 트랜잭션 밖에서 하고 DB 단계만 이 템플릿으로 묶는다
    private val txTemplate = TransactionTemplate(transactionManager)

    private val log = LoggerFactory.getLogger(UserService::class.java)
    private val zone = java.time.ZoneId.systemDefault()

    @Transactional
    fun signup(req: SignupRequestDto) {
        if (req.password != req.passwordConfirm) throw InvalidInputException(ErrorCode.PASSWORD_MISMATCH.message)
        if (!PasswordValidator.isValid(req.password)) throw InvalidInputException(ErrorCode.INVALID_PASSWORD_FORMAT.message)
        // 내부 전용 도메인(탈퇴 계정 자리표시자·이메일 없는 소셜 계정)은 가입 이메일로 쓸 수 없다
        val emailDomain = req.email.substringAfterLast('@').lowercase()
        if (emailDomain == DeletedAccount.EMAIL_DOMAIN || emailDomain == NO_EMAIL_DOMAIN) {
            throw InvalidInputException("사용할 수 없는 이메일입니다.")
        }
        val existing = userRepository.findByEmail(req.email).orElse(null)
        if (existing != null && !isAbandonedSignup(existing)) throw ConflictException(ErrorCode.EMAIL_ALREADY_EXISTS)
        val nickname = NicknameRules.normalize(req.nickname)
        if (nickname != null && nickname != existing?.nickname) validateNewNickname(nickname)

        val user = if (existing != null) {
            // 인증 링크가 모두 만료된 채 버려진 가입 → 새 가입 정보로 덮어쓰고 인증 메일을 다시 보낸다.
            // (그대로 두면 이메일 주인이 영영 가입하지 못하고, 남의 이메일을 미인증 가입으로 영구 선점할 수 있다)
            // 같은 이메일 가입이 동시에 들어와도 한쪽만 덮어쓰도록, 읽은 비밀번호 해시가 그대로일 때만 바꾸는 조건부 UPDATE 로 한다.
            // 토큰 삭제·메일 발송보다 먼저 해야 진 쪽이 상대의 인증 링크를 지우지 않는다. 생년월일은 더는 저장하지 않는다.
            val updated = userRepository.overwriteAbandonedSignup(
                id = existing.id,
                expectedHash = existing.passwordHash,
                newHash = passwordEncoder.encode(req.password),
                name = req.name,
                phone = req.phone,
                nickname = nickname,
            )
            if (updated == 0) throw ConflictException(ErrorCode.EMAIL_ALREADY_EXISTS)
            emailTokenRepo.deleteAllByUserId(existing.id)
            existing
        } else {
            userRepository.save(
                User(
                    email = req.email,
                    passwordHash = passwordEncoder.encode(req.password),
                    name = req.name,
                    phone = req.phone,
                    nickname = nickname
                )
            )
        }

        val token = emailTokenRepo.save(EmailVerificationToken(user = user))
        // 커밋 뒤 별도 스레드에서 보낸다(SMTP 동안 DB 커넥션을 쥐지 않게). 실패하면 재발송 API 로 다시 받는다
        val to = user.email
        mailDispatcher.sendAfterCommit("가입 인증") { emailService.sendEmailVerification(to, token.id) }
    }

    // 이메일 인증을 끝내지 못했고 쓸 수 있는 인증 링크도 남지 않은 로컬 가입인지.
    // 한 번도 로그인하지 않은(=글·댓글 등이 없을) 계정만 해당한다. 링크가 살아 있는 동안(24시간)은 덮어쓰지 않는다.
    private fun isAbandonedSignup(user: User): Boolean =
        user.provider == null &&
            !user.emailVerified &&
            user.deletedAt == null &&
            user.lastLoginAt == null &&
            !emailTokenRepo.existsUsableByUserId(user.id, LocalDateTime.now())

    @Transactional
    fun verifyEmail(tokenId: String) {
        val token = emailTokenRepo.findByIdAndUsedAtIsNull(tokenId)
            .orElseThrow { InvalidInputException(ErrorCode.INVALID_TOKEN.message) }
        if (!token.isUsable()) throw InvalidInputException("토큰이 만료되었습니다.")

        token.usedAt = LocalDateTime.now()
        token.user.emailVerified = true
    }

    /**
     * 인증 메일을 다시 보낸다. 계정이 있는지 드러나지 않게 호출부는 항상 같은 응답을 준다.
     * 대상: 탈퇴하지 않은 미인증 로컬(이메일) 가입만. 60초 안에 이미 보냈으면 조용히 넘어간다(연타·메일 폭탄 방지).
     * 예전 링크는 지우고 새 링크(24시간)를 보낸다. 메일 발송 실패도 밖으로 드러내지 않는다(500 으로 존재가 새지 않게).
     */
    @Transactional
    fun resendVerificationEmail(email: String) {
        val user = userRepository.findByEmail(email.trim()).orElse(null) ?: return
        if (user.provider != null || user.emailVerified || user.deletedAt != null) return
        val recentThreshold = LocalDateTime.now()
            .plusHours(EmailVerificationToken.VALID_HOURS)
            .minusSeconds(RESEND_INTERVAL_SECONDS)
        if (emailTokenRepo.existsUnusedExpiringAfter(user.id, recentThreshold)) return

        emailTokenRepo.deleteAllByUserId(user.id)
        val token = emailTokenRepo.save(EmailVerificationToken(user = user))
        // 커밋 뒤 별도 스레드에서 보낸다. 발송 실패는 MailDispatcher 가 WARN 으로만 남겨 응답에 드러나지 않는다
        val to = user.email
        mailDispatcher.sendAfterCommit("인증 재발송") { emailService.sendEmailVerification(to, token.id) }
    }

    @Transactional(readOnly = true)
    fun findEmailsByNameAndPhone(name: String, phone: String): List<String> {
        // 인증 없이 이름+전화번호만으로 호출되므로 이메일 원문 대신 마스킹한 값을 돌려준다
        // 전화번호는 가입 때 입력한 그대로 저장돼 있어(010-1234-5678 / 01012345678) 원문 비교로는 찾지 못했다.
        // 비밀번호 재설정과 같이 숫자만 남겨 비교한다. 비교할 숫자가 없으면 아무것도 돌려주지 않는다.
        val wanted = PhoneNormalizer.normalize(phone)
        if (wanted.isEmpty()) return emptyList()
        return userRepository.findAllByName(name.trim())
            .filter { it.deletedAt == null && PhoneNormalizer.normalize(it.phone) == wanted }
            .map { EmailMasker.mask(it.email) }
    }

    @Transactional
    fun login(req: LoginRequestDto): AuthResponseDto {
        // 미가입·탈퇴·비밀번호 오류는 같은 상태코드(400)와 메시지로 응답해 계정 존재 여부를 드러내지 않는다
        val user = userRepository.findByEmail(req.email).orElse(null)
            ?.takeIf { it.deletedAt == null }
            ?: throw InvalidInputException(LOGIN_FAILED_MESSAGE)

        // 비밀번호를 먼저 확인해야 비밀번호를 모르는 사람에게 소셜 연동·인증 여부 같은 계정 정보가 새지 않는다.
        // (소셜 전용 계정의 비밀번호는 아무도 모르는 값이라 항상 여기서 같은 메시지로 실패한다)
        if (!passwordEncoder.matches(req.password, user.passwordHash)) {
            throw InvalidInputException(LOGIN_FAILED_MESSAGE)
        }
        // 비밀번호가 맞는 사람에게만 소셜 연동 안내를 준다
        if (user.provider != null) {
            throw ConflictException(ErrorCode.LOGIN_METHOD_MISMATCH, "${user.provider} 계정입니다. ${user.provider}으로 로그인해주세요.")
        }
        if (!user.emailVerified) throw ForbiddenException(ErrorCode.EMAIL_NOT_VERIFIED.message)

        return issueTokensAndGetResponse(user)
    }

    @Transactional
    fun reissue(refreshToken: String): AuthResponseDto {
        if (!jwt.validateToken(refreshToken) || !jwt.isTokenType(refreshToken, "refresh")) {
            throw UnauthorizedException(ErrorCode.INVALID_TOKEN.message)
        }
        val email = jwt.extractEmail(refreshToken)
        // 탈퇴하면 email 이 자리표시자로 바뀌어 옛 refresh 의 subject 로는 찾을 수 없다. 이때도 404 가 아니라 401 로 답해
        // 클라이언트가 로그아웃 신호로 받게 한다.
        val user = userRepository.findByEmail(email)
            .orElseThrow { UnauthorizedException("탈퇴했거나 없는 계정입니다.") }
        if (user.deletedAt != null) throw UnauthorizedException("탈퇴한 계정입니다.")

        // 잠금 순서는 어디서나 사용자 행 → 세션 행이다(로그인·로그아웃·비밀번호 변경·탈퇴와 같은 순서라 서로 기다리다 교착되지 않는다).
        // 사용자 행을 잠금 읽기로 먼저 잡아 토큰 버전을 가져온다(그사이 커밋된 다른 기기 로그아웃을 반영).
        val tokenVersion = userRepository.lockTokenVersion(user.id)

        // 기기(세션)마다 행이 따로 있으므로 제시된 토큰의 해시로 그 행만 찾는다.
        // 이미 회전된 옛 토큰·로그아웃된 토큰은 행이 없어 거부된다.
        val oldHash = TokenHasher.sha256Hex(refreshToken)
        val stored = refreshTokenRepo.findByTokenHashForUpdate(oldHash)
            .orElse(null)
            ?.takeIf { it.user.id == user.id }
            ?: return reissueWithinGrace(oldHash, user, email, tokenVersion)

        if (!stored.isActive()) throw UnauthorizedException("리프레시 토큰이 만료되었거나 폐기되었습니다.")

        val newAccess = jwt.generateAccessToken(email, tokenVersion, user.id)
        // 회전해도 세션 식별자(fid)는 그대로 이어 준다(로그아웃이 회전 전 토큰을 들고 와도 이 세션을 찾게)
        val familyId = stored.familyId ?: UUID.randomUUID().toString().also { stored.familyId = it }
        val newRefresh = jwt.generateRefreshToken(email, familyId)

        stored.tokenHash = TokenHasher.sha256Hex(newRefresh)
        stored.expiresAt = jwt.extractExpiration(newRefresh)
        stored.rotatedAt = LocalDateTime.now()
        // 같은 브라우저의 다른 탭이 방금 그 옛 토큰으로 동시에 재발급하면 이 새 토큰을 그대로 받게 한다
        rotationGrace.remember(oldHash, newRefresh, user.id)

        return AuthResponseDto.of(
            newAccess, newRefresh,
            jwt.extractExpiration(newAccess).atZone(zone).toInstant(),
            jwt.extractExpiration(newRefresh).atZone(zone).toInstant()
        )
    }

    // 방금 회전된 옛 토큰(유예 30초 안): 다른 탭이 이미 받은 후속 토큰의 세션이 살아 있으면 같은 후속 토큰을 돌려준다(멱등).
    // 그 세션이 지워졌거나(로그아웃·비밀번호 변경) 유예가 지났으면 예전처럼 401.
    private fun reissueWithinGrace(oldHash: String, user: User, email: String, tokenVersion: Int): AuthResponseDto {
        val successor = rotationGrace.successorOf(oldHash, user.id)
            ?: throw UnauthorizedException("리프레시 토큰이 일치하지 않습니다.")
        val successorRow = refreshTokenRepo.findByTokenHashForUpdate(TokenHasher.sha256Hex(successor))
            .orElse(null)
            ?.takeIf { it.user.id == user.id && it.isActive() }
            ?: throw UnauthorizedException("리프레시 토큰이 일치하지 않습니다.")
        val newAccess = jwt.generateAccessToken(email, tokenVersion, user.id)
        return AuthResponseDto.of(
            newAccess, successor,
            jwt.extractExpiration(newAccess).atZone(zone).toInstant(),
            successorRow.expiresAt.atZone(zone).toInstant()
        )
    }

    // refreshToken 이 있으면 그 기기의 세션만 끝내고, 없으면(토큰을 보내지 않는 클라이언트) 모든 세션을 끝낸다.
    // 어느 쪽이든 토큰 버전을 올려 지금까지 발급된 access 토큰을 끊는다. 다른 기기는 다음 요청에서 401 을 받고
    // 자기 refresh 로 새 access 토큰을 받는다(세션이 남아 있으므로 로그아웃되지 않는다).
    //
    // 한 기기 로그아웃은 refresh 토큰의 fid(세션 고정 식별자)로 그 세션을 지운다. 회전해도 fid 는 같으므로, 로그아웃과 재발급이
    // 겹쳐 제시한 토큰이 이미 (몇 번이고) 회전됐어도 이어진 세션이 지워진다. fid 가 없는 예전 refresh 토큰은 해시로 지운다.
    // 잠금 순서: 사용자 행(토큰 버전 올리기) → 세션 행.
    @Transactional
    fun logout(refreshToken: String? = null) {
        val user = currentUserResolver.getUser()
        userRepository.bumpTokenVersion(user.id)
        if (refreshToken.isNullOrBlank()) {
            refreshTokenRepo.deleteByUserId(user.id)
        } else {
            val familyId = jwt.extractFamilyIdOrNull(refreshToken)
            val deleted = familyId?.let { refreshTokenRepo.deleteByUserIdAndFamilyId(user.id, it) } ?: 0
            if (deleted == 0) refreshTokenRepo.deleteByUserIdAndTokenHash(user.id, TokenHasher.sha256Hex(refreshToken))
        }
        cachedUserLookupService.evictByEmail(user.email)
    }

    @Transactional
    fun resetPasswordByIdentity(req: PasswordResetRequestDto) {
        val user = userRepository.findByEmail(req.email)
            .orElseThrow { NotFoundException(ErrorCode.ACCOUNT_INFO_MISMATCH) }

        val nameMatches = user.name.trim().equals(req.name.trim(), ignoreCase = true)
        val phoneMatches = PhoneNormalizer.normalize(user.phone) == PhoneNormalizer.normalize(req.phone)
        if (!nameMatches || !phoneMatches) {
            throw NotFoundException(ErrorCode.ACCOUNT_INFO_MISMATCH)
        }

        passwordResetTokenRepo.deleteAllByUserId(user.id)
        val resetToken = passwordResetTokenRepo.save(PasswordResetToken(user = user))

        // 메일은 토큰이 커밋된 뒤 별도 스레드에서 보낸다(SMTP 대기 동안 DB 커넥션을 쥐지 않고, 롤백되면 쓸 수 없는 링크가 나가지 않게).
        // 발송 실패는 WARN 으로만 남는다(다시 요청하면 새 토큰으로 바뀐다).
        val to = user.email
        val name = user.name
        mailDispatcher.sendAfterCommit("비밀번호 재설정") { emailService.sendPasswordResetLink(to = to, name = name, token = resetToken.id) }
    }

    @Transactional
    fun confirmPasswordReset(req: PasswordResetConfirmDto) {
        if (req.newPassword != req.confirmNewPassword) {
            throw InvalidInputException(ErrorCode.PASSWORD_MISMATCH.message)
        }
        if (!PasswordValidator.isValid(req.newPassword)) {
            throw InvalidInputException(ErrorCode.INVALID_PASSWORD_FORMAT.message)
        }

        val token = passwordResetTokenRepo.findByIdAndUsedAtIsNull(req.token)
            .orElseThrow { InvalidInputException(ErrorCode.INVALID_TOKEN.message) }
        if (!token.isUsable()) throw InvalidInputException("재설정 링크가 만료되었습니다.")
        // 같은 링크로 요청이 동시에 두 번 오면 둘 다 위 확인을 통과한다 → 조건부 UPDATE 로 먼저 쓴 한 건만 진행한다
        if (passwordResetTokenRepo.consume(token.id, LocalDateTime.now()) == 0) {
            throw InvalidInputException(ErrorCode.INVALID_TOKEN.message)
        }

        token.user.passwordHash = passwordEncoder.encode(req.newPassword)

        // 재설정 전에 발급된 access 토큰(다른 사람이 쓰던 것 포함)도 바로 끊는다. 잠금 순서: 사용자 행 → 세션 행
        userRepository.bumpTokenVersion(token.user.id)
        refreshTokenRepo.deleteByUserId(token.user.id)
        cachedUserLookupService.evictByEmail(token.user.email)
    }

    @Transactional
    fun changePassword(req: ChangePasswordRequest) {
        val user = currentUserResolver.getUser()

        if (!passwordEncoder.matches(req.currentPassword, user.passwordHash)) {
            throw InvalidInputException(ErrorCode.CURRENT_PASSWORD_MISMATCH.message)
        }
        if (req.newPassword != req.confirmNewPassword) {
            throw InvalidInputException(ErrorCode.PASSWORD_MISMATCH.message)
        }
        if (!PasswordValidator.isValid(req.newPassword)) {
            throw InvalidInputException(ErrorCode.INVALID_PASSWORD_FORMAT.message)
        }
        if (passwordEncoder.matches(req.newPassword, user.passwordHash)) {
            throw InvalidInputException(ErrorCode.NEW_PASSWORD_SAME_AS_OLD.message)
        }

        user.passwordHash = passwordEncoder.encode(req.newPassword)
        // 잠금 순서: 사용자 행(비밀번호 저장·토큰 버전) → 세션 행
        userRepository.bumpTokenVersion(user.id)
        refreshTokenRepo.deleteByUserId(user.id)
        cachedUserLookupService.evictByEmail(user.email)
    }

    @Transactional(readOnly = true)
    fun getMe(): UserMeResponseDto {
        val user = currentUserResolver.getUser()
        return UserMeResponseDto.from(user)
    }

    @Transactional
    fun updateMe(req: UserUpdateRequestDto) {
        val user = currentUserResolver.getUser()
        req.nickname?.let { raw ->
            // 빈 닉네임("")을 그대로 저장하면 UNIQUE 충돌(두 번째 사용자부터 500)이 나므로 거부한다
            val nickname = NicknameRules.normalize(raw) ?: throw InvalidInputException("닉네임을 입력해주세요.")
            if (nickname != user.nickname) {
                validateNewNickname(nickname)
                user.nickname = nickname
                listCache.invalidateCommunity()
            }
        }
        // req.birthdate 는 기존 앱 호환을 위해 받기만 하고 저장하지 않는다
        req.phone?.let { user.phone = it }
        cachedUserLookupService.evictByEmail(user.email)
    }

    @Transactional
    fun updateProfileImage(image: MultipartFile): String {
        if (image.isEmpty) throw InvalidInputException("이미지 파일이 비어있습니다.")

        val user = currentUserResolver.getUser()
        val oldUrl = user.profileImageUrl

        val newUrl = storage.storeImage(image)
        user.profileImageUrl = newUrl

        // 이전 파일은 커밋이 성공한 뒤에 지운다. 먼저 지우면 이후 롤백될 때 DB 는 이전 URL 을 가리키는데 파일만 없어진다.
        if (oldUrl != newUrl) deleteOwnProfileImageAfterCommit(oldUrl, "이전 프로필 이미지 삭제 실패")
        return newUrl
    }

    @Transactional
    fun deleteAccount() {
        val user = currentUserResolver.getUser()
        val originalEmail = user.email
        val profileImageUrl = user.profileImageUrl

        // 잠금 순서: 사용자 행(토큰 버전 올리기) → 세션 행
        userRepository.bumpTokenVersion(user.id)
        refreshTokenRepo.deleteByUserId(user.id)
        emailTokenRepo.deleteAllByUserId(user.id)
        passwordResetTokenRepo.deleteAllByUserId(user.id)
        // 본인만 보던 개인 데이터(관측 일정·사진·즐겨찾기 좌표·알림·퀴즈 기록)는 남기지 않고 지운다
        accountDataPurgeService.purgePrivateData(user.id)

        // 소프트 딜리트: PII 익명화 후 삭제 시각 기록 (게시글/댓글은 "탈퇴한 사용자"로 유지)
        // email 은 UNIQUE 라 그대로 두면 같은 이메일로 재가입·소셜 로그인을 영영 못 한다 → 자리표시자로 바꾼다
        user.email = DeletedAccount.tombstoneEmail(user.id)
        user.name = DeletedAccount.ANONYMOUS_NAME
        user.passwordHash = "DELETED"
        user.phone = ""
        user.nickname = null
        user.birthdate = null
        user.profileImageUrl = null
        user.provider = null
        user.providerId = null
        user.emailVerified = false
        user.deletedAt = LocalDateTime.now()
        userRepository.save(user)

        cachedUserLookupService.evictByEmail(originalEmail)
        // 남은 글의 작성자 닉네임이 사라진다 — 비로그인 목록 캐시에 옛 닉네임이 남지 않게 한다
        listCache.invalidateCommunity()
        deleteOwnProfileImageAfterCommit(profileImageUrl)
    }

    // 탈퇴한 사용자의 프로필 사진(얼굴일 수 있는 PII)이 /files 공개 URL 로 계속 열리지 않게 실제 파일도 지운다.
    // 우리 저장소 파일(publicBaseUrl)만 대상(소셜 프로필 사진 같은 외부 URL 은 건드리지 않음),
    // 롤백되면 파일만 사라지지 않도록 커밋이 성공한 뒤에 지운다.
    private fun deleteOwnProfileImageAfterCommit(url: String?, failMessage: String = "탈퇴 회원 프로필 이미지 삭제 실패") {
        if (url.isNullOrBlank() || !url.startsWith(publicBaseUrl.trimEnd('/'))) return
        val delete = {
            try {
                storage.deleteImageByUrl(url)
            } catch (e: Exception) {
                log.warn("{}: {}", failMessage, e.message)
            }
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() = delete()
            })
        } else {
            delete()
        }
    }

    // ─────────────────────────────────────────────────────
    // 소셜 로그인 (Authorization Code Flow)
    // ─────────────────────────────────────────────────────

    fun loginWithGoogle(code: String, redirectUri: String): AuthResponseDto {
        val tokenResponse = exchangeCodeForToken(
            tokenUrl = "https://oauth2.googleapis.com/token",
            clientId = googleClientId,
            clientSecret = googleClientSecret,
            redirectUri = redirectUri,
            code = code
        )
        val accessToken = tokenResponse["access_token"] as? String
            ?: throw UnauthorizedException("Google 토큰 교환 실패")

        val userInfo = fetchUserInfo(
            userInfoUrl = "https://www.googleapis.com/oauth2/v2/userinfo",
            accessToken = accessToken
        )
        val providerId = userInfo["id"]?.toString() ?: throw UnauthorizedException("Google 사용자 정보 조회 실패")
        val email = userInfo["email"]?.toString()?.lowercase() ?: ""
        val name = userInfo["name"]?.toString()
        val picture = userInfo["picture"]?.toString()
        // Google userinfo v2 는 이메일 소유 검증 여부를 verified_email 로 제공
        val emailVerified = toBoolOrNull(userInfo["verified_email"] ?: userInfo["email_verified"])

        return completeOAuthLogin("google", providerId, email, name, picture, emailVerified)
    }

    fun loginWithKakao(code: String, redirectUri: String): AuthResponseDto {
        val tokenResponse = exchangeCodeForToken(
            tokenUrl = "https://kauth.kakao.com/oauth/token",
            clientId = kakaoClientId,
            clientSecret = kakaoClientSecret,
            redirectUri = redirectUri,
            code = code
        )
        val accessToken = tokenResponse["access_token"] as? String
            ?: throw UnauthorizedException("Kakao 토큰 교환 실패")

        val userInfo = fetchUserInfo(
            userInfoUrl = "https://kapi.kakao.com/v2/user/me",
            accessToken = accessToken
        )
        val providerId = userInfo["id"]?.toString() ?: throw UnauthorizedException("Kakao 사용자 정보 조회 실패")

        @Suppress("UNCHECKED_CAST")
        val kakaoAccount = userInfo["kakao_account"] as? Map<String, Any> ?: emptyMap()
        @Suppress("UNCHECKED_CAST")
        val properties = userInfo["properties"] as? Map<String, Any> ?: emptyMap()

        val email = kakaoAccount["email"]?.toString()?.lowercase() ?: ""
        val nickname = properties["nickname"]?.toString()
        // Kakao 는 kakao_account.is_email_verified 로 이메일 소유 검증 여부 제공
        val emailVerified = toBoolOrNull(kakaoAccount["is_email_verified"])

        return completeOAuthLogin("kakao", providerId, email, nickname, null, emailVerified)
    }

    fun loginWithNaver(code: String, redirectUri: String): AuthResponseDto {
        val tokenResponse = exchangeCodeForToken(
            tokenUrl = "https://nid.naver.com/oauth2.0/token",
            clientId = naverClientId,
            clientSecret = naverClientSecret,
            redirectUri = redirectUri,
            code = code
        )
        val accessToken = tokenResponse["access_token"] as? String
            ?: throw UnauthorizedException("Naver 토큰 교환 실패")

        val userInfoResponse = fetchUserInfo(
            userInfoUrl = "https://openapi.naver.com/v1/nid/me",
            accessToken = accessToken
        )

        @Suppress("UNCHECKED_CAST")
        val naverUser = userInfoResponse["response"] as? Map<String, Any>
            ?: throw UnauthorizedException("Naver 사용자 정보 조회 실패")

        val providerId = naverUser["id"]?.toString() ?: throw UnauthorizedException("Naver ID 없음")
        val email = naverUser["email"]?.toString()?.lowercase() ?: ""
        val nickname = naverUser["nickname"]?.toString()
        val picture = naverUser["profile_image"]?.toString()
        // Naver 는 이메일 소유 검증 플래그를 제공하지 않음 → null (로컬 계정 자동 연동 불가)
        return completeOAuthLogin("naver", providerId, email, nickname, picture, null)
    }

    // ─────────────────────────────────────────────────────
    // Private helpers
    // ─────────────────────────────────────────────────────

    private fun exchangeCodeForToken(
        tokenUrl: String,
        clientId: String,
        clientSecret: String,
        redirectUri: String,
        code: String
    ): Map<*, *> {
        val formData = LinkedMultiValueMap<String, String>().apply {
            add("grant_type", "authorization_code")
            add("client_id", clientId)
            add("client_secret", clientSecret)
            add("redirect_uri", redirectUri)
            add("code", code)
        }

        return oauthWebClient
            .post()
            .uri(tokenUrl)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(BodyInserters.fromFormData(formData))
            .retrieve()
            .onStatus({ it.isError }) { res -> providerError(res, tokenUrl, "OAuth 토큰 교환 실패") }
            .bodyToMono(Map::class.java)
            .blockForOAuth() ?: throw UnauthorizedException("OAuth 토큰 교환 응답 없음")
    }

    private fun fetchUserInfo(userInfoUrl: String, accessToken: String): Map<*, *> {
        return oauthWebClient
            .get()
            .uri(userInfoUrl)
            .header("Authorization", "Bearer $accessToken")
            .retrieve()
            .onStatus({ it.isError }) { res -> providerError(res, userInfoUrl, "OAuth 사용자 정보 조회 실패") }
            .bodyToMono(Map::class.java)
            .blockForOAuth() ?: throw UnauthorizedException("OAuth 사용자 정보 응답 없음")
    }

    /**
     * 제공자 오류 응답. 본문(오류 설명·요청 정보)은 클라이언트 응답에도 로그에도 넣지 않고 읽어 버린다.
     * 로그에는 제공자 호스트·단계·상태 코드만 남긴다.
     */
    private fun providerError(res: ClientResponse, url: String, message: String): Mono<Throwable> {
        log.warn("{} (provider={}, status={})", message, URI.create(url).host, res.statusCode().value())
        return res.releaseBody().then(Mono.fromCallable<Throwable> { UnauthorizedException(message) })
    }

    /**
     * 외부 호출이 끝난 뒤 계정 찾기·만들기와 토큰 발급만 짧은 트랜잭션으로 처리한다.
     * 예전에는 loginWithXxx 전체가 트랜잭션이라 제공자 응답을 기다리는 동안 DB 커넥션을 쥐고 있어,
     * 제공자가 느리면 동시 로그인 몇 건으로 커넥션 풀이 차고 DB 를 쓰는 다른 API 가 모두 기다렸다.
     * 같은 계정의 첫 로그인이 동시에 오면 한쪽은 이메일 UNIQUE 에 걸린다 → 새 트랜잭션에서 먼저 만들어진 계정으로 로그인한다.
     */
    private fun completeOAuthLogin(
        provider: String,
        providerId: String,
        email: String,
        name: String?,
        picture: String?,
        providerEmailVerified: Boolean?,
    ): AuthResponseDto =
        try {
            txTemplate.execute {
                issueTokensAndGetResponse(findOrCreateOAuthUser(provider, providerId, email, name, picture, providerEmailVerified))
            }!!
        } catch (e: DataIntegrityViolationException) {
            txTemplate.execute {
                val existing = userRepository.findByProviderAndProviderId(provider, providerId)
                    ?.takeIf { it.deletedAt == null }
                    ?: throw e
                issueTokensAndGetResponse(existing)
            }!!
        }

    private fun findOrCreateOAuthUser(
        provider: String,
        providerId: String,
        email: String,
        name: String?,
        picture: String?,
        providerEmailVerified: Boolean?
    ): User {
        // 탈퇴(deletedAt) 계정에는 다시 연결하지 않는다(연결돼도 인증 필터가 거부해 쓸 수 없는 토큰만 발급된다)
        var user = userRepository.findByProviderAndProviderId(provider, providerId)?.takeIf { it.deletedAt == null }

        if (user == null && email.isNotBlank()) {
            val byEmail = userRepository.findByEmail(email).orElse(null)?.takeIf { it.deletedAt == null }
            if (byEmail != null) {
                when {
                    // 다른 소셜 provider 로 이미 가입된 이메일 → 연동 불가 (기존 동작 유지)
                    byEmail.provider != null && byEmail.provider != provider -> {
                        throw ConflictException(
                            ErrorCode.ACCOUNT_ALREADY_EXISTS_WITH_DIFFERENT_PROVIDER,
                            "이미 ${byEmail.provider} 계정으로 가입된 이메일입니다."
                        )
                    }
                    // 같은 provider 의 "다른" 계정(providerId 다름)이 이메일만 같은 경우 → 연동 불가.
                    // 같은 provider 계정은 providerId 로만 식별한다(이메일만 맞춰 남의 계정에 들어가는 것 방지).
                    byEmail.provider == provider && byEmail.providerId != providerId -> {
                        throw ConflictException(
                            ErrorCode.ACCOUNT_ALREADY_EXISTS_WITH_DIFFERENT_PROVIDER,
                            "이미 다른 $provider 계정으로 가입된 이메일입니다."
                        )
                    }
                    // 로컬(비밀번호) 계정에 소셜을 email 만으로 자동 연동하는 경로는 계정 탈취 벡터.
                    // provider 가 email_verified=true 로 이메일 소유를 확인해줄 때만 연동 허용.
                    // (플래그 미제공(null)/false 면 자동 연동 금지 → 명확한 예외)
                    byEmail.provider == null && providerEmailVerified != true -> {
                        throw ConflictException(
                            ErrorCode.ACCOUNT_ALREADY_EXISTS_WITH_DIFFERENT_PROVIDER,
                            "이미 해당 이메일로 가입된 계정이 있습니다. 기존 계정으로 로그인해주세요."
                        )
                    }
                    // 로컬 계정(검증됨) → 연동
                    else -> user = byEmail
                }
            }
        }

        if (user == null) {
            val effectiveEmail = if (email.isBlank()) "$provider.$providerId@$NO_EMAIL_DOMAIN" else email
            user = User(
                email = effectiveEmail,
                passwordHash = "OAUTH2:$provider:$providerId",
                name = name ?: "User",
                phone = "",
                nickname = null
            )
        }

        user.provider = provider
        user.providerId = providerId
        // provider 가 저장된 이메일과 같은 이메일의 소유를 확인해 줬을 때만 인증으로 올린다(네이버는 정보가 없고, 카카오는 미확인일 수 있음).
        // 예전에는 이메일만 있으면 true 라 확인되지 않은 소셜 이메일도 인증된 것처럼 저장됐다. 이미 인증된 값은 내리지 않는다. 소셜 로그인 자체에는 영향 없음.
        val providerVerifiedThisEmail = email.isNotBlank() && providerEmailVerified == true && user.email == email
        user.emailVerified = user.emailVerified || providerVerifiedThisEmail
        if (!picture.isNullOrBlank() && user.profileImageUrl.isNullOrBlank()) {
            user.profileImageUrl = picture
        }

        return userRepository.save(user)
    }

    // 새로 쓰려는 닉네임(정규화된 값)의 길이·중복 검사
    private fun validateNewNickname(nickname: String) {
        if (nickname.length > NicknameRules.MAX_LENGTH) {
            throw InvalidInputException("닉네임은 ${NicknameRules.MAX_LENGTH}자 이하로 입력해주세요.")
        }
        if (userRepository.existsByNickname(nickname)) throw ConflictException(ErrorCode.NICKNAME_ALREADY_EXISTS)
    }

    // OAuth 응답의 email_verified 류 값을 안전하게 Boolean? 으로 해석 (Boolean / "true"/"false" 문자열 모두 대응)
    private fun toBoolOrNull(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is String -> value.toBooleanStrictOrNull()
        else -> null
    }

    private fun issueTokensAndGetResponse(user: User): AuthResponseDto {
        // 로그인마다 새 세션 식별자(fid). 이 세션의 refresh 는 회전해도 이 값을 이어 받는다
        val familyId = UUID.randomUUID().toString()
        val refresh = jwt.generateRefreshToken(user.email, familyId)
        val hash = TokenHasher.sha256Hex(refresh)
        val exp = jwt.extractExpiration(refresh)

        // 세션을 만들기 전에, 확인한 비밀번호 해시가 지금도 그대로이고 탈퇴하지 않았을 때만 로그인 시각을 갱신한다(행 잠금).
        // 비밀번호 확인 사이에 재설정·탈퇴가 커밋됐으면 0 → 비밀번호가 틀린 것과 같은 응답으로 거부하고 토큰을 발급하지 않는다.
        // 엔티티를 고치지 않으므로 그사이 커밋된 다른 컬럼도 되돌리지 않는다(UserRepository.updateLastLoginAt).
        if (userRepository.updateLastLoginAt(user.id, LocalDateTime.now(), user.passwordHash) == 0) {
            throw InvalidInputException(LOGIN_FAILED_MESSAGE)
        }
        // 사용자 행을 잠근 뒤 토큰 버전을 잠금 읽기로 가져와 access 토큰에 넣는다(그사이 커밋된 로그아웃·비밀번호 변경을 반영)
        val access = jwt.generateAccessToken(user.email, userRepository.lockTokenVersion(user.id), user.id)

        // 로그인마다 새 세션 행을 만든다(다른 기기의 세션은 그대로 유지).
        // 만료·폐기된 행은 지우고, 세션이 상한을 넘으면 가장 오래된 것부터 끝낸다.
        refreshTokenRepo.deleteInactiveByUserId(user.id, LocalDateTime.now())
        // id 로 한 번에 지운다(동시 로그인이 같은 행을 먼저 지워도 실패하지 않게, RefreshTokenRepository.deleteByIdIn 참고)
        val sessionIds = refreshTokenRepo.findIdsByUserIdNewestFirst(user.id)
        if (sessionIds.size >= MAX_SESSIONS_PER_USER) {
            refreshTokenRepo.deleteByIdIn(sessionIds.drop(MAX_SESSIONS_PER_USER - 1))
        }
        refreshTokenRepo.save(RefreshToken(user = user, tokenHash = hash, expiresAt = exp, familyId = familyId))

        return AuthResponseDto.of(
            access, refresh,
            jwt.extractExpiration(access).atZone(zone).toInstant(),
            jwt.extractExpiration(refresh).atZone(zone).toInstant()
        )
    }

    private companion object {
        const val LOGIN_FAILED_MESSAGE = "이메일 또는 비밀번호가 올바르지 않습니다."
        // 이메일을 주지 않는 소셜 계정의 자리표시자 도메인
        const val NO_EMAIL_DOMAIN = "noemail.byeoldori"
        // 사용자당 동시에 유지하는 로그인 세션(refresh 토큰) 수 상한
        const val MAX_SESSIONS_PER_USER = 10
        // 인증 메일 재발송 최소 간격
        const val RESEND_INTERVAL_SECONDS = 60L
    }
}
