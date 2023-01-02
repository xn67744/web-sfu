package dev.onvoid.webrtc.sfu.service;

import com.google.common.collect.Lists;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.sfu.model.NewContact;
import dev.onvoid.webrtc.sfu.net.EndPointClient;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import dev.onvoid.webrtc.demo.config.Configuration;

import java.util.*;
import java.util.concurrent.Executors;

@Service
@Slf4j
public class Client2PeerConnectionServiceImpl implements Client2PeerConnectionService {

    @Autowired
    private SignalHandle signalHandle;

    @Override
    public void setSdpOffer(String sClientId, String content) {
        EndPointClient client = signalHandle.getClientById(sClientId);
        if(null != client && null != client.getRecivePeerConnection()) {
            client.getRecivePeerConnection().setSessionDescription(new RTCSessionDescription(RTCSdpType.OFFER, content));
        }
    }

    @Override
    public void setSdpAnswer(String sClientId, String tClientId, String content) {
        EndPointClient client = signalHandle.getClientById(tClientId);
        if(null != client) {
            RTCSessionDescription answerDescription = new RTCSessionDescription(RTCSdpType.ANSWER, content);
            NewPeerConnectionClient peerConnectionClient = signalHandle.getSendPeerConnectionClient(sClientId, tClientId);
            if (null != peerConnectionClient) {
                peerConnectionClient.setSessionDescription(answerDescription);
            }
        }
    }

    @Override
    public void parseCandidate(String sClientId, String tClientId, RTCIceCandidate candidate, int type) {
        if(type == NewContact.PeerConnectionDirect.RECIVE.getType()) {
            EndPointClient client = signalHandle.getClientById(sClientId);
            client.getRecivePeerConnection().addIceCandidate(candidate);
        }else if(type == NewContact.PeerConnectionDirect.SEND.getType()){
            NewPeerConnectionClient peerConnectionClient = signalHandle.getSendPeerConnectionClient(sClientId, tClientId);
            if(null != peerConnectionClient){
                peerConnectionClient.removeAllIceCandidates();
                peerConnectionClient.addIceCandidate(candidate);
            }
        }
    }


    /**
     * 关闭pc
     * @param sClientId
     * @param tClientId
     * @param type
     */
    @Override
    public void closePeerConnection(String sClientId, String tClientId, int type){
        if(NewContact.PeerConnectionDirect.RECIVE.getType() == type){
            EndPointClient srcClient = signalHandle.getClientById(sClientId);
            srcClient.getRecivePeerConnection().close();
        }else if(NewContact.PeerConnectionDirect.SEND.getType() == type){
            EndPointClient tClient = signalHandle.getClientById(tClientId);
            if(null != tClient && !CollectionUtils.isEmpty(tClient.getSendPeerConnection())){
                Iterator<NewPeerConnectionClient> sendPeerConnections = tClient.getSendPeerConnection().iterator();
                while (sendPeerConnections.hasNext()){
                    NewPeerConnectionClient pc = sendPeerConnections.next();
                    if(StringUtils.isEmpty(sClientId)){
                        pc.close();
                        sendPeerConnections.remove();
                        continue;
                    }
                    if(pc.getNewContact().getSrcClientId().equals(sClientId)){
                        pc.getRTCPeerConnection().close();
                        sendPeerConnections.remove();
                    }
                }
            }
        }
    }


    @Override
    public void pullStream(String tUserId, List<String> srcUserIds) {
        EndPointClient tep = signalHandle.getClientById(tUserId);
        //建立连接
        for(EndPointClient sep : signalHandle.getClientByIds(srcUserIds)){
            for(NewPeerConnectionClient pc : tep.getSendPeerConnection()){
                if(pc.getNewContact().getSrcClientId().equals(sep.getRecivePeerConnection().getNewContact().getSrcClientId())){
                    peerConnectionTransaction(sep.getRecivePeerConnection(), pc);
                }
            }
        }
    }

    @Override
    public void pushStream(String sUserId, List<String> tUserIds) {
        if(CollectionUtils.isEmpty(tUserIds)) {
            EndPointClient sClient = signalHandle.getClientById(sUserId);
            List<EndPointClient> tClients = signalHandle.getClientByIds(tUserIds);
            for (EndPointClient client : tClients) {
                for(NewPeerConnectionClient spc : client.getSendPeerConnection()){
                    if(sClient.getClientId().equals(spc.getNewContact().getSrcClientId())){
                        peerConnectionTransaction(client.getRecivePeerConnection(), spc);
                    }
                }
            }
        }
    }


    @Override
    public void openTrack(String sClientId, String tClientId, String type){
        EndPointClient tclient = signalHandle.getClientById(tClientId);
        if(null == tclient){
            return;
        }
        NewPeerConnectionClient sendPeerConnection = tclient.getSendPeerConnection().stream()
                .filter(i -> i.getNewContact().getSrcClientId().equals(sClientId)).findFirst().orElse(null);
        for(RTCRtpSender sender : sendPeerConnection.getRTCPeerConnection().getSenders()){
            MediaStreamTrack localTrack = sender.getTrack();
            if (!localTrack.isEnabled()) {
                if (localTrack.getKind().equals(type)) {
                    localTrack.setEnabled(true);
                }
            }
        }
    }

    @Override
    public void closeTrack(String sClientId, String tClientId, String type){
        EndPointClient tclient = signalHandle.getClientById(tClientId);
        if(null == tclient){
            return;
        }
        NewPeerConnectionClient sendPeerConnection = tclient.getSendPeerConnection().stream()
                .filter(i -> i.getNewContact().getSrcClientId().equals(sClientId)).findFirst().orElse(null);
        for(RTCRtpSender sender : sendPeerConnection.getRTCPeerConnection().getSenders()){
            MediaStreamTrack localTrack = sender.getTrack();
            if (localTrack.isEnabled()) {
                if (localTrack.getKind().equals(type)) {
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
        for(RTCRtpSender sender : recPeerConnectionClient.getRTCPeerConnection().getSenders()){
            sendTrackIds.add(sender.getTrack().getId());
        }
        RTCRtpReceiver[] sources = sendPeerConnectionClient.getRTCPeerConnection().getReceivers();
        for(RTCRtpReceiver source : sources){
            String trackId = sendPeerConnectionClient.getNewContact().getSrcClientId()  + "@" +  source.getTrack().getId();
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


    @Override
    public void definition(String sClientId, String tClientId, int maxBitrate) {
        //EndPointClient sClient = signalHandle.getClientById(srcClientId);
//        EndPointClient tClient = signalHandle.getClientById(tClientId);
//        NewPeerConnectionClient localPeerConnectionClient = sClient.getSendPeerConnection();
//        RTCPeerConnection localPeerConnection = localPeerConnectionClient.getRTCPeerConnection();
//        RTCRtpReceiver[] sources = sclient.getRecivePeerConnection().getRTCPeerConnection().getReceivers();
        NewPeerConnectionClient tPeerConnection = signalHandle.getSendPeerConnectionClient(sClientId, tClientId);
        if(null == tPeerConnection){
            log.error("ednPointClinet:{0}, SendPeerConnectionClient:{1} is null",sClientId,tClientId);
        }
        for (RTCRtpReceiver source : tPeerConnection.getRTCPeerConnection().getReceivers()) {
            if (source.getTrack().getKind().equals("video")) {
                log.debug("======>" + source.getTrack().getId() + ";" + source.getTrack().getState() + ";" + source.getTrack().getKind() + ";" + source.getTrack().isEnabled());
                String trackId = sClientId + "@" + source.getTrack().getId();
                for (RTCRtpTransceiver transceiver : tPeerConnection.getRTCPeerConnection().getTransceivers()) {
                    if (transceiver.getSender().getTrack().getId().equals(source.getTrack().getId())) {
//                        for(RTCRtpCodecCapability rrcc : transceiver.getCodecPreferences()){
//                            log.debug(rrcc.toString());
//                        }
                        transceiver.stop();
                        log.info("======>" + transceiver.stopped());

                    }
                }
                RTCRtpTransceiverInit rtcRtpTransceiver = new RTCRtpTransceiverInit();
                rtcRtpTransceiver.streamIds = List.of(trackId);
                RTCRtpEncodingParameters encodingParameters = new RTCRtpEncodingParameters();
                //encodingParameters.scaleResolutionDownBy = Integer.valueOf(type).doubleValue();
                encodingParameters.maxBitrate = Integer.valueOf(maxBitrate);
                rtcRtpTransceiver.sendEncodings = Lists.newArrayList(encodingParameters);
                tPeerConnection.getRTCPeerConnection().addTransceiver(source.getTrack(), rtcRtpTransceiver);
            }

        }

        log.debug("====>RTCRtpTransceiver size :" + tPeerConnection.getRTCPeerConnection().getTransceivers().length);

        for (RTCRtpTransceiver transceiver : tPeerConnection.getRTCPeerConnection().getTransceivers()) {
            MediaStreamTrack track = transceiver.getSender().getTrack();
            if (null != track && !transceiver.stopped() && !transceiver.getDirection().equals(RTCRtpTransceiverDirection.STOPPED)) {
                log.debug("====>RTCRtpTransceiver sendtrack:" + track.getId() + ";" + track.getState() + ";" + track.getKind());
                transceiver.setDirection(RTCRtpTransceiverDirection.SEND_RECV);
                //break;
            }
        }
        //重新建立sdp
        tPeerConnection.initCall();
    }


    @Override
    public void createNewPeerConnectionClient(String sClientId, String tClientId, NewContact.PeerConnectionDirect type, String singleServerId) {
        if (NewContact.PeerConnectionDirect.RECIVE.equals(type)) {
            EndPointClient sClient = signalHandle.getClientById(sClientId);
            if (null == sClient) {
                sClient = new EndPointClient();
                sClient.setClientId(sClientId);
            }
            if (null == sClient.getRecivePeerConnection()) {
                sClient.setRecivePeerConnection(new NewPeerConnectionClient(new Configuration(),
                        new NewContact().setSrcClientId(sClientId).setType(NewContact.PeerConnectionDirect.RECIVE.getType()),
                        signalHandle,
                        Executors.newSingleThreadExecutor()));
            }
            //端放入到缓存
            Set<EndPointClient> clients = Optional.ofNullable(signalHandle.endPointClients.get(singleServerId)).orElse(new HashSet<>());
            clients.add(sClient);
            SignalHandle.endPointClients.put(singleServerId, clients);
        } else if (NewContact.PeerConnectionDirect.SEND.equals(type)) {
            EndPointClient tClient = signalHandle.getClientById(tClientId);
            if (null == tClient) {
                tClient = new EndPointClient();
                tClient.setClientId(tClientId);
            }
            NewPeerConnectionClient peerConnectionClient = null;
            if(!StringUtils.isEmpty(sClientId)) {
                peerConnectionClient = signalHandle.getSendPeerConnectionClient(sClientId, tClientId);
            }
            if (null == peerConnectionClient) {
                peerConnectionClient = new NewPeerConnectionClient(new Configuration(),
                        new NewContact().setSrcClientId(sClientId).setToClientId(tClientId).setType(NewContact.PeerConnectionDirect.SEND.getType()),
                        signalHandle,
                        Executors.newSingleThreadExecutor());
                if(!CollectionUtils.isEmpty(tClient.getSendPeerConnection())){
                    tClient.getSendPeerConnection().add(peerConnectionClient);
                }else{
                    tClient.setSendPeerConnection(Lists.newArrayList(peerConnectionClient));
                }
            }
            peerConnectionClient.createOffer();
            //端放入到缓存
            Set<EndPointClient> clients = Optional.ofNullable(signalHandle.endPointClients.get(singleServerId)).orElse(new HashSet<>());
            clients.add(tClient);
            SignalHandle.endPointClients.put(singleServerId, clients);
        }
    }


}
