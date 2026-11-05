package com.mti.webrtc.sfu.sip;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** SIP bridge settings ({@code sfu.sip.*}); the bridge only starts with {@code sfu.sip.enabled=true}. */
@ConfigurationProperties(prefix = "sfu.sip")
public class SipProperties {

	private boolean enabled;
	/** Local address the SIP stack binds to; also written into the offer when the SDP has no usable address. */
	private String localIp;
	/** Local SIP port; the gateway default is used when unset. */
	private Integer localPort;
	/** Registrar / proxy, "host:port" (e.g. FreeSWITCH "10.0.0.5:5060"). Empty runs registrar-less. */
	private String domain = "";
	private String username;
	private String password;
	/** Directory for the JAIN-SIP debug and server logs. */
	private String logDir = "logs/";
	/** Offer video to SIP endpoints by default (calls can override). */
	private boolean video;
	/** Calls not answered within this time are cancelled. */
	private Duration answerTimeout = Duration.ofSeconds(45);
	/** Room incoming calls join; incoming calls are declined when unset. */
	private String incomingRoom;

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public String getLocalIp() {
		return localIp;
	}

	public void setLocalIp(String localIp) {
		this.localIp = localIp;
	}

	public Integer getLocalPort() {
		return localPort;
	}

	public void setLocalPort(Integer localPort) {
		this.localPort = localPort;
	}

	public String getDomain() {
		return domain;
	}

	public void setDomain(String domain) {
		this.domain = domain;
	}

	public String getUsername() {
		return username;
	}

	public void setUsername(String username) {
		this.username = username;
	}

	public String getPassword() {
		return password;
	}

	public void setPassword(String password) {
		this.password = password;
	}

	public String getLogDir() {
		return logDir;
	}

	public void setLogDir(String logDir) {
		this.logDir = logDir;
	}

	public boolean isVideo() {
		return video;
	}

	public void setVideo(boolean video) {
		this.video = video;
	}

	public Duration getAnswerTimeout() {
		return answerTimeout;
	}

	public void setAnswerTimeout(Duration answerTimeout) {
		this.answerTimeout = answerTimeout;
	}

	public String getIncomingRoom() {
		return incomingRoom;
	}

	public void setIncomingRoom(String incomingRoom) {
		this.incomingRoom = incomingRoom;
	}
}
