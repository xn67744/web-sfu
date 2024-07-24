#include "CustomRtpReceiver.h"
#include <jni.h>
#include <iostream>
#include "rtc_base/logging.h"

CustomRtpReceiver::CustomRtpReceiver(JNIEnv* env, jobject j_receiver) {
    env->GetJavaVM(&jvm_);
    j_receiver_ = env->NewGlobalRef(j_receiver);
    std::cout << "CustomRtpReceiver initialized" << std::endl;
}

CustomRtpReceiver::~CustomRtpReceiver() {
    JNIEnv* env;
    jint res = jvm_->AttachCurrentThread(reinterpret_cast<void**>(&env), nullptr);
    if (res == JNI_OK) {
        env->DeleteGlobalRef(j_receiver_);
        std::cout << "CustomRtpReceiver destroyed" << std::endl;
    }
    else {
        std::cerr << "Failed to attach current thread to JVM in destructor, error code: " << res << std::endl;
    }
}

void CustomRtpReceiver::OnRtpPacket(const webrtc::RtpPacketReceived& packet) {
    JNIEnv* env;
    jint res = jvm_->AttachCurrentThread(reinterpret_cast<void**>(&env), nullptr);
    if (res != JNI_OK) {
        std::cerr << "Failed to attach current thread to JVM, error code: " << res << std::endl;
        return;
    }

    jclass clazz = env->GetObjectClass(j_receiver_);
    if (!clazz) {
        std::cerr << "Failed to get Java class" << std::endl;
        return;
    }

    jmethodID method_id = env->GetMethodID(clazz, "onRtpPacket", "([B)V");
    if (!method_id) {
        std::cerr << "Method onRtpPacket not found" << std::endl;
        return;
    }

    // 将 RTP 数据包转换为 byte 数组
    //const uint8_t* data = packet.data();
    //size_t length = packet.size();
    //jbyteArray byteArray = env->NewByteArray(length);
    //env->SetByteArrayRegion(byteArray, 0, length, reinterpret_cast<const jbyte*>(data));

    // 调用 Java 方法处理 RTP 数据包
    //env->CallVoidMethod(j_receiver_, method_id, byteArray);

    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        std::cerr << "Exception occurred while calling onRtpPacket" << std::endl;
    }
    std::cout << "RTP packet sent to Java layer" << std::endl;
}