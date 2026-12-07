package com.project.byeoldori.observationsites.repository

import com.project.byeoldori.observationsites.entity.ObservationSite
import com.project.byeoldori.observationsites.entity.UserSavedSite
import com.project.byeoldori.user.entity.User
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.util.*

interface UserSavedSiteRepository : JpaRepository<UserSavedSite, Long> {
    fun findAllByUser(user: User): List<UserSavedSite>

    fun existsByUserAndSite(user: User, site: ObservationSite): Boolean

    fun findByIdAndUser(id: Long, user: User): Optional<UserSavedSite>

    fun findByUserAndSite(user: User, site: ObservationSite): Optional<UserSavedSite>

    // 임의 장소(site_id 가 NULL)는 UNIQUE(user_id, site_id) 가 걸리지 않아 같은 좌표가 여러 행일 수 있다 → 목록으로 받는다
    fun findAllByUserAndCustomLatitudeAndCustomLongitude(user: User, latitude: Double, longitude: Double): List<UserSavedSite>

    fun deleteAllBySite_Id(siteId: Long)

    /**
     * 즐겨찾기 토글의 해제. 엔티티 delete 는 같은 행을 다른 요청이 먼저 지우면 0행 삭제로 StaleStateException(→ 예전 500)이 났다.
     * 일괄 삭제는 0건이어도 실패하지 않는다. 토글은 트랜잭션 없이 돌므로 이 메서드가 자기 트랜잭션을 연다.
     */
    @Transactional
    @Modifying
    @Query("delete from UserSavedSite s where s.id in :ids")
    fun deleteByIdIn(@Param("ids") ids: Collection<Long>): Int

    // 회원 탈퇴 시 즐겨찾기(직접 지정한 좌표·이름 포함)를 지운다
    @Modifying(flushAutomatically = true)
    @Query("delete from UserSavedSite s where s.user.id = :userId")
    fun deleteAllByUserId(@Param("userId") userId: Long): Int
}