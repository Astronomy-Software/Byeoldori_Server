package com.project.byeoldori.ops

import com.project.byeoldori.community.common.service.LocalStorageService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.web.MockMultipartFile
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/**
 * scripts/cleanup-orphan-thumbnails.sh 동작 확인(임시 업로드 폴더에 실제로 돌린다).
 * - 같은 날짜 폴더에 같은 uuid 의 원본(확장자 무관)이 있으면 썸네일을 남긴다.
 * - 원본이 없으면 고아: 기본(dry-run)은 목록만, --apply 만 지운다. 원본·첨부·json·jpg 아닌 파일은 건드리지 않는다.
 * - 실제 LocalStorageService 가 만든 원본·썸네일 쌍은 고아로 보지 않는다(스크립트가 저장 규칙과 어긋나면 정상 썸네일을 지운다).
 */
class CleanupOrphanThumbnailsScriptTest {

    @TempDir lateinit var tmp: Path
    private lateinit var base: Path
    private lateinit var script: Path

    private val kept = "11111111-1111-1111-1111-111111111111"
    private val orphan = "22222222-2222-2222-2222-222222222222"
    private val jpegKept = "33333333-3333-3333-3333-333333333333"

    @BeforeEach
    fun setUp() {
        assumeTrue(ScriptRunner.bash != null, "bash 가 없어 운영 스크립트 테스트를 건너뜀")
        base = Files.createDirectories(tmp.resolve("uploads"))
        script = ScriptRunner.lfCopy("scripts/cleanup-orphan-thumbnails.sh", Files.createDirectories(tmp.resolve("s")))
    }

    private fun put(rel: String, size: Int = 10): Path {
        val f = base.resolve(rel)
        Files.createDirectories(f.parent)
        Files.write(f, ByteArray(size) { 7 })
        return f
    }

    private fun run(vararg args: String) = ScriptRunner.run(
        script, args.toList(), pathEnv = mapOf("STORAGE_LOCAL_BASE_DIR" to base), workDir = tmp,
    )

    private fun fixture(): Map<String, Path> = linkedMapOf(
        "keptOriginal" to put("2026/12/01/$kept.png"),
        "keptThumb" to put("thumbnails/2026/12/01/$kept.jpg"),
        // 원본이 없는 썸네일(1MiB)
        "orphanThumb" to put("thumbnails/2026/12/01/$orphan.jpg", 1024 * 1024),
        // 원본은 12/01 에 있지만 썸네일은 12/02 — 같은 날짜 폴더가 아니면 고아(1.5MiB)
        "otherDayThumb" to put("thumbnails/2026/12/02/$kept.jpg", 1024 * 1024 + 512 * 1024),
        "jpegOriginal" to put("2026/12/03/$jpegKept.jpeg"),
        "jpegThumb" to put("thumbnails/2026/12/03/$jpegKept.jpg"),
        // 건드리면 안 되는 것들
        "attachment" to put("files/2026/12/01/abc.pdf"),
        "json" to put("json/2026/12/01/def.json"),
        "notJpg" to put("thumbnails/2026/12/01/$orphan.png"),
    )

    @Test
    fun `기본은 dry-run - 고아 썸네일만 나열하고 아무것도 지우지 않는다`() {
        val files = fixture()

        val r = run()

        assertThat(r.code).describedAs(r.err).isZero()
        val listed = r.out.lines().filter { it.contains("/thumbnails/") }.map { it.substringAfter("/uploads/") }.sorted()
        assertThat(listed).containsExactly("thumbnails/2026/12/01/$orphan.jpg", "thumbnails/2026/12/02/$kept.jpg")
        // 1MiB + 1.5MiB = 2.5MiB → 정수 MB 로 내림
        assertThat(r.out.trim().lines().last()).isEqualTo("고아 썸네일 2 개, 2MB — 삭제 대상(dry-run)")
        files.values.forEach { assertThat(it).exists() }
    }

    @Test
    fun `--apply 는 고아 썸네일만 지우고 원본·첨부·json·jpg 아닌 파일은 남긴다, 다시 돌리면 0 개`() {
        val files = fixture()

        val r = run("--apply")

        assertThat(r.code).describedAs(r.err).isZero()
        assertThat(r.out.trim()).isEqualTo("고아 썸네일 2 개, 2MB — 삭제함") // 지울 때는 목록을 찍지 않는다
        assertThat(files.getValue("orphanThumb")).doesNotExist()
        assertThat(files.getValue("otherDayThumb")).doesNotExist()
        (files - "orphanThumb" - "otherDayThumb").forEach { (name, f) -> assertThat(f).describedAs(name).exists() }

        val again = run("--apply")
        assertThat(again.out.trim()).isEqualTo("고아 썸네일 0 개, 0MB — 삭제함")
    }

    @Test
    fun `--apply 가 아닌 인자(오타 등)는 지우지 않는 dry-run 으로 돈다`() {
        val files = fixture()

        val r = run("--aply")

        assertThat(r.code).isZero()
        assertThat(r.out).contains("삭제 대상(dry-run)")
        files.values.forEach { assertThat(it).exists() }
    }

    @Test
    fun `썸네일 폴더가 없으면 아무것도 하지 않고 정상 종료한다`() {
        put("2026/12/01/$kept.png")

        val r = run("--apply")

        assertThat(r.code).isZero()
        assertThat(r.out).contains("썸네일 폴더 없음")
        assertThat(base.resolve("2026/12/01/$kept.png")).exists()
    }

    @Test
    fun `LocalStorageService 가 저장한 원본·썸네일 쌍은 고아로 보지 않는다`() {
        val storage = LocalStorageService(base.toString(), "http://localhost:8080", listOf("image/png", "image/jpeg"), 50)
        val png = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(600, 400, BufferedImage.TYPE_INT_RGB), "png", it) }
        val url = storage.storeImage(MockMultipartFile("file", "a.png", "image/png", png.toByteArray()))
        val thumb = base.resolve(storage.thumbnailUrlOf(url)!!.substringAfter("/files/"))
        assertThat(thumb).exists()

        val r = run("--apply")

        assertThat(r.code).describedAs(r.err).isZero()
        assertThat(r.out.trim()).isEqualTo("고아 썸네일 0 개, 0MB — 삭제함")
        assertThat(thumb).exists()
        assertThat(base.resolve(url.substringAfter("/files/"))).exists()
    }
}
