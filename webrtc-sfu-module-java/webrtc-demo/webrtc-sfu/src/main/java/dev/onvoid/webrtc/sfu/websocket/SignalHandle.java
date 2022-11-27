package dev.onvoid.webrtc.sfu.websocket;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.demo.config.Configuration;
import dev.onvoid.webrtc.media.MediaDevices;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.media.audio.AudioDevice;
import dev.onvoid.webrtc.media.audio.AudioRecorder;
import dev.onvoid.webrtc.media.video.VideoDeviceSource;
import dev.onvoid.webrtc.media.video.VideoTrack;
import dev.onvoid.webrtc.sfu.enums.MsgType;
import dev.onvoid.webrtc.sfu.model.NewContact;
import dev.onvoid.webrtc.sfu.model.NewRTCIceCandidate;
import dev.onvoid.webrtc.sfu.model.WSMessage;
import dev.onvoid.webrtc.sfu.net.EndPointClient;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionClient;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import javax.websocket.Session;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.logging.Logger;
import java.util.stream.Collectors;

@Service
@Slf4j
public class SignalHandle {

    /**
     * key为信令服务器的唯一表示， value为websocket
     */
    public static Map<String, Session> sessionMap = new HashMap<>();

    /**
     * key为信令服务器的唯一表示， value是所有连接的客户端
     */
    public static Map<String, Set<EndPointClient>> endPointClients = new HashMap<>();

    private PeerConnectionFactory factory;


    public void handleMsg(String message, String singleServerId){
        if(!StringUtils.isEmpty(message)){
            JSONObject json = JSONObject.parseObject(message);
            JSONArray j_userIds = json.getJSONArray("userIds");
            String userId = json.getString("srcuserId");
            String toUserId = json.getString("toUserId");
            WSMessage wsMessage = JSONObject.parseObject(message, WSMessage.class);
            switch(wsMessage.getType()){
                case create: createNewPeerConnectionClient(singleServerId, userId, toUserId, json.getIntValue("content")); break;
                case sdp: parseSdp(wsMessage, userId); break;
                case candidate: parseCandidate(wsMessage, userId); break;
                case close: closePeerConnection(userId, json.getIntValue("type")); break;
                case pull:
                    if(null != j_userIds){
                        List<String> fromUserIds = JSONArray.parseArray(j_userIds.toJSONString(),String.class);
                        pullStream(userId, fromUserIds);
                    }
                    break;
                case push:
                    if(null != j_userIds){
                        List<String> toUserIds = JSONArray.parseArray(j_userIds.toJSONString(),String.class);
                        pushStream(userId, toUserIds);
                    }
                    break;
                case openAudio: openTrack(userId, toUserId,1); break;
                case openVideo: openTrack(userId, toUserId,2); break;
                case closeAudio: closeTrack(userId, toUserId,1); break;
                case closeVideo: closeTrack(userId, toUserId,2); break;
                case getClients: getOtherClients(userId); break;
                case definition: definition2(userId, toUserId, json.getIntValue("content")); break;
                case recordStream: recordStream(userId, toUserId); break;
                default:
                    break;
            }
        }
    }




    public boolean sendWsMsgByEndPointId(String endPointId, List<String> messages){
        if(StringUtils.isEmpty(endPointId) || CollectionUtils.isEmpty(messages)){
            log.error("endPointId is empty or message is empty");
            return false;
        }
        for(Map.Entry<String, List<EndPointClient>> point : SignalHandle.endPointClients.entrySet()){
            for(EndPointClient endPointClient : point.getValue()){
                if(endPointId.equals(endPointClient.getUserId())){
                    Session session = sessionMap.get(point.getKey());
                    if(null != session && session.isOpen()){
                        for(String message : messages) {
                            session.getAsyncRemote().sendText(JSONObject.toJSONString(message));
                        }
                        return true;
                    }else{
                        log.error("singleServerId:"+point.getKey()+" websocket is closed!");
                    }
                }
            }
        }
        return false;
    }


    public NewPeerConnectionClient getSendPeerConnectionClient(String sClientId, String tClientId){
        List<EndPointClient> clients = getClientByUserIds(Lists.newArrayList(sClientId));
        if(!CollectionUtils.isEmpty(clients)){
            return Optional.ofNullable(clients.get(0).getSendPeerConnection())
                        .map(i -> i.stream().filter(j -> tClientId.equals(j.getNewContact().getToUserId())).findFirst()).get()
                    .orElse(null);

        }
        return null;
    }



    private void pullStream(String userId, List<String> srcUserIds) {
        EndPointClient localClient = getClientByUserId(userId);
        NewPeerConnectionClient localPeerConnectionClient = localClient.getSendPeerConnection();
        List<String> sendTrackIds = Lists.newArrayList();
        for(RTCRtpSender sender : localPeerConnectionClient.getRTCPeerConnection().getSenders()){
            sendTrackIds.add(sender.getTrack().getId());
        }

        if(CollectionUtils.isEmpty(srcUserIds)){
            for(EndPointClient client : clientMap.values()) {
                if (!userId.equals(client.getUserId())) {
                    RTCRtpReceiver[] sources = client.getSendPeerConnection().getRTCPeerConnection().getReceivers();
                    for(RTCRtpReceiver source : sources){
                        String trackId = client.getSendPeerConnection().getNewContact().getUserId()  + "@" +  source.getTrack().getId();
                        if(source.getTrack().isEnabled() && !sendTrackIds.contains(trackId)){
                            log.debug("======>" + source.getTrack().getId() + ";" + source.getTrack().getState() + ";" + source.getTrack().getKind() + ";" + source.getTrack().isEnabled());
                            localPeerConnectionClient.getRTCPeerConnection().addTrack(source.getTrack(), List.of(trackId));
                        }
                    }
                }
            }
        }else{
            for(EndPointClient client : clientMap.values()) {
                if(!srcUserIds.contains(client.getUserId())){
                    continue;
                }
                RTCRtpReceiver[] sources = client.getRecivePeerConnection().getRTCPeerConnection().getReceivers();
                for (RTCRtpReceiver source : sources) {
                    String trackId = client.getRecivePeerConnection().getNewContact().getUserId() + "@" + source.getTrack().getId();
                    if(source.getTrack().isEnabled() && !sendTrackIds.contains(trackId)){
                        log.debug("======>" + source.getTrack().getId() + ";" + source.getTrack().getState() + ";" + source.getTrack().getKind() + ";" + source.getTrack().isEnabled());
                        localPeerConnectionClient.getRTCPeerConnection().addTrack(source.getTrack(), List.of(trackId));
                    }
                }
            }
        }


        for (RTCRtpTransceiver transceiver : localPeerConnectionClient.getRTCPeerConnection().getTransceivers()) {
            MediaStreamTrack track = transceiver.getSender().getTrack();
            log.debug("====>RTCRtpTransceiver sendtrack:" + track.getId()+";"+ track.getState()+";"+ track.getKind());
            if (null != track) {
                transceiver.setDirection(RTCRtpTransceiverDirection.SEND_RECV);
                //break;
            }
        }
        //重新建立sdp
        localPeerConnectionClient.initCall();
    }



    private void pushStream(String userId, List<String> srcUserIds) {
        if(CollectionUtils.isEmpty(srcUserIds)){
            for(EndPointClient client : clientMap.values()) {
                if (!userId.equals(client.getUserId())) {
                    pullStream(client.getUserId(), Lists.newArrayList(userId));
                }
            }
        }else{
            for(String srcUserId : srcUserIds) {
                pullStream(srcUserId, Lists.newArrayList(userId));
            }
        }
    }


    /**
     *
     * @param userId 当前用户的id
     */
    private void createNewPeerConnectionClient(String wsId, String userId, String toUserId, int type) {
        EndPointClient client = getClientByUserId(userId);
        if (null != client) {
            if (NewContact.recive == type && null == client.getRecivePeerConnection()) {
//                NewPeerConnectionContext context = new NewPeerConnectionContext();
                //NewPeerConnectionContextObServer peerConnectionContextObServer = new NewPeerConnectionContextObServer();
//                context.setOnRemoteVideoStream(peerConnectionContextObServer::onRemoteVideoStream);
//                context.setOnPeerConnectionState(peerConnectionContextObServer::onPeerConnectionState);
//                context.setOnRemoteFrame(peerConnectionContextObServer::onRemoteFrame);
                NewPeerConnectionClient reciveClient = new NewPeerConnectionClient(new Configuration(),  new NewContact().setSrcUserId(userId).setType(NewContact.recive), Executors.newSingleThreadExecutor());
                client.setRecivePeerConnection(reciveClient);
            } else if (NewContact.send == type) {
                List<NewPeerConnectionClient> sendClient = client.getSendPeerConnection();
                NewPeerConnectionClient peerConnectionClient = null;
                if(CollectionUtils.isEmpty(sendClient)) {
                    for(NewPeerConnectionClient pcc : sendClient){
                        if(userId.equals(pcc.getNewContact().getSrcUserId()) && toUserId.equals(pcc.getNewContact().getToUserId())){
                            peerConnectionClient = pcc;
                        }
                    }
                }
                if(null == peerConnectionClient){
                    peerConnectionClient = new NewPeerConnectionClient(new Configuration(), new NewContact().setSrcUserId(userId).setToUserId(toUserId).setType(type), Executors.newSingleThreadExecutor());
                    sendClient.add(peerConnectionClient);
                }
                peerConnectionClient.createOffer();
                client.setSendPeerConnection(sendClient);
            }
            //端放入到缓存
            Set<EndPointClient> clients = Optional.ofNullable(endPointClients.get(wsId)).orElse(new HashSet<>());
            clients.add(client);
        }
    }



    /**
     * 关闭pc
     * @param userId
     * @param type
     */
    private void closePeerConnection(String userId, int type){
        EndPointClient client = getClientByUserId(userId);
        if(1 == type){
            client.getRecivePeerConnection().close();
        }else if(2 == type){
            client.getSendPeerConnection().close();
        }
    }


    private void openTrack(String userId, String srcUserId, int type){
        EndPointClient client = getClientByUserId(userId);
        EndPointClient sclient = getClientByUserId(srcUserId);
        List<String> remoteTracks = Lists.newArrayList();
        if(null == sclient){
            return;
        }
        for(RTCRtpReceiver receiver : sclient.getRecivePeerConnection().getRTCPeerConnection().getReceivers()){
            remoteTracks.add(receiver.getTrack().getId());
        }
        if(null != client){
            NewPeerConnectionClient sendPeerConnection = client.getSendPeerConnection();
            for(RTCRtpSender sender : sendPeerConnection.getRTCPeerConnection().getSenders()){
                MediaStreamTrack localTrack = sender.getTrack();
                if(!localTrack.isEnabled() && remoteTracks.contains(localTrack.getId())){
                    if(localTrack.getKind().equals("audio") && type == 1) {
                        localTrack.setEnabled(true);
                    }else if(localTrack.getKind().equals("video") && type == 2){
                        localTrack.setEnabled(true);
                    }
                }
            }
        }
    }


    private void closeTrack(String userId, String srcUserId, int type){
        EndPointClient client = getClientByUserId(userId);
        EndPointClient sclient = getClientByUserId(srcUserId);
        List<String> remoteTracks = Lists.newArrayList();
        if(null == sclient){
            return;
        }
        for(RTCRtpReceiver receiver : sclient.getRecivePeerConnection().getRTCPeerConnection().getReceivers()){
            remoteTracks.add(receiver.getTrack().getId());
        }
        if(null != client){
            NewPeerConnectionClient sendPeerConnection = client.getSendPeerConnection();
            for(RTCRtpSender sender : sendPeerConnection.getRTCPeerConnection().getSenders()){
                MediaStreamTrack localTrack = sender.getTrack();
                if(localTrack.isEnabled() && remoteTracks.contains(localTrack.getId())){
                    if(localTrack.getKind().equals("audio") && type == 1) {
                        localTrack.setEnabled(false);
                    }else if(localTrack.getKind().equals("video") && type == 2){
                        localTrack.setEnabled(false);
                    }
                }
            }
        }
    }


    private void getOtherClients(String userId){
        Collection<EndPointClient> clients = clientMap.values();
        if(!CollectionUtils.isEmpty(clients)){
            List<String> ids = clients.stream().filter(i -> !i.getUserId().equals(userId)).map(EndPointClient::getUserId).collect(Collectors.toList());
            EndPointClient client = getClientByUserId(userId);
            WSMessage wsMessage = new WSMessage(MsgType.getClients, JSONArray.toJSONString(ids), "");
            client.getWebSocketSession().getAsyncRemotJSONObject.parseObject(msg.getContent());e().sendText(JSONObject.toJSONString(wsMessage));
        }
    }

    /**
     *
     * @param msg
     * @param userId 发送消息的id
     */
    private void parseSdp(WSMessage msg, String userId){
        EndPointClient client = getClientByUserId(userId);
        if(null != client) {
            JSONObject json = JSON.parseObject(msg.getContent());
            if(json.getString("type").equalsIgnoreCase(RTCSdpType.OFFER.name())){
                if(null != client.getRecivePeerConnection()){
                    client.getRecivePeerConnection().setSessionDescription(new RTCSessionDescription(RTCSdpType.OFFER, json.getString("sdp")));
                }
            }else if(json.getString("type").equalsIgnoreCase(RTCSdpType.ANSWER.name())){
                RTCSessionDescription answerDescription = new RTCSessionDescription(RTCSdpType.ANSWER, json.getString("sdp"));
                if(null != client.getSendPeerConnection()){
                    client.getSendPeerConnection().setSessionDescription(answerDescription);
                }
            }
        }
    }

    private void parseCandidate(WSMessage msg, String userId){
        EndPointClient client = getClientByUserId(userId);
        JSONObject jsonObject =
        int type = jsonObject.getIntValue("type");
        JSONObject iceCandidate = jsonObject.getJSONObject("iceContext");
        NewRTCIceCandidate candidate = new NewRTCIceCandidate(iceCandidate.getString("sdpMid"),iceCandidate.getInteger("sdpMLineIndex"),iceCandidate.getString("candidate"));
        if(type == NewContact.recive) {
            client.getRecivePeerConnection().addIceCandidate(candidate);
        }else if(type == NewContact.send){
            client.getSendPeerConnection().removeAllIceCandidates();
            client.getSendPeerConnection().addIceCandidate(candidate);
        }
    }

    public EndPointClient getClientByUserId(String userId){
        Collection<Set<EndPointClient>> clients = endPointClients.values();
        if(!CollectionUtils.isEmpty(clients)){
            for(Set<EndPointClient> groupClient : clients){
                if(!CollectionUtils.isEmpty(groupClient)) {
                    for (EndPointClient client : groupClient) {
                        if(userId.equals(client.getUserId())){
                            return client;
                        }
                    }
                }
            }
        }
        EndPointClient endPointClient = new EndPointClient();
        endPointClient.setUserId(userId);
        return endPointClient;
    }

    public List<EndPointClient> getClientByUserIds(List<String> userIds) {
        Collection<Set<EndPointClient>> clients = endPointClients.values();
        List<EndPointClient> findClients = Lists.newArrayList();
        if(!CollectionUtils.isEmpty(clients)){
            for(Set<EndPointClient> groupClient : clients){
                if(!CollectionUtils.isEmpty(groupClient)) {
                    for (EndPointClient client : groupClient) {
                        if(userIds.contains(client.getUserId())){
                            findClients.add(client);
                        }
                    }
                }
            }
        }
        return findClients;
    }


    private void definition(String userId, String srcUserId, int type) {
        EndPointClient localClient = getClientByUserId(userId);
        EndPointClient sclient = getClientByUserId(srcUserId);
        NewPeerConnectionClient localPeerConnectionClient = localClient.getSendPeerConnection();
        RTCPeerConnection localPeerConnection = localPeerConnectionClient.getRTCPeerConnection();


        RTCRtpReceiver[] sources = sclient.getRecivePeerConnection().getRTCPeerConnection().getReceivers();
        for(RTCRtpReceiver source : sources){
            if(source.getTrack().getKind().equals("video")){
                log.debug("======>" + source.getTrack().getId() + ";" + source.getTrack().getState() + ";" + source.getTrack().getKind() + ";" + source.getTrack().isEnabled());
                String trackId = srcUserId  + "@" +  source.getTrack().getId();
                for(RTCRtpTransceiver transceiver : localPeerConnection.getTransceivers()){
                    if(transceiver.getSender().getTrack().getId().equals(source.getTrack().getId())){
//                        for(RTCRtpCodecCapability rrcc : transceiver.getCodecPreferences()){
//                            log.debug(rrcc.toString());
//                        }
                        transceiver.stop();
                        log.info("======>"+transceiver.stopped());

                    }
                }
                RTCRtpTransceiverInit rtcRtpTransceiver = new RTCRtpTransceiverInit();
                rtcRtpTransceiver.streamIds = List.of(trackId);
                RTCRtpEncodingParameters encodingParameters = new RTCRtpEncodingParameters();
                //encodingParameters.scaleResolutionDownBy = Integer.valueOf(type).doubleValue();
                encodingParameters.maxBitrate =  Integer.valueOf(type);
                rtcRtpTransceiver.sendEncodings = Lists.newArrayList(encodingParameters);
                localPeerConnection.addTransceiver(source.getTrack(), rtcRtpTransceiver);
            }

        }

        log.debug("====>RTCRtpTransceiver size :" +localPeerConnection.getTransceivers().length);

        for (RTCRtpTransceiver transceiver : localPeerConnection.getTransceivers()) {
            MediaStreamTrack track = transceiver.getSender().getTrack();
            if (null != track && !transceiver.stopped() && !transceiver.getDirection().equals(RTCRtpTransceiverDirection.STOPPED)) {
                log.debug("====>RTCRtpTransceiver sendtrack:" + track.getId()+";"+ track.getState()+";"+ track.getKind());
                transceiver.setDirection(RTCRtpTransceiverDirection.SEND_RECV);
                //break;
            }
        }
        //重新建立sdp
        localPeerConnectionClient.initCall();
    }


    private void definition2(String userId, String srcUserId, int type) {
        EndPointClient localClient = getClientByUserId(userId);
        EndPointClient sclient = getClientByUserId(srcUserId);
        NewPeerConnectionClient localPeerConnectionClient = localClient.getSendPeerConnection();
        RTCPeerConnection localPeerConnection = localPeerConnectionClient.getRTCPeerConnection();


        RTCRtpReceiver[] sources = sclient.getRecivePeerConnection().getRTCPeerConnection().getReceivers();
        for(RTCRtpReceiver source : sources){
            if(source.getTrack().getKind().equals("video")){
                log.debug("======>" + source.getTrack().getId() + ";" + source.getTrack().getState() + ";" + source.getTrack().getKind() + ";" + source.getTrack().isEnabled());
                String trackId = srcUserId  + "@" +  source.getTrack().getId();
                for(RTCRtpTransceiver transceiver : localPeerConnection.getTransceivers()){
                    if(transceiver.getSender().getTrack().getId().equals(source.getTrack().getId())){
                        transceiver.stop();
                        log.info("======>"+transceiver.stopped());
                    }
                }
                RTCRtpTransceiverInit rtcRtpTransceiver = new RTCRtpTransceiverInit();
                rtcRtpTransceiver.streamIds = List.of(trackId);
                RTCRtpEncodingParameters encodingParameters = new RTCRtpEncodingParameters();
                encodingParameters.scaleResolutionDownBy = Integer.valueOf(type).doubleValue();
                rtcRtpTransceiver.sendEncodings = Lists.newArrayList(encodingParameters);
                localPeerConnection.addTransceiver(source.getTrack(), rtcRtpTransceiver);
                //localPeerConnection.addTrack()
            }

        }
        localPeerConnection.restartIce();
        log.debug("====>RTCRtpTransceiver size :" +localPeerConnection.getTransceivers().length);

        for (RTCRtpTransceiver transceiver : localPeerConnection.getTransceivers()) {
            MediaStreamTrack track = transceiver.getSender().getTrack();
            if (null != track && !transceiver.stopped() && !transceiver.getDirection().equals(RTCRtpTransceiverDirection.STOPPED)) {
                log.debug("====>RTCRtpTransceiver sendtrack:" + track.getId()+";"+ track.getState()+";"+ track.getKind());
                transceiver.setDirection(RTCRtpTransceiverDirection.SEND_RECV);
                //break;
            }
        }
        //重新建立sdp
        //localPeerConnectionClient.initCall();
    }


    private void placeTrack(String userId, String srcUserId, int type) {
        EndPointClient client = getClientByUserId(userId);
        EndPointClient sclient = getClientByUserId(srcUserId);
        List<MediaStreamTrack> trackIds = Lists.newArrayList();
        for(RTCRtpReceiver receiver : sclient.getRecivePeerConnection().getRTCPeerConnection().getReceivers()){
            if(receiver.getTrack().getKind().equals("video")){
                trackIds.add(receiver.getTrack());
            }
        }
        if (null != client.getSendPeerConnection()) {
            for (RTCRtpTransceiver transceiver : client.getSendPeerConnection().getRTCPeerConnection().getTransceivers()) {
//                if (trackIds.contains(transceiver.getSender().getTrack().getId())) {
//                    sclient.getSendPeerConnection().getRTCPeerConnection().getSenders()
//                    transceiver.getSender().replaceTrack();
////                    client.getSendPeerConnection().getRTCPeerConnection().removeTrack(transceiver.getSender());
////                    client.getSendPeerConnection().getRTCPeerConnection().getSenders()
////                    client.getSendPeerConnection().getRTCPeerConnection().addTransceiver()
////                    parameters.encodings =
////                    sender.setParameters(new RTCRtpSendParameters());
//                }
//                for(MediaStreamTrack track : trackIds){
//                    if(track.getId().equals(transceiver.getSender().getTrack().getId())){
//
////                        client.getSendPeerConnection().getRTCPeerConnection().removeTrack(transceiver);
////                        RTCRtpTransceiverInit rtcRtpTransceiver = new RTCRtpTransceiverInit();
////                        rtcRtpTransceiver.streamIds = List.of(srcUserId + "@" + track.getId());
//                        RTCRtpSendParameters sendParameters = new RTCRtpSendParameters();
//                        RTCRtpEncodingParameters encodingParameters = new RTCRtpEncodingParameters();
//                        encodingParameters.scaleResolutionDownBy = Integer.valueOf(type).doubleValue();
////                        rtcRtpTransceiver.sendEncodings = Lists.newArrayList(encodingParameters);
//                        sendParameters.encodings = Lists.newArrayList(encodingParameters);
////                        RTCRtpReceiver parameters = transceiver.getReceiver();
////                        transceiver.setParameters(sendParameters);
////                        client.getSendPeerConnection().getRTCPeerConnection().addTransceiver(track,rtcRtpTransceiver);
//                    }
//                }
                if(transceiver.getSender().getTrack().getKind().equals("video")){
                    RTCRtpSendParameters sendParameters = new RTCRtpSendParameters();
//                    RTCRtpEncodingParameters encodingParameters = new RTCRtpEncodingParameters();
//                    encodingParameters.scaleResolutionDownBy = Integer.valueOf(type).doubleValue();
//                    sendParameters.encodings = Lists.newArrayList(encodingParameters);
                    transceiver.getReceiver().getParameters();
                    System.out.println(transceiver.getSender().getTrack().isEnabled()+";"+transceiver.getSender().getTrack().getState().name()+";");
//                    transceiver.setDirection();
//                    transceiver.setCodecPreferences();
                    transceiver.getSender().replaceTrack(trackIds.get(0));

                }
            }
            //client.getSendPeerConnection().createOffer();
        }
    }

    private void recordStream(String userId, String srcUserId) {
        EndPointClient client = getClientByUserId(userId);
//        EndPointClient sclient = getClientByUserId(srcUserId);
//        NewPeerConnectionClient otherPC = sclient.getRecivePeerConnection();
//        MediaStream stream = new MediaStream();
//        for(RTCRtpReceiver receiver : otherPC.getRTCPeerConnection().getReceivers()){
//            stream.addTrack(receiver.getTrack());
//        }
//        //var options = { mimeType: "video/webm; codecs=vp9" };
//        otherPC.getRTCPeerConnection();



        VideoDeviceSource videoSource = new VideoDeviceSource();

        videoSource.start();
        PeerConnectionFactory factory = new PeerConnectionFactory();
        VideoTrack videoTrack = factory.createVideoTrack("123", videoSource);



        client.getSendPeerConnection().getRTCPeerConnection().addTrack(videoTrack, List.of("stream"));
        //client.getSendPeerConnection().initCall();


        List<AudioDevice> captureDevices = MediaDevices.getAudioCaptureDevices();
        List<AudioDevice> renderDevices = MediaDevices.getAudioRenderDevices();

        AudioRecorder audioRecorder = new AudioRecorder();
        //audioRecorder.setAudioDevice(new AudioDevice());

//        VideoCaptureCapability capability = new VideoCaptureCapability();

//        videoSource.setVideoCaptureCapability();
//        factory.createVideoTrack();
    }


}

