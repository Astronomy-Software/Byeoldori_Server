package com.project.byeoldori.config

import org.apache.catalina.util.ServerInfo
import org.slf4j.LoggerFactory
import org.springframework.boot.web.embedded.tomcat.TomcatConnectorCustomizer
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer
import org.springframework.boot.web.servlet.context.ServletWebServerInitializedEvent
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.event.EventListener

/**
 * 업로드(multipart) 요청의 파트 한도.
 *
 * Tomcat 10.1.42 부터 파트 헤더가 512바이트를 넘으면 413 으로 거부한다.
 * 파일 이름도 파트 헤더에 들어가는데 한글은 한 글자가 3바이트라, 120~140자를 넘는 이름의 파일이 올라가지 않는다.
 * 이름 255자 + 가장 긴 문서 형식(pptx)일 때 904바이트여서 1024 로 올린다.
 *
 * Tomcat 이 안내하는 최대 메모리는 헤더 크기 × 파트 수 × 최대 연결 수 × 2 다.
 * 헤더 크기만 올리면 이 값이 두 배가 되므로 파트 수를 기본값 50 에서 25 로 함께 줄여 기본값(400MB)과 같게 둔다.
 * 웹과 앱은 요청 하나에 파일 1개만 보낸다. 두 값을 따로 올리거나 끄지(-1) 않는다.
 */
@Configuration
class TomcatMultipartConfig {

    private val log = LoggerFactory.getLogger(javaClass)

    @Bean
    fun multipartPartLimits() = TomcatConnectorCustomizer { connector ->
        connector.maxPartHeaderSize = MAX_PART_HEADER_SIZE
        connector.maxPartCount = MAX_PART_COUNT
    }

    // deploy-bluegreen.sh 가 전환하기 전에 이 줄을 읽어 확인한다. 형식을 바꾸면 스크립트와 테스트도 함께 바꾼다.
    // 위의 상수가 아니라 실행 중인 커넥터와 Tomcat 에서 읽은 값을 남긴다.
    @EventListener
    fun logRuntimeLimits(event: ServletWebServerInitializedEvent) {
        val server = event.webServer as? TomcatWebServer ?: return
        for (connector in server.tomcat.service.findConnectors()) {
            log.info(
                "TOMCAT_RUNTIME version={} maxPartHeaderSize={} maxPartCount={}",
                ServerInfo.getServerNumber(), connector.maxPartHeaderSize, connector.maxPartCount
            )
        }
    }

    companion object {
        const val MAX_PART_HEADER_SIZE = 1024
        const val MAX_PART_COUNT = 25
    }
}
