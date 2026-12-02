package com.project.byeoldori.user.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

data class ChangePasswordRequest(
    @field:NotBlank
    @com.fasterxml.jackson.annotation.JsonAlias("temporaryPassword")
    val currentPassword: String,

    // 새 비밀번호 정책은 가입·재설정과 같은 PasswordValidator 로 서비스에서 검사한다(여기서 따로 정하면 규칙이 갈라진다)
    @field:NotBlank
    @field:Size(max = 64)
    val newPassword: String,

    // 새 비밀번호 재입력(확인)
    @field:NotBlank
    @field:Size(min = 8, max = 64)
    val confirmNewPassword: String
)