package com.mti.webrtc.sfu.media;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Pulls a network source (RTSP camera, RTMP(S), HTTP) with an external FFmpeg and exposes it as a local HLS
 * playlist that {@link dev.onvoid.webrtc.media.player.MediaFileSource} can open.
 *
 * <p>The FFmpeg bundled inside webrtc-java-media is trimmed down to what WebRTC itself needs. Two cases need an
 * outside process:
 * <ul>
 * <li>{@link Mode#REMUX} — the bundle has no protocol at all (RTMP); the codecs are copied as they are.</li>
 * <li>{@link Mode#TRANSCODE} — the bundle has no decoder for the source codec (MPEG-4 Part 2, MJPEG cameras) or
 * the feed is too lossy over UDP RTSP; the stream is re-encoded to H.264/AAC, which also lets the pull use
 * {@code -rtsp_transport tcp}.</li>
 * </ul>
 */
final class FfmpegHlsRelay implements AutoCloseable {

	private static final Logger LOG = LoggerFactory.getLogger(FfmpegHlsRelay.class);

	/** ffmpeg lines kept for the failure message. */
	private static final int TAIL_LINES = 12;

	/** Socket timeout for the RTSP demuxer, in microseconds. */
	private static final String SOCKET_TIMEOUT_US = "15000000";

	/** ffmpeg binary path -> RTSP timeout flag it understands ("" = none). Probed once, then reused. */
	private static final Map<String, String> RTSP_TIMEOUT_FLAGS = new ConcurrentHashMap<>();

	enum Mode {
		/** Copy the source codecs; only the container changes. */
		REMUX,
		/** Re-encode to H.264/AAC so the bundled decoder is out of the picture. */
		TRANSCODE
	}

	private final Process process;
	private final Path workDir;
	private final Path playlist;

	private FfmpegHlsRelay(Process process, Path workDir, Path playlist) {
		this.process = process;
		this.workDir = workDir;
		this.playlist = playlist;
	}

	Path playlist() {
		return playlist;
	}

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

	/**
	 * Reads {@code ffmpeg -h demuxer=rtsp} once per binary to learn which socket-timeout flag it accepts:
	 * 4.x uses {@code -stimeout}, 7.x renamed it to {@code -timeout}, and passing an unknown flag makes ffmpeg
	 * exit before it ever opens the stream.
	 */
	private static String rtspTimeoutOption(String ffmpegPath) {
		return RTSP_TIMEOUT_FLAGS.computeIfAbsent(ffmpegPath, path -> {
			try {
				Process p = new ProcessBuilder(path, "-hide_banner", "-h", "demuxer=rtsp")
						.redirectErrorStream(true)
						.start();
				StringBuilder help = new StringBuilder();
				try (BufferedReader r = new BufferedReader(
						new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
					String line;
					while ((line = r.readLine()) != null) {
						help.append(line).append('\n');
					}
				}
				if (!p.waitFor(5, TimeUnit.SECONDS)) {
					p.destroyForcibly();
				}
				if (help.indexOf("-stimeout") >= 0) {
					return "-stimeout";
				}
				if (help.indexOf("-timeout") >= 0) {
					return "-timeout";
				}
				LOG.info("ffmpeg {} exposes no RTSP socket timeout; relying on the relay watchdog", path);
			}
			catch (Exception e) {
				LOG.debug("rtsp option probe failed for {}: {}", path, e.toString());
			}
			return "";
		});
	}

	static FfmpegHlsRelay start(String ffmpegPath, String url, Duration readyTimeout, Mode mode, String rtspTransport)
			throws IOException, InterruptedException {
		Path workDir = Files.createTempDirectory("sfu-relay-");
		Path playlist = workDir.resolve("index.m3u8");

		List<String> cmd = command(ffmpegPath, url, playlist, mode, rtspTransport);
		LOG.info("FFmpeg relay start ({}): {}", mode, String.join(" ", cmd));
		ProcessBuilder pb = new ProcessBuilder(cmd);
		pb.redirectErrorStream(true);
		Process process = pb.start();
		Deque<String> tail = new ArrayDeque<>();
		Thread drain = new Thread(() -> drain(process, tail), "sfu-ffmpeg-relay");
		drain.setDaemon(true);
		drain.start();

		long deadline = System.nanoTime() + readyTimeout.toNanos();
		while (System.nanoTime() < deadline) {
			if (!process.isAlive()) {
				drain.join(500);  // let the drain thread collect ffmpeg's last words
				String detail = tailText(tail);
				deleteQuietly(workDir);
				throw new IOException("ffmpeg exited before the HLS playlist was ready for " + url
						+ (detail.isEmpty() ? "" : ": " + detail));
			}
			try {
				if (Files.isRegularFile(playlist) && Files.size(playlist) > 0) {
					LOG.info("FFmpeg relay ready ({}): {} -> {}", mode, url, playlist);
					return new FfmpegHlsRelay(process, workDir, playlist);
				}
			}
			catch (IOException e) {
				// playlist is being rotated right now; try again on the next tick
			}
			Thread.sleep(200);
		}
		process.destroyForcibly();
		drain.join(500);
		String detail = tailText(tail);
		deleteQuietly(workDir);
		throw new IOException("timed out waiting for HLS from ffmpeg for " + url
				+ (detail.isEmpty() ? "" : ": " + detail));
	}

	/** Keeps the last few ffmpeg lines so a failure explains itself instead of just saying "exited". */
	private static String tailText(Deque<String> tail) {
		List<String> lines;
		synchronized (tail) {
			lines = new ArrayList<>(tail);
		}
		return String.join(" | ", lines);
	}

	static List<String> command(String ffmpegPath, String url, Path playlist, Mode mode, String rtspTransport) {
		List<String> cmd = new ArrayList<>();
		cmd.add(ffmpegPath);
		cmd.add("-hide_banner");
		cmd.add("-loglevel");
		cmd.add("warning");
		if (url.toLowerCase(Locale.ROOT).startsWith("rtsp")) {
			String transport = rtspTransport == null ? "" : rtspTransport.trim().toLowerCase(Locale.ROOT);
			if ("tcp".equals(transport) || "udp".equals(transport)) {
				cmd.add("-rtsp_transport");
				cmd.add(transport);
			}
			// The socket-timeout flag is version specific and must be probed: ffmpeg 4.4 rejects the generic
			// "-rw_timeout" outright ("Option rw_timeout not found") and exits before touching the network.
			String timeoutOption = rtspTimeoutOption(ffmpegPath);
			if (!timeoutOption.isEmpty()) {
				cmd.add(timeoutOption);
				cmd.add(SOCKET_TIMEOUT_US);
			}
		}
		cmd.add("-i");
		cmd.add(url);
		if (mode == Mode.TRANSCODE) {
			cmd.add("-c:v");
			cmd.add("libx264");
			cmd.add("-preset");
			cmd.add("veryfast");
			cmd.add("-tune");
			cmd.add("zerolatency");
			cmd.add("-profile:v");
			cmd.add("baseline");
			cmd.add("-pix_fmt");
			cmd.add("yuv420p");
			cmd.add("-g");
			cmd.add("48");
			cmd.add("-keyint_min");
			cmd.add("48");
			cmd.add("-sc_threshold");
			cmd.add("0");
			cmd.add("-b:v");
			cmd.add("2500k");
			cmd.add("-maxrate");
			cmd.add("3000k");
			cmd.add("-bufsize");
			cmd.add("5000k");
			cmd.add("-c:a");
			cmd.add("aac");
			cmd.add("-ar");
			cmd.add("48000");
			cmd.add("-ac");
			cmd.add("1");
			cmd.add("-b:a");
			cmd.add("64k");
		}
		else {
			cmd.add("-c");
			cmd.add("copy");
		}
		cmd.add("-f");
		cmd.add("hls");
		cmd.add("-hls_time");
		cmd.add("1");
		cmd.add("-hls_list_size");
		cmd.add("6");
		cmd.add("-hls_flags");
		cmd.add("delete_segments+append_list+omit_endlist");
		cmd.add("-hls_allow_cache");
		cmd.add("0");
		cmd.add(playlist.toAbsolutePath().toString());
		return cmd;
	}

	private static void drain(Process process, Deque<String> tail) {
		try (BufferedReader r = new BufferedReader(
				new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = r.readLine()) != null) {
				synchronized (tail) {
					tail.addLast(line.trim());
					while (tail.size() > TAIL_LINES) {
						tail.removeFirst();
					}
				}
				LOG.debug("ffmpeg: {}", line);
			}
		}
		catch (IOException e) {
			// process ended
		}
	}

	@Override
	public void close() {
		try {
			if (process.isAlive()) {
				process.destroy();
				if (!process.waitFor(3, TimeUnit.SECONDS)) {
					process.destroyForcibly();
				}
			}
		}
		catch (Exception e) {
			LOG.debug("ffmpeg stop: {}", e.toString());
		}
		deleteQuietly(workDir);
	}

	private static void deleteQuietly(Path dir) {
		if (dir == null || !Files.exists(dir)) {
			return;
		}
		try (var walk = Files.walk(dir)) {
			walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
				try {
					Files.deleteIfExists(p);
				}
				catch (IOException e) {
					// best effort
				}
			});
		}
		catch (IOException e) {
			LOG.debug("cleanup {}: {}", dir, e.toString());
		}
	}
}
