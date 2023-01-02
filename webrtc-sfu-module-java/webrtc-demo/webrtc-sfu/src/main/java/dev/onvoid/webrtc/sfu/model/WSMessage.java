package dev.onvoid.webrtc.sfu.model;

import dev.onvoid.webrtc.sfu.enums.MsgType;
import lombok.Data;

import java.io.Serializable;

@Data
public class WSMessage implements Serializable {

    private MsgType type;

    private String content;

    private String sClientId;

    private String tClientId;

    private int pctype;

    public WSMessage(){

    }

    public WSMessage(MsgType type, String content, String sClientId, String tClientId){
        this.type = type;
        this.content = content;
        this.sClientId = sClientId;
        this.tClientId = tClientId;
    }
}

