package com.mti.webrtc.sfu.sip

import android.util.Log
import java.util.Properties
import java.util.TooManyListenersException
import android.javax.sip.ClientTransaction
import android.javax.sip.DialogTerminatedEvent
import android.javax.sip.IOExceptionEvent
import android.javax.sip.ListeningPoint
import android.javax.sip.RequestEvent
import android.javax.sip.ResponseEvent
import android.javax.sip.SipFactory
import android.javax.sip.SipListener
import android.javax.sip.SipProvider
import android.javax.sip.SipStack
import android.javax.sip.TimeoutEvent
import android.javax.sip.TransactionTerminatedEvent
import android.javax.sip.address.AddressFactory
import android.javax.sip.header.CSeqHeader
import android.javax.sip.header.CallIdHeader
import android.javax.sip.header.ContactHeader
import android.javax.sip.header.ExpiresHeader
import android.javax.sip.header.FromHeader
import android.javax.sip.header.HeaderFactory
import android.javax.sip.header.MaxForwardsHeader
import android.javax.sip.header.ToHeader
import android.javax.sip.header.ViaHeader
import android.javax.sip.message.MessageFactory
import android.javax.sip.message.Request
import android.javax.sip.message.Response

/**
 * Thin Android SIP UA skeleton backed by Maven `javax.sip:android-jain-sip-ri`.
 *
 * This does **not** implement full RTP media. For calling through the SFU product path use
 * [com.mti.webrtc.sfu.sdk.SfuClient.sipCall] after joining a room. Direct INVITE with WebRTC SDP
 * can be added later against PBXs that accept WebRTC offers.
 */
class SipUa(private val config: SipUaConfig) : SipListener {

	interface Listener {
		fun onRegistered(ok: Boolean, status: Int, detail: String?) {}
		fun onIncomingInvite(from: String, callId: String) {}
		fun onError(message: String, error: Throwable?) {}
	}

	companion object {
		private const val TAG = "SipUa"
	}

	private var listener: Listener? = null
	private var sipStack: SipStack? = null
	private var sipProvider: SipProvider? = null
	private var addressFactory: AddressFactory? = null
	private var headerFactory: HeaderFactory? = null
	private var messageFactory: MessageFactory? = null

	fun setListener(listener: Listener?) {
		this.listener = listener
	}

	@Throws(Exception::class)
	fun start() {
		val factory = SipFactory.getInstance()
		factory.setPathName("android.gov.nist")
		val props = Properties().apply {
			setProperty("javax.sip.STACK_NAME", "mti-sfu-android-sip-ua")
			setProperty("javax.sip.IP_ADDRESS", config.localIp)
			setProperty("android.gov.nist.javax.sip.TRACE_LEVEL", "LOG4J")
		}
		sipStack = factory.createSipStack(props)
		addressFactory = factory.createAddressFactory()
		headerFactory = factory.createHeaderFactory()
		messageFactory = factory.createMessageFactory()
		val lp: ListeningPoint = sipStack!!.createListeningPoint(config.localIp, config.localPort, config.transport)
		sipProvider = sipStack!!.createSipProvider(lp)
		try {
			sipProvider!!.addSipListener(this)
		} catch (e: TooManyListenersException) {
			throw e
		}
		Log.i(TAG, "SIP stack listening on ${config.localIp}:${config.localPort}/${config.transport}")
	}

	fun stop() {
		try {
			sipProvider?.removeSipListener(this)
		} catch (_: Exception) {
		}
		try {
			sipStack?.stop()
		} catch (_: Exception) {
		}
		sipProvider = null
		sipStack = null
	}

	/** Sends a REGISTER. Digest auth challenge handling is left for a follow-up. */
	fun register(expiresSeconds: Int = 3600) {
		try {
			val af = addressFactory!!
			val hf = headerFactory!!
			val mf = messageFactory!!
			val provider = sipProvider!!
			val requestUri = af.createSipURI(config.username, config.domain)
			val from = af.createAddress(af.createSipURI(config.username, config.domain))
			from.displayName = config.displayName
			val toAddr = af.createAddress(af.createSipURI(config.username, config.domain))
			val fromHeader: FromHeader = hf.createFromHeader(from, "android-" + System.currentTimeMillis())
			val toHeader: ToHeader = hf.createToHeader(toAddr, null)
			val via: ViaHeader = hf.createViaHeader(config.localIp, config.localPort, config.transport, null)
			val callId: CallIdHeader = provider.newCallId
			val cseq: CSeqHeader = hf.createCSeqHeader(1L, Request.REGISTER)
			val max: MaxForwardsHeader = hf.createMaxForwardsHeader(70)
			val request = mf.createRequest(
				requestUri, Request.REGISTER, callId, cseq, fromHeader, toHeader,
				listOf(via), max
			)
			val contactUri = af.createSipURI(config.username, "${config.localIp}:${config.localPort}")
			contactUri.transportParam = config.transport
			val contact: ContactHeader = hf.createContactHeader(af.createAddress(contactUri))
			request.addHeader(contact)
			val expires: ExpiresHeader = hf.createExpiresHeader(expiresSeconds)
			request.addHeader(expires)
			val tx: ClientTransaction = provider.getNewClientTransaction(request)
			tx.sendRequest()
			Log.i(TAG, "REGISTER sent to ${config.domain}")
		} catch (e: Exception) {
			Log.e(TAG, "REGISTER failed", e)
			listener?.onError("REGISTER failed", e)
		}
	}

	override fun processRequest(requestEvent: RequestEvent) {
		val request = requestEvent.request ?: return
		if (Request.INVITE == request.method) {
			val from = request.getHeader(FromHeader.NAME)?.toString() ?: "?"
			val callId = (request.getHeader(CallIdHeader.NAME) as? CallIdHeader)?.callId ?: ""
			Log.i(TAG, "incoming INVITE from $from")
			listener?.onIncomingInvite(from, callId)
		}
	}

	override fun processResponse(responseEvent: ResponseEvent) {
		val response = responseEvent.response ?: return
		val cseq = response.getHeader(CSeqHeader.NAME) as? CSeqHeader ?: return
		if (Request.REGISTER == cseq.method) {
			val ok = response.statusCode in 200..299
			Log.i(TAG, "REGISTER response ${response.statusCode}")
			listener?.onRegistered(ok, response.statusCode, response.reasonPhrase)
			if (response.statusCode == Response.UNAUTHORIZED || response.statusCode == Response.PROXY_AUTHENTICATION_REQUIRED) {
				listener?.onError(
					"Digest auth challenge received; wire AuthenticationHelper for production softphone",
					null
				)
			}
		}
	}

	override fun processTimeout(timeoutEvent: TimeoutEvent) {
		Log.w(TAG, "SIP timeout")
		listener?.onError("SIP timeout", null)
	}

	override fun processIOException(exceptionEvent: IOExceptionEvent) {
		Log.e(TAG, "SIP IO exception host=${exceptionEvent.host}")
		listener?.onError("SIP IO exception", null)
	}

	override fun processTransactionTerminated(transactionTerminatedEvent: TransactionTerminatedEvent) {}

	override fun processDialogTerminated(dialogTerminatedEvent: DialogTerminatedEvent) {}
}
