package com.project.byeoldori.user.service

import com.project.byeoldori.common.exception.ErrorCode
import com.project.byeoldori.common.exception.InternalServerException
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.mail.MailSendException
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.test.util.ReflectionTestUtils
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import java.util.Properties

/**
 * 메일 본문의 링크 조립과 발송 실패 처리. 실제 Thymeleaf 템플릿으로 렌더링하고 SMTP 만 mock 으로 둔다.
 * - 링크는 설정값(app.host-url) 기준이고 끝의 / 는 한 번만 붙는다. 토큰은 쿼리 값으로 인코딩해 다른 파라미터를 끼워 넣을 수 없다.
 * - SMTP 오류(MailException)는 500(EMAIL_SEND_FAILED)으로 바꾸고, 그 밖의 예외는 그대로 올린다.
 */
class EmailServiceTest {

    private val sent = mutableListOf<MimeMessage>()
    private val mailSender: JavaMailSender = mock(JavaMailSender::class.java).also {
        `when`(it.createMimeMessage()).thenAnswer { MimeMessage(Session.getInstance(Properties())) }
        org.mockito.Mockito.doAnswer { inv -> sent += inv.getArgument<MimeMessage>(0); null }
            .`when`(it).send(any(MimeMessage::class.java))
    }
    private val templateEngine = SpringTemplateEngine().apply {
        setTemplateResolver(ClassLoaderTemplateResolver().apply {
            prefix = "templates/"
            suffix = ".html"
            characterEncoding = "UTF-8"
        })
    }

    private fun service(hostUrl: String = "https://byeoldori.example/") = EmailService(mailSender, templateEngine).also {
        ReflectionTestUtils.setField(it, "hostUrl", hostUrl)
        ReflectionTestUtils.setField(it, "fromAddress", "no-reply@byeoldori.example")
    }

    // multipart(mixed → related → html) 안의 HTML 본문. 실제로 나가는 바이트로 직렬화했다가 다시 읽는다(헤더 확정)
    private fun html(original: MimeMessage): String {
        val bytes = java.io.ByteArrayOutputStream().also { original.writeTo(it) }.toByteArray()
        val message = MimeMessage(Session.getInstance(Properties()), java.io.ByteArrayInputStream(bytes))
        fun find(part: Any): String? = when (part) {
            is MimeMultipart -> (0 until part.count).firstNotNullOfOrNull { find(part.getBodyPart(it)) }
            is jakarta.mail.Part ->
                if (part.isMimeType("text/html")) part.content as String else find(part.content)
            else -> null
        }
        return find(message) ?: error("HTML 본문 없음")
    }

    private fun hrefs(body: String) = Regex("href=\"([^\"]+)\"").findAll(body).map { it.groupValues[1].replace("&amp;", "&") }.toList()

    @Test
    fun `비밀번호 재설정 링크는 설정한 호스트의 reset-password 로 가고 끝의 슬래시는 한 번만 붙는다`() {
        service("https://byeoldori.example/").sendPasswordResetLink("u@test.com", "홍길동", "abc-123")

        val msg = sent.single()
        assertThat(msg.getRecipients(Message.RecipientType.TO).map { (it as InternetAddress).address }).containsExactly("u@test.com")
        assertThat((msg.from.single() as InternetAddress).address).isEqualTo("no-reply@byeoldori.example")
        assertThat(msg.subject).isEqualTo("[별도리] 비밀번호 재설정 안내")
        val body = html(msg)
        assertThat(hrefs(body)).contains("https://byeoldori.example/reset-password?token=abc-123")
        assertThat(body).contains("홍길동")
    }

    @Test
    fun `인증 링크는 설정한 호스트의 auth-verify-email 로 간다`() {
        service("https://byeoldori.example").sendEmailVerification("u@test.com", "tok-1")

        val body = html(sent.single())
        assertThat(hrefs(body)).contains("https://byeoldori.example/auth/verify-email?token=tok-1")
        assertThat(sent.single().subject).isEqualTo("[별도리] 이메일 인증을 완료해주세요")
    }

    @Test
    fun `토큰에 & = 공백 같은 문자가 있어도 쿼리 값으로 인코딩돼 다른 파라미터를 끼워 넣을 수 없다`() {
        val svc = service()
        svc.sendPasswordResetLink("u@test.com", "홍길동", "a b&next=https://evil.example")
        svc.sendEmailVerification("u@test.com", "x&y=1")

        val resetHref = hrefs(html(sent[0])).single { "reset-password" in it }
        val verifyHref = hrefs(html(sent[1])).single { "verify-email" in it }
        assertThat(resetHref).isEqualTo("https://byeoldori.example/reset-password?token=a%20b%26next%3Dhttps://evil.example")
        assertThat(org.springframework.web.util.UriComponentsBuilder.fromUriString(resetHref).build().queryParams.keys)
            .containsExactly("token")
        assertThat(verifyHref).isEqualTo("https://byeoldori.example/auth/verify-email?token=x%26y%3D1")
    }

    @Test
    fun `이름에 HTML 이 들어 있어도 본문에서 이스케이프된다`() {
        service().sendPasswordResetLink("u@test.com", "<script>alert(1)</script>", "t")

        val body = html(sent.single())
        assertThat(body).doesNotContain("<script>alert(1)</script>")
        assertThat(body).contains("&lt;script&gt;")
    }

    @Test
    fun `SMTP 오류는 EMAIL_SEND_FAILED 500 으로 바꾸고, 그 밖의 예외는 그대로 올린다`() {
        doThrow(MailSendException("smtp down")).`when`(mailSender).send(any(MimeMessage::class.java))
        val svc = service()

        for (send in listOf<() -> Unit>(
            { svc.sendPasswordResetLink("u@test.com", "홍길동", "t") },
            { svc.sendEmailVerification("u@test.com", "t") },
            { svc.sendTemporaryPassword("u@test.com", "홍길동", "Tmp12345!") },
        )) {
            assertThatThrownBy { send() }
                .isInstanceOf(InternalServerException::class.java)
                .hasMessage(ErrorCode.EMAIL_SEND_FAILED.message)
        }

        doThrow(IllegalStateException("bug")).`when`(mailSender).send(any(MimeMessage::class.java))
        assertThatThrownBy { svc.sendEmailVerification("u@test.com", "t") }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `임시 비밀번호 메일은 비밀번호를 본문에 넣는다`() {
        service().sendTemporaryPassword("u@test.com", "홍길동", "Tmp12345!")

        val msg = sent.single()
        assertThat(msg.subject).isEqualTo("[별도리] 임시 비밀번호 안내")
        assertThat(html(msg)).contains("Tmp12345!")
    }
}
