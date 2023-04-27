package dev.onvoid.webrtc.mqtt.model;

import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;

@Data
@Accessors(chain = true)
public class Candidate implements Serializable{
    private String candidate;
    private String sdpMid;
    private Integer sdpMLineIndex;
    private Boolean completed;
}
