package com.mti.webrtc.sfu.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.mti.webrtc.sfu.auth.TokenService;
import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.room.Peer;
import com.mti.webrtc.sfu.room.SfuException;
import com.mti.webrtc.sfu.signaling.SignalingExtension;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** {@code setTranslation { peerId, sourceLang: zh|en|off, targetLang? }} */
@Component
public class TranslationSignaling implements SignalingExtension {

	private final TranslationService translation;
	private final SfuProperties props;

	public TranslationSignaling(TranslationService translation, SfuProperties props) {
		this.translation = translation;
		this.props = props;
	}

	@Override
	public Map<String, Method> methods() {
		return Map.of("setTranslation", this::setTranslation);
	}

	@Override
	public Map<String, Object> features() {
		return Map.of("translation", props.getTranslation().isEnabled(),
				"translationLanguages", java.util.List.of("zh", "en"));
	}

	private CompletableFuture<?> setTranslation(Peer peer, TokenService.Claims claims, JsonNode data) {
		String publisher = data.path("peerId").asText("");
		if (publisher.isBlank()) {
			return CompletableFuture.failedFuture(SfuException.badRequest("peerId required"));
		}
		String source = data.path("sourceLang").asText("off");
		String target = data.path("targetLang").asText("");
		return translation.set(peer, publisher, source, target);
	}
}
