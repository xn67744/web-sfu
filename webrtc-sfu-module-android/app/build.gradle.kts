plugins {
	id("com.android.application")
	id("org.jetbrains.kotlin.android")
}

android {
	namespace = "com.mti.webrtc.sfu.app"
	compileSdk = 35

	defaultConfig {
		applicationId = "com.mti.webrtc.sfu.app"
		minSdk = 24
		targetSdk = 35
		versionCode = 1
		versionName = "2.0.0-SNAPSHOT"
	}

	buildTypes {
		release {
			isMinifyEnabled = false
			proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
		}
	}

	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_17
		targetCompatibility = JavaVersion.VERSION_17
	}
	kotlinOptions {
		jvmTarget = "17"
	}
	buildFeatures {
		viewBinding = true
	}
}

dependencies {
	implementation(project(":sfu-sdk"))
	implementation(project(":sip-ua"))
	implementation("androidx.core:core-ktx:1.15.0")
	implementation("androidx.appcompat:appcompat:1.7.0")
	implementation("com.google.android.material:material:1.12.0")
	implementation("androidx.constraintlayout:constraintlayout:2.2.0")
	implementation("androidx.activity:activity-ktx:1.9.3")
	// Optional ARCore pose source for 3D reconstruction; the Camera2 pipeline stays the default.
	implementation("com.google.ar:core:1.41.0")
}
