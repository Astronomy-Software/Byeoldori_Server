package com.project.byeoldori.observationsites.service

import com.project.byeoldori.common.exception.ErrorCode
import com.project.byeoldori.common.exception.NotFoundException
import com.project.byeoldori.observationsites.entity.UserSavedSite
import com.project.byeoldori.observationsites.repository.UserSavedSiteRepository
import com.project.byeoldori.user.repository.UserRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * 임의 장소(좌표) 저장. 같은 사용자의 요청을 사용자 행 잠금으로 한 줄로 세운 뒤 이미 있는지 확인하고 저장한다.
 * 먼저 온 요청이 만든 행은 늦게 온 요청이 그대로 돌려받으므로 같은 좌표가 두 행이 되지 않고, 다른 행을 지우지도 않는다.
 */
@Component
class CustomSavedSiteWriter(
    private val savedSiteRepo: UserSavedSiteRepository,
    private val userRepo: UserRepository,
) {
    @Transactional
    fun addIfAbsent(userId: Long, name: String, latitude: Double, longitude: Double): Long {
        val user = userRepo.findByIdForUpdate(userId) ?: throw NotFoundException(ErrorCode.USER_NOT_FOUND)
        savedSiteRepo.findAllByUserAndCustomLatitudeAndCustomLongitude(user, latitude, longitude)
            .minByOrNull { it.id }?.let { return it.id }
        return savedSiteRepo.save(
            UserSavedSite(user = user, customName = name, customLatitude = latitude, customLongitude = longitude)
        ).id
    }
}
