package dev.onvoid.webrtc.mqtt.model;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

@Data
public class JanusSendMessageData implements Serializable {
    private String id;
    private String display;
    private Boolean publisher;
    private Boolean talking;
    private String videoroom;
    private String room;
    private List<Participant> participants;

}
