#include "JNI_FileDeviceSource.h"
#include "api/VideoTrackSink.h"
#include "media/video/FileTrackDeviceSource.h"
#include "JavaRef.h"
#include "JavaObject.h"
#include "JavaString.h"
#include "JavaUtils.h"
#include "media/video/FileDevice.h"
JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_setFileCaptureDevice
(JNIEnv * env, jobject caller, jobject device)
{
    if (!device) {
        env->Throw(jni::JavaNullPointerException(env, "FileDevice is null"));
        return;
    }

    jni::FileTrackDeviceSource * fileSource = GetHandle<jni::FileTrackDeviceSource>(env, caller);
    CHECK_HANDLE(fileSource);

    const auto dev = jni::FileDevice::toNativeFileDevice(env, jni::JavaLocalRef<jobject>(env, device));

    fileSource->setFileDevice(std::make_shared<jni::avdev::FileDevice>(dev.getName(), dev.getDescriptor()));
}

JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_start
(JNIEnv * env, jobject caller)
{
    jni::FileTrackDeviceSource * fileSource = GetHandle<jni::FileTrackDeviceSource>(env, caller);
    CHECK_HANDLE(fileSource);

    try {
        fileSource->start();
    }
    catch (...) {
        ThrowCxxJavaException(env);
    }
}

JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_stop
(JNIEnv * env, jobject caller)
{
    jni::FileTrackDeviceSource * fileSource = GetHandle<jni::FileTrackDeviceSource>(env, caller);
    CHECK_HANDLE(fileSource);

    try {
        fileSource->stop();
    }
    catch (...) {
        ThrowCxxJavaException(env);
    }
}

JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_dispose
(JNIEnv * env, jobject caller)
{
    jni::FileTrackDeviceSource * fileSource = GetHandle<jni::FileTrackDeviceSource>(env, caller);
    CHECK_HANDLE(fileSource);

    rtc::RefCountReleaseStatus status = fileSource->Release();

    if (status != rtc::RefCountReleaseStatus::kDroppedLastRef) {
        RTC_LOG(WARNING) << "Native object was not deleted. A reference is still around somewhere.";
    }

    SetHandle<std::nullptr_t>(env, caller, nullptr);

    fileSource = nullptr;
}

JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_initialize
(JNIEnv * env, jobject caller)
{
    rtc::scoped_refptr<jni::FileTrackDeviceSource> fileSource = new rtc::RefCountedObject<jni::FileTrackDeviceSource>();

    SetHandle(env, caller, fileSource.release());
}