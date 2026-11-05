package com.mti.webrtc.sfu.media;

import com.mti.webrtc.sfu.forward.TrackForwarder;
import dev.onvoid.webrtc.media.video.I420Buffer;

/**
 * Extension point for server-side video analysis (motion, face/object detection, OCR, quality checks ...).
 * Register an implementation as a Spring bean; it is attached to every published video track it accepts and
 * receives decoded frames at no more than {@link #maxFps()}. Frames are processed on a worker thread, one at a
 * time per track and processor; frames arriving while the previous one is still processed are skipped.
 */
public interface VideoFrameProcessor {

	boolean accepts(TrackForwarder track);

	default double maxFps() {
		return 1;
	}

	/** The buffer is released after the call returns; copy what must be kept. */
	void process(TrackForwarder track, I420Buffer frame);

	default void onTrackEnded(TrackForwarder track) {
	}
}
