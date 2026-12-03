package com.project.byeoldori.user.service

import com.project.byeoldori.common.exception.*
import jakarta.mail.MessagingException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.mail.MailException
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper
import org.springframework.stereotype.Service
import org.springframework.web.util.UriComponentsBuilder
import org.thymeleaf.TemplateEngine
import org.thymeleaf.context.Context
import jakarta.mail.internet.MimeUtility
import jakarta.mail.internet.InternetAddress

@Service
class EmailService(
    private val mailSender: JavaMailSender,
    private val templateEngine: TemplateEngine
) {
    private val logger = LoggerFactory.getLogger(this::class.java)

    @Value("\${app.host-url}")
    private lateinit var hostUrl: String

    // 보내는 주소(From). SMTP 로그인 계정과 분리한다 — Gmail 계정에 '다른 주소로 보내기' 별칭으로
    // 등록된 주소만 그대로 나가고, 등록되지 않은 주소면 Gmail 이 로그인 계정 주소로 바꿔 보낸다.
    @Value("\${app.mail.from}")
    private lateinit var fromAddress: String

    fun sendEmailVerification(toEmail: String, token: String) {
        sendVerificationEmail(toEmail, token)
    }

    fun sendPasswordResetLink(to: String, name: String, token: String) {
        try {
            val resetUrl = UriComponentsBuilder
                .fromUriString(hostUrl.trimEnd('/'))
                .path("/reset-password")
                .queryParam("token", token)
                .build()
                .encode(java.nio.charset.StandardCharsets.UTF_8)
                .toUriString()

            val message = mailSender.createMimeMessage()
            val helper = MimeMessageHelper(message, true, "UTF-8")

            helper.setTo(to)
            helper.setFrom(InternetAddress(fromAddress, MimeUtility.encodeText("별도리", "UTF-8", "B")))
            helper.setSubject(MimeUtility.encodeText("[별도리] 비밀번호 재설정 안내", "UTF-8", "B"))
            helper.setText(buildPasswordResetBody(name, resetUrl), true)

            mailSender.send(message)
        } catch (e: Exception) {
            // SMTP 오류는 jakarta MessagingException 이 아니라 Spring 의 MailException(런타임)으로 나온다
            if (e !is MessagingException && e !is MailException) throw e
            logger.error("비밀번호 재설정 메일 전송 실패: {}", e.message)
            throw InternalServerException(ErrorCode.EMAIL_SEND_FAILED.message)
        }
    }

    private fun buildPasswordResetBody(name: String, resetUrl: String): String {
        val ctx = Context().apply {
            setVariable("name", name)
            setVariable("resetUrl", resetUrl)
        }
        return templateEngine.process("password-reset", ctx)
    }

    fun sendTemporaryPassword(to: String, name: String, tempPassword: String) {
        try {
            val message = mailSender.createMimeMessage()
            val helper = MimeMessageHelper(message, true, "UTF-8")

            helper.setTo(to)
            helper.setFrom(InternetAddress(fromAddress, MimeUtility.encodeText("별도리", "UTF-8", "B")))
            helper.setSubject(MimeUtility.encodeText("[별도리] 임시 비밀번호 안내", "UTF-8", "B"))
            helper.setText(buildTemporaryPasswordBody(name, tempPassword), true)

            mailSender.send(message)
        } catch (e: Exception) {
            // SMTP 오류는 jakarta MessagingException 이 아니라 Spring 의 MailException(런타임)으로 나온다
            if (e !is MessagingException && e !is MailException) throw e
            logger.error("임시 비밀번호 메일 전송 실패: {}", e.message)
            throw InternalServerException(ErrorCode.EMAIL_SEND_FAILED.message)
        }
    }

    private fun buildTemporaryPasswordBody(name: String, tempPassword: String): String {
        val ctx = Context().apply {
            setVariable("name", name)
            setVariable("tempPassword", tempPassword)
            setVariable("loginUrl", hostUrl.trimEnd('/'))
        }
        return templateEngine.process("temporary-password", ctx)
    }

    fun sendVerificationEmail(to: String, token: String) {
        try {
            val message = mailSender.createMimeMessage()
            val helper = MimeMessageHelper(message, true, "UTF-8")

            helper.setTo(to)
            helper.setFrom(InternetAddress(fromAddress, MimeUtility.encodeText("별도리", "UTF-8", "B")))
            helper.setSubject(MimeUtility.encodeText("[별도리] 이메일 인증을 완료해주세요", "UTF-8", "B"))
            helper.setText(buildEmailBody(token), true)

            mailSender.send(message)
        } catch (e: Exception) {
            // SMTP 오류는 jakarta MessagingException 이 아니라 Spring 의 MailException(런타임)으로 나온다
            if (e !is MessagingException && e !is MailException) throw e
            logger.error("이메일 인증 메일 전송 실패: {}", e.message)
            throw InternalServerException(ErrorCode.EMAIL_SEND_FAILED.message)
        }
    }

    private fun buildEmailBody(token: String): String {
        val verificationUrl = UriComponentsBuilder
            .fromUriString(hostUrl.trimEnd('/'))
            .path("/auth/verify-email")
            .queryParam("token", token)
            .build()
            .encode(java.nio.charset.StandardCharsets.UTF_8)
            .toUriString()

        val context = Context().apply {
            setVariable("verificationUrl", verificationUrl)
        }
        return templateEngine.process("email-verification", context)
    }
}