package com.mti.webrtc.sfu.rtc;

import dev.onvoid.webrtc.media.video.I420Buffer;
import dev.onvoid.webrtc.media.video.NativeI420Buffer;
import dev.onvoid.webrtc.media.video.VideoFrameBuffer;

public final class Frames {

	private Frames() {
	}

	/**
	 * Returns an I420 buffer owned by the caller, who must release it. {@code toI420()} on an I420 buffer returns the
	 * same object without a reference, and releasing that frees the decoder's frame while the encoders still use it.
	 * The pixels are copied so a slow consumer never holds frames of the decoder's buffer pool.
	 */
	public static I420Buffer ownedI420(VideoFrameBuffer buffer) {
		I420Buffer i420 = buffer.toI420();
		if (i420 != buffer) {
			return i420;
		}
		if (i420 instanceof NativeI420Buffer n) {
			return n.copy();
		}
		i420.retain();
		return i420;
	}
}
