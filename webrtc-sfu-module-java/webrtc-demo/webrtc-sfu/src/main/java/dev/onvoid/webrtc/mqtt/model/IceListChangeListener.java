package dev.onvoid.webrtc.mqtt.model;

import dev.onvoid.webrtc.mqtt.handle.JanusMessageWebSocketHandler;

public class IceListChangeListener implements ListChangeListener{

    public JanusMessageWebSocketHandler handler;


    @Override
    public void onAdd(Object item) {

    }

    @Override
    public void onRemove(Object item) {

    }

    @Override
    public void onUpdate(int index, Object oldValue, Object newValue) {

    }

    public void setHandler(JanusMessageWebSocketHandler handler) {
        this.handler = handler;
    }
}
