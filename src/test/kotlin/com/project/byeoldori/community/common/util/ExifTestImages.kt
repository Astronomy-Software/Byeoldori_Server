package com.project.byeoldori.community.common.util

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import javax.imageio.ImageIO

/**
 * 테스트용 EXIF(GPS·촬영 시각)가 든 이미지 바이트를 만든다. 실제 폰 사진 대신 TIFF 구조를 직접 쓴다.
 * 모든 좌표는 가짜 값이다.
 */
object ExifTestImages {

    class Entry(val tag: Int, val type: Int, val count: Int, val data: ByteArray)

    class Enc(val little: Boolean) {
        fun u16(v: Int) = if (little) byteArrayOf(v.toByte(), (v shr 8).toByte()) else byteArrayOf((v shr 8).toByte(), v.toByte())
        fun u32(v: Long) = if (little) {
            byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
        } else {
            byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        }

        fun ascii(tag: Int, s: String) = (s.toByteArray(Charsets.ISO_8859_1) + 0.toByte()).let { Entry(tag, 2, it.size, it) }
        fun short(tag: Int, v: Int) = Entry(tag, 3, 1, u16(v))
        fun rationals(tag: Int, vararg r: Pair<Long, Long>) =
            Entry(tag, 5, r.size, r.fold(ByteArray(0)) { acc, (n, d) -> acc + u32(n) + u32(d) })

        /** 도·분·초(초는 소수 둘째 자리까지) */
        fun dms(tag: Int, deg: Long, min: Long, sec: Double) =
            rationals(tag, deg to 1L, min to 1L, Math.round(sec * 100) to 100L)
    }

    /**
     * TIFF(헤더부터). IFD0 에 GPS·Exif IFD 포인터를 자동으로 넣는다.
     * gps·exif 가 null 이면 그 IFD 와 포인터를 만들지 않는다.
     */
    fun tiff(little: Boolean, ifd0: List<Entry> = emptyList(), gps: List<Entry>?, exif: List<Entry>? = null): ByteArray {
        val enc = Enc(little)
        val pointerCount = listOfNotNull(gps, exif).size
        val ifd0Count = ifd0.size + pointerCount
        fun ifdSize(n: Int) = 2 + 12 * n + 4
        val ifd0Off = 8L
        var off = ifd0Off + ifdSize(ifd0Count)
        val gpsOff = gps?.let { off.also { off += ifdSize(gps.size) } }
        val exifOff = exif?.let { off.also { off += ifdSize(exif.size) } }
        var dataOff = off

        val data = ByteArrayOutputStream()
        fun ifdBytes(entries: List<Entry>): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(enc.u16(entries.size))
            entries.sortedBy { it.tag }.forEach { e ->
                out.write(enc.u16(e.tag)); out.write(enc.u16(e.type)); out.write(enc.u32(e.count.toLong()))
                if (e.data.size <= 4) {
                    out.write(e.data + ByteArray(4 - e.data.size))
                } else {
                    out.write(enc.u32(dataOff))
                    data.write(e.data)
                    dataOff += e.data.size
                    if (e.data.size % 2 == 1) { data.write(0); dataOff++ }
                }
            }
            out.write(enc.u32(0))
            return out.toByteArray()
        }

        val pointers = listOfNotNull(
            gpsOff?.let { Entry(0x8825, 4, 1, enc.u32(it)) },
            exifOff?.let { Entry(0x8769, 4, 1, enc.u32(it)) },
        )
        val out = ByteArrayOutputStream()
        out.write(if (little) "II".toByteArray() else "MM".toByteArray())
        out.write(enc.u16(42)); out.write(enc.u32(ifd0Off))
        out.write(ifdBytes(ifd0 + pointers))
        gps?.let { out.write(ifdBytes(it)) }
        exif?.let { out.write(ifdBytes(it)) }
        out.write(data.toByteArray())
        return out.toByteArray()
    }

    /** 위도·경도(N/S, E/W)와 선택적 촬영 시각을 담은 TIFF */
    fun gpsTiff(
        latRef: String? = "N", lat: Triple<Long, Long, Double> = Triple(37, 33, 59.88),
        lonRef: String? = "E", lon: Triple<Long, Long, Double> = Triple(126, 58, 40.8),
        dateTimeOriginal: String? = "2026:11:30 21:15:42",
        little: Boolean = false,
        status: String? = null,
        offsetTimeOriginal: String? = null,
    ): ByteArray {
        val e = Enc(little)
        val gps = listOfNotNull(
            latRef?.let { e.ascii(0x0001, it) },
            e.dms(0x0002, lat.first, lat.second, lat.third),
            lonRef?.let { e.ascii(0x0003, it) },
            e.dms(0x0004, lon.first, lon.second, lon.third),
            status?.let { e.ascii(0x0009, it) },
        )
        val exif = listOfNotNull(dateTimeOriginal?.let { e.ascii(0x9003, it) }, offsetTimeOriginal?.let { e.ascii(0x9011, it) })
            .takeIf { it.isNotEmpty() }
        return tiff(little, gps = gps, exif = exif)
    }

    private val EXIF_HEADER = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0x00, 0x00)

    private fun encode(format: String): ByteArray {
        val img = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB).also { i ->
            for (y in 0 until 8) for (x in 0 until 8) i.setRGB(x, y, (x * 30 shl 16) or (y * 30 shl 8))
        }
        return ByteArrayOutputStream().also { ImageIO.write(img, format, it) }.toByteArray()
    }

    /** 실제로 디코딩되는 8x8 JPEG 의 SOI 바로 뒤에 APP1(Exif) 을 넣는다. */
    fun jpeg(tiff: ByteArray): ByteArray {
        val base = encode("jpeg")
        val payload = EXIF_HEADER + tiff
        val len = payload.size + 2
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), len.toByte()) + payload
        return base.copyOfRange(0, 2) + app1 + base.copyOfRange(2, base.size)
    }

    private fun be32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

    /** 실제 8x8 PNG 의 IHDR 뒤에 eXIf 청크를 넣는다. */
    fun png(tiff: ByteArray, withExifPrefix: Boolean = false): ByteArray {
        val base = encode("png")
        val data = if (withExifPrefix) EXIF_HEADER + tiff else tiff
        val type = "eXIf".toByteArray(Charsets.ISO_8859_1)
        val crc = CRC32().apply { update(type); update(data) }.value
        val chunk = be32(data.size.toLong()) + type + data + be32(crc)
        val ihdrEnd = 8 + 12 + 13
        return base.copyOfRange(0, ihdrEnd) + chunk + base.copyOfRange(ihdrEnd, base.size)
    }

    private fun le32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    private fun riff(fourcc: String, data: ByteArray): ByteArray =
        fourcc.toByteArray(Charsets.ISO_8859_1) + le32(data.size.toLong()) + data + (if (data.size % 2 == 1) byteArrayOf(0) else ByteArray(0))

    /** VP8X + (가짜) VP8L + 끝에 EXIF 청크인 WebP 컨테이너. 화상 데이터는 디코딩하지 않는 테스트에만 쓴다. */
    fun webp(tiff: ByteArray): ByteArray {
        val vp8x = byteArrayOf(0x08, 0, 0, 0, 7, 0, 0, 7, 0, 0) // EXIF 플래그, 8x8
        val body = riff("VP8X", vp8x) + riff("VP8L", ByteArray(5)) + riff("EXIF", tiff)
        return "RIFF".toByteArray(Charsets.ISO_8859_1) + le32(4L + body.size) + "WEBP".toByteArray(Charsets.ISO_8859_1) + body
    }
}
