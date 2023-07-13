package sipserver.com.core.sip.server.listener;

import sipserver.com.core.sip.parameter.param.RCClient;

import java.util.HashMap;

public interface JainSipCallListener {
    void onCallOutgoingPeerRingingEvent(String jobId);

    void onCallOutgoingConnectedEvent(String jobId, String sdpAnswer, HashMap<String, String> customHeaders);

    void onCallIncomingConnectedEvent(String jobId);

    void onCallLocalDisconnectedEvent(String jobId);

    void onCallPeerDisconnectedEvent(String jobId);

    // cancel was received and answered
    void onCallIncomingCanceledEvent(String jobId);

    // TODO: for when we implement call ignore functionality
    // we ignored the call
    void onCallIgnoredEvent(String jobId);

    void onCallErrorEvent(String jobId, RCClient.ErrorCodes status, String text);

    void onCallArrivedEvent(String jobId, String peer, String sdpOffer, HashMap<String, String> customHeaders);

    void onCallDigitsEvent(String jobId, RCClient.ErrorCodes status, String text);
}