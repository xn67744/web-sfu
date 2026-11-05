package com.mti.webrtc.sfu.interop;

import com.mti.webrtc.sfu.room.*;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * WHIP ingest (RFC 9725): OBS, GStreamer, ffmpeg and hardware encoders publish with one HTTP POST. The publisher
 * becomes a regular room peer, so its tracks are forwarded, recorded and analysed like a browser's.
 */
@Service
public class WhipService {

	private static final long GATHER_TIMEOUT_MS = 3000;

	private final RoomManager manager;

	public WhipService(RoomManager manager) {
		this.manager = manager;
	}

	public CompletableFuture<Map<String, String>> publish(String roomId, String peerId, String name, String offerSdp) {
		String id = peerId != null ? peerId : "whip-" + RoomManager.newId();
		Peer peer = manager.join(roomId, id, name, PeerKind.WHIP, PeerTransport.NONE, Map.of(), false);
		CompletableFuture<Map<String, String>> result = CompletableFuture
				.supplyAsync(() -> peer.publisher().handleOffer(offerSdp, Map.of()), peer.executor())
				.thenCompose(f -> f)
				.thenCompose(answer -> peer.publisher().completeAnswer(GATHER_TIMEOUT_MS))
				.thenApply(sdp -> Map.of("peerId", peer.id(), "sdp", sdp));
		result.whenComplete((v, e) -> {
			if (e != null) {
				manager.leave(peer, "whip negotiation failed");
			}
		});
		return result;
	}

	public void stop(String roomId, String peerId) {
		Peer peer = manager.requirePeer(peerId);
		if (!peer.room().id().equals(roomId) || peer.kind() != PeerKind.WHIP) {
			throw SfuException.notFound("no WHIP session " + peerId + " in " + roomId);
		}
		manager.leave(peer, "whip closed");
	}
}
