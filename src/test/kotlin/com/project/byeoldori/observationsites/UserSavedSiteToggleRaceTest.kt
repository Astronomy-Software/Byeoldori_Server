package com.project.byeoldori.observationsites

import com.project.byeoldori.observationsites.dto.SiteToggleRequest
import com.project.byeoldori.observationsites.entity.ObservationSite
import com.project.byeoldori.observationsites.entity.UserSavedSite
import com.project.byeoldori.observationsites.repository.ObservationSiteRepository
import com.project.byeoldori.observationsites.repository.UserSavedSiteRepository
import com.project.byeoldori.observationsites.service.CustomSavedSiteWriter
import com.project.byeoldori.observationsites.service.UserSavedSiteService
import org.springframework.context.annotation.Import
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * 즐겨찾기 토글을 두 번 눌러 두 요청이 모두 "저장돼 있음"을 본 경우: 늦은 쪽 삭제가 0건이어도 실패(예전 500)하지 않는다.
 * 토글은 트랜잭션 없이 도므로 테스트도 트랜잭션 밖에서 실제 커밋으로 확인한다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(CustomSavedSiteWriter::class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class UserSavedSiteToggleRaceTest @Autowired constructor(
    private val users: UserRepository,
    private val sites: ObservationSiteRepository,
    private val saved: UserSavedSiteRepository,
    private val writer: CustomSavedSiteWriter,
) {
    private val service by lazy { UserSavedSiteService(saved, sites, writer) }

    @AfterEach
    fun cleanUp() {
        // 같은 H2 를 다른 테스트도 쓰므로 이 테스트가 만든 행만 지운다
        cleanups.asReversed().forEach { it() }
        cleanups.clear()
    }

    private val cleanups = mutableListOf<() -> Unit>()

    @Test
    fun `같은 즐겨찾기를 두 요청이 함께 지워도 늦은 쪽은 0건으로 끝나고 예외가 없다`() {
        val me = users.save(User(email = "toggle-race@test.com", passwordHash = "x", name = "나", phone = "010"))
        cleanups += { users.deleteById(me.id) }
        val site = sites.save(ObservationSite(name = "별마로 천문대 토글", latitude = 37.1978, longitude = 128.4865))
        cleanups += { sites.deleteById(site.id!!) }
        cleanups += { saved.deleteByIdIn(saved.findAllByUser(me).map { it.id }) }
        val row = saved.save(UserSavedSite(user = me, site = site))

        // 두 요청이 모두 행을 읽은 뒤(같은 id) 차례로 지운다
        assertThat(saved.deleteByIdIn(listOf(row.id))).isEqualTo(1)
        assertThat(saved.deleteByIdIn(listOf(row.id))).isZero()
        assertThat(saved.findByUserAndSite(me, site)).isEmpty()

        // 토글 자체도 트랜잭션 밖에서 저장 → 해제를 반복할 수 있다
        assertThat(service.toggleSite(me, SiteToggleRequest(siteId = site.id)).isSaved).isTrue()
        assertThat(service.toggleSite(me, SiteToggleRequest(siteId = site.id)).isSaved).isFalse()
        assertThat(service.toggleSite(me, SiteToggleRequest(latitude = 36.5, longitude = 127.5)).isSaved).isTrue()
        assertThat(service.toggleSite(me, SiteToggleRequest(latitude = 36.5, longitude = 127.5)).isSaved).isFalse()
        assertThat(saved.findAllByUser(me)).isEmpty()
    }

    @Test
    fun `같은 좌표 저장이 동시에 들어오면 한 행만 만들고 두 요청이 같은 id 를 돌려받는다`() {
        val me = users.save(User(email = "toggle-custom-race@test.com", passwordHash = "x", name = "나", phone = "010"))
        cleanups += { users.deleteById(me.id) }
        cleanups += { saved.deleteByIdIn(saved.findAllByUser(me).map { it.id }) }

        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            repeat(5) { round ->
                val lat = 35.0 + round
                val start = java.util.concurrent.CountDownLatch(1)
                val results = (1..4).map {
                    pool.submit<Long> { start.await(); writer.addIfAbsent(me.id, "장소", lat, 126.5) }
                }
                start.countDown()
                val ids = results.map { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }.toSet()
                assertThat(ids).hasSize(1)
                assertThat(saved.findAllByUserAndCustomLatitudeAndCustomLongitude(me, lat, 126.5).map { it.id }).containsExactlyElementsOf(ids)
            }
        } finally { pool.shutdownNow() }
    }
}
