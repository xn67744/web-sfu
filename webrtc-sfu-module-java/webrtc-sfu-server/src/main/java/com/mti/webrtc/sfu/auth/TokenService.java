package com.mti.webrtc.sfu.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.room.SfuException;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;

/**
 * Join tokens: base64url(JSON claims) + "." + base64url(HMAC-SHA256). The business backend mints them (REST API
 * or the same algorithm in its own code) and hands them to clients, so the SFU never needs the user database.
 */
@Service
public class TokenService {

	public static final Set<String> ALL = Set.of(Permission.PUBLISH, Permission.SUBSCRIBE, Permission.RECORD,
			Permission.INGEST, Permission.RECONSTRUCT, Permission.ADMIN);

	public static final class Permission {
		public static final String PUBLISH = "publish";
		public static final String SUBSCRIBE = "subscribe";
		public static final String RECORD = "record";
		public static final String INGEST = "ingest";
		/** May start/stop 3D reconstruction sessions (usually the room host or an operator). */
		public static final String RECONSTRUCT = "reconstruct";
		public static final String ADMIN = "admin";

		private Permission() {
		}
	}

	/** room/peer null means any. */
	public record Claims(String room, String peerId, Set<String> permissions, long expiresAt) {
		public boolean can(String permission) {
			return permissions.contains(permission) || permissions.contains(Permission.ADMIN);
		}
	}

	private final SfuProperties.Auth cfg;
	private final ObjectMapper mapper;

	public TokenService(SfuProperties props, ObjectMapper mapper) {
		this.cfg = props.getAuth();
		this.mapper = mapper;
	}

	public boolean isEnabled() {
		return !cfg.getSecret().isBlank();
	}

	public String create(String room, String peerId, Collection<String> permissions, Duration ttl) {
		if (!isEnabled()) {
			throw new SfuException("AUTH_DISABLED", "sfu.auth.secret is not configured");
		}
		Map<String, Object> claims = new LinkedHashMap<>();
		claims.put("room", room);
		claims.put("peer", peerId);
		claims.put("perm", permissions == null || permissions.isEmpty()
				? List.of(Permission.PUBLISH, Permission.SUBSCRIBE) : new ArrayList<>(permissions));
		claims.put("exp", System.currentTimeMillis() / 1000 + (ttl == null ? cfg.getTokenTtl() : ttl).toSeconds());
		try {
			String payload = b64(mapper.writeValueAsBytes(claims));
			return payload + "." + b64(sign(payload));
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/** Verifies a token for joining the given room; returns full permissions when auth is disabled. */
	public Claims verify(String token, String room) {
		if (!isEnabled()) {
			return new Claims(null, null, ALL, Long.MAX_VALUE);
		}
		if (token == null || token.isBlank()) {
			throw SfuException.forbidden("token required");
		}
		int dot = token.indexOf('.');
		if (dot <= 0) {
			throw SfuException.forbidden("malformed token");
		}
		String payload = token.substring(0, dot);
		byte[] sig;
		try {
			sig = Base64.getUrlDecoder().decode(token.substring(dot + 1));
		}
		catch (IllegalArgumentException e) {
			throw SfuException.forbidden("malformed token");
		}
		if (!MessageDigest.isEqual(sig, sign(payload))) {
			throw SfuException.forbidden("invalid token signature");
		}
		try {
			@SuppressWarnings("unchecked")
			Map<String, Object> m = mapper.readValue(Base64.getUrlDecoder().decode(payload), Map.class);
			long exp = ((Number) m.getOrDefault("exp", 0)).longValue();
			if (exp * 1000 < System.currentTimeMillis()) {
				throw SfuException.forbidden("token expired");
			}
			String tokenRoom = (String) m.get("room");
			if (tokenRoom != null && !tokenRoom.equals("*") && !tokenRoom.equals(room)) {
				throw SfuException.forbidden("token not valid for room " + room);
			}
			@SuppressWarnings("unchecked")
			Collection<String> perms = (Collection<String>) m.getOrDefault("perm", List.of());
			return new Claims(tokenRoom, (String) m.get("peer"), Set.copyOf(perms), exp);
		}
		catch (SfuException e) {
			throw e;
		}
		catch (Exception e) {
			throw SfuException.forbidden("malformed token");
		}
	}

	private byte[] sign(String payload) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(cfg.getSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			return mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII));
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static String b64(byte[] data) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
	}
}
