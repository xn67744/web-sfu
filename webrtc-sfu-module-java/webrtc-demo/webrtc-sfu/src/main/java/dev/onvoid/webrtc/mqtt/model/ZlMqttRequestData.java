package dev.onvoid.webrtc.mqtt.model;

import lombok.Data;

@Data
public class ZlMqttRequestData {

    private String calltype;

    private String server;

    private Long roomId;

    private Long userId;

    private boolean audio;

    private boolean video;

    private String videoRatio;

}
