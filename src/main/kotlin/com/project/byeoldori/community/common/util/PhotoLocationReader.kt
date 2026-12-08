package com.project.byeoldori.community.common.util

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/**
 * 업로드 원본(메타데이터를 지우기 전 바이트)의 EXIF 에서 촬영 위치(GPS 위도·경도)와 촬영 시각(DateTimeOriginal)을 읽는다.
 * 읽은 값은 업로드 기록(uploaded_file)에만 보관하고, 공개 파일에서는 ImageMetadataStripper 가 그대로 지운다.
 *
 * - JPEG: 첫 APP1 "Exif" 세그먼트. PNG: eXIf 청크. WebP: EXIF 청크. GIF 는 EXIF 가 없다.
 * - 좌표가 없거나 깨졌거나 범위를 벗어나거나(0,0) 이거나 GPSStatus 가 V(측정 무효)이면 null.
 * - 좌표는 도·분·초 RATIONAL 정확히 3개이고 분·초가 60 미만일 때만 받는다.
 * - 촬영 시각은 위치가 있을 때만 함께 돌려준다. 카메라 현지 시각을 그대로 두고(연도 4자리 1900–9999만),
 *   OffsetTimeOriginal 이 있으면 시차("+09:00")를 따로 돌려준다(UTC 로 바꾸지 않는다 — 시차가 없는 사진과 뜻이 섞이지 않게).
 *   형식이 틀리면 시각·시차만 버리고 위치는 그대로 둔다.
 * - 어떤 입력에도 예외를 던지지 않는다(업로드를 막지 않는다). 좌표는 로그에 남기지 않는다.
 */
object PhotoLocationReader {

    data class PhotoLocation(
        val latitude: BigDecimal,
        val longitude: BigDecimal,
        /** 카메라 현지 시각(시간대 정보 없이 찍힌 그대로) */
        val takenAt: LocalDateTime?,
        /** OffsetTimeOriginal(예: "+09:00"). 있으면 takenAt 의 UTC 기준 시차, 없으면 모름 */
        val takenAtOffset: String? = null,
    )

    /** format 은 ImageMagicDetector 의 값(jpeg·png·webp·gif). */
    fun read(bytes: ByteArray, format: String?): PhotoLocation? = try {
        val tiff = when (format) {
            "jpeg" -> jpegExif(bytes)
            "png" -> pngExif(bytes)
            "webp" -> webpExif(bytes)
            else -> null
        }
        tiff?.let { (start, len) -> Tiff(bytes, start, len).location() }
    } catch (e: Exception) {
        null
    }

    // ───────────────────────── 컨테이너에서 TIFF 위치 찾기 ─────────────────────────

    private val EXIF_HEADER = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0x00, 0x00) // "Exif\0\0"

    private fun jpegExif(b: ByteArray): Pair<Int, Int>? {
        if (b.size < 4 || u8(b, 0) != 0xFF || u8(b, 1) != 0xD8) return null
        var pos = 2
        while (pos + 3 < b.size && u8(b, pos) == 0xFF) {
            val marker = u8(b, pos + 1)
            if (marker == 0xFF) { pos++; continue }
            if (marker == 0xD9 || marker == 0xDA) return null
            if (marker == 0x01 || marker in 0xD0..0xD7) { pos += 2; continue }
            val len = u16be(b, pos + 2)
            if (len < 2 || pos + 2 + len > b.size) return null
            if (marker == 0xE1 && startsWith(b, pos + 4, len - 2, EXIF_HEADER)) {
                return (pos + 4 + EXIF_HEADER.size) to (len - 2 - EXIF_HEADER.size)
            }
            pos += 2 + len
        }
        return null
    }

    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    private fun pngExif(b: ByteArray): Pair<Int, Int>? {
        if (b.size < 8 || !startsWith(b, 0, 8, PNG_SIGNATURE)) return null
        var pos = 8
        while (pos + 12 <= b.size) {
            val len = u32be(b, pos)
            if (len < 0 || len > b.size - pos - 12) return null
            val type = String(b, pos + 4, 4, Charsets.ISO_8859_1)
            if (type == "eXIf") return exifPayload(b, pos + 8, len.toInt())
            if (type == "IEND") return null
            pos += 12 + len.toInt()
        }
        return null
    }

    private fun webpExif(b: ByteArray): Pair<Int, Int>? {
        if (b.size < 12 || String(b, 0, 4, Charsets.ISO_8859_1) != "RIFF" || String(b, 8, 4, Charsets.ISO_8859_1) != "WEBP") return null
        val riffEnd = minOf(b.size.toLong(), 8 + u32le(b, 4)).toInt()
        var pos = 12
        while (pos + 8 <= riffEnd) {
            val size = u32le(b, pos + 4)
            if (pos + 8 + size > b.size) return null
            if (String(b, pos, 4, Charsets.ISO_8859_1) == "EXIF") return exifPayload(b, pos + 8, size.toInt())
            pos = (pos + 8 + size + (size and 1)).toInt()
        }
        return null
    }

    // 일부 프로그램은 eXIf·EXIF 청크에도 "Exif\0\0" 접두어를 넣는다
    private fun exifPayload(b: ByteArray, start: Int, len: Int): Pair<Int, Int> =
        if (startsWith(b, start, len, EXIF_HEADER)) (start + 6) to (len - 6) else start to len

    // ───────────────────────── TIFF(EXIF) 해석 ─────────────────────────

    private const val TAG_EXIF_IFD = 0x8769
    private const val TAG_GPS_IFD = 0x8825
    private const val TAG_DATETIME_ORIGINAL = 0x9003
    private const val TAG_OFFSET_TIME_ORIGINAL = 0x9011
    private const val GPS_LAT_REF = 0x0001
    private const val GPS_LAT = 0x0002
    private const val GPS_LON_REF = 0x0003
    private const val GPS_LON = 0x0004
    private const val GPS_STATUS = 0x0009

    private const val TYPE_ASCII = 2
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4
    private const val TYPE_RATIONAL = 5

    private val EXIF_DATETIME_SHAPE = Regex("""\d{4}:\d{2}:\d{2} \d{2}:\d{2}:\d{2}""")
    private val EXIF_OFFSET_SHAPE = Regex("""([+-])(\d{2}):(\d{2})""")

    private val EXIF_DATETIME: DateTimeFormatter =
        DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)

    private class Entry(val type: Int, val count: Long, val valuePos: Int)

    /** b[start, start+length) 의 TIFF 구조. 모든 오프셋은 start 기준이고 범위를 벗어나면 null 로 처리한다. */
    private class Tiff(val b: ByteArray, val start: Int, val length: Int) {
        private val little: Boolean

        init {
            require(length >= 8 && start >= 0 && start + length <= b.size)
            little = when {
                b[start] == 'I'.code.toByte() && b[start + 1] == 'I'.code.toByte() -> true
                b[start] == 'M'.code.toByte() && b[start + 1] == 'M'.code.toByte() -> false
                else -> throw IllegalArgumentException("바이트 순서 없음")
            }
            require(u16(2) == 42)
        }

        fun u16(off: Int): Int {
            require(off >= 0 && off + 2 <= length)
            val i = start + off
            return if (little) u8(b, i) or (u8(b, i + 1) shl 8) else u16be(b, i)
        }

        fun u32(off: Int): Long {
            require(off >= 0 && off + 4 <= length)
            return if (little) u16(off).toLong() or (u16(off + 2).toLong() shl 16)
            else (u16(off).toLong() shl 16) or u16(off + 2).toLong()
        }

        private fun ifd(offset: Long): Map<Int, Entry> {
            if (offset < 8 || offset + 2 > length) return emptyMap()
            val off = offset.toInt()
            val count = u16(off)
            val out = HashMap<Int, Entry>()
            for (i in 0 until count) {
                val e = off + 2 + i * 12
                if (e + 12 > length) break
                val type = u16(e + 2)
                val n = u32(e + 4)
                val unit = when (type) { 1, 2, 6, 7 -> 1; 3, 8 -> 2; 4, 9, 11 -> 4; 5, 10, 12 -> 8; else -> 0 }
                val total = unit.toLong() * n
                val valuePos = if (total <= 4) e + 8 else u32(e + 8).let { if (it + total > length) -1 else it.toInt() }
                if (unit > 0 && valuePos >= 0) out.putIfAbsent(u16(e), Entry(type, n, valuePos))
            }
            return out
        }

        private fun pointer(entries: Map<Int, Entry>, tag: Int): Long? {
            val e = entries[tag] ?: return null
            if (e.count < 1) return null
            return when (e.type) { TYPE_LONG -> u32(e.valuePos); TYPE_SHORT -> u16(e.valuePos).toLong(); else -> null }
        }

        private fun ascii(e: Entry?): String? {
            if (e == null || e.type != TYPE_ASCII || e.count < 1 || e.count > 64) return null
            val s = String(b, start + e.valuePos, e.count.toInt(), Charsets.ISO_8859_1)
            return s.substringBefore('\u0000').trim()
        }

        /**
         * 도·분·초 RATIONAL 정확히 3개 → 도. 분모가 0 이거나 분·초가 0..60 범위(60 미만)를 벗어나면 null
         * (예: 37° 75′ 0″ 을 38.25° 로 바꿔 그럴듯한 좌표로 저장하지 않는다).
         */
        private fun dms(e: Entry?): Double? {
            if (e == null || e.type != TYPE_RATIONAL || e.count != 3L) return null
            val parts = DoubleArray(3)
            for (i in 0 until 3) {
                val num = u32(e.valuePos + i * 8)
                val den = u32(e.valuePos + i * 8 + 4)
                if (den == 0L) return null
                parts[i] = num.toDouble() / den.toDouble()
            }
            val (deg, min, sec) = parts
            if (min >= 60.0 || sec >= 60.0) return null
            return deg + min / 60.0 + sec / 3600.0
        }

        fun location(): PhotoLocation? {
            val ifd0 = ifd(u32(4))
            val gps = ifd(pointer(ifd0, TAG_GPS_IFD) ?: return null)
            if (ascii(gps[GPS_STATUS]) == "V") return null
            val latAbs = dms(gps[GPS_LAT]) ?: return null
            val lonAbs = dms(gps[GPS_LON]) ?: return null
            val lat = when (ascii(gps[GPS_LAT_REF])) { "N" -> latAbs; "S" -> -latAbs; else -> return null }
            val lon = when (ascii(gps[GPS_LON_REF])) { "E" -> lonAbs; "W" -> -lonAbs; else -> return null }
            if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
            val latitude = BigDecimal.valueOf(lat).setScale(6, RoundingMode.HALF_UP)
            val longitude = BigDecimal.valueOf(lon).setScale(6, RoundingMode.HALF_UP)
            if (latitude.signum() == 0 && longitude.signum() == 0) return null
            val exif = pointer(ifd0, TAG_EXIF_IFD)?.let { ifd(it) } ?: emptyMap()
            val takenAt = takenAt(exif)
            return PhotoLocation(latitude, longitude, takenAt, takenAt?.let { offset(exif) })
        }

        /**
         * DateTimeOriginal. "YYYY:MM:DD HH:MM:SS"(연도 정확히 4자리, 1900–9999 — MySQL DATETIME 범위)만 받는다.
         * 형식·날짜가 틀리면 null(위치는 그대로 보관, 업로드를 막지 않는다).
         */
        private fun takenAt(exif: Map<Int, Entry>): LocalDateTime? = try {
            ascii(exif[TAG_DATETIME_ORIGINAL])
                ?.takeIf { EXIF_DATETIME_SHAPE.matches(it) }
                ?.let { LocalDateTime.parse(it, EXIF_DATETIME) }
                ?.takeIf { it.year in 1900..9999 }
        } catch (e: Exception) {
            null
        }

        /** OffsetTimeOriginal("+09:00" 꼴, UTC 기준 -12:00..+14:00). 없거나 형식이 틀리면 null(시간대 모름). */
        private fun offset(exif: Map<Int, Entry>): String? = try {
            ascii(exif[TAG_OFFSET_TIME_ORIGINAL])?.let { s ->
                EXIF_OFFSET_SHAPE.matchEntire(s)?.let { m ->
                    val minutes = m.groupValues[2].toInt() * 60 + m.groupValues[3].toInt()
                    val signed = if (m.groupValues[1] == "-") -minutes else minutes
                    s.takeIf { m.groupValues[3].toInt() < 60 && signed in -12 * 60..14 * 60 }
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    // ───────────────────────── 공통 ─────────────────────────

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun u16be(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)
    private fun u32be(b: ByteArray, i: Int): Long = (u16be(b, i).toLong() shl 16) or u16be(b, i + 2).toLong()
    private fun u32le(b: ByteArray, i: Int): Long =
        u8(b, i).toLong() or (u8(b, i + 1).toLong() shl 8) or (u8(b, i + 2).toLong() shl 16) or (u8(b, i + 3).toLong() shl 24)

    private fun startsWith(b: ByteArray, start: Int, len: Int, prefix: ByteArray): Boolean {
        if (len < prefix.size || start < 0 || start + prefix.size > b.size) return false
        for (i in prefix.indices) if (b[start + i] != prefix[i]) return false
        return true
    }
}
