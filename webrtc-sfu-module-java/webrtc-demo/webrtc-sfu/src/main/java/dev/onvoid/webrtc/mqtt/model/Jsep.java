package dev.onvoid.webrtc.mqtt.model;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import lombok.Data;

import java.io.Serializable;

@Data
public class Jsep implements Serializable {
    private String type;
    private String sdp;

    // getter 和 setter 方法
}
