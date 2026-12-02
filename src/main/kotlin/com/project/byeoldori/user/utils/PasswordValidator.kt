package com.project.byeoldori.user.utils

// 가입·재설정·비밀번호 변경이 모두 이 규칙 하나를 쓴다.
// 특수문자는 예전 두 규칙(가입·재설정 !@#$%^&*()_=+-, 변경 @$!%*#?&)을 합친 집합이라 예전에 통과하던 값은 계속 통과한다.
object PasswordValidator {
    private val regex = Regex("^(?=.*[a-zA-Z])(?=.*\\d)(?=.*[!@#\$%^&*()_=+?-]).{8,64}\$")
    fun isValid(password: String) = regex.matches(password)
}