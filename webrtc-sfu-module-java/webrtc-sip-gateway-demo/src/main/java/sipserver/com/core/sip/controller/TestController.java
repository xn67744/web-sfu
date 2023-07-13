package sipserver.com.core.sip.controller;

import org.springframework.stereotype.Controller;
import org.springframework.util.CollectionUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import sipserver.com.core.sip.parameter.param.RCConnection;
import sipserver.com.core.sip.parameter.param.RCDevice;
import sipserver.com.core.sip.server.listener.MyJainSipCallListener;
import sipserver.com.core.sip.server.listener.MyJainSipClientListener;
import sipserver.com.executer.starter.ApplicationStarter;

import java.util.HashMap;
import java.util.List;

@Controller
@RequestMapping("/sip/test")
public class TestController {

    public HashMap<String, Object> configuration = new HashMap<String, Object>();

    @GetMapping("/open")
    public String init()
    {
        try {
            List<String> ips = ApplicationStarter.testJainSipClient.getIPV4AllLocalHostIP("TAP-Windows Adapter V9");
            if(!CollectionUtils.isEmpty(ips)){
                configuration.put(RCDevice.ParameterKeys.SIGNALING_DOMAIN,  "10.168.4.231:55060");
                configuration.put(RCDevice.ParameterKeys.SIGNALING_USERNAME,"1042");
                configuration.put(RCDevice.ParameterKeys.SIGNALING_PASSWORD, "1111");
                ApplicationStarter.testJainSipClient.open(ips.get(0), configuration, new MyJainSipClientListener());
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return "true";
    }

    @GetMapping("/register")
    public String register()
    {
        try {
            ApplicationStarter.testJainSipClient.register(Long. toString(System.currentTimeMillis()));
        } catch (Exception e) {
            e.printStackTrace();
        }
        return "true";
    }

    @GetMapping("/unregister")
    public String unregister()
    {
        try {
            //configuration.put("JOB-ID",  callId);
            ApplicationStarter.testJainSipClient.close(Long. toString(System.currentTimeMillis()));
        } catch (Exception e) {
            e.printStackTrace();
        }
        return "true";
    }

    @GetMapping("/invite")
    public String invite()
    {
        try {
            configuration.put(RCConnection.ParameterKeys.CONNECTION_PEER, "1041");
            ApplicationStarter.testJainSipClient.call(Long.toString(System.currentTimeMillis()), configuration, new MyJainSipCallListener());
        } catch (Exception e) {
            e.printStackTrace();
        }
        return "true";
    }

}
