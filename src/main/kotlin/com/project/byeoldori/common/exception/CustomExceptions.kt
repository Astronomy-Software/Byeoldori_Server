package com.project.byeoldori.common.exception

class InvalidInputException(message: String = ErrorCode.INVALID_INPUT_VALUE.message) : ByeoldoriException(ErrorCode.INVALID_INPUT_VALUE, message)
class UnauthorizedException(message: String = ErrorCode.UNAUTHORIZED.message) : ByeoldoriException(ErrorCode.UNAUTHORIZED, message)
class ForbiddenException(message: String = ErrorCode.FORBIDDEN.message) : ByeoldoriException(ErrorCode.FORBIDDEN, message)
class NotFoundException(errorCode: ErrorCode, message: String = errorCode.message) : ByeoldoriException(errorCode, message)
class ConflictException(errorCode: ErrorCode, message: String = errorCode.message) : ByeoldoriException(errorCode, message)
class UploadQuotaExceededException(message: String = ErrorCode.UPLOAD_QUOTA_EXCEEDED.message) : ByeoldoriException(ErrorCode.UPLOAD_QUOTA_EXCEEDED, message)
class InternalServerException(message: String = ErrorCode.INTERNAL_SERVER_ERROR.message) : ByeoldoriException(ErrorCode.INTERNAL_SERVER_ERROR, message)
class AiQuotaExceededException(message: String = ErrorCode.AI_QUOTA_EXCEEDED.message) : ByeoldoriException(ErrorCode.AI_QUOTA_EXCEEDED, message)
class AiRequestTooLargeException(message: String = ErrorCode.AI_REQUEST_TOO_LARGE.message) : ByeoldoriException(ErrorCode.AI_REQUEST_TOO_LARGE, message)
class AiUnavailableException(message: String = ErrorCode.AI_UNAVAILABLE.message) : ByeoldoriException(ErrorCode.AI_UNAVAILABLE, message)
class ExternalServiceException(message: String = ErrorCode.EXTERNAL_SERVICE_UNAVAILABLE.message) : ByeoldoriException(ErrorCode.EXTERNAL_SERVICE_UNAVAILABLE, message)