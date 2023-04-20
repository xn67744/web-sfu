package dev.onvoid.webrtc.mqtt.model;

import lombok.Data;

import java.io.Serializable;

@Data
public class JanusResponseMessage implements Serializable {
    private String janus;
    private String transaction;
    private Long session_id;
    private Long  sender;
    private PluginData plugindata;
    private Jsep jsep;
    private Object data;
}