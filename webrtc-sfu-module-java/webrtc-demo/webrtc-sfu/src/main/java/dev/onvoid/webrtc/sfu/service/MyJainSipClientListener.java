package dev.onvoid.webrtc.sfu.service;

import lombok.extern.slf4j.Slf4j;
import sipserver.com.core.sip.parameter.param.RCClient;
import sipserver.com.core.sip.server.listener.JainSipClientListener;

@Slf4j
public class MyJainSipClientListener implements JainSipClientListener {

    @Override
    public void onClientOpenedReply(String jobId, RCClient.ErrorCodes status, String text) {
        log.info("onClientOpenedReply jobId:" + jobId + " status:" +  " errorcodes:" + status + " text:" + text + " threadId:" + Thread.currentThread().getId());
    }

    @Override
    public void onClientErrorReply(String jobId, RCClient.ErrorCodes status, String text) {
        log.info("onClientErrorReply jobId:" + jobId + " status:" +  " errorcodes:" + status + " text:" + text);
    }

    @Override
    public void onClientClosedEvent(String jobId, RCClient.ErrorCodes status, String text) {
        log.info("onClientClosedEvent jobId:" + jobId + " errorcodes:" + status + " text:" + text);
    }

    @Override
    public void onClientReconfigureReply(String jobId, RCClient.ErrorCodes status, String text) {
        log.info("onClientReconfigureReply jobId:" + jobId + " status:" +  " errorcodes:" + status + " text:" + text);
    }

    @Override
    public void onClientConnectivityEvent(String jobId) {
        log.info("onClientConnectivityEvent jobId:" + jobId);
    }

    @Override
    public void onClientMessageArrivedEvent(String jobId, String peer, String messageText) {
        log.info("onClientMessageArrivedEvent jobId:" + jobId + " peer:" + peer + " message:" + messageText);
    }

    @Override
    public void onClientMessageReply(String jobId, RCClient.ErrorCodes status, String text) {
        log.info("onClientMessageReply jobId:" + jobId + " errorCodes:" + status + " text:" + text);
    }

    @Override
    public void onClientRegisteringEvent(String jobId) {
        log.info("onClientRegisteringEvent jobId:" + jobId);
    }
}
