package com.project.byeoldori.user.repository

import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.comment.domain.Comment
import com.project.byeoldori.community.comment.repository.CommentRepository
import com.project.byeoldori.community.post.domain.CommunityPost
import com.project.byeoldori.community.post.repository.CommunityPostRepository
import com.project.byeoldori.support.SqlCapture
import com.project.byeoldori.user.entity.User
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager
import org.springframework.data.domain.PageRequest
import org.springframework.test.context.ActiveProfiles

/**
 * 사용자 권한(roles, EAGER 컬렉션)을 읽는 쿼리 수. 인증 경로는 권한이 늘 채워져 있어야 하고(필터가 권한을 만든 뒤
 * 영속성 컨텍스트 밖에서 쓴다), 작성자 표시용 로딩에서는 권한 때문에 쿼리가 더 나가지 않아야 한다.
 */
@DataJpaTest(properties = [SqlCapture.PROPERTY])
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class UserRolesFetchQueryTest @Autowired constructor(
    private val em: TestEntityManager,
    private val userRepo: UserRepository,
    private val postRepo: CommunityPostRepository,
    private val commentRepo: CommentRepository,
) {
    private fun user(n: Int, admin: Boolean = false) = em.persist(
        User(email = "roles$n@test.com", passwordHash = "x", name = "u$n", phone = "010", nickname = "권한$n")
            .apply { if (admin) roles = mutableSetOf("USER", "ADMIN") }
    )

    private fun selects() = SqlCapture.selects().map { it.lowercase() }

    @Test
    fun `JWT 인증의 이메일 조회는 사용자와 권한을 한 쿼리로 읽고, 영속성 컨텍스트 밖에서도 권한이 채워져 있다`() {
        user(1, admin = true)
        em.flush(); em.clear()
        SqlCapture.clear()

        val found = userRepo.findByEmail("roles1@test.com").get()
        em.clear()  // 필터처럼 트랜잭션·영속성 컨텍스트 밖에서 권한을 읽는다

        assertThat(found.roles).containsExactlyInAnyOrder("USER", "ADMIN")
        assertThat(selects()).hasSize(1)
        assertThat(selects().single()).contains("user_roles")
    }

    @Test
    fun `글 상세의 작성자 로딩은 권한을 같은 쿼리로 읽는다(추가 쿼리 없음)`() {
        val a = user(2)
        val id = em.persist(CommunityPost(author = a, type = PostType.FREE, title = "t", content = "c")).id!!
        em.flush(); em.clear()
        SqlCapture.clear()

        val p = postRepo.findById(id).get()
        assertThat(p.author.nickname).isEqualTo("권한2")
        // 글 1 + 작성자(권한 조인) 1
        assertThat(selects()).hasSize(2)
        assertThat(selects()[1]).contains("from users").contains("user_roles")
    }

    @Test
    fun `댓글 목록은 작성자를 조인해 읽고 권한은 읽지 않는다`() {
        val authors = (3..5).map { user(it) }
        val post = em.persist(CommunityPost(author = authors[0], type = PostType.FREE, title = "t", content = "c"))
        authors.forEach { em.persist(Comment(post = post, author = it, content = "댓글")) }
        em.flush(); em.clear()
        SqlCapture.clear()

        val page = commentRepo.findByPostId(post.id!!, PageRequest.of(0, 20))
        assertThat(page.content.map { it.author.nickname }).containsExactlyInAnyOrder("권한3", "권한4", "권한5")
        assertThat(selects()).hasSize(1).noneMatch { it.contains("user_roles") }
    }
}
