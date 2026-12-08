package com.project.byeoldori.community.common.repository

import com.project.byeoldori.community.common.domain.UploadedFile
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.LocalDateTime

interface UploadedFileRepository : JpaRepository<UploadedFile, Long> {
    fun findByUrl(url: String): UploadedFile?

    fun findAllByUploaderIdIn(uploaderIds: Collection<Long>): List<UploadedFile>

    fun countByUploaderIdAndCreatedAtAfter(uploaderId: Long, since: LocalDateTime): Long

    @Query("select coalesce(sum(f.sizeBytes), 0) from UploadedFile f where f.uploaderId = :uploaderId and f.createdAt > :since")
    fun sumSizeBytesSince(@Param("uploaderId") uploaderId: Long, @Param("since") since: LocalDateTime): Long

    /** 본인이 올린 파일 중 촬영 위치가 있는 것(최근 업로드 먼저). 올린 본인에게만 쓴다. */
    fun findByUploaderIdAndLatitudeIsNotNullOrderByCreatedAtDescIdDesc(uploaderId: Long, pageable: Pageable): Page<UploadedFile>

    /** 탈퇴 시 그 사용자가 올린 파일들의 촬영 위치·시각을 비운다(업로더 기록 자체는 파일 정리 근거로 남긴다). */
    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query(
        "update UploadedFile f set f.latitude = null, f.longitude = null, f.takenAt = null, f.takenAtOffset = null " +
            "where f.uploaderId = :uploaderId and (f.latitude is not null or f.longitude is not null " +
            "or f.takenAt is not null or f.takenAtOffset is not null)"
    )
    fun clearPhotoLocations(@Param("uploaderId") uploaderId: Long): Int
}
