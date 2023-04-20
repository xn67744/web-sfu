package dev.onvoid.webrtc.mqtt.model;

public interface ListChangeListener {
    void onAdd(Object item);
    void onRemove(Object item);
    void onUpdate(int index, Object oldValue, Object newValue);
}
