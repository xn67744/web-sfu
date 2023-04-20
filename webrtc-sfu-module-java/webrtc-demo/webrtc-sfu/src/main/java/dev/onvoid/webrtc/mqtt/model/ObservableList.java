package dev.onvoid.webrtc.mqtt.model;

import java.util.ArrayList;

public class ObservableList<E> extends ArrayList<E> {

    private ListChangeListener listener;

    public void setListChangeListener(ListChangeListener listener) {
        this.listener = listener;
    }

    @Override
    public boolean add(E item) {
        boolean result = super.add(item);
        if (listener != null && result) {
            listener.onAdd(item);
        }
        return result;
    }

    @Override
    public E remove(int index) {
        E item = super.remove(index);
        if (listener != null && item != null) {
            listener.onRemove(item);
        }
        return item;
    }

    @Override
    public E set(int index, E element) {
        E oldValue = super.set(index, element);
        if (listener != null && oldValue != null) {
            listener.onUpdate(index, oldValue, element);
        }
        return oldValue;
    }
}