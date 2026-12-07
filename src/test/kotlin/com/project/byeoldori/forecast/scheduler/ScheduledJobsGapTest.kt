package com.project.byeoldori.forecast.scheduler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.project.byeoldori.forecast.config.RetryProperties
import com.project.byeoldori.forecast.service.LiveGridForecastService
import com.project.byeoldori.forecast.service.MidCombinedForecastService
import com.project.byeoldori.forecast.service.MidForecastService
import com.project.byeoldori.forecast.service.MidTempForecastService
import com.project.byeoldori.forecast.service.ShortGridForecastService
import com.project.byeoldori.forecast.service.UltraGridForecastService
import com.project.byeoldori.forecast.snapshot.SnapshotRestore
import com.project.byeoldori.user.service.DeletedAccountResidueScanScheduler
import com.project.byeoldori.user.service.DeletedAccountResidueService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.scheduling.annotation.Scheduled
import reactor.core.publisher.Mono
import java.time.LocalDateTime

/**
 * 예약 작업(@Scheduled) 중 기존 테스트(GridForecastSchedulerTest·RetryTest)가 보지 않던 부분.
 * - 연속 실패 주기 수는 성공하면 0 으로 돌아간다(안 그러면 띄엄띄엄 난 실패가 쌓여 ERROR 알림이 잘못 울린다).
 * - 중기 발표 확인·최신 여부 확인이 실패해도 수집·기동이 멈추지 않는다. 수집이 예외로 끝나도 다음 수집은 돈다.
 * - 정리 cron 은 각자 맞는 서비스를 부른다. 모든 cron 은 서울 시간 기준이다.
 * - 탈퇴 잔여 데이터 세기 스케줄러는 설정으로 켤 때만 생기고, 실패해도 예외를 밖으로 내지 않는다.
 */
class ScheduledJobsGapTest {

    private val ultra = mock(UltraGridForecastService::class.java)
    private val short = mock(ShortGridForecastService::class.java)
    private val live = mock(LiveGridForecastService::class.java)
    private val midLand = mock(MidForecastService::class.java)
    private val midTemp = mock(MidTempForecastService::class.java)
    private val mid = mock(MidCombinedForecastService::class.java)

    private fun scheduler(attempts: Int = 1) =
        GridForecastScheduler(ultra, short, live, RetryProperties(delay = 60, attempts = attempts), midLand, midTemp, mid)

    private val schedulerLog = LoggerFactory.getLogger(GridForecastScheduler::class.java) as Logger
    private val residueLog = LoggerFactory.getLogger(DeletedAccountResidueScanScheduler::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun attach() {
        appender.start()
        schedulerLog.addAppender(appender)
        residueLog.addAppender(appender)
    }

    @AfterEach
    fun detach() {
        schedulerLog.detachAppender(appender)
        residueLog.detachAppender(appender)
    }

    private fun anyTime(): LocalDateTime = org.mockito.ArgumentMatchers.any(LocalDateTime::class.java) ?: LocalDateTime.MIN

    private fun cycleEnds() = appender.list.filter { it.formattedMessage.contains("최대 재시도 횟수") }

    @Test
    fun `성공한 주기가 끼면 연속 실패 수가 0 으로 돌아가 띄엄띄엄 난 실패로는 ERROR 가 나지 않는다`() {
        val s = scheduler()
        val fail = { Mono.error<Void>(IllegalStateException("504 Gateway Timeout")) }

        s.fetchWithRetry("실황", fetchFunction = fail)
        s.fetchWithRetry("실황", fetchFunction = fail)
        s.fetchWithRetry("실황") { Mono.empty() }
        s.fetchWithRetry("실황", fetchFunction = fail)
        s.fetchWithRetry("실황", fetchFunction = fail)

        assertThat(cycleEnds().map { it.level }).containsOnly(Level.WARN).hasSize(4)
        assertThat(cycleEnds().map { it.formattedMessage.substringAfter("연속 ").substringBefore("주기째") })
            .containsExactly("1", "2", "1", "2")

        // 성공 없이 세 번째 연속 실패면 그때 ERROR
        s.fetchWithRetry("실황", fetchFunction = fail)
        assertThat(cycleEnds().last().level).isEqualTo(Level.ERROR)
        assertThat(cycleEnds().last().formattedMessage).contains("연속 3주기째")
    }

    @Test
    fun `연속 실패 수는 수집기(태그)마다 따로 센다`() {
        val s = scheduler()
        val fail = { Mono.error<Void>(IllegalStateException("x")) }
        s.fetchWithRetry("실황", fetchFunction = fail)
        s.fetchWithRetry("실황", fetchFunction = fail)
        s.fetchWithRetry("초단기예보", fetchFunction = fail)

        assertThat(cycleEnds().last().formattedMessage).startsWith("[초단기예보]").contains("연속 1주기째")
    }

    @Test
    fun `당일 발표분 확인(DB)이 실패해도 정기 중기 수집은 그대로 진행한다`() {
        `when`(mid.hasIssue(anyString())).thenThrow(IllegalStateException("db down"))

        scheduler().collectMidCombinedScheduled()

        verify(mid).fetchAndSaveFromApi()
        assertThat(appender.list.map { it.formattedMessage }).anyMatch { it.contains("저장 여부 확인 실패, 수집은 그대로 진행") }
    }

    @Test
    fun `기동 때 중기 최신 여부 확인이 실패하면 보충 수집은 건너뛰고 기동 적재는 정상 끝난다`() {
        `when`(live.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(ultra.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(short.restoreSnapshot(anyString())).thenReturn(SnapshotRestore.FRESH)
        `when`(mid.hasFreshData(anyTime())).thenThrow(IllegalStateException("db down"))

        scheduler().startupLoad().block()

        verify(mid, never()).fetchAndSaveFromApi()
    }

    @Test
    fun `중기 수집이 예외로 끝나도 수집 중 표시가 풀려 다음 수집은 돈다`() {
        `when`(mid.fetchAndSaveFromApi()).thenThrow(IllegalStateException("parse")).thenReturn("ok")
        val s = scheduler(attempts = 1)

        s.collectMidCombinedDirect()
        s.collectMidCombinedDirect()

        verify(mid, times(2)).fetchAndSaveFromApi()
        assertThat(appender.list.map { it.formattedMessage }).noneMatch { it.contains("이미 수집 중이라") }
    }

    @Test
    fun `정리 cron 은 각자의 서비스만 부른다`() {
        val s = scheduler()
        s.deleteOldMidForecasts()
        verify(midLand).deleteOldForecasts()
        verifyNoInteractions(midTemp)

        s.deleteOldMidTempForecasts()
        verify(midTemp).deleteOldForecasts()

        s.deleteOldMidCombinedForecasts()
        verify(mid).deleteOldForecasts(anyTime())
        verify(midLand, times(1)).deleteOldForecasts()
    }

    @Test
    fun `실황·초단기·단기 수집 cron 과 모든 예약 작업의 시간대`() {
        fun scheduled(cls: Class<*>) = cls.methods.mapNotNull { m -> m.getAnnotation(Scheduled::class.java)?.let { m.name to it } }.toMap()
        val grid = scheduled(GridForecastScheduler::class.java)
        assertThat(grid.getValue("clockForLiveForecast").cron).isEqualTo("0 1/10 * * * *")
        assertThat(grid.getValue("clockForUltraForecast").cron).isEqualTo("0 3/10 * * * *")
        assertThat(grid.getValue("clockForShortForecast").cron).isEqualTo("0 15 2/3 * * *")
        assertThat(grid).hasSize(8)

        val residue = scheduled(DeletedAccountResidueScanScheduler::class.java)
        assertThat(residue.getValue("scan").cron).isEqualTo("0 20 4 * * *")

        // 서버 시간대(UTC 컨테이너 등)와 상관없이 서울 기준으로 돈다
        (grid.values + residue.values).forEach { assertThat(it.zone).isEqualTo("Asia/Seoul") }
    }

    @Test
    fun `탈퇴 잔여 데이터 세기 스케줄러는 app_residue-scan_enabled=true 일 때만 생긴다`() {
        val runner = ApplicationContextRunner()
            .withBean(DeletedAccountResidueService::class.java, { mock(DeletedAccountResidueService::class.java) })
            .withUserConfiguration(DeletedAccountResidueScanScheduler::class.java)

        runner.run { assertThat(it).doesNotHaveBean(DeletedAccountResidueScanScheduler::class.java) }
        runner.withPropertyValues("app.residue-scan.enabled=false")
            .run { assertThat(it).doesNotHaveBean(DeletedAccountResidueScanScheduler::class.java) }
        runner.withPropertyValues("app.residue-scan.enabled=true")
            .run { assertThat(it).hasSingleBean(DeletedAccountResidueScanScheduler::class.java) }
    }

    @Test
    fun `탈퇴 잔여 데이터 세기는 결과를 INFO 한 줄로 남기고, 실패하면 WARN 만 남기고 예외를 내지 않는다`() {
        val service = mock(DeletedAccountResidueService::class.java)
        `when`(service.scan())
            .thenReturn(DeletedAccountResidueService.Report(2, 5, 3, 1))
            .thenThrow(IllegalStateException("mongo down"))
        val job = DeletedAccountResidueScanScheduler(service)

        job.scan()
        job.scan()

        val lines = appender.list.filter { it.loggerName == DeletedAccountResidueScanScheduler::class.java.name }
        assertThat(lines.map { it.level }).containsExactly(Level.INFO, Level.WARN)
        assertThat(lines[0].formattedMessage)
            .isEqualTo("[탈퇴 잔여 데이터] 탈퇴 계정 2개, 퀴즈 응시 기록 5건, 참조 없는 업로드 파일 3개(참조 중 1개) — 세기만 함")
        assertThat(lines[1].formattedMessage).isEqualTo("[탈퇴 잔여 데이터] 세기 실패: mongo down")
    }
}
