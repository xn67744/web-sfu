package com.mti.webrtc.sfu.signaling;

import com.fasterxml.jackson.databind.JsonNode;
import com.mti.webrtc.sfu.auth.TokenService;
import com.mti.webrtc.sfu.room.Peer;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Adds signaling methods from optional modules (e.g. the SIP bridge). Register implementations as Spring beans.
 */
public interface SignalingExtension {

	@FunctionalInterface
	interface Method {
		CompletableFuture<?> handle(Peer peer, TokenService.Claims claims, JsonNode data);
	}

	/** Method name → handler; only called for joined peers. */
	Map<String, Method> methods();

	/** Capabilities announced to clients in the join response. */
	default Map<String, Object> features() {
		return Map.of();
	}
}
