package com.project.byeoldori.ai.controller

import com.fasterxml.jackson.databind.ObjectMapper
import com.project.byeoldori.ai.dto.StarmapChatRequest
import com.project.byeoldori.ai.dto.StarmapChatResponse
import com.project.byeoldori.ai.dto.StarmapStatusResponse
import com.project.byeoldori.ai.service.StarmapAiService
import com.project.byeoldori.common.exception.AiRequestTooLargeException
import com.project.byeoldori.common.exception.InvalidInputException
import com.project.byeoldori.common.web.ApiResponse
import com.project.byeoldori.user.entity.User
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.parameters.RequestBody
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/ai/starmap")
class StarmapAiController(
    private val service: StarmapAiService,
    private val objectMapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(StarmapAiController::class.java)

    @GetMapping("/status")
    @Operation(summary = "별지도 AI 도우미 상태", description = "기능이 켜져 있는지와 오늘 남은 질문 수(꺼져 있으면 null). Redis 장애면 503")
    fun status(@RequestAttribute("currentUser") user: User): ApiResponse<StarmapStatusResponse> =
        ApiResponse.ok(service.status(user.id))

    /**
     * 본문은 스프링 JSON 바인딩 대신 여기서 직접 읽는다. Content-Length 와 실제로 읽은 바이트(청크 전송 포함) 모두
     * [MAX_BODY_BYTES] 를 넘으면 JSON 으로 만들기 전에 413 으로 막는다. 파싱 오류는 내용 없이 분류만 로그에 남긴다.
     */
    @PostMapping("/chat")
    @Operation(
        summary = "별지도 AI 도우미에게 질문",
        description = "본문 {message, history:[{role:user|assistant, text}]}(16KB 이하). 짧은 한국어 답변과 웹 별지도 동작(steps), 남은 횟수를 돌려준다. " +
            "400 입력 오류, 413 본문 과다, 429 오늘 한도 초과, 503 기능 꺼짐·혼잡·일시 오류",
        requestBody = RequestBody(
            required = true,
            content = [Content(mediaType = "application/json", schema = Schema(implementation = StarmapChatRequest::class))]
        )
    )
    fun chat(
        request: HttpServletRequest,
        @RequestAttribute("currentUser") user: User
    ): ApiResponse<StarmapChatResponse> = ApiResponse.ok(service.chat(user.id, readBody(request)))

    private fun readBody(request: HttpServletRequest): StarmapChatRequest {
        if (request.contentLengthLong > MAX_BODY_BYTES) throw AiRequestTooLargeException()
        val bytes = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
        if (bytes.size > MAX_BODY_BYTES) throw AiRequestTooLargeException()
        if (bytes.isEmpty()) throw InvalidInputException("질문을 입력해주세요.")
        return try {
            objectMapper.readValue(bytes, StarmapChatRequest::class.java)
        } catch (e: Exception) {
            // 파서 메시지에는 사용자가 보낸 내용이 섞일 수 있어 남기지 않는다
            log.warn("starmap-ai chat body unreadable ({})", e.javaClass.simpleName)
            throw InvalidInputException("요청 값이 올바르지 않습니다.")
        }
    }

    companion object {
        const val MAX_BODY_BYTES = 16 * 1024
    }
}
