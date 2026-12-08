package com.project.byeoldori.community.common.service

import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.Storage
import com.google.cloud.storage.StorageOptions
import com.project.byeoldori.common.exception.InvalidInputException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.MockedStatic
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.mock.web.MockMultipartFile
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.zip.CRC32
import javax.imageio.ImageIO

/**
 * GCS 저장소. GCS 클라이언트(StorageOptions.getDefaultInstance().service)를 mock 으로 바꿔 올리는 객체 이름·형식·바이트와
 * 삭제 대상, 거부 조건을 확인한다(실제 버킷·자격 증명 없이).
 */
class GcsStorageServiceTest {

    private val bucket = "byeoldori-test"
    private val publicBase = "https://storage.googleapis.com/byeoldori-test/"
    private val gcs: Storage = mock(Storage::class.java)
    private lateinit var optionsStatic: MockedStatic<StorageOptions>

    private val created = mutableListOf<Pair<BlobInfo, ByteArray>>()

    @BeforeEach
    fun setUp() {
        val options = mock(StorageOptions::class.java)
        `when`(options.service).thenReturn(gcs)
        optionsStatic = mockStatic(StorageOptions::class.java)
        optionsStatic.`when`<StorageOptions> { StorageOptions.getDefaultInstance() }.thenReturn(options)
        `when`(gcs.create(any(BlobInfo::class.java), any(ByteArray::class.java))).thenAnswer { inv ->
            created += inv.getArgument<BlobInfo>(0) to inv.getArgument<ByteArray>(1)
            null
        }
    }

    @AfterEach
    fun tearDown() = optionsStatic.close()

    private fun service(maxMegaPixels: Int = 50) =
        GcsStorageService(bucket, publicBase, listOf("image/jpeg", "image/png", "image/webp", "image/gif"), maxMegaPixels)

    private val secret = "GPS-37.5665N-126.9780E-SECRET"

    private fun pngBytes(w: Int = 800, h: Int = 600): ByteArray =
        ByteArrayOutputStream().also { ImageIO.write(BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()

    /** IHDR 뒤에 촬영 정보처럼 보이는 tEXt 청크를 끼운 PNG */
    private fun pngWithText(): ByteArray {
        val base = pngBytes()
        val type = "tEXt".toByteArray(Charsets.ISO_8859_1)
        val data = "Comment\u0000$secret".toByteArray(Charsets.ISO_8859_1)
        val crc = CRC32().apply { update(type); update(data) }.value
        val n = data.size
        val chunk = byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte()) + type + data +
            byteArrayOf((crc shr 24).toByte(), (crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte())
        return base.copyOfRange(0, 33) + chunk + base.copyOfRange(33, base.size)
    }

    private fun today() = LocalDate.now(ZoneId.of("Asia/Seoul")).toString().replace("-", "/")

    private val uuidRe = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"

    @Test
    fun `이미지는 images 날짜 경로에 메타데이터를 지운 바이트로 올리고, 같은 uuid 썸네일(JPEG)도 올린 뒤 공개 URL 을 돌려준다`() {
        val day = today()
        val url = service().storeImage(MockMultipartFile("file", "a.png", "image/png", pngWithText()))

        assertThat(created).hasSize(2)
        val (orig, origBytes) = created[0]
        val (thumb, thumbBytes) = created[1]
        assertThat(orig.bucket).isEqualTo(bucket)
        assertThat(orig.name).matches("images/$day/$uuidRe\\.png")
        assertThat(orig.contentType).isEqualTo("image/png")
        assertThat(String(origBytes, Charsets.ISO_8859_1)).doesNotContain(secret)
        assertThat(ImageIO.read(origBytes.inputStream()).width).isEqualTo(800)

        val uuid = orig.name.substringAfterLast('/').substringBefore('.')
        assertThat(thumb.bucket).isEqualTo(bucket)
        assertThat(thumb.name).isEqualTo("thumbnails/$day/$uuid.jpg")
        assertThat(thumb.contentType).isEqualTo("image/jpeg")
        assertThat(ImageIO.read(thumbBytes.inputStream()).width).isLessThanOrEqualTo(400)

        // 끝 슬래시는 한 번만
        assertThat(url).isEqualTo("https://storage.googleapis.com/byeoldori-test/${orig.name}")
        assertThat(service().isOwnUrl(url)).isTrue()
    }

    @Test
    fun `썸네일 업로드가 실패해도 원본 업로드는 성공으로 끝난다`() {
        `when`(gcs.create(any(BlobInfo::class.java), any(ByteArray::class.java))).thenAnswer { inv ->
            val info = inv.getArgument<BlobInfo>(0)
            if (info.name.startsWith("thumbnails/")) throw RuntimeException("GCS 503")
            created += info to inv.getArgument<ByteArray>(1)
            null
        }

        val url = service().storeImage(MockMultipartFile("file", "a.png", "image/png", pngBytes()))

        assertThat(created.map { it.first.name }).singleElement().satisfies({ assertThat(it).startsWith("images/") })
        assertThat(url).endsWith(created.single().first.name)
    }

    @Test
    fun `빈 파일·허용하지 않는 형식·이미지가 아닌 내용·화소 상한 초과·지울 수 없는 이미지는 400 이고 아무것도 올리지 않는다`() {
        val s = service(maxMegaPixels = 1)
        assertThatThrownBy { s.storeImage(MockMultipartFile("file", "a.png", "image/png", ByteArray(0))) }
            .isInstanceOf(InvalidInputException::class.java)
        assertThatThrownBy { s.storeImage(MockMultipartFile("file", "a.svg", "image/svg+xml", "<svg/>".toByteArray())) }
            .isInstanceOf(InvalidInputException::class.java)
        // 선언은 PNG 인데 내용은 HTML
        assertThatThrownBy { s.storeImage(MockMultipartFile("file", "a.png", "image/png", "<html><script>x</script>".toByteArray())) }
            .isInstanceOf(InvalidInputException::class.java).hasMessageContaining("유효한 이미지")
        // 2000x1000 = 2MP > 1MP
        assertThatThrownBy { s.storeImage(MockMultipartFile("file", "a.png", "image/png", pngBytes(2000, 1000))) }
            .isInstanceOf(InvalidInputException::class.java)
        // 헤더는 멀쩡하지만 끝(IEND)이 잘려 메타데이터를 지울 수 없는 PNG → 원본 그대로 공개하지 않는다
        val truncated = pngBytes(10, 10).let { it.copyOfRange(0, it.size - 6) }
        assertThatThrownBy { s.storeImage(MockMultipartFile("file", "a.png", "image/png", truncated)) }
            .isInstanceOf(InvalidInputException::class.java)

        verify(gcs, never()).create(any(BlobInfo::class.java), any(ByteArray::class.java))
    }

    @Test
    fun `octet-stream 으로 선언돼도 내용이 이미지면 받는다(형식은 내용 기준)`() {
        service().storeImage(MockMultipartFile("file", "a.bin", "application/octet-stream", pngBytes(20, 20)))
        assertThat(created.first().first.name).endsWith(".png")
        assertThat(created.first().first.contentType).isEqualTo("image/png")
    }

    @Test
    fun `원본 삭제는 그 객체와 같은 uuid 썸네일을 함께 지우고, 첨부는 썸네일을 찾지 않는다`() {
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        `when`(gcs.delete(anyString(), anyString())).thenReturn(true)

        service().deleteImageByUrl("https://storage.googleapis.com/byeoldori-test/images/2026/12/01/$uuid.png")
        verify(gcs).delete(bucket, "images/2026/12/01/$uuid.png")
        verify(gcs).delete(bucket, "thumbnails/2026/12/01/$uuid.jpg")

        service().deleteImageByUrl("https://storage.googleapis.com/byeoldori-test/files/2026/12/01/abc.pdf")
        verify(gcs).delete(bucket, "files/2026/12/01/abc.pdf")
        verify(gcs, never()).delete(bucket, "thumbnails/2026/12/01/abc.jpg")
    }

    @Test
    fun `원본이 이미 없어도(false) 예외 없이 썸네일 정리까지 하고, GCS 오류는 삼킨다`() {
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        `when`(gcs.delete(anyString(), anyString())).thenReturn(false)
        service().deleteImageByUrl("https://storage.googleapis.com/byeoldori-test/images/2026/12/01/$uuid.webp")
        verify(gcs).delete(bucket, "thumbnails/2026/12/01/$uuid.jpg")

        `when`(gcs.delete(anyString(), anyString())).thenThrow(RuntimeException("GCS 500"))
        service().deleteImageByUrl("https://storage.googleapis.com/byeoldori-test/images/2026/12/02/$uuid.png") // 예외가 새지 않는다
    }

    @Test
    fun `외부 URL 은 지우지 않는다`() {
        service().deleteImageByUrl("https://evil.example.com/byeoldori-test/images/2026/12/01/x.png")
        service().deleteImageByUrl("http://localhost:8080/files/2026/12/01/x.png")
        // 접두어만 같은 형제 버킷 주소와 경로 조작 주소
        service().deleteImageByUrl("https://storage.googleapis.com/byeoldori-test-other/images/2026/12/01/x.png")
        service().deleteImageByUrl("https://storage.googleapis.com/byeoldori-test/../other/x.png")
        service().deleteImageByUrl("https://storage.googleapis.com/byeoldori-test")
        verifyNoInteractions(gcs)
    }

    @Test
    fun `isOwnUrl 은 우리 공개 주소 아래의 안전한 경로만 인정한다`() {
        val s = service()
        assertThat(s.isOwnUrl("https://storage.googleapis.com/byeoldori-test/images/2026/12/01/a.png")).isTrue()
        assertThat(s.isOwnUrl("https://storage.googleapis.com/byeoldori-test/../other-bucket/a.png")).isFalse()
        assertThat(s.isOwnUrl("https://storage.googleapis.com/byeoldori-test/images/%2e%2e/a.png")).isFalse()
        assertThat(s.isOwnUrl("https://storage.googleapis.com/byeoldori-test-other/images/a.png")).isFalse()
        assertThat(s.isOwnUrl("https://evil.example.com/byeoldori-test/images/a.png")).isFalse()
    }

    @Test
    fun `첨부는 files 날짜 경로에 확장자를 지켜 올리고 Content-Type 을 넘긴다, 허용하지 않는 확장자는 거부`() {
        val pdf = "%PDF-1.7\n...".toByteArray()
        val url = service().storeFile(MockMultipartFile("file", "보고서.PDF", "application/pdf", pdf))

        val (info, bytes) = created.single()
        assertThat(info.name).matches("files/\\d{4}/\\d{2}/\\d{2}/[0-9a-f]{32}\\.pdf")
        assertThat(info.contentType).isEqualTo("application/pdf")
        assertThat(bytes).isEqualTo(pdf)
        assertThat(url).isEqualTo("https://storage.googleapis.com/byeoldori-test/${info.name}")

        assertThatThrownBy { service().storeFile(MockMultipartFile("file", "run.sh", "text/x-sh", "echo".toByteArray())) }
            .isInstanceOf(InvalidInputException::class.java)
        assertThatThrownBy { service().storeFile(MockMultipartFile("file", "x.svg", "image/svg+xml", "<svg/>".toByteArray())) }
            .isInstanceOf(InvalidInputException::class.java)
        assertThat(created).hasSize(1)
    }

    @Test
    fun `이미지 첨부는 촬영 정보를 지운 바이트로 올린다`() {
        service().storeFile(MockMultipartFile("file", "photo.png", "image/png", pngWithText()))
        assertThat(String(created.single().second, Charsets.ISO_8859_1)).doesNotContain(secret)
    }

    @Test
    fun `교육 JSON 은 application-json 만 json 날짜 경로에 올린다`() {
        val body = """{"title":"별자리"}""".toByteArray()
        val url = service().storeJson(MockMultipartFile("file", "p.json", "application/json", body))
        val (info, bytes) = created.single()
        assertThat(info.name).matches("json/\\d{4}/\\d{2}/\\d{2}/[0-9a-f]{32}\\.json")
        assertThat(info.contentType).isEqualTo("application/json")
        assertThat(bytes).isEqualTo(body)
        assertThat(url).endsWith(info.name)

        assertThatThrownBy { service().storeJson(MockMultipartFile("file", "p.json", "text/plain", body)) }
            .isInstanceOf(InvalidInputException::class.java)
        assertThatThrownBy { service().storeJson(MockMultipartFile("file", "p.json", "application/json", ByteArray(0))) }
            .isInstanceOf(InvalidInputException::class.java)
        assertThat(created).hasSize(1)
    }
}
