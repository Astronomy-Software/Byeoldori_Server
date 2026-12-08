package com.project.byeoldori.community.common.service

import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.StorageOptions
import com.project.byeoldori.common.exception.ErrorCode
import com.project.byeoldori.common.exception.InvalidInputException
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
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.*

@Service
@ConditionalOnProperty(name = ["storage.type"], havingValue = "gcs")
class GcsStorageService(
    @Value("\${storage.gcs.bucket}") private val bucketName: String,
    @Value("\${storage.public-base-url}") private val publicBaseUrl: String,
    @Value("\${storage.allowed-content-types:image/jpeg,image/png,image/webp,image/gif}")
    private val allowedTypes: List<String>,
    @Value("\${storage.max-megapixels:50}") private val maxMegaPixels: Int
) : StorageService {

    private val logger = LoggerFactory.getLogger(this::class.java)
    private val storage = StorageOptions.getDefaultInstance().service

    override fun storeImageWithLocation(file: MultipartFile): StoredUpload {
        if (file.isEmpty) throw InvalidInputException("업로드할 파일이 비어있습니다.")

        val declared = (file.contentType ?: "").lowercase()
        if (declared.isNotBlank() && declared != "application/octet-stream" && declared !in allowedTypes) {
            throw InvalidInputException(ErrorCode.INVALID_FILE_TYPE.message + ": $declared")
        }

        val sniff = ImageMagicDetector.detect(file)
        if (sniff == null || sniff !in setOf("jpeg", "png", "webp", "gif")) {
            throw InvalidInputException("유효한 이미지 파일이 아닙니다.")
        }

        // 픽셀 폭탄 방어: 디코딩 전에 헤더의 크기만 읽어 검사한다
        val (width, height) = ImageHeaderReader.readSize(file)
            ?: throw InvalidInputException("이미지를 읽을 수 없습니다.")
        val mega = (width.toLong() * height.toLong()) / 1_000_000
        if (mega > maxMegaPixels) throw InvalidInputException(ErrorCode.FILE_TOO_LARGE.message)

        val datePath = LocalDate.now(ZoneId.of("Asia/Seoul")).toString().replace("-", "/")
        val uuid = UUID.randomUUID().toString()
        val filename = "$uuid.$sniff"
        val objectName = "images/$datePath/$filename"

        val blobInfo = BlobInfo.newBuilder(bucketName, objectName)
            .setContentType("image/$sniff")
            .build()

        // 원본은 공개 URL 로 서빙되므로 촬영 위치(GPS)·기기 정보 같은 메타데이터를 지운 바이트만 올린다(지울 수 없으면 400)
        // 촬영 위치는 같은 원본 바이트에서 지우기 전에 읽는다(업로드 기록에만 보관, 공개 파일에는 없음)
        val original = file.bytes
        val location = PhotoLocationReader.read(original, sniff)
        storage.create(blobInfo, ImageMetadataStripper.stripForUpload(original, sniff, width, height))

        // 썸네일 생성 (400x400, JPEG, EXIF 스트리핑 포함)
        // 원본 스트림에서 만들어야 EXIF Orientation 대로 회전된다(BufferedImage 로는 회전 정보가 사라짐)
        try {
            val thumbBytes = ByteArrayOutputStream().also { out ->
                file.inputStream.use { input ->
                    Thumbnails.of(input)
                        .size(400, 400)
                        .keepAspectRatio(true)
                        .outputFormat("jpeg")
                        .outputQuality(0.85)
                        .toOutputStream(out)
                }
            }.toByteArray()
            // 이름은 원본과 같은 uuid → deleteImageByUrl 로 함께 지운다
            val thumbName = "thumbnails/$datePath/$uuid.jpg"
            val thumbInfo = BlobInfo.newBuilder(bucketName, thumbName)
                .setContentType("image/jpeg")
                .build()
            storage.create(thumbInfo, thumbBytes)
            logger.debug("썸네일 생성 완료: {}", thumbName)
        } catch (e: Exception) {
            logger.warn("썸네일 생성 실패 (원본 업로드는 정상): {}", e.message)
        }

        return StoredUpload("${publicBaseUrl.trimEnd('/')}/$objectName", location)
    }

    override fun isOwnUrl(url: String): Boolean =
        StorageService.isUnderPrefix(url, "${publicBaseUrl.trimEnd('/')}/")

    override fun deleteImageByUrl(url: String) {
        val base = publicBaseUrl.trimEnd('/')
        // 접두어만 맞는 형제 주소(.../byeoldori-test-other/...)나 경로 조작 URL 은 우리 객체가 아니므로 건너뛴다
        if (!StorageService.isUnderPrefix(url, "$base/")) {
            logger.warn("외부 URL이거나 형식이 잘못되어 삭제를 건너뜁니다: {}", url)
            return
        }
        try {
            val objectName = url.substring(base.length).trimStart('/')
            val deleted = storage.delete(bucketName, objectName)
            if (deleted) logger.info("GCS 파일 삭제 성공: {}", objectName)
            else logger.warn("GCS 파일이 존재하지 않습니다: {}", objectName)
            StorageService.thumbnailPathOf(objectName.removePrefix("images/"))
                ?.let { storage.delete(bucketName, it) }
        } catch (e: Exception) {
            logger.error("GCS 파일 삭제 오류 (URL: {}): {}", url, e.message)
        }
    }

    override fun storeFileWithLocation(file: MultipartFile): StoredUpload {
        val ext = AttachmentPolicy.validateAndExt(file)

        val today = LocalDate.now()
        val datePath = "%d/%02d/%02d".format(today.year, today.monthValue, today.dayOfMonth)
        val filename = UUID.randomUUID().toString().replace("-", "") + "." + ext
        val objectName = "files/$datePath/$filename"

        val builder = BlobInfo.newBuilder(bucketName, objectName)
        file.contentType?.let { builder.setContentType(it) }
        val blobInfo = builder.build()

        // 이미지 첨부는 촬영 정보를 지운 바이트로 올린다(지울 수 없으면 400)
        val prepared = AttachmentPolicy.prepare(file)
        storage.create(blobInfo, prepared.bytes)

        return StoredUpload("${publicBaseUrl.trimEnd('/')}/$objectName", prepared.location)
    }

    override fun storeJson(file: MultipartFile): String {
        if (file.isEmpty) throw InvalidInputException("빈 파일입니다.")
        val ct = (file.contentType ?: "").lowercase()
        if (ct != "application/json") throw InvalidInputException("application/JSON만 업로드할 수 있습니다.")

        val today = LocalDate.now()
        val datePath = "%d/%02d/%02d".format(today.year, today.monthValue, today.dayOfMonth)
        val filename = UUID.randomUUID().toString().replace("-", "") + ".json"
        val objectName = "json/$datePath/$filename"

        val blobInfo = BlobInfo.newBuilder(bucketName, objectName)
            .setContentType("application/json")
            .build()

        file.inputStream.use { input ->
            storage.create(blobInfo, input.readBytes())
        }

        return "${publicBaseUrl.trimEnd('/')}/$objectName"
    }

}
