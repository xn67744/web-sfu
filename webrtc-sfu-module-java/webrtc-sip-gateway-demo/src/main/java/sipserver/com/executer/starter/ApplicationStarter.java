package sipserver.com.executer.starter;

import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.web.socket.server.standard.ServerEndpointExporter;
import org.springframework.web.socket.server.standard.ServerEndpointRegistration;

import sipserver.com.core.sip.server.JainSipCall;
import sipserver.com.core.sip.server.JainSipClient;


@SpringBootApplication(scanBasePackages = { "sipserver.com" })
public class ApplicationStarter {

	public static void main(String[] args) {
		SpringApplication.run(ApplicationStarter.class, args);
	}

	public static JainSipClient testJainSipClient;
	@Bean
	public CommandLineRunner commandLineRunner(ApplicationContext ctx) {
		return args -> {
			System.out.println("commandLineRunner 0");
			try {
				testJainSipClient = new JainSipClient("测试sip终端", "D:\\codes\\workspace-mayun\\webrtc-sfu\\webrtc-sfu-module-java\\webrtc-sip-gateway");
			} catch (Exception e) {
				// TODO Auto-generated catch block
				System.out.println("commandLineRunner ee :" + e);
				e.printStackTrace();
			}
			
		};
	}

}
