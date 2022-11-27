package dev.onvoid.webrtc.sfu.service;

import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.demo.net.PeerConnectionClient;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.sfu.model.NewContact;
import dev.onvoid.webrtc.sfu.model.NewRTCIceCandidate;
import dev.onvoid.webrtc.sfu.net.EndPointClient;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionClient;
import dev.onvoid.webrtc.sfu.websocket.SignalHandle;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import javax.websocket.ClientEndpoint;
import java.util.List;

@Service
@Slf4j
public class Client2PeerConnectionServiceImpl implements Client2PeerConnectionService {

    @Autowired
    private SignalHandle signalHandle;

    @Override
    public void setSdpOffer(String sClientId, String content) {
        EndPointClient client = signalHandle.getClientByUserId(sClientId);
        if(null != client && null != client.getRecivePeerConnection()) {
            client.getRecivePeerConnection().setSessionDescription(new RTCSessionDescription(RTCSdpType.OFFER, content));
        }
    }

    @Override
    public void setSdpAnswer(String sClientId, String tClientId, String content) {
        EndPointClient client = signalHandle.getClientByUserId(tClientId);
        if(null != client) {
            RTCSessionDescription answerDescription = new RTCSessionDescription(RTCSdpType.ANSWER, content);
            NewPeerConnectionClient peerConnectionClient = signalHandle.getSendPeerConnectionClient(sClientId, tClientId);
            if (null != peerConnectionClient) {
                peerConnectionClient.setSessionDescription(answerDescription);
            }
        }
    }

    @Override
    public void parseCandidate(String sClientId, String tClientId, String content, int type) {
        JSONObject iceCandidate = JSONObject.parseObject(content);
        NewRTCIceCandidate candidate = new NewRTCIceCandidate(iceCandidate.getString("sdpMid"),iceCandidate.getInteger("sdpMLineIndex"),iceCandidate.getString("candidate"));
        if(type == NewContact.recive) {
            EndPointClient client = signalHandle.getClientByUserId(sClientId);
            client.getRecivePeerConnection().addIceCandidate(candidate);
        }else if(type == NewContact.send){
            NewPeerConnectionClient peerConnectionClient = signalHandle.getSendPeerConnectionClient(sClientId, tClientId);
            if(null != peerConnectionClient){
                peerConnectionClient.removeAllIceCandidates();
                peerConnectionClient.addIceCandidate(candidate);
            }
        }
    }



    /**
     * 关闭pc
     * @param userId
     * @param type
     */
    @Override
    public void closePeerConnection(String srcUserId, String tUserId, int type){
        if(1 == type){
            EndPointClient srcClient = signalHandle.getClientByUserId(srcUserId);
            srcClient.getRecivePeerConnection().close();
        }else if(2 == type){
            EndPointClient tClient = signalHandle.getClientByUserId(tUserId);
            if(null != tClient && !CollectionUtils.isEmpty(tClient.getSendPeerConnection())){
                for (NewPeerConnectionClient pc : tClient.getSendPeerConnection()){
                    if(StringUtils.isEmpty(srcUserId)){
                        pc.close();
                        continue;
                    }
                    if(pc.getNewContact().getToUserId().equals(tUserId)){
                        pc.getRTCPeerConnection().close();
                    }
                }
            }
        }
    }


    @Override
    public void pullStream(String tUserId, List<String> srcUserIds) {
        EndPointClient tep = signalHandle.getClientByUserId(tUserId);
        //建立连接
        for(EndPointClient sep : signalHandle.getClientByUserIds(srcUserIds)){
            for(NewPeerConnectionClient pc : tep.getSendPeerConnection()){
                if(pc.getNewContact().getSrcUserId().equals(sep.getRecivePeerConnection().getNewContact().getSrcUserId())){
                    peerConnectionTransaction(sep.getRecivePeerConnection(), pc);
                }
            }
        }
    }

    @Override
    public void pushStream(String sUserId, List<String> tUserIds) {
        if(CollectionUtils.isEmpty(tUserIds)) {
            EndPointClient sClient = signalHandle.getClientByUserId(sUserId);
            List<EndPointClient> tClients = signalHandle.getClientByUserIds(tUserIds);
            for (EndPointClient client : tClients) {
                for(NewPeerConnectionClient spc : client.getSendPeerConnection()){
                    if(sClient.getUserId().equals(spc.getNewContact().getSrcUserId())){
                        peerConnectionTransaction(client.getRecivePeerConnection(), spc);
                    }
                }
            }
        }
    }


    @Override
    public void openTrack(String tUserId, String srcUserId, int type){
        EndPointClient tclient = signalHandle.getClientByUserId(tUserId);
        if(null == tclient){
            return;
        }
        NewPeerConnectionClient sendPeerConnection = tclient.getSendPeerConnection().stream()
                .filter(i -> i.getNewContact().getSrcUserId().equals(srcUserId)).findFirst().orElse(null);
        for(RTCRtpSender sender : sendPeerConnection.getRTCPeerConnection().getSenders()){
            MediaStreamTrack localTrack = sender.getTrack();
            if (!localTrack.isEnabled()) {
                if (localTrack.getKind().equals("audio") && type == 1) {
                    localTrack.setEnabled(true);
                } else if (localTrack.getKind().equals("video") && type == 2) {
                    localTrack.setEnabled(true);
                }
            }
        }
    }

    @Override
    public void closeTrack(String tUserId, String srcUserId, int type){
        EndPointClient tclient = signalHandle.getClientByUserId(tUserId);
        if(null == tclient){
            return;
        }
        NewPeerConnectionClient sendPeerConnection = tclient.getSendPeerConnection().stream()
                .filter(i -> i.getNewContact().getSrcUserId().equals(srcUserId)).findFirst().orElse(null);
        for(RTCRtpSender sender : sendPeerConnection.getRTCPeerConnection().getSenders()){
            MediaStreamTrack localTrack = sender.getTrack();
            if (localTrack.isEnabled()) {
                if (localTrack.getKind().equals("audio") && type == 1) {
                    localTrack.setEnabled(false);
                } else if (localTrack.getKind().equals("video") && type == 2) {
                    localTrack.setEnabled(false);
                }
            }
        }
    }


    /**
     *
     * @param sendPeerConnectionClient 发送流的PC
     * @param recPeerConnectionClient  接收流的PC
     */
    private void peerConnectionTransaction(NewPeerConnectionClient sendPeerConnectionClient, NewPeerConnectionClient recPeerConnectionClient){
        List<String> sendTrackIds = Lists.newArrayList();
        for(RTCRtpSender sender : sendPeerConnectionClient.getRTCPeerConnection().getSenders()){
            sendTrackIds.add(sender.getTrack().getId());
        }
        RTCRtpReceiver[] sources = sendPeerConnectionClient.getRTCPeerConnection().getReceivers();
        for(RTCRtpReceiver source : sources){
            String trackId = sendPeerConnectionClient.getNewContact().getSrcUserId()  + "@" +  source.getTrack().getId();
            if(source.getTrack().isEnabled() && !sendTrackIds.contains(trackId)){
                log.debug("======>" + source.getTrack().getId() + ";" + source.getTrack().getState() + ";" + source.getTrack().getKind() + ";" + source.getTrack().isEnabled());
                recPeerConnectionClient.getRTCPeerConnection().addTrack(source.getTrack(), List.of(trackId));
            }
        }

        for (RTCRtpTransceiver transceiver : recPeerConnectionClient.getRTCPeerConnection().getTransceivers()) {
            MediaStreamTrack track = transceiver.getSender().getTrack();
            log.debug("====>RTCRtpTransceiver sendtrack:" + track.getId()+";"+ track.getState()+";"+ track.getKind());
            if (null != track) {
                transceiver.setDirection(RTCRtpTransceiverDirection.SEND_RECV);
                //break;
            }
        }
        //重新建立sdp
        recPeerConnectionClient.initCall();
    }




}
