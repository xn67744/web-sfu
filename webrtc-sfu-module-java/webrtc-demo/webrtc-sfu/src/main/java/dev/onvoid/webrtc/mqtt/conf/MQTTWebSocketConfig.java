package dev.onvoid.webrtc.mqtt.conf;

import com.alibaba.fastjson.JSONObject;
import dev.onvoid.webrtc.mqtt.handle.MqttMessageWebSocketHandler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

import javax.annotation.Resource;

//@Configuration
//@EnableWebSocket
public class MQTTWebSocketConfig implements WebSocketConfigurer {

    @Autowired
    private RestTemplate restTemplate;

    @Autowired
    private MqttMessageWebSocketHandler mqttHandler;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(mqttWebSocketHandler(), "/mqtt").setAllowedOrigins("*");
    }

    @Bean
    public MqttMessageWebSocketHandler mqttWebSocketHandler() {
        //进行登录
        MqttMessageWebSocketHandler handler = null;
        HttpHeaders httpHeaders = new HttpHeaders();
        httpHeaders.set("token", "eyJhbGciOiJIUzI1NiJ9.eyJpYXQiOjE2NDI1MDY2MzMsInN1YiI6ImFkbWluIiwibG9naW5Vc2VyIjoie1wiaWRcIjpcIjE0ODMzODgxOTA1NzExMDIyMDhcIixcImFjY291bnRcIjpcInlwZGpcIixcIm5hbWVcIjpcIuadqOa1puWvueaOpVwiLFwidHlwZVwiOlwiT1JHQU5JWkFUSU9OXCIsXCJvaWRcIjpcIjU2MFwifSJ9.oxX7CRVUSZ2m4p-MO9K3fv7NHfJcI6tBCoCvlkLLaQI");
        JSONObject body = new JSONObject();
        body.put("loginName", "ypcydd02");
        body.put("password", "afdd0b4ad2ec172c586e2150770fbf9e");
        HttpEntity<JSONObject> entity = new HttpEntity<>(body, httpHeaders);
        ResponseEntity<JSONObject> exchange = restTemplate.exchange("https://shdb-poc.intcity.com.cn:81/wapi/user/loginInfo", HttpMethod.POST,
                entity, JSONObject.class);
        JSONObject exchangeBody = exchange.getBody();
        if (exchangeBody != null){
            JSONObject jsonData = exchangeBody.getJSONObject("data");
            String id = jsonData.getString("id");
            return mqttHandler.init(id);
        }
        return handler;
    }

}
