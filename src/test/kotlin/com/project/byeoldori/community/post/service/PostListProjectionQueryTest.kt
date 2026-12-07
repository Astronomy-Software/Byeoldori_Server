package com.project.byeoldori.community.post.service

import com.project.byeoldori.calendar.repository.CalendarImageRepository
import com.project.byeoldori.community.common.domain.EducationStatus
import com.project.byeoldori.community.common.domain.PostSearchBy
import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.common.repository.UploadedFileRepository
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.community.common.util.LexicalPlainText
import com.project.byeoldori.community.like.repository.LikeRepository
import com.project.byeoldori.community.post.domain.CommunityPost
import com.project.byeoldori.community.post.domain.EducationPost
import com.project.byeoldori.community.post.repository.*
import com.project.byeoldori.education.program.repository.EducationProgramRepository
import com.project.byeoldori.observationsites.repository.ObservationSiteRepository
import com.project.byeoldori.star.repository.ContentTargetRepository
import com.project.byeoldori.star.service.ContentTargetService
import com.project.byeoldori.support.SqlCapture
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.test.context.ActiveProfiles

/**
 * 목록·홈·검색은 본문 LONGTEXT 전체와 작성자 엔티티(권한 포함)를 읽지 않는다. 자유글 요약은 예전(본문 전체로 만든 요약)과 같다.
 * 실제 JPA(H2 MySQL 모드)에서 나간 SQL 을 SqlCapture 로 세어 확인한다.
 */
@DataJpaTest(properties = [SqlCapture.PROPERTY])
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class PostListProjectionQueryTest @Autowired constructor(
    private val em: TestEntityManager,
    private val uploadedRepo: UploadedFileRepository,
    private val postRepo: CommunityPostRepository,
    private val reviewRepo: ReviewPostRepository,
    private val eduRepo: EducationPostRepository,
    private val imgRepo: PostImageRepository,
    private val freePostRepo: FreePostRepository,
    private val siteRepo: ObservationSiteRepository,
    private val likeRepo: LikeRepository,
    private val ratingRepo: EducationRatingRepository,
    private val calendarImageRepo: CalendarImageRepository,
    private val userRepo: UserRepository,
    private val targetRepo: ContentTargetRepository,
) {
    private val storage: StorageService = mock(StorageService::class.java)
    private val postService by lazy {
        PostService(
            postRepo, reviewRepo, eduRepo, imgRepo, freePostRepo, siteRepo, likeRepo, ratingRepo, storage,
            ContentTargetService(targetRepo), mock(EducationProgramRepository::class.java),
            UploadedFileService(uploadedRepo, imgRepo, calendarImageRepo, userRepo, storage, 120, 1_000_000),
            mock(PostViewCounter::class.java),
        )
    }

    private fun textNode(t: String) = """{"detail":0,"format":0,"mode":"normal","style":"","text":"$t","type":"text","version":1}"""
    private fun paragraph(t: String) =
        """{"children":[${if (t.isEmpty()) "" else textNode(t)}],"direction":"ltr","format":"","indent":0,"type":"paragraph","version":1}"""
    private fun lexical(ps: List<String>) = """{"root":{"children":[${ps.joinToString(",")}],"type":"root","version":1}}"""

    private val bodies = listOf(
        "짧은 평문 본문",
        "긴 평문 " + "가".repeat(9000),
        lexical(listOf(paragraph("안녕하세요"), paragraph("오늘 본 별"))),
        lexical((1..300).map { paragraph("오리온자리 관측 기록 $it 번째 문단") }),
        // 앞부분만으로는 요약을 정할 수 없는 글(빈 문단이 길게 이어지고 끝에만 글자가 있음) → 이 글만 본문 전체를 읽는다
        lexical((1..80).map { paragraph("") } + paragraph("끝에만 글자")),
    )

    private fun user(n: Int, admin: Boolean = false) = em.persist(
        User(email = "list$n@test.com", passwordHash = "x", name = "u$n", phone = "010", nickname = "목록$n", profileImageUrl = "https://p/$n.png")
            .apply { if (admin) roles = mutableSetOf("USER", "ADMIN") }
    )

    private fun selects() = SqlCapture.selects().map { it.lowercase() }

    // 본문 열을 통째로 읽는 SELECT (substring(본문, ...) 은 제외)
    private val fullContentColumn = Regex("""(?<!substring\()\b[a-z0-9_]+\.content\b""")

    @Test
    fun `자유글 목록은 본문 앞부분만 읽고 요약은 본문 전체로 만든 값과 같다`() {
        val authors = (1..bodies.size).map { user(it, admin = it == 1) }
        val ids = bodies.mapIndexed { i, b -> em.persist(CommunityPost(author = authors[i], type = PostType.FREE, title = "글$i", content = b)).id!! }
        em.flush(); em.clear()
        SqlCapture.clear()

        val page = postService.list(PostType.FREE, PageRequest.of(0, 20, Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"))), PostSearchBy.TITLE, null, null)

        val byId = page.content.associateBy { it.id }
        bodies.forEachIndexed { i, b ->
            assertThat(byId.getValue(ids[i]).contentSummary).describedAs("글$i").isEqualTo(LexicalPlainText.summarize(b, 30))
            assertThat(byId.getValue(ids[i]).authorNickname).isEqualTo("목록${i + 1}")
            assertThat(byId.getValue(ids[i]).authorProfileImageUrl).isNull()  // 비로그인
        }

        val sql = selects()
        // 목록 행 1 + 이미지 1 + 앞부분으로 정하지 못한 글 하나의 본문 1 (작성자·권한 별도 조회 없음)
        assertThat(sql).hasSize(3)
        assertThat(sql).noneMatch { it.contains("user_roles") }
        assertThat(sql[0]).contains("substring(").doesNotContainPattern(fullContentColumn.pattern)
            .doesNotContain("password_hash")
        val fullContentReads = sql.filter { fullContentColumn.containsMatchIn(it) }
        assertThat(fullContentReads).hasSize(1)
        assertThat(fullContentReads.single()).contains("in (?)")  // 그 글 하나만
    }

    @Test
    fun `후기·교육 목록은 본문을 전혀 읽지 않고, 홈은 count 쿼리도 내지 않는다`() {
        val a = user(1)
        val review = em.persist(CommunityPost(author = a, type = PostType.REVIEW, title = "후기", content = "가".repeat(5000)))
        em.persist(com.project.byeoldori.community.post.domain.ReviewPost(post = review, score = 4))
        val edu = em.persist(CommunityPost(author = a, type = PostType.EDUCATION, title = "교육", content = "나".repeat(5000)))
        em.persist(EducationPost(post = edu, status = EducationStatus.PUBLISHED, averageScore = 3.5))
        em.flush(); em.clear()

        SqlCapture.clear()
        val reviews = postService.getRecentReviews(a)
        assertThat(reviews.single().score).isEqualTo(4.0)
        assertThat(reviews.single().contentSummary).isNull()
        assertThat(reviews.single().authorProfileImageUrl).isEqualTo("https://p/1.png")  // 로그인
        val reviewSql = selects()
        assertThat(reviewSql).noneMatch { it.contains("count(") }
        assertThat(reviewSql).noneMatch { fullContentColumn.containsMatchIn(it) }
        assertThat(reviewSql).noneMatch { it.contains("user_roles") || it.contains("from users") }

        SqlCapture.clear()
        val edus = postService.getNewEducations(null)
        assertThat(edus.single().score).isEqualTo(3.5)
        assertThat(selects()).noneMatch { it.contains("count(") || fullContentColumn.containsMatchIn(it) }
    }

    @Test
    fun `제목·닉네임 검색과 천체 태그 글도 요약 행으로 같은 값을 돌려준다`() {
        val a = user(7)
        val b = lexical(listOf(paragraph("별을 보았다")))
        em.persist(CommunityPost(author = a, type = PostType.FREE, title = "별 관측", content = b))
        em.flush(); em.clear()

        SqlCapture.clear()
        val byTitle = postService.list(PostType.FREE, PageRequest.of(0, 20), PostSearchBy.TITLE, "별", null)
        val byNick = postService.list(PostType.FREE, PageRequest.of(0, 20), PostSearchBy.NICKNAME, "목록7", null)
        assertThat(byTitle.content.single().contentSummary).isEqualTo("별을 보았다")
        assertThat(byNick.content.single().title).isEqualTo("별 관측")
        assertThat(selects()).noneMatch { fullContentColumn.containsMatchIn(it) || it.contains("user_roles") }
    }
}
