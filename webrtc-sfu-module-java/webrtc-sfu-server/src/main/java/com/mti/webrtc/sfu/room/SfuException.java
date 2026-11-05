package com.mti.webrtc.sfu.room;

/** Error reported back to a client, with a stable machine readable code. */
public class SfuException extends RuntimeException {

	private final String code;

	public SfuException(String code, String message) {
		super(message);
		this.code = code;
	}

	public String code() {
		return code;
	}

	public static SfuException badRequest(String message) {
		return new SfuException("BAD_REQUEST", message);
	}

	public static SfuException notFound(String message) {
		return new SfuException("NOT_FOUND", message);
	}

	public static SfuException forbidden(String message) {
		return new SfuException("FORBIDDEN", message);
	}

	public static SfuException conflict(String message) {
		return new SfuException("CONFLICT", message);
	}
}
