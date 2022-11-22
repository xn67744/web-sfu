package dev.onvoid.webrtc.sfu;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.EnableMBeanExport;
import org.springframework.jmx.support.RegistrationPolicy;

@SpringBootApplication(scanBasePackages = {"dev.onvoid"})
//@EnableDiscoveryClient //支持微服务框架
@EnableMBeanExport(registration = RegistrationPolicy.IGNORE_EXISTING)
public class WebrtcSfuApplication {

    public static void main(String[] args) {
        SpringApplication.run(WebrtcSfuApplication.class);
    }
}