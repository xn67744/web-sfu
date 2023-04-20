package dev.onvoid.webrtc.mqtt.model;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

@Data
public class JanusResponseMessagePlugData implements Serializable {

    private String videoroom;
    private Long room;
    private String display;
    private Long id;
    private List<Participant> participants;
}
