package com.project.byeoldori.community.post.service

import com.project.byeoldori.calendar.repository.CalendarImageRepository
import com.project.byeoldori.common.exception.ErrorCode
import com.project.byeoldori.common.exception.ForbiddenException
import com.project.byeoldori.common.exception.NotFoundException
import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.common.repository.UploadedFileRepository
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.community.like.repository.LikeRepository
import com.project.byeoldori.community.post.dto.PostCreateRequest
import com.project.byeoldori.community.post.dto.PostUpdateRequest
import com.project.byeoldori.community.post.repository.*
import com.project.byeoldori.education.program.repository.EducationProgramRepository
import com.project.byeoldori.observationsites.repository.ObservationSiteRepository
import com.project.byeoldori.star.repository.ContentTargetRepository
import com.project.byeoldori.star.service.ContentTargetService
import com.project.byeoldori.user.entity.User
import com.project.byeoldori.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * 게시글 수정·삭제 소유권. 실제 JPA(H2 MySQL 모드)로 검증한다.
 * - 수정은 작성자만(관리자도 남의 글은 403). 거부되면 제목·본문·이미지가 그대로다.
 * - 삭제는 작성자와 관리자. 다른 사용자는 403 이고 글·이미지·파일이 남는다.
 * - 없는 글의 수정·삭제는 404.
 * (관리자 삭제 허용과 파일 정리 기준은 PostInputValidationTest 가 본다)
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class PostOwnershipTest @Autowired constructor(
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

    private val base = "http://localhost:8080/files"

    @BeforeEach
    fun setUp() {
        `when`(storage.isOwnUrl(anyString())).thenAnswer { (it.arguments[0] as String).startsWith("$base/") }
    }

    private fun user(n: Int, admin: Boolean = false) = em.persist(
        User(email = "own$n@test.com", passwordHash = "x", name = "u$n", phone = "010", nickname = "소유$n")
            .apply { if (admin) roles = mutableSetOf("USER", "ADMIN") }
    )

    private fun runAfterCommit() =
        TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCommit() }

    private fun writePost(author: User, type: PostType = PostType.FREE): Long {
        val id = postService.create(
            author, type,
            PostCreateRequest(title = "원래 제목", content = "원래 본문", imageUrls = listOf("$base/2026/12/07/a.png"))
        )
        em.flush(); em.clear() // 실제로는 작성과 수정·삭제가 다른 트랜잭션이다
        return id
    }

    @Test
    fun `다른 사용자는 남의 글을 수정할 수 없고 제목·본문·이미지가 그대로다`() {
        val writer = user(1); val stranger = user(2)
        val id = writePost(writer)

        assertThatThrownBy {
            postService.update(
                id,
                PostUpdateRequest(title = "탈취", content = "바꿈", imageUrls = listOf("$base/2026/12/07/evil.png")),
                stranger
            )
        }.isInstanceOf(ForbiddenException::class.java)
        em.flush(); em.clear()
        runAfterCommit()

        val p = postRepo.findById(id).get()
        assertThat(p.title).isEqualTo("원래 제목")
        assertThat(p.content).isEqualTo("원래 본문")
        assertThat(imgRepo.findAllByPostIdOrderBySortOrderAsc(id).map { it.url }).containsExactly("$base/2026/12/07/a.png")
        verify(storage, never()).deleteImageByUrl(anyString())
    }

    @Test
    fun `관리자도 남의 글은 수정할 수 없다(삭제만 허용)`() {
        val writer = user(3); val admin = user(4, admin = true)
        val id = writePost(writer, PostType.REVIEW)

        assertThatThrownBy { postService.update(id, PostUpdateRequest(title = "관리자 수정"), admin) }
            .isInstanceOf(ForbiddenException::class.java)
        em.flush(); em.clear()
        assertThat(postRepo.findById(id).get().title).isEqualTo("원래 제목")
    }

    @Test
    fun `작성자 본인은 수정할 수 있다`() {
        val writer = user(5)
        val id = writePost(writer)

        postService.update(id, PostUpdateRequest(title = "새 제목"), userRepo.findById(writer.id).get())
        em.flush(); em.clear()

        assertThat(postRepo.findById(id).get().title).isEqualTo("새 제목")
    }

    @Test
    fun `다른 사용자는 남의 글을 지울 수 없고 글·이미지·업로드 파일이 남는다`() {
        val writer = user(6); val stranger = user(7)
        val id = writePost(writer)

        assertThatThrownBy { postService.delete(id, stranger) }.isInstanceOf(ForbiddenException::class.java)
        em.flush(); em.clear()
        runAfterCommit()

        assertThat(postRepo.findById(id)).isPresent
        assertThat(imgRepo.findAllByPostIdOrderBySortOrderAsc(id)).hasSize(1)
        verify(storage, never()).deleteImageByUrl(anyString())
    }

    @Test
    fun `없는 글의 수정·삭제는 404`() {
        val someone = user(8); val admin = user(9, admin = true)

        listOf(
            runCatching { postService.update(999_999, PostUpdateRequest(title = "x"), someone) },
            runCatching { postService.delete(999_999, someone) },
            runCatching { postService.delete(999_999, admin) },
        ).forEach {
            assertThat(it.exceptionOrNull())
                .isInstanceOf(NotFoundException::class.java)
                .hasMessage(ErrorCode.POST_NOT_FOUND.message)
        }
    }
}
