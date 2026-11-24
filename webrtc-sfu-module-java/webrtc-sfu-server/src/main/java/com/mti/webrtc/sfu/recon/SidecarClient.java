package com.mti.webrtc.sfu.recon;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.room.SfuException;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Thin REST client for recon-sidecar. The sidecar exposes /v1/sessions (start/status/stop); the SFU
 * only ever calls it server-side, so the bearer token never reaches a browser.
 */
@Component
public class SidecarClient {

	private final HttpClient http;
	private final ObjectMapper mapper;
	private final SfuProperties.Reconstruction cfg;

	public SidecarClient(SfuProperties props, ObjectMapper mapper) {
		this.cfg = props.getReconstruction();
		this.mapper = mapper;
		// uvicorn (h11) speaks HTTP/1.1 only; the JDK default HTTP/2 h2c upgrade makes it drop the
		// POST body, which FastAPI then reports as a 422 "body: field required".
		this.http = HttpClient.newBuilder()
				.version(HttpClient.Version.HTTP_1_1)
				.connectTimeout(Duration.ofMillis(Math.max(1000, cfg.getTimeoutMs())))
				.build();
	}

	public Map<String, Object> start(String room, List<String> targets, String mode, boolean autoPin, String token,
			Map<String, Object> intrinsics, Map<String, Object> poses) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("room", room);
		body.put("sources", targets);
		if (!targets.isEmpty()) {
			body.put("target_peer_id", targets.get(0));
		}
		body.put("mode", mode == null ? "phone" : mode);
		body.put("publish", true);
		body.put("auto_pin", autoPin);
		if (intrinsics != null && !intrinsics.isEmpty()) {
			body.put("intrinsics", intrinsics);
		}
		if (poses != null && !poses.isEmpty()) {
			body.put("poses", poses);
		}
		return send("POST", "/v1/sessions", body, token);
	}

	public Map<String, Object> status(String sessionId, String token) {
		return send("GET", "/v1/sessions/" + sessionId, null, token);
	}

	public void stop(String sessionId, String token) {
		send("DELETE", "/v1/sessions/" + sessionId, null, token);
	}

	private Map<String, Object> send(String method, String path, Object body, String token) {
		try {
			HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base() + path))
					.timeout(Duration.ofMillis(Math.max(1000, cfg.getTimeoutMs())))
					.header("Accept", "application/json");
			if (token != null && !token.isBlank()) {
				builder.header("Authorization", "Bearer " + token);
			}
			if (body != null) {
				builder.header("Content-Type", "application/json");
				builder.method(method, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
			}
			else {
				builder.method(method, HttpRequest.BodyPublishers.noBody());
			}
			HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
			if (response.statusCode() >= 300) {
				throw new SfuException("RECONSTRUCTION",
						"sidecar " + method + " " + path + " -> " + response.statusCode() + ": " + response.body());
			}
			if (response.body() == null || response.body().isBlank()) {
				return Map.of();
			}
			return mapper.readValue(response.body(), new TypeReference<Map<String, Object>>() {
			});
		}
		catch (SfuException e) {
			throw e;
		}
		catch (Exception e) {
			throw new SfuException("RECONSTRUCTION", "sidecar unreachable: " + e.getMessage());
		}
	}

	private String base() {
		String url = cfg.getSidecarUrl() == null ? "" : cfg.getSidecarUrl().trim();
		return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
	}
}
