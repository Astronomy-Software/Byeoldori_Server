package com.project.byeoldori.community.common.controller

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.project.byeoldori.community.common.service.StorageService
import com.project.byeoldori.community.common.service.StoredUpload
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.community.common.util.ExifTestImages
import com.project.byeoldori.community.common.util.PhotoLocationReader.PhotoLocation
import com.project.byeoldori.user.entity.User
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.mock.web.MockMultipartFile
import java.math.BigDecimal
import java.time.LocalDateTime

/**
 * 업로드할 때 원본 EXIF 의 촬영 위치를 읽어 업로드 기록에만 넘기고, 업로드 응답(공개 URL 등)에는 넣지 않는다.
 * 저장(메타데이터 제거)은 스토리지가 원본을 받아 지금처럼 한다. 좌표는 가짜 값이다.
 */
class FileControllerPhotoLocationTest {

    private val storage = mock(StorageService::class.java)
    private val uploadedFiles = mock(UploadedFileService::class.java)
    private val controller = FileController(storage, uploadedFiles)
    private val me = User(id = 1, email = "a@test.com", passwordHash = "x", name = "a", phone = "010")
    private val url = "http://localhost:8080/files/2026/12/08/x.jpg"
    private val expected = PhotoLocation(BigDecimal("37.566633"), BigDecimal("126.978000"), LocalDateTime.of(2026, 11, 30, 21, 15, 42))

    private fun keys(node: JsonNode, out: MutableSet<String> = mutableSetOf()): Set<String> {
        node.fieldNames().forEach { out += it }
        node.forEach { keys(it, out) }
        return out
    }

    @Test
    fun `이미지 업로드 - 위치를 기록에 넘기고 응답에는 위치 필드가 없다`() {
        val file = MockMultipartFile("file", "p.jpg", "image/jpeg", ExifTestImages.jpeg(ExifTestImages.gpsTiff()))
        `when`(storage.storeImageWithLocation(file)).thenReturn(StoredUpload(url, expected))

        val resp = controller.upload(file, me)

        verify(storage).storeImageWithLocation(file) // 스토리지가 원본 한 벌로 위치를 읽고 메타데이터를 지운다
        verify(uploadedFiles).record(url, 1L, file.size, expected)
        val json = keys(jacksonObjectMapper().findAndRegisterModules().valueToTree(resp))
        assertThat(json).containsExactlyInAnyOrder("success", "message", "data", "code", "url", "filename", "size", "contentType")
    }

    @Test
    fun `첨부 업로드 - 이미지면 위치를 넘기고, 문서면 null`() {
        val photo = MockMultipartFile("file", "p.png", "image/png", ExifTestImages.png(ExifTestImages.gpsTiff(little = true)))
        `when`(storage.storeFileWithLocation(photo)).thenReturn(StoredUpload(url, expected))
        controller.uploadFile(photo, me)
        verify(uploadedFiles).record(url, 1L, photo.size, expected)

        val doc = MockMultipartFile("file", "a.pdf", "application/pdf", "%PDF-1.4 hello".toByteArray())
        val docUrl = "http://localhost:8080/files/attach/2026/12/08/a.pdf"
        `when`(storage.storeFileWithLocation(doc)).thenReturn(StoredUpload(docUrl, null))
        controller.uploadFile(doc, me)
        verify(uploadedFiles).record(docUrl, 1L, doc.size, null)
    }

    @Test
    fun `위치가 없거나 EXIF 가 깨진 사진도 업로드는 그대로 되고 위치는 null`() {
        val plain = MockMultipartFile("file", "p.jpg", "image/jpeg", ExifTestImages.jpeg(ExifTestImages.tiff(false, gps = null)))
        `when`(storage.storeImageWithLocation(plain)).thenReturn(StoredUpload(url, null))
        controller.upload(plain, me)
        verify(uploadedFiles).record(url, 1L, plain.size, null)

        val broken = ExifTestImages.jpeg(ExifTestImages.gpsTiff()).also { it[40] = 0x7F; it[41] = 0x7F }
        val brokenFile = MockMultipartFile("file", "b.jpg", "image/jpeg", broken)
        val brokenUrl = "http://localhost:8080/files/2026/12/08/b.jpg"
        `when`(storage.storeImageWithLocation(brokenFile)).thenReturn(StoredUpload(brokenUrl, null))
        assertThat(controller.upload(brokenFile, me).data!!.url).isEqualTo(brokenUrl)
    }
}
