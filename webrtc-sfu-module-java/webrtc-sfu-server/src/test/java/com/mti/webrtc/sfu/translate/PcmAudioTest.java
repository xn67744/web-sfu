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
	void rejectsContentAboveTheNewNyquist() {
		// A 20 kHz tone folds down to 4 kHz when the decimation has no low-pass in front of it,
		// which is exactly how hiss and sibilance ended up inside the ASR band.
		int frames = 4800;
		byte[] in = new byte[frames * 2];
		for (int i = 0; i < frames; i++) {
			short s = (short) (Math.sin(2 * Math.PI * 20000 * i / 48000.0) * 12000);
			in[i * 2] = (byte) s;
			in[i * 2 + 1] = (byte) (s >> 8);
		}
		byte[] out = PcmAudio.toMono16k(in, 16, 48000, 1);
		assertEquals(1600 * 2, out.length);
		assertTrue(PcmAudio.rms(out) < 1200, "20 kHz must not alias into the speech band");
	}

	@Test
	void keepsTheFilterStateAcrossBlocks() {
		PcmAudio.Downsampler downsampler = new PcmAudio.Downsampler();
		int frames = 480;
		byte[] block = new byte[frames * 2];
		for (int i = 0; i < frames; i++) {
			short s = (short) (Math.sin(2 * Math.PI * 300 * i / 48000.0) * 8000);
			block[i * 2] = (byte) s;
			block[i * 2 + 1] = (byte) (s >> 8);
		}
		byte[] first = downsampler.process(block, 16, 48000, 1);
		byte[] second = downsampler.process(block, 16, 48000, 1);
		assertEquals(320, first.length);
		assertEquals(320, second.length);
		// The second block has no start-up transient left: it sees the same steady level.
		assertTrue(PcmAudio.rms(second) > 1000);
	}

	@Test
	void upsampleInterpolatesBetweenSamples() {
		byte[] in = new byte[] { 1, 0, 2, 0 };
		byte[] out = PcmAudio.upsample16kTo48k(in);
		assertEquals(12, out.length);
		assertEquals(1, out[0]);
		assertEquals(1, out[2]);
		assertEquals(2, out[4]);
		assertEquals(2, out[6]);
	}
}
