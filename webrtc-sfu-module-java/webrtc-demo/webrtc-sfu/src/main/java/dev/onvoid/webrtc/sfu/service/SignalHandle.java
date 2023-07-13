package dev.onvoid.webrtc.sfu.service;

import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;
import dev.onvoid.webrtc.PeerConnectionFactory;
import dev.onvoid.webrtc.sfu.model.WSMessage;
import dev.onvoid.webrtc.sfu.net.EndPointClient;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import javax.websocket.Session;
import java.util.*;


@Slf4j
@Service
public class SignalHandle {

    /**
     * key为信令服务器的唯一表示， value为websocket
     */
    public static Map<String, Session> sessionMap = new HashMap<>();

    /**
     * key为信令服务器的唯一表示， value是所有连接的客户端
     */
    public static Map<String, Set<EndPointClient>> endPointClients = new HashMap<>();


    @Autowired
    private Client2PeerConnectionService client2PeerConnectionService;

    @Autowired
    private ParseContextService parseContextService;

    private PeerConnectionFactory factory;


    public void handleMsg(String message, String singleServerId){
        if(!StringUtils.isEmpty(message)){
            WSMessage wsMessage = parseContextService.parse(message);
            switch(wsMessage.getType()){
                case create: parseContextService.parseCreate(wsMessage, singleServerId); break;
                case sdp: parseContextService.parseSdp(wsMessage); break;
                case candidate: parseContextService.parseCandidate(wsMessage); break;
                case close: parseContextService.parseClose(wsMessage); break;
                case pull: parseContextService.parsePullStream(wsMessage);break;
                case push: parseContextService.parsePushStream(wsMessage);break;
                case openAudio: parseContextService.parseOpenTrack(wsMessage, "audio"); break;
                case openVideo: parseContextService.parseOpenTrack(wsMessage, "video"); break;
                case closeAudio: parseContextService.parseCloseTrack(wsMessage, "audio"); break;
                case closeVideo: parseContextService.parseCloseTrack(wsMessage, "video"); break;
                case getClientIds: parseContextService.getServerClientIds(singleServerId); break;
                case getPushRemoteClientIds: parseContextService.getPushClientIds(wsMessage); break;
                case getReciveLocalClientIds: parseContextService.getReciveLocalClientIds(wsMessage); break;
                case definition: parseContextService.definition(wsMessage); break;
                case recordStream: parseContextService.recordStream(wsMessage); break;
                case playVideo: parseContextService.playVideo(wsMessage); break;
                case dispatch: parseContextService.dispatch(wsMessage); break;
                case sipCall: parseContextService.sipCall(wsMessage, singleServerId); break;
                default:
                    break;
            }
        }
    }



    public boolean sendWsMsgByEndPointId(String clientId, List<String> messages){
        if(StringUtils.isEmpty(clientId) || CollectionUtils.isEmpty(messages)){
            log.error("endPointId is empty or message is empty");
            return false;
        }
        for(Map.Entry<String, Set<EndPointClient>> point : SignalHandle.endPointClients.entrySet()){
            for(EndPointClient endPointClient : point.getValue()){
                if(clientId.equals(endPointClient.getClientId())){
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
        List<EndPointClient> clients = getClientByIds(Lists.newArrayList(tClientId));
        if(!CollectionUtils.isEmpty(clients)){
            List<NewPeerConnectionClient> sendPeerConnections = clients.get(0).getSendPeerConnection();
            if(!CollectionUtils.isEmpty(sendPeerConnections)){
                for(NewPeerConnectionClient sendPeerConnection : sendPeerConnections){
                    if(sClientId.equals(sendPeerConnection.getNewContact().getSrcClientId())){
                        return sendPeerConnection;
                    }
                }
            }
        }
        return null;
    }




//    private void getOtherClients(String userId){
//        Collection<EndPointClient> clients = clientMap.values();
//        if(!CollectionUtils.isEmpty(clients)){
//            List<String> ids = clients.stream().filter(i -> !i.getUserId().equals(userId)).map(EndPointClient::getUserId).collect(Collectors.toList());
//            EndPointClient client = getClientByUserId(userId);
//            WSMessage wsMessage = new WSMessage(MsgType.getClients, JSONArray.toJSONString(ids), "");
//            client.getWebSocketSession().getAsyncRemotJSONObject.parseObject(msg.getContent());e().sendText(JSONObject.toJSONString(wsMessage));
//        }
//    }


    public EndPointClient getClientById(String clientId){
        Collection<Set<EndPointClient>> clients = endPointClients.values();
        if(!CollectionUtils.isEmpty(clients)){
            for(Set<EndPointClient> groupClient : clients){
                if(!CollectionUtils.isEmpty(groupClient)) {
                    for (EndPointClient client : groupClient) {
                        if(clientId.equals(client.getClientId())){
                            return client;
                        }
                    }
                }
            }
        }
        EndPointClient endPointClient = new EndPointClient();
        endPointClient.setClientId(clientId);
        return endPointClient;
    }

    public List<EndPointClient> getClientByIds(List<String> clientIds) {
        Collection<Set<EndPointClient>> clients = endPointClients.values();
        List<EndPointClient> findClients = Lists.newArrayList();
        if(!CollectionUtils.isEmpty(clients)){
            for(Set<EndPointClient> groupClient : clients){
                if(!CollectionUtils.isEmpty(groupClient)) {
                    for (EndPointClient client : groupClient) {
                        if(clientIds.contains(client.getClientId())){
                            findClients.add(client);
                        }
                    }
                }
            }
        }
        return findClients;
    }


//    private void placeTrack(String userId, String srcUserId, int type) {
//        EndPointClient client = getClientById(userId);
//        EndPointClient sclient = getClientById(srcUserId);
//        List<MediaStreamTrack> trackIds = Lists.newArrayList();
//        for(RTCRtpReceiver receiver : sclient.getRecivePeerConnection().getRTCPeerConnection().getReceivers()){
//            if(receiver.getTrack().getKind().equals("video")){
//                trackIds.add(receiver.getTrack());
//            }
//        }
//        if (null != client.getSendPeerConnection()) {
//            for (RTCRtpTransceiver transceiver : client.getSendPeerConnection().getRTCPeerConnection().getTransceivers()) {
////                if (trackIds.contains(transceiver.getSender().getTrack().getId())) {
////                    sclient.getSendPeerConnection().getRTCPeerConnection().getSenders()
////                    transceiver.getSender().replaceTrack();
//////                    client.getSendPeerConnection().getRTCPeerConnection().removeTrack(transceiver.getSender());
//////                    client.getSendPeerConnection().getRTCPeerConnection().getSenders()
//////                    client.getSendPeerConnection().getRTCPeerConnection().addTransceiver()
//////                    parameters.encodings =
//////                    sender.setParameters(new RTCRtpSendParameters());
////                }
////                for(MediaStreamTrack track : trackIds){
////                    if(track.getId().equals(transceiver.getSender().getTrack().getId())){
////
//////                        client.getSendPeerConnection().getRTCPeerConnection().removeTrack(transceiver);
//////                        RTCRtpTransceiverInit rtcRtpTransceiver = new RTCRtpTransceiverInit();
//////                        rtcRtpTransceiver.streamIds = List.of(srcUserId + "@" + track.getId());
////                        RTCRtpSendParameters sendParameters = new RTCRtpSendParameters();
////                        RTCRtpEncodingParameters encodingParameters = new RTCRtpEncodingParameters();
////                        encodingParameters.scaleResolutionDownBy = Integer.valueOf(type).doubleValue();
//////                        rtcRtpTransceiver.sendEncodings = Lists.newArrayList(encodingParameters);
////                        sendParameters.encodings = Lists.newArrayList(encodingParameters);
//////                        RTCRtpReceiver parameters = transceiver.getReceiver();
//////                        transceiver.setParameters(sendParameters);
//////                        client.getSendPeerConnection().getRTCPeerConnection().addTransceiver(track,rtcRtpTransceiver);
////                    }
////                }
//                if(transceiver.getSender().getTrack().getKind().equals("video")){
//                    RTCRtpSendParameters sendParameters = new RTCRtpSendParameters();
////                    RTCRtpEncodingParameters encodingParameters = new RTCRtpEncodingParameters();
////                    encodingParameters.scaleResolutionDownBy = Integer.valueOf(type).doubleValue();
////                    sendParameters.encodings = Lists.newArrayList(encodingParameters);
//                    transceiver.getReceiver().getParameters();
//                    System.out.println(transceiver.getSender().getTrack().isEnabled()+";"+transceiver.getSender().getTrack().getState().name()+";");
////                    transceiver.setDirection();
////                    transceiver.setCodecPreferences();
//                    transceiver.getSender().replaceTrack(trackIds.get(0));
//
//                }
//            }
//            //client.getSendPeerConnection().createOffer();
//        }
//    }


    // 此为广播消息
    public void sendAllMessage(String message) {
        log.debug("【websocket消息】广播消息:"+message);
        for(Map.Entry<String, Set<EndPointClient>> clients : endPointClients.entrySet()) {
            for(EndPointClient client : clients.getValue()){
                try {
                    Session wssession = sessionMap.get(clients.getKey());
                    if(null != wssession && wssession.isOpen()) {
                        wssession.getAsyncRemote().sendText(message);
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        }
    }

    // 此为单点消息
    public void sendOneMessage(String clientId, String message) {
        if(StringUtils.isEmpty(clientId) || StringUtils.isEmpty(message) ){
            log.error("【websocket消息】 单点消息发送的内容不能为null");
        }
        for(Map.Entry<String, Set<EndPointClient>> clients : endPointClients.entrySet()) {
            for(EndPointClient client : clients.getValue()){
                try {
                    if(clientId.equals(client.getClientId())) {
                        Session wssession = sessionMap.get(clients.getKey());
                        if (null != wssession && wssession.isOpen()) {
                            wssession.getAsyncRemote().sendText(message);
                        }
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        }
    }

}

