package com.mti.webrtc.sfu.api;

import com.mti.webrtc.sfu.room.SfuException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;
import java.util.concurrent.CompletionException;

@RestControllerAdvice
public class ApiExceptionHandler {

	private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

	@ExceptionHandler(SfuException.class)
	public ResponseEntity<Map<String, String>> sfu(SfuException e) {
		return body(status(e.code()), e.code(), e.getMessage());
	}

	@ExceptionHandler(CompletionException.class)
	public ResponseEntity<Map<String, String>> completion(CompletionException e) {
		if (e.getCause() instanceof SfuException s) {
			return sfu(s);
		}
		LOG.warn("Request failed", e.getCause());
		return body(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL", String.valueOf(e.getCause()));
	}

	private static HttpStatus status(String code) {
		return switch (code) {
			case "BAD_REQUEST" -> HttpStatus.BAD_REQUEST;
			case "NOT_FOUND" -> HttpStatus.NOT_FOUND;
			case "FORBIDDEN" -> HttpStatus.FORBIDDEN;
			case "CONFLICT" -> HttpStatus.CONFLICT;
			case "LIMIT" -> HttpStatus.TOO_MANY_REQUESTS;
			case "TIMEOUT" -> HttpStatus.GATEWAY_TIMEOUT;
			default -> HttpStatus.INTERNAL_SERVER_ERROR;
		};
	}

	/** Always JSON, even when the endpoint produces SDP or JPEG. */
	private static ResponseEntity<Map<String, String>> body(HttpStatus status, String code, String message) {
		return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
				.body(Map.of("code", code, "message", message == null ? code : message));
	}
}
