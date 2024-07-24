#ifndef CUSTOM_FRAME_TRANSFORMER_H_
#define CUSTOM_FRAME_TRANSFORMER_H_

#include <jni.h>
#include "api/frame_transformer_interface.h"
#include "rtc_base/ref_counted_object.h"

class CustomFrameTransformer : public rtc::RefCountedObject<webrtc::FrameTransformerInterface> {
public:
    CustomFrameTransformer(JNIEnv* env, jobject j_transformer);
    ~CustomFrameTransformer() override;

    void Transform(std::unique_ptr<webrtc::TransformableFrameInterface> frame) override;

    void RegisterTransformedFrameSinkCallback(rtc::scoped_refptr<webrtc::TransformedFrameCallback> callback, uint32_t ssrc) override;
    void UnregisterTransformedFrameSinkCallback(uint32_t ssrc) override;


private:
    JavaVM* jvm_;
    jobject j_transformer_;
    rtc::scoped_refptr<webrtc::TransformedFrameCallback> frame_callback_;
};

extern "C" JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_CustomFrameTransformer_nativeInit(JNIEnv * env, jobject obj);
extern "C" JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_CustomFrameTransformer_nativeDispose(JNIEnv * env, jobject obj);

#endif  // CUSTOM_FRAME_TRANSFORMER_H_