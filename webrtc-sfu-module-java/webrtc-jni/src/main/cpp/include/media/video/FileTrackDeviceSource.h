#ifndef FILE_TRACK_DEVICE_SOURCE_H
#define FILE_TRACK_DEVICE_SOURCE_H

#include <string>
#include "api/media_stream_interface.h"
#include "media/base/adapted_video_track_source.h"
#include "rtc_base/thread.h"

namespace jni {

class FileTrackDeviceSource : public rtc::AdaptedVideoTrackSource {
public:
    explicit FileTrackDeviceSource(const std::string &filePath);
    ~FileTrackDeviceSource() override;
    FileTrackDeviceSource() = default;

    void start();
    void stop();

    bool is_screencast() const override;
    absl::optional<bool> needs_denoising() const override;
    webrtc::MediaSourceInterface::SourceState state() const override;
    bool remote() const override;

private:
    void capture();

    bool isCapturing;
    webrtc::MediaSourceInterface::SourceState sourceState;
    std::string filePath;
    std::unique_ptr<rtc::Thread> captureThread;
};

} // namespace jni

#endif // FILE_TRACK_DEVICE_SOURCE_H