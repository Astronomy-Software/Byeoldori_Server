package com.project.byeoldori.observationsites.repository

import com.project.byeoldori.observationsites.entity.ObservationSite
import com.project.byeoldori.observationsites.entity.UserSavedSite
import com.project.byeoldori.user.entity.User
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.*

interface UserSavedSiteRepository : JpaRepository<UserSavedSite, Long> {
    fun findAllByUser(user: User): List<UserSavedSite>

    fun existsByUserAndSite(user: User, site: ObservationSite): Boolean

    fun findByIdAndUser(id: Long, user: User): Optional<UserSavedSite>

    fun findByUserAndSite(user: User, site: ObservationSite): Optional<UserSavedSite>

    // 임의 장소(site_id 가 NULL)는 UNIQUE(user_id, site_id) 가 걸리지 않아 같은 좌표가 여러 행일 수 있다 → 목록으로 받는다
    fun findAllByUserAndCustomLatitudeAndCustomLongitude(user: User, latitude: Double, longitude: Double): List<UserSavedSite>

    fun deleteAllBySite_Id(siteId: Long)

    // 회원 탈퇴 시 즐겨찾기(직접 지정한 좌표·이름 포함)를 지운다
    @Modifying(flushAutomatically = true)
    @Query("delete from UserSavedSite s where s.user.id = :userId")
    fun deleteAllByUserId(@Param("userId") userId: Long): Int
}