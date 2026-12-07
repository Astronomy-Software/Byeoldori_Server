package com.project.byeoldori.community

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager
import org.springframework.test.context.ActiveProfiles
import java.io.File

/**
 * 조회순·좋아요순·댓글 정렬 인덱스(V10)가 엔티티 스키마에도 있고, V10 파일이 그대로 실행되는지 H2(MySQL 모드)로 확인한다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class CommunitySortIndexMigrationTest @Autowired constructor(
    private val em: TestEntityManager,
) {
    private val indexes = listOf("idx_community_type_view", "idx_community_type_like", "idx_comment_post_created")

    private fun exists(name: String): Boolean =
        (em.entityManager.createNativeQuery("select count(*) from information_schema.indexes where upper(index_name) = :n")
            .setParameter("n", name.uppercase()).singleResult as Number).toInt() > 0

    private fun v10Statements(): List<String> =
        File("src/main/resources/db/migration/V10__community_sort_comment_indexes.sql").readLines()
            .filterNot { it.trimStart().startsWith("--") }
            .joinToString("\n")
            .split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    @Test
    fun `엔티티가 만든 스키마에 V10 인덱스가 있다`() {
        indexes.forEach { assertThat(exists(it)).describedAs(it).isTrue() }
    }

    @Test
    fun `인덱스가 없던 운영 상태에서 V10 을 실행하면 세 인덱스가 생긴다`() {
        // 테스트 스키마는 엔티티에서 와서 이미 인덱스가 있으므로 지워서 V9 까지의 운영 상태를 만든다
        indexes.forEach { em.entityManager.createNativeQuery("DROP INDEX $it").executeUpdate() }
        indexes.forEach { assertThat(exists(it)).describedAs(it).isFalse() }

        val sql = v10Statements()
        assertThat(sql).hasSize(3)
        sql.forEach { em.entityManager.createNativeQuery(it).executeUpdate() }

        indexes.forEach { assertThat(exists(it)).describedAs(it).isTrue() }
    }
}
