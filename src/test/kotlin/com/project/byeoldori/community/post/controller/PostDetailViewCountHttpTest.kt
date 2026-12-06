package com.project.byeoldori.community.post.controller

import com.project.byeoldori.community.common.domain.PostType
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.community.like.repository.LikeRepository
import com.project.byeoldori.community.like.service.LikeService
import com.project.byeoldori.community.post.domain.CommunityPost
import com.project.byeoldori.community.post.repository.*
import com.project.byeoldori.community.post.service.PostService
import com.project.byeoldori.community.post.service.PostViewCounter
import com.project.byeoldori.education.program.repository.EducationProgramRepository
import com.project.byeoldori.observationsites.repository.ObservationSiteRepository
import com.project.byeoldori.security.ClientIpResolver
import com.project.byeoldori.star.service.ContentTargetService
import com.project.byeoldori.user.entity.User
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Duration
import java.util.Optional

/** HTTP 로 본 상세 조회: HEAD 는 GET 핸들러를 타도 조회수를 올리지 않는다(실제 컨트롤러·서비스·조회자 판정). */
class PostDetailViewCountHttpTest {

    private val author = User(id = 1, email = "a@test.com", passwordHash = "x", name = "a", phone = "010", nickname = "작성자")
    private val postRepo = mock(CommunityPostRepository::class.java).also {
        `when`(it.findById(10L)).thenReturn(Optional.of(CommunityPost(id = 10, author = author, type = PostType.FREE, title = "t", content = "c")))
        `when`(it.increaseViewCount(10L)).thenReturn(1)
    }
    private val eduRepo = mock(EducationPostRepository::class.java).also { `when`(it.findById(10L)).thenReturn(Optional.empty()) }

    @Suppress("UNCHECKED_CAST")
    private val ops = (mock(ValueOperations::class.java) as ValueOperations<String, String>).also {
        `when`(it.setIfAbsent(anyString(), anyString(), eq(Duration.ofHours(24)))).thenReturn(true)
    }
    private val redis = mock(StringRedisTemplate::class.java).also { `when`(it.opsForValue()).thenReturn(ops) }
    private val viewCounter = PostViewCounter(redis, ClientIpResolver(""))

    private val service = PostService(
        postRepo, mock(ReviewPostRepository::class.java), eduRepo, mock(PostImageRepository::class.java),
        mock(FreePostRepository::class.java), mock(ObservationSiteRepository::class.java), mock(LikeRepository::class.java),
        mock(EducationRatingRepository::class.java), mock(StorageService::class.java), mock(ContentTargetService::class.java),
        mock(EducationProgramRepository::class.java), mock(UploadedFileService::class.java), viewCounter,
    )
    private val mvc = MockMvcBuilders.standaloneSetup(PostController(service, mock(LikeService::class.java), viewCounter)).build()

    @Test
    fun `HEAD 는 200 이지만 조회수와 Redis 를 건드리지 않고, GET 은 한 번 센다`() {
        assertThat(mvc.perform(head("/community/posts/10").header("X-Forwarded-For", "203.0.113.7")).andReturn().response.status).isEqualTo(200)
        verify(postRepo, never()).increaseViewCount(10L)
        verify(redis, never()).opsForValue()

        assertThat(mvc.perform(get("/community/posts/10").header("X-Forwarded-For", "203.0.113.7")).andReturn().response.status).isEqualTo(200)
        verify(postRepo, times(1)).increaseViewCount(10L)
    }
}
