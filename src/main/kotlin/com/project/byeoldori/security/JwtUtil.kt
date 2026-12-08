package com.project.byeoldori.security

import io.jsonwebtoken.Jwts
import io.jsonwebtoken.SignatureAlgorithm
import io.jsonwebtoken.JwtException
import io.jsonwebtoken.security.Keys
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.*
import javax.crypto.SecretKey

@Component
class JwtUtil(
    @Value("\${jwt.secret}") private val secret: String,
    @Value("\${jwt.access.expiration:3600000}") private val accessExpMs: Long,
    @Value("\${jwt.refresh.expiration:1209600000}") private val refreshExpMs: Long
) {
    val zoneId: ZoneId = ZoneId.of("Asia/Seoul")

    // Refresh 토큰 TTL(초). httpOnly refreshToken 쿠키의 Max-Age 파생에 사용.
    val refreshTokenTtlSeconds: Long
        get() = refreshExpMs / 1000

    private val key: SecretKey = Keys.hmacShaKeyFor(
        MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(StandardCharsets.UTF_8))
    )

    private fun parser() = Jwts.parserBuilder().setSigningKey(key).build()

    fun validateToken(token: String): Boolean = try {
        parser().parseClaimsJws(token) // 서명/만료/형식 검증
        true
    } catch (_: JwtException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    /**
     * tokenVersion 은 발급 시점의 users.token_version. 필터가 현재 값과 다르면 거부한다(로그아웃·비밀번호 변경 뒤 끊기).
     * userId 는 uid 클레임으로 넣는다. subject(email)는 탈퇴 뒤 같은 이메일로 새 계정이 생길 수 있어, 필터가 uid 로 계정을 확인한다.
     */
    fun generateAccessToken(email: String, tokenVersion: Int = 0, userId: Long? = null): String =
        buildToken(email, accessExpMs, "access", tokenVersion, userId)

    /** familyId 는 세션 고정 식별자(refresh_tokens.family_id). fid 클레임으로 넣어 회전 뒤에도 로그아웃이 세션을 찾게 한다. */
    fun generateRefreshToken(email: String, familyId: String? = null): String =
        buildToken(email, refreshExpMs, "refresh", familyId = familyId)

    fun extractEmail(token: String): String =
        parser().parseClaimsJws(token).body.subject
            ?: throw io.jsonwebtoken.JwtException("JWT subject is missing")

    fun extractExpiration(token: String): LocalDateTime {
        val exp = Jwts.parserBuilder().setSigningKey(key).build()
            .parseClaimsJws(token).body.expiration
        return LocalDateTime.ofInstant(exp.toInstant(), zoneId)
    }

    /** access 토큰의 tv 클레임. 이 클레임을 넣기 전에 발급된 토큰은 0 으로 본다(배포 직후 기존 세션이 그대로 쓰이게). */
    fun extractTokenVersion(token: String): Int =
        (parser().parseClaimsJws(token).body[TOKEN_VERSION_CLAIM] as? Number)?.toInt() ?: 0

    /** access 토큰의 uid 클레임(계정 id). 이 클레임을 넣기 전에 발급된 토큰(최대 1시간 남음)은 null. */
    fun extractUserId(token: String): Long? =
        (parser().parseClaimsJws(token).body[USER_ID_CLAIM] as? Number)?.toLong()

    /** refresh 토큰의 fid 클레임. 서명·만료가 맞지 않거나 클레임이 없으면 null(예전 refresh 토큰). */
    fun extractFamilyIdOrNull(token: String): String? = try {
        parser().parseClaimsJws(token).body[FAMILY_ID_CLAIM] as? String
    } catch (_: JwtException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun extractIssuedAt(token: String): java.time.Instant? =
        parser().parseClaimsJws(token).body.issuedAt?.toInstant()

    fun isTokenType(token: String, expected: String): Boolean {
        val typ = Jwts.parserBuilder().setSigningKey(key).build()
            .parseClaimsJws(token).body["typ"] as? String
        return typ == expected
    }

    private fun buildToken(
        email: String, ttlMs: Long, typ: String,
        tokenVersion: Int? = null, userId: Long? = null, familyId: String? = null,
    ): String {
        val now = LocalDateTime.now(zoneId)
        val exp = now.plus(Duration.ofMillis(ttlMs))
        val nowDate = Date.from(now.atZone(zoneId).toInstant())
        val expDate = Date.from(exp.atZone(zoneId).toInstant())

        // jti: iat/exp 는 초 단위라 같은 초에 만든 토큰이 바이트까지 같아진다.
        // 고유값을 넣어 회전 직후 옛 refresh 재사용 거부·세션별 token_hash UNIQUE 가 항상 성립하게 한다.
        val builder = Jwts.builder()
            .setId(UUID.randomUUID().toString())
            .setSubject(email)
            .setIssuedAt(nowDate)
            .setExpiration(expDate)
            .claim("typ", typ) // "access" | "refresh"
        // refresh 는 DB 의 세션 행으로 폐기하므로 버전을 넣지 않는다
        tokenVersion?.let { builder.claim(TOKEN_VERSION_CLAIM, it) }
        userId?.let { builder.claim(USER_ID_CLAIM, it) }
        familyId?.let { builder.claim(FAMILY_ID_CLAIM, it) }
        return builder.signWith(key, SignatureAlgorithm.HS256).compact()
    }

    companion object {
        const val TOKEN_VERSION_CLAIM = "tv"
        const val USER_ID_CLAIM = "uid"
        const val FAMILY_ID_CLAIM = "fid"
    }
}