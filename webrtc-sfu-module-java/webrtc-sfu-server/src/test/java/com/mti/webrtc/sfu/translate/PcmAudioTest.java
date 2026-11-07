package com.mti.webrtc.sfu.translate;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PcmAudioTest {

	@Test
	void downmixesStereoAndResamples48kTo16k() {
		int frames = 480;
		byte[] stereo = new byte[frames * 2 * 2];
		for (int i = 0; i < frames; i++) {
			short s = (short) (i * 10);
			stereo[i * 4] = (byte) s;
			stereo[i * 4 + 1] = (byte) (s >> 8);
			stereo[i * 4 + 2] = (byte) s;
			stereo[i * 4 + 3] = (byte) (s >> 8);
		}
		byte[] mono = PcmAudio.toMono16k(stereo, 16, 48000, 2);
		assertEquals(160 * 2, mono.length);
		assertTrue(PcmAudio.rms(mono) > 0);
	}

	@Test
	void upsampleTriplesTheSampleCount() {
		byte[] in = new byte[] { 1, 0, 2, 0 };
		byte[] out = PcmAudio.upsample16kTo48k(in);
		assertEquals(12, out.length);
		assertEquals(1, out[0]);
		assertEquals(1, out[4]);
		assertEquals(2, out[6]);
	}
}
