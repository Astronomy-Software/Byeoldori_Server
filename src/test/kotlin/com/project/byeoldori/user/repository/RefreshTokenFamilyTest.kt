package com.project.byeoldori.user.repository

import com.project.byeoldori.user.entity.RefreshToken
import com.project.byeoldori.user.entity.User
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager
import org.springframework.test.context.ActiveProfiles
import java.io.File
import java.time.LocalDateTime

/** refresh 세션 식별자(family_id, V13): 로그아웃은 이 값으로 세션을 지우고, 예전 행은 자기 id 로 채워진다(실제 JPA, H2 MySQL 모드). */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class RefreshTokenFamilyTest @Autowired constructor(
    private val em: TestEntityManager,
    private val refreshTokenRepo: RefreshTokenRepository,
) {
    private fun user(n: Int) = em.persist(User(email = "fam$n@test.com", passwordHash = "x", name = "u", phone = "010"))

    private fun session(u: User, hash: String, family: String?) =
        em.persist(RefreshToken(user = u, tokenHash = hash, expiresAt = LocalDateTime.now().plusDays(1), familyId = family))

    @Test
    fun `deleteByUserIdAndFamilyId 는 그 사용자의 그 세션만 지운다`() {
        val me = user(1); val other = user(2)
        session(me, "h1", "fam-a"); session(me, "h2", "fam-b"); session(other, "h3", "fam-a")
        em.flush()

        assertThat(refreshTokenRepo.deleteByUserIdAndFamilyId(me.id, "fam-a")).isEqualTo(1)
        em.clear()
        // (다른 테스트의 DDL 이 커밋한 행이 있을 수 있어 이 테스트의 사용자 행만 본다)
        assertThat(refreshTokenRepo.findAll().filter { it.user.id == me.id || it.user.id == other.id }.map { it.tokenHash })
            .containsExactlyInAnyOrder("h2", "h3")
    }

    @Test
    fun `V13 은 family_id 컬럼을 만들고 기존 행을 legacy-id 로 채운다`() {
        val sql = File("src/main/resources/db/migration/V13__refresh_token_family.sql").readLines()
            .filterNot { it.trimStart().startsWith("--") }
            .joinToString("\n").split(";").map { it.trim() }.filter { it.isNotEmpty() }
        assertThat(sql).hasSize(3)

        val me = user(3)
        val row = session(me, "h4", null)
        em.flush()
        // 운영처럼 컬럼이 없던 상태를 만든 뒤 V13 을 돌린다(테스트 스키마는 엔티티에서 와서 이미 있다)
        em.entityManager.createNativeQuery("DROP INDEX idx_refresh_tokens_family_id").executeUpdate()
        em.entityManager.createNativeQuery("ALTER TABLE refresh_tokens DROP COLUMN family_id").executeUpdate()
        sql.forEach { em.entityManager.createNativeQuery(it).executeUpdate() }

        val family = em.entityManager.createNativeQuery("select family_id from refresh_tokens where id = :id")
            .setParameter("id", row.id).singleResult
        assertThat(family).isEqualTo("legacy-${row.id}")
    }
}
