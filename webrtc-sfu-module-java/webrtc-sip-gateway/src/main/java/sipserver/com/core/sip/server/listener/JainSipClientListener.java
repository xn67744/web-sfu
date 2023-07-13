package sipserver.com.core.sip.server.listener;

import sipserver.com.core.sip.parameter.param.RCClient;

// Interface the JainSipClient listener needs to implement, to get events from us
public interface JainSipClientListener {
    void onClientOpenedReply(String jobId, RCClient.ErrorCodes status, String text);  // on successful/unsuccessful register, onPrivateClientConnectorOpenedEvent

    void onClientErrorReply(String jobId, RCClient.ErrorCodes status, String text);  // mostly on unsuccessful register, onPrivateClientConnectorOpenErrorEvent

    void onClientClosedEvent(String jobId, RCClient.ErrorCodes status, String text);  // on successful unregister, onPrivateClientConnectorClosedEvent

    void onClientReconfigureReply(String jobId, RCClient.ErrorCodes status, String text);  // on successful register, onPrivateClientConnectorOpenedEvent

    void onClientConnectivityEvent(String jobId);

    void onClientMessageArrivedEvent(String jobId, String peer, String messageText);

    void onClientMessageReply(String jobId, RCClient.ErrorCodes status, String text);

    // Event to convey trying to Register, so that UI can convey that to user
    void onClientRegisteringEvent(String jobId);
}