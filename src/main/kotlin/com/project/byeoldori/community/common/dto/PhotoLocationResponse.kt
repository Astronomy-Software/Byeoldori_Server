package com.project.byeoldori.community.common.dto

import com.project.byeoldori.community.common.domain.UploadedFile
import java.math.BigDecimal
import java.time.LocalDateTime

/**
 * 내가 올린 사진의 촬영 위치(올린 본인에게만 내려간다 — GET /users/me/photo-locations).
 * 위치가 없던 사진이면 latitude·longitude·takenAt 이 null 이다. takenAt 은 카메라 현지 시각이고,
 * takenAtOffset 은 카메라가 기록한 시차(예: "+09:00", 없으면 null = 시간대 모름)다.
 */
data class PhotoLocationResponse(
    val url: String,
    val latitude: BigDecimal?,
    val longitude: BigDecimal?,
    val takenAt: LocalDateTime?,
    val takenAtOffset: String?,
    val uploadedAt: LocalDateTime,
) {
    companion object {
        fun of(f: UploadedFile) = PhotoLocationResponse(f.url, f.latitude, f.longitude, f.takenAt, f.takenAtOffset, f.createdAt)
    }
}
