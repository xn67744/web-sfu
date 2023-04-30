#ifndef JNI_WEBRTC_MEDIA_FILE_TRACK_DEVICE_SOURCE_H_
#define JNI_WEBRTC_MEDIA_FILE_TRACK_DEVICE_SOURCE_H_

#include "api/create_peerconnection_factory.h"
#include "api/video/video_frame.h"
#include "api/video/video_sink_interface.h"
#include "pc/video_track_source.h"
#include "media/base/video_adapter.h"
#include "media/base/video_broadcaster.h"

#include <string>

extern "C" {
#include "../ffmpeg/include/libavcodec/avcodec.h"
#include "../ffmpeg/include/libavformat/avformat.h"
#include "../ffmpeg/include/libswscale/swscale.h"
}

namespace jni
{
	class FileTrackDeviceSource : public webrtc::VideoTrackSource
	{
		public:
			FileTrackDeviceSource();
			~FileTrackDeviceSource();

			void setFilePath(const std::string& filePath);

			void start();
			void stop();

			// VideoSourceInterface implementation.
			void AddOrUpdateSink(rtc::VideoSinkInterface<webrtc::VideoFrame> * sink, const rtc::VideoSinkWants & wants) override;
			void RemoveSink(rtc::VideoSinkInterface<webrtc::VideoFrame> * sink) override;

			// VideoTrackSource implementation.
			rtc::VideoSourceInterface<webrtc::VideoFrame> * source() override;

		private:
			bool openFile();
			void closeFile();
			bool getNextFrame();
			void sendFrame();
			void run();

		private:
			std::string filePath;
			AVFormatContext* formatCtx;
			AVCodecContext* codecCtx;
			AVFrame* frame;
			AVFrame* frameRGB;
			SwsContext* swsCtx;
			int videoStreamIndex;

			rtc::VideoBroadcaster broadcaster;
			cricket::VideoAdapter videoAdapter;

			bool isRunning;
	};
}

#endif