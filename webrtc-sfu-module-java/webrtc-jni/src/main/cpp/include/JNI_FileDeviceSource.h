#include <jni.h>
/* Header for class dev_onvoid_webrtc_media_file_FileDeviceSource */

#ifndef _Included_dev_onvoid_webrtc_media_file_FileDeviceSource
#define _Included_dev_onvoid_webrtc_media_file_FileDeviceSource
#ifdef __cplusplus
extern "C" {
#endif
    /*
     * Class:     dev_onvoid_webrtc_media_file_FileDeviceSource
     * Method:    setFileCaptureDevice
     * Signature: (Ldev/onvoid/webrtc/media/file/FileDevice;)V
     */
    JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_setFileCaptureDevice
    (JNIEnv *, jobject, jstring);

    /*
     * Class:     dev_onvoid_webrtc_media_file_FileDeviceSource
     * Method:    start
     * Signature: ()V
     */
    JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_start
    (JNIEnv *, jobject);

    /*
     * Class:     dev_onvoid_webrtc_media_file_FileDeviceSource
     * Method:    stop
     * Signature: ()V
     */
    JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_stop
    (JNIEnv *, jobject);

    /*
     * Class:     dev_onvoid_webrtc_media_file_FileDeviceSource
     * Method:    dispose
     * Signature: ()V
     */
    JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_dispose
    (JNIEnv *, jobject);

    /*
     * Class:     dev_onvoid_webrtc_media_file_FileDeviceSource
     * Method:    initialize
     * Signature: ()V
     */
    JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_media_file_FileDeviceSource_initialize
    (JNIEnv *, jobject);


    JNIEXPORT void JNICALL Java_dev_onvoid_webrtc_FileDeviceSource_startCapture
    (JNIEnv*, jobject, jlong);


#ifdef __cplusplus
}
#endif
#endif