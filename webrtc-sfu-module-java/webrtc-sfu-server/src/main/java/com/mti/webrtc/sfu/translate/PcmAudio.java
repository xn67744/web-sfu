package com.mti.webrtc.sfu.translate;

/**
 * Converts captured WebRTC PCM to 16 kHz mono s16le, and expands 16 kHz mono back to 48 kHz for
 * {@code CustomAudioSource} (10 ms = 160 samples in, 480 samples out).
 */
public final class PcmAudio {

	private PcmAudio() {
	}

	public static byte[] toMono16k(byte[] data, int bitsPerSample, int sampleRate, int channels) {
		if (data == null || data.length == 0 || bitsPerSample != 16 || sampleRate <= 0 || channels <= 0) {
			return new byte[0];
		}
		int samples = data.length / (2 * channels);
		if (samples == 0) {
			return new byte[0];
		}
		int outSamples = Math.max(1, (int) Math.round(samples * (16000.0 / sampleRate)));
		byte[] out = new byte[outSamples * 2];
		double step = (double) sampleRate / 16000.0;
		for (int i = 0; i < outSamples; i++) {
			double src = i * step;
			int i0 = Math.min(samples - 1, (int) src);
			int i1 = Math.min(samples - 1, i0 + 1);
			double frac = src - i0;
			int s0 = mix(data, i0, channels);
			int s1 = mix(data, i1, channels);
			int mixed = (int) Math.round(s0 + (s1 - s0) * frac);
			writeShort(out, i, mixed);
		}
		return out;
	}

	/** Repeats each 16 kHz sample three times. Input length must be a multiple of 2. */
	public static byte[] upsample16kTo48k(byte[] mono16k) {
		int samples = mono16k.length / 2;
		byte[] out = new byte[samples * 3 * 2];
		for (int i = 0; i < samples; i++) {
			int lo = mono16k[i * 2] & 0xff;
			int hi = mono16k[i * 2 + 1];
			for (int k = 0; k < 3; k++) {
				int o = (i * 3 + k) * 2;
				out[o] = (byte) lo;
				out[o + 1] = (byte) hi;
			}
		}
		return out;
	}

	public static int rms(byte[] mono16) {
		int n = mono16.length / 2;
		if (n == 0) {
			return 0;
		}
		long acc = 0;
		for (int i = 0; i < n; i++) {
			int s = (short) ((mono16[i * 2] & 0xff) | (mono16[i * 2 + 1] << 8));
			acc += (long) s * s;
		}
		return (int) Math.sqrt(acc / n);
	}

	private static int mix(byte[] data, int index, int channels) {
		int sum = 0;
		int base = index * channels * 2;
		for (int c = 0; c < channels; c++) {
			int o = base + c * 2;
			if (o + 1 >= data.length) {
				break;
			}
			sum += (short) ((data[o] & 0xff) | (data[o + 1] << 8));
		}
		return sum / channels;
	}

	private static void writeShort(byte[] out, int index, int sample) {
		int s = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, sample));
		out[index * 2] = (byte) s;
		out[index * 2 + 1] = (byte) (s >> 8);
	}
}
