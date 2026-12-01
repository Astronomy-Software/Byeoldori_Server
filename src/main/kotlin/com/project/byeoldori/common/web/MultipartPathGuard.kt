package com.project.byeoldori.common.web

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.multipart.support.StandardServletMultipartResolver
import org.springframework.web.util.UrlPathHelper
import java.nio.charset.StandardCharsets

/**
 * multipart 요청은 파일을 받는 주소에서만 해석한다. 업로드 주소를 추가하면 여기에도 추가한다
 * (MultipartPathGuardTest 가 컨트롤러의 multipart 주소와 같은지 확인한다).
 */
object MultipartPaths {
    val UPLOADS = setOf("/files/image", "/files/upload", "/users/me/profile-image")

    fun allows(request: HttpServletRequest): Boolean =
        request.method == "POST" && UrlPathHelper.defaultInstance.getPathWithinApplication(request) in UPLOADS

    fun isMultipart(request: HttpServletRequest): Boolean =
        request.contentType?.trimStart()?.startsWith("multipart/", ignoreCase = true) == true
}

@Configuration
class MultipartResolverConfig {

    @Bean
    fun multipartResolver() = object : StandardServletMultipartResolver() {
        override fun isMultipart(request: HttpServletRequest): Boolean =
            MultipartPaths.allows(request) && super.isMultipart(request)
    }
}

/**
 * 업로드 주소가 아닌 곳으로 온 multipart 요청을 415 로 거절한다.
 * 인증·CORS 응답이 바뀌지 않도록 Spring Security 뒤, 컨트롤러 앞에서 거절한다.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 10)
class MultipartPathFilter(private val objectMapper: ObjectMapper) : OncePerRequestFilter() {

    override fun shouldNotFilter(request: HttpServletRequest): Boolean =
        !MultipartPaths.isMultipart(request) || MultipartPaths.allows(request)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        response.status = HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = StandardCharsets.UTF_8.name()
        objectMapper.writeValue(response.writer, ApiResponse.fail<Unit>("지원하지 않는 요청 방식입니다."))
    }
}
