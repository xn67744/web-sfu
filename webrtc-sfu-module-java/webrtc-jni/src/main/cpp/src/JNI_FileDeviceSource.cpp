// #include "JNI_FileDeviceSource.h"
// #include "api/VideoTrackSink.h"
// #include "media/video/FileTrackDeviceSource.h"
// #include "JavaRef.h"
// #include "JavaObject.h"
// #include "JavaString.h"
// #include "JavaUtils.h"
// #include "rtc_base/ref_counted_object.h"
// #include "rtc_base/logging.h"
// JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_setFileCaptureDevice
// (JNIEnv * env, jobject caller, jstring filePath)
// {
//     if (!filePath) {
//         env->Throw(jni::JavaNullPointerException(env, "File path is null"));
//         return;
//     }

//     std::string file_path = jni::JavaString::toNative(env, jni::JavaLocalRef<jstring>(env, filePath));

//     jni::FileTrackDeviceSource *fileSource = new jni::FileTrackDeviceSource(file_path);
//     SetHandle(env, caller, fileSource);
//     //CHECK_HANDLE(fileSource);
//     //const std::string file_path = jni::JavaToStdString(env, filePath);
//     //fileSource->setFilePath(file_path);
// }

// JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_start
// (JNIEnv * env, jobject caller)
// {
//     jni::FileTrackDeviceSource * fileSource = GetHandle<jni::FileTrackDeviceSource>(env, caller);
//     CHECK_HANDLE(fileSource);

//     try {
//         fileSource->start();
//     }
//     catch (...) {
//         ThrowCxxJavaException(env);
//     }
// }

// JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_stop
// (JNIEnv * env, jobject caller)
// {
//     jni::FileTrackDeviceSource * fileSource = GetHandle<jni::FileTrackDeviceSource>(env, caller);
//     CHECK_HANDLE(fileSource);

//     try {
//         fileSource->stop();
//     }
//     catch (...) {
//         ThrowCxxJavaException(env);
//     }
// }

// JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_dispose
// (JNIEnv * env, jobject caller)
// {
//     jni::FileTrackDeviceSource * fileSource = GetHandle<jni::FileTrackDeviceSource>(env, caller);
//     CHECK_HANDLE(fileSource);

//     rtc::RefCountReleaseStatus status = fileSource->Release();

//     if (status != rtc::RefCountReleaseStatus::kDroppedLastRef) {
//         RTC_LOG(WARNING) << "Native object was not deleted. A reference is still around somewhere.";
//     }

//     SetHandle<std::nullptr_t>(env, caller, nullptr);

//     fileSource = nullptr;
// }

// JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_initialize
// (JNIEnv * env, jobject caller)
// {

//     rtc::scoped_refptr<jni::FileTrackDeviceSource> videoSource = new rtc::RefCountedObject<jni::FileTrackDeviceSource>();

//     SetHandle(env, caller, videoSource.release());
// }

// JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_FileDeviceSource_startCapture(JNIEnv* jni, jobject j_this, jlong j_p) {
//     jni::FileTrackDeviceSource* file_device_source = reinterpret_cast<jni::FileTrackDeviceSource*>(j_p);
//     if (file_device_source != nullptr) {
//         file_device_source->start();
//     }
// }