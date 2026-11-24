package com.mti.webrtc.sfu.recon;

import com.fasterxml.jackson.databind.JsonNode;
import com.mti.webrtc.sfu.auth.TokenService;
import com.mti.webrtc.sfu.room.Peer;
import com.mti.webrtc.sfu.room.SfuException;
import com.mti.webrtc.sfu.signaling.SignalingExtension;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Signaling methods for the room UI:
 * <pre>
 *   startReconstruction {peerId, mode?, autoPin?} -> {sessionId, roomId, targetPeerId, state}
 *   stopReconstruction  {sessionId}              -> {sessionId, state}
 *   reconstructionStatus{sessionId}              -> sidecar status (points, fps, latency, ...)
 * </pre>
 */
@Component
public class ReconstructionExtension implements SignalingExtension {

	private final ReconstructionService service;

	public ReconstructionExtension(ReconstructionService service) {
		this.service = service;
	}

	@Override
	public Map<String, Method> methods() {
		Map<String, Method> methods = new LinkedHashMap<>();
		methods.put("startReconstruction", (peer, claims, data) -> {
			requirePermission(claims);
			requireHostOrAdmin(peer, claims);
			return service.start(peer, peerIds(data), text(data, "mode"), autoPin(data));
		});
		methods.put("stopReconstruction", (peer, claims, data) -> {
			requirePermission(claims);
			requireHostOrAdmin(peer, claims);
			return service.stop(peer, text(data, "sessionId"));
		});
		methods.put("reconstructionStatus", (peer, claims, data) -> {
			requirePermission(claims);
			return service.status(text(data, "sessionId"));
		});
		// Device-reported inputs. Any joined publisher may describe its own camera; the SFU never
		// trusts these values for authorisation, they only parameterise the sidecar.
		methods.put("setCameraIntrinsics", (peer, claims, data) ->
				CompletableFuture.completedFuture(storeDeviceInfo(peer, "intrinsics", data)));
		methods.put("setReconstructionPose", (peer, claims, data) ->
				CompletableFuture.completedFuture(storeDeviceInfo(peer, "pose", data)));
		return methods;
	}

	@Override
	public Map<String, Object> features() {
		Map<String, Object> features = new LinkedHashMap<>();
		features.put("reconstruction", service.enabled());
		features.put("reconstructionAutoPin", service.autoPin());
		return features;
	}

	/** Stores numeric/scalar/array device data under one metadata key; rejects empty payloads. */
	private static Map<String, Object> storeDeviceInfo(Peer peer, String field, JsonNode data) {
		JsonNode node = data == null ? null : data.get(field);
		if (node == null || !node.isObject()) {
			throw SfuException.badRequest(field + " object required");
		}
		Map<String, Object> values = new LinkedHashMap<>();
		node.fields().forEachRemaining(entry -> {
			JsonNode value = entry.getValue();
			if (value.isNumber()) {
				values.put(entry.getKey(), value.asDouble());
			}
			else if (value.isArray()) {
				List<Double> list = new ArrayList<>();
				value.forEach(item -> {
					if (item.isNumber()) {
						list.add(item.asDouble());
					}
				});
				if (!list.isEmpty()) {
					values.put(entry.getKey(), list);
				}
			}
			else if (value.isTextual()) {
				values.put(entry.getKey(), value.asText());
			}
		});
		if (values.isEmpty()) {
			throw SfuException.badRequest(field + " must contain numeric, array or text fields");
		}
		peer.updateMetadata(Map.of(field, values));
		return Map.of("peerId", peer.id(), field, values);
	}

	private static void requirePermission(TokenService.Claims claims) {
		if (claims != null && !claims.can(TokenService.Permission.RECONSTRUCT)) {
			throw SfuException.forbidden("missing permission: reconstruct");
		}
	}

	/** Only the current host (or a token with admin) may start/stop; a vacant seat allows any joined peer. */
	private static void requireHostOrAdmin(Peer peer, TokenService.Claims claims) {
		if (claims != null && claims.can(TokenService.Permission.ADMIN)) {
			return;
		}
		String host = peer.room().hostPeerId();
		if (host != null && !host.isBlank() && !host.equals(peer.id())) {
			throw SfuException.forbidden("only the room host can control reconstruction");
		}
	}

	private boolean autoPin(JsonNode data) {
		JsonNode node = data == null ? null : data.get("autoPin");
		return node == null || node.isNull() ? service.autoPin() : node.asBoolean(service.autoPin());
	}

	/** Accepts `peerIds: [...]` (multi-camera) or `peerId: "..."` (single camera). */
	private static List<String> peerIds(JsonNode data) {
		List<String> ids = new ArrayList<>();
		JsonNode array = data == null ? null : data.get("peerIds");
		if (array != null && array.isArray()) {
			array.forEach(node -> {
				if (node.isTextual() && !node.asText().isBlank()) {
					ids.add(node.asText());
				}
			});
		}
		String single = text(data, "peerId");
		if (ids.isEmpty() && single != null && !single.isBlank()) {
			ids.add(single);
		}
		return ids;
	}

	private static String text(JsonNode data, String field) {
		if (data == null) {
			return null;
		}
		JsonNode node = data.get(field);
		return node == null || node.isNull() ? null : node.asText();
	}
}
