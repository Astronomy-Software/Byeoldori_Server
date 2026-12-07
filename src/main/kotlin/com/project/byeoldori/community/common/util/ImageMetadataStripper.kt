package com.project.byeoldori.community.common.util

import com.project.byeoldori.common.exception.InvalidInputException
import net.coobird.thumbnailator.Thumbnails
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

/**
 * 업로드 이미지 원본에서 촬영 정보(EXIF: GPS 좌표·기기·촬영 시각, XMP, IPTC, 주석)를 지운다.
 * 원본은 공개 파일 주소(/files/...)로 누구나 받을 수 있으므로, 폰 사진의 촬영 위치가 그대로 공개되지 않게 저장 전에 거친다.
 *
 * - JPEG: 기본은 무손실로 메타데이터 세그먼트만 뺀다(APP0 JFIF·APP2 ICC·APP14 Adobe 와 화상 데이터는 그대로).
 *   EXIF Orientation 이 1(정방향)이 아니면 회전을 픽셀에 적용해 다시 인코딩한다(회전 정보가 사라져도 바로 보이게).
 *   1200만 화소를 넘거나, 디코딩할 수 없거나(CMYK 등), 재인코딩 자리(동시 2개)를 곧 얻지 못하면
 *   무손실로 지우고 Orientation 태그 하나만 남긴다(힙 보호).
 *   EOI 뒤에 붙은 데이터(MPF 보조 이미지 — 그 안에도 EXIF 가 있다 — 와 제조사 트레일러)는 버린다.
 *   그래서 Ultra HDR 사진은 게인 맵(보조 이미지)이 빠져 SDR 로만 보인다(촬영 정보 제거를 우선한다).
 *   마지막 EOI 만 빠진 파일은 EOI 를 붙여 받는다. JFXX(썸네일) APP0 확장은 버린다.
 * - PNG: eXIf·tEXt·zTXt·iTXt(XMP)·tIME 청크를 뺀다. eXIf 의 Orientation 은 그 태그 하나만 남긴다.
 * - WebP: EXIF·XMP 청크를 빼고 VP8X 플래그와 RIFF 크기를 고친다(애니메이션 포함, 재인코딩하지 않음).
 *   EXIF 에 Orientation 이 있으면 그 태그 하나만 든 EXIF 청크를 남긴다.
 * - GIF: 주석 확장과 반복 설정(NETSCAPE2.0/ANIMEXTS1.0) 외의 애플리케이션 확장(XMP 등)을 뺀다(애니메이션 유지).
 */
object ImageMetadataStripper {

    private val log = LoggerFactory.getLogger(ImageMetadataStripper::class.java)
    private val failures = AtomicLong()

    /** 이 크기를 넘는 회전 사진은 디코딩·재인코딩하지 않고(힙 보호) 무손실 제거 + Orientation 태그만 남긴다 */
    internal const val MAX_REENCODE_PIXELS = 12_000_000L

    /** 전체 해상도 디코딩·재인코딩을 동시에 2개까지만 한다. 자리를 곧 얻지 못하면 Orientation 태그 방식으로 처리한다. */
    private val reencodeSlots = Semaphore(2)
    private const val REENCODE_WAIT_MS = 3_000L

    const val STRIP_FAILED_MESSAGE = "이미지 파일을 처리할 수 없습니다. 다른 이미지로 다시 시도해주세요."

    /**
     * 업로드용: 메타데이터를 지운 바이트. 형식이 깨져 지울 수 없으면 원본을 저장하지 않고 400 으로 거부한다
     * (헤더만 멀쩡하고 끝이 잘린 JPEG 처럼, 원본을 그대로 두면 GPS 가 남은 채 공개된다).
     * 로그에는 형식·예외 종류·누적 건수만 남긴다(파일 내용·사용자 정보 없음).
     */
    fun stripForUpload(bytes: ByteArray, format: String, width: Int = 0, height: Int = 0): ByteArray =
        try {
            strip(bytes, format, width, height)
        } catch (e: Exception) {
            val n = failures.incrementAndGet()
            log.warn("이미지 메타데이터 제거 실패 — 업로드 거부 (format={}, reason={}, 누적 {}건)", format, e.javaClass.simpleName, n)
            throw InvalidInputException(STRIP_FAILED_MESSAGE)
        }

    /** 메타데이터를 지운 바이트. 형식이 깨졌으면 예외. width·height 는 헤더에서 읽은 크기(재인코딩 상한 판단용, 0 이면 모름). */
    fun strip(bytes: ByteArray, format: String, width: Int = 0, height: Int = 0): ByteArray = when (format) {
        "jpeg" -> stripJpeg(bytes, width.toLong() * height.toLong())
        "png" -> stripPng(bytes)
        "webp" -> stripWebp(bytes)
        "gif" -> stripGif(bytes)
        else -> throw IllegalArgumentException("지원하지 않는 형식")
    }

    // ───────────────────────── JPEG ─────────────────────────

    private fun stripJpeg(src: ByteArray, pixels: Long): ByteArray {
        val orientation = jpegOrientation(src)
        if (orientation in 2..8) {
            if (pixels in 1..MAX_REENCODE_PIXELS) reencodeOrientedLimited(src)?.let { return it }
            return stripJpegSegments(src, keepOrientation = orientation)
        }
        return stripJpegSegments(src, keepOrientation = null)
    }

    private fun reencodeOrientedLimited(src: ByteArray): ByteArray? {
        if (!reencodeSlots.tryAcquire(REENCODE_WAIT_MS, TimeUnit.MILLISECONDS)) return null
        return try {
            reencodeOriented(src)
        } finally {
            reencodeSlots.release()
        }
    }

    /** Thumbnailator 는 원본 스트림의 EXIF Orientation 을 읽어 픽셀을 돌린다. 출력에는 메타데이터를 쓰지 않는다. */
    private fun reencodeOriented(src: ByteArray): ByteArray? = try {
        ByteArrayOutputStream().also { out ->
            Thumbnails.of(ByteArrayInputStream(src))
                .scale(1.0)
                .useExifOrientation(true)
                .outputFormat("jpeg")
                .outputQuality(0.92)
                .toOutputStream(out)
        }.toByteArray()
    } catch (e: Exception) {
        null
    }

    private fun isStandalone(marker: Int) = marker == 0x01 || marker in 0xD0..0xD7

    /**
     * 남길 세그먼트: 순수 JFIF APP0, ICC 프로파일 APP2, APP14(Adobe 색 변환), 그리고 APPn·COM 이 아닌 모든 것(DQT·SOF·DHT·SOS…).
     * JFXX 등 다른 APP0 확장은 버린다(JFXX 는 압축 썸네일을 담을 수 있고, 그 썸네일 안에 EXIF 가 남을 수 있다).
     */
    private fun keepJpegSegment(marker: Int, src: ByteArray, payload: Int, payloadLen: Int): Boolean = when (marker) {
        0xE0 -> startsWith(src, payload, payloadLen, JFIF)
        0xEE -> true
        0xE2 -> startsWith(src, payload, payloadLen, ICC_PROFILE)
        in 0xE1..0xEF, 0xFE -> false
        else -> true
    }

    internal fun stripJpegSegments(src: ByteArray, keepOrientation: Int?): ByteArray {
        require(src.size >= 4 && u8(src, 0) == 0xFF && u8(src, 1) == 0xD8) { "JPEG 아님" }
        val out = ByteArrayOutputStream(src.size)
        out.write(src, 0, 2)
        if (keepOrientation != null) {
            val payload = EXIF_HEADER + orientationOnlyTiff(keepOrientation)
            val len = payload.size + 2
            out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), len.toByte()))
            out.write(payload)
        }
        var pos = 2
        while (true) {
            require(pos + 1 < src.size && u8(src, pos) == 0xFF) { "세그먼트 경계 오류" }
            while (pos + 1 < src.size && u8(src, pos + 1) == 0xFF) pos++ // 채움 바이트
            require(pos + 1 < src.size) { "EOI 없음" }
            val marker = u8(src, pos + 1)
            when {
                marker == 0xD9 -> { // EOI — 뒤에 붙은 데이터(MPF 보조 이미지 등)는 버린다
                    out.write(src, pos, 2)
                    return out.toByteArray()
                }
                isStandalone(marker) -> {
                    out.write(src, pos, 2); pos += 2
                }
                else -> {
                    require(pos + 3 < src.size) { "길이 없음" }
                    val len = u16be(src, pos + 2)
                    val end = pos + 2 + len
                    require(len >= 2 && end <= src.size) { "세그먼트 길이 오류" }
                    if (keepJpegSegment(marker, src, pos + 4, len - 2)) out.write(src, pos, end - pos)
                    pos = end
                    if (marker == 0xDA) { // SOS 뒤의 엔트로피 데이터는 다음 마커까지 그대로 복사
                        val start = pos
                        while (true) {
                            if (pos + 1 >= src.size) {
                                // 마지막 EOI 만 빠진 파일(디코더들이 그대로 읽는다). 메타데이터 세그먼트는 SOS 앞에서 이미 걸렀으므로
                                // 남은 스캔 데이터를 복사하고 EOI 를 붙인다. 끝에 홀로 남은 0xFF(마커 앞 바이트)는 버린다.
                                val end = if (pos < src.size && u8(src, pos) == 0xFF) pos else src.size
                                out.write(src, start, end - start)
                                out.write(0xFF); out.write(0xD9)
                                return out.toByteArray()
                            }
                            if (u8(src, pos) != 0xFF) { pos++; continue }
                            val next = u8(src, pos + 1)
                            if (next == 0x00 || next in 0xD0..0xD7) { pos += 2; continue }
                            if (next == 0xFF) { pos++; continue }
                            break
                        }
                        out.write(src, start, pos - start)
                    }
                }
            }
        }
    }

    /** APP1 Exif 의 IFD0 Orientation(1..8). 없거나 읽을 수 없으면 1. */
    internal fun jpegOrientation(src: ByteArray): Int {
        if (src.size < 4 || u8(src, 0) != 0xFF || u8(src, 1) != 0xD8) return 1
        var pos = 2
        while (pos + 3 < src.size && u8(src, pos) == 0xFF) {
            val marker = u8(src, pos + 1)
            if (marker == 0xFF) { pos++; continue }
            if (marker == 0xD9 || marker == 0xDA) return 1
            if (isStandalone(marker)) { pos += 2; continue }
            val len = u16be(src, pos + 2)
            if (len < 2 || pos + 2 + len > src.size) return 1
            if (marker == 0xE1 && startsWith(src, pos + 4, len - 2, EXIF_HEADER)) {
                return tiffOrientation(src, pos + 4 + EXIF_HEADER.size, len - 2 - EXIF_HEADER.size)
            }
            pos += 2 + len
        }
        return 1
    }

    /** TIFF 구조(헤더부터)에서 IFD0 의 Orientation 태그(0x0112). 범위를 벗어나거나 없으면 1. */
    internal fun tiffOrientation(b: ByteArray, start: Int, length: Int): Int {
        if (length < 8 || start < 0 || start + length > b.size) return 1
        val little = when {
            b[start] == 'I'.code.toByte() && b[start + 1] == 'I'.code.toByte() -> true
            b[start] == 'M'.code.toByte() && b[start + 1] == 'M'.code.toByte() -> false
            else -> return 1
        }
        fun u16(off: Int) = if (little) (u8(b, start + off) or (u8(b, start + off + 1) shl 8)) else u16be(b, start + off)
        fun u32(off: Int): Long = if (little) {
            u16(off).toLong() or (u16(off + 2).toLong() shl 16)
        } else {
            (u16(off).toLong() shl 16) or u16(off + 2).toLong()
        }
        if (u16(2) != 42) return 1
        val ifd = u32(4)
        if (ifd < 8 || ifd + 2 > length) return 1
        val count = u16(ifd.toInt())
        for (i in 0 until count) {
            val e = ifd.toInt() + 2 + i * 12
            if (e + 12 > length) return 1
            if (u16(e) == 0x0112 && u16(e + 2) == 3) {
                val v = u16(e + 8)
                return if (v in 1..8) v else 1
            }
        }
        return 1
    }

    /** IFD0 에 Orientation 하나만 있는 빅엔디언 TIFF(26바이트) */
    internal fun orientationOnlyTiff(orientation: Int): ByteArray = byteArrayOf(
        0x4D, 0x4D, 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08,
        0x00, 0x01,
        0x01, 0x12, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01, 0x00, orientation.toByte(), 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00,
    )

    // ───────────────────────── PNG ─────────────────────────

    private val PNG_DROP = setOf("eXIf", "tEXt", "zTXt", "iTXt", "tIME")

    internal fun stripPng(src: ByteArray): ByteArray {
        require(src.size >= 8 && src.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) { "PNG 아님" }
        val out = ByteArrayOutputStream(src.size)
        out.write(src, 0, 8)
        var pos = 8
        while (true) {
            require(pos + 12 <= src.size) { "청크 경계 오류" }
            val len = u32be(src, pos)
            require(len in 0..(src.size - pos - 12).toLong()) { "청크 길이 오류" }
            val type = String(src, pos + 4, 4, Charsets.ISO_8859_1)
            val end = pos + 12 + len.toInt()
            if (type == "eXIf") {
                val o = exifChunkOrientation(src, pos + 8, len.toInt())
                if (o in 2..8) writePngChunk(out, "eXIf", orientationOnlyTiff(o))
            } else if (type !in PNG_DROP) {
                out.write(src, pos, end - pos)
            }
            pos = end
            if (type == "IEND") return out.toByteArray() // 뒤에 붙은 데이터는 버린다
        }
    }

    private fun exifChunkOrientation(b: ByteArray, start: Int, len: Int): Int =
        // 일부 프로그램은 eXIf 에도 "Exif\0\0" 접두어를 넣는다
        if (startsWith(b, start, len, EXIF_HEADER)) tiffOrientation(b, start + 6, len - 6) else tiffOrientation(b, start, len)

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        out.write(be32(data.size.toLong()))
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32().apply { update(typeBytes); update(data) }.value
        out.write(be32(crc))
    }

    // ───────────────────────── WebP ─────────────────────────

    internal fun stripWebp(src: ByteArray): ByteArray {
        require(
            src.size >= 12 && String(src, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
                String(src, 8, 4, Charsets.ISO_8859_1) == "WEBP"
        ) { "WebP 아님" }
        val riffEnd = minOf(src.size.toLong(), 8 + u32le(src, 4)).toInt()
        val orientation = webpOrientation(src, riffEnd)
        val keepOrientation = orientation in 2..8
        val body = ByteArrayOutputStream(src.size)
        var pos = 12
        while (pos + 8 <= riffEnd) {
            val fourcc = String(src, pos, 4, Charsets.ISO_8859_1)
            val size = u32le(src, pos + 4)
            val padded = size + (size and 1)
            require(pos + 8 + size <= src.size) { "청크 길이 오류" }
            val end = minOf(src.size.toLong(), pos + 8 + padded).toInt()
            when (fourcc) {
                "XMP " -> Unit
                "EXIF" -> if (keepOrientation) body.write(riffChunk("EXIF", orientationOnlyTiff(orientation)))
                "VP8X" -> {
                    val chunk = src.copyOfRange(pos, end)
                    require(size >= 1) { "VP8X 오류" }
                    // XMP 플래그는 끄고, EXIF 플래그는 Orientation 청크를 남길 때만 켜 둔다
                    val flags = chunk[8].toInt() and 0x04.inv()
                    chunk[8] = (if (keepOrientation) flags or 0x08 else flags and 0x08.inv()).toByte()
                    body.write(chunk)
                }
                else -> body.write(src, pos, end - pos)
            }
            pos = end
        }
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream(bodyBytes.size + 12)
        out.write("RIFF".toByteArray(Charsets.ISO_8859_1))
        out.write(le32(4L + bodyBytes.size))
        out.write("WEBP".toByteArray(Charsets.ISO_8859_1))
        out.write(bodyBytes)
        return out.toByteArray()
    }

    /** EXIF 청크의 Orientation(1..8). 없으면 1. 같은 청크가 여럿이면 첫 번째. */
    private fun webpOrientation(src: ByteArray, riffEnd: Int): Int {
        var pos = 12
        while (pos + 8 <= riffEnd) {
            val size = u32le(src, pos + 4)
            if (pos + 8 + size > src.size) return 1
            if (String(src, pos, 4, Charsets.ISO_8859_1) == "EXIF") return exifChunkOrientation(src, pos + 8, size.toInt())
            pos = (pos + 8 + size + (size and 1)).toInt()
        }
        return 1
    }

    private fun riffChunk(fourcc: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 9)
        out.write(fourcc.toByteArray(Charsets.ISO_8859_1))
        out.write(le32(data.size.toLong()))
        out.write(data)
        if (data.size % 2 == 1) out.write(0)
        return out.toByteArray()
    }

    // ───────────────────────── GIF ─────────────────────────

    internal fun stripGif(src: ByteArray): ByteArray {
        require(src.size >= 13 && String(src, 0, 4, Charsets.ISO_8859_1) == "GIF8") { "GIF 아님" }
        val out = ByteArrayOutputStream(src.size)
        var pos = 13
        val lsdPacked = u8(src, 10)
        if (lsdPacked and 0x80 != 0) pos += 3 * (1 shl ((lsdPacked and 0x07) + 1))
        require(pos <= src.size) { "색상표 길이 오류" }
        out.write(src, 0, pos)

        fun skipSubBlocks(from: Int): Int {
            var p = from
            while (true) {
                require(p < src.size) { "서브블록이 끝나지 않음" }
                val n = u8(src, p)
                p += 1
                if (n == 0) return p
                p += n
            }
        }

        while (true) {
            require(pos < src.size) { "트레일러 없음" }
            when (u8(src, pos)) {
                0x3B -> { out.write(0x3B); return out.toByteArray() }
                0x21 -> {
                    require(pos + 1 < src.size) { "확장 블록 오류" }
                    val label = u8(src, pos + 1)
                    val end = skipSubBlocks(pos + 2)
                    val keep = when (label) {
                        0xF9, 0x01 -> true // 그래픽 제어(프레임 지연·투명), 평문
                        0xFF -> u8(src, pos + 2) == 11 && pos + 14 <= src.size &&
                            String(src, pos + 3, 11, Charsets.ISO_8859_1) in GIF_KEEP_APPS
                        else -> false // 주석(0xFE)·알 수 없는 확장
                    }
                    if (keep) out.write(src, pos, end - pos)
                    pos = end
                }
                0x2C -> {
                    require(pos + 10 <= src.size) { "이미지 서술자 오류" }
                    val packed = u8(src, pos + 9)
                    var p = pos + 10
                    if (packed and 0x80 != 0) p += 3 * (1 shl ((packed and 0x07) + 1))
                    p += 1 // LZW 최소 코드 크기
                    val end = skipSubBlocks(p)
                    out.write(src, pos, end - pos)
                    pos = end
                }
                else -> throw IllegalArgumentException("알 수 없는 GIF 블록")
            }
        }
    }

    // ───────────────────────── 공통 ─────────────────────────

    private val EXIF_HEADER = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0x00, 0x00) // "Exif\0\0"
    private val ICC_PROFILE = "ICC_PROFILE".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0)
    private val JFIF = "JFIF".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0)
    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val GIF_KEEP_APPS = setOf("NETSCAPE2.0", "ANIMEXTS1.0")

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun u16be(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)
    private fun u32be(b: ByteArray, i: Int): Long = (u16be(b, i).toLong() shl 16) or u16be(b, i + 2).toLong()
    private fun u32le(b: ByteArray, i: Int): Long =
        u8(b, i).toLong() or (u8(b, i + 1).toLong() shl 8) or (u8(b, i + 2).toLong() shl 16) or (u8(b, i + 3).toLong() shl 24)
    private fun be32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    private fun le32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    private fun startsWith(b: ByteArray, start: Int, len: Int, prefix: ByteArray): Boolean {
        if (len < prefix.size || start + prefix.size > b.size) return false
        for (i in prefix.indices) if (b[start + i] != prefix[i]) return false
        return true
    }
}
