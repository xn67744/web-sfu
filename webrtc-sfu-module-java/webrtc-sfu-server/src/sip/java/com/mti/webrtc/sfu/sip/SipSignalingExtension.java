package com.mti.webrtc.sfu.sip;

import com.fasterxml.jackson.databind.JsonNode;
import com.mti.webrtc.sfu.auth.TokenService;
import com.mti.webrtc.sfu.room.Peer;
import com.mti.webrtc.sfu.room.SfuException;
import com.mti.webrtc.sfu.signaling.SignalingExtension;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * WebSocket methods of the SIP bridge (replaces the old {@code sipCall} message):
 * <ul>
 * <li>{@code sipCall {number, follow?: "me"|"speaker"|peerId, video?}} – dial into the caller's room; by default
 * the SIP side receives the caller's media</li>
 * <li>{@code sipHangup {peerId}}</li>
 * <li>{@code sipStatus {}}</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "sfu.sip", name = "enabled", havingValue = "true")
public class SipSignalingExtension implements SignalingExtension {

	private final SipBridgeService sip;

	public SipSignalingExtension(SipBridgeService sip) {
		this.sip = sip;
	}

	@Override
	public Map<String, Method> methods() {
		return Map.of(
				"sipCall", this::call,
				"sipHangup", (peer, claims, d) -> {
					require(claims);
					sip.hangup(text(d, "peerId"));
					return CompletableFuture.completedFuture(Map.of());
				},
				"sipStatus", (peer, claims, d) -> CompletableFuture.completedFuture(
						Map.of("status", sip.status(), "calls", sip.list())));
	}

	private CompletableFuture<?> call(Peer peer, TokenService.Claims claims, JsonNode d) {
		require(claims);
		String follow = d.hasNonNull("follow") ? d.get("follow").asText() : "me";
		String target = switch (follow) {
			case "me" -> peer.id();
			case "speaker" -> null;
			default -> follow;
		};
		Boolean video = d.hasNonNull("video") ? d.get("video").asBoolean() : null;
		return CompletableFuture.completedFuture(sip.call(peer.room().id(), text(d, "number"), target, video));
	}

	private static void require(TokenService.Claims claims) {
		if (claims == null || !claims.can(TokenService.Permission.PUBLISH)) {
			throw SfuException.forbidden("missing permission: " + TokenService.Permission.PUBLISH);
		}
	}

	private static String text(JsonNode d, String field) {
		JsonNode n = d == null ? null : d.get(field);
		if (n == null || n.isNull() || n.asText().isBlank()) {
			throw SfuException.badRequest(field + " is required");
		}
		return n.asText();
	}

	@Override
	public Map<String, Object> features() {
		return Map.of("sip", true);
	}
}
