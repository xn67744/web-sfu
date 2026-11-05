package com.mti.webrtc.sfu.stats;

import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.room.*;
import com.mti.webrtc.sfu.rtc.Rtc;
import com.mti.webrtc.sfu.rtc.WebRtcEngine;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaType;
import org.springframework.stereotype.Service;

import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Condensed WebRTC statistics for clients, operators and dashboards. */
@Service
public class StatsService {

	private static final List<String> INBOUND = List.of("kind", "mid", "ssrc", "packetsReceived", "packetsLost",
			"bytesReceived", "jitter", "framesPerSecond", "frameWidth", "frameHeight", "framesDecoded", "keyFramesDecoded",
			"framesDropped", "nackCount", "pliCount", "firCount", "decoderImplementation", "totalSamplesReceived",
			"concealedSamples", "jitterBufferDelay", "jitterBufferEmittedCount");
	private static final List<String> OUTBOUND = List.of("kind", "mid", "ssrc", "packetsSent", "bytesSent",
			"retransmittedPacketsSent", "framesPerSecond", "frameWidth", "frameHeight", "framesEncoded", "keyFramesEncoded",
			"nackCount", "pliCount", "firCount", "qualityLimitationReason", "encoderImplementation", "targetBitrate",
			"totalEncodeTime");
	private static final List<String> PAIR = List.of("state", "currentRoundTripTime", "availableOutgoingBitrate",
			"availableIncomingBitrate", "bytesSent", "bytesReceived");

	private final RoomManager manager;
	private final WebRtcEngine engine;

	public StatsService(RoomManager manager, WebRtcEngine engine) {
		this.manager = manager;
		this.engine = engine;
	}

	public CompletableFuture<Map<String, Object>> peerStats(Peer peer) {
		CompletableFuture<Map<String, Object>> result = new CompletableFuture<>();
		peer.executor().execute(() -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("peerId", peer.id());
			m.put("roomId", peer.room().id());
			m.put("kind", peer.kind().name());
			m.put("connections", peer.connectionStates());
			m.put("published", peer.publishedTracks().stream().map(TrackForwarder::stats).toList());
			CompletableFuture<?> pub = peer.existingPublisher().map(PublisherSession::pc)
					.map(pc -> Rtc.stats(pc).thenAccept(r -> m.put("publisherTransport", summarize(r, true))))
					.orElse(CompletableFuture.completedFuture(null));
			CompletableFuture<?> sub = peer.existingSubscriber().map(s -> {
				m.put("subscriber", s.stats());
				return s.pc() == null ? CompletableFuture.completedFuture(null)
						: Rtc.stats(s.pc()).thenAccept(r -> m.put("subscriberTransport", summarize(r, false)));
			}).orElse(CompletableFuture.completedFuture(null));
			CompletableFuture.allOf(pub, sub).orTimeout(3, TimeUnit.SECONDS).whenComplete((v, e) -> result.complete(m));
		});
		return result;
	}

	public Map<String, Object> serverStats() {
		Map<String, Object> m = new LinkedHashMap<>();
		int peers = 0, tracks = 0, subscriptions = 0;
		long bitrate = 0;
		for (Room r : manager.rooms()) {
			peers += r.peers().size();
			for (TrackForwarder f : r.tracks()) {
				tracks++;
				subscriptions += f.slots().size();
				bitrate += f.bitrateBps();
			}
		}
		m.put("rooms", manager.rooms().size());
		m.put("peers", peers);
		m.put("tracks", tracks);
		m.put("subscriptions", subscriptions);
		m.put("ingressBitrateBps", bitrate);
		Runtime rt = Runtime.getRuntime();
		m.put("heapUsedMb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024));
		m.put("heapMaxMb", rt.maxMemory() / (1024 * 1024));
		m.put("threads", Thread.activeCount());
		m.put("systemLoad", ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage());
		m.put("processors", rt.availableProcessors());
		m.put("hardwareCodecs", engine.isHardwareCodecs());
		m.put("videoSendCodecs", engine.codecNames(MediaType.VIDEO, true));
		m.put("videoReceiveCodecs", engine.codecNames(MediaType.VIDEO, false));
		m.put("audioCodecs", engine.codecNames(MediaType.AUDIO, true));
		return m;
	}

	private static Map<String, Object> summarize(RTCStatsReport report, boolean inbound) {
		Map<String, Object> m = new LinkedHashMap<>();
		List<Map<String, Object>> rtp = new ArrayList<>();
		String selectedPair = null;
		for (RTCStats s : report.getStats().values()) {
			if (s.getType() == RTCStatsType.TRANSPORT && s.getAttributes().get("selectedCandidatePairId") != null) {
				selectedPair = s.getAttributes().get("selectedCandidatePairId").toString();
			}
		}
		for (RTCStats s : report.getStats().values()) {
			if (s.getType() == (inbound ? RTCStatsType.INBOUND_RTP : RTCStatsType.OUTBOUND_RTP)) {
				rtp.add(pick(s, inbound ? INBOUND : OUTBOUND));
			}
			else if (s.getType() == RTCStatsType.CANDIDATE_PAIR && s.getId().equals(selectedPair)) {
				m.put("candidatePair", pick(s, PAIR));
			}
			else if (s.getType() == RTCStatsType.REMOTE_INBOUND_RTP) {
				Map<String, Object> remote = pick(s, List.of("kind", "ssrc", "packetsLost", "fractionLost", "jitter",
						"roundTripTime"));
				@SuppressWarnings("unchecked")
				List<Map<String, Object>> list = (List<Map<String, Object>>) m.computeIfAbsent("remoteInbound", k -> new ArrayList<>());
				list.add(remote);
			}
		}
		m.put(inbound ? "inbound" : "outbound", rtp);
		return m;
	}

	private static Map<String, Object> pick(RTCStats s, List<String> keys) {
		Map<String, Object> m = new LinkedHashMap<>();
		Map<String, Object> attrs = s.getAttributes();
		for (String k : keys) {
			Object v = attrs.get(k);
			if (v != null) {
				m.put(k, v instanceof Number || v instanceof Boolean ? v : v.toString());
			}
		}
		return m;
	}
}
