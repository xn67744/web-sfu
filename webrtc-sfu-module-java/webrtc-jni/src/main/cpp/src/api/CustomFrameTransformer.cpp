#include "CustomFrameTransformer.h"
#include <jni.h>
#include <iostream>
#include "rtc_base/logging.h"

CustomFrameTransformer::CustomFrameTransformer(JNIEnv* env, jobject j_transformer)
    : frame_callback_(nullptr) {
    env->GetJavaVM(&jvm_);
    j_transformer_ = env->NewGlobalRef(j_transformer);
    std::cout << "CustomFrameTransformer initialized" << std::endl;
}

CustomFrameTransformer::~CustomFrameTransformer() {
    JNIEnv* env;
    jint res = jvm_->AttachCurrentThread(reinterpret_cast<void**>(&env), nullptr);
    if (res == JNI_OK) {
        env->DeleteGlobalRef(j_transformer_);
        std::cout << "CustomFrameTransformer destroyed" << std::endl;
    }
    else {
        std::cerr << "Failed to attach current thread to JVM in destructor, error code: " << res << std::endl;
    }
}

void CustomFrameTransformer::Transform(std::unique_ptr<webrtc::TransformableFrameInterface> frame) {
    JNIEnv* env;
    jint res = jvm_->AttachCurrentThread(reinterpret_cast<void**>(&env), nullptr);
    if (res != JNI_OK) {
        std::cerr << "Failed to attach current thread to JVM, error code: " << res << std::endl;
        return;
    }

    jclass clazz = env->GetObjectClass(j_transformer_);
    if (!clazz) {
        std::cerr << "Failed to get Java class" << std::endl;
        return;
    }

    jmethodID method_id = env->GetMethodID(clazz, "onTransformFrame", "([B)V");
    if (!method_id) {
        std::cerr << "Method onTransformFrame not found" << std::endl;
        return;
    }

    const uint8_t* data = frame->GetData().data();
    size_t length = frame->GetData().size();
    jbyteArray byteArray = env->NewByteArray(length);
    env->SetByteArrayRegion(byteArray, 0, length, reinterpret_cast<const jbyte*>(data));

    env->CallVoidMethod(j_transformer_, method_id, byteArray);

    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        std::cerr << "Exception occurred while calling onTransformFrame" << std::endl;
    }
    else {
        std::cout << "Frame sent to Java layer" << std::endl;
    }

    // 将处理后的帧传递给 WebRTC
    if (frame_callback_) {
        frame_callback_->OnTransformedFrame(std::move(frame));
    }
}

void CustomFrameTransformer::RegisterTransformedFrameSinkCallback(rtc::scoped_refptr<webrtc::TransformedFrameCallback> callback, uint32_t ssrc) {
    frame_callback_ = callback;
}

void CustomFrameTransformer::UnregisterTransformedFrameSinkCallback(uint32_t ssrc) {
    frame_callback_ = nullptr;
}

extern "C" JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_CustomFrameTransformer_nativeInit(JNIEnv * env, jobject obj) {
    CustomFrameTransformer* transformer = new CustomFrameTransformer(env, obj);
    jlong handle = reinterpret_cast<jlong>(transformer);
    jclass clazz = env->GetObjectClass(obj);
    jfieldID fieldId = env->GetFieldID(clazz, "nativeTransformer", "J");
    env->SetLongField(obj, fieldId, handle);
}

extern "C" JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_CustomFrameTransformer_nativeDispose(JNIEnv * env, jobject obj) {
    jclass clazz = env->GetObjectClass(obj);
    jfieldID fieldId = env->GetFieldID(clazz, "nativeTransformer", "J");
    jlong handle = env->GetLongField(obj, fieldId);
    CustomFrameTransformer* transformer = reinterpret_cast<CustomFrameTransformer*>(handle);
    delete transformer;
}
