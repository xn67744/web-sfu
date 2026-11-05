package com.mti.webrtc.sfu.media;

import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.rtc.SerialExecutor;
import com.mti.webrtc.sfu.room.*;
import dev.onvoid.webrtc.media.recorder.MediaRecorder;
import dev.onvoid.webrtc.media.recorder.MediaRecorderListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Records publishers into files with the native {@link MediaRecorder}: the encoded frames are muxed as received,
 * nothing is re-encoded. One file holds all tracks of one peer. A recorder takes its tracks before it starts, so
 * when a recorded peer adds or removes a track the current file is closed and a new segment begins.
 */
@Service
public class RecordingService implements RoomEventListener {

	private static final Logger LOG = LoggerFactory.getLogger(RecordingService.class);
	private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

	private final RoomManager manager;
	private final SfuProperties props;
	private final SerialExecutor executor;
	private final Path baseDir;
	/** Peers that are recorded (explicitly or through room recording), by peer id. */
	private final Map<String, Target> targets = new ConcurrentHashMap<>();
	private final Set<String> recordedRooms = ConcurrentHashMap.newKeySet();

	public RecordingService(RoomManager manager, SfuProperties props) {
		this.manager = manager;
		this.props = props;
		this.executor = manager.engine().newSerialExecutor("recording");
		this.baseDir = Paths.get(props.getRecording().getDir()).toAbsolutePath().normalize();
		manager.addListener(this);
	}

	private static final class Target {
		final String roomId;
		final String peerId;
		final boolean viaRoom;
		Segment segment;
		ScheduledFuture<?> restart;
		final List<String> files = new ArrayList<>();

		Target(String roomId, String peerId, boolean viaRoom) {
			this.roomId = roomId;
			this.peerId = peerId;
			this.viaRoom = viaRoom;
		}
	}

	private record Segment(MediaRecorder recorder, Path file, List<TrackForwarder> tracks, long startedAt) {
	}

	public CompletableFuture<Map<String, Object>> startPeer(Peer peer) {
		return CompletableFuture.supplyAsync(() -> {
			Target t = targets.computeIfAbsent(peer.id(), id -> new Target(peer.room().id(), id, false));
			synchronized (t) {
				startSegment(t);
				return describe(t);
			}
		}, executor);
	}

	public CompletableFuture<Map<String, Object>> stopPeer(String peerId) {
		return CompletableFuture.supplyAsync(() -> {
			Target t = targets.remove(peerId);
			if (t == null) {
				throw SfuException.notFound("not recording: " + peerId);
			}
			synchronized (t) {
				cancelRestart(t);
				stopSegment(t);
				return describe(t);
			}
		}, executor);
	}

	public CompletableFuture<Map<String, Object>> startRoom(Room room) {
		return CompletableFuture.supplyAsync(() -> {
			recordedRooms.add(room.id());
			room.broadcast("recordingStarted", Map.of("scope", "room", "roomId", room.id()), null);
			for (Peer p : room.peers()) {
				if (!p.publishedTracks().isEmpty()) {
					Target t = targets.computeIfAbsent(p.id(), id -> new Target(room.id(), id, true));
					synchronized (t) {
						if (t.segment == null) {
							startSegment(t);
						}
					}
				}
			}
			return roomStatus(room.id());
		}, executor);
	}

	public CompletableFuture<Map<String, Object>> stopRoom(String roomId) {
		return CompletableFuture.supplyAsync(() -> {
			recordedRooms.remove(roomId);
			for (Target t : new ArrayList<>(targets.values())) {
				if (t.roomId.equals(roomId)) {
					targets.remove(t.peerId);
					synchronized (t) {
						cancelRestart(t);
						stopSegment(t);
					}
				}
			}
			Room room = manager.room(roomId);
			if (room != null) {
				room.broadcast("recordingStopped", Map.of("scope", "room", "roomId", roomId), null);
			}
			return roomStatus(roomId);
		}, executor);
	}

	public boolean isRecording(String peerId) {
		return targets.containsKey(peerId);
	}

	public boolean isRoomRecording(String roomId) {
		return recordedRooms.contains(roomId);
	}

	private void startSegment(Target t) {
		stopSegment(t);
		Room room = manager.room(t.roomId);
		if (room == null) {
			throw SfuException.notFound("room not found: " + t.roomId);
		}
		List<TrackForwarder> tracks = new ArrayList<>();
		for (TrackForwarder f : room.tracks()) {
			if (f.peerId().equals(t.peerId) && !f.isClosed()) {
				tracks.add(f);
			}
		}
		if (tracks.isEmpty()) {
			if (t.viaRoom) {
				return;
			}
			throw SfuException.badRequest("peer " + t.peerId + " publishes nothing");
		}
		Path file = baseDir.resolve(safe(t.roomId)).resolve(safe(t.peerId) + "_" + LocalDateTime.now().format(TS)
				+ "." + extension(tracks));
		try {
			Files.createDirectories(file.getParent());
			MediaRecorder recorder = new MediaRecorder(file);
			recorder.setListener(new MediaRecorderListener() {
				@Override
				public void onWarning(String message) {
					LOG.warn("Recording {}: {}", file.getFileName(), message);
				}

				@Override
				public void onError(String message) {
					LOG.error("Recording {} failed: {}", file.getFileName(), message);
				}
			});
			for (TrackForwarder f : tracks) {
				recorder.addTrack(f.receiver());
			}
			recorder.start();
			tracks.forEach(f -> f.requestKeyFrame(true));
			t.segment = new Segment(recorder, file, tracks, System.currentTimeMillis());
			t.files.add(baseDir.relativize(file).toString().replace('\\', '/'));
			LOG.info("Recording {} -> {}", t.peerId, file);
			room.broadcast("recordingStarted", Map.of("scope", "peer", "peerId", t.peerId,
					"file", baseDir.relativize(file).toString().replace('\\', '/')), null);
		}
		catch (IOException e) {
			throw new SfuException("RECORDING", "cannot record to " + file + ": " + e.getMessage());
		}
	}

	private void stopSegment(Target t) {
		Segment s = t.segment;
		if (s == null) {
			return;
		}
		t.segment = null;
		try {
			s.recorder().stop();
		}
		catch (Throwable e) {
			LOG.warn("Recording stop failed: {}", e.toString());
		}
		finally {
			s.recorder().close();
		}
		LOG.info("Recording of {} saved: {} ({} s)", t.peerId, s.file(), (System.currentTimeMillis() - s.startedAt()) / 1000);
		Room room = manager.room(t.roomId);
		if (room != null) {
			room.broadcast("recordingStopped", Map.of("scope", "peer", "peerId", t.peerId,
					"file", baseDir.relativize(s.file()).toString().replace('\\', '/')), null);
		}
	}

	/** mp4 cannot hold VP8 and webm cannot hold H.264; those fall back to Matroska. */
	private String extension(List<TrackForwarder> tracks) {
		String format = props.getRecording().getFormat().toLowerCase();
		boolean vp8 = tracks.stream().anyMatch(f -> "VP8".equalsIgnoreCase(f.codec()));
		boolean h26x = tracks.stream().anyMatch(f -> f.codec() != null && f.codec().toUpperCase().startsWith("H26"));
		if (("mp4".equals(format) && vp8) || ("webm".equals(format) && h26x)) {
			return "mkv";
		}
		return switch (format) {
			case "mp4", "webm" -> format;
			default -> "mkv";
		};
	}

	private void scheduleRestart(Target t) {
		synchronized (t) {
			cancelRestart(t);
			t.restart = manager.engine().scheduler().schedule(() -> executor.execute(() -> {
				synchronized (t) {
					if (targets.get(t.peerId) == t) {
						try {
							startSegment(t);
						}
						catch (SfuException e) {
							LOG.info("Recording of {} paused: {}", t.peerId, e.getMessage());
						}
					}
				}
			}), 1, TimeUnit.SECONDS);
		}
	}

	private static void cancelRestart(Target t) {
		if (t.restart != null) {
			t.restart.cancel(false);
			t.restart = null;
		}
	}

	@Override
	public void onTrackPublished(Room room, TrackForwarder track) {
		Target t = targets.get(track.peerId());
		if (t == null && recordedRooms.contains(room.id())) {
			t = targets.computeIfAbsent(track.peerId(), id -> new Target(room.id(), id, true));
		}
		if (t != null) {
			// Debounced: audio and video of a peer are usually published together.
			scheduleRestart(t);
		}
	}

	@Override
	public void onTrackUnpublished(Room room, TrackForwarder track) {
		Target t = targets.get(track.peerId());
		if (t == null) {
			return;
		}
		synchronized (t) {
			// Stop right away: the receivers go away together with the publisher connection.
			if (t.segment != null && t.segment.tracks().contains(track)) {
				stopSegment(t);
				scheduleRestart(t);
			}
		}
	}

	@Override
	public void onPeerLeft(Room room, Peer peer) {
		Target t = targets.remove(peer.id());
		if (t != null) {
			synchronized (t) {
				cancelRestart(t);
				stopSegment(t);
			}
		}
	}

	@Override
	public void onRoomClosed(Room room) {
		recordedRooms.remove(room.id());
	}

	private Map<String, Object> describe(Target t) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("peerId", t.peerId);
		m.put("roomId", t.roomId);
		m.put("recording", t.segment != null);
		m.put("files", List.copyOf(t.files));
		return m;
	}

	private Map<String, Object> roomStatus(String roomId) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("roomId", roomId);
		m.put("recording", recordedRooms.contains(roomId));
		m.put("peers", targets.values().stream().filter(t -> t.roomId.equals(roomId)).map(this::describe).toList());
		return m;
	}

	public List<Map<String, Object>> listFiles() throws IOException {
		if (!Files.isDirectory(baseDir)) {
			return List.of();
		}
		try (Stream<Path> files = Files.walk(baseDir)) {
			return files.filter(Files::isRegularFile).sorted(Comparator.reverseOrder()).map(p -> {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("file", baseDir.relativize(p).toString().replace('\\', '/'));
				try {
					m.put("size", Files.size(p));
					m.put("modified", Files.getLastModifiedTime(p).toMillis());
				}
				catch (IOException ignored) {
				}
				return m;
			}).toList();
		}
	}

	/** Resolves a relative recording path, refusing anything outside the recording directory. */
	public Path resolveFile(String relative) {
		Path p = baseDir.resolve(relative).normalize();
		if (!p.startsWith(baseDir) || !Files.isRegularFile(p)) {
			throw SfuException.notFound("recording not found: " + relative);
		}
		return p;
	}

	private static String safe(String s) {
		return s.replaceAll("[^A-Za-z0-9._-]", "_");
	}
}
