package dev.onvoid.webrtc.mqtt.model;

import lombok.Data;

import java.io.Serializable;

@Data
public class PluginData implements Serializable {
    private String plugin;
    private JanusResponseMessagePlugData data;
    private Jsep jsep;

    // getter 和 setter 方法
}