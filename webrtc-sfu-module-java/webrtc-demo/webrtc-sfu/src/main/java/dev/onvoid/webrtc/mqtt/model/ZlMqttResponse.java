package dev.onvoid.webrtc.mqtt.model;

import lombok.Data;

import java.io.Serializable;

@Data
public class ZlMqttResponse implements Serializable {

    private ZlMqttResponseData data;

    private String from;

    private int fromUType;

    private String name;

    private String result;

    private String sessionId;

    private String timestamp;

    private String to;

    private int toUType;

    private String topic;
}