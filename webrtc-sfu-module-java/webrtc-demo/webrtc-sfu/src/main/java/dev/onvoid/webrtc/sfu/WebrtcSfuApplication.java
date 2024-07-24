package dev.onvoid.webrtc.sfu;

import dev.onvoid.webrtc.NativeRtpReceiver;
import dev.onvoid.webrtc.sfu.service.MyJainSipClientListener;
import dev.onvoid.webrtc.sfu.websocket.WebSocket;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableMBeanExport;
import org.springframework.jmx.support.RegistrationPolicy;
import org.springframework.util.CollectionUtils;
import sipserver.com.core.sip.parameter.param.RCDevice;
import sipserver.com.core.sip.server.JainSipClient;

import java.util.HashMap;
import java.util.List;

@SpringBootApplication(scanBasePackages = {"dev.onvoid"})
//@EnableDiscoveryClient //支持微服务框架
@EnableMBeanExport(registration = RegistrationPolicy.IGNORE_EXISTING)
public class WebrtcSfuApplication {

    public static JainSipClient testJainSipClient;

    public static HashMap<String, Object> configuration = new HashMap<String, Object>();

    public static NativeRtpReceiver nativeRtpReceiver;

    public static void main(String[] args) {
        ApplicationContext applicationContext = SpringApplication.run(WebrtcSfuApplication.class);
        WebSocket.setSignalHandle(applicationContext);
        nativeRtpReceiver = new NativeRtpReceiver();
    }


    //@Bean
    public CommandLineRunner commandLineRunner(ApplicationContext ctx) {
        return args -> {
            try {
                testJainSipClient = new JainSipClient("测试sip终端", "D:\\codes\\workspace-mayun\\webrtc-sfu\\webrtc-sfu-module-java\\webrtc-sip-gateway");
                //List<String> ips = testJainSipClient.getIPV4AllLocalHostIP("TAP-Windows Adapter V9");
                List<String> ips = testJainSipClient.getIPV4AllLocalHostIP("Intel(R) Wi-Fi 6 AX201 160MHz");
                if(!CollectionUtils.isEmpty(ips)){
                    configuration.put(RCDevice.ParameterKeys.SIGNALING_DOMAIN,  "192.168.1.7:55060");
                    configuration.put(RCDevice.ParameterKeys.SIGNALING_USERNAME,"1014");
                    configuration.put(RCDevice.ParameterKeys.SIGNALING_PASSWORD, "1111");
                    testJainSipClient.open("10.168.7.229", configuration, new MyJainSipClientListener());
                    testJainSipClient.register(Long.toString(System.currentTimeMillis()));
                }
            } catch (Exception e) {
                // TODO Auto-generated catch block
                System.out.println("commandLineRunner ee :" + e);
                e.printStackTrace();
            }
        };
    }

}