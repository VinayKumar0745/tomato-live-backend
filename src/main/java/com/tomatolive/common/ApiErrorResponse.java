package com.tomatolive.common;

/**
 * Standard API error response matching the required contract:
 * {
 *   "success": false,
 *   "error": {
 *     "code": "ERROR_CODE",
 *     "message": "Human-readable message"
 *   }
 * }
 */
public record ApiErrorResponse(boolean success, ErrorDetail error) {

    public static ApiErrorResponse of(String code, String message) {
        return new ApiErrorResponse(false, new ErrorDetail(code, message));
    }

    public record ErrorDetail(String code, String message) {
    }
}
