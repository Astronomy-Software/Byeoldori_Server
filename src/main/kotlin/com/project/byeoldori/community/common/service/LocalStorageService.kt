package com.project.byeoldori.community.common.service

import com.project.byeoldori.common.exception.*
import com.project.byeoldori.community.common.util.ImageHeaderReader
import com.project.byeoldori.community.common.util.ImageMetadataStripper
import com.project.byeoldori.community.common.util.ImageMagicDetector
import com.project.byeoldori.community.common.util.PhotoLocationReader
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import org.springframework.web.multipart.MultipartFile
import net.coobird.thumbnailator.Thumbnails
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.util.*

@Service
@ConditionalOnProperty(name = ["storage.type"], havingValue = "local", matchIfMissing = true)
class LocalStorageService(
    @Value("\${storage.local.base-dir}") private val baseDir: String,
    @Value("\${storage.public-base-url}") private val publicBaseUrl: String,
    @Value("\${storage.allowed-content-types:image/jpeg,image/png,image/webp,image/gif}")
    private val allowedTypes: List<String>,
    @Value("\${storage.max-megapixels:50}") private val maxMegaPixels: Int
) : StorageService {

    private val logger = LoggerFactory.getLogger(this::class.java)

    override fun storeImageWithLocation(file: MultipartFile): StoredUpload {
        if (file.isEmpty) throw InvalidInputException("업로드할 파일이 비어있습니다.")

        // 1) MIME 화이트리스트 우선 체크
        val declared = (file.contentType ?: "").lowercase()
        if (declared.isNotBlank() && declared != "application/octet-stream" && declared !in allowedTypes) {
            throw InvalidInputException(ErrorCode.INVALID_FILE_TYPE.message + ": $declared")
        }

        // 2) 매직넘버 스니핑(간단 검증)
        val sniff = ImageMagicDetector.detect(file)
        if (sniff == null || sniff !in setOf("jpeg", "png", "webp", "gif")) {
            throw InvalidInputException("유효한 이미지 파일이 아닙니다.")
        }

        // 3) 이미지 픽셀 폭탄 방어 — 디코딩하지 않고 헤더의 크기만 읽어 검사한다
        //    (ImageIO.read 로 전체를 디코딩한 뒤 검사하면 작은 PNG 하나로도 GB 단위 할당이 먼저 일어난다)
        val (width, height) = ImageHeaderReader.readSize(file)
            ?: throw InvalidInputException("이미지를 읽을 수 없습니다.")
        val mega = (width.toLong() * height.toLong()) / 1_000_000
        if (mega > maxMegaPixels) {
            throw InvalidInputException(ErrorCode.FILE_TOO_LARGE.message)
        }

        // 원본은 /files/** 로 누구나 받을 수 있으므로 촬영 위치(GPS)·기기 정보 같은 메타데이터를 지운 바이트만 저장한다.
        // 지울 수 없는 파일은 여기서 400 으로 거부된다(디스크에 아무것도 남기지 않음).
        // 촬영 위치는 같은 원본 바이트에서 지우기 전에 읽는다(업로드 기록에만 보관, 공개 파일에는 없음)
        val original = file.bytes
        val location = PhotoLocationReader.read(original, sniff)
        val cleaned = ImageMetadataStripper.stripForUpload(original, sniff, width, height)

        // 4) 저장 경로(날짜 폴더)
        val datePath = LocalDate.now(java.time.ZoneId.of("Asia/Seoul")).toString().replace("-", "/")
        val dir = Paths.get(baseDir, datePath)
        Files.createDirectories(dir)

        // 5) 안전한 파일명(UUID + sniff 확장자)
        val uuid = UUID.randomUUID().toString()
        val filename = "$uuid.$sniff"
        val target = dir.resolve(filename)

        Files.write(target, cleaned)

        // 7) 썸네일 생성 (400x400, JPEG, EXIF 스트리핑)
        //    이름은 원본과 같은 uuid → thumbnailUrlOf 로 찾고 deleteImageByUrl 로 함께 지운다
        //    BufferedImage(img)가 아니라 원본 스트림에서 만들어야 EXIF Orientation 대로 회전된다
        //    (폰 세로 사진이 썸네일에서만 90도 돌아가 보이는 문제 방지)
        try {
            val thumbDir = Paths.get(baseDir, "thumbnails", datePath)
            Files.createDirectories(thumbDir)
            val thumbTarget = thumbDir.resolve("$uuid.jpg")
            file.inputStream.use { input ->
                Thumbnails.of(input)
                    .size(400, 400)
                    .keepAspectRatio(true)
                    .outputFormat("jpeg")
                    .outputQuality(0.85)
                    .toFile(thumbTarget.toFile())
            }
        } catch (e: Exception) {
            logger.warn("썸네일 생성 실패 (원본 저장은 정상): {}", e.message)
        }

        // 6) 공개 URL 조합.
        // 리소스 핸들러가 /files/** → baseDir/ 로 서빙하므로 URL 에 반드시 "files" 세그먼트를 넣어야
        // 실제 접근이 된다. (deleteImageByUrl 도 .../files/date/... 형식을 기대함)
        return StoredUpload(listOf(publicBaseUrl.trimEnd('/'), "files", datePath, filename).joinToString("/"), location)
    }

    override fun deleteImageByUrl(url: String) {
        val baseUrl = publicBaseUrl.trimEnd('/')
        // 1. 우리 서버의 서빙 URL(publicBaseUrl + /files/) 로 시작하는지 확인
        if (!url.startsWith("$baseUrl/files/")) {
            logger.warn("외부 URL이거나 형식이 잘못되어 삭제를 건너뜁니다: {}", url)
            return
        }

        try {
            // 2. 서빙 URL 은 publicBaseUrl + "/files/" + <디스크 상대경로> 이므로 프리픽스를 뗀다.
            val relativePath = url.substring("$baseUrl/files/".length)

            // 3. 경로 조작(Path Traversal) 방어 — 정규화한 최종 경로가 baseDir 안에 있어야만 삭제.
            //    imageUrls 는 클라이언트가 넣는 값이라 "../" 로 baseDir 밖 임의 파일을 지정할 수 있다.
            val root = Paths.get(baseDir).toAbsolutePath().normalize()
            val filePath = root.resolve(relativePath).normalize()
            if (!filePath.startsWith(root)) {
                logger.warn("baseDir 밖을 가리키는 삭제 요청을 차단했습니다: {}", url)
                return
            }

            // 4. 삭제
            if (Files.exists(filePath)) {
                Files.delete(filePath)
                logger.info("파일 삭제 성공: {}", filePath)
            } else {
                logger.warn("삭제할 파일이 존재하지 않습니다: {}", filePath)
            }

            // 5. 원본에서 정해지는 썸네일도 함께 지운다(없으면 무시)
            StorageService.thumbnailPathOf(root.relativize(filePath).joinToString("/"))
                ?.let { Files.deleteIfExists(root.resolve(it)) }
        } catch (e: Exception) {
            logger.error("파일 삭제 중 오류 발생 (URL: {}): {}", url, e.message)
        }
    }

    override fun isOwnUrl(url: String): Boolean =
        StorageService.isUnderPrefix(url, "${publicBaseUrl.trimEnd('/')}/files/")

    override fun thumbnailUrlOf(url: String): String? {
        val prefix = "${publicBaseUrl.trimEnd('/')}/files/"
        if (!url.startsWith(prefix)) return null
        val thumbPath = StorageService.thumbnailPathOf(url.substring(prefix.length)) ?: return null
        return try {
            if (Files.exists(Paths.get(baseDir).resolve(thumbPath))) prefix + thumbPath else null
        } catch (e: Exception) {
            null
        }
    }

    override fun storeFileWithLocation(file: MultipartFile): StoredUpload {
        val ext = AttachmentPolicy.validateAndExt(file)
        // 이미지 첨부는 촬영 정보를 지운 바이트(지울 수 없으면 여기서 400, 디스크에 남기지 않음)
        val prepared = AttachmentPolicy.prepare(file)
        val bytes = prepared.bytes

        // 리소스 핸들러는 /files/** → baseDir/ 로 서빙한다. 그러므로 디스크는 baseDir/attach/date 에
        // 저장하고 URL 은 publicBaseUrl/files/attach/date 로 반환해야 실제 접근 경로가 일치한다.
        // (URL 의 "files"는 핸들러 프리픽스, "attach"는 baseDir 하위 실제 폴더)
        val today = LocalDate.now()
        val datePath = "%d/%02d/%02d".format(today.year, today.monthValue, today.dayOfMonth)
        val dir = Paths.get(baseDir, "attach", datePath)
        Files.createDirectories(dir)

        val filename = UUID.randomUUID().toString().replace("-", "") + "." + ext
        val target = dir.resolve(filename)
        Files.write(target, bytes)

        return StoredUpload(
            listOf(publicBaseUrl.trimEnd('/'), "files", "attach", datePath, filename).joinToString("/"),
            prepared.location,
        )
    }

    override fun storeJson(file: MultipartFile): String {
        if (file.isEmpty) throw InvalidInputException("빈 파일입니다.")
        val ct = (file.contentType ?: "").lowercase()
        if (ct != "application/json") {
            throw InvalidInputException("application/JSON만 업로드할 수 있습니다.")
        }

        val today = LocalDate.now()
        val dir = Paths.get(
            baseDir, "json",
            today.year.toString(),
            "%02d".format(today.monthValue),
            "%02d".format(today.dayOfMonth)
        )
        Files.createDirectories(dir)

        val filename = UUID.randomUUID().toString().replace("-", "") + ".json"
        val target = dir.resolve(filename)

        file.inputStream.use {
            Files.copy(it, target, StandardCopyOption.REPLACE_EXISTING)
        }

        // 공개 URL 생성
        val url = listOf(
            publicBaseUrl.trimEnd('/'),
            "json",
            today.year.toString(),
            "%02d".format(today.monthValue),
            "%02d".format(today.dayOfMonth),
            filename
        ).joinToString("/")

        return url
    }
}
