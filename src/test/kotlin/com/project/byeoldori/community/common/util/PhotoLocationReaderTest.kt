package com.project.byeoldori.community.common.util

import com.project.byeoldori.community.common.util.ExifTestImages.gpsTiff
import com.project.byeoldori.community.common.util.ExifTestImages.jpeg
import com.project.byeoldori.community.common.util.ExifTestImages.png
import com.project.byeoldori.community.common.util.ExifTestImages.webp
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDateTime
import kotlin.random.Random

/** 업로드 원본 EXIF 의 촬영 위치·시각 읽기. 테스트 안에서 만든 TIFF(가짜 좌표)로 확인한다. */
class PhotoLocationReaderTest {

    private val lat = BigDecimal("37.566633")
    private val lon = BigDecimal("126.978000")
    private val taken = LocalDateTime.of(2026, 11, 30, 21, 15, 42)

    @Test
    fun `JPEG APP1 의 GPS 와 촬영 시각을 읽는다(빅·리틀 엔디언)`() {
        for (little in listOf(false, true)) {
            val loc = PhotoLocationReader.read(jpeg(gpsTiff(little = little)), "jpeg")!!
            assertThat(loc.latitude).isEqualTo(lat)
            assertThat(loc.longitude).isEqualTo(lon)
            assertThat(loc.takenAt).isEqualTo(taken)
        }
    }

    @Test
    fun `남위·서경은 음수다`() {
        val loc = PhotoLocationReader.read(jpeg(gpsTiff(latRef = "S", lonRef = "W", little = true)), "jpeg")!!
        assertThat(loc.latitude).isEqualTo(lat.negate())
        assertThat(loc.longitude).isEqualTo(lon.negate())
    }

    @Test
    fun `PNG eXIf(접두어 유무)와 WebP EXIF 청크도 읽는다`() {
        listOf(png(gpsTiff()) to "png", png(gpsTiff(little = true), withExifPrefix = true) to "png", webp(gpsTiff()) to "webp")
            .forEach { (bytes, format) ->
                val loc = PhotoLocationReader.read(bytes, format)
                assertThat(loc?.latitude).describedAs(format).isEqualTo(lat)
                assertThat(loc?.longitude).describedAs(format).isEqualTo(lon)
                assertThat(loc?.takenAt).describedAs(format).isEqualTo(taken)
            }
    }

    @Test
    fun `촬영 시각이 없거나 깨졌으면 위치만 읽는다`() {
        assertThat(PhotoLocationReader.read(jpeg(gpsTiff(dateTimeOriginal = null)), "jpeg")!!.takenAt).isNull()
        for (bad in listOf("0000:00:00 00:00:00", "2026:02:30 10:00:00", "    :  :     :  :  ", "garbage")) {
            val loc = PhotoLocationReader.read(jpeg(gpsTiff(dateTimeOriginal = bad)), "jpeg")
            assertThat(loc?.latitude).describedAs(bad).isEqualTo(lat)
            assertThat(loc?.takenAt).describedAs(bad).isNull()
        }
    }

    @Test
    fun `좌표가 0,0 이거나 범위 밖이거나 방향이 없거나 측정 무효(V)면 저장하지 않는다`() {
        val cases = mapOf(
            "0,0" to gpsTiff(lat = Triple(0, 0, 0.0), lon = Triple(0, 0, 0.0)),
            "위도 범위 밖" to gpsTiff(lat = Triple(91, 0, 0.0)),
            "경도 범위 밖" to gpsTiff(lon = Triple(181, 0, 0.0)),
            "위도 방향 없음" to gpsTiff(latRef = null),
            "경도 방향 이상" to gpsTiff(lonRef = "X"),
            "측정 무효" to gpsTiff(status = "V"),
        )
        cases.forEach { (name, tiff) -> assertThat(PhotoLocationReader.read(jpeg(tiff), "jpeg")).describedAs(name).isNull() }
        // 한쪽만 0 인 좌표(적도·본초 자오선)는 정상
        assertThat(PhotoLocationReader.read(jpeg(gpsTiff(lat = Triple(0, 0, 0.0))), "jpeg")!!.latitude.signum()).isZero()
        // A(측정 유효)는 그대로
        assertThat(PhotoLocationReader.read(jpeg(gpsTiff(status = "A")), "jpeg")).isNotNull()
    }

    @Test
    fun `분모가 0 인 유리수는 저장하지 않는다`() {
        val e = ExifTestImages.Enc(false)
        val tiff = ExifTestImages.tiff(
            false,
            gps = listOf(
                e.ascii(1, "N"), e.rationals(2, 37L to 1L, 33L to 0L, 0L to 1L),
                e.ascii(3, "E"), e.dms(4, 127, 0, 0.0),
            ),
        )
        assertThat(PhotoLocationReader.read(jpeg(tiff), "jpeg")).isNull()
    }

    @Test
    fun `GPS 가 없거나 EXIF 가 없거나 GIF 면 null`() {
        val e = ExifTestImages.Enc(false)
        val noGps = ExifTestImages.tiff(false, ifd0 = listOf(e.short(0x0112, 1)), gps = null, exif = listOf(e.ascii(0x9003, "2026:11:30 21:15:42")))
        assertThat(PhotoLocationReader.read(jpeg(noGps), "jpeg")).isNull()
        assertThat(PhotoLocationReader.read(jpeg(ByteArray(0)), "jpeg")).describedAs("빈 TIFF").isNull()
        assertThat(PhotoLocationReader.read("GIF89a".toByteArray() + ByteArray(20), "gif")).isNull()
        assertThat(PhotoLocationReader.read(ByteArray(0), "jpeg")).isNull()
        assertThat(PhotoLocationReader.read(jpeg(gpsTiff()), null)).isNull()
    }

    @Test
    fun `깨지거나 잘린 입력에도 예외 없이 null 이거나 정상 값이다`() {
        val full = jpeg(gpsTiff())
        for (cut in 0 until full.size step 7) {
            val loc = PhotoLocationReader.read(full.copyOf(cut), "jpeg")
            if (loc != null) assertThat(loc.latitude).isEqualTo(lat)
        }
        val rnd = Random(42)
        repeat(300) {
            val noisy = full.copyOf().also { b -> repeat(5) { b[rnd.nextInt(2, 200)] = rnd.nextInt(256).toByte() } }
            PhotoLocationReader.read(noisy, "jpeg") // 예외가 나면 실패
            PhotoLocationReader.read(rnd.nextBytes(rnd.nextInt(0, 300)), listOf("jpeg", "png", "webp").random(rnd))
        }
    }

    @Test
    fun `메타데이터를 지운 공개 파일에서는 위치를 읽을 수 없다`() {
        for ((bytes, format) in listOf(jpeg(gpsTiff()) to "jpeg", png(gpsTiff()) to "png", webp(gpsTiff()) to "webp")) {
            assertThat(PhotoLocationReader.read(bytes, format)).describedAs("원본 $format").isNotNull()
            val cleaned = ImageMetadataStripper.strip(bytes, format, 8, 8)
            assertThat(PhotoLocationReader.read(cleaned, format)).describedAs("공개 $format").isNull()
        }
    }
}
