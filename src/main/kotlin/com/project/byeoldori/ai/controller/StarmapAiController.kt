package com.project.byeoldori.ai.controller

import com.project.byeoldori.ai.dto.StarmapChatRequest
import com.project.byeoldori.ai.dto.StarmapChatResponse
import com.project.byeoldori.ai.dto.StarmapStatusResponse
import com.project.byeoldori.ai.service.StarmapAiService
import com.project.byeoldori.common.web.ApiResponse
import com.project.byeoldori.user.entity.User
import io.swagger.v3.oas.annotations.Operation
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/ai/starmap")
class StarmapAiController(
    private val service: StarmapAiService
) {
    @GetMapping("/status")
    @Operation(summary = "별지도 AI 도우미 상태", description = "기능이 켜져 있는지와 오늘 남은 질문 수(꺼져 있거나 확인 못 하면 null)")
    fun status(@RequestAttribute("currentUser") user: User): ApiResponse<StarmapStatusResponse> =
        ApiResponse.ok(service.status(user.id))

    @PostMapping("/chat")
    @Operation(
        summary = "별지도 AI 도우미에게 질문",
        description = "짧은 한국어 답변과 웹 별지도가 실행할 동작(steps)을 돌려준다. 400 입력 오류, 429 오늘 한도 초과, 503 기능 꺼짐·일시 오류"
    )
    fun chat(
        @RequestBody req: StarmapChatRequest,
        @RequestAttribute("currentUser") user: User
    ): ApiResponse<StarmapChatResponse> = ApiResponse.ok(service.chat(user.id, req))
}
