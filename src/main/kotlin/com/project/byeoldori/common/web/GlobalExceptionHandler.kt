package com.project.byeoldori.common.web

import com.project.byeoldori.common.exception.ByeoldoriException
import com.project.byeoldori.common.exception.ErrorCode
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.access.AccessDeniedException
import org.springframework.web.ErrorResponse
import org.springframework.web.HttpMediaTypeNotAcceptableException
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.MissingRequestValueException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.multipart.MultipartException
import org.springframework.web.multipart.support.MissingServletRequestPartException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.NoHandlerFoundException
import org.springframework.web.servlet.resource.NoResourceFoundException

@RestControllerAdvice
class GlobalExceptionHandler {

    private val log = LoggerFactory.getLogger(GlobalExceptionHandler::class.java)

    // 직접 정의한 ByeoldoriException을 처리
    @ExceptionHandler(ByeoldoriException::class)
    fun handleByeoldoriException(e: ByeoldoriException): ResponseEntity<ApiResponse<Unit>> {
        log.warn("Custom Exception: code={}, status={}, message={}", e.errorCode.name, e.errorCode.status, e.message)
        return ResponseEntity.status(e.errorCode.status)
            .body(ApiResponse.fail(message = e.message, code = e.errorCode.name))
    }

    @ExceptionHandler(ResponseStatusException::class)
    fun handleRSE(e: ResponseStatusException, req: HttpServletRequest): ResponseEntity<ApiResponse<Unit>> {
        val msg = e.reason ?: "요청 처리 중 오류가 발생했습니다."
        log.warn("RSE at {} -> {} : {}", req.requestURI, e.statusCode, msg)
        return ResponseEntity.status(e.statusCode).body(ApiResponse.fail(message = msg))
    }

    // 쿼리, 파라미터 예외 처리.
    // 원본 메시지("list.size: 100 이하여야 합니다")에는 메서드 이름과 보낸 값이 섞이므로 필드 이름과 고정 문구만 준다.
    @ExceptionHandler(jakarta.validation.ConstraintViolationException::class)
    fun handleConstraintViolation(e: jakarta.validation.ConstraintViolationException): ResponseEntity<ApiResponse<Unit>> {
        val field = e.constraintViolations.orEmpty().firstNotNullOfOrNull { v ->
            v.propertyPath?.lastOrNull()?.name?.takeIf { SAFE_FIELD_NAME.matches(it) }
        }
        log.warn("Constraint violation -> field={}, count={}", field, e.constraintViolations?.size ?: 0)
        val message = if (field != null) "'$field' 값이 올바르지 않습니다." else "요청 값이 올바르지 않습니다."
        return ResponseEntity.badRequest().body(ApiResponse.fail(message))
    }

    // 400 계열 에러(파라미터/헤더/multipart 파트 누락, 타임 불일치, JSON 파싱, 깨진 multipart)
    // MaxUploadSizeExceededException 은 MultipartException 하위지만 더 구체적인 아래 핸들러(413)가 우선한다.
    @ExceptionHandler(
        MissingServletRequestParameterException::class,
        MissingRequestHeaderException::class,
        MissingRequestValueException::class,
        MethodArgumentTypeMismatchException::class,
        HttpMessageNotReadableException::class,
        MissingServletRequestPartException::class,
        MultipartException::class
    )
    fun handleBadRequest(e: Exception, req: HttpServletRequest): ResponseEntity<ApiResponse<Unit>> {
        // 클라이언트에는 고정 메시지만 준다. 본문 파싱·값 변환·multipart 오류의 원본 메시지에는 사용자가 보낸 내용
        // (잘못된 토큰, 필드 이름, 값)이 섞이므로 로그에도 경로와 분류만 남긴다. 누락 계열은 서버가 정한 이름뿐이라 그대로 둔다.
        if (e is HttpMessageNotReadableException || e is MethodArgumentTypeMismatchException || e is MultipartException) {
            log.warn("BadRequest at {} -> {}", req.requestURI, e.javaClass.simpleName)
        } else {
            log.warn("BadRequest at {} -> {}", req.requestURI, e.message)
        }
        return ResponseEntity.badRequest().body(ApiResponse.fail(message = "요청 값이 올바르지 않습니다."))
    }

    // 토큰 재발급 예외 처리
    @ExceptionHandler(io.jsonwebtoken.JwtException::class)
    fun handleJwt(e: io.jsonwebtoken.JwtException): ResponseEntity<ApiResponse<Unit>> =
        ResponseEntity.status(ErrorCode.INVALID_TOKEN.status)
            .body(ApiResponse.fail(ErrorCode.INVALID_TOKEN.message, code = ErrorCode.INVALID_TOKEN.name))

    // 파일 크기 업로드 예외 처리
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException::class)
    fun handleMaxUpload(e: org.springframework.web.multipart.MaxUploadSizeExceededException)
            = ResponseEntity.status(ErrorCode.FILE_TOO_LARGE.status)
        .body(ApiResponse.fail<Unit>(ErrorCode.FILE_TOO_LARGE.message, code = ErrorCode.FILE_TOO_LARGE.name))


    // DTO의 @Valid 유효성 검증에 실패했을 때 발생하는 예외를 처리
    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun handleMethodArgumentNotValid(e: MethodArgumentNotValidException): ResponseEntity<ApiResponse<Unit>> {
        val message = e.bindingResult.fieldErrors.firstOrNull()?.defaultMessage ?: "입력값이 올바르지 않습니다."
        log.warn("Validation Exception: {}", message)
        return ResponseEntity.badRequest().body(ApiResponse.fail(message = message))
    }

    // 없는 경로·정적 파일(/files/** 포함) → 404.
    // 이 핸들러가 없으면 아래 Exception 캐치올이 잡아 500 으로 응답했다. 스캐너가 임의 경로를
    // 두드릴 때마다 error 로그와 Grafana 5xx 알림이 오탐으로 쌓이므로 debug 로만 남긴다.
    @ExceptionHandler(NoResourceFoundException::class, NoHandlerFoundException::class)
    fun handleNotFound(e: Exception, req: HttpServletRequest): ResponseEntity<ApiResponse<Unit>> {
        log.debug("Not found: {}", req.requestURI)
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(ApiResponse.fail(message = "요청한 리소스를 찾을 수 없습니다."))
    }

    // @PreAuthorize 거부(AuthorizationDeniedException ⊂ AccessDeniedException) → 403.
    // 메서드 보안 예외는 컨트롤러 호출 안에서 나서 SecurityConfig 의 accessDeniedHandler 보다
    // 이 advice 가 먼저 잡는다. 핸들러가 없으면 아래 캐치올이 500 으로 응답했다.
    @ExceptionHandler(AccessDeniedException::class)
    fun handleAccessDenied(e: AccessDeniedException, req: HttpServletRequest): ResponseEntity<ApiResponse<Unit>> {
        log.warn("Access denied at {} -> {}", req.requestURI, e.message)
        return ResponseEntity.status(ErrorCode.FORBIDDEN.status)
            .body(ApiResponse.fail(ErrorCode.FORBIDDEN.message, code = ErrorCode.FORBIDDEN.name))
    }

    // 지원하지 않는 HTTP 메서드(405)·Content-Type(415). 클라이언트 실수라 500 이 아니라 해당 상태로 응답한다.
    @ExceptionHandler(HttpRequestMethodNotSupportedException::class, HttpMediaTypeNotSupportedException::class)
    fun handleUnsupported(e: Exception, req: HttpServletRequest): ResponseEntity<ApiResponse<Unit>> {
        log.debug("Unsupported request at {} -> {}", req.requestURI, e.message)
        // 두 예외 모두 ErrorResponse 라 상태(405/415)와 Allow·Accept 헤더를 그대로 쓴다.
        val er = e as ErrorResponse
        return ResponseEntity.status(er.statusCode).headers(er.headers)
            .body(ApiResponse.fail(message = "지원하지 않는 요청 방식입니다."))
    }

    // 응답 형식 협상 실패(406). 클라이언트가 JSON 을 받지 않겠다고 했으므로 본문 없이 상태만 돌려준다.
    @ExceptionHandler(HttpMediaTypeNotAcceptableException::class)
    fun handleNotAcceptable(e: HttpMediaTypeNotAcceptableException, req: HttpServletRequest): ResponseEntity<Void> {
        log.debug("Not acceptable at {} -> {}", req.requestURI, e.message)
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE).build()
    }

    // UNIQUE·FK·컬럼 길이 등 DB 제약 위반 → 409. DTO 검증을 빠져나간 경우의 보조 수단이다.
    // 제약 이름·SQL 같은 내부 정보는 로그에만 남기고 클라이언트에는 고정 메시지를 준다.
    // MySQL 원문("Duplicate entry 'a@b.com' for key 'users.email'")에는 이메일·닉네임 같은 입력값이 들어 있으므로
    // 로그에는 SQLState·오류 코드·제약 이름과 값을 가린 메시지만 남긴다.
    @ExceptionHandler(DataIntegrityViolationException::class)
    fun handleDataIntegrity(e: DataIntegrityViolationException, req: HttpServletRequest): ResponseEntity<ApiResponse<Unit>> {
        val sql = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<java.sql.SQLException>().firstOrNull()
        val constraint = generateSequence<Throwable>(e) { it.cause }
            .filterIsInstance<org.hibernate.exception.ConstraintViolationException>().firstOrNull()?.constraintName
        log.warn(
            "Data integrity violation at {} -> sqlState={}, errorCode={}, constraint={}, detail={}",
            req.requestURI, sql?.sqlState, sql?.errorCode, constraint, maskSqlValues(e.mostSpecificCause.message)
        )
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(ApiResponse.fail(message = "요청을 처리할 수 없습니다. 입력값이 이미 사용 중이거나 허용 범위를 벗어났습니다."))
    }

    // 동시 요청끼리의 충돌(낙관적 잠금 version 불일치, 이미 지워진 행, 락 대기 시간 초과·데드락) → 409.
    // 서버 오류가 아니라 다시 시도하면 되는 상황이라 WARN 으로 남긴다(예외 메시지에는 엔티티 값이 섞일 수 있어 종류만 적는다).
    @ExceptionHandler(OptimisticLockingFailureException::class, PessimisticLockingFailureException::class)
    fun handleConcurrencyConflict(e: Exception, req: HttpServletRequest): ResponseEntity<ApiResponse<Unit>> {
        log.warn("Concurrent update conflict at {} -> {}", req.requestURI, e.javaClass.simpleName)
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(ApiResponse.fail(message = "다른 요청과 겹쳐 처리하지 못했습니다. 잠시 후 다시 시도해주세요."))
    }

    companion object {
        private val SAFE_FIELD_NAME = Regex("^[A-Za-z][A-Za-z0-9_]{0,63}$")

        // MySQL: Duplicate entry '<값>' for key '<키>' — 값 안에 따옴표가 있어도 마지막 " for key" 까지 가린다
        private val DUPLICATE_VALUE = Regex("(?s)Duplicate entry '.*' for key")
        // MySQL: Incorrect string value: '\xF0...' for column — 값 일부가 들어 있다
        private val INCORRECT_VALUE = Regex("(?i)(value: )'[^']*'")
        // H2 등: ... VALUES ( /* 1 */ 'a@b.com' ) — 제약 위반 행의 값
        private val VALUES_LIST = Regex("(?is)VALUES\\s*\\(.*\\)")

        /** DB 오류 메시지에서 사용자가 넣은 값을 가린다. 키·컬럼 이름 같은 스키마 정보는 남긴다. */
        internal fun maskSqlValues(message: String?): String? = message
            ?.replace(DUPLICATE_VALUE, "Duplicate entry '***' for key")
            ?.replace(INCORRECT_VALUE, "$1'***'")
            ?.replace(VALUES_LIST, "VALUES (***)")
            ?.take(300)
    }

    // 위에서 처리하지 못한 모든 예외를 처리하는 최후의 보루
    @ExceptionHandler(Exception::class)
    fun handleException(e: Exception, req: HttpServletRequest): ResponseEntity<ApiResponse<Unit>> {
        log.error("Unhandled Exception at ${req.requestURI}", e)
        return ResponseEntity.internalServerError()
            .body(ApiResponse.fail(message = "서버 내부 오류가 발생했습니다. 잠시 후 다시 시도해주세요."))
    }
}