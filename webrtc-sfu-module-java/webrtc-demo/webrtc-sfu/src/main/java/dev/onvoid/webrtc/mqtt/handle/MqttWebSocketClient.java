package dev.onvoid.webrtc.mqtt.handle;

import com.alibaba.fastjson.JSONObject;
import dev.onvoid.webrtc.mqtt.enums.JanusModel;
import dev.onvoid.webrtc.mqtt.model.JanusSendMessage;
import dev.onvoid.webrtc.mqtt.model.ZlMqttResponseData;
import dev.onvoid.webrtc.sfu.service.Client2PeerConnectionService;
import dev.onvoid.webrtc.sfu.service.ParseContextService;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.paho.client.mqttv3.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.client.WebSocketConnectionManager;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;

@Slf4j
@Component
public class MqttWebSocketClient implements MqttCallback {

    private MqttClient client;

    @Autowired
    private Client2PeerConnectionService client2PeerConnectionService;

    @Autowired
    private ParseContextService parseContextService;

    public static Long roomId;


    public void init() {
        try {
            String brokerUrl = "wss://shdb-mqtt.intcity.com.cn:8084/mqtt";
            client = new MqttClient(brokerUrl, MqttClient.generateClientId());
            client.setCallback(this);
            MqttConnectOptions options = new MqttConnectOptions();
            options.setAutomaticReconnect(true);
            options.setCleanSession(true);
            options.setConnectionTimeout(30);
            options.setKeepAliveInterval(45);
            //下面两个存在就加上
            options.setUserName("ypcydd02");
            options.setPassword("Aa123456".toCharArray());
            if (!client.isConnected()) {
                try {
                    client.connect(options);
                    log.info("mqtt Connected!");
                } catch (MqttException e) {
                    e.printStackTrace();
                }
            } else {
                log.info("mqttClient is error");
            }
        } catch (MqttException e) {
            e.printStackTrace();
        }
    }

    @Override
    public void connectionLost(Throwable cause) {
        cause.printStackTrace();
        log.info("Connection lost: " + cause.getMessage());
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) throws Exception {
        log.info("Received MQTT Message  topic " + topic + " <--- " + new String(message.getPayload()));
        if(topic.equals(MqttMessageWebSocketHandler.reciveTopic)){
            JSONObject response = JSONObject.parseObject(new String(message.getPayload()));
            JSONObject jsonData = response.getJSONObject("data");
            if(null != jsonData){
                ZlMqttResponseData data = JSONObject.parseObject(jsonData.toJSONString(), ZlMqttResponseData.class);
                if(!StringUtils.isEmpty(data.getMediaId())){
                    StandardWebSocketClient client = new SslWebSocketClient().createWebSocketClientWithSsl();
                    JanusMessageWebSocketHandler janusMessageWebSocketHandler = new JanusMessageWebSocketHandler(client2PeerConnectionService, parseContextService);
                    janusMessageWebSocketHandler.init(JanusModel.PULL);
                    WebSocketConnectionManager connectionManager = new WebSocketConnectionManager(client, janusMessageWebSocketHandler, jsonData.getString("server"));
                    connectionManager.setHeaders(janusMessageWebSocketHandler.getWebSocketHttpHeaders());
                    connectionManager.start();
                    log.info("mqtt runing : "+connectionManager.isRunning());
                    Thread.sleep(1000);
                    new Thread(()-> {
                        while(true) {
                            JSONObject jsonObject = new JSONObject();
                            jsonObject.put("cmd", "heatbeat");
                            jsonObject.put("to", jsonData.get("userId"));
                            jsonObject.put("from", response.get("to"));
                            jsonObject.put("name", "");
                            publish(MqttMessageWebSocketHandler.sendTopic, jsonObject.toJSONString());
                            try {
                                Thread.sleep(1000);
                            } catch (InterruptedException e) {
                                e.printStackTrace();
                            }
                        }
                    }).start();
                    JanusSendMessage sendMessage = new JanusSendMessage();
                    sendMessage.setJanus("create");
                    sendMessage.setTransaction(JanusMessageWebSocketHandler.generateRandomString(12));
                    String sendMSG = JSONObject.toJSONString(sendMessage);
                    janusMessageWebSocketHandler.getCurrentCmd().put(sendMessage.getTransaction(), sendMessage.getJanus());
                    janusMessageWebSocketHandler.sendMessage(sendMSG);
                    log.info("Send janus Message  (" + janusMessageWebSocketHandler.getModel().name() + ")--->" + sendMSG);
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException e) {
                        e.printStackTrace();
                    }
                    roomId = jsonData.getLong("roomId");
                    log.info("roomId:"+roomId);
                }
            }
        }

    }

    @Override
    public void deliveryComplete(IMqttDeliveryToken token) {
        log.info("Message delivered: " + token.getMessageId());
    }

    public void subscribe(String topic) {
        try {
            log.info("建立mqtt通道:"+topic);
            client.subscribe(topic);
        } catch (MqttException e) {
            e.printStackTrace();
        }
    }

    public void publish(String topic, String payload) {
        try {
            log.info("Send MQTT Message topic "+topic+" -->" + payload);
            MqttMessage message = new MqttMessage(payload.getBytes());
            client.publish(topic, message);
        } catch (MqttException e) {
            e.printStackTrace();
        }
    }


}