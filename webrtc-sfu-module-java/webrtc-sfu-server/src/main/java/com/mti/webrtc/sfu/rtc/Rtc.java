package com.mti.webrtc.sfu.rtc;

import dev.onvoid.webrtc.*;

import java.util.concurrent.CompletableFuture;

/**
 * {@link CompletableFuture} adapters for the callback based peer connection API. Futures complete on WebRTC's
 * signaling thread, so callers continue with the *Async variants on their own executor.
 */
public final class Rtc {

	private Rtc() {
	}

	public static CompletableFuture<RTCSessionDescription> createOffer(RTCPeerConnection pc, RTCOfferOptions options) {
		CompletableFuture<RTCSessionDescription> f = new CompletableFuture<>();
		pc.createOffer(options, sdpObserver(f));
		return f;
	}

	public static CompletableFuture<RTCSessionDescription> createAnswer(RTCPeerConnection pc) {
		CompletableFuture<RTCSessionDescription> f = new CompletableFuture<>();
		pc.createAnswer(new RTCAnswerOptions(), sdpObserver(f));
		return f;
	}

	public static CompletableFuture<Void> setLocal(RTCPeerConnection pc, RTCSessionDescription description) {
		CompletableFuture<Void> f = new CompletableFuture<>();
		pc.setLocalDescription(description, setObserver(f, "setLocalDescription"));
		return f;
	}

	public static CompletableFuture<Void> setRemote(RTCPeerConnection pc, RTCSessionDescription description) {
		CompletableFuture<Void> f = new CompletableFuture<>();
		pc.setRemoteDescription(description, setObserver(f, "setRemoteDescription"));
		return f;
	}

	public static CompletableFuture<Void> addIceCandidate(RTCPeerConnection pc, RTCIceCandidate candidate) {
		CompletableFuture<Void> f = new CompletableFuture<>();
		pc.addIceCandidate(candidate, new AddIceCandidateObserver() {
			@Override
			public void onSuccess() {
				f.complete(null);
			}

			@Override
			public void onFailure(String error) {
				f.completeExceptionally(new RtcException("addIceCandidate: " + error));
			}
		});
		return f;
	}

	public static CompletableFuture<RTCStatsReport> stats(RTCPeerConnection pc) {
		CompletableFuture<RTCStatsReport> f = new CompletableFuture<>();
		pc.getStats(f::complete);
		return f;
	}

	private static CreateSessionDescriptionObserver sdpObserver(CompletableFuture<RTCSessionDescription> f) {
		return new CreateSessionDescriptionObserver() {
			@Override
			public void onSuccess(RTCSessionDescription description) {
				f.complete(description);
			}

			@Override
			public void onFailure(String error) {
				f.completeExceptionally(new RtcException(error));
			}
		};
	}

	private static SetSessionDescriptionObserver setObserver(CompletableFuture<Void> f, String op) {
		return new SetSessionDescriptionObserver() {
			@Override
			public void onSuccess() {
				f.complete(null);
			}

			@Override
			public void onFailure(String error) {
				f.completeExceptionally(new RtcException(op + ": " + error));
			}
		};
	}

	public static class RtcException extends RuntimeException {
		public RtcException(String message) {
			super(message);
		}
	}
}
