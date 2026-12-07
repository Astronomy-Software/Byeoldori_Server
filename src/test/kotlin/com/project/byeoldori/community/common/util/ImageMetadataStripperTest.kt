package com.project.byeoldori.community.common.util

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.CRC32
import javax.imageio.ImageIO

/** 업로드 원본의 촬영 정보(GPS 등)는 지우고, 화상·회전·애니메이션은 그대로 둔다. */
class ImageMetadataStripperTest {

    private val secret = "GPS-37.5665N-126.9780E-SECRET"

    private fun gradient(w: Int, h: Int) = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { img ->
        for (y in 0 until h) for (x in 0 until w) img.setRGB(x, y, ((x * 255 / w) shl 16) or ((y * 255 / h) shl 8) or 0x40)
    }

    private fun encode(img: BufferedImage, format: String) =
        ByteArrayOutputStream().also { ImageIO.write(img, format, it) }.toByteArray()

    private fun decode(bytes: ByteArray) = ImageIO.read(ByteArrayInputStream(bytes))!!

    private fun pixels(img: BufferedImage) = img.getRGB(0, 0, img.width, img.height, null, 0, img.width)

    private fun ByteArray.containsBytes(s: String): Boolean = String(this, Charsets.ISO_8859_1).contains(s)

    // ── JPEG ──

    private fun segment(marker: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + payload
    }

    private fun tiffWith(orientation: Int, extra: String): ByteArray {
        // IFD0: Orientation 하나 + 뒤에 아무 데이터(비밀 문자열). 실제 GPS IFD 대신 문자열로 흔적을 확인한다
        val ifd = byteArrayOf(
            0x4D, 0x4D, 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08,
            0x00, 0x01,
            0x01, 0x12, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01, 0x00, orientation.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
        )
        return ifd + extra.toByteArray()
    }

    /** SOI 뒤 JFIF APP0 다음에 세그먼트들을 끼워 넣고, EOI 뒤에 트레일러를 붙인다 */
    private fun jpegWith(base: ByteArray, vararg segments: ByteArray, trailer: ByteArray = ByteArray(0)): ByteArray {
        val app0End = 4 + (((base[4].toInt() and 0xFF) shl 8) or (base[5].toInt() and 0xFF))
        return base.copyOfRange(0, app0End) + segments.fold(ByteArray(0)) { a, b -> a + b } +
            base.copyOfRange(app0End, base.size) + trailer
    }

    private val exifHeader = "Exif".toByteArray() + byteArrayOf(0, 0)
    private val iccPayload = "ICC_PROFILE".toByteArray() + byteArrayOf(0, 1, 1) + "fake-icc-data".toByteArray()

    @Test
    fun `JPEG - EXIF·XMP·IPTC·주석과 EOI 뒤 데이터는 지우고 ICC 와 화상 데이터는 무손실로 남긴다`() {
        val base = encode(gradient(64, 48), "jpeg")
        val src = jpegWith(
            base,
            segment(0xE1, exifHeader + tiffWith(1, secret)),
            segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta>$secret</x:xmpmeta>".toByteArray()),
            segment(0xE2, iccPayload),
            segment(0xED, "Photoshop 3.0\u0000$secret".toByteArray()),
            segment(0xFE, secret.toByteArray()),
            // MPF 보조 이미지처럼 EOI 뒤에 붙은 JPEG(그 안의 EXIF 도 지워져야 한다)
            trailer = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + segment(0xE1, exifHeader + tiffWith(1, secret)),
        )
        assertThat(src.containsBytes(secret)).isTrue()

        val out = ImageMetadataStripper.strip(src, "jpeg", 64, 48)

        assertThat(out.containsBytes(secret)).isFalse()
        assertThat(out.containsBytes("Exif")).isFalse()
        assertThat(out.containsBytes("ICC_PROFILE")).isTrue()
        // 재인코딩하지 않았으므로 디코딩 결과가 원본과 같다
        assertThat(pixels(decode(out))).isEqualTo(pixels(decode(base)))
        assertThat(out.takeLast(2)).containsExactly(0xFF.toByte(), 0xD9.toByte())
    }

    @Test
    fun `JPEG - 메타데이터가 없으면 바이트가 그대로다(다시 돌려도 같다)`() {
        val base = encode(gradient(32, 32), "jpeg")
        assertThat(ImageMetadataStripper.strip(base, "jpeg", 32, 32)).isEqualTo(base)
    }

    @Test
    fun `JPEG - Orientation 이 있으면 회전을 픽셀에 적용해 다시 인코딩하고 EXIF 는 남기지 않는다`() {
        val src = jpegWith(encode(gradient(80, 60), "jpeg"), segment(0xE1, exifHeader + tiffWith(6, secret)))
        assertThat(ImageMetadataStripper.jpegOrientation(src)).isEqualTo(6)

        val out = ImageMetadataStripper.strip(src, "jpeg", 80, 60)

        assertThat(out.containsBytes(secret)).isFalse()
        assertThat(ImageMetadataStripper.jpegOrientation(out)).isEqualTo(1)
        val img = decode(out)
        // 가로 80x60 사진이 Orientation=6(시계방향 90도) → 세로 60x80 으로 저장된다
        assertThat(img.width).isEqualTo(60)
        assertThat(img.height).isEqualTo(80)
    }

    @Test
    fun `JPEG - 재인코딩 상한을 넘는 회전 사진은 무손실로 지우고 Orientation 태그 하나만 남긴다`() {
        val base = encode(gradient(80, 60), "jpeg")
        val src = jpegWith(base, segment(0xE1, exifHeader + tiffWith(6, secret)))

        // 헤더 크기를 상한보다 크게 알려 주면 디코딩하지 않는다
        val out = ImageMetadataStripper.strip(src, "jpeg", 10_000, 10_000)

        assertThat(out.containsBytes(secret)).isFalse()
        assertThat(ImageMetadataStripper.jpegOrientation(out)).isEqualTo(6)
        assertThat(pixels(decode(out))).isEqualTo(pixels(decode(base)))
        // 다시 돌려도 같은 결과(일괄 정리 도구를 여러 번 돌려도 안전)
        assertThat(ImageMetadataStripper.strip(out, "jpeg", 10_000, 10_000)).isEqualTo(out)
    }

    // ── PNG ──

    private fun pngChunk(type: String, data: ByteArray): ByteArray {
        val t = type.toByteArray(Charsets.ISO_8859_1)
        val crc = CRC32().apply { update(t); update(data) }.value
        val len = data.size
        return byteArrayOf((len shr 24).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte()) + t + data +
            byteArrayOf((crc shr 24).toByte(), (crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte())
    }

    /** IHDR(8+25 바이트) 바로 뒤에 청크들을 끼워 넣는다 */
    private fun pngWith(base: ByteArray, vararg chunks: ByteArray, trailer: ByteArray = ByteArray(0)) =
        base.copyOfRange(0, 33) + chunks.fold(ByteArray(0)) { a, b -> a + b } + base.copyOfRange(33, base.size) + trailer

    @Test
    fun `PNG - eXIf·tEXt·iTXt·zTXt·tIME 청크를 지우고 화상은 그대로 둔다`() {
        val base = encode(gradient(40, 30), "png")
        val src = pngWith(
            base,
            pngChunk("eXIf", tiffWith(1, secret)),
            pngChunk("tEXt", "Comment\u0000$secret".toByteArray()),
            pngChunk("iTXt", "XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000$secret".toByteArray()),
            pngChunk("zTXt", "Author\u0000\u0000xx".toByteArray()),
            pngChunk("tIME", byteArrayOf(0x07, 0xEA.toByte(), 12, 7, 1, 2, 3)),
            trailer = secret.toByteArray(),
        )
        val out = ImageMetadataStripper.strip(src, "png")

        assertThat(out.containsBytes(secret)).isFalse()
        listOf("eXIf", "tEXt", "iTXt", "zTXt", "tIME").forEach { assertThat(out.containsBytes(it)).describedAs(it).isFalse() }
        assertThat(pixels(decode(out))).isEqualTo(pixels(decode(base)))
        assertThat(ImageMetadataStripper.strip(base, "png")).isEqualTo(base)
    }

    @Test
    fun `PNG - eXIf 의 Orientation 은 그 태그 하나만 남긴다`() {
        val src = pngWith(encode(gradient(8, 8), "png"), pngChunk("eXIf", tiffWith(8, secret)))
        val out = ImageMetadataStripper.strip(src, "png")
        assertThat(out.containsBytes(secret)).isFalse()
        val i = String(out, Charsets.ISO_8859_1).indexOf("eXIf")
        assertThat(ImageMetadataStripper.tiffOrientation(out, i + 4, 26)).isEqualTo(8)
        assertThat(decode(out).width).isEqualTo(8) // CRC 가 맞아 그대로 읽힌다
    }

    // ── WebP ──

    // 1x1 무손실(VP8L) WebP
    private val webp1x1 = Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==")

    private fun riffChunk(fourcc: String, data: ByteArray): ByteArray {
        val n = data.size
        val pad = if (n % 2 == 1) byteArrayOf(0) else ByteArray(0)
        return fourcc.toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte()) + data + pad
    }

    private fun le32(b: ByteArray, i: Int) =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8) or ((b[i + 2].toInt() and 0xFF) shl 16) or ((b[i + 3].toInt() and 0xFF) shl 24)

    @Test
    fun `WebP - EXIF·XMP 청크를 지우고 VP8X 플래그와 RIFF 크기를 고친다`() {
        val vp8l = webp1x1.copyOfRange(12, webp1x1.size) // "VP8L" 청크 전체
        // 확장 형식: 플래그(EXIF 0x08 | XMP 0x04), 예약 3바이트, 캔버스 가로-1·세로-1(각 24비트)
        val vp8x = riffChunk("VP8X", byteArrayOf(0x0C, 0, 0, 0, 0, 0, 0, 0, 0, 0))
        val body = vp8x + vp8l + riffChunk("EXIF", exifHeader + tiffWith(1, secret) + byteArrayOf(1)) +
            riffChunk("XMP ", "<x:xmpmeta>$secret</x:xmpmeta>".toByteArray())
        val n = body.size + 4
        val src = "RIFF".toByteArray() + byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte()) +
            "WEBP".toByteArray() + body

        val out = ImageMetadataStripper.strip(src, "webp")

        assertThat(out.containsBytes(secret)).isFalse()
        assertThat(out.containsBytes("EXIF")).isFalse()
        assertThat(out.containsBytes("XMP ")).isFalse()
        assertThat(le32(out, 4)).isEqualTo(out.size - 8)
        assertThat(out[20].toInt() and 0x0C).isZero() // VP8X 플래그 바이트
        assertThat(decode(out).width).isEqualTo(1)
        assertThat(ImageMetadataStripper.strip(webp1x1, "webp")).isEqualTo(webp1x1)
    }

    @Test
    fun `WebP - EXIF 의 Orientation 은 그 태그 하나만 든 EXIF 청크로 남기고 VP8X 의 EXIF 플래그도 유지한다`() {
        val vp8l = webp1x1.copyOfRange(12, webp1x1.size)
        val vp8x = riffChunk("VP8X", byteArrayOf(0x0C, 0, 0, 0, 0, 0, 0, 0, 0, 0))
        val body = vp8x + vp8l + riffChunk("EXIF", exifHeader + tiffWith(6, secret)) +
            riffChunk("XMP ", "<x:xmpmeta>$secret</x:xmpmeta>".toByteArray())
        val n = body.size + 4
        val src = "RIFF".toByteArray() + byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte()) +
            "WEBP".toByteArray() + body

        val out = ImageMetadataStripper.strip(src, "webp")

        assertThat(out.containsBytes(secret)).isFalse()
        assertThat(out.containsBytes("XMP ")).isFalse()
        assertThat(le32(out, 4)).isEqualTo(out.size - 8)
        assertThat(out[20].toInt() and 0x0C).isEqualTo(0x08) // EXIF 플래그만 켜짐
        val exifAt = String(out, Charsets.ISO_8859_1).indexOf("EXIF")
        assertThat(le32(out, exifAt + 4)).isEqualTo(26)
        assertThat(ImageMetadataStripper.tiffOrientation(out, exifAt + 8, 26)).isEqualTo(6)
        assertThat(decode(out).width).isEqualTo(1)
        assertThat(ImageMetadataStripper.strip(out, "webp")).isEqualTo(out) // 다시 돌려도 같다
    }

    // ── GIF ──

    @Test
    fun `GIF - 주석과 XMP 확장을 지우고 반복 설정(NETSCAPE2_0)과 화상은 남긴다`() {
        val img = BufferedImage(10, 10, BufferedImage.TYPE_BYTE_INDEXED)
        val base = encode(img, "gif")
        val packed = base[10].toInt() and 0xFF
        val headerEnd = 13 + if (packed and 0x80 != 0) 3 * (1 shl ((packed and 0x07) + 1)) else 0
        val comment = byteArrayOf(0x21, 0xFE.toByte(), secret.length.toByte()) + secret.toByteArray() + byteArrayOf(0)
        val xmp = byteArrayOf(0x21, 0xFF.toByte(), 11) + "XMP DataXMP".toByteArray() +
            byteArrayOf(secret.length.toByte()) + secret.toByteArray() + byteArrayOf(0)
        val loop = byteArrayOf(0x21, 0xFF.toByte(), 11) + "NETSCAPE2.0".toByteArray() + byteArrayOf(3, 1, 0, 0, 0)
        val src = base.copyOfRange(0, headerEnd) + loop + comment + xmp + base.copyOfRange(headerEnd, base.size)

        val out = ImageMetadataStripper.strip(src, "gif")

        assertThat(out.containsBytes(secret)).isFalse()
        assertThat(out.containsBytes("XMP DataXMP")).isFalse()
        assertThat(out.containsBytes("NETSCAPE2.0")).isTrue()
        assertThat(decode(out).width).isEqualTo(10)
        assertThat(ImageMetadataStripper.strip(base, "gif")).isEqualTo(base)
    }

    // ── 실패 처리 ──

    @Test
    fun `깨진 파일은 strip 이 예외를 내고, 업로드용 stripForUpload 는 원본을 돌려주지 않고 400 으로 거부한다`() {
        val broken = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00, 0x01, 0x02)
        assertThatThrownBy { ImageMetadataStripper.strip(broken, "jpeg") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ImageMetadataStripper.stripForUpload(broken, "jpeg") }
            .isInstanceOf(com.project.byeoldori.common.exception.InvalidInputException::class.java)
            .hasMessage(ImageMetadataStripper.STRIP_FAILED_MESSAGE)

        // 헤더는 멀쩡하고 끝(IEND)이 잘린 PNG
        val truncatedPng = encode(gradient(4, 4), "png").let { it.copyOfRange(0, it.size - 6) }
        assertThatThrownBy { ImageMetadataStripper.stripForUpload(truncatedPng, "png") }
            .isInstanceOf(com.project.byeoldori.common.exception.InvalidInputException::class.java)

        // SOS 전에 끊긴 JPEG(세그먼트 길이가 파일 밖)
        val cutHeader = jpegWith(encode(gradient(32, 32), "jpeg"), segment(0xE1, exifHeader + tiffWith(1, secret))).copyOfRange(0, 30)
        assertThatThrownBy { ImageMetadataStripper.stripForUpload(cutHeader, "jpeg") }
            .isInstanceOf(com.project.byeoldori.common.exception.InvalidInputException::class.java)
    }

    @Test
    fun `JPEG - 마지막 EOI 만 빠진 파일은 메타데이터를 지우고 EOI 를 붙여 받는다`() {
        val base = encode(gradient(32, 32), "jpeg")
        val missingEoi = jpegWith(base, segment(0xE1, exifHeader + tiffWith(1, secret))).let { it.copyOfRange(0, it.size - 2) }

        val out = ImageMetadataStripper.stripForUpload(missingEoi, "jpeg", 32, 32)

        assertThat(out.containsBytes(secret)).isFalse()
        assertThat(out.takeLast(2)).containsExactly(0xFF.toByte(), 0xD9.toByte())
        assertThat(out).isEqualTo(base) // 원본(EOI 포함)과 같은 바이트가 된다
    }

    @Test
    fun `JPEG - JFXX(썸네일) APP0 확장은 버리고 순수 JFIF APP0 는 남긴다`() {
        val base = encode(gradient(32, 32), "jpeg")
        // JFXX 확장(0x10 = JPEG 으로 압축된 썸네일) 안에 EXIF 가 든 썸네일이 있는 형태
        val jfxx = segment(0xE0, "JFXX".toByteArray() + byteArrayOf(0, 0x10) + exifHeader + secret.toByteArray())
        val out = ImageMetadataStripper.strip(jpegWith(base, jfxx), "jpeg", 32, 32)

        assertThat(out.containsBytes(secret)).isFalse()
        assertThat(out.containsBytes("JFXX")).isFalse()
        assertThat(out.containsBytes("JFIF")).isTrue()
        assertThat(out).isEqualTo(base)
    }

    @Test
    fun `재인코딩 상한은 1200만 화소다`() {
        assertThat(ImageMetadataStripper.MAX_REENCODE_PIXELS).isEqualTo(12_000_000L)
        val src = jpegWith(encode(gradient(80, 60), "jpeg"), segment(0xE1, exifHeader + tiffWith(6, secret)))
        // 4000x3001(약 1200만 화소 초과)로 알려 주면 디코딩하지 않고 Orientation 태그만 남긴다
        assertThat(ImageMetadataStripper.jpegOrientation(ImageMetadataStripper.strip(src, "jpeg", 4000, 3001))).isEqualTo(6)
        assertThat(ImageMetadataStripper.jpegOrientation(ImageMetadataStripper.strip(src, "jpeg", 4000, 3000))).isEqualTo(1)
    }
}
