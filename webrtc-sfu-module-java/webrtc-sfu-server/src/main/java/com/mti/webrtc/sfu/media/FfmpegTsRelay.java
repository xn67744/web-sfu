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
import java.util.concurrent.TimeUnit;

/**
 * Pulls a network source with an external FFmpeg and exposes it as a local MPEG-TS stream that
 * {@link dev.onvoid.webrtc.media.player.MediaFileSource} can open.
 *
 * <p>Selected with {@code sfu.ingest.relay-format=ts} (the default). The relay writes MPEG-TS into a FIFO
 * instead of an HLS playlist: the bundled libavformat only carries {@code data/https/mpegts/pipe/rtsp} protocols
 * and has no HLS demuxer, so a generated {@code index.m3u8} can never be opened by MediaFileSource ("Invalid data
 * found when processing input"). A FIFO also has no EOF, which is what a live camera needs; MPEG-TS over a pipe is
 * read incrementally as ffmpeg flushes packets.
 */
final class FfmpegTsRelay implements FfmpegRelay {

	private static final Logger LOG = LoggerFactory.getLogger(FfmpegTsRelay.class);

	/** ffmpeg lines kept for the failure message. */
	private static final int TAIL_LINES = 12;

	/**
	 * How long to watch ffmpeg before handing the FIFO to MediaFileSource. A FIFO has no size to poll, and the
	 * reader simply blocks until the first packet arrives, so this only catches invocations that die instantly
	 * (bad flag, unreachable host) and turns them into a readable error instead of a silent open timeout.
	 */
	private static final Duration PROBE_WINDOW = Duration.ofMillis(2500);

	private final Process process;
	private final Path workDir;
	private final Path stream;
	private final Deque<String> tail;

	private FfmpegTsRelay(Process process, Path workDir, Path stream, Deque<String> tail) {
		this.process = process;
		this.workDir = workDir;
		this.stream = stream;
		this.tail = tail;
	}

	@Override
	public Path source() {
		return stream;
	}

	@Override
	public String failureDetail() {
		return tailText(tail);
	}

	static FfmpegTsRelay start(String ffmpegPath, String url, Duration readyTimeout, RelayMode mode,
			String rtspTransport) throws IOException, InterruptedException {
		Path workDir = Files.createTempDirectory("sfu-relay-");
		Path fifo = workDir.resolve("live.ts");
		createFifo(fifo);

		List<String> cmd = command(ffmpegPath, url, fifo, mode, rtspTransport);
		LOG.info("FFmpeg relay start ({}, ts): {}", mode, String.join(" ", cmd));
		ProcessBuilder pb = new ProcessBuilder(cmd);
		pb.redirectErrorStream(true);
		Process process = pb.start();
		Deque<String> tail = new ArrayDeque<>();
		Thread drain = new Thread(() -> drain(process, tail), "sfu-ffmpeg-relay");
		drain.setDaemon(true);
		drain.start();

		Duration probe = readyTimeout.compareTo(PROBE_WINDOW) < 0 ? readyTimeout : PROBE_WINDOW;
		long deadline = System.nanoTime() + probe.toNanos();
		while (System.nanoTime() < deadline) {
			if (!process.isAlive()) {
				drain.join(500);  // let the drain thread collect ffmpeg's last words
				String detail = tailText(tail);
				deleteQuietly(workDir);
				throw new IOException("ffmpeg exited before the relay stream was ready for " + url
						+ (detail.isEmpty() ? "" : ": " + detail));
			}
			Thread.sleep(150);
		}
		LOG.info("FFmpeg relay started ({}, ts): {} -> {}", mode, url, fifo);
		return new FfmpegTsRelay(process, workDir, fifo, tail);
	}

	/**
	 * Creates the FIFO ffmpeg writes into. MediaFileSource opens the read end and blocks until the first packet,
	 * so the two sides rendezvous on the pipe; no file ever needs to exist on disk.
	 */
	private static void createFifo(Path fifo) throws IOException, InterruptedException {
		Process p;
		try {
			p = new ProcessBuilder("mkfifo", "-m", "600", fifo.toAbsolutePath().toString())
					.redirectErrorStream(true)
					.start();
		}
		catch (IOException e) {
			// Windows / distroless: there is no mkfifo, so this format cannot work on this host at all.
			throw new RelayUnavailableException("mkfifo is not available: " + e.getMessage(), e);
		}
		String output;
		try (var in = p.getInputStream()) {
			output = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
		}
		if (!p.waitFor(5, TimeUnit.SECONDS)) {
			p.destroyForcibly();
			throw new RelayUnavailableException("mkfifo timed out for " + fifo);
		}
		if (p.exitValue() != 0) {
			throw new RelayUnavailableException("mkfifo failed for " + fifo
					+ (output.isEmpty() ? "" : ": " + output));
		}
	}

	/** Keeps the last few ffmpeg lines so a failure explains itself instead of just saying "exited". */
	private static String tailText(Deque<String> tail) {
		List<String> lines;
		synchronized (tail) {
			lines = new ArrayList<>(tail);
		}
		return String.join(" | ", lines);
	}

	static List<String> command(String ffmpegPath, String url, Path stream, RelayMode mode, String rtspTransport) {
		List<String> cmd = FfmpegHlsRelay.commonOptions(ffmpegPath, url, mode, rtspTransport);
		// The FIFO already exists on disk; without -y ffmpeg refuses to open it and exits immediately.
		cmd.add(1, "-y");
		cmd.add("-f");
		cmd.add("mpegts");
		// One packet per write keeps the reader in step with the camera instead of buffering a GOP.
		cmd.add("-flush_packets");
		cmd.add("1");
		cmd.add(stream.toAbsolutePath().toString());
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
