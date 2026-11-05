package sipserver.com.core.sip.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sipserver.com.core.sip.parameter.param.RCClient;
import sipserver.com.core.sip.server.listener.JainSipCallListener;

import java.util.HashMap;

/** Demo-only logging listener for call events (no media handling). */
public class MyJainSipCallListener implements JainSipCallListener {

	private static final Logger log = LoggerFactory.getLogger(MyJainSipCallListener.class);

	@Override
	public void onCallOutgoingPeerRingingEvent(String jobId) {
		log.info("onCallOutgoingPeerRingingEvent jobId={}", jobId);
	}

	@Override
	public void onCallOutgoingConnectedEvent(String jobId, String sdpAnswer, HashMap<String, String> customHeaders) {
		log.info("onCallOutgoingConnectedEvent jobId={} sdpAnswerLen={}", jobId,
				sdpAnswer == null ? 0 : sdpAnswer.length());
	}

	@Override
	public void onCallIncomingConnectedEvent(String jobId) {
		log.info("onCallIncomingConnectedEvent jobId={}", jobId);
	}

	@Override
	public void onCallLocalDisconnectedEvent(String jobId) {
		log.info("onCallLocalDisconnectedEvent jobId={}", jobId);
	}

	@Override
	public void onCallPeerDisconnectedEvent(String jobId) {
		log.info("onCallPeerDisconnectedEvent jobId={}", jobId);
	}

	@Override
	public void onCallIncomingCanceledEvent(String jobId) {
		log.info("onCallIncomingCanceledEvent jobId={}", jobId);
	}

	@Override
	public void onCallIgnoredEvent(String jobId) {
		log.info("onCallIgnoredEvent jobId={}", jobId);
	}

	@Override
	public void onCallErrorEvent(String jobId, RCClient.ErrorCodes status, String text) {
		log.warn("onCallErrorEvent jobId={} status={} text={}", jobId, status, text);
	}

	@Override
	public void onCallArrivedEvent(String jobId, String peer, String sdpOffer, HashMap<String, String> customHeaders) {
		log.info("onCallArrivedEvent jobId={} peer={} sdpOfferLen={}", jobId, peer,
				sdpOffer == null ? 0 : sdpOffer.length());
	}

	@Override
	public void onCallDigitsEvent(String jobId, RCClient.ErrorCodes status, String text) {
		log.info("onCallDigitsEvent jobId={} status={} text={}", jobId, status, text);
	}
}
