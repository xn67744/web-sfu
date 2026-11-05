package com.mti.webrtc.sfu.signaling;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mti.webrtc.sfu.auth.TokenService;
import com.mti.webrtc.sfu.room.Peer;
import com.mti.webrtc.sfu.room.PeerTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

import java.util.LinkedHashMap;
import java.util.Map;

/** One signaling WebSocket. Sends are thread-safe and buffered, so a slow client never blocks the server. */
public final class WsConnection implements PeerTransport {

	private static final Logger LOG = LoggerFactory.getLogger(WsConnection.class);

	private final WebSocketSession session;
	private final ObjectMapper mapper;
	private volatile long lastSeen = System.currentTimeMillis();
	volatile Peer peer;
	volatile TokenService.Claims claims;

	WsConnection(WebSocketSession session, ObjectMapper mapper) {
		this.session = new ConcurrentWebSocketSessionDecorator(session, 10_000, 1024 * 1024);
		this.mapper = mapper;
	}

	@Override
	public void send(String method, Object data) {
		Map<String, Object> msg = new LinkedHashMap<>();
		msg.put("method", method);
		msg.put("data", data);
		write(msg);
	}

	void respond(Object id, Object data) {
		Map<String, Object> msg = new LinkedHashMap<>();
		msg.put("id", id);
		msg.put("ok", true);
		msg.put("data", data);
		write(msg);
	}

	void error(Object id, String code, String message) {
		Map<String, Object> msg = new LinkedHashMap<>();
		msg.put("id", id);
		msg.put("ok", false);
		msg.put("error", Map.of("code", code, "message", message == null ? code : message));
		write(msg);
	}

	private void write(Object msg) {
		if (!session.isOpen()) {
			return;
		}
		try {
			session.sendMessage(new TextMessage(mapper.writeValueAsString(msg)));
		}
		catch (Exception e) {
			LOG.debug("WebSocket {} send failed: {}", session.getId(), e.toString());
		}
	}

	@Override
	public void close(String reason) {
		try {
			if (session.isOpen()) {
				session.close(new CloseStatus(4000, reason == null ? "" : reason.substring(0, Math.min(reason.length(), 100))));
			}
		}
		catch (Exception e) {
			LOG.debug("WebSocket {} close failed: {}", session.getId(), e.toString());
		}
	}

	@Override
	public boolean isOpen() {
		return session.isOpen();
	}

	@Override
	public long lastSeen() {
		return lastSeen;
	}

	void touch() {
		lastSeen = System.currentTimeMillis();
	}

	String id() {
		return session.getId();
	}

	String remoteAddress() {
		return session.getRemoteAddress() == null ? "?" : session.getRemoteAddress().toString();
	}
}
