package com.mti.webrtc.sfu.rtc;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

public final class SdpUtils {

	private SdpUtils() {
	}

	/**
	 * Adds a b=AS/b=TIAS bandwidth limit to every m-section of the given kind. Browsers cap their encoder at the
	 * limit found in the remote description, which is how the server bounds publisher bitrate.
	 */
	public static String limitBandwidth(String sdp, String kind, int kbps) {
		if (kbps <= 0) {
			return sdp;
		}
		String[] lines = sdp.split("\r\n");
		StringBuilder out = new StringBuilder(sdp.length() + 64);
		boolean inSection = false;
		boolean inserted = false;
		for (String line : lines) {
			if (line.startsWith("m=")) {
				inSection = line.startsWith("m=" + kind + " ");
				inserted = false;
			}
			else if (inSection && line.startsWith("b=")) {
				continue;
			}
			out.append(line).append("\r\n");
			if (inSection && !inserted && line.startsWith("c=")) {
				out.append("b=AS:").append(kbps).append("\r\n");
				out.append("b=TIAS:").append(kbps * 1000L).append("\r\n");
				inserted = true;
			}
		}
		return out.toString();
	}

	/**
	 * Rewrites the address of a host candidate to the announced public address, so a server behind 1:1 NAT
	 * (cloud VM) is reachable without TURN. Non-host candidates are left alone.
	 */
	public static String announceCandidate(String candidate, String announcedIp) {
		if (announcedIp == null || announcedIp.isBlank() || candidate == null) {
			return candidate;
		}
		String prefix = candidate.startsWith("a=") ? "a=" : "";
		String[] parts = candidate.substring(prefix.length()).split(" ");
		// candidate:<foundation> <component> <transport> <priority> <address> <port> typ <type> ...
		if (parts.length < 8 || !"host".equals(parts[7]) || !isRewritable(parts[4])) {
			return candidate;
		}
		parts[4] = announcedIp;
		return prefix + String.join(" ", parts);
	}

	public static String announceSdp(String sdp, String announcedIp) {
		if (announcedIp == null || announcedIp.isBlank()) {
			return sdp;
		}
		List<String> out = new ArrayList<>();
		for (String line : sdp.split("\r\n")) {
			out.add(line.startsWith("a=candidate:") ? announceCandidate(line, announcedIp) : line);
		}
		return String.join("\r\n", out) + "\r\n";
	}

	private static boolean isRewritable(String address) {
		if (address.endsWith(".local") || address.contains(":")) {
			return false;
		}
		try {
			InetAddress a = InetAddress.getByName(address);
			return a.isSiteLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress();
		}
		catch (Exception e) {
			return false;
		}
	}
}
