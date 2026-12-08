package com.project.byeoldori.user.repository

import com.project.byeoldori.user.entity.User
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager
import org.springframework.test.context.ActiveProfiles
import java.io.File

/**
 * users.token_version 은 원자적 UPDATE(bumpTokenVersion)로만 바뀌고, 같은 행을 먼저 읽어 둔 엔티티를
 * 나중에 저장해도 올린 값이 되돌아가지 않는다(실제 JPA, H2 MySQL 모드). V12 마이그레이션도 확인한다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class UserTokenVersionTest @Autowired constructor(
    private val em: TestEntityManager,
    private val userRepository: UserRepository,
) {
    private fun versionInDb(id: Long): Int =
        (em.entityManager.createNativeQuery("select token_version from users where id = :id")
            .setParameter("id", id).singleResult as Number).toInt()

    @Test
    fun `새 사용자는 0 이고 bumpTokenVersion 은 1 씩 올린다`() {
        val u = em.persist(User(email = "tv1@test.com", passwordHash = "x", name = "u", phone = "010"))
        em.flush()
        assertThat(versionInDb(u.id)).isZero()

        userRepository.bumpTokenVersion(u.id)
        userRepository.bumpTokenVersion(u.id)
        assertThat(versionInDb(u.id)).isEqualTo(2)
        em.clear()
        assertThat(userRepository.findById(u.id).get().tokenVersion).isEqualTo(2)
    }

    @Test
    fun `lockTokenVersion 은 영속성 컨텍스트의 옛 값이 아니라 DB 의 현재 값을 읽는다`() {
        val u = em.persist(User(email = "tv4@test.com", passwordHash = "x", name = "u", phone = "010"))
        em.flush()
        userRepository.bumpTokenVersion(u.id)
        assertThat(u.tokenVersion).isZero() // 엔티티는 옛 값
        assertThat(userRepository.lockTokenVersion(u.id)).isEqualTo(1)
    }

    @Test
    fun `먼저 읽어 둔 엔티티를 나중에 저장해도 올린 버전이 되돌아가지 않는다`() {
        val u = em.persist(User(email = "tv2@test.com", passwordHash = "x", name = "u", phone = "010", nickname = "전"))
        em.flush()

        // 같은 영속성 컨텍스트의 엔티티는 tokenVersion=0 을 들고 있다(닉네임 변경 요청이 먼저 읽은 상황)
        userRepository.bumpTokenVersion(u.id)
        u.nickname = "후"
        em.flush()

        assertThat(versionInDb(u.id)).isEqualTo(1)
        assertThat(em.entityManager.createNativeQuery("select nickname from users where id = :id")
            .setParameter("id", u.id).singleResult).isEqualTo("후")
    }

    @Test
    fun `V12 는 기존 행을 0 으로 채우고 이후 행의 기본값도 0 이다`() {
        val sql = File("src/main/resources/db/migration/V12__user_token_version.sql").readLines()
            .filterNot { it.trimStart().startsWith("--") }
            .joinToString("\n").split(";").map { it.trim() }.filter { it.isNotEmpty() }
        assertThat(sql).hasSize(1)

        val u = em.persist(User(email = "tv3@test.com", passwordHash = "x", name = "u", phone = "010"))
        em.flush()
        // 운영처럼 컬럼이 없던 상태를 만든 뒤 V12 를 돌린다
        em.entityManager.createNativeQuery("ALTER TABLE users DROP COLUMN token_version").executeUpdate()
        sql.forEach { em.entityManager.createNativeQuery(it).executeUpdate() }

        assertThat(versionInDb(u.id)).isZero()
    }
}
