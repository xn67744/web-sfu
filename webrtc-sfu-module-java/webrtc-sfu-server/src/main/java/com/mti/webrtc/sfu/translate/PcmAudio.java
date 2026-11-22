package com.mti.webrtc.sfu.translate;

/**
 * Converts captured WebRTC PCM to 16 kHz mono s16le, and expands 16 kHz mono back to 48 kHz for
 * {@code CustomAudioSource} (10 ms = 160 samples in, 480 samples out).
 */
public final class PcmAudio {

	/** 16 kHz Nyquist is 8 kHz; stop just below it so nothing folds back into the speech band. */
	private static final double CUTOFF = 7200.0;

	private PcmAudio() {
	}

	/**
	 * Stateless convenience for one-shot blocks. Long streams should keep a {@link Downsampler}:
	 * the anti-alias filter needs to carry its state from block to block.
	 */
	public static byte[] toMono16k(byte[] data, int bitsPerSample, int sampleRate, int channels) {
		return new Downsampler().process(data, bitsPerSample, sampleRate, channels);
	}

	/**
	 * 48 kHz → 16 kHz with a 4th order Butterworth low-pass in front of the decimation.
	 *
	 * <p>The previous straight interpolation sampled the 8–24 kHz band into the 0–8 kHz band, so
	 * hiss, keyboard clicks and sibilance all came back as in-band noise and the ASR had to deal
	 * with it. That aliasing is why quiet rooms transcribed fine and noisy ones did not.
	 */
	public static final class Downsampler {

		private final Biquad low = new Biquad();
		private final Biquad high = new Biquad();
		private int rate;
		private int channels;

		public byte[] process(byte[] data, int bitsPerSample, int sampleRate, int channelCount) {
			if (data == null || data.length == 0 || bitsPerSample != 16 || sampleRate <= 0 || channelCount <= 0) {
				return new byte[0];
			}
			if (sampleRate != rate || channelCount != channels) {
				configure(sampleRate, channelCount);
			}
			int samples = data.length / (2 * channelCount);
			if (samples == 0) {
				return new byte[0];
			}
			// Filter in the source domain, then decimate.
			double[] filtered = new double[samples];
			for (int i = 0; i < samples; i++) {
				filtered[i] = low.apply(high.apply(mix(data, i, channelCount)));
			}
			int outSamples = Math.max(1, (int) Math.round(samples * (16000.0 / sampleRate)));
			byte[] out = new byte[outSamples * 2];
			double step = (double) sampleRate / 16000.0;
			for (int i = 0; i < outSamples; i++) {
				double src = i * step;
				int i0 = Math.min(samples - 1, (int) src);
				int i1 = Math.min(samples - 1, i0 + 1);
				double frac = src - i0;
				double value = filtered[i0] + (filtered[i1] - filtered[i0]) * frac;
				writeShort(out, i, (int) Math.round(value));
			}
			return out;
		}

		private void configure(int sampleRate, int channelCount) {
			this.rate = sampleRate;
			this.channels = channelCount;
			double cutoff = Math.min(CUTOFF, sampleRate * 0.45);
			// 4th order Butterworth = two biquads with these Q values.
			low.lowpass(sampleRate, cutoff, 0.54119610);
			high.lowpass(sampleRate, cutoff, 1.30656296);
		}
	}

	/** Transposed direct form II, so the state is two doubles and stays continuous across blocks. */
	private static final class Biquad {

		private double b0;
		private double b1;
		private double b2;
		private double a1;
		private double a2;
		private double z1;
		private double z2;

		void lowpass(double sampleRate, double cutoff, double q) {
			double w0 = 2 * Math.PI * cutoff / sampleRate;
			double cos = Math.cos(w0);
			double alpha = Math.sin(w0) / (2 * q);
			double a0 = 1 + alpha;
			b0 = (1 - cos) / 2 / a0;
			b1 = (1 - cos) / a0;
			b2 = b0;
			a1 = -2 * cos / a0;
			a2 = (1 - alpha) / a0;
			z1 = 0;
			z2 = 0;
		}

		double apply(double x) {
			double y = b0 * x + z1;
			z1 = b1 * x - a1 * y + z2;
			z2 = b2 * x - a2 * y;
			return y;
		}
	}

	/**
	 * 16 kHz → 48 kHz with linear interpolation. Holding each sample three times (the old
	 * behaviour) left mirror images at 16 kHz and 32 kHz, which is the dull, buzzy voice the
	 * listeners heard on the translated track.
	 */
	public static byte[] upsample16kTo48k(byte[] mono16k) {
		int samples = mono16k.length / 2;
		if (samples == 0) {
			return new byte[0];
		}
		byte[] out = new byte[samples * 3 * 2];
		for (int i = 0; i < samples; i++) {
			int s0 = sampleAt(mono16k, i);
			int s1 = i + 1 < samples ? sampleAt(mono16k, i + 1) : s0;
			writeShort(out, i * 3, s0);
			writeShort(out, i * 3 + 1, s0 + (int) Math.round((s1 - s0) / 3.0));
			writeShort(out, i * 3 + 2, s0 + (int) Math.round(2 * (s1 - s0) / 3.0));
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
			int s = sampleAt(mono16, i);
			acc += (long) s * s;
		}
		return (int) Math.sqrt(acc / n);
	}

	private static int sampleAt(byte[] data, int index) {
		int o = index * 2;
		return (short) ((data[o] & 0xff) | (data[o + 1] << 8));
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
