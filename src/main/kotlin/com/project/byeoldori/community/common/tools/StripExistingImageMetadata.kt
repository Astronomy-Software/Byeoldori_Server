package com.project.byeoldori.community.common.tools

import com.project.byeoldori.community.common.util.ImageMetadataStripper
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import javax.imageio.ImageIO
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * 1회성 운영 도구: 메타데이터 제거를 넣기 전에 저장된 업로드 원본(baseDir/yyyy/MM/dd/<uuid>.<ext>)에서
 * EXIF(GPS 등)·XMP·주석을 지운다. 업로드 때와 같은 ImageMetadataStripper 를 쓴다.
 * 썸네일(thumbnails/)·첨부(attach/)·json 은 건드리지 않는다(썸네일은 처음부터 메타데이터 없이 만들어졌다).
 *
 * 기본은 바뀔 파일 수만 세는 dry-run 이고, --apply 를 줘야 같은 폴더의 임시 파일에 쓴 뒤 원자적으로 바꿔 넣는다.
 * 실행은 scripts/strip-existing-exif.sh 를 쓴다(앱 jar 안의 이 main 을 PropertiesLauncher 로 띄운다).
 */
object ExistingImageMetadataCleaner {

    private val IMAGE_PATH = Regex("""^\d{4}/\d{2}/\d{2}/[0-9A-Fa-f-]{36}\.(jpeg|png|webp|gif)$""")

    data class Report(
        val scanned: Int,
        val changed: Int,
        val unchanged: Int,
        val failed: Int,
        val bytesBefore: Long,
        val bytesAfter: Long,
        val samplePaths: List<String>,
    )

    fun run(root: Path, apply: Boolean, sampleLimit: Int = 20): Report {
        var scanned = 0; var changed = 0; var unchanged = 0; var failed = 0
        var before = 0L; var after = 0L
        val samples = mutableListOf<String>()
        val base = root.toAbsolutePath().normalize()
        if (!Files.isDirectory(base)) return Report(0, 0, 0, 0, 0, 0, emptyList())

        val targets = Files.walk(base).use { s ->
            s.filter { it.isRegularFile() }
                .map { base.relativize(it).joinToString("/") }
                .filter { IMAGE_PATH.matches(it) }
                .sorted()
                .toList()
        }
        for (rel in targets) {
            scanned++
            val file = base.resolve(rel)
            try {
                val bytes = Files.readAllBytes(file)
                val format = rel.substringAfterLast('.')
                val (w, h) = if (format == "jpeg") headerSize(file) else (0 to 0)
                val cleaned = ImageMetadataStripper.strip(bytes, format, w, h)
                if (cleaned.contentEquals(bytes)) {
                    unchanged++
                    continue
                }
                changed++
                before += bytes.size
                after += cleaned.size
                if (samples.size < sampleLimit) samples += rel
                if (apply) replaceAtomically(file, cleaned)
            } catch (e: Exception) {
                failed++
            }
        }
        return Report(scanned, changed, unchanged, failed, before, after, samples)
    }

    private fun headerSize(file: Path): Pair<Int, Int> = try {
        ImageIO.createImageInputStream(file.toFile())?.use { iis ->
            val readers = ImageIO.getImageReaders(iis)
            if (!readers.hasNext()) return 0 to 0
            val r = readers.next()
            try {
                r.setInput(iis, true, true)
                r.getWidth(0) to r.getHeight(0)
            } finally {
                r.dispose()
            }
        } ?: (0 to 0)
    } catch (e: IOException) {
        0 to 0
    }

    private fun replaceAtomically(file: Path, bytes: ByteArray) {
        val tmp = file.resolveSibling(".${file.name}.strip-tmp")
        try {
            Files.write(tmp, bytes)
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}

/** 사용: <baseDir> [--apply]. baseDir 를 빼면 STORAGE_LOCAL_BASE_DIR, 그것도 없으면 /data/uploads. */
fun main(args: Array<String>) {
    ImageIO.scanForPlugins()
    val apply = "--apply" in args
    val root = Paths.get(
        args.firstOrNull { !it.startsWith("--") } ?: System.getenv("STORAGE_LOCAL_BASE_DIR") ?: "/data/uploads"
    )
    val r = ExistingImageMetadataCleaner.run(root, apply)
    val mode = if (apply) "바꿔 씀" else "dry-run(바꿀 대상만 셈, 파일은 그대로)"
    println("대상 폴더: $root — $mode")
    println("검사 ${r.scanned}개, 메타데이터 있음 ${r.changed}개, 이미 깨끗함 ${r.unchanged}개, 읽기 실패 ${r.failed}개")
    println("크기: ${r.bytesBefore / 1024}KB → ${r.bytesAfter / 1024}KB")
    if (r.samplePaths.isNotEmpty()) {
        println("예시(최대 ${r.samplePaths.size}개):")
        r.samplePaths.forEach { println("  $it") }
    }
}
