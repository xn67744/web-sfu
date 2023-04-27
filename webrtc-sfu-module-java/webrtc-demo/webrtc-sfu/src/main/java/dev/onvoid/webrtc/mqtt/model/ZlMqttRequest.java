package dev.onvoid.webrtc.mqtt.model;

import lombok.Data;

@Data
public class ZlMqttRequest {

    private String cmd;

    private String to;

    private Long from;

    private String name;

    private String sessionId;

    private Long timestamp;

    private ZlMqttRequestData data;
}
