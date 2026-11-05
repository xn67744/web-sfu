package com.mti.webrtc.sfu.rtc;

import dev.onvoid.webrtc.media.MediaType;

public enum MediaKind {
	AUDIO,
	VIDEO;

	public MediaType mediaType() {
		return this == AUDIO ? MediaType.AUDIO : MediaType.VIDEO;
	}

	public String id() {
		return this == AUDIO ? "audio" : "video";
	}

	public static MediaKind of(String kind) {
		return "audio".equalsIgnoreCase(kind) ? AUDIO : VIDEO;
	}
}
