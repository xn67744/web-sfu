package dev.onvoid.webrtc.sfu.net;

import lombok.Data;

import javax.websocket.Session;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 每个终端的
 */
@Data
public class EndPointClient {

    /**
     * 将流发送给其他的PC -- offer端
     */
    private NewPeerConnectionClient sendPeerConnection;

    /**
     * 接收外部传进来的流 -- answer端
     */
    private NewPeerConnectionClient recivePeerConnection;

    private String userId;

    private Session webSocketSession;
}
