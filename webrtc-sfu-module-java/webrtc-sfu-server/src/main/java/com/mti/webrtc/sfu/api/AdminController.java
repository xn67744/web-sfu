package com.mti.webrtc.sfu.api;

import com.mti.webrtc.sfu.auth.TokenService;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.media.IngestService;
import com.mti.webrtc.sfu.media.RecordingService;
import com.mti.webrtc.sfu.media.SnapshotService;
import com.mti.webrtc.sfu.room.*;
import com.mti.webrtc.sfu.stats.StatsService;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/** Operations API for the business backend and operators. Protected by X-Api-Key when sfu.auth.api-key is set. */
@RestController
@RequestMapping("/api")
public class AdminController {

	private final RoomManager manager;
	private final StatsService stats;
	private final RecordingService recording;
	private final IngestService ingest;
	private final SnapshotService snapshots;
	private final TokenService tokens;

	public AdminController(RoomManager manager, StatsService stats, RecordingService recording, IngestService ingest,
			SnapshotService snapshots, TokenService tokens) {
		this.manager = manager;
		this.stats = stats;
		this.recording = recording;
		this.ingest = ingest;
		this.snapshots = snapshots;
		this.tokens = tokens;
	}

	@GetMapping("/server")
	public Map<String, Object> server() {
		return stats.serverStats();
	}

	@GetMapping("/rooms")
	public List<Map<String, Object>> rooms() {
		return manager.rooms().stream().map(r -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("roomId", r.id());
			m.put("createdAt", r.createdAt());
			m.put("peers", r.peers().size());
			m.put("tracks", r.tracks().size());
			m.put("recording", recording.isRoomRecording(r.id()));
			m.put("activeSpeaker", r.activeSpeaker());
			return m;
		}).toList();
	}

	@GetMapping("/rooms/{roomId}")
	public Map<String, Object> room(@PathVariable String roomId) {
		Room room = manager.requireRoom(roomId);
		Map<String, Object> m = room.describe();
		m.put("recording", recording.isRoomRecording(roomId));
		m.put("tracks", room.tracks().stream().map(TrackForwarder::stats).toList());
		return m;
	}

	@DeleteMapping("/rooms/{roomId}")
	public Map<String, Object> closeRoom(@PathVariable String roomId) {
		manager.closeRoom(roomId, "room closed by server");
		return Map.of("roomId", roomId, "closed", true);
	}

	/** Pushes a business message to all peers of a room (or one peer), e.g. from the dispatch platform. */
	@PostMapping("/rooms/{roomId}/messages")
	public Map<String, Object> message(@PathVariable String roomId, @RequestBody Map<String, Object> body) {
		Room room = manager.requireRoom(roomId);
		Map<String, Object> msg = new LinkedHashMap<>();
		msg.put("from", "server");
		msg.put("data", body.get("data"));
		Object to = body.get("to");
		if (to == null) {
			room.broadcast("message", msg, null);
		}
		else {
			Peer p = room.peer(to.toString());
			if (p == null) {
				throw SfuException.notFound("peer not in room: " + to);
			}
			p.send("message", msg);
		}
		return Map.of("delivered", true);
	}

	@GetMapping("/rooms/{roomId}/peers/{peerId}/stats")
	public CompletableFuture<Map<String, Object>> peerStats(@PathVariable String roomId, @PathVariable String peerId) {
		return stats.peerStats(peerIn(roomId, peerId));
	}

	@DeleteMapping("/rooms/{roomId}/peers/{peerId}")
	public Map<String, Object> kick(@PathVariable String roomId, @PathVariable String peerId) {
		Peer p = peerIn(roomId, peerId);
		p.send("kicked", Map.of("reason", "removed by server"));
		manager.leave(p, "kicked");
		p.transport().close("kicked");
		return Map.of("peerId", peerId, "removed", true);
	}

	@PostMapping("/rooms/{roomId}/recording")
	public CompletableFuture<Map<String, Object>> startRoomRecording(@PathVariable String roomId) {
		return recording.startRoom(manager.requireRoom(roomId));
	}

	@DeleteMapping("/rooms/{roomId}/recording")
	public CompletableFuture<Map<String, Object>> stopRoomRecording(@PathVariable String roomId) {
		return recording.stopRoom(roomId);
	}

	@PostMapping("/rooms/{roomId}/peers/{peerId}/recording")
	public CompletableFuture<Map<String, Object>> startPeerRecording(@PathVariable String roomId, @PathVariable String peerId) {
		return recording.startPeer(peerIn(roomId, peerId));
	}

	@DeleteMapping("/rooms/{roomId}/peers/{peerId}/recording")
	public CompletableFuture<Map<String, Object>> stopPeerRecording(@PathVariable String roomId, @PathVariable String peerId) {
		return recording.stopPeer(peerId);
	}

	@GetMapping("/recordings")
	public List<Map<String, Object>> recordings() throws IOException {
		return recording.listFiles();
	}

	@GetMapping("/recordings/download")
	public ResponseEntity<Resource> download(@RequestParam String file) {
		Path p = recording.resolveFile(file);
		return ResponseEntity.ok()
				.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + p.getFileName() + "\"")
				.contentType(MediaType.APPLICATION_OCTET_STREAM)
				.body(new FileSystemResource(p));
	}

	@PostMapping("/rooms/{roomId}/ingest")
	public CompletableFuture<Map<String, Object>> startIngest(@PathVariable String roomId, @RequestBody Map<String, Object> body) {
		Object url = body.get("url");
		return ingest.start(roomId, url == null ? null : url.toString(), (String) body.get("name"),
				Boolean.TRUE.equals(body.get("loop")));
	}

	@GetMapping("/ingest")
	public List<Map<String, Object>> ingests() {
		return ingest.list();
	}

	@DeleteMapping("/ingest/{peerId}")
	public Map<String, Object> stopIngest(@PathVariable String peerId) {
		ingest.stop(peerId);
		return Map.of("peerId", peerId, "stopped", true);
	}

	@GetMapping("/tracks/{trackId}/snapshot")
	public CompletableFuture<ResponseEntity<byte[]>> snapshot(@PathVariable String trackId,
			@RequestParam(defaultValue = "0") int maxWidth, @RequestParam(defaultValue = "0.85") float quality) {
		return snapshots.capture(manager.findTrack(trackId), maxWidth, quality)
				.thenApply(jpeg -> ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(jpeg));
	}

	@PostMapping("/tracks/{trackId}/mute")
	public Map<String, Object> mute(@PathVariable String trackId, @RequestBody Map<String, Object> body) {
		TrackForwarder f = manager.findTrack(trackId);
		Peer p = manager.requirePeer(f.peerId());
		p.room().setTrackMuted(f, !Boolean.FALSE.equals(body.get("muted")));
		return Map.of("trackId", trackId, "muted", f.isMuted());
	}

	/** Mints a join token for a client (requires sfu.auth.secret). */
	@PostMapping("/tokens")
	public Map<String, Object> token(@RequestBody Map<String, Object> body) {
		String room = (String) body.get("room");
		String peerId = (String) body.get("peerId");
		@SuppressWarnings("unchecked")
		List<String> perms = (List<String>) body.get("permissions");
		Number ttl = (Number) body.get("ttlSeconds");
		String token = tokens.create(room, peerId, perms, ttl == null ? null : Duration.ofSeconds(ttl.longValue()));
		return Map.of("token", token);
	}

	private Peer peerIn(String roomId, String peerId) {
		Peer p = manager.requireRoom(roomId).peer(peerId);
		if (p == null) {
			throw SfuException.notFound("peer not in room: " + peerId);
		}
		return p;
	}
}
