package com.project.byeoldori.community.common.tools

import com.project.byeoldori.community.common.util.ImageMetadataStripper
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/**
 * 1회성 운영 도구: 메타데이터 제거를 넣기 전에 저장된 업로드 원본(baseDir/yyyy/MM/dd/<uuid>.<ext>)과
 * 이미지 첨부(baseDir/attach/yyyy/MM/dd/<32자>.<jpg|jpeg|png|gif|webp>)에서 EXIF(GPS 등)·XMP·주석을 지운다.
 * 업로드 때와 같은 ImageMetadataStripper 를 쓴다. 첨부는 확장자가 아니라 내용(매직 넘버)으로 형식을 정하고,
 * 이미지가 아니면 건드리지 않는다. 썸네일(thumbnails/)·json 과 문서 첨부는 건드리지 않는다.
 *
 * - 기본은 바뀔 파일 수만 세는 dry-run 이다.
 * - apply 는 백업 폴더가 반드시 있어야 하고, 바꾸기 전에 원본을 백업 폴더의 같은 상대경로로 복사한다.
 *   백업 폴더는 공개 서빙되는 baseDir 밖이어야 한다(백업에는 GPS 가 그대로 있다).
 * - 바꿀 내용은 같은 폴더에 새로 만든(이름이 겹치지 않는) 임시 파일에 쓴 뒤 원자적으로 바꿔 넣는다.
 *   심볼릭 링크는 따라가지 않는다(원본이 링크면 건너뛰고 실패로 센다).
 * 실행은 scripts/strip-existing-exif.sh 를 쓴다(앱 jar 안의 이 main 을 PropertiesLauncher 로 띄운다).
 */
object ExistingImageMetadataCleaner {

    private val IMAGE_PATH = Regex("""^\d{4}/\d{2}/\d{2}/[0-9A-Fa-f-]{36}\.(jpeg|png|webp|gif)$""")
    private val ATTACH_IMAGE_PATH = Regex("""^attach/\d{4}/\d{2}/\d{2}/[0-9A-Fa-f]{32}\.(jpg|jpeg|png|webp|gif)$""")

    data class Report(
        val scanned: Int,
        /** dry-run: 메타데이터가 있어 바뀔 파일 수. apply: 실제로 바꿔 넣기까지 끝난 파일 수 */
        val changed: Int,
        val unchanged: Int,
        val failed: Int,
        val bytesBefore: Long,
        val bytesAfter: Long,
        val samplePaths: List<String>,
    )

    /**
     * @param backupDir apply 일 때 필수. baseDir 밖이어야 한다.
     * @throws IllegalArgumentException baseDir 가 폴더가 아니거나, apply 인데 백업 폴더가 없거나 baseDir 안이면
     */
    fun run(root: Path, apply: Boolean, backupDir: Path? = null, sampleLimit: Int = 20): Report {
        val base = root.toAbsolutePath().normalize()
        require(Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) { "대상 폴더가 없거나 폴더가 아닙니다: $base" }
        val backup = if (apply) {
            requireNotNull(backupDir) { "--apply 에는 백업 폴더(--backup-dir)가 필요합니다" }.toAbsolutePath().normalize()
                .also { require(!it.startsWith(base)) { "백업 폴더는 공개 서빙되는 대상 폴더 밖이어야 합니다: $it" } }
        } else null

        var scanned = 0; var changed = 0; var unchanged = 0; var failed = 0
        var before = 0L; var after = 0L
        val samples = mutableListOf<String>()

        // Files.walk 는 기본적으로 심볼릭 링크를 따라가지 않는다
        val targets = Files.walk(base).use { s ->
            s.filter { !Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
                .map { base.relativize(it).joinToString("/") }
                .filter { IMAGE_PATH.matches(it) || ATTACH_IMAGE_PATH.matches(it) }
                .sorted()
                .toList()
        }
        for (rel in targets) {
            scanned++
            val file = base.resolve(rel)
            try {
                require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) { "일반 파일이 아님" }
                val bytes = Files.readAllBytes(file)
                val format = if (rel.startsWith("attach/")) sniff(bytes) else rel.substringAfterLast('.')
                if (format == null) { // 이미지 확장자지만 내용이 이미지가 아닌 첨부
                    unchanged++
                    continue
                }
                val (w, h) = if (format == "jpeg") headerSize(file) else (0 to 0)
                val cleaned = ImageMetadataStripper.strip(bytes, format, w, h)
                if (cleaned.contentEquals(bytes)) {
                    unchanged++
                    continue
                }
                if (backup != null) {
                    backupOriginal(file, backup.resolve(rel))
                    replaceAtomically(file, cleaned)
                }
                changed++
                before += bytes.size
                after += cleaned.size
                if (samples.size < sampleLimit) samples += rel
            } catch (e: Exception) {
                failed++
                System.err.println("실패: $rel (${e.javaClass.simpleName})")
            }
        }
        return Report(scanned, changed, unchanged, failed, before, after, samples)
    }

    /** 내용으로 정한 이미지 형식(ImageMagicDetector 와 같은 규칙). 이미지가 아니면 null. */
    internal fun sniff(b: ByteArray): String? {
        if (b.size < 12) return null
        if (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) return "jpeg"
        if (b.copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))) return "png"
        if (String(b, 0, 4, Charsets.ISO_8859_1) == "GIF8") return "gif"
        if (String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP") return "webp"
        return null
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

    /** 원본을 백업 폴더에 복사한다. 이미 있으면(앞선 실행이 바꾸기 전에 멈춘 경우) 처음 백업을 그대로 둔다. */
    private fun backupOriginal(file: Path, target: Path) {
        Files.createDirectories(target.parent)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            require(Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) { "백업 경로가 일반 파일이 아님" }
            return
        }
        Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS)
    }

    /** 같은 폴더에 새로 만든 임시 파일(이름이 겹치지 않게 배타적으로 생성)에 쓰고 원자적으로 바꿔 넣는다. */
    private fun replaceAtomically(file: Path, bytes: ByteArray) {
        val tmp = Files.createTempFile(file.parent, ".strip-", ".tmp")
        try {
            // createTempFile 은 0600 으로 만든다 → 원본 권한을 그대로 옮긴다(POSIX 가 아니면 건너뜀)
            try {
                Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS))
            } catch (_: UnsupportedOperationException) {
            }
            Files.write(tmp, bytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}

/**
 * 사용: <baseDir> [--apply --backup-dir=<폴더>]. baseDir 를 빼면 STORAGE_LOCAL_BASE_DIR, 그것도 없으면 /data/uploads.
 * 종료 코드: 0 성공, 1 처리하지 못한 파일이 있음, 2 인자·대상 폴더 오류.
 */
fun main(args: Array<String>) {
    ImageIO.scanForPlugins()
    val apply = "--apply" in args
    val backupDir = args.firstOrNull { it.startsWith("--backup-dir=") }?.substringAfter('=')?.takeIf { it.isNotBlank() }
    val unknown = args.filter { it.startsWith("--") && it != "--apply" && !it.startsWith("--backup-dir=") }
    if (unknown.isNotEmpty()) {
        System.err.println("알 수 없는 인자: $unknown")
        exitProcess(2)
    }
    val root = Paths.get(
        args.firstOrNull { !it.startsWith("--") } ?: System.getenv("STORAGE_LOCAL_BASE_DIR") ?: "/data/uploads"
    )
    val r = try {
        ExistingImageMetadataCleaner.run(root, apply, backupDir?.let { Paths.get(it) })
    } catch (e: IllegalArgumentException) {
        System.err.println(e.message)
        exitProcess(2)
    }
    val mode = if (apply) "바꿔 씀(백업: $backupDir)" else "dry-run(바꿀 대상만 셈, 파일은 그대로)"
    println("대상 폴더: $root — $mode")
    println("검사 ${r.scanned}개, ${if (apply) "바꿈" else "메타데이터 있음"} ${r.changed}개, 이미 깨끗함 ${r.unchanged}개, 실패 ${r.failed}개")
    println("크기: ${r.bytesBefore / 1024}KB → ${r.bytesAfter / 1024}KB")
    if (r.samplePaths.isNotEmpty()) {
        println("예시(최대 ${r.samplePaths.size}개):")
        r.samplePaths.forEach { println("  $it") }
    }
    if (r.failed > 0) exitProcess(1)
}
