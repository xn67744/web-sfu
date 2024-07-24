#ifndef CUSTOM_RTP_RECEIVER_H_
#define CUSTOM_RTP_RECEIVER_H_

#include "JavaFactory.h"
#include "call/rtp_packet_sink_interface.h"
#include "modules/rtp_rtcp/include/rtp_rtcp_defines.h"
#include "rtc_base/logging.h"
#include <iostream> // 添加这个头文件用于输出日志

class CustomRtpReceiver : public webrtc::RtpPacketSinkInterface {
public:
    CustomRtpReceiver(JNIEnv* env, jobject j_receiver);
    ~CustomRtpReceiver();  // 声明析构函数
    void OnRtpPacket(const webrtc::RtpPacketReceived& packet) override;

private:
    JavaVM* jvm_;
    jobject j_receiver_;
};

#endif