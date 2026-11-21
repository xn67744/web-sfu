package com.mti.webrtc.sfu.signaling;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mti.webrtc.sfu.auth.TokenService;
import com.mti.webrtc.sfu.auth.TokenService.Permission;
import com.mti.webrtc.sfu.forward.QualityRequest;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.media.IngestService;
import com.mti.webrtc.sfu.media.RecordingService;
import com.mti.webrtc.sfu.media.SnapshotService;
import com.mti.webrtc.sfu.room.*;
import com.mti.webrtc.sfu.rtc.WebRtcEngine;
import com.mti.webrtc.sfu.stats.StatsService;
import dev.onvoid.webrtc.RTCIceCandidate;
import dev.onvoid.webrtc.media.MediaType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Signaling protocol v2. Requests are {@code {"id", "method", "data"}} and get {@code {"id", "ok", "data"|"error"}};
 * notifications carry no id. See docs/DESIGN.md for the full method list.
 */
@Service
public class SignalingService {

	@FunctionalInterface
	private interface Handler {
		CompletableFuture<?> handle(WsConnection conn, Peer peer, JsonNode data);
	}

	private final RoomManager manager;
	private final WebRtcEngine engine;
	private final TokenService tokens;
	private final RecordingService recording;
	private final IngestService ingest;
	private final SnapshotService snapshots;
	private final StatsService stats;
	private final ObjectMapper mapper;
	private final Map<String, Handler> handlers = new HashMap<>();
	private final Map<String, SignalingExtension.Method> extensionMethods = new HashMap<>();
	private final Map<String, Object> features = new LinkedHashMap<>();

	public SignalingService(RoomManager manager, TokenService tokens, RecordingService recording, IngestService ingest,
			SnapshotService snapshots, StatsService stats, ObjectMapper mapper,
			ObjectProvider<SignalingExtension> extensions) {
		this.manager = manager;
		this.engine = manager.engine();
		this.tokens = tokens;
		this.recording = recording;
		this.ingest = ingest;
		this.snapshots = snapshots;
		this.stats = stats;
		this.mapper = mapper;

		features.put("recording", true);
		features.put("ingest", true);
		features.put("snapshot", true);
		features.put("adaptiveTranscode", manager.props().getSubscriber().isAdaptiveTranscode());
		extensions.orderedStream().forEach(ext -> {
			extensionMethods.putAll(ext.methods());
			features.putAll(ext.features());
		});

		handlers.put("publish", this::publish);
		handlers.put("trickle", this::trickle);
		handlers.put("answer", this::answer);
		handlers.put("subscribe", this::subscribe);
		handlers.put("unsubscribe", this::unsubscribe);
		handlers.put("pause", (c, p, d) -> pause(c, p, d, true));
		handlers.put("resume", (c, p, d) -> pause(c, p, d, false));
		handlers.put("setQuality", this::setQuality);
		handlers.put("mute", this::mute);
		handlers.put("startRecording", this::startRecording);
		handlers.put("stopRecording", this::stopRecording);
		handlers.put("startIngest", this::startIngest);
		handlers.put("stopIngest", this::stopIngest);
		handlers.put("snapshot", this::snapshot);
		handlers.put("getStats", (c, p, d) -> stats.peerStats(p));
		handlers.put("getRoom", (c, p, d) -> done(p.room().describe()));
		handlers.put("setHost", this::setHost);
		handlers.put("message", this::message);
		handlers.put("kick", this::kick);
		handlers.put("leave", (c, p, d) -> {
			manager.leave(p, "left");
			c.peer = null;
			return done(Map.of());
		});
	}

	CompletableFuture<?> handle(WsConnection conn, String method, JsonNode data) {
		if ("ping".equals(method)) {
			return done(Map.of("time", System.currentTimeMillis()));
		}
		if ("join".equals(method)) {
			return join(conn, data);
		}
		Peer peer = conn.peer;
		if (peer == null || peer.isClosed()) {
			return failed(new SfuException("NOT_JOINED", "join a room first"));
		}
		Handler h = handlers.get(method);
		if (h != null) {
			return h.handle(conn, peer, data);
		}
		SignalingExtension.Method ext = extensionMethods.get(method);
		if (ext != null) {
			return ext.handle(peer, conn.claims, data);
		}
		return failed(SfuException.badRequest("unknown method: " + method));
	}

	void onClose(WsConnection conn) {
		Peer peer = conn.peer;
		if (peer != null) {
			manager.leave(peer, "disconnected");
		}
	}

	// ---- methods ----

	private CompletableFuture<?> join(WsConnection conn, JsonNode d) {
		if (conn.peer != null && !conn.peer.isClosed()) {
			return failed(SfuException.conflict("already joined"));
		}
		String room = text(d, "room");
		TokenService.Claims claims = tokens.verify(text(d, "token"), room);
		String peerId = claims.peerId() != null ? claims.peerId() : text(d, "peerId");
		Map<String, Object> metadata = d.has("metadata") ? mapper.convertValue(d.get("metadata"), Map.class) : Map.of();
		Boolean auto = d.has("autoSubscribe") ? d.get("autoSubscribe").asBoolean() : null;
		if (!claims.can(Permission.SUBSCRIBE)) {
			auto = false;
		}
		Peer peer = manager.join(room, peerId, text(d, "name"), PeerKind.WEBRTC, conn, metadata, auto);
		conn.peer = peer;
		conn.claims = claims;

		Map<String, Object> r = new LinkedHashMap<>();
		r.put("peerId", peer.id());
		r.put("room", peer.room().describe());
		r.put("iceServers", engine.clientIceServers().stream().map(s -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("urls", s.getUrls());
			if (s.getUsername() != null) {
				m.put("username", s.getUsername());
				m.put("credential", s.getCredential());
			}
			return m;
		}).toList());
		r.put("videoCodecs", manager.props().getCodecs().getVideo());
		r.put("receiveCodecs", engine.codecNames(MediaType.VIDEO, false));
		r.put("permissions", claims.permissions());
		r.put("recording", recording.isRoomRecording(room));
		r.put("features", features);
		return done(r);
	}

	private CompletableFuture<?> publish(WsConnection c, Peer peer, JsonNode d) {
		require(c, Permission.PUBLISH);
		String sdp = required(d, "sdp");
		Map<String, String> sources = new HashMap<>();
		JsonNode tracks = d.get("tracks");
		if (tracks != null && tracks.isObject()) {
			tracks.fields().forEachRemaining(e -> sources.put(e.getKey(),
					e.getValue().isObject() ? e.getValue().path("source").asText(null) : e.getValue().asText()));
		}
		else if (tracks != null && tracks.isArray()) {
			tracks.forEach(t -> sources.put(t.path("mid").asText(), t.path("source").asText(null)));
		}
		sources.values().removeIf(Objects::isNull);
		return onPeerAsync(peer, () -> peer.publisher().handleOffer(sdp, sources))
				.thenApply(answer -> Map.of("sdp", answer));
	}

	private CompletableFuture<?> trickle(WsConnection c, Peer peer, JsonNode d) {
		JsonNode cand = d.get("candidate");
		if (cand == null || cand.isNull() || cand.path("candidate").asText("").isEmpty()) {
			return done(Map.of());
		}
		RTCIceCandidate candidate = new RTCIceCandidate(cand.path("sdpMid").asText(null),
				cand.path("sdpMLineIndex").asInt(0), cand.path("candidate").asText());
		boolean subscriber = "subscriber".equals(text(d, "target"));
		return onPeer(peer, () -> {
			if (subscriber) {
				peer.subscriber().addCandidate(candidate);
			}
			else {
				peer.publisher().addCandidate(candidate);
			}
			return Map.of();
		});
	}

	private CompletableFuture<?> answer(WsConnection c, Peer peer, JsonNode d) {
		String sdp = required(d, "sdp");
		return onPeerAsync(peer, () -> peer.subscriber().handleAnswer(sdp)).thenApply(v -> Map.of());
	}

	private CompletableFuture<?> subscribe(WsConnection c, Peer peer, JsonNode d) {
		require(c, Permission.SUBSCRIBE);
		List<TrackForwarder> tracks = resolveTracks(peer, d);
		QualityRequest q = d.has("quality") ? quality(d.get("quality")) : QualityRequest.DEFAULT;
		return onPeer(peer, () -> {
			for (TrackForwarder f : tracks) {
				peer.subscriber().subscribe(f, q);
			}
			return Map.of("trackIds", tracks.stream().map(TrackForwarder::trackId).toList());
		});
	}

	private CompletableFuture<?> unsubscribe(WsConnection c, Peer peer, JsonNode d) {
		List<String> ids = trackIds(peer, d);
		return onPeer(peer, () -> {
			peer.existingSubscriber().ifPresent(s -> ids.forEach(s::unsubscribe));
			return Map.of("trackIds", ids);
		});
	}

	private CompletableFuture<?> pause(WsConnection c, Peer peer, JsonNode d, boolean paused) {
		List<String> ids = trackIds(peer, d);
		return onPeer(peer, () -> {
			for (String id : ids) {
				peer.subscriber().setPaused(id, paused);
			}
			return Map.of("trackIds", ids, "paused", paused);
		});
	}

	private CompletableFuture<?> setQuality(WsConnection c, Peer peer, JsonNode d) {
		String trackId = required(d, "trackId");
		QualityRequest q = quality(d);
		return onPeer(peer, () -> {
			peer.subscriber().setQuality(trackId, q);
			return Map.of("trackId", trackId, "quality", q);
		});
	}

	private CompletableFuture<?> mute(WsConnection c, Peer peer, JsonNode d) {
		TrackForwarder f = peer.room().track(required(d, "trackId"));
		if (f == null) {
			return failed(SfuException.notFound("track not found"));
		}
		if (!f.peerId().equals(peer.id())) {
			require(c, Permission.ADMIN);
		}
		peer.room().setTrackMuted(f, d.path("muted").asBoolean(true));
		return done(Map.of("trackId", f.trackId(), "muted", f.isMuted()));
	}

	private CompletableFuture<?> startRecording(WsConnection c, Peer peer, JsonNode d) {
		require(c, Permission.RECORD);
		if ("room".equals(text(d, "scope"))) {
			return recording.startRoom(peer.room());
		}
		return recording.startPeer(targetPeer(peer, d));
	}

	private CompletableFuture<?> stopRecording(WsConnection c, Peer peer, JsonNode d) {
		require(c, Permission.RECORD);
		if ("room".equals(text(d, "scope"))) {
			return recording.stopRoom(peer.room().id());
		}
		return recording.stopPeer(targetPeer(peer, d).id());
	}

	private CompletableFuture<?> startIngest(WsConnection c, Peer peer, JsonNode d) {
		require(c, Permission.INGEST);
		return ingest.start(peer.room().id(), required(d, "url"), text(d, "name"), d.path("loop").asBoolean(false));
	}

	private CompletableFuture<?> stopIngest(WsConnection c, Peer peer, JsonNode d) {
		require(c, Permission.INGEST);
		ingest.stop(required(d, "peerId"));
		return done(Map.of());
	}

	private CompletableFuture<?> snapshot(WsConnection c, Peer peer, JsonNode d) {
		TrackForwarder f = peer.room().track(required(d, "trackId"));
		if (f == null) {
			return failed(SfuException.notFound("track not found"));
		}
		return snapshots.capture(f, d.path("maxWidth").asInt(0), (float) d.path("quality").asDouble(0.85))
				.thenApply(jpeg -> Map.of("trackId", f.trackId(), "mimeType", "image/jpeg",
						"data", Base64.getEncoder().encodeToString(jpeg)));
	}

	/** Application messages (chat, control, business events) relayed to one peer or the whole room. */
	private CompletableFuture<?> message(WsConnection c, Peer peer, JsonNode d) {
		Map<String, Object> msg = new LinkedHashMap<>();
		msg.put("from", peer.id());
		msg.put("data", mapper.convertValue(d.get("data"), Object.class));
		String to = text(d, "to");
		if (to == null) {
			peer.room().broadcast("message", msg, peer.id());
		}
		else {
			Peer target = peer.room().peer(to);
			if (target == null) {
				return failed(SfuException.notFound("peer not in room: " + to));
			}
			target.send("message", msg);
		}
		return done(Map.of());
	}

	private CompletableFuture<?> kick(WsConnection c, Peer peer, JsonNode d) {
		require(c, Permission.ADMIN);
		Peer target = peer.room().peer(required(d, "peerId"));
		if (target == null) {
			return failed(SfuException.notFound("peer not in room"));
		}
		target.send("kicked", Map.of("reason", "kicked by " + peer.id()));
		manager.leave(target, "kicked");
		target.transport().close("kicked");
		return done(Map.of());
	}

	/** Current host transfers the seat, or anyone claims it when vacant. */
	private CompletableFuture<?> setHost(WsConnection c, Peer peer, JsonNode d) {
		String next = required(d, "peerId");
		String host = peer.room().setHost(peer.id(), next);
		return done(Map.of("hostPeerId", host));
	}

	// ---- helpers ----

	private Peer targetPeer(Peer self, JsonNode d) {
		String id = text(d, "peerId");
		if (id == null || id.equals(self.id())) {
			return self;
		}
		Peer p = self.room().peer(id);
		if (p == null) {
			throw SfuException.notFound("peer not in room: " + id);
		}
		return p;
	}

	private List<TrackForwarder> resolveTracks(Peer peer, JsonNode d) {
		List<TrackForwarder> list = new ArrayList<>();
		if (d.has("peerId") && !d.has("trackIds")) {
			String publisher = text(d, "peerId");
			for (TrackForwarder f : peer.room().tracks()) {
				if (f.peerId().equals(publisher)) {
					list.add(f);
				}
			}
			return list;
		}
		for (String id : trackIds(peer, d)) {
			TrackForwarder f = peer.room().track(id);
			if (f == null) {
				throw SfuException.notFound("track not found: " + id);
			}
			list.add(f);
		}
		return list;
	}

	private List<String> trackIds(Peer peer, JsonNode d) {
		List<String> ids = new ArrayList<>();
		JsonNode arr = d.get("trackIds");
		if (arr != null && arr.isArray()) {
			arr.forEach(n -> ids.add(n.asText()));
		}
		else if (d.has("trackId")) {
			ids.add(d.get("trackId").asText());
		}
		else if (d.has("peerId")) {
			String publisher = text(d, "peerId");
			peer.room().tracks().stream().filter(f -> f.peerId().equals(publisher)).forEach(f -> ids.add(f.trackId()));
		}
		if (ids.isEmpty()) {
			throw SfuException.badRequest("trackIds required");
		}
		return ids;
	}

	static QualityRequest quality(JsonNode q) {
		QualityRequest.Mode mode = QualityRequest.Mode.AUTO;
		String m = q.path("mode").asText("");
		if (!m.isEmpty()) {
			try {
				mode = QualityRequest.Mode.valueOf(m.toUpperCase());
			}
			catch (IllegalArgumentException e) {
				throw SfuException.badRequest("mode must be auto, forward or transcode");
			}
		}
		return new QualityRequest(mode,
				q.hasNonNull("maxBitrateKbps") ? q.get("maxBitrateKbps").asInt() : null,
				q.hasNonNull("maxFramerate") ? q.get("maxFramerate").asDouble() : null,
				q.hasNonNull("scaleResolutionDownBy") ? q.get("scaleResolutionDownBy").asDouble() : null,
				q.hasNonNull("maxTemporalLayer") ? q.get("maxTemporalLayer").asInt() : null);
	}

	private static void require(WsConnection c, String permission) {
		if (c.claims == null || !c.claims.can(permission)) {
			throw SfuException.forbidden("missing permission: " + permission);
		}
	}

	private static String text(JsonNode d, String field) {
		JsonNode n = d == null ? null : d.get(field);
		return n == null || n.isNull() ? null : n.asText();
	}

	private static String required(JsonNode d, String field) {
		String v = text(d, field);
		if (v == null || v.isEmpty()) {
			throw SfuException.badRequest(field + " is required");
		}
		return v;
	}

	private static <T> CompletableFuture<T> onPeer(Peer peer, Supplier<T> task) {
		return CompletableFuture.supplyAsync(task, peer.executor());
	}

	private static <T> CompletableFuture<T> onPeerAsync(Peer peer, Supplier<CompletableFuture<T>> task) {
		return CompletableFuture.supplyAsync(task, peer.executor()).thenCompose(f -> f);
	}

	private static <T> CompletableFuture<T> done(T value) {
		return CompletableFuture.completedFuture(value);
	}

	private static <T> CompletableFuture<T> failed(Throwable t) {
		return CompletableFuture.failedFuture(t);
	}
}
