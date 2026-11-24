package com.mti.webrtc.sfu.api;

import com.mti.webrtc.sfu.auth.TokenService;
import com.mti.webrtc.sfu.interop.WhepService;
import com.mti.webrtc.sfu.interop.WhipService;
import com.mti.webrtc.sfu.room.SfuException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.concurrent.CompletableFuture;

@RestController
@CrossOrigin(origins = "*", exposedHeaders = {HttpHeaders.LOCATION})
public class WhipWhepController {

	private static final String SDP = "application/sdp";

	private final WhipService whip;
	private final WhepService whep;
	private final TokenService tokens;

	public WhipWhepController(WhipService whip, WhepService whep, TokenService tokens) {
		this.whip = whip;
		this.whep = whep;
		this.tokens = tokens;
	}

	/**
	 * @param meta optional comma separated metadata (k=v,k2=v2) exposed to other peers, e.g.
	 *             {@code kind=reconstruction,session=ab12cd34}. Used by the 3D sidecar.
	 */
	@PostMapping(path = "/whip/{room}", consumes = SDP)
	public CompletableFuture<ResponseEntity<String>> publish(@PathVariable String room,
			@RequestParam(required = false) String peerId, @RequestParam(required = false) String name,
			@RequestParam(required = false) String meta,
			@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth, @RequestBody String offer) {
		TokenService.Claims claims = tokens.verify(bearer(auth), room);
		if (!claims.can(TokenService.Permission.PUBLISH)) {
			throw SfuException.forbidden("missing permission: publish");
		}
		String id = claims.peerId() != null ? claims.peerId() : peerId;
		return whip.publish(room, id, name, parseMeta(meta), offer).thenApply(r -> ResponseEntity
				.created(URI.create("/whip/" + room + "/" + r.get("peerId")))
				.contentType(MediaType.parseMediaType(SDP))
				.body(r.get("sdp")));
	}

	@DeleteMapping("/whip/{room}/{peerId}")
	public ResponseEntity<Void> unpublish(@PathVariable String room, @PathVariable String peerId,
			@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
		tokens.verify(bearer(auth), room);
		whip.stop(room, peerId);
		return ResponseEntity.ok().build();
	}

	/** @param peerId publisher to watch; omitted = follow the active speaker. */
	@PostMapping(path = "/whep/{room}", consumes = SDP)
	public CompletableFuture<ResponseEntity<String>> view(@PathVariable String room,
			@RequestParam(required = false) String peerId,
			@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth, @RequestBody String offer) {
		TokenService.Claims claims = tokens.verify(bearer(auth), room);
		if (!claims.can(TokenService.Permission.SUBSCRIBE)) {
			throw SfuException.forbidden("missing permission: subscribe");
		}
		return whep.start(room, peerId, offer).thenApply(r -> ResponseEntity
				.created(URI.create("/whep/" + room + "/" + r.get("peerId")))
				.contentType(MediaType.parseMediaType(SDP))
				.body(r.get("sdp")));
	}

	@DeleteMapping("/whep/{room}/{peerId}")
	public ResponseEntity<Void> stopView(@PathVariable String room, @PathVariable String peerId,
			@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
		TokenService.Claims claims = tokens.verify(bearer(auth), room);
		if (!claims.can(TokenService.Permission.SUBSCRIBE)) {
			throw SfuException.forbidden("missing permission: subscribe");
		}
		whep.stop(peerId);
		return ResponseEntity.ok().build();
	}

	/** Trickle and ICE restart over PATCH are not offered; clients fall back to full-SDP exchange. */
	@PatchMapping({"/whip/{room}/{peerId}", "/whep/{room}/{peerId}"})
	public ResponseEntity<Void> patch() {
		return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).build();
	}

	/** Parses "kind=reconstruction,session=ab12" into a metadata map; blanks/duplicates are ignored. */
	static java.util.Map<String, Object> parseMeta(String meta) {
		if (meta == null || meta.isBlank()) {
			return java.util.Map.of();
		}
		java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
		for (String pair : meta.split(",")) {
			int eq = pair.indexOf('=');
			if (eq <= 0) {
				continue;
			}
			String key = pair.substring(0, eq).trim();
			String value = pair.substring(eq + 1).trim();
			if (!key.isEmpty()) {
				out.put(key, value);
			}
		}
		return out;
	}

	private static String bearer(String header) {
		if (header == null) {
			return null;
		}
		return header.regionMatches(true, 0, "Bearer ", 0, 7) ? header.substring(7).trim() : header.trim();
	}
}
