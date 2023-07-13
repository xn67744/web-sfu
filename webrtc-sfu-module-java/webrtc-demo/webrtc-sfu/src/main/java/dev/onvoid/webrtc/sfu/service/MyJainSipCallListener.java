package dev.onvoid.webrtc.sfu.service;

import dev.onvoid.webrtc.RTCIceCandidate;
import dev.onvoid.webrtc.sfu.model.NewContact;
import dev.onvoid.webrtc.sfu.model.SdpRTCIceCandidate;
import dev.onvoid.webrtc.sfu.utils.SipUtils;
import lombok.extern.slf4j.Slf4j;
import sipserver.com.core.sip.parameter.param.RCClient;
import sipserver.com.core.sip.server.listener.JainSipCallListener;

import java.util.HashMap;

@Slf4j
public class MyJainSipCallListener implements JainSipCallListener {


    private Client2PeerConnectionService client2PeerConnectionService;

    public MyJainSipCallListener() {

    }

    public MyJainSipCallListener(Client2PeerConnectionService client2PeerConnectionService){
        this.client2PeerConnectionService = client2PeerConnectionService;
    }


    @Override
    public void onCallOutgoingPeerRingingEvent(String jobId) {
    }

    @Override
    public void onCallOutgoingConnectedEvent(String jobId, String sdpAnswer, HashMap<String, String> customHeaders) {
        if(null == client2PeerConnectionService){
            log.error("client2PeerConnectionService is null");
        }else{
            SdpRTCIceCandidate sdpIce = SipUtils.extractCandidates(sdpAnswer);

            client2PeerConnectionService.setSdpAnswer("1","1012", sdpIce.getSdp());

//            client2PeerConnectionService.setSdpAnswer("1","1012", sdpIce.getSdp());
//            client2PeerConnectionService.createNewPeerConnectionClient("1012", "1", NewContact.PeerConnectionDirect.RECIVE, "fs");
//            try {
//                Thread.sleep(500);
//            } catch (InterruptedException e) {
//                e.printStackTrace();
//            }
//
            if(null != sdpIce.getCandidateList()) {
                for (RTCIceCandidate rtcIceCandidate : sdpIce.getCandidateList()) {
                    client2PeerConnectionService.parseCandidate("1", "1012", rtcIceCandidate, NewContact.PeerConnectionDirect.RECIVE.getType());
                }
            }
        }
    }

    @Override
    public void onCallIncomingConnectedEvent(String jobId) {

    }

    @Override
    public void onCallLocalDisconnectedEvent(String jobId) {

    }

    @Override
    public void onCallPeerDisconnectedEvent(String jobId) {

    }

    @Override
    public void onCallIncomingCanceledEvent(String jobId) {

    }

    @Override
    public void onCallIgnoredEvent(String jobId) {

    }

    @Override
    public void onCallErrorEvent(String jobId, RCClient.ErrorCodes status, String text) {

    }

    @Override
    public void onCallArrivedEvent(String jobId, String peer, String sdpOffer, HashMap<String, String> customHeaders) {

    }

    @Override
    public void onCallDigitsEvent(String jobId, RCClient.ErrorCodes status, String text) {

    }
}
