/*
 * TeleStax, Open Source Cloud Communications
 * Copyright 2011-2015, Telestax Inc and individual contributors
 * by the @authors tag.
 *
 * This program is free software: you can redistribute it and/or modify
 * under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation; either version 3 of
 * the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 *
 * For questions related to commercial use licensing, please contact sales@telestax.com.
 *
 */

package sipserver.com.core.sip.server;


import gov.nist.javax.sip.ListeningPointImpl;
import gov.nist.javax.sip.ResponseEventExt;
import gov.nist.javax.sip.SipStackExt;
import gov.nist.javax.sip.clientauthutils.AuthenticationHelper;
import gov.nist.javax.sip.message.SIPMessage;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import sipserver.com.core.sip.parameter.param.RCClient;
import sipserver.com.core.sip.parameter.param.RCConnection;
import sipserver.com.core.sip.parameter.param.RCDevice;
import sipserver.com.core.sip.exceptions.JainSipException;
import sipserver.com.core.sip.server.listener.JainSipCallListener;
import sipserver.com.core.sip.server.listener.JainSipClientListener;

import javax.sip.*;
import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;


@Slf4j
@Data
public class JainSipClient implements SipListener {


   public JainSipClientListener listener;
   JainSipMessageBuilder jainSipMessageBuilder;
   JainSipJobManager jainSipJobManager;
   HashMap<String, Object> configuration;
   // any client context that is not configuration related, like the rport
   HashMap<String, Object> jainSipClientContext;
   private static boolean clientOpened = false;
   // android handler token to identify registration refresh posts
   private final int REGISTER_REFRESH_HANDLER_TOKEN = 1;
   // Register expiry in seconds
   private final int DEFAULT_REGISTER_EXPIRY_PERIOD = 3600;
   private final int DEFAULT_LOCAL_SIP_PORT = 5090;
   private final int HEARTBEAT_INTERVAL = 30;//心跳间隔（秒）
   // the registration refresh needs to happen sooner than expiry to make sure that the client has a registration at all times. Let's
   // set it to EXPIRY - 50 seconds. TODO: in the future we could randomize this so that for example it is between half the expiry
   // and full expiry (in this example, a random between [30, 60] seconds) to avoid having all android clients refreshing all at
   // the same time and stressing Restcomm. Actually this is how Sofia SIP in restcomm-ios-sdk does it by default. Value is in seconds
   final int REGISTER_REFRESH_MINUS_INTERVAL = 50;
   // how long after we force close the client if it takes too long to process JainSipClient.close()
   static final int FORCE_CLOSE_INTERVAL = 3000;

   // JAIN SIP entities
   private SipFactory jainSipFactory;
   private SipStack jainSipStack;
   public ListeningPointImpl jainSipListeningPoint;
   public SipProvider jainSipProvider;
   private String clientName;
   private String logPath;
   // address passed to open(); the listening point binds to it
   private String localIp;
   private String offerSdp;
   private String answerSdp;

   private ScheduledExecutorService heartService;


   public JainSipClient(String clientName, String logPath) {
      this.clientName = clientName;
      this.logPath = logPath;
   }

   // -- Published API
   public void open(String ip, final HashMap<String, Object> configuration, final JainSipClientListener listener) {
      try {
         this.listener = listener;
         this.localIp = ip;
         Properties prop = new Properties();
         prop.setProperty("javax.sip.STACK_NAME", clientName);
         prop.setProperty("javax.sip.IP_ADDRESS", ip);
         prop.setProperty("gov.nist.javax.sip.TRACE_LEVEL", "16");
         prop.setProperty("gov.nist.javax.sip.DEBUG_LOG", logPath+"sipclientdebug.txt");
         prop.setProperty("gov.nist.javax.sip.SERVER_LOG", logPath+"sipclientlog.txt");
         JainSipClient.this.configuration = configuration;
         jainSipFactory = SipFactory.getInstance();
         jainSipFactory.setPathName("gov.nist");
         jainSipFactory.createMessageFactory();
         jainSipFactory.createHeaderFactory();
         jainSipFactory.createAddressFactory();
         jainSipStack = jainSipFactory.createSipStack(prop);
         //创建内容构造器
         jainSipMessageBuilder = new JainSipMessageBuilder();
         JainSipMessageBuilder.normalizeDomain(configuration,
                 configuration.containsKey(RCDevice.ParameterKeys.SIGNALING_SECURE_ENABLED) &&
                         (boolean) configuration.get(RCDevice.ParameterKeys.SIGNALING_SECURE_ENABLED));
         jainSipJobManager = new JainSipJobManager(JainSipClient.this);
      } catch (PeerUnavailableException e) {
         e.printStackTrace();
      }
   }


   public void register(final String jobId) {
      jainSipJobManager.add(jobId, JainSipJob.Type.TYPE_OPEN, configuration);
   }

   public void close(final String jobId) {
      if (JainSipClient.clientOpened) {
         jainSipJobManager.removeAll();
         if (configuration.containsKey(RCDevice.ParameterKeys.SIGNALING_DOMAIN)
                 && !"".equals(configuration.get(RCDevice.ParameterKeys.SIGNALING_DOMAIN))) {
            jainSipJobManager.add(jobId, JainSipJob.Type.TYPE_CLOSE, JainSipClient.this.configuration);
         } else {
            // registrar-less, just shutdown and notify UI thread
            try {
               jainSipClientUnbind();
               jainSipClientStopStack();
               listener.onClientClosedEvent(jobId, RCClient.ErrorCodes.SUCCESS, RCClient.errorText(RCClient.ErrorCodes.SUCCESS));
            } catch (JainSipException e) {
               e.printStackTrace();
               listener.onClientClosedEvent(jobId, e.errorCode, e.errorText);
            }
         }
      }
   }

   public void reconfigure(final String jobId, final HashMap<String, Object> parameters, final JainSipClientListener listener) {

   }

   // ------ Call-related methods
   public void call(final String jobId, final HashMap<String, Object> parameters, final JainSipCallListener listener) {
      log.info("call(): jobId: " + jobId + ", username: " + parameters.toString());
      try {
         jainSipMessageBuilder.normalizePeer(parameters, configuration, jainSipListeningPoint);
         JainSipCall jainSipCall = new JainSipCall(JainSipClient.this, listener);
         jainSipCall.open(jobId, parameters);
      } catch (JainSipException e) {
         listener.onCallErrorEvent(jobId, e.errorCode, e.errorText);
      }
   }

   public void accept(final String jobId, final HashMap<String, Object> parameters, final JainSipCallListener listener) {
         log.info("accept(): jobId: " + jobId + ", parameters: " + parameters.toString());
         JainSipJob jainSipJob = jainSipJobManager.get(jobId);
         if (jainSipJob == null) {
            throw new RuntimeException("Error accepting a call that doesn't exist in job manager, jobId: " + jobId);
         }
         jainSipJob.jainSipCall.accept(jainSipJob, parameters);
   }

   public void disconnect(final String jobId, final String reason, final JainSipCallListener listener) {
         log.info("disconnect(): jobId: " + jobId + ", reason: " + reason);
         JainSipJob jainSipJob = jainSipJobManager.get(jobId);
         // There are cases where a call legitimately fails before a job is created (an example is when invalid SIP URI is used, where RCConnection will return error
         // to the User but the user still needs to disconnect() manually), hence this will return null and
         // in those cases we don't need to do anything
         if (jainSipJob != null) {
            jainSipJob.jainSipCall.disconnect(jainSipJob, reason);
         } else {
            // let's emit a warning just in case we hit an actual error case with this
            log.info("disconnect(): job doesn't exist for the call; this can be a valid scenario");
         }
   }

   public void sendDigits(final String jobId, final String digits) {
         log.info("sendDigits(): jobId: " + jobId + ", digits: " + digits);
         JainSipJob jainSipJob = jainSipJobManager.get(jobId);
         jainSipJob.jainSipCall.sendDigits(jainSipJob, digits);
   }

   // ------ Message-related methods
   public void sendMessage(final String jobId, final HashMap<String, Object> parameters) {
         log.info("sendMessage(): jobId: " + jobId + ", parameters: " + parameters.toString());
         try {
            jainSipMessageBuilder.normalizePeer(parameters, configuration, jainSipListeningPoint);

            Transaction transaction = jainSipClientSendMessage(parameters);
            jainSipJobManager.add(jobId, JainSipJob.Type.TYPE_MESSAGE, transaction, parameters, null);
         } catch (JainSipException e) {
            listener.onClientMessageReply(jobId, e.errorCode, e.errorText);
         }
   }

   // ------ Internal APIs
   // Setup JAIN networking facilities
   public void jainSipClientBind(HashMap<String, Object> parameters) throws JainSipException {
      log.info("bind()");
      if (jainSipListeningPoint == null) {

         // new network interface is up, let's retrieve its ip address
         String transport = "udp";
         if (configuration.containsKey(RCDevice.ParameterKeys.SIGNALING_SECURE_ENABLED) && (Boolean) parameters.get(RCDevice.ParameterKeys.SIGNALING_SECURE_ENABLED)) {
            transport = "tls";
            //transport = "wss";
         }

         Integer port = DEFAULT_LOCAL_SIP_PORT;
         if (parameters.containsKey(RCDevice.ParameterKeys.SIGNALING_LOCAL_PORT)) {
            port = (Integer) parameters.get(RCDevice.ParameterKeys.SIGNALING_LOCAL_PORT);
         }

         try {
            List<String> ips = localIp != null && !localIp.isEmpty()
                    ? Collections.singletonList(localIp)
                    : getIPV4AllLocalHostIP("Intel(R) Wi-Fi 6 AX201 160MHz");
            if (ips == null || ips.isEmpty()) {
               throw new JainSipException(RCClient.ErrorCodes.ERROR_DEVICE_FAILED_TO_START_NETWORKING,
                       "no local IP address to bind the SIP listening point to");
            }
            jainSipListeningPoint = (ListeningPointImpl) jainSipStack.createListeningPoint(ips.get(0), port, transport);
            jainSipProvider = jainSipStack.createSipProvider(jainSipListeningPoint);
            jainSipProvider.addSipListener(this);
            jainSipMessageBuilder.initialize(jainSipFactory, jainSipProvider);
            if (heartbeatTarget() != null) {
               heartService = Executors.newSingleThreadScheduledExecutor();
               heartService.scheduleAtFixedRate(heartbeatRunnable, HEARTBEAT_INTERVAL, HEARTBEAT_INTERVAL, TimeUnit.SECONDS);
            }

         } catch (JainSipException e) {
            throw e;
         } catch (Exception e) {
            // 99% this occurs is because the server signaling port is already taken
            e.printStackTrace();
            throw new JainSipException(RCClient.ErrorCodes.ERROR_DEVICE_FAILED_TO_START_NETWORKING, e);
         }
      } else {
         //log.info("jainSipBind(): Error: Listening point already instantiated");
         throw new RuntimeException("Error: listening point already created");
      }
   }

   // keep-alive towards the registrar ("sip:host:port" domain); none when registrar-less
   private String[] heartbeatTarget() {
      Object domain = configuration == null ? null : configuration.get(RCDevice.ParameterKeys.SIGNALING_DOMAIN);
      if (domain == null || domain.toString().isEmpty()) {
         return null;
      }
      String hostPort = domain.toString().replaceAll("^sips?:", "");
      int colon = hostPort.lastIndexOf(':');
      return colon > 0 ? new String[]{hostPort.substring(0, colon), hostPort.substring(colon + 1)}
              : new String[]{hostPort, "5060"};
   }

   private Runnable heartbeatRunnable = new Runnable() {
      @Override
      public void run() {
         String[] target = heartbeatTarget();
         if (target == null) {
            return;
         }
         try {
            jainSipListeningPoint.sendHeartbeat(target[0], Integer.parseInt(target[1]));
         } catch (IOException | NumberFormatException e) {
            log.warn("SIP heartbeat to " + target[0] + ":" + target[1] + " failed: " + e);
         }
      }
   };

   // Release JAIN networking facilities
   public void jainSipClientUnbind() throws JainSipException {
      log.info("unbind()");
      if (heartService != null) {
         heartService.shutdownNow();
         heartService = null;
      }
      if (jainSipListeningPoint != null) {
         try {
            jainSipProvider.removeSipListener(this);
            if (jainSipProvider.getListeningPoints().length > 1) {
               log.info("unbind(): Listening Point count > 1: " + jainSipProvider.getListeningPoints().length);
            }
            jainSipStack.deleteSipProvider(jainSipProvider);
            jainSipStack.deleteListeningPoint(jainSipListeningPoint);

            jainSipListeningPoint = null;
         } catch (ObjectInUseException e) {
            throw new RuntimeException("Failed to tear down networking facilities", e);
         }
      }
   }

   void jainSipClientStartStack() {
      try {
         jainSipStack.start();
         JainSipClient.clientOpened = true;
      } catch (SipException e) {
         throw new RuntimeException("Failed to start the signaling stack", e);
      }
   }

   void jainSipClientStopStack() {
      jainSipStack.stop();
      jainSipMessageBuilder.shutdown();
      jainSipFactory.resetFactory();

        /*
        configuration = null;
        androidContext = null;
        listener = null;
        jainSipFsm = null;
        */

      JainSipClient.clientOpened = false;
   }

   public ClientTransaction jainSipClientRegister(JainSipJob jainSipJob, final HashMap<String, Object> parameters) throws JainSipException {
      log.info("jainSipRegister()");

      // Remember that in the same job we might have multiple REGISTER steps, so we need to reset the auth attempts each time we start a new registration, to make
      // sure the counter isn't messed up
      jainSipJob.resetAuthAttempts();

      // Debug purposes to track the JainSipJob objects
      log.info("jainSipRegister(), jobs status: " + jainSipJobManager.getPrintableJobs());

      int expiry = DEFAULT_REGISTER_EXPIRY_PERIOD;
      if (parameters.containsKey("signaling-register-expiry") && !parameters.get("signaling-register-expiry").equals("")) {
         expiry = (Integer) parameters.get("signaling-register-expiry");
         if (expiry <= REGISTER_REFRESH_MINUS_INTERVAL) {
            log.info("jainSipRegister(): Register expiry period too small, using default: " + DEFAULT_REGISTER_EXPIRY_PERIOD);
            expiry = DEFAULT_REGISTER_EXPIRY_PERIOD;
         }
      }

      ClientTransaction transaction;
      try {
         Request registerRequest = jainSipMessageBuilder.buildRegisterRequest(jainSipListeningPoint, expiry, parameters);
         //log.info("Sending SIP request: \n" + registerRequest.toString());

         // only notify on registering on specific types of jobs, otherwise we would swamp the App with notifications
         if (jainSipJob.type == JainSipJob.Type.TYPE_RECONFIGURE ||
                 jainSipJob.type == JainSipJob.Type.TYPE_RECONFIGURE_RELOAD_NETWORKING ||
                 jainSipJob.type == JainSipJob.Type.TYPE_START_NETWORKING ||
                 jainSipJob.type == JainSipJob.Type.TYPE_RELOAD_NETWORKING) {
            listener.onClientRegisteringEvent(jainSipJob.jobId);
         }

         // Remember that this might block waiting for DNS server
         transaction = this.jainSipProvider.getNewClientTransaction(registerRequest);
         transaction.sendRequest();
      } catch (SipException e) {
         e.printStackTrace();
         if (e.getMessage().contains("Trust anchor for certification path not found")) {
            throw new JainSipException(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_UNTRUSTED_SERVER,
                    RCClient.errorText(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_UNTRUSTED_SERVER), e);
         } else {
            throw new JainSipException(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_COULD_NOT_CONNECT,
                    RCClient.errorText(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_COULD_NOT_CONNECT), e);
         }
      }

      // cancel any pending scheduled registrations (in case this is an on-demand registration and we end up posting to handler on top of the old)
      // schedule a registration update after 'registrationRefresh' seconds
      Runnable runnable = new Runnable() {
         @Override
         public void run() {
            jainSipJobManager.add(Long.toString(System.currentTimeMillis()), JainSipJob.Type.TYPE_REGISTER_REFRESH, parameters);
         }
      };
      ScheduledExecutorService service = Executors.newSingleThreadScheduledExecutor();
      service.schedule(runnable, expiry - REGISTER_REFRESH_MINUS_INTERVAL, TimeUnit.SECONDS);
      return transaction;
   }

   public ClientTransaction jainSipClientUnregister(final HashMap<String, Object> parameters) throws JainSipException {
      log.info("jainSipUnregister()");

      ClientTransaction transaction = null;
      try {

         Request registerRequest = jainSipMessageBuilder.buildRegisterRequest(jainSipListeningPoint, 0, parameters);
//         jainSipJobManager.add(((CallIdHeader)registerRequest.getHeader("Call-ID")).getCallId(), JainSipJob.Type.TYPE_CLOSE, JainSipClient.this.configuration);
         log.info("Sending SIP request: \n" + registerRequest.toString());

         // Remember that this might block waiting for DNS server
         transaction = this.jainSipProvider.getNewClientTransaction(registerRequest);
         transaction.sendRequest();
      } catch (SipException e) {
         throw new JainSipException(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_COULD_NOT_CONNECT,
                 RCClient.errorText(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_COULD_NOT_CONNECT), e);
      }

      return transaction;
   }

   public Transaction jainSipClientSendMessage(final HashMap<String, Object> parameters) throws JainSipException {
      log.info("jainSipClientSendMessage()");

      try {
         Request request = jainSipMessageBuilder.buildMessageRequest((String) parameters.get(RCConnection.ParameterKeys.CONNECTION_PEER),
                 (String) parameters.get("text-message"), jainSipListeningPoint, configuration);
         log.info("Sending SIP request: \n" + request.toString());

         ClientTransaction transaction = this.jainSipProvider.getNewClientTransaction(request);
         transaction.sendRequest();
         return transaction;
      } catch (SipException e) {
         throw new JainSipException(RCClient.ErrorCodes.ERROR_MESSAGE_COULD_NOT_CONNECT,
                 RCClient.errorText(RCClient.ErrorCodes.ERROR_MESSAGE_COULD_NOT_CONNECT), e);
      }
   }

   // Notice that this is used both for registrations and calls
   public void jainSipAuthenticate(JainSipJob jainSipJob, HashMap<String, Object> parameters, ResponseEventExt responseEventExt) throws JainSipException {
      // Notice '401 Unauthorized' response is issued by UASs and registrars, while '407 Proxy Authentication Required' is used by proxy servers
      try {
         String password = (String) parameters.get(RCDevice.ParameterKeys.SIGNALING_PASSWORD);
         if (password == null) {
            password = "";
         }

         AuthenticationHelper authenticationHelper = ((SipStackExt) jainSipStack).getAuthenticationHelper(
                 new JainSipAccountManagerImpl((String) parameters.get(RCDevice.ParameterKeys.SIGNALING_USERNAME),
                         password, responseEventExt.getRemoteIpAddress()), jainSipMessageBuilder.getHeaderFactory());

         // should we retry to REGISTER, this time with creds
         if (jainSipJob.shouldRetry()) {
            ClientTransaction authenticationTransaction = authenticationHelper.handleChallenge(responseEventExt.getResponse(),
                    (ClientTransaction) jainSipJob.transaction, jainSipProvider, 5, true);

            // update previous transaction with authenticationTransaction (remember that previous ended with 407 final response)
            jainSipJob.updateTransaction(authenticationTransaction);
            //log.info("Sending SIP request: \n" + authenticationTransaction.getRequest().toString());
            authenticationTransaction.sendRequest();
            jainSipJob.increaseAuthAttempts();
         } else {
            // our attempt to REGISTER with credentials failed, hence creds are wrong
            // actually this should not happen. Restcomm should return forbidden if the credentials are wrong and not challenge again
            //throw new RuntimeException("Failed to authenticate after max attempts");
            jainSipJob.processFsm(jainSipJob.jobId, JainSipJob.FsmEvents.REGISTER_FAILURE, null, RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_AUTHENTICATION_FORBIDDEN,
                    RCClient.errorText(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_AUTHENTICATION_FORBIDDEN));

         }
      } catch (SipException e) {
         // Got exception when trying to register with a non existing domain (for some reason it didn't break in REGISTER, but in AUTH)
         throw new JainSipException(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_COULD_NOT_CONNECT,
                 RCClient.errorText(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_COULD_NOT_CONNECT), e);
      }
   }

   @Override
   public void processRequest(final RequestEvent requestEvent) {
         Request request = requestEvent.getRequest();
         String callId = ((CallIdHeader) request.getHeader("Call-ID")).getCallId();

         // create a new jobId for the new job
         String jobId = Long.toString(System.currentTimeMillis());
         ServerTransaction serverTransaction = requestEvent.getServerTransaction();
         String method = request.getMethod();

         if (method.equals(Request.INVITE)) {
            // New INVITE, need to create new job
            JainSipCall jainSipCall = new JainSipCall(JainSipClient.this, (JainSipCallListener) listener);
            // Remember, this is new dialog and hence serverTransaction is null
            JainSipJob jainSipJob = jainSipJobManager.add(jobId, JainSipJob.Type.TYPE_CALL, null, null, jainSipCall);
            jainSipCall.processRequest(jainSipJob, requestEvent);
         } else if (method.equals(Request.MESSAGE)) {
            try {
               if (serverTransaction == null) {
                  // no server transaction yet
                  serverTransaction = jainSipProvider.getNewServerTransaction(request);
               }
               Response response = jainSipMessageBuilder.buildResponse(Response.OK, request);
               serverTransaction.sendResponse(response);
               String messageText = ((SIPMessage) request).getMessageContent();
               listener.onClientMessageArrivedEvent(jobId, ((SIPMessage) request).getFrom().getAddress().toString(), messageText);
            } catch (Exception e) {
               e.printStackTrace();
            }
         } else if (method.equals(Request.OPTIONS)) {
            try {
               if (serverTransaction == null) {
                  // no server transaction yet
                  serverTransaction = jainSipProvider.getNewServerTransaction(request);
               }
               Response response = jainSipMessageBuilder.buildOptions200OKResponse(request, jainSipListeningPoint);
               serverTransaction.sendResponse(response);
            } catch (Exception e) {
               e.printStackTrace();
            }
         } else if (method.equals(Request.BYE) || method.equals(Request.CANCEL) || method.equals(Request.ACK)) {
            JainSipJob jainSipJob = jainSipJobManager.getByCallId(callId);
            if (jainSipJob == null) {
               // no need to notify UI thread
               // This has happened once when we were calling somebody and the ACK to the 200 OK to the INVITE failed to be sent. Then, the callee hangs up the call and by the time the BYE arrives the call has been removed (due to the failed ACK)
               return;
            }
            // forward to JainSipCall for processing
            jainSipJob.jainSipCall.processRequest(jainSipJob, requestEvent);
         }


   }


   @Override
   public void processResponse(ResponseEvent responseEvent) {
      ResponseEventExt responseEventExt = (ResponseEventExt) responseEvent;
      Response response = responseEvent.getResponse();

      JainSipJob jainSipJob = jainSipJobManager.getByCallId(((CallIdHeader) response.getHeader("Call-ID")).getCallId());
      if (jainSipJob == null) {
         log.error("processResponse(): error, got response for unknown job");
         return;
      }
      CSeqHeader cseq = (CSeqHeader) response.getHeader(CSeqHeader.NAME);
      String method = cseq.getMethod();
      if (method.equals(Request.REGISTER)) {
         if (response.getStatusCode() == Response.PROXY_AUTHENTICATION_REQUIRED || response.getStatusCode() == Response.UNAUTHORIZED) {
            jainSipJob.processFsm(jainSipJob.jobId, JainSipJob.FsmEvents.AUTH_REQUIRED, responseEventExt, null, null);
         } else if (response.getStatusCode() == Response.FORBIDDEN) {
            jainSipJob.processFsm(jainSipJob.jobId, JainSipJob.FsmEvents.REGISTER_FAILURE, null, RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_AUTHENTICATION_FORBIDDEN,
                    RCClient.errorText(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_AUTHENTICATION_FORBIDDEN));
         } else if (response.getStatusCode() == Response.SERVICE_UNAVAILABLE) {
            jainSipJob.processFsm(jainSipJob.jobId, JainSipJob.FsmEvents.REGISTER_FAILURE, null, RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_SERVICE_UNAVAILABLE,
                    RCClient.errorText(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_SERVICE_UNAVAILABLE));
         } else if (response.getStatusCode() == Response.OK) {
            //updateViaReceivedAndRport((ViaHeader) response.getHeader(ViaHeader.NAME));
            jainSipJob.processFsm(jainSipJob.jobId, JainSipJob.FsmEvents.REGISTER_SUCCESS, null, RCClient.ErrorCodes.SUCCESS, RCClient.errorText(RCClient.ErrorCodes.SUCCESS));
         }
      } else if (method.equals(Request.INVITE) || method.equals(Request.BYE) || method.equals(Request.CANCEL) || method.equals(Request.INFO)) {
         // forward to JainSipCall for processing
         jainSipJob.jainSipCall.processResponse(jainSipJob, responseEvent);
      } else if (method.equals(Request.MESSAGE)) {
         if (response.getStatusCode() == Response.PROXY_AUTHENTICATION_REQUIRED || response.getStatusCode() == Response.UNAUTHORIZED) {
            try {
               jainSipAuthenticate(jainSipJob, configuration, responseEventExt);
            } catch (JainSipException e) {
               listener.onClientMessageReply(jainSipJob.jobId, e.errorCode, e.errorText);
            }
         } else if (response.getStatusCode() == Response.OK) {
            listener.onClientMessageReply(jainSipJob.jobId, RCClient.ErrorCodes.SUCCESS,
                    RCClient.errorText(RCClient.ErrorCodes.SUCCESS));
         } else if (response.getStatusCode() == Response.FORBIDDEN) {
            listener.onClientMessageReply(jainSipJob.jobId, RCClient.ErrorCodes.ERROR_MESSAGE_AUTHENTICATION_FORBIDDEN,
                    RCClient.errorText(RCClient.ErrorCodes.ERROR_MESSAGE_AUTHENTICATION_FORBIDDEN));
         } else if (response.getStatusCode() == Response.SERVICE_UNAVAILABLE) {
            listener.onClientMessageReply(jainSipJob.jobId, RCClient.ErrorCodes.ERROR_MESSAGE_SERVICE_UNAVAILABLE,
                    RCClient.errorText(RCClient.ErrorCodes.ERROR_MESSAGE_SERVICE_UNAVAILABLE));
         }
      }
   }


   @Override
   public void processDialogTerminated(final DialogTerminatedEvent dialogTerminatedEvent) {
         log.info("SipManager.processDialogTerminated: " + dialogTerminatedEvent.toString() + "\n" +
                 "\tdialog: " + dialogTerminatedEvent.getDialog().toString());
   }


   @Override
   public void processIOException(final IOExceptionEvent exceptionEvent) {
         log.error("SipManager.processIOException: " +  "\n" +
                 "\thost: " + exceptionEvent.getHost() + "\n" +
                 "\tport: " + exceptionEvent.getPort());
   }

   @Override
   public void processTransactionTerminated(final TransactionTerminatedEvent transactionTerminatedEvent) {
         log.error("processTransactionTerminated: " + "\n" +
                 "\tclient transaction: " + transactionTerminatedEvent.getClientTransaction()+ "\n" +
                 "\tserver transaction: " + transactionTerminatedEvent.getServerTransaction()+ "\n" +
                 "\tisServerTransaction: " + transactionTerminatedEvent.isServerTransaction());
   }

   @Override
   public void processTimeout(final TimeoutEvent timeoutEvent) {
         Request request;
         Transaction transaction;
         if (timeoutEvent.isServerTransaction()) {
            request = timeoutEvent.getServerTransaction().getRequest();
            //transaction = timeoutEvent.getServerTransaction();
         } else {
            request = timeoutEvent.getClientTransaction().getRequest();
            //transaction = timeoutEvent.getClientTransaction();
         }

         log.info("processTimeout(): method: " + request.getMethod() + " URI: " + request.getRequestURI());
         JainSipJob jainSipJob = jainSipJobManager.getByCallId(((CallIdHeader) request.getHeader("Call-ID")).getCallId());
         if (jainSipJob == null) {
            // transaction is not identified, just emit a log error; don't notify UI thread
            log.error("processTimeout(): transaction not identified");
            return;
         }

         if (jainSipJob.type == JainSipJob.Type.TYPE_CALL) {
            jainSipJob.jainSipCall.processTimeout(jainSipJob, timeoutEvent);
         } else if (jainSipJob.type == JainSipJob.Type.TYPE_MESSAGE) {
            listener.onClientMessageReply(jainSipJob.jobId, RCClient.ErrorCodes.ERROR_MESSAGE_TIMEOUT,
                    RCClient.errorText(RCClient.ErrorCodes.ERROR_MESSAGE_TIMEOUT));
            jainSipJobManager.remove(jainSipJob.jobId);
         } else {
            // register, register refresh, reconfigure, etc
            jainSipJob.processFsm(jainSipJob.jobId, JainSipJob.FsmEvents.TIMEOUT, null, RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_TIMEOUT,
                    RCClient.errorText(RCClient.ErrorCodes.ERROR_DEVICE_REGISTER_TIMEOUT));
         }
   }

   // ------ NotificationManagerListener events
   public void onConnectivityChange() {
      // No matter the connectivity change, cancel any pending scheduled registrations
   }


   public List<String> getIPV4AllLocalHostIP(String networkName) {
      Map<String, String> netWorkInterfaces = new HashMap<String, String>();
      Enumeration netInterfaces;
      try {
         netInterfaces = NetworkInterface.getNetworkInterfaces();
         InetAddress ip = null;
         while (netInterfaces.hasMoreElements()) {
            NetworkInterface ni = (NetworkInterface) netInterfaces.nextElement();
            Enumeration nii = ni.getInetAddresses();
               while (nii.hasMoreElements()) {
                  ip = (InetAddress) nii.nextElement();
                  if (ip.getHostAddress().indexOf(":") == -1 && ip instanceof Inet4Address) {
                     log.info("本机的网卡显示名称= {}，本机的ip {}", ni.getDisplayName(), ip.getHostAddress());
                     netWorkInterfaces.put(ni.getDisplayName(), ip.getHostAddress());
                  }
               }
            }
         if (networkName != null && !networkName.trim().isEmpty()) {
            String matched = netWorkInterfaces.get(networkName);
            return matched == null ? Collections.emptyList() : Collections.singletonList(matched);
         }
      } catch (SocketException e) {
         e.printStackTrace();
      }
      return new ArrayList<>(netWorkInterfaces.values());
   }

   private void updateViaReceivedAndRport(ViaHeader viaHeader) {
      // keep around the Via received and rport parms so that we can populate the contact properly
      if (viaHeader.getReceived() != null) {
         jainSipClientContext.put("via-received", viaHeader.getReceived());
      } else {
         jainSipClientContext.remove("via-received");
      }

      if (viaHeader.getRPort() != -1) {
         jainSipClientContext.put("via-rport", viaHeader.getRPort());
      } else {
         jainSipClientContext.remove("via-rport");
      }
   }

}
