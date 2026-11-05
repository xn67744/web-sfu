package com.mti.webrtc.sfu;

import com.mti.webrtc.sfu.config.SfuProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(SfuProperties.class)
public class SfuServerApplication {

	public static void main(String[] args) {
		SpringApplication.run(SfuServerApplication.class, args);
	}
}
