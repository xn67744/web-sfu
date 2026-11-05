package com.mti.webrtc.sfu.signaling;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mti.webrtc.sfu.room.SfuException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

@Component
public class SignalingHandler extends TextWebSocketHandler {

	private static final Logger LOG = LoggerFactory.getLogger(SignalingHandler.class);
	private static final String CONN = "sfu.connection";

	private final SignalingService service;
	private final ObjectMapper mapper;

	public SignalingHandler(SignalingService service, ObjectMapper mapper) {
		this.service = service;
		this.mapper = mapper;
	}

	@Override
	public void afterConnectionEstablished(WebSocketSession session) {
		WsConnection conn = new WsConnection(session, mapper);
		session.getAttributes().put(CONN, conn);
		LOG.debug("WebSocket {} opened from {}", conn.id(), conn.remoteAddress());
	}

	@Override
	protected void handleTextMessage(WebSocketSession session, TextMessage message) {
		WsConnection conn = (WsConnection) session.getAttributes().get(CONN);
		conn.touch();
		JsonNode msg;
		try {
			msg = mapper.readTree(message.getPayload());
		}
		catch (Exception e) {
			conn.error(null, "BAD_REQUEST", "invalid JSON");
			return;
		}
		JsonNode idNode = msg.get("id");
		Object id = idNode == null || idNode.isNull() ? null : idNode.isNumber() ? idNode.numberValue() : idNode.asText();
		String method = msg.path("method").asText("");
		JsonNode data = msg.has("data") ? msg.get("data") : mapper.createObjectNode();

		CompletableFuture<?> result;
		try {
			result = service.handle(conn, method, data);
		}
		catch (Throwable t) {
			result = CompletableFuture.failedFuture(t);
		}
		result.whenComplete((value, error) -> {
			if (error == null) {
				if (id != null) {
					conn.respond(id, value);
				}
				return;
			}
			Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
			if (cause instanceof SfuException e) {
				LOG.debug("[{}] {} rejected: {}", conn.id(), method, e.getMessage());
				conn.error(id, e.code(), e.getMessage());
			}
			else {
				LOG.warn("[{}] {} failed", conn.id(), method, cause);
				conn.error(id, "INTERNAL", cause.getMessage());
			}
		});
	}

	@Override
	public void handleTransportError(WebSocketSession session, Throwable exception) {
		LOG.debug("WebSocket {} transport error: {}", session.getId(), exception.toString());
	}

	@Override
	public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
		WsConnection conn = (WsConnection) session.getAttributes().get(CONN);
		if (conn != null) {
			LOG.debug("WebSocket {} closed: {}", conn.id(), status);
			service.onClose(conn);
		}
	}
}
