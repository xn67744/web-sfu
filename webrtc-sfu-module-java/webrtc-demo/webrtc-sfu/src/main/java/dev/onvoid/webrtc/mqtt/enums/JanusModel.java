package dev.onvoid.webrtc.mqtt.enums;

public enum  JanusModel {

    CREATE(1),
    PULL(2),
    PUSH(3);


    private Integer value;

    private JanusModel(Integer value){
        this.value = value;
    }
}
