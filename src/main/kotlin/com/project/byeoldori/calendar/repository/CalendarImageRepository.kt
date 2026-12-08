package com.project.byeoldori.calendar.repository

import com.project.byeoldori.calendar.entity.CalendarImage
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface CalendarImageRepository : JpaRepository<CalendarImage, Long> {
    fun findAllByEventIdOrderByIdAsc(eventId: Long): List<CalendarImage>
    fun countByEventId(eventId: Long): Long
    fun findAllByEventIdIn(eventIds: List<Long>): List<CalendarImage>
    fun existsByUrl(url: String): Boolean
    // 이 사용자의 일정 중 어느 하나에 이미 붙어 있는 URL 인지(업로드 기록이 없는 예전 사진)
    @Query("select count(c) > 0 from CalendarImage c where c.url = :url and c.event.userId = :userId")
    fun existsByUrlAndOwner(@Param("url") url: String, @Param("userId") userId: Long): Boolean
}