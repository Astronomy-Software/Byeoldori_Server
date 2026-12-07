package com.project.byeoldori.community.common.tools

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/**
 * 이미 저장된 원본의 메타데이터 일괄 정리: 기본은 dry-run, apply 는 백업 폴더가 있어야 하고 원본을 백업한 뒤 바꾼다.
 * 이미지 원본 외에는 건드리지 않고, 실패는 따로 센다.
 */
class ExistingImageMetadataCleanerTest {

    @TempDir lateinit var dir: Path
    @TempDir lateinit var backupRoot: Path

    private val secret = "GPS-SECRET-LOCATION"

    private fun jpegWithExif(): ByteArray {
        val base = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB), "jpeg", it)
        }.toByteArray()
        val payload = "Exif".toByteArray() + byteArrayOf(0, 0) + secret.toByteArray()
        val len = payload.size + 2
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), len.toByte()) + payload
        return base.copyOfRange(0, 2) + app1 + base.copyOfRange(2, base.size)
    }

    private fun put(rel: String, bytes: ByteArray): Path =
        dir.resolve(rel).also { Files.createDirectories(it.parent); Files.write(it, bytes) }

    private val uuid = "123e4567-e89b-12d3-a456-426614174000"

    @Test
    fun `dry-run 은 세기만 하고 파일을 바꾸지 않는다, apply 는 원본을 백업한 뒤 원본 이미지만 바꾼다`() {
        val dirty = jpegWithExif()
        val original = put("2026/10/20/$uuid.jpeg", dirty)
        val thumb = put("thumbnails/2026/10/20/$uuid.jpg", dirty)
        val attach = put("attach/2026/10/20/0123456789abcdef0123456789abcdef.jpg", dirty)
        val docAttach = put("attach/2026/10/20/fedcba9876543210fedcba9876543210.pdf", dirty)
        val fakeImageAttach = put("attach/2026/10/20/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.png", "not an image at all".toByteArray())
        val clean = put("2026/10/21/223e4567-e89b-12d3-a456-426614174000.png", ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB), "png", it)
        }.toByteArray())
        val broken = put("2026/10/22/323e4567-e89b-12d3-a456-426614174000.jpeg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1))

        val dry = ExistingImageMetadataCleaner.run(dir, apply = false)
        assertThat(dry.scanned).isEqualTo(5)
        assertThat(dry.changed).isEqualTo(2)
        assertThat(dry.unchanged).isEqualTo(2)
        assertThat(dry.failed).isEqualTo(1)
        assertThat(dry.samplePaths).containsExactly("2026/10/20/$uuid.jpeg", "attach/2026/10/20/0123456789abcdef0123456789abcdef.jpg")
        assertThat(Files.readAllBytes(original)).isEqualTo(dirty)

        val backup = backupRoot.resolve("exif-backup")
        val applied = ExistingImageMetadataCleaner.run(dir, apply = true, backupDir = backup)
        assertThat(applied.changed).isEqualTo(2)
        assertThat(applied.failed).isEqualTo(1)
        assertThat(String(Files.readAllBytes(original), Charsets.ISO_8859_1)).doesNotContain(secret)
        assertThat(ImageIO.read(original.toFile()).width).isEqualTo(16)
        // 원본은 같은 상대경로로 백업된다
        assertThat(Files.readAllBytes(backup.resolve("2026/10/20/$uuid.jpeg"))).isEqualTo(dirty)
        // 이미지 첨부도 지우고 백업한다. 썸네일·문서 첨부·이미지가 아닌 첨부·깨진 파일은 그대로, 임시 파일도 남지 않는다
        assertThat(String(Files.readAllBytes(attach), Charsets.ISO_8859_1)).doesNotContain(secret)
        assertThat(Files.readAllBytes(backup.resolve("attach/2026/10/20/0123456789abcdef0123456789abcdef.jpg"))).isEqualTo(dirty)
        assertThat(Files.readAllBytes(thumb)).isEqualTo(dirty)
        assertThat(Files.readAllBytes(docAttach)).isEqualTo(dirty)
        assertThat(String(Files.readAllBytes(fakeImageAttach))).isEqualTo("not an image at all")
        assertThat(Files.size(broken)).isEqualTo(3)
        assertThat(Files.list(original.parent).use { s -> s.map { it.fileName.toString() }.toList() }).containsExactly("$uuid.jpeg")
        assertThat(Files.exists(clean)).isTrue()

        // 다시 돌리면 바꿀 것이 없다
        assertThat(ExistingImageMetadataCleaner.run(dir, apply = true, backupDir = backup).changed).isZero()
    }

    @Test
    fun `대상 폴더가 없거나, apply 에 백업 폴더가 없거나 대상 폴더 안이면 거부한다`() {
        assertThatThrownBy { ExistingImageMetadataCleaner.run(dir.resolve("nope"), apply = false) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ExistingImageMetadataCleaner.run(dir, apply = true) }
            .isInstanceOf(IllegalArgumentException::class.java)
        // 대상 폴더는 /files 로 공개 서빙되므로 GPS 가 남은 백업을 그 안에 두면 안 된다
        assertThatThrownBy { ExistingImageMetadataCleaner.run(dir, apply = true, backupDir = dir.resolve(".backup")) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
