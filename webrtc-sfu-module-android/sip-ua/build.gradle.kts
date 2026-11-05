plugins {
	id("com.android.library")
	id("org.jetbrains.kotlin.android")
}

android {
	namespace = "com.mti.webrtc.sfu.sip"
	compileSdk = 35

	defaultConfig {
		minSdk = 24
		consumerProguardFiles("consumer-rules.pro")
	}

	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_17
		targetCompatibility = JavaVersion.VERSION_17
	}
	kotlinOptions {
		jvmTarget = "17"
	}
}

dependencies {
	// Official Android-prefixed JAIN-SIP RI from Maven Central (do not vendor NIST sources).
	api("javax.sip:android-jain-sip-ri:1.3.0-91")
	implementation("androidx.annotation:annotation:1.9.1")
}
