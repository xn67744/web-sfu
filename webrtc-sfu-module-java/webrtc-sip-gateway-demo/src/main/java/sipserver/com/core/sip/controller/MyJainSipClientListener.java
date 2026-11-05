package sipserver.com.core.sip.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sipserver.com.core.sip.parameter.param.RCClient;
import sipserver.com.core.sip.server.listener.JainSipClientListener;

/** Demo-only logging listener for client lifecycle / register events. */
public class MyJainSipClientListener implements JainSipClientListener {

	private static final Logger log = LoggerFactory.getLogger(MyJainSipClientListener.class);

	@Override
	public void onClientOpenedReply(String jobId, RCClient.ErrorCodes status, String text) {
		log.info("onClientOpenedReply jobId={} status={} text={}", jobId, status, text);
	}

	@Override
	public void onClientErrorReply(String jobId, RCClient.ErrorCodes status, String text) {
		log.warn("onClientErrorReply jobId={} status={} text={}", jobId, status, text);
	}

	@Override
	public void onClientClosedEvent(String jobId, RCClient.ErrorCodes status, String text) {
		log.info("onClientClosedEvent jobId={} status={} text={}", jobId, status, text);
	}

	@Override
	public void onClientReconfigureReply(String jobId, RCClient.ErrorCodes status, String text) {
		log.info("onClientReconfigureReply jobId={} status={} text={}", jobId, status, text);
	}

	@Override
	public void onClientConnectivityEvent(String jobId) {
		log.info("onClientConnectivityEvent jobId={}", jobId);
	}

	@Override
	public void onClientMessageArrivedEvent(String jobId, String peer, String messageText) {
		log.info("onClientMessageArrivedEvent jobId={} peer={} text={}", jobId, peer, messageText);
	}

	@Override
	public void onClientMessageReply(String jobId, RCClient.ErrorCodes status, String text) {
		log.info("onClientMessageReply jobId={} status={} text={}", jobId, status, text);
	}

	@Override
	public void onClientRegisteringEvent(String jobId) {
		log.info("onClientRegisteringEvent jobId={}", jobId);
	}
}
