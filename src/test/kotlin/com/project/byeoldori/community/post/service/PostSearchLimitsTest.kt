package com.project.byeoldori.community.post.service

import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.common.web.PublicListLimits
import com.project.byeoldori.community.common.domain.PostSearchBy
import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.community.like.repository.LikeRepository
import com.project.byeoldori.community.post.repository.*
import com.project.byeoldori.education.program.repository.EducationProgramRepository
import com.project.byeoldori.observationsites.repository.ObservationSiteRepository
import com.project.byeoldori.observationsites.repository.UserSavedSiteRepository
import com.project.byeoldori.observationsites.service.ObservationSiteService
import com.project.byeoldori.star.service.ContentTargetService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable

/**
 * 공개 목록 검색어 상한: 앞뒤 공백 제거, 50자 초과 400, 앞의 5단어만 사용,
 * 한 글자 단어뿐인 본문 검색은 400(본문 LIKE 전체 훑기 방지), 닉네임 LIKE 와일드카드 이스케이프.
 */
class PostSearchLimitsTest {

    // 리포지토리에 넘어간 메서드 이름과 검색어 인자를 기록한다
    private val calls = mutableListOf<Pair<String, String?>>()
    private val postRepo: CommunityPostRepository = mock(CommunityPostRepository::class.java) { inv ->
        calls += inv.method.name to inv.arguments.filterIsInstance<String>().lastOrNull()
        if (inv.method.returnType == org.springframework.data.domain.Page::class.java) {
            PageImpl<Any>(emptyList(), inv.arguments.filterIsInstance<Pageable>().firstOrNull() ?: Pageable.unpaged(), 0)
        } else null
    }

    private val service = PostService(
        postRepo, mock(ReviewPostRepository::class.java), mock(EducationPostRepository::class.java),
        mock(PostImageRepository::class.java), mock(FreePostRepository::class.java),
        mock(ObservationSiteRepository::class.java), mock(LikeRepository::class.java),
        mock(EducationRatingRepository::class.java), mock(StorageService::class.java),
        mock(ContentTargetService::class.java), mock(EducationProgramRepository::class.java),
        mock(UploadedFileService::class.java), mock(PostViewCounter::class.java),
    )

    private val page = PageRequest.of(0, 20)
    private fun search(keyword: String?, by: PostSearchBy) = service.list(PostType.FREE, page, by, keyword, null)

    @Test
    fun `검색어 길이 - 앞뒤 공백 제거 후 50자까지, 비면 null`() {
        assertThat(PublicListLimits.keywordWithinLength("  오리온  ")).isEqualTo("오리온")
        assertThat(PublicListLimits.keywordWithinLength("   ")).isNull()
        assertThat(PublicListLimits.keywordWithinLength(null)).isNull()
        assertThat(PublicListLimits.keywordWithinLength("가".repeat(50))).hasSize(50)
        // 앞뒤 공백은 길이에 넣지 않는다
        assertThat(PublicListLimits.keywordWithinLength("  " + "가".repeat(50) + "  ")).hasSize(50)
    }

    @Test
    fun `5단어 상한은 FULLTEXT 연산자를 지운 뒤에 센다`() {
        search("가가+나나+다다+라라+마마+바바+사사", PostSearchBy.TITLE)
        search("가가\t나나  다다 (라라) 마마 -바바", PostSearchBy.CONTENT)
        assertThat(calls).containsExactly(
            "searchByTitle" to "가가 나나 다다 라라 마마*",
            "searchByContent" to "가가 나나 다다 라라 마마*",
        )
    }

    @Test
    fun `닉네임 검색은 가운데 공백을 글자 그대로 둔다`() {
        search("  별  보는 사람 ", PostSearchBy.NICKNAME)
        assertThat(calls.single()).isEqualTo("findVisibleByTypeAndAuthorNickname" to "별  보는 사람")
    }

    @Test
    fun `50자를 넘는 검색어는 제목·본문·닉네임 모두 400`() {
        for (by in PostSearchBy.entries) {
            assertThatThrownBy { search("가".repeat(51), by) }
                .describedAs(by.name)
                .isInstanceOf(InvalidInputException::class.java)
                .hasMessageContaining("50자")
        }
        assertThat(calls).isEmpty()
    }

    @Test
    fun `여섯 번째 단어부터는 FULLTEXT 식에 들어가지 않는다`() {
        search("가가 나나 다다 라라 마마 바바 사사", PostSearchBy.TITLE)
        assertThat(calls.single()).isEqualTo("searchByTitle" to "가가 나나 다다 라라 마마*")
    }

    @Test
    fun `한 글자 단어뿐인 본문 검색은 400, 제목은 LIKE 로 찾는다`() {
        for (kw in listOf("a", " 별 ", "별 달")) {
            assertThatThrownBy { search(kw, PostSearchBy.CONTENT) }
                .describedAs(kw)
                .isInstanceOf(InvalidInputException::class.java)
                .hasMessage(PostService.CONTENT_SEARCH_TOO_SHORT)
        }
        assertThat(calls).isEmpty()

        search("별", PostSearchBy.TITLE)
        assertThat(calls.single()).isEqualTo("findVisibleByTypeAndTitleLike" to "별")
    }

    @Test
    fun `두 글자 이상 단어가 있으면 본문도 FULLTEXT 로 찾는다`() {
        search("별 관측", PostSearchBy.CONTENT)
        assertThat(calls.single()).isEqualTo("searchByContent" to "별 관측*")
    }

    @Test
    fun `닉네임 검색어의 LIKE 와일드카드는 이스케이프한다`() {
        search("%", PostSearchBy.NICKNAME)
        search("_", PostSearchBy.NICKNAME)
        search(" a!b ", PostSearchBy.NICKNAME)
        assertThat(calls).containsExactly(
            "findVisibleByTypeAndAuthorNickname" to "!%",
            "findVisibleByTypeAndAuthorNickname" to "!_",
            "findVisibleByTypeAndAuthorNickname" to "a!!b",
        )
    }

    @Test
    fun `빈 검색어는 일반 목록`() {
        search("   ", PostSearchBy.CONTENT)
        assertThat(calls.single().first).isEqualTo("findVisibleByType")
    }

    @Test
    fun `관측지 이름 검색도 50자를 넘으면 400`() {
        val siteService = ObservationSiteService(
            mock(ObservationSiteRepository::class.java),
            mock(UserSavedSiteRepository::class.java),
            mock(ReviewPostRepository::class.java),
            postRepo,
            mock(com.project.byeoldori.calendar.repository.ObservationEventRepository::class.java),
        )
        assertThatThrownBy { siteService.searchByName("가".repeat(51)) }
            .isInstanceOf(InvalidInputException::class.java)
        assertThat(siteService.searchByName("  " + "가".repeat(50) + "  ")).isEmpty()
    }
}
