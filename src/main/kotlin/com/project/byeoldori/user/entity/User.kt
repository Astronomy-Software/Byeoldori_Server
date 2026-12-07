package com.project.byeoldori.user.entity

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access
import com.project.byeoldori.common.jpa.BaseTimeEntity
import jakarta.persistence.*
import org.hibernate.annotations.DynamicUpdate
import java.time.LocalDate
import java.time.LocalDateTime

// @DynamicUpdate: 바뀐 컬럼만 UPDATE 한다. 예전에는 로그인(lastLoginAt) 한 번이 모든 컬럼을 처음 읽은 값으로 다시 써서,
// 그사이 커밋된 비밀번호 재설정·탈퇴를 되돌릴 수 있었다. lastLoginAt 은 UserRepository.updateLastLoginAt 으로 따로 갱신한다.
@Entity
@Table(name = "users")
@DynamicUpdate
class User(

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,  // 사용자 고유 ID (자동 생성)

    @Column(nullable = false, unique = true)
    var email: String,  // 사용자 이메일 (중복 불가). 탈퇴 시 DeletedAccount.tombstoneEmail 로 바뀐다

    @Column(nullable = false)
    @JsonProperty(access = Access.WRITE_ONLY)
    var passwordHash: String,

    @Column(nullable = false)
    var name: String,

    @Column(nullable = false)
    var phone: String,

    @Column(nullable = true, unique = true)
    var nickname: String? = null,  // 사용자 닉네임 (중복 불가)

    @Column(nullable = true)
    var birthdate: LocalDate? = null, // 생년월일

    @Column(nullable = false)
    var emailVerified: Boolean = false,

    var lastLoginAt: LocalDateTime? = null,

    @Column(nullable = true, length = 32)
    var provider: String? = null,


    @Column(name = "provider_id", nullable = true, length = 128)
    var providerId: String? = null,


    @Column(nullable = true, length = 1024)
    var profileImageUrl: String? = null,

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "user_roles", joinColumns = [JoinColumn(name = "user_id")])
    @Column(name = "role")
    var roles: MutableSet<String> = mutableSetOf("USER"),

    @Column(nullable = true)
    var deletedAt: LocalDateTime? = null,

    // access 토큰의 tv 클레임과 비교하는 값. 로그아웃·비밀번호 변경·재설정·탈퇴 때 1 씩 올려 이미 발급된 access 토큰을 끊는다.
    // UserRepository.bumpTokenVersion(원자적 UPDATE)으로만 바꾼다. updatable=false 라 엔티티 저장(dirty check)은 이 값을
    // 쓰지 않는다 — 같은 행을 먼저 읽은 다른 요청(닉네임 변경 등)이 나중에 저장하면서 올린 값을 되돌리지 못하게.
    // 벌크 UPDATE 라 낙관적 잠금 version 도 올리지 않는다(다른 요청의 저장을 409 로 만들지 않음).
    @Column(name = "token_version", nullable = false, updatable = false)
    @JsonIgnore
    var tokenVersion: Int = 0,
) : BaseTimeEntity() {
    // 낙관적 잠금(V11). 같은 계정을 두 요청이 읽고 고치면(탈퇴 중 닉네임 변경, 비밀번호 재설정 중 소셜 연결 등)
    // 나중에 커밋하는 쪽이 앞의 변경을 조용히 덮지 않고 충돌(409)로 끝난다. 벌크 UPDATE(로그인 시각 등)는 올리지 않는다.
    @Version
    @Column(nullable = false)
    var version: Long = 0
}
