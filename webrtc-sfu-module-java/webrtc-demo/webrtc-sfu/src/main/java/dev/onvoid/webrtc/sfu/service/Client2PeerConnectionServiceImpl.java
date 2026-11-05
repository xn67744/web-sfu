package dev.onvoid.webrtc.sfu.service;

import com.google.common.collect.Lists;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.demo.config.Configuration;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.media.video.VideoTrack;
import dev.onvoid.webrtc.media.video.CustomVideoSource;
import dev.onvoid.webrtc.sfu.WebrtcSfuApplication;
import dev.onvoid.webrtc.sfu.model.NewContact;
import dev.onvoid.webrtc.sfu.net.EndPointClient;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionClient;
import dev.onvoid.webrtc.sfu.utils.MP4TrackSender;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import sipserver.com.core.sip.parameter.param.RCConnection;

import java.io.IOException;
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
            NewPeerConnectionClient peerConnectionClient = signalHandle.getSendPeerConnectionClient(sClientId, tClientId);
            if (null != peerConnectionClient) {
                peerConnectionClient.setSessionDescription(new RTCSessionDescription(RTCSdpType.ANSWER, content));
            }
        }
    }

    @Override
    public void parseCandidate(String sClientId, String tClientId, RTCIceCandidate candidate, int type) {
        if(type == NewContact.PeerConnectionDirect.RECIVE.getType()) {
            EndPointClient client = signalHandle.getClientById(sClientId);
            client.getRecivePeerConnection().addIceCandidate(candidate);
        } else if(type == NewContact.PeerConnectionDirect.SEND.getType()){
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
        }else if(NewContact.PeerConnectionDirect.SEND.getType() == type) {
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
        if(!CollectionUtils.isEmpty(tUserIds)) {
            EndPointClient sClient = signalHandle.getClientById(sUserId);
            List<EndPointClient> tClients = signalHandle.getClientByIds(tUserIds);
            for (EndPointClient client : tClients) {
                for(NewPeerConnectionClient spc : client.getSendPeerConnection()){
                    if(sClient.getClientId().equals(spc.getNewContact().getSrcClientId())){
                        peerConnectionTransaction(sClient.getRecivePeerConnection(), spc);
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
                log.debug("======>" + source.getTrack ().getId() + ";" + source.getTrack().getState() + ";" + source.getTrack().getKind() + ";" + source.getTrack().isEnabled());
//                if(source.getTrack().getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)){
//                    sendPeerConnectionClient.getPeerConnectionFactory().createVideoTrack();
//                    VideoTrack = source.getTrack();
//                }else if(source.getTrack().getKind().equals(MediaStreamTrack.AUDIO_TRACK_KIND)){
//                    source.getTrack(), List.of(trackId)
//                }
                recPeerConnectionClient.getRTCPeerConnection().addTrack(source.getTrack(), List.of(trackId));
            }
        }

        for (RTCRtpTransceiver transceiver : recPeerConnectionClient.getRTCPeerConnection().getTransceivers()) {
            MediaStreamTrack track = transceiver.getSender().getTrack();
            log.debug("====>RTCRtpTransceiver sendtrack:" + track.getId()+";"+ track.getState()+";"+ track.getKind());
            if (null != track) {
                transceiver.setDirection(RTCRtpTransceiverDirection.SEND_ONLY);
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
            if(!StringUtils.isEmpty(singleServerId)) {//这个判断是针对于非websocket请求,如与智翎设备对接
                Set<EndPointClient> clients = Optional.ofNullable(signalHandle.endPointClients.get(singleServerId)).orElse(new HashSet<>());
                clients.add(sClient);
                SignalHandle.endPointClients.put(singleServerId, clients);
            }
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
            if(!StringUtils.isEmpty(singleServerId) && CollectionUtils.isEmpty(signalHandle.endPointClients.get(singleServerId))) {//这个判断是针对于非websocket请求,如与智翎设备对接
                //Set<EndPointClient> clients = Optional.ofNullable().orElse(new HashSet<>());
                Set<EndPointClient> tClients = new HashSet<>();
                tClients.add(tClient);
                SignalHandle.endPointClients.put(singleServerId, tClients);
            }
        }
    }



    @Override
    public void createNoOfferPeerConnectionClient(String sClientId, String tClientId, NewContact.PeerConnectionDirect type, String singleServerId) {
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
            if(!StringUtils.isEmpty(singleServerId)) {//这个判断是针对于非websocket请求,如与智翎设备对接
                Set<EndPointClient> clients = Optional.ofNullable(signalHandle.endPointClients.get(singleServerId)).orElse(new HashSet<>());
                clients.add(sClient);
                SignalHandle.endPointClients.put(singleServerId, clients);
            }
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
                } else {
                    tClient.setSendPeerConnection(Lists.newArrayList(peerConnectionClient));
                }
            }
            //端放入到缓存
            if(!StringUtils.isEmpty(singleServerId) && CollectionUtils.isEmpty(signalHandle.endPointClients.get(singleServerId))) {//这个判断是针对于非websocket请求,如与智翎设备对接
                //Set<EndPointClient> clients = Optional.ofNullable().orElse(new HashSet<>());
                Set<EndPointClient> tClients = new HashSet<>();
                tClients.add(tClient);
                SignalHandle.endPointClients.put(singleServerId, tClients);
            }
        }
    }


    @Override
    public void createNewPeerConnectionClient(String sClientId, String tClientId, NewContact.PeerConnectionDirect type, String singleServerId, int model) {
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
            if(!StringUtils.isEmpty(singleServerId)) {//这个判断是针对于非websocket请求,如与智翎设备对接
                Set<EndPointClient> clients = Optional.ofNullable(signalHandle.endPointClients.get(singleServerId)).orElse(new HashSet<>());
                clients.add(sClient);
                SignalHandle.endPointClients.put(singleServerId, clients);
            }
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
            if(model == 1){
//                EndPointClient client = signalHandle.getClientById(sClientId);
//                RTCSessionDescription description = client.getRecivePeerConnection().getRTCPeerConnection().getRemoteDescription();
//
////                RTCSessionDescription newDescription = new RTCSessionDescription(RTCSdpType.OFFER, "v=0\r\no=- 3401562224001339353 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\na=group:BUNDLE 0 1\r\na=extmap-allow-mixed\r\na=msid-semantic: WMS HpiKrq77ZwGJrPPHOcrMv8aYyo1kNAX7AZdk\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111 63 103 104 9 0 8 106 105 13 110 112 113 126\r\nc=IN IP4 0.0.0.0\r\na=rtcp:9 IN IP4 0.0.0.0\r\na=ice-ufrag:gndO\r\na=ice-pwd:FzCyw1Tp6hHuRMtoIhlLkZun\r\na=ice-options:trickle\r\na=fingerprint:sha-256 B9:BD:8C:A5:98:23:AF:9E:05:17:C4:20:B8:87:75:4B:93:D0:57:7E:EC:69:E9:BD:B6:F3:3D:84:58:14:AA:31\r\na=setup:actpass\r\na=mid:0\r\na=extmap:1 urn:ietf:params:rtp-hdrext:ssrc-audio-level\r\na=extmap:2 http://www.webrtc.org/experiments/rtp-hdrext/abs-send-time\r\na=extmap:3 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01\r\na=extmap:4 urn:ietf:params:rtp-hdrext:sdes:mid\r\na=sendonly\r\na=msid:HpiKrq77ZwGJrPPHOcrMv8aYyo1kNAX7AZdk 2544a362-70bf-41ea-a021-c000d828c5ab\r\na=rtcp-mux\r\na=rtpmap:111 opus/48000/2\r\na=rtcp-fb:111 transport-cc\r\na=fmtp:111 minptime=10;useinbandfec=1\r\na=rtpmap:63 red/48000/2\r\na=fmtp:63 111/111\r\na=rtpmap:103 ISAC/16000\r\na=rtpmap:104 ISAC/32000\r\na=rtpmap:9 G722/8000\r\na=rtpmap:0 PCMU/8000\r\na=rtpmap:8 PCMA/8000\r\na=rtpmap:106 CN/32000\r\na=rtpmap:105 CN/16000\r\na=rtpmap:13 CN/8000\r\na=rtpmap:110 telephone-event/48000\r\na=rtpmap:112 telephone-event/32000\r\na=rtpmap:113 telephone-event/16000\r\na=rtpmap:126 telephone-event/8000\r\nm=video 9 UDP/TLS/RTP/SAVPF 96 97 102 122 127 121 125 107 108 109 124 120 39 40 45 46 98 99 100 101 123 119 114 115 116\r\nc=IN IP4 0.0.0.0\r\na=rtcp:9 IN IP4 0.0.0.0\r\na=ice-ufrag:gndO\r\na=ice-pwd:FzCyw1Tp6hHuRMtoIhlLkZun\r\na=ice-options:trickle\r\na=fingerprint:sha-256 B9:BD:8C:A5:98:23:AF:9E:05:17:C4:20:B8:87:75:4B:93:D0:57:7E:EC:69:E9:BD:B6:F3:3D:84:58:14:AA:31\r\na=setup:actpass\r\na=mid:1\r\na=extmap:14 urn:ietf:params:rtp-hdrext:toffset\r\na=extmap:2 http://www.webrtc.org/experiments/rtp-hdrext/abs-send-time\r\na=extmap:13 urn:3gpp:video-orientation\r\na=extmap:3 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01\r\na=extmap:5 http://www.webrtc.org/experiments/rtp-hdrext/playout-delay\r\na=extmap:6 http://www.webrtc.org/experiments/rtp-hdrext/video-content-type\r\na=extmap:7 http://www.webrtc.org/experiments/rtp-hdrext/video-timing\r\na=extmap:8 http://www.webrtc.org/experiments/rtp-hdrext/color-space\r\na=extmap:4 urn:ietf:params:rtp-hdrext:sdes:mid\r\na=extmap:10 urn:ietf:params:rtp-hdrext:sdes:rtp-stream-id\r\na=extmap:11 urn:ietf:params:rtp-hdrext:sdes:repaired-rtp-stream-id\r\na=sendonly\r\na=msid:HpiKrq77ZwGJrPPHOcrMv8aYyo1kNAX7AZdk be33813a-ca9e-43a8-b7e9-20708dbf2e24\r\na=rtcp-mux\r\na=rtcp-rsize\r\na=rtpmap:96 VP8/90000\r\na=rtcp-fb:96 goog-remb\r\na=rtcp-fb:96 transport-cc\r\na=rtcp-fb:96 ccm fir\r\na=rtcp-fb:96 nack\r\na=rtcp-fb:96 nack pli\r\na=rtpmap:97 rtx/90000\r\na=fmtp:97 apt=96\r\na=rtpmap:102 H264/90000\r\na=rtcp-fb:102 goog-remb\r\na=rtcp-fb:102 transport-cc\r\na=rtcp-fb:102 ccm fir\r\na=rtcp-fb:102 nack\r\na=rtcp-fb:102 nack pli\r\na=fmtp:102 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42001f\r\na=rtpmap:122 rtx/90000\r\na=fmtp:122 apt=102\r\na=rtpmap:127 H264/90000\r\na=rtcp-fb:127 goog-remb\r\na=rtcp-fb:127 transport-cc\r\na=rtcp-fb:127 ccm fir\r\na=rtcp-fb:127 nack\r\na=rtcp-fb:127 nack pli\r\na=fmtp:127 level-asymmetry-allowed=1;packetization-mode=0;profile-level-id=42001f\r\na=rtpmap:121 rtx/90000\r\na=fmtp:121 apt=127\r\na=rtpmap:125 H264/90000\r\na=rtcp-fb:125 goog-remb\r\na=rtcp-fb:125 transport-cc\r\na=rtcp-fb:125 ccm fir\r\na=rtcp-fb:125 nack\r\na=rtcp-fb:125 nack pli\r\na=fmtp:125 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f\r\na=rtpmap:107 rtx/90000\r\na=fmtp:107 apt=125\r\na=rtpmap:108 H264/90000\r\na=rtcp-fb:108 goog-remb\r\na=rtcp-fb:108 transport-cc\r\na=rtcp-fb:108 ccm fir\r\na=rtcp-fb:108 nack\r\na=rtcp-fb:108 nack pli\r\na=fmtp:108 level-asymmetry-allowed=1;packetization-mode=0;profile-level-id=42e01f\r\na=rtpmap:109 rtx/90000\r\na=fmtp:109 apt=108\r\na=rtpmap:124 H264/90000\r\na=rtcp-fb:124 goog-remb\r\na=rtcp-fb:124 transport-cc\r\na=rtcp-fb:124 ccm fir\r\na=rtcp-fb:124 nack\r\na=rtcp-fb:124 nack pli\r\na=fmtp:124 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=4d001f\r\na=rtpmap:120 rtx/90000\r\na=fmtp:120 apt=124\r\na=rtpmap:39 H264/90000\r\na=rtcp-fb:39 goog-remb\r\na=rtcp-fb:39 transport-cc\r\na=rtcp-fb:39 ccm fir\r\na=rtcp-fb:39 nack\r\na=rtcp-fb:39 nack pli\r\na=fmtp:39 level-asymmetry-allowed=1;packetization-mode=0;profile-level-id=4d001f\r\na=rtpmap:40 rtx/90000\r\na=fmtp:40 apt=39\r\na=rtpmap:45 AV1/90000\r\na=rtcp-fb:45 goog-remb\r\na=rtcp-fb:45 transport-cc\r\na=rtcp-fb:45 ccm fir\r\na=rtcp-fb:45 nack\r\na=rtcp-fb:45 nack pli\r\na=rtpmap:46 rtx/90000\r\na=fmtp:46 apt=45\r\na=rtpmap:98 VP9/90000\r\na=rtcp-fb:98 goog-remb\r\na=rtcp-fb:98 transport-cc\r\na=rtcp-fb:98 ccm fir\r\na=rtcp-fb:98 nack\r\na=rtcp-fb:98 nack pli\r\na=fmtp:98 profile-id=0\r\na=rtpmap:99 rtx/90000\r\na=fmtp:99 apt=98\r\na=rtpmap:100 VP9/90000\r\na=rtcp-fb:100 goog-remb\r\na=rtcp-fb:100 transport-cc\r\na=rtcp-fb:100 ccm fir\r\na=rtcp-fb:100 nack\r\na=rtcp-fb:100 nack pli\r\na=fmtp:100 profile-id=2\r\na=rtpmap:101 rtx/90000\r\na=fmtp:101 apt=100\r\na=rtpmap:123 H264/90000\r\na=rtcp-fb:123 goog-remb\r\na=rtcp-fb:123 transport-cc\r\na=rtcp-fb:123 ccm fir\r\na=rtcp-fb:123 nack\r\na=rtcp-fb:123 nack pli\r\na=fmtp:123 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=64001f\r\na=rtpmap:119 rtx/90000\r\na=fmtp:119 apt=123\r\na=rtpmap:114 red/90000\r\na=rtpmap:115 rtx/90000\r\na=fmtp:115 apt=114\r\na=rtpmap:116 ulpfec/90000");
//                peerConnectionClient.setLocalDescription(description);
            }
            peerConnectionClient.createOffer();
            //端放入到缓存
            if(!StringUtils.isEmpty(singleServerId)) {//这个判断是针对于非websocket请求,如与智翎设备对接
                Set<EndPointClient> clients = Optional.ofNullable(signalHandle.endPointClients.get(singleServerId)).orElse(new HashSet<>());
                clients.add(tClient);
                SignalHandle.endPointClients.put(singleServerId, clients);
            }
        }
    }

    @Override
    public void PlayVideo(String toC) {
        Collection<Set<EndPointClient>> clients = SignalHandle.endPointClients.values();
        List<VideoTrack> senders = new ArrayList<VideoTrack>();
        if(!CollectionUtils.isEmpty(clients)){
            for(Set<EndPointClient> groupClient : clients){
                if(!CollectionUtils.isEmpty(groupClient)) {
                    for (EndPointClient client : groupClient) {
                        for(NewPeerConnectionClient pc : client.getSendPeerConnection()){
                            if(pc.getNewContact().getSrcClientId().equals("000")){
                                VideoTrack videoTrack = null;
                                for(RTCRtpSender rTCRtpSender : pc.getRTCPeerConnection().getSenders()){
                                    if(rTCRtpSender.getTrack().getKind().equals("video")){
                                        videoTrack = (VideoTrack) rTCRtpSender.getTrack();
                                    }
                                }
                                if(null == videoTrack){
                                    // 创建并添加一个新的 VideoTrack
                                    String videoTrackId = client.getClientId()+"@"+pc.getNewContact().getSrcClientId()+"-"+pc.getNewContact().getToClientId()+"-"+new Date().getTime();
                                    PeerConnectionFactory factory = pc.getPeerConnectionFactory();
                                    // 0.20.0: FileVideoSource (0.7 fork) → CustomVideoSource; frames pushed by MP4TrackSender
                                    CustomVideoSource fileVideoSource = new CustomVideoSource();
                                    senders.add(factory.createVideoTrack(videoTrackId, fileVideoSource));
                                }

                            }
                        }
                    }
                }
            }
        }
        if(!CollectionUtils.isEmpty(senders)){
            MP4TrackSender sender = new MP4TrackSender("C:\\Users\\xn\\Desktop\\car.mp4", senders);
            try {
                sender.start();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    @Override
    public void parseSip(String sClientId, String tClientId, String sipNo, String singleServerId) {
        /**
         * 1、获取前端的sdp，创建sip端的发送PC
         * 2、发起invite邀请
         * 3、处理sip信令，监听sdp内容
         * 4、创建sip端的接收PC将sdp设置到接收PC中
         * 5、创建前端的发送PC,将sip端的接收PC推送给前端的发送PC
         */
        WebrtcSfuApplication.configuration.put(RCConnection.ParameterKeys.CONNECTION_PEER, tClientId);
        createNoOfferPeerConnectionClient(sClientId, tClientId, NewContact.PeerConnectionDirect.SEND, singleServerId);
//        try {
//            Thread.sleep(1000);
//        } catch (InterruptedException e) {
//            e.printStackTrace();
//        }
        pushStream(sClientId, Lists.newArrayList(tClientId));
        String sdp = "";
        while(null == WebrtcSfuApplication.configuration.get("sdp")){
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }
        sdp = (String)WebrtcSfuApplication.configuration.get("sdp");
        WebrtcSfuApplication.configuration.put("sdp", sdp.replace("0.0.0.0", JainSipClient.ip));
        //NewPeerConnectionClient sclient = signalHandle.getSendPeerConnectionClient(sClientId, tClientId);
        WebrtcSfuApplication.testJainSipClient.call(Long.toString(System.currentTimeMillis()), WebrtcSfuApplication.configuration, new MyJainSipCallListener(this));

    }
}
