package com.mti.webrtc.sfu.media;

import java.io.IOException;

/**
 * The relay transport cannot run on this host for a local reason: no {@code mkfifo}, no mpegts demuxer in the
 * bundled libavformat, and so on. Unlike a network failure the camera has not been opened yet, so the caller may
 * switch to the other relay format without spending a second camera session.
 */
class RelayUnavailableException extends IOException {

	RelayUnavailableException(String message) {
		super(message);
	}

	RelayUnavailableException(String message, Throwable cause) {
		super(message, cause);
	}
}
