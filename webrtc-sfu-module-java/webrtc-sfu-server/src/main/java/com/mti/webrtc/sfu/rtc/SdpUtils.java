package com.mti.webrtc.sfu.rtc;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

	/**
	 * SDP sent to a SIP peer. libwebrtc's default destination is often a reflexive address or a virtual adapter
	 * (VPN, fake-ip). A phone on the LAN then sends RTP there and both sides stay silent until the call drops.
	 * Keep only the UDP host candidate on {@code address}, and point {@code c=} and the m-line port at it.
	 * Gathering is already finished, so trickle is removed and the section is marked complete.
	 */
	public static String directSipSdp(String sdp, String address) {
		if (sdp == null || address == null || address.isBlank()) {
			return sdp;
		}
		String normalized = sdp.replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n");
		List<List<String>> sections = splitSections(announceSdp(normalized, address));
		boolean pinned = false;
		for (int i = 1; i < sections.size(); i++) {
			List<String> section = sections.get(i);
			if (section.isEmpty() || rejected(section.get(0))) {
				continue;
			}
			String port = hostPort(section, address);
			if (port == null) {
				continue;
			}
			pinned = true;
			section.set(0, replacePort(section.get(0), port));
			boolean hasConnection = false;
			for (int j = 0; j < section.size(); j++) {
				if (section.get(j).startsWith("c=")) {
					section.set(j, connectionLine(address));
					hasConnection = true;
				}
			}
			if (!hasConnection) {
				section.add(1, connectionLine(address));
			}
			section.removeIf(line -> line.startsWith("a=candidate:") && !sameHost(line, address));
			section.removeIf(line -> "a=ice-options:trickle".equals(line));
			if (section.stream().noneMatch(line -> line.startsWith("a=end-of-candidates"))) {
				section.add("a=end-of-candidates");
			}
		}
		List<String> session = sections.get(0);
		session.removeIf(line -> "a=ice-options:trickle".equals(line));
		if (pinned) {
			for (int j = 0; j < session.size(); j++) {
				if (session.get(j).startsWith("c=")) {
					session.set(j, connectionLine(address));
				}
			}
		}
		String out = joinSections(sections);
		if (!pinned) {
			return out.replace("c=IN IP4 0.0.0.0", "c=IN IP4 " + address);
		}
		return out;
	}

	/**
	 * First audio codec the answer will actually send, in m-line order. Telephone-event and comfort noise are
	 * skipped. This is the codec to decode, including when the offer listed several and the answer picked one.
	 */
	public static String firstAudioCodec(String sdp) {
		if (sdp == null || sdp.isBlank()) {
			return null;
		}
		List<List<String>> sections = splitSections(sdp);
		for (int i = 1; i < sections.size(); i++) {
			List<String> section = sections.get(i);
			if (section.isEmpty() || !section.get(0).startsWith("m=audio ") || rejected(section.get(0))) {
				continue;
			}
			String[] parts = section.get(0).split(" ");
			Map<String, String> rtpmap = new HashMap<>();
			for (String line : section) {
				if (!line.startsWith("a=rtpmap:")) {
					continue;
				}
				String rest = line.substring("a=rtpmap:".length());
				int space = rest.indexOf(' ');
				if (space <= 0) {
					continue;
				}
				String codec = rest.substring(space + 1);
				int slash = codec.indexOf('/');
				rtpmap.put(rest.substring(0, space), slash > 0 ? codec.substring(0, slash) : codec);
			}
			for (int p = 3; p < parts.length; p++) {
				String name = rtpmap.get(parts[p]);
				if (name == null) {
					continue;
				}
				String lower = name.toLowerCase();
				if (lower.equals("telephone-event") || lower.equals("cn")) {
					continue;
				}
				return name;
			}
		}
		return null;
	}

	/**
	 * A SIP answer often names its RTP address only in {@code c=} and the m-line port. WebRTC will not send
	 * media there unless that address is also an ICE candidate.
	 */
	public static String ensureAnswerCandidate(String sdp) {
		if (sdp == null || sdp.isBlank()) {
			return sdp;
		}
		List<List<String>> sections = splitSections(sdp);
		String sessionAddress = connectionAddress(sections.get(0));
		boolean changed = false;
		for (int i = 1; i < sections.size(); i++) {
			List<String> section = sections.get(i);
			if (section.isEmpty() || rejected(section.get(0))) {
				continue;
			}
			if (section.stream().anyMatch(line -> line.startsWith("a=candidate:"))) {
				continue;
			}
			String address = connectionAddress(section);
			if (address == null) {
				address = sessionAddress;
			}
			String[] media = section.get(0).split(" ");
			if (address == null || media.length < 2 || "0".equals(media[1]) || "9".equals(media[1])) {
				continue;
			}
			section.add("a=candidate:1 1 udp 2130706431 " + address + " " + media[1] + " typ host");
			changed = true;
		}
		return changed ? joinSections(sections) : sdp;
	}

	/**
	 * Makes a SIP answer acceptable to a WebRTC peer connection that already offered a BUNDLE group.
	 * FreeSWITCH (and most classic SIP stacks) answer with their own mid, or with no {@code a=mid} and no
	 * {@code a=group:BUNDLE}. After {@code setLocalDescription(offer)} the offered mids are established, and
	 * libwebrtc then rejects the answer with "cannot remove m= section with mid='0' from already-established
	 * BUNDLE group", which drops the call the moment the far end picks up. Mids are rewritten in m-line order
	 * to the offer's mids. A rejected m-line (port 0) keeps its mid but stays out of the bundle group.
	 */
	public static String alignAnswerBundle(String offer, String answer) {
		if (offer == null || answer == null || answer.isBlank()) {
			return answer;
		}
		List<String> offerMids = sectionMids(offer);
		if (offerMids.isEmpty()) {
			return answer;
		}
		List<List<String>> sections = splitSections(answer);
		List<String> session = sections.get(0);
		session.removeIf(line -> line.startsWith("a=group:BUNDLE"));
		List<String> bundled = new ArrayList<>();
		int media = 0;
		for (int i = 1; i < sections.size() && media < offerMids.size(); i++) {
			List<String> section = sections.get(i);
			String mid = offerMids.get(media++);
			section.removeIf(line -> line.startsWith("a=mid:"));
			section.add(1, "a=mid:" + mid);
			if (!rejected(section.get(0))) {
				bundled.add(mid);
				if (webrtcSection(section) && section.stream().noneMatch(line -> line.startsWith("a=rtcp-mux"))) {
					section.add("a=rtcp-mux");
				}
			}
		}
		if (!bundled.isEmpty()) {
			int at = 0;
			for (int i = 0; i < session.size(); i++) {
				if (session.get(i).startsWith("t=")) {
					at = i + 1;
				}
			}
			session.add(at, "a=group:BUNDLE " + String.join(" ", bundled));
		}
		StringBuilder out = new StringBuilder(answer.length() + 64);
		for (List<String> section : sections) {
			for (String line : section) {
				out.append(line).append("\r\n");
			}
		}
		return out.toString();
	}

	private static List<String> sectionMids(String sdp) {
		List<String> mids = new ArrayList<>();
		String pending = null;
		for (String raw : sdp.replace("\r\n", "\n").replace('\r', '\n').split("\n")) {
			String line = raw.trim();
			if (line.startsWith("m=")) {
				if (pending != null) {
					mids.add(Integer.toString(mids.size()));
				}
				pending = "";
			}
			else if (pending != null && pending.isEmpty() && line.startsWith("a=mid:")) {
				pending = line.substring("a=mid:".length()).trim();
				mids.add(pending);
				pending = null;
			}
		}
		if (pending != null) {
			mids.add(Integer.toString(mids.size()));
		}
		return mids;
	}

	private static List<List<String>> splitSections(String sdp) {
		List<List<String>> sections = new ArrayList<>();
		List<String> current = new ArrayList<>();
		sections.add(current);
		for (String raw : sdp.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
			String line = raw.trim();
			if (line.isEmpty()) {
				continue;
			}
			if (line.startsWith("m=") && !current.isEmpty()) {
				current = new ArrayList<>();
				sections.add(current);
			}
			current.add(line);
		}
		return sections;
	}

	private static boolean rejected(String mediaLine) {
		String[] parts = mediaLine.split(" ");
		return parts.length > 1 && "0".equals(parts[1]);
	}

	private static boolean webrtcSection(List<String> section) {
		if (section.get(0).contains("UDP/TLS/RTP/SAVPF") || section.get(0).contains("UDP/TLS/RTP/SAVP")) {
			return true;
		}
		return section.stream().anyMatch(line -> line.startsWith("a=fingerprint:"));
	}

	private static String hostPort(List<String> section, String address) {
		String port = null;
		long best = -1;
		for (String line : section) {
			if (!sameHost(line, address)) {
				continue;
			}
			String[] parts = line.substring(2).split(" ");
			long priority = 0;
			try {
				priority = Long.parseLong(parts[3]);
			}
			catch (NumberFormatException ignored) {
				// A candidate with a non-numeric priority still names a usable port.
			}
			if (priority >= best) {
				best = priority;
				port = parts[5];
			}
		}
		return port;
	}

	private static boolean sameHost(String line, String address) {
		if (line == null || !line.startsWith("a=candidate:")) {
			return false;
		}
		String[] parts = line.substring(2).split(" ");
		return parts.length >= 8
				&& "1".equals(parts[1])
				&& "udp".equalsIgnoreCase(parts[2])
				&& address.equalsIgnoreCase(parts[4])
				&& "host".equals(parts[7]);
	}

	private static String replacePort(String mediaLine, String port) {
		String[] parts = mediaLine.split(" ");
		if (parts.length < 3) {
			return mediaLine;
		}
		parts[1] = port;
		return String.join(" ", parts);
	}

	private static String connectionLine(String address) {
		return address.indexOf(':') >= 0 ? "c=IN IP6 " + address : "c=IN IP4 " + address;
	}

	private static String connectionAddress(List<String> lines) {
		for (String line : lines) {
			if (!line.startsWith("c=")) {
				continue;
			}
			int space = line.lastIndexOf(' ');
			if (space < 0 || space == line.length() - 1) {
				return null;
			}
			String address = line.substring(space + 1);
			if (address.isBlank() || "0.0.0.0".equals(address) || "::".equals(address)) {
				return null;
			}
			return address;
		}
		return null;
	}

	private static String joinSections(List<List<String>> sections) {
		StringBuilder out = new StringBuilder();
		for (List<String> section : sections) {
			for (String line : section) {
				out.append(line).append("\r\n");
			}
		}
		return out.toString();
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
