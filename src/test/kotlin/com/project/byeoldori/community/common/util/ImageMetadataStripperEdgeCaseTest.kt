package com.project.byeoldori.community.common.util

import com.project.byeoldori.common.exception.InvalidInputException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.CRC32
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * 메타데이터 제거 경계 사례(ImageMetadataStripperTest 가 보지 않는 부분).
 * 리틀 엔디언 EXIF, 범위 밖 Orientation, 크기 모름, 프로그레시브 JPEG(스캔 여러 개), 채움 바이트, APP14,
 * "Exif" 접두어가 붙은 PNG eXIf, 여러 프레임 GIF 와 ANIMEXTS, WebP 의 홀수 크기 청크, 지원하지 않는 형식.
 */
class ImageMetadataStripperEdgeCaseTest {

    private val secret = "GPS-35.1796N-129.0756E-SECRET"
    private val exifHeader = "Exif".toByteArray() + byteArrayOf(0, 0)

    private fun gradient(w: Int, h: Int) = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { img ->
        for (y in 0 until h) for (x in 0 until w) img.setRGB(x, y, ((x * 255 / w) shl 16) or ((y * 255 / h) shl 8) or 0x30)
    }

    private fun encode(img: BufferedImage, format: String) = ByteArrayOutputStream().also { ImageIO.write(img, format, it) }.toByteArray()
    private fun decode(b: ByteArray) = ImageIO.read(ByteArrayInputStream(b))!!
    private fun pixels(img: BufferedImage) = img.getRGB(0, 0, img.width, img.height, null, 0, img.width)
    private fun ByteArray.has(s: String) = String(this, Charsets.ISO_8859_1).contains(s)

    private fun segment(marker: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + payload
    }

    private fun jpegWith(base: ByteArray, vararg segments: ByteArray): ByteArray {
        val app0End = 4 + (((base[4].toInt() and 0xFF) shl 8) or (base[5].toInt() and 0xFF))
        return base.copyOfRange(0, app0End) + segments.fold(ByteArray(0)) { a, b -> a + b } + base.copyOfRange(app0End, base.size)
    }

    /** 리틀 엔디언("II") TIFF, IFD0 에 Orientation 하나(형식 [type]) + 비밀 문자열 */
    private fun tiffLE(orientation: Int, type: Int = 3) = byteArrayOf(
        0x49, 0x49, 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00,
        0x01, 0x00,
        0x12, 0x01, type.toByte(), 0x00, 0x01, 0x00, 0x00, 0x00, orientation.toByte(), 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00,
    ) + secret.toByteArray()

    @Test
    fun `리틀 엔디언 EXIF 의 Orientation 도 읽고, 크기를 모르면(0) 재인코딩 없이 Orientation 태그만 남긴다`() {
        val base = encode(gradient(48, 32), "jpeg")
        val src = jpegWith(base, segment(0xE1, exifHeader + tiffLE(3)))
        assertThat(ImageMetadataStripper.jpegOrientation(src)).isEqualTo(3)

        val out = ImageMetadataStripper.strip(src, "jpeg") // width·height 기본값 0 = 모름

        assertThat(out.has(secret)).isFalse()
        assertThat(ImageMetadataStripper.jpegOrientation(out)).isEqualTo(3)
        assertThat(pixels(decode(out))).isEqualTo(pixels(decode(base)))
    }

    @Test
    fun `범위 밖 Orientation 이나 SHORT 가 아닌 형식은 정방향으로 보고 EXIF 를 통째로 지운다`() {
        val base = encode(gradient(32, 32), "jpeg")
        listOf(tiffLE(9), tiffLE(0), tiffLE(6, type = 4)).forEach { tiff ->
            val src = jpegWith(base, segment(0xE1, exifHeader + tiff))
            assertThat(ImageMetadataStripper.jpegOrientation(src)).isEqualTo(1)
            val out = ImageMetadataStripper.strip(src, "jpeg", 32, 32)
            assertThat(out).isEqualTo(base)
        }
        // TIFF 머리가 깨졌거나 IFD 위치가 범위 밖
        assertThat(ImageMetadataStripper.tiffOrientation("XX*\u0000\u0008\u0000\u0000\u0000".toByteArray(), 0, 8)).isEqualTo(1)
        val badIfd = tiffLE(6).also { it[4] = 0x7F }
        assertThat(ImageMetadataStripper.tiffOrientation(badIfd, 0, 26)).isEqualTo(1)
    }

    @Test
    fun `프로그레시브 JPEG(스캔 여러 개 사이에 허프만 표)도 화상은 그대로 두고 메타데이터만 지운다`() {
        val img = gradient(64, 64)
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val param = writer.defaultWriteParam.apply { progressiveMode = ImageWriteParam.MODE_DEFAULT }
        val progressive = ByteArrayOutputStream().also { out ->
            ImageIO.createImageOutputStream(out).use { ios -> writer.output = ios; writer.write(null, IIOImage(img, null, null), param) }
        }.toByteArray()
        writer.dispose()
        // SOS(FF DA) 가 여러 번 나온다(엔트로피 데이터 안의 FF 는 FF 00 으로 채워져 있다)
        val sosCount = (0 until progressive.size - 1).count { progressive[it] == 0xFF.toByte() && progressive[it + 1] == 0xDA.toByte() }
        assertThat(sosCount).isGreaterThan(1)

        val src = jpegWith(progressive, segment(0xE1, exifHeader + tiffLE(1)), segment(0xFE, secret.toByteArray()))
        val out = ImageMetadataStripper.strip(src, "jpeg", 64, 64)

        assertThat(out.has(secret)).isFalse()
        assertThat(out).isEqualTo(progressive)
        assertThat(pixels(decode(out))).isEqualTo(pixels(decode(progressive)))
    }

    @Test
    fun `마커 앞 채움 바이트(FF FF)는 건너뛰고 APP14(Adobe 색 변환)는 남긴다`() {
        val base = encode(gradient(32, 32), "jpeg")
        val adobe = segment(0xEE, "Adobe".toByteArray() + byteArrayOf(0, 100, 0, 0, 0, 0, 1))
        val src = jpegWith(base, byteArrayOf(0xFF.toByte(), 0xFF.toByte()), adobe, segment(0xE1, exifHeader + tiffLE(1)))

        val out = ImageMetadataStripper.strip(src, "jpeg", 32, 32)

        assertThat(out.has(secret)).isFalse()
        assertThat(out.has("Adobe")).isTrue()
        assertThat(out).isEqualTo(jpegWith(base, adobe))
    }

    private fun pngChunk(type: String, data: ByteArray): ByteArray {
        val t = type.toByteArray(Charsets.ISO_8859_1)
        val crc = CRC32().apply { update(t); update(data) }.value
        val n = data.size
        return byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte()) + t + data +
            byteArrayOf((crc shr 24).toByte(), (crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte())
    }

    @Test
    fun `PNG eXIf 에 Exif 접두어가 붙어 있어도 Orientation 을 읽어 그 태그 하나만 남긴다`() {
        val base = encode(gradient(8, 8), "png")
        val src = base.copyOfRange(0, 33) + pngChunk("eXIf", exifHeader + tiffLE(5)) + base.copyOfRange(33, base.size)

        val out = ImageMetadataStripper.strip(src, "png")

        assertThat(out.has(secret)).isFalse()
        val at = String(out, Charsets.ISO_8859_1).indexOf("eXIf")
        assertThat(ImageMetadataStripper.tiffOrientation(out, at + 4, 26)).isEqualTo(5)
        assertThat(decode(out).width).isEqualTo(8)
    }

    @Test
    fun `여러 프레임 GIF 는 프레임·그래픽 제어·ANIMEXTS 반복 설정을 모두 남기고 주석만 지운다`() {
        val base = encode(BufferedImage(6, 6, BufferedImage.TYPE_BYTE_INDEXED), "gif")
        val packed = base[10].toInt() and 0xFF
        val headerEnd = 13 + if (packed and 0x80 != 0) 3 * (1 shl ((packed and 0x07) + 1)) else 0
        val frame = base.copyOfRange(headerEnd, base.size - 1) // 그래픽 제어 확장 + 이미지 서술자·데이터
        val gce = byteArrayOf(0x21, 0xF9.toByte(), 4, 0x04, 10, 0, 0, 0)
        val anim = byteArrayOf(0x21, 0xFF.toByte(), 11) + "ANIMEXTS1.0".toByteArray() + byteArrayOf(3, 1, 0, 0, 0)
        val comment = byteArrayOf(0x21, 0xFE.toByte(), secret.length.toByte()) + secret.toByteArray() + byteArrayOf(0)
        val head = base.copyOfRange(0, headerEnd)
        val src = head + anim + gce + frame + comment + gce + frame + byteArrayOf(0x3B)

        val out = ImageMetadataStripper.strip(src, "gif")

        assertThat(out.has(secret)).isFalse()
        assertThat(out).isEqualTo(head + anim + gce + frame + gce + frame + byteArrayOf(0x3B))
        val reader = ImageIO.getImageReadersByFormatName("gif").next()
        ImageIO.createImageInputStream(ByteArrayInputStream(out)).use { reader.input = it; assertThat(reader.getNumImages(true)).isEqualTo(2) }
        reader.dispose()
    }

    @Test
    fun `WebP 의 홀수 크기 청크는 채움 바이트까지 그대로 옮기고 RIFF 크기를 맞춘다`() {
        val webp1x1 = Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==")
        fun chunk(fourcc: String, data: ByteArray): ByteArray {
            val n = data.size
            return fourcc.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte()) +
                data + if (n % 2 == 1) byteArrayOf(0) else ByteArray(0)
        }
        val odd = chunk("ZZZZ", byteArrayOf(1, 2, 3))
        val body = chunk("VP8X", byteArrayOf(0x08, 0, 0, 0, 0, 0, 0, 0, 0, 0)) + webp1x1.copyOfRange(12, webp1x1.size) + odd +
            chunk("EXIF", exifHeader + tiffLE(1))
        val n = body.size + 4
        val src = "RIFF".toByteArray() + byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte()) + "WEBP".toByteArray() + body

        val out = ImageMetadataStripper.strip(src, "webp")

        assertThat(out.has(secret)).isFalse()
        val riff = (out[4].toInt() and 0xFF) or ((out[5].toInt() and 0xFF) shl 8) or ((out[6].toInt() and 0xFF) shl 16)
        assertThat(riff).isEqualTo(out.size - 8)
        assertThat(String(out, Charsets.ISO_8859_1)).endsWith(String(odd, Charsets.ISO_8859_1))
        assertThat(out[20].toInt() and 0x08).isZero() // EXIF 플래그 꺼짐
        assertThat(ImageMetadataStripper.strip(out, "webp")).isEqualTo(out)
    }

    @Test
    fun `지원하지 않는 형식은 strip 이 예외, 업로드용은 400`() {
        val bmp = encode(gradient(4, 4), "bmp")
        assertThatThrownBy { ImageMetadataStripper.strip(bmp, "bmp") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ImageMetadataStripper.stripForUpload(bmp, "bmp") }
            .isInstanceOf(InvalidInputException::class.java).hasMessage(ImageMetadataStripper.STRIP_FAILED_MESSAGE)
        // 형식 이름과 내용이 다르면(PNG 라면서 JPEG) 거부
        assertThatThrownBy { ImageMetadataStripper.stripForUpload(encode(gradient(4, 4), "jpeg"), "png") }
            .isInstanceOf(InvalidInputException::class.java)
    }
}
