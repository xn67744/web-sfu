package dev.onvoid.webrtc.mqtt.model;

import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serializable;

@Data
@Accessors(chain = true)
public class JanusSendMessage implements Serializable {
    private String janus;
    private String transaction;
    private Long session_id;
    private Long handle_id;
    private String media;
    private Boolean uplink;
    private String plugin;
    private Object body;
    private Jsep jsep;
    private Candidate candidate;

    // Getters and Setters
}