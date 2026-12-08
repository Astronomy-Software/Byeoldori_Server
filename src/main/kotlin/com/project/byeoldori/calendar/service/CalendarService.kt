package com.project.byeoldori.calendar.service

import com.project.byeoldori.calendar.entity.*
import com.project.byeoldori.calendar.dto.*
import com.project.byeoldori.calendar.repository.CalendarImageRepository
import com.project.byeoldori.calendar.repository.ObservationEventRepository
import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.common.exception.NotFoundException
import com.project.byeoldori.common.exception.ErrorCode
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.observationsites.repository.ObservationSiteRepository
import com.project.byeoldori.star.service.ContentTargetService
import com.project.byeoldori.star.entity.ContentType
import com.project.byeoldori.user.entity.User
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth

@Service
class CalendarService(
    private val events: ObservationEventRepository,
    private val photos: CalendarImageRepository,
    private val uploadedFiles: UploadedFileService,
    private val siteRepo: ObservationSiteRepository,
    private val contentTargets: ContentTargetService,
) {
    @Value("\${calendar.max-photos-per-event:10}")
    private val maxPhotosPerEvent: Int = 10

    @Transactional
    fun create(user: User, req: CreateEventRequest): Long {
        val startAtProcessed = req.startAt.withSecond(0).withNano(0)
        val endAtProcessed = req.endAt?.withSecond(0)?.withNano(0)

        if (req.endAt != null && req.endAt.isBefore(req.startAt)) {
            throw InvalidInputException(ErrorCode.INVALID_TIME_RANGE.message)
        }

        val site = req.observationSiteId?.let {
            siteRepo.findById(it).orElseThrow { NotFoundException(ErrorCode.SITE_NOT_FOUND) }
        }

        val e = ObservationEvent(
            userId = user.id,
            title = req.title,
            startAt = startAtProcessed,
            endAt = if (req.status == EventStatus.COMPLETED) endAtProcessed ?: startAtProcessed else endAtProcessed,
            observationSite = site,
            lat = site?.latitude ?: req.lat,
            lon = site?.longitude ?: req.lon,
            placeName = site?.name ?: req.placeName,
            status = req.status,
            memo = req.memo
        )

        val saved = events.save(e)

        contentTargets.upsertTargets(ContentType.EVENT, saved.id!!, req.targets ?: emptyList())

        val urls = req.imageUrls.orEmpty()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        requireOwnUploads(user, urls)

        if (urls.isNotEmpty()) {
            val curCount: Long = photos.countByEventId(saved.id!!)
            val room: Int = maxPhotosPerEvent - curCount.toInt()
            if (room > 0) {
                val toAttach = if (urls.size > room) urls.take(room) else urls
                val newImages = toAttach.map { u -> CalendarImage(event = saved, url = u, contentType = null) }
                photos.saveAll(newImages)
            }
        }
        return saved.id!!
    }

    @Transactional(readOnly = true)
    fun listByDate(user: User, date: LocalDate): List<EventResponse> {
        val from = date.atStartOfDay()
        val to = date.plusDays(1).atStartOfDay()
        val eventList = events.findAllByUserIdAndStartAtGreaterThanEqualAndStartAtLessThanOrderByStartAtAsc(user.id, from, to)
        return assemble(eventList)
    }

    private fun assemble(eventList: List<ObservationEvent>): List<EventResponse> {
        if (eventList.isEmpty()) return emptyList()

        val ids = eventList.mapNotNull { it.id }
        val photosMap = photos.findAllByEventIdIn(ids)
            .sortedWith(compareBy({ it.event.id }, { it.id }))
            .groupBy { it.event.id }

        return eventList.map { ev ->
            val targets = contentTargets
                .listTargetsOf(ContentType.EVENT, ev.id!!)
                .sortedBy { it.sortOrder }
                .map { it.starObjectName }
                .filter { it.isNotBlank() }

            EventResponse.from(ev, photosMap[ev.id] ?: emptyList(), targets)
        }
    }

    @Transactional(readOnly = true)
    fun get(user: User, id: Long): EventResponse {
        val e = findEventByIdAndUser(id, user)
        val images = photos.findAllByEventIdOrderByIdAsc(e.id!!)
        return EventResponse.from(e, images, getTargetNames(e.id!!))
    }

    @Transactional
    fun update(user: User, id: Long, req: UpdateEventRequest): EventResponse {
        val e = findEventByIdAndUser(id, user)

        val startAtProcessed = req.startAt?.withSecond(0)?.withNano(0)
        val endAtProcessed = req.endAt?.withSecond(0)?.withNano(0)

        // 시작만 바꿔도 기존 종료보다 늦어질 수 있으므로, 바뀐 뒤의 시작·종료로 검사한다
        val mergedStart = req.startAt ?: e.startAt
        val mergedEnd = req.endAt ?: e.endAt
        if (mergedEnd != null && mergedEnd.isBefore(mergedStart)) throw InvalidInputException(ErrorCode.INVALID_TIME_RANGE.message)

        req.title?.let { e.title = it }
        startAtProcessed?.let { e.startAt = it }
        endAtProcessed?.let { e.endAt = it }

        if (req.observationSiteId != null) {
            if (req.observationSiteId <= 0L) {
                e.observationSite = null
                req.lat?.let { e.lat = it }
                req.lon?.let { e.lon = it }
                req.placeName?.let { e.placeName = it }
            } else {
                val site = siteRepo.findById(req.observationSiteId)
                    .orElseThrow { NotFoundException(ErrorCode.SITE_NOT_FOUND) }
                e.observationSite = site
                e.lat = site.latitude
                e.lon = site.longitude
                e.placeName = site.name
            }
        } else {
            req.lat?.let { e.lat = it }
            req.lon?.let { e.lon = it }
            req.placeName?.let { e.placeName = it }
        }
        req.memo?.let { e.memo = it }
        req.status?.let { e.status = it }
        req.targets?.let { t ->
            contentTargets.upsertTargets(
                ContentType.EVENT,
                e.id!!,
                t
            )
        }

        val existingImages = photos.findAllByEventIdOrderByIdAsc(e.id!!)
        val toDelete = req.removeImageIds?.let { ids ->
            existingImages.filter { it.id != null && ids.contains(it.id) }
        } ?: emptyList()
        val currentImages = existingImages.filterNot { toDelete.contains(it) }

        // 추가 개수 검증을 삭제보다 먼저 한다. 검증 실패로 롤백되면 행은 돌아오지만 파일은 못 돌아온다.
        val toAttach = req.addImageUrls?.let { urls ->
            val cleaned = urls.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            val existingUrls = currentImages.map { it.url }.toSet()
            val attach = cleaned.filterNot { it in existingUrls }
            requireOwnUploads(user, attach)

            val room = maxPhotosPerEvent - currentImages.size
            if (attach.size > room) throw InvalidInputException(ErrorCode.MAX_IMAGE_COUNT_EXCEEDED.message)
            attach
        } ?: emptyList()

        if (toDelete.isNotEmpty()) photos.deleteAll(toDelete)
        if (toAttach.isNotEmpty()) {
            photos.saveAll(toAttach.map { u -> CalendarImage(event = e, url = u, contentType = null) })
        }
        // 파일은 커밋 후, 본인이 올렸고 더는 참조되지 않는 것만 지운다(같은 URL 을 다시 붙인 경우도 보존)
        uploadedFiles.deleteOwnedUnreferencedAfterCommit(toDelete.map { it.url }, user.id)

        val resultImages = photos.findAllByEventIdOrderByIdAsc(e.id!!)
        return EventResponse.from(e, resultImages, getTargetNames(e.id!!))
    }

    @Transactional
    fun delete(user: User, id: Long) {
        val e = findEventByIdAndUser(id, user)
        contentTargets.upsertTargets(ContentType.EVENT, e.id!!, emptyList())

        val children = photos.findAllByEventIdOrderByIdAsc(e.id!!)
        val urlsToDelete = children.map { it.url }

        if (children.isNotEmpty()) photos.deleteAll(children)
        events.delete(e)

        uploadedFiles.deleteOwnedUnreferencedAfterCommit(urlsToDelete, user.id)
    }

    @Transactional
    fun complete(user: User, id: Long, observedAt: LocalDateTime?): EventResponse {
        val e = findEventByIdAndUser(id, user)
        e.status = EventStatus.COMPLETED

        val end = observedAt?.withSecond(0)?.withNano(0)
            ?: e.endAt?.withSecond(0)?.withNano(0)
            ?: e.startAt.withSecond(0).withNano(0)
        e.endAt = end

        val images = photos.findAllByEventIdOrderByIdAsc(e.id!!)
        return EventResponse.from(e, images, getTargetNames(e.id!!))
    }

    @Transactional(readOnly = true)
    fun monthlySummary(user: User, year: Int, month: Int): List<DaySummary> {
        // 범위 밖 값은 YearMonth.of 가 DateTimeException 을 던져 500 이 되므로 먼저 400 으로 막는다
        if (year !in 1900..2100 || month !in 1..12) {
            throw InvalidInputException("year 는 1900~2100, month 는 1~12 사이여야 합니다.")
        }
        val ym = YearMonth.of(year, month)
        val from = ym.atDay(1).atStartOfDay()
        val to = ym.plusMonths(1).atDay(1).atStartOfDay()

        val rows = events.findStartStatusByUserIdAndStartAtGreaterThanEqualAndStartAtLessThan(user.id, from, to)

        val map = linkedMapOf<LocalDate, DaySummary>()
        rows.forEach { r ->
            val d = r.startAt.toLocalDate()
            val cur = map[d] ?: DaySummary(d)
            map[d] = when (r.status) {
                EventStatus.PLANNED   -> cur.copy(planned = cur.planned + 1)
                EventStatus.COMPLETED -> cur.copy(completed = cur.completed + 1)
                EventStatus.CANCELED  -> cur.copy(canceled = cur.canceled + 1)
            }
        }
        return map.values.sortedBy { it.date }
    }

    // 일정 사진은 본인이 올렸거나 본인 일정에 이미 붙어 있는(예전 업로드) 파일만 붙일 수 있다(남의 파일 URL 을 붙이면 그 파일의 삭제를 막을 수 있다)
    private fun requireOwnUploads(user: User, urls: List<String>) {
        if (urls.any { it.length > 512 || !(uploadedFiles.isUploadedBy(it, user.id) || photos.existsByUrlAndOwner(it, user.id)) }) {
            throw InvalidInputException("업로드한 이미지만 첨부할 수 있습니다.")
        }
    }

    private fun getTargetNames(eventId: Long): List<String> =
        contentTargets.listTargetsOf(ContentType.EVENT, eventId)
            .sortedBy { it.sortOrder }
            .map { it.starObjectName }
            .filter { it.isNotBlank() }

    private fun findEventByIdAndUser(id: Long, user: User): ObservationEvent {
        return events.findByIdAndUserId(id, user.id)
            .orElseThrow { NotFoundException(ErrorCode.EVENT_NOT_FOUND, ErrorCode.EVENT_NOT_FOUND.message) }
    }

    @Transactional(readOnly = true)
    fun getObservationCount(user: User): ObservationStatsResponse {
        val count = events.countByUserIdAndStatus(user.id, EventStatus.COMPLETED)
        return ObservationStatsResponse(observationCount = count)
    }
}