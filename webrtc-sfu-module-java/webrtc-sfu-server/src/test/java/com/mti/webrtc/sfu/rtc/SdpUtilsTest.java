package com.mti.webrtc.sfu.rtc;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SdpUtilsTest {

	private static final String OFFER = """
			v=0
			o=- 1 2 IN IP4 127.0.0.1
			s=-
			t=0 0
			a=group:BUNDLE 0
			m=audio 9 UDP/TLS/RTP/SAVPF 111
			c=IN IP4 0.0.0.0
			a=mid:0
			a=sendrecv
			""";

	@Test
	void rewritesFreeSwitchMidOntoTheOfferedBundle() {
		String answer = """
				v=0
				o=FreeSWITCH 1 2 IN IP4 192.168.0.152
				s=FreeSWITCH
				c=IN IP4 192.168.0.152
				t=0 0
				a=group:BUNDLE audio
				m=audio 28522 UDP/TLS/RTP/SAVPF 111
				a=mid:audio
				a=rtpmap:111 opus/48000/2
				a=fingerprint:sha-256 AA:BB
				a=setup:active
				a=ice-ufrag:u
				a=ice-pwd:p
				a=sendrecv
				""";
		String aligned = SdpUtils.alignAnswerBundle(OFFER, answer.replace("\n", "\r\n"));
		assertTrue(aligned.contains("a=group:BUNDLE 0\r\n"));
		assertTrue(aligned.contains("a=mid:0\r\n"));
		assertFalse(aligned.contains("a=mid:audio"));
		assertFalse(aligned.contains("BUNDLE audio"));
		assertTrue(aligned.contains("a=rtcp-mux\r\n"));
	}

	@Test
	void addsBundleWhenTheAnswerHasNone() {
		String answer = """
				v=0
				o=FreeSWITCH 1 2 IN IP4 192.168.0.152
				s=FreeSWITCH
				c=IN IP4 192.168.0.152
				t=0 0
				m=audio 28522 UDP/TLS/RTP/SAVPF 0
				a=rtpmap:0 PCMU/8000
				a=fingerprint:sha-256 AA:BB
				a=setup:active
				""";
		String aligned = SdpUtils.alignAnswerBundle(OFFER, answer);
		assertTrue(aligned.contains("a=group:BUNDLE 0\r\n"));
		assertTrue(aligned.contains("a=mid:0\r\n"));
		assertTrue(aligned.indexOf("a=group:BUNDLE 0") < aligned.indexOf("m=audio"));
	}

	@Test
	void keepsARejectedSectionOutOfTheBundle() {
		String offer = OFFER + "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=mid:1\r\n";
		String answer = """
				v=0
				t=0 0
				m=audio 28522 UDP/TLS/RTP/SAVPF 111
				a=mid:audio
				a=fingerprint:sha-256 AA
				m=video 0 UDP/TLS/RTP/SAVPF 96
				a=mid:video
				""";
		String aligned = SdpUtils.alignAnswerBundle(offer, answer);
		assertTrue(aligned.contains("a=group:BUNDLE 0\r\n"));
		assertFalse(aligned.contains("BUNDLE 0 1"));
		assertTrue(aligned.contains("a=mid:1\r\n"));
		assertTrue(aligned.contains("m=video 0 "));
	}

	@Test
	void pinsTheSipOfferToTheLanHost() {
		String offer = """
				v=0
				o=- 1 2 IN IP4 127.0.0.1
				s=-
				t=0 0
				a=group:BUNDLE 0
				a=ice-options:trickle
				m=audio 14702 UDP/TLS/RTP/SAVPF 111 0
				c=IN IP4 49.79.51.251
				a=candidate:1 1 udp 2122194687 198.18.0.1 40001 typ host
				a=candidate:2 1 udp 2121998079 192.168.0.118 40001 typ host
				a=candidate:3 1 udp 1685790463 49.79.51.251 14702 typ srflx raddr 192.168.0.118 rport 40001
				a=ice-options:trickle
				a=mid:0
				""";
		String out = SdpUtils.directSipSdp(offer, "192.168.0.118");
		assertTrue(out.contains("m=audio 40001 UDP/TLS/RTP/SAVPF 111 0\r\n"));
		assertTrue(out.contains("c=IN IP4 192.168.0.118\r\n"));
		assertTrue(out.contains("a=candidate:2 1 udp 2121998079 192.168.0.118 40001 typ host\r\n"));
		assertTrue(out.contains("a=end-of-candidates\r\n"));
		assertFalse(out.contains("49.79.51.251"));
		assertFalse(out.contains("198.18.0.1"));
		assertFalse(out.contains("a=ice-options:trickle"));
	}

	@Test
	void addsACandidateWhenTheAnswerOnlyHasAConnectionAddress() {
		String answer = """
				v=0
				c=IN IP4 192.168.0.152
				t=0 0
				m=audio 28522 UDP/TLS/RTP/SAVPF 0
				a=mid:0
				a=fingerprint:sha-256 AA
				""";
		String out = SdpUtils.ensureAnswerCandidate(answer);
		assertTrue(out.contains("a=candidate:1 1 udp 2130706431 192.168.0.152 28522 typ host\r\n"));
	}

	@Test
	void readsTheAnswerAudioCodecAheadOfTelephoneEvent() {
		String answer = """
				v=0
				t=0 0
				m=audio 28522 UDP/TLS/RTP/SAVPF 0 126
				a=rtpmap:0 PCMU/8000
				a=rtpmap:126 telephone-event/8000
				""";
		assertEquals("PCMU", SdpUtils.firstAudioCodec(answer));
	}

	@Test
	void keepsEveryOfferedAudioCodec() {
		String offer = """
				v=0
				t=0 0
				m=audio 40001 UDP/TLS/RTP/SAVPF 111 0 8 9
				c=IN IP4 192.168.0.118
				a=rtpmap:111 opus/48000/2
				a=rtpmap:0 PCMU/8000
				a=rtpmap:8 PCMA/8000
				a=rtpmap:9 G722/8000
				a=candidate:1 1 udp 2121998079 192.168.0.118 40001 typ host
				""";
		String out = SdpUtils.directSipSdp(offer, "192.168.0.118");
		assertTrue(out.contains("m=audio 40001 UDP/TLS/RTP/SAVPF 111 0 8 9\r\n"));
		assertTrue(out.contains("a=rtpmap:111 opus/48000/2\r\n"));
		assertTrue(out.contains("a=rtpmap:0 PCMU/8000\r\n"));
		assertTrue(out.contains("a=rtpmap:8 PCMA/8000\r\n"));
		assertTrue(out.contains("a=rtpmap:9 G722/8000\r\n"));
	}
}
