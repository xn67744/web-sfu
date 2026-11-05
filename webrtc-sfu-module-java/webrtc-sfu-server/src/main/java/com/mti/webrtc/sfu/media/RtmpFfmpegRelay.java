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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Pulls an RTMP(S) URL with an external FFmpeg (which usually has librtmp) and remuxes to a local HLS playlist
 * that {@link dev.onvoid.webrtc.media.player.MediaFileSource} can open. Needed because the FFmpeg build bundled
 * inside webrtc-java-media often ships without the RTMP protocol ("Protocol not found").
 */
final class RtmpFfmpegRelay implements AutoCloseable {

	private static final Logger LOG = LoggerFactory.getLogger(RtmpFfmpegRelay.class);

	private final Process process;
	private final Path workDir;
	private final Path playlist;

	private RtmpFfmpegRelay(Process process, Path workDir, Path playlist) {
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

	static RtmpFfmpegRelay start(String ffmpegPath, String rtmpUrl, Duration readyTimeout) throws IOException,
			InterruptedException {
		Path workDir = Files.createTempDirectory("sfu-rtmp-");
		Path playlist = workDir.resolve("index.m3u8");
		List<String> cmd = new ArrayList<>();
		cmd.add(ffmpegPath);
		cmd.add("-hide_banner");
		cmd.add("-loglevel");
		cmd.add("warning");
		cmd.add("-rw_timeout");
		cmd.add("15000000");
		cmd.add("-i");
		cmd.add(rtmpUrl);
		cmd.add("-c");
		cmd.add("copy");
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

		ProcessBuilder pb = new ProcessBuilder(cmd);
		pb.redirectErrorStream(true);
		Process process = pb.start();
		Thread drain = new Thread(() -> drain(process), "sfu-ffmpeg-rtmp");
		drain.setDaemon(true);
		drain.start();

		long deadline = System.nanoTime() + readyTimeout.toNanos();
		while (System.nanoTime() < deadline) {
			if (!process.isAlive()) {
				deleteQuietly(workDir);
				throw new IOException("ffmpeg exited before HLS playlist was ready for " + rtmpUrl);
			}
			if (Files.isRegularFile(playlist) && Files.size(playlist) > 0) {
				LOG.info("RTMP relay ready: {} → {}", rtmpUrl, playlist);
				return new RtmpFfmpegRelay(process, workDir, playlist);
			}
			Thread.sleep(200);
		}
		process.destroyForcibly();
		deleteQuietly(workDir);
		throw new IOException("timed out waiting for HLS from ffmpeg for " + rtmpUrl);
	}

	private static void drain(Process process) {
		try (BufferedReader r = new BufferedReader(
				new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = r.readLine()) != null) {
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
