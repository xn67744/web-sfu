package dev.onvoid.webrtc.sfu;

import dev.onvoid.webrtc.sfu.service.SignalHandle;
import dev.onvoid.webrtc.sfu.websocket.WebSocket;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.EnableMBeanExport;
import org.springframework.jmx.support.RegistrationPolicy;

@SpringBootApplication(scanBasePackages = {"dev.onvoid"})
//@EnableDiscoveryClient //支持微服务框架
@EnableMBeanExport(registration = RegistrationPolicy.IGNORE_EXISTING)
public class WebrtcSfuApplication {

    public static void main(String[] args) {
        ApplicationContext applicationContext = SpringApplication.run(WebrtcSfuApplication.class);
        WebSocket.setSignalHandle(applicationContext);
    }
}