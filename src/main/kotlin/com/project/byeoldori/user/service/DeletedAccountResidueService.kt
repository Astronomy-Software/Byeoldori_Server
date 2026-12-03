package com.project.byeoldori.user.service

import com.project.byeoldori.community.common.repository.UploadedFileRepository
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.education.program.repository.QuizAttemptRepository
import com.project.byeoldori.user.repository.UserRepository
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * 탈퇴 뒤에 남은 개인 데이터를 센다(지우지 않는다).
 * 탈퇴 때 퀴즈 응시 기록(MongoDB)과 프로필 사진 파일은 커밋 뒤에 지우는데, 그 순간 실패하면 경고만 남고 다시 시도하지 않는다.
 * 실제 정리 작업을 만들기 전에, 대상이 무엇이고 몇 건인지부터 확인한다.
 * 대상: 탈퇴한 계정(deletedAt 있음)의 퀴즈 응시 기록, 탈퇴한 계정이 올린 파일(업로드 기록 기준) 중 어디서도 참조하지 않는 것.
 */
@Service
class DeletedAccountResidueService(
    private val users: UserRepository,
    private val quizAttempts: QuizAttemptRepository,
    private val uploadedFiles: UploadedFileRepository,
    private val uploadedFileService: UploadedFileService,
) {
    data class Report(
        val deletedAccounts: Int,
        val quizAttempts: Long,
        val unreferencedFiles: Int,
        val referencedFiles: Int,   // 탈퇴 계정이 올렸지만 아직 게시글 등에서 쓰는 파일(정리 대상 아님)
    )

    @Transactional(readOnly = true)
    fun scan(): Report {
        val ids = users.findDeletedIds()
        if (ids.isEmpty()) return Report(0, 0, 0, 0)
        var quiz = 0L
        var unreferenced = 0
        var referenced = 0
        ids.chunked(CHUNK).forEach { chunk ->
            quiz += quizAttempts.countByUserIdIn(chunk)
            uploadedFiles.findAllByUploaderIdIn(chunk).forEach {
                if (uploadedFileService.isReferenced(it.url)) referenced++ else unreferenced++
            }
        }
        return Report(ids.size, quiz, unreferenced, referenced)
    }

    private companion object {
        const val CHUNK = 500
    }
}

/** app.residue-scan.enabled=true 일 때만 하루 한 번 센 결과를 로그로 남긴다(기본은 꺼짐). */
@Component
@ConditionalOnProperty(name = ["app.residue-scan.enabled"], havingValue = "true")
class DeletedAccountResidueScanScheduler(private val service: DeletedAccountResidueService) {
    private val log = LoggerFactory.getLogger(this::class.java)

    @Scheduled(cron = "0 20 4 * * *", zone = "Asia/Seoul")
    fun scan() {
        try {
            val r = service.scan()
            log.info(
                "[탈퇴 잔여 데이터] 탈퇴 계정 {}개, 퀴즈 응시 기록 {}건, 참조 없는 업로드 파일 {}개(참조 중 {}개) — 세기만 함",
                r.deletedAccounts, r.quizAttempts, r.unreferencedFiles, r.referencedFiles,
            )
        } catch (e: Exception) {
            log.warn("[탈퇴 잔여 데이터] 세기 실패: {}", e.message)
        }
    }
}
