package com.project.byeoldori.common.web

import com.project.byeoldori.community.common.controller.FileController
import com.project.byeoldori.user.controller.UserController
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.MultipartAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.core.Ordered
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.core.annotation.Order
import org.springframework.http.MediaType
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.ResponseBody
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.multipart.MultipartFile
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/** 실제 Tomcat 을 띄워, 업로드 주소가 아니면 multipart 본문을 읽지 않는지 확인한다(작은 요청 하나씩만 보낸다). */
class MultipartPathGuardTest {

    @ImportAutoConfiguration(
        ServletWebServerFactoryAutoConfiguration::class,
        DispatcherServletAutoConfiguration::class,
        WebMvcAutoConfiguration::class,
        JacksonAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        MultipartAutoConfiguration::class,
        ErrorMvcAutoConfiguration::class
    )
    @Import(TestController::class, RecordingFilter::class)
    class TestApp

    @Import(MultipartResolverConfig::class, MultipartPathFilter::class)
    class Guard

    @Controller
    class TestController {
        @PostMapping("/files/upload")
        @ResponseBody
        fun upload(@RequestPart("file") file: MultipartFile) = "받음 ${file.originalFilename}"

        @GetMapping("/files/upload")
        @ResponseBody
        fun get(@RequestParam(required = false) file: String?) = "조회 $file"

        @GetMapping("/query")
        @ResponseBody
        fun query(@RequestParam(required = false) value: String?) = "값=$value"

        @PostMapping("/json")
        @ResponseBody
        fun json(@RequestBody body: Map<String, Any?>) = "json $body"

        @PostMapping("/error-page")
        fun error(response: HttpServletResponse) = response.sendError(400)
    }

    /** 파라미터·파트를 읽는 호출을 적는다. */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    class RecordingFilter : OncePerRequestFilter() {
        override fun shouldNotFilterErrorDispatch() = false

        override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
            val type = request.dispatcherType.name
            chain.doFilter(object : HttpServletRequestWrapper(request) {
                private fun note(name: String) { calls += "$type:$name" }
                override fun getParameter(name: String?): String? { note("getParameter"); return super.getParameter(name) }
                override fun getParameterValues(name: String?): Array<String>? { note("getParameterValues"); return super.getParameterValues(name) }
                override fun getParameterMap(): MutableMap<String, Array<String>> { note("getParameterMap"); return super.getParameterMap() }
                override fun getParameterNames(): java.util.Enumeration<String> { note("getParameterNames"); return super.getParameterNames() }
                override fun getParts(): MutableCollection<jakarta.servlet.http.Part> { note("getParts"); return super.getParts() }
                override fun getPart(name: String?): jakarta.servlet.http.Part? { note("getPart"); return super.getPart(name) }
            }, response)
        }
    }

    companion object {
        val calls = CopyOnWriteArrayList<String>()

        private fun start(vararg sources: Class<*>) = SpringApplicationBuilder(*sources)
            .web(WebApplicationType.SERVLET)
            .properties("server.port=0", "server.address=127.0.0.1", "spring.config.name=none", "spring.main.banner-mode=off")
            .run() as ServletWebServerApplicationContext

        private val guarded by lazy { start(TestApp::class.java, Guard::class.java) }

        @AfterAll
        @JvmStatic
        fun stop() {
            guarded.close()
        }
    }

    @BeforeEach
    fun clear() = calls.clear()

    private fun send(
        server: ServletWebServerApplicationContext, method: String, path: String,
        type: String = "multipart/form-data; boundary=b", field: String = "value"
    ): Pair<Int, String> {
        val disposition = if (field == "file") "name=\"file\"; filename=\"a.txt\"" else "name=\"$field\""
        val body = "--b\r\nContent-Disposition: form-data; $disposition\r\n\r\nx\r\n--b--\r\n"
        Socket("127.0.0.1", server.webServer.port).use { s ->
            s.soTimeout = 10000
            s.getOutputStream().write(
                ("$method $path HTTP/1.1\r\nHost: a\r\nConnection: close\r\nContent-Type: $type\r\n" +
                    "Content-Length: ${body.length}\r\n\r\n$body").toByteArray()
            )
            val text = s.getInputStream().readAllBytes().toString(Charsets.UTF_8)
            return text.substringAfter(' ').take(3).toInt() to text.substringAfter("\r\n\r\n")
        }
    }

    @Test
    fun `업로드 주소의 POST 는 그대로 받는다`() {
        val (status, body) = send(guarded, "POST", "/files/upload", field = "file")

        assertEquals(200, status)
        assertTrue("받음 a.txt" in body)
    }

    @Test
    fun `업로드 주소가 아니면 415 로 거절하고 파라미터와 파트를 읽지 않는다`() {
        val cases = listOf(
            "GET" to "/query", "GET" to "/query?value=1", "POST" to "/json", "POST" to "/error-page", "POST" to "/none",
            "GET" to "/files/upload", "PUT" to "/files/upload",
            "POST" to "/files/upload/", "POST" to "/files/Upload", "POST" to "/files/upload/x", "POST" to "/error"
        )
        for ((method, path) in cases) {
            calls.clear()
            val (status, body) = send(guarded, method, path)

            assertEquals(415, status) { "$method $path" }
            assertTrue("지원하지 않는 요청 방식입니다." in body) { "$method $path $body" }
            assertEquals(emptyList<String>(), calls.toList()) { "$method $path" }
        }
    }

    @Test
    fun `Content-Type 표기를 바꿔도 거절한다`() {
        for (type in listOf("Multipart/Form-Data; boundary=b", "MULTIPART/FORM-DATA;boundary=b", "multipart/mixed; boundary=b", "multipart/form-data")) {
            calls.clear()
            assertEquals(415, send(guarded, "GET", "/query", type).first) { type }
            assertEquals(emptyList<String>(), calls.toList()) { type }
        }
    }

    @Test
    fun `multipart 가 아닌 요청은 그대로 처리한다`() {
        assertEquals(200, send(guarded, "GET", "/query?value=1", "text/plain").first)
        assertEquals(200, send(guarded, "GET", "/query", "application/x-www-form-urlencoded").first)
    }

    @Test
    fun `허용한 주소가 컨트롤러의 multipart 주소와 같다`() {
        val found = listOf(FileController::class.java, UserController::class.java).flatMap { type ->
            val base = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping::class.java)!!.path.single()
            type.declaredMethods.mapNotNull { AnnotatedElementUtils.findMergedAnnotation(it, RequestMapping::class.java) }
                .filter { m -> m.consumes.any { it.startsWith(MediaType.MULTIPART_FORM_DATA_VALUE) } }
                .map { base + it.path.single() }
        }

        assertEquals(MultipartPaths.UPLOADS, found.toSet())
    }
}
