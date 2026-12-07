package com.project.byeoldori.forecast.controller

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.project.byeoldori.forecast.service.ForeCastService
import com.project.byeoldori.forecast.service.MidCombinedForecastService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.slf4j.LoggerFactory

/** 날씨 API 는 기기의 현재 위치로 불리므로, 요청 좌표가 어떤 로그에도 남지 않아야 한다. */
class WeatherControllerLogTest {

    @Test
    fun `실황·예보·요약 호출은 요청 좌표를 로그에 남기지 않는다`() {
        val controller = WeatherController(mock(ForeCastService::class.java), mock(MidCombinedForecastService::class.java))
        val root = LoggerFactory.getLogger("com.project.byeoldori") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val previous = root.level
        root.level = Level.DEBUG
        root.addAppender(appender)
        try {
            val lat = 37.123456
            val lon = 127.654321
            runCatching { controller.getLiveWeather(lat, lon) }
            runCatching { controller.getForecastData(lat, lon) }
            runCatching { controller.getSummary(lat, lon) }
        } finally {
            root.detachAppender(appender)
            root.level = previous
        }
        val messages = appender.list.map { it.formattedMessage }
        assertThat(messages).noneMatch { it.contains("37.12") || it.contains("127.65") }
    }
}
