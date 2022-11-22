package dev.onvoid.webrtc.sfu.model;

import dev.onvoid.webrtc.sfu.websocket.WebSocket;
import lombok.Data;

import javax.websocket.Session;

@Data
public class NewContact {
    /**
     * 当前websockId;
     */
    private String websockId;

    /**
     * 当前EndPoint的userId
     */
    private String userId;

    /**
     * 通道类型 1:发送，2：接收
     */
    private int type;

    public static final int send = 1;

    public static final int recive = 2;


    public NewContact(){

    }

    public NewContact(String userId){
        this.userId = userId;
    }
}
