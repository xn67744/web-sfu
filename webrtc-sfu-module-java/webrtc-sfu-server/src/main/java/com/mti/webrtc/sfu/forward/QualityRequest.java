package com.mti.webrtc.sfu.forward;

/**
 * Subscriber's wishes for one subscribed track. FORWARD/AUTO keep the publisher's encoded frames untouched; any
 * resolution, frame rate or bitrate cap below the publisher's requires the server to transcode.
 */
public record QualityRequest(Mode mode, Integer maxBitrateKbps, Double maxFramerate, Double scaleResolutionDownBy,
		Integer maxTemporalLayer) {

	public enum Mode {
		/** Forward untouched; transcode only on codec mismatch or sustained congestion (if enabled). */
		AUTO,
		/** Always forward untouched; never transcode for congestion. */
		FORWARD,
		/** Always transcode on the server with the given encoding limits. */
		TRANSCODE
	}

	public static final QualityRequest DEFAULT = new QualityRequest(Mode.AUTO, null, null, null, null);

	public boolean needsTranscode() {
		return mode == Mode.TRANSCODE || maxBitrateKbps != null || maxFramerate != null
				|| (scaleResolutionDownBy != null && scaleResolutionDownBy > 1.0);
	}
}
