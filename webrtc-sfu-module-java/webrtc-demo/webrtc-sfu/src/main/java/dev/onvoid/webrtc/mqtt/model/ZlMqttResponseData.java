package dev.onvoid.webrtc.mqtt.model;

import lombok.Data;

import java.io.Serializable;

@Data
public class ZlMqttResponseData implements Serializable {

    private Long mediaId;

    private Long roomId;

    private String server;

    private String serverPub;

    private Long userId;
}
