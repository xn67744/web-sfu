package dev.onvoid.webrtc.sfu.service;

import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;
import dev.onvoid.webrtc.RTCSdpType;
import dev.onvoid.webrtc.demo.net.PeerConnectionClient;
import dev.onvoid.webrtc.sfu.model.NewContact;
import dev.onvoid.webrtc.sfu.model.NewRTCIceCandidate;
import dev.onvoid.webrtc.sfu.model.WSMessage;
import dev.onvoid.webrtc.sfu.net.EndPointClient;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionClient;
import dev.onvoid.webrtc.sfu.utils.MP4TrackSender;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.util.*;

@Service
public class DemoParseContextImpl implements ParseContextService {

    @Autowired
    private Client2PeerConnectionService client2PeerConnectionService;


    @Override
    public WSMessage parse(String context) {
        return JSONObject.parseObject(context, WSMessage.class);
    }

    @Override
    public void parseCreate(WSMessage wsMessage, String singleServerId) {
        client2PeerConnectionService.createNewPeerConnectionClient(wsMessage.getSClientId(), wsMessage.getTClientId(), NewContact.PeerConnectionDirect.get(Integer.valueOf(wsMessage.getContent())), singleServerId);
    }

    /**
     * sdp的消息结构体
     * {
     *      "type": "sdp"
     *      "sClientId": "xxx",
     *      "tClientId": "xxx",
     *      "content":{"type": "offer", "sdp":"xxxx"}
     * }
     * */
    @Override
    public void parseSdp(WSMessage msg) {
        JSONObject content = JSONObject.parseObject(msg.getContent());
        String sdpType = content.getString("type");
        if(RTCSdpType.OFFER.name().equalsIgnoreCase(sdpType)){
            client2PeerConnectionService.setSdpOffer(msg.getSClientId(), content.getString("sdp"));
        }else if(RTCSdpType.ANSWER.name().equalsIgnoreCase(sdpType)){
//            if(msg.getTClientId().equals("1012")){
//                return;
//            }
            client2PeerConnectionService.setSdpAnswer(msg.getSClientId(), msg.getTClientId(), content.getString("sdp"));
        }
    }


    /**
     * sdp的消息结构体
     * {
     *      "type": "candidate"
     *      "sClientId": "xxx",
     *      "tClientId": "xxx",
     *      "content":{"type": "1", "iceContext":"xxxx"}
     * }
     **/
    @Override
    public void parseCandidate(WSMessage msg) {
        JSONObject content = JSONObject.parseObject(msg.getContent());
        int type = content.getIntValue("type");
        JSONObject json = JSONObject.parseObject(content.getString("iceContext"));
        NewRTCIceCandidate candidate = new NewRTCIceCandidate(json.getString("sdpMid"), json.getIntValue("sdpMLineIndex"),json.getString("candidate"));
        //JSONObject.parseObject(content.getString("iceContext"), NewRTCIceCandidate.class);
        client2PeerConnectionService.parseCandidate(msg.getSClientId(), msg.getTClientId(), candidate, type);
    }

    @Override
    public void parseClose(WSMessage msg) {
        JSONObject content = JSONObject.parseObject(msg.getContent());
        client2PeerConnectionService.closePeerConnection(msg.getSClientId(), msg.getTClientId(), content.getIntValue("type"));
    }

    @Override
    public void parsePullStream(WSMessage wsMessage) {
        JSONObject content = JSONObject.parseObject(wsMessage.getContent());
        List<String> srcClients = Optional.ofNullable(content.getJSONArray("src")).map(i -> Lists.newArrayList(i.toArray(new String[]{}))).orElse(Lists.newArrayList());
        client2PeerConnectionService.pullStream(wsMessage.getTClientId(), srcClients);
    }

    @Override
    public void parsePushStream(WSMessage wsMessage) {
        JSONObject content = JSONObject.parseObject(wsMessage.getContent());
        List<String> srcClients = Optional.ofNullable(content.getJSONArray("to")).map(i -> Lists.newArrayList(i.toArray(new String[]{}))).orElse(Lists.newArrayList());
        client2PeerConnectionService.pushStream(wsMessage.getSClientId(), srcClients);
    }

    @Override
    public void parseOpenTrack(WSMessage wsMessage, String trackType) {
        client2PeerConnectionService.openTrack(wsMessage.getSClientId(), wsMessage.getTClientId(), trackType);
    }

    @Override
    public void parseCloseTrack(WSMessage wsMessage, String trackType) {
        client2PeerConnectionService.closeTrack(wsMessage.getSClientId(), wsMessage.getTClientId(), trackType);
    }

    @Override
    public void definition(WSMessage wsMessage) {
        client2PeerConnectionService.definition(wsMessage.getSClientId(), wsMessage.getTClientId(), Integer.valueOf(wsMessage.getContent()));
    }

    @Override
    public Map<String, List<String>> getServerClientIds(String singleServerId) {
        Map<String, List<String>> clientGroup = new HashMap<>();
        List<String> localClients = new ArrayList<>();
        List<String> remoteClients = new ArrayList<>();
        if(StringUtils.isEmpty(singleServerId)) {
            for (Map.Entry<String, Set<EndPointClient>> clients : SignalHandle.endPointClients.entrySet()) {
                for (EndPointClient client : clients.getValue()) {
                    if (null != client.getRecivePeerConnection()) {
                        localClients.add(client.getClientId());
                    } else {
                        remoteClients.add(client.getClientId());
                    }
                }
            }
        }else{
            for (EndPointClient client :  SignalHandle.endPointClients.get(singleServerId)) {
                if (null != client.getSendPeerConnection()) {
                    localClients.add(client.getClientId());
                } else {
                    remoteClients.add(client.getClientId());
                }
            }
        }
        clientGroup.put("local", localClients);
        clientGroup.put("remote", remoteClients);
        return clientGroup;
    }

    @Override
    public List<String> getPushClientIds(WSMessage wsMessage) {
        List<String> toClients = Lists.newArrayList();
        for (Map.Entry<String, Set<EndPointClient>> clients : SignalHandle.endPointClients.entrySet()) {
            for (EndPointClient client : clients.getValue()) {
                if (!CollectionUtils.isEmpty(client.getSendPeerConnection())) {
                    for(NewPeerConnectionClient pc : client.getSendPeerConnection()) {
                        if (wsMessage.getSClientId().equals(pc.getNewContact().getSrcClientId())){
                            toClients.add(client.getClientId());
                        }
                    }
                }
            }
        }
        return toClients;
    }

    @Override
    public List<String> getReciveLocalClientIds(WSMessage wsMessage) {
        List<String> toClients = Lists.newArrayList();
        for (Map.Entry<String, Set<EndPointClient>> clients : SignalHandle.endPointClients.entrySet()) {
            for (EndPointClient client : clients.getValue()) {
                if (wsMessage.getSClientId().equals(client.getClientId()) && !CollectionUtils.isEmpty(client.getSendPeerConnection())) {
                    for(NewPeerConnectionClient spc : client.getSendPeerConnection()){
                        toClients.add(spc.getNewContact().getSrcClientId());
                    }
                }
            }
        }
        return toClients;
    }

    @Override
    public void recordStream(WSMessage wsMessage) {
        if(wsMessage.getContent().equals("1")){
            NewPeerConnectionClient.record = true;
        }else{
            NewPeerConnectionClient.record = false;
        }

    }

    @Override
    public void stopRecordStream(WSMessage wsMessage) {
        NewPeerConnectionClient.record = false;
    }


    @Override
    public void playVideo(WSMessage wsMessage) {
        client2PeerConnectionService.PlayVideo("");
    }

    @Override
    public void dispatch(WSMessage wsMessage) {

        //wsMessage.getSClientId(), wsMessage.getTClientId();
    }

    @Override
    public void sipCall(WSMessage wsMessage, String singleServerId) {
        //JSONObject content = JSONObject.parseObject(wsMessage.getContent());
        String srcClient = wsMessage.getSClientId();
        String toClient = wsMessage.getTClientId();
        client2PeerConnectionService.parseSip(srcClient, toClient, "1013", "1012");
    }
}
