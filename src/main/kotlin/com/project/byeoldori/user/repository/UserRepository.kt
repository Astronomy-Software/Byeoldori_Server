package com.project.byeoldori.user.repository

import com.project.byeoldori.user.entity.User
import org.springframework.data.jpa.repository.EntityGraph
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import java.time.LocalDateTime
import java.util.*

@Repository
interface UserRepository : JpaRepository<User, Long> {
    // 탈퇴한 계정 id(탈퇴 뒤 남은 개인 데이터 정리 대상을 고를 때 쓴다)
    // 같은 사용자의 쓰기를 한 줄로 세울 때 쓰는 행 잠금
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    fun findByIdForUpdate(@Param("id") id: Long): User?

    /**
     * 탈퇴하지 않은 사용자 행을 잠그고 id 를 돌려준다(없거나 탈퇴했으면 null). 잠금 읽기라 진행 중인 탈퇴가 있으면 그 커밋을 기다려
     * 최신 deleted_at 을 본다. 영속성 컨텍스트의 옛 엔티티 대신 DB 값을 읽으려고 네이티브로 쓴다.
     */
    @Query(value = "SELECT id FROM users WHERE id = :id AND deleted_at IS NULL FOR UPDATE", nativeQuery = true)
    fun lockActiveUserId(@Param("id") id: Long): Long?

    @Query("select u.id from User u where u.deletedAt is not null")
    fun findDeletedIds(): List<Long>

    // JWT 인증(요청마다)·로그인이 부른다. 권한(roles)을 같은 쿼리에서 조인해 읽는다.
    // roles 는 EAGER 컬렉션이지만 이메일 조건 조회에서는 사용자 SELECT 뒤 user_roles SELECT 가 따로 한 번 더 나갔다
    // (id 로 읽을 때는 Hibernate 가 처음부터 조인한다). 권한이 늘 채워진 채로 돌아오는 것은 그대로다
    @EntityGraph(attributePaths = ["roles"])
    fun findByEmail(email: String): Optional<User>
    fun findAllByNameAndPhone(name: String, phone: String): List<User>
    fun findAllByName(name: String): List<User>
    fun existsByEmail(email: String): Boolean
    fun existsByNickname(nickname: String): Boolean
    fun existsByProfileImageUrl(profileImageUrl: String): Boolean

    fun findByProviderAndProviderId(provider: String, providerId: String): User?

    /**
     * 로그인 시각만 바꾼다. 로그인이 읽은 비밀번호 해시가 지금도 그대로이고 탈퇴하지 않았을 때만 바꾸며, 0 이면 호출부가 로그인을 거부한다.
     * 로그인 중(bcrypt 확인 약 100ms) 다른 기기에서 비밀번호 재설정·탈퇴가 커밋되면 0 이 되고, 아직 커밋 전이면 이 UPDATE 가
     * 행 잠금을 기다렸다가 바뀐 값을 보고 0 이 된다. 이 UPDATE 가 먼저 잠그면 재설정은 이 로그인이 끝난 뒤에 커밋되고
     * 그때 이 로그인의 세션까지 지운다.
     * 엔티티를 고치지 않으므로 다른 컬럼을 덮어쓰지 않고, version 도 올리지 않는다.
     */
    @Modifying
    @Query(
        "update User u set u.lastLoginAt = :now " +
            "where u.id = :id and u.passwordHash = :expectedHash and u.deletedAt is null"
    )
    fun updateLastLoginAt(
        @Param("id") id: Long,
        @Param("now") now: LocalDateTime,
        @Param("expectedHash") expectedHash: String,
    ): Int

    /**
     * 버려진 미인증 가입을 새 가입 정보로 덮어쓴다. 읽을 때의 비밀번호 해시가 그대로이고 여전히 '버려진 가입' 상태일 때만 바꾼다(조건부 UPDATE).
     * 같은 이메일로 가입이 동시에 두 번 들어오면 둘째 UPDATE 는 첫째가 커밋할 때까지 기다렸다가 해시가 바뀐 것을 보고 0 건이 된다
     * → 호출부가 409. (그대로 덮어쓰면 남의 비밀번호로 덮인 계정이 이메일 주인의 인증 링크로 인증될 수 있었다)
     */
    @Modifying
    @Query(
        "update User u set u.passwordHash = :newHash, u.name = :name, u.phone = :phone, u.nickname = :nickname, u.birthdate = null, " +
            "u.version = u.version + 1 " +
            "where u.id = :id and u.passwordHash = :expectedHash and u.provider is null and u.emailVerified = false " +
            "and u.lastLoginAt is null and u.deletedAt is null"
    )
    fun overwriteAbandonedSignup(
        @Param("id") id: Long,
        @Param("expectedHash") expectedHash: String,
        @Param("newHash") newHash: String,
        @Param("name") name: String,
        @Param("phone") phone: String,
        @Param("nickname") nickname: String?,
    ): Int

    /**
     * 토큰 버전을 1 올려 이 사용자에게 이미 발급된 access 토큰을 모두 무효로 만든다(JwtAuthenticationFilter 가 tv 클레임과 비교).
     * 원자적 UPDATE 라 동시에 올려도 값이 되돌아가지 않는다. 같은 트랜잭션에서 바꾼 엔티티 값은 먼저 flush 한다.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE users SET token_version = token_version + 1 WHERE id = :id", nativeQuery = true)
    fun bumpTokenVersion(@Param("id") id: Long): Int

    /**
     * access 토큰에 넣을 현재 토큰 버전을 행 잠금 읽기로 가져온다. 진행 중인 bumpTokenVersion(로그아웃 등)이 있으면 그 커밋을 기다려
     * 올라간 값을 읽고, 이 트랜잭션이 끝나기 전에는 새 bump 가 끼어들지 못한다(발급과 폐기를 직렬화).
     * 일반 읽기는 트랜잭션 시작 때의 스냅샷을 보므로, 그사이 커밋된 로그아웃을 놓치고 곧바로 거부될 토큰을 줄 수 있었다.
     */
    @Query(value = "SELECT token_version FROM users WHERE id = :id FOR UPDATE", nativeQuery = true)
    fun lockTokenVersion(@Param("id") id: Long): Int
}