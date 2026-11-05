package sipserver.com.executer.starter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;

import sipserver.com.core.sip.server.JainSipClient;


@SpringBootApplication(scanBasePackages = { "sipserver.com" })
public class ApplicationStarter {

	private static final Logger log = LoggerFactory.getLogger(ApplicationStarter.class);

	public static void main(String[] args) {
		SpringApplication.run(ApplicationStarter.class, args);
	}

	public static JainSipClient testJainSipClient;
	@Bean
	public CommandLineRunner commandLineRunner(ApplicationContext ctx) {
		return args -> {
			log.info("commandLineRunner 0");
			try {
				String logDir = System.getProperty("sip.demo.logDir",
						System.getProperty("user.dir") + "/logs");
				testJainSipClient = new JainSipClient("sip-gateway-demo", logDir);
			} catch (Exception e) {
				log.error("commandLineRunner failed", e);
			}
			
		};
	}

}
