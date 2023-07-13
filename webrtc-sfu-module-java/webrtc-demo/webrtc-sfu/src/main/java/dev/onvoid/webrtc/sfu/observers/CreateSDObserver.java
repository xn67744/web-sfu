package dev.onvoid.webrtc.sfu.observers;

import com.alibaba.fastjson.JSONObject;
import dev.onvoid.webrtc.CreateSessionDescriptionObserver;
import dev.onvoid.webrtc.RTCSessionDescription;
import dev.onvoid.webrtc.SetSessionDescriptionObserver;
import dev.onvoid.webrtc.mqtt.handle.JanusMessageWebSocketHandler;
import dev.onvoid.webrtc.mqtt.handle.MqttMessageWebSocketHandler;
import dev.onvoid.webrtc.sfu.WebrtcSfuApplication;
import dev.onvoid.webrtc.sfu.enums.MsgType;
import dev.onvoid.webrtc.sfu.model.NewContact;
import dev.onvoid.webrtc.sfu.model.WSMessage;
import dev.onvoid.webrtc.sfu.net.EndPointClient;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionClient;
import dev.onvoid.webrtc.sfu.service.SignalHandle;
import dev.onvoid.webrtc.sfu.utils.SipUtils;
import lombok.extern.slf4j.Slf4j;
import sipserver.com.core.sip.parameter.param.RCConnection;

import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

@Slf4j
public class CreateSDObserver implements CreateSessionDescriptionObserver {

    private NewPeerConnectionClient client;
    private ExecutorService executor;

    public CreateSDObserver(NewPeerConnectionClient client, ExecutorService executor){
        this.client = client;
        this.executor = executor;
    }

    @Override
    public void onSuccess(RTCSessionDescription description) {
        //log.debug("sdp 创建内容："+description.sdp);
        this.executor.execute(() -> {
            client.getRTCPeerConnection().setLocalDescription(description, new SetSessionDescriptionObserver() {
                @Override
                public void onSuccess() {
                    try {
                        System.out.println("onSuccess");
                        SignalHandle signalHandle = client.getSignalHandle();
                        if (null != signalHandle) {
                            if (client.getNewContact().getType() == NewContact.PeerConnectionDirect.RECIVE.getType()) {
                                String[] singleServerIds = MqttMessageWebSocketHandler.sendTopic.split("/");
                                if (client.getNewContact().getSrcClientId().equals(singleServerIds[singleServerIds.length - 1])) {
                                    JanusMessageWebSocketHandler.answerSdp = JSONObject.toJSONString(description);
                                } else if (client.getNewContact().getSrcClientId().equals(WebrtcSfuApplication.configuration.get(RCConnection.ParameterKeys.CONNECTION_PEER))) {
                                    WebrtcSfuApplication.configuration.put("sdp", SipUtils.generateSipSdp(description, null));
                                } else {
                                    WSMessage wsMsg = new WSMessage(MsgType.sdp, JSONObject.toJSONString(description), "", client.getNewContact().getSrcClientId());
                                    signalHandle.sendOneMessage(client.getNewContact().getSrcClientId(), JSONObject.toJSONString(wsMsg));
                                }
                            } else {
                                System.out.println("----------->" + client.getNewContact().toString() + ":" + Optional.ofNullable(WebrtcSfuApplication.configuration.get(RCConnection.ParameterKeys.CONNECTION_PEER)).map(i -> (String) i).orElse("null"));
                                String[] singleServerIds = MqttMessageWebSocketHandler.sendTopic.split("/");
                                if (client.getNewContact().getToClientId().equals(singleServerIds[singleServerIds.length - 1])) {
                                    JanusMessageWebSocketHandler.offerSdp = JSONObject.toJSONString(description);
                                } else if (client.getNewContact().getToClientId().equals(WebrtcSfuApplication.configuration.get(RCConnection.ParameterKeys.CONNECTION_PEER))) {
                                    WebrtcSfuApplication.configuration.put("sdp", SipUtils.generateSipSdp(description, null));
                                } else {
                                    WSMessage wsMsg = new WSMessage(MsgType.sdp, JSONObject.toJSONString(description), client.getNewContact().getSrcClientId(), client.getNewContact().getToClientId());
                                    signalHandle.sendOneMessage(client.getNewContact().getToClientId(), JSONObject.toJSONString(wsMsg));
                                }
                            }
                        }
                    } catch (Exception e) {
                        log.error("Send RTCSessionDescription failed");
                    }
                }

                @Override
                public void onFailure(String error) {
                    log.error("answer error:" + error);
                }
            });
        });
    }

    @Override
    public void onFailure(String error) {
        executor.execute(() -> {
            log.error("Create RTCSessionDescription failed: " + error);
        });
    }

}
