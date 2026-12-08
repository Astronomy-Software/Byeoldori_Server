package com.project.byeoldori.community.common.service

import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.community.common.util.ImageHeaderReader
import com.project.byeoldori.community.common.util.ImageMagicDetector
import com.project.byeoldori.community.common.util.ImageMetadataStripper
import com.project.byeoldori.community.common.util.PhotoLocationReader
import com.project.byeoldori.community.common.util.PhotoLocationReader.PhotoLocation
import org.springframework.web.multipart.MultipartFile

/**
 * 게시글 첨부용 일반 파일 업로드 정책.
 *
 * 이미지 업로드(storeImage)는 픽셀 폭탄까지 방어하는 별도 경로이고, 여기는 문서·압축 등
 * "그대로 보관해 다운로드시키는" 첨부를 다룬다. 임의 실행 파일 업로드를 막기 위해
 * 확장자 화이트리스트 + 크기 상한을 강제한다. Content-Type 은 조작이 쉬우므로 확장자를 신뢰선으로 둔다.
 */
object AttachmentPolicy {
    const val MAX_BYTES: Long = 20L * 1024 * 1024 // 20MB

    // 실행/스크립트 계열은 제외. 필요 시 확장.
    // svg 는 <script> 를 담을 수 있어 브라우저에서 열리면 저장형 XSS 가 된다 → 받지 않는다.
    val ALLOWED_EXT: Set<String> = setOf(
        // 이미지
        "jpg", "jpeg", "png", "gif", "webp",
        // 문서
        "pdf", "txt", "csv", "md",
        "doc", "docx", "ppt", "pptx", "xls", "xlsx", "hwp", "hwpx",
        // 압축
        "zip",
    )

    /** 검증 후 저장에 쓸 안전한 확장자(소문자)를 반환한다. */
    fun validateAndExt(file: MultipartFile): String {
        if (file.isEmpty) throw InvalidInputException("업로드할 파일이 비어있습니다.")
        if (file.size > MAX_BYTES) {
            throw InvalidInputException("파일이 너무 큽니다. (최대 20MB)")
        }
        val name = file.originalFilename ?: ""
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isBlank() || ext !in ALLOWED_EXT) {
            throw InvalidInputException("지원하지 않는 파일 형식입니다: ${if (ext.isBlank()) "(확장자 없음)" else ext}")
        }
        return ext
    }

    /**
     * 저장할 바이트. 내용이 이미지(JPEG·PNG·WebP·GIF)면 확장자와 상관없이 이미지 업로드와 같이 촬영 정보(GPS 등)를 지운다.
     * 첨부도 공개 URL 로 열리므로 사진을 첨부로 올려도 위치가 남지 않게 한다. 지울 수 없는 이미지는 400 으로 거부한다.
     */
    fun bytesToStore(file: MultipartFile): ByteArray = prepare(file).bytes

    /** 저장할 바이트와, 사진이면 지우기 전 원본에서 읽은 촬영 위치(같은 원본 바이트 한 벌로 둘 다 한다). */
    class Prepared(val bytes: ByteArray, val location: PhotoLocation?)

    fun prepare(file: MultipartFile): Prepared {
        val bytes = file.bytes
        val format = ImageMagicDetector.detect(file) ?: return Prepared(bytes, null)
        val location = PhotoLocationReader.read(bytes, format)
        // 헤더 크기는 회전 JPEG 재인코딩 여부 판단에만 쓴다(못 읽으면 0 → 재인코딩하지 않고 Orientation 태그 방식)
        val (w, h) = ImageHeaderReader.readSize(file) ?: (0 to 0)
        return Prepared(ImageMetadataStripper.stripForUpload(bytes, format, w, h), location)
    }
}
