package com.project.byeoldori.config

import org.apache.catalina.connector.Connector
import org.apache.catalina.util.ServerInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.MultipartAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.boot.web.servlet.context.ServletWebServerInitializedEvent
import org.springframework.context.annotation.Import
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.ResponseBody
import org.springframework.stereotype.Controller
import org.springframework.web.multipart.MultipartFile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * 실제 내장 Tomcat 을 Spring Boot 자동 설정으로 띄워 확인한다(MockMvc 는 Tomcat 의 multipart 해석을 거치지 않는다).
 * DB·Redis 없이 웹 서버만 띄운다.
 */
@SpringBootTest(
    classes = [TomcatMultipartConfigTest.TestApp::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
@ExtendWith(OutputCaptureExtension::class)
class TomcatMultipartConfigTest {

    @ImportAutoConfiguration(
        ServletWebServerFactoryAutoConfiguration::class,
        DispatcherServletAutoConfiguration::class,
        WebMvcAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        MultipartAutoConfiguration::class
    )
    @Import(TomcatMultipartConfig::class, UploadController::class)
    class TestApp

    @Controller
    class UploadController {
        @PostMapping("/upload")
        @ResponseBody
        fun upload(@RequestPart("file") file: MultipartFile): String =
            (file.originalFilename ?: "").map { it.code.toString(16) }.joinToString(",")
    }

    @Autowired
    lateinit var context: ServletWebServerApplicationContext

    @Autowired
    lateinit var config: TomcatMultipartConfig

    private val server get() = context.webServer as TomcatWebServer

    @Test
    fun `실행 중인 커넥터에 두 한도가 적용된다`() {
        val connectors = server.tomcat.service.findConnectors()

        assertEquals(1, connectors.size)
        assertEquals(1024, connectors[0].maxPartHeaderSize)
        assertEquals(25, connectors[0].maxPartCount)
    }

    @Test
    fun `배포 스크립트가 읽는 줄에 실행 중인 커넥터의 값을 남긴다`(output: CapturedOutput) {
        val connector = server.tomcat.service.findConnectors().single()
        try {
            // 상수를 그대로 찍는다면 이 값이 나오지 않는다
            connector.maxPartCount = 7
            config.logRuntimeLimits(ServletWebServerInitializedEvent(server, context))
        } finally {
            connector.maxPartCount = TomcatMultipartConfig.MAX_PART_COUNT
        }

        val lines = output.out.lines().filter { "TOMCAT_RUNTIME version=${ServerInfo.getServerNumber()} maxPartHeaderSize=1024 maxPartCount=7" in it }
        assertEquals(1, lines.size)
    }

    // 윈도우·맥의 이름 한도인 255자. 맥은 한글을 자모로 나눠 보내기도 한다(자모도 한 글자에 3바이트)
    @ParameterizedTest
    @ValueSource(strings = ["가", "ᄀ", "a"])
    fun `파일 이름이 255자인 가장 긴 문서도 올릴 수 있다`(ch: String) {
        val filename = ch.repeat(250) + ".pptx"

        val response = upload(filename)

        assertEquals(200, response.statusCode())
        assertEquals(filename.map { it.code.toString(16) }.joinToString(","), response.body())
    }

    @Test
    fun `최대 메모리 기준(헤더 크기 x 파트 수)이 Tomcat 기본값보다 커지지 않는다`() {
        val default = Connector()
        val ours = Connector().also { TomcatMultipartConfig().multipartPartLimits().customize(it) }

        assertTrue(ours.maxPartHeaderSize > 0 && ours.maxPartCount > 0) { "한도를 끄면(-1) 안 된다" }
        assertTrue(ours.maxPartHeaderSize * ours.maxPartCount <= default.maxPartHeaderSize * default.maxPartCount)
    }

    private fun upload(filename: String): HttpResponse<String> {
        val type = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val body = "--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\n" +
            "Content-Type: $type\r\n\r\nx\r\n--b--\r\n"
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.port}/upload"))
            .header("Content-Type", "multipart/form-data; boundary=b")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
    }
}
