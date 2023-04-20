package dev.onvoid.webrtc.mqtt.model;

import lombok.Data;

import java.io.Serializable;

@Data
public class Participant implements Serializable {
    private Long id;
    private String display;
    private Boolean publisher;
    private Boolean talking;

    // getter 和 setter 方法
}