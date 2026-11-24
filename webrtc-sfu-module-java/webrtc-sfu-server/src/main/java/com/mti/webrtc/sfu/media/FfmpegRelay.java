package com.mti.webrtc.sfu.media;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * An external FFmpeg process that re-publishes a network source (RTSP camera, RTMP(S), HTTP) as something the
 * bundled {@link dev.onvoid.webrtc.media.player.MediaFileSource} can open.
 *
 * <p>Two transports are available, selected with {@code sfu.ingest.relay-format}:
 * <ul>
 * <li>{@code ts} ({@link FfmpegTsRelay}) — MPEG-TS written into a FIFO and read incrementally. Has no EOF,
 * which suits a live camera, and only needs the mpegts demuxer the bundle always ships.</li>
 * <li>{@code hls} ({@link FfmpegHlsRelay}) — HLS playlist plus segments on disk. Requires an HLS demuxer in the
 * bundled FFmpeg, which the current webrtc-java-media build does not carry.</li>
 * </ul>
 */
interface FfmpegRelay extends AutoCloseable {

	/** Path {@link dev.onvoid.webrtc.media.player.MediaFileSource} must open (FIFO for TS, playlist for HLS). */
	Path source();

	/** Last ffmpeg lines, so a failed open can explain itself instead of only reporting a timeout. */
	String failureDetail();

	@Override
	void close();

	/** True when the configured binary runs at all. */
	static boolean isAvailable(String ffmpegPath) {
		if (ffmpegPath == null || ffmpegPath.isBlank()) {
			return false;
		}
		try {
			Process p = new ProcessBuilder(ffmpegPath, "-version")
					.redirectErrorStream(true)
					.start();
			boolean done = p.waitFor(5, TimeUnit.SECONDS);
			if (!done) {
				p.destroyForcibly();
				return false;
			}
			return p.exitValue() == 0;
		}
		catch (Exception e) {
			return false;
		}
	}
}
