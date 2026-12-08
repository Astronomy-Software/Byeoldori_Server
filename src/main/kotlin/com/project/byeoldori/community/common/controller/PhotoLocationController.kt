package com.project.byeoldori.community.common.controller

import com.project.byeoldori.common.web.ApiResponse
import com.project.byeoldori.community.common.dto.PageResponse
import com.project.byeoldori.community.common.dto.PhotoLocationResponse
import com.project.byeoldori.community.common.service.UploadedFileService
import com.project.byeoldori.user.entity.User
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.*

/**
 * 내가 올린 사진의 촬영 위치(EXIF GPS) 조회. 로그인한 본인 것만 볼 수 있다.
 * /files 하위 GET 은 공개(permitAll)라서 거기에 두지 않고 인증이 필요한 /users/me 아래에 둔다.
 */
@RestController
@RequestMapping("/users/me/photo-locations")
@Tag(name = "File", description = "이미지·파일 업로드 API (로컬)")
class PhotoLocationController(
    private val uploadedFiles: UploadedFileService,
) {
    @GetMapping(params = ["url"])
    @Operation(summary = "내 사진 한 장의 촬영 위치", description = "내가 올린 파일이 아니면 404. 위치가 없던 사진은 좌표가 null.")
    fun one(
        @RequestParam url: String,
        @RequestAttribute("currentUser") user: User,
    ): ApiResponse<PhotoLocationResponse> = ApiResponse.ok(uploadedFiles.photoLocationOf(url, user.id))

    @GetMapping
    @Operation(summary = "촬영 위치가 있는 내 사진 목록", description = "최근 업로드 먼저. size 는 최대 50.")
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
        @RequestAttribute("currentUser") user: User,
    ): ApiResponse<PageResponse<PhotoLocationResponse>> =
        ApiResponse.ok(uploadedFiles.myPhotoLocations(user.id, page, size))
}
