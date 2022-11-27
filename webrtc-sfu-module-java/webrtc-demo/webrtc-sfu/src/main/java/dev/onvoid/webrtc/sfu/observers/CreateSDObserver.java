package dev.onvoid.webrtc.sfu.observers;

import com.alibaba.fastjson.JSONObject;
import dev.onvoid.webrtc.CreateSessionDescriptionObserver;
import dev.onvoid.webrtc.RTCSessionDescription;
import dev.onvoid.webrtc.SetSessionDescriptionObserver;
import dev.onvoid.webrtc.sfu.enums.MsgType;
import dev.onvoid.webrtc.sfu.model.WSMessage;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionClient;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.ExecutorService;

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
        log.debug(description.sdp);
        executor.execute(() -> {
            client.getRTCPeerConnection().setLocalDescription(description, new SetSessionDescriptionObserver() {

                @Override
                public void onSuccess() {
                    try {
                        WSMessage wsMsg = new WSMessage(MsgType.sdp, JSONObject.toJSONString(description), "");
                        client.sendWSMsgById(wsMsg);
                    }
                    catch (Exception e) {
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
