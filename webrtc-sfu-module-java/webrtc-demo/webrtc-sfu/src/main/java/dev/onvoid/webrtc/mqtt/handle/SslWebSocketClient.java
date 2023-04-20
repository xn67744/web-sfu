package dev.onvoid.webrtc.mqtt.handle;

import org.springframework.web.socket.client.standard.StandardWebSocketClient;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.security.KeyStore;

public class SslWebSocketClient {

    public StandardWebSocketClient createWebSocketClientWithSsl() throws Exception {
        KeyStore trustStore = KeyStore.getInstance("JKS");
        try (InputStream trustStoreInputStream = getClass().getResourceAsStream("/truststore.jks")) {
            trustStore.load(trustStoreInputStream, "123456".toCharArray());
        }
        TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagerFactory.init(trustStore);
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, trustManagerFactory.getTrustManagers(), null);
        StandardWebSocketClient webSocketClient = new StandardWebSocketClient();
        webSocketClient.getUserProperties().put("org.apache.tomcat.websocket.SSL_CONTEXT", sslContext);
        return webSocketClient;
    }
}





