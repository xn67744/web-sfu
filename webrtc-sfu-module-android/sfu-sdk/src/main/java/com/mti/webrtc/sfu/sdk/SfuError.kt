package com.mti.webrtc.sfu.sdk

class SfuError(val code: String, message: String?) : Exception(message ?: code)
