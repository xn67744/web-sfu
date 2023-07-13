// #ifndef FILE_TRACK_DEVICE_SOURCE_H
// #define FILE_TRACK_DEVICE_SOURCE_H

// #include <string>
// #include "api/media_stream_interface.h"
// #include "rtc_base/thread.h"
// #include "pc/video_track_source.h"
// #include "api/scoped_refptr.h"
// #include "api/video/video_frame.h"
// #include "api/video/video_sink_interface.h"
// #include "rtc_base/ref_counted_object.h"
// #include "media/base/video_adapter.h"
// #include "media/base/video_broadcaster.h"

// namespace jni {

// class FileTrackDeviceSource : public webrtc::VideoTrackSource , public rtc::RefCountInterface{
// public:
//     explicit FileTrackDeviceSource(const std::string &filePath);
//     ~FileTrackDeviceSource() override;
//     FileTrackDeviceSource() = default;

//     void start();
//     void stop();

//     bool is_screencast() const override;
//     absl::optional<bool> needs_denoising() const override;
//     webrtc::MediaSourceInterface::SourceState state() const override;
//     bool remote() const override;
//   // 从 rtc::RefCountInterface 继承的方法
//     void AddRef() const override {
//         rtc::RefCountInterface::AddRef();
//     };
//     rtc::RefCountReleaseStatus Release() const override {
//         const auto status = rtc::RefCountInterface::Release();
//         if (status == rtc::RefCountReleaseStatus::kDroppedLastRef) {
//             delete this;
//         }
//         return status;
//     };
//     //void OnFrame(const webrtc::VideoFrame & frame) override;
//     // VideoTrackSource implementation.
//     rtc::VideoSourceInterface<webrtc::VideoFrame> * source() override;

// private:
//     void capture();

//     bool isCapturing;
//     webrtc::MediaSourceInterface::SourceState sourceState;
//     std::string filePath;
//     rtc::VideoBroadcaster broadcaster;
//     std::unique_ptr<rtc::Thread> captureThread;
//     cricket::VideoAdapter videoAdapter;
// };

// } // namespace jni

// #endif // FILE_TRACK_DEVICE_SOURCE_H