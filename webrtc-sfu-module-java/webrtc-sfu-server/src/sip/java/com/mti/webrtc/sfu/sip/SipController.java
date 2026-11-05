package com.mti.webrtc.sfu.sip;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** REST control of the SIP bridge, under the admin API key like the rest of {@code /api}. */
@RestController
@RequestMapping("/api")
@ConditionalOnProperty(prefix = "sfu.sip", name = "enabled", havingValue = "true")
public class SipController {

	private final SipBridgeService sip;

	public SipController(SipBridgeService sip) {
		this.sip = sip;
	}

	/** Body: {@code {number, follow?: peerId|"speaker", video?}}. */
	@PostMapping("/rooms/{roomId}/sip")
	public Map<String, Object> call(@PathVariable String roomId, @RequestBody Map<String, Object> body) {
		Object follow = body.get("follow");
		String target = follow == null || "speaker".equals(follow) ? null : follow.toString();
		Object video = body.get("video");
		return sip.call(roomId, (String) body.get("number"), target, video == null ? null : Boolean.valueOf(video.toString()));
	}

	@DeleteMapping("/sip/{peerId}")
	public Map<String, Object> hangup(@PathVariable String peerId) {
		sip.hangup(peerId);
		return Map.of("peerId", peerId);
	}

	@GetMapping("/sip")
	public Map<String, Object> status() {
		List<Map<String, Object>> calls = sip.list();
		return Map.of("status", sip.status(), "calls", calls);
	}
}
