package com.project.byeoldori.community.common.domain

import jakarta.persistence.*
import java.math.BigDecimal
import java.time.LocalDateTime

/**
 * /files/image, /files/upload 로 올라온 파일의 업로더 기록.
 *
 * 게시글·일정의 imageUrls 는 클라이언트가 보내는 문자열이라, 이 기록 없이 물리 삭제하면
 * 남의 공개 파일 URL 을 내 글에 붙였다가 지우는 것만으로 그 파일이 디스크에서 사라진다(IDOR).
 * 그래서 물리 삭제는 "요청자가 올린 파일" 일 때만 허용하고, 사용자별 업로드 쿼터도 이 표로 센다.
 * 기록이 없는 파일(V5 이전 업로드·외부 URL)은 지우지 않는다(고아로 남아도 남의 파일을 지우는 것보다 낫다).
 */
@Entity
@Table(
    name = "uploaded_file",
    uniqueConstraints = [UniqueConstraint(name = "uk_uploaded_file_url", columnNames = ["url"])],
    indexes = [Index(name = "idx_uploaded_file_uploader_created", columnList = "uploader_id, created_at")]
)
class UploadedFile(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false, length = 512)
    val url: String,

    @Column(name = "uploader_id", nullable = false)
    val uploaderId: Long,

    @Column(name = "size_bytes", nullable = false)
    val sizeBytes: Long,

    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: LocalDateTime = LocalDateTime.now(),

    // 사진 원본 EXIF 의 촬영 위치·시각(V14). 공개 파일에서는 지우고 여기에만 보관한다.
    // 올린 본인(GET /users/me/photo-locations)과 서버 내부만 읽는다. 공개 응답에 넣지 말 것.
    // 파일 기록을 지우면 함께 사라지고, 탈퇴하면 AccountDataPurgeService 가 비운다.
    @Column(name = "latitude", precision = 9, scale = 6)
    val latitude: BigDecimal? = null,

    @Column(name = "longitude", precision = 9, scale = 6)
    val longitude: BigDecimal? = null,

    /** 카메라가 기록한 촬영 시각(현지 시각, 시간대 정보 없음) */
    @Column(name = "taken_at")
    val takenAt: LocalDateTime? = null,

    /** 카메라가 기록한 시차(OffsetTimeOriginal, 예: "+09:00"). 없으면 null(시간대 모름) */
    @Column(name = "taken_at_offset", length = 6)
    val takenAtOffset: String? = null,
)
