#include "media/video/FileTrackDeviceSource.h"
#include "Exception.h"
#include "api/video/i420_buffer.h"
#include "libyuv/convert.h"
#include "system_wrappers/include/sleep.h"
#include "third_party/libyuv/include/libyuv/video_common.h"

extern "C" {
#include "third_party/ffmpeg/libavformat/avcodec.h"
#include "third_party/ffmpeg/libavformat/avformat.h"
#include "third_party/ffmpeg/libavformat/swscale.h"
}

namespace jni
{
	FileTrackDeviceSource::FileTrackDeviceSource(const std::string &filePath) :
		AdaptedVideoTrackSource(),
		isCapturing(false),
		sourceState(kInitializing),
		filePath(filePath)
	{
		av_register_all();
	}

	FileTrackDeviceSource::~FileTrackDeviceSource()
	{
		stop();
	}

	void FileTrackDeviceSource::start()
	{
		isCapturing = true;

		captureThread = rtc::Thread::Create();
		captureThread->Start();
		captureThread->PostTask(RTC_FROM_HERE, [&] { capture(); });
	}

	void FileTrackDeviceSource::stop()
	{
		if (isCapturing) {
			isCapturing = false;

			captureThread->Stop();
			captureThread.reset();
		}
	}

	bool FileTrackDeviceSource::is_screencast() const {
		return true;
	}

	absl::optional<bool> FileTrackDeviceSource::needs_denoising() const {
		return false;
	}

	webrtc::MediaSourceInterface::SourceState FileTrackDeviceSource::state() const {
		return sourceState;
	}

	bool FileTrackDeviceSource::remote() const {
		return false;
	}

	void FileTrackDeviceSource::capture()
	{
		AVFormatContext *formatCtx = nullptr;
		AVCodecContext *codecCtx = nullptr;
		AVFrame *frame = nullptr;
		AVFrame *frameRGB = nullptr;
		struct SwsContext *swsCtx = nullptr;
		int videoStreamIndex = -1;
		webrtc::I420BufferPtr buffer;

		if (avformat_open_input(&formatCtx, filePath.c_str(), nullptr, nullptr) != 0) {
			return;
		}

		if (avformat_find_stream_info(formatCtx, nullptr) < 0) {
			return;
		}

		for (unsigned int i = 0; i < formatCtx->nb_streams; i++) {
			if (formatCtx->streams[i]->codec->codec_type == AVMEDIA_TYPE_VIDEO) {
				videoStreamIndex = i;
				break;
			}
		}

		if (videoStreamIndex == -1) {
			return;
		}

		codecCtx = formatCtx->streams[videoStreamIndex]->codec;
		AVCodec *codec = avcodec_find_decoder(codecCtx->codec_id);

		if (codec == nullptr) {
			return;
		}

		if (avcodec_open2(codecCtx, codec, nullptr) < 0) {
			return;
		}

		frame = av_frame_alloc();
		frameRGB = av_frame_alloc();

		if (frame == nullptr || frameRGB == nullptr) {
			return;
		}

		uint8_t *bufferData;
		int numBytes;
		numBytes = av_image_get_buffer_size(AV_PIX_FMT_RGB24, codecCtx->width, codecCtx->height, 1);
		bufferData = (uint8_t *)av_malloc(numBytes * sizeof(uint8_t));
        av_image_fill_arrays(frameRGB->data, frameRGB->linesize, bufferData, AV_PIX_FMT_RGB24, codecCtx->width, codecCtx->height, 1);
        swsCtx = sws_getContext(codecCtx->width, codecCtx->height, codecCtx->pix_fmt, codecCtx->width, codecCtx->height, AV_PIX_FMT_RGB24, SWS_BILINEAR, nullptr, nullptr, nullptr);

        	AVPacket packet;
        	sourceState = kLive;

        	while (isCapturing) {
        		if (av_read_frame(formatCtx, &packet) >= 0) {
        			if (packet.stream_index == videoStreamIndex) {
        				avcodec_send_packet(codecCtx, &packet);

        				if (avcodec_receive_frame(codecCtx, frame) == 0) {
        					sws_scale(swsCtx, (const uint8_t *const *)frame->data, frame->linesize, 0, codecCtx->height, frameRGB->data, frameRGB->linesize);

        					int width = codecCtx->width;
        					int height = codecCtx->height;
        					int64_t time = rtc::TimeMicros();

        					int adapted_width;
        					int adapted_height;
        					int crop_width;
        					int crop_height;
        					int crop_x;
        					int crop_y;

        					if (!AdaptFrame(width, height, time, &adapted_width, &adapted_height, &crop_width, &crop_height, &crop_x, &crop_y)) {
        						continue;
        					}

        					if (!buffer || buffer->width() != width || buffer->height() != height) {
        						buffer = webrtc::I420Buffer::Create(width, height);
        					}

        					const int conversionResult = libyuv::RGB24ToI420(frameRGB->data[0], frameRGB->linesize[0], buffer->MutableDataY(), buffer->StrideY(), buffer->MutableDataU(), buffer->StrideU(), buffer->MutableDataV(), buffer->StrideV(), width, height);

        					if (conversionResult >= 0) {
        						if (adapted_width != width || adapted_height != height) {
        							rtc::scoped_refptr<webrtc::I420Buffer> scaled_buffer = webrtc::I420Buffer::Create(adapted_width, adapted_height);
        							scaled_buffer->ScaleFrom(*buffer);

        							OnFrame(webrtc::VideoFrame::Builder().set_video_frame_buffer(scaled_buffer).set_rotation(webrtc::kVideoRotation_0).set_timestamp_us(time).build());
        						} else {
        							OnFrame(webrtc::VideoFrame::Builder().set_video_frame_buffer(buffer).set_rotation(webrtc::kVideoRotation_0).set_timestamp_us(time).build());
        						}
        					}
        				}
        			}
        			av_packet_unref(&packet);
        		} else {
        			// End of file, loop playback
        			av_seek_frame(formatCtx, videoStreamIndex, 0, 0);
        		}
        	}

        	sourceState = kEnded;

        	av_free(bufferData);
        	av_frame_free(&frameRGB);
        	av_frame_free(&frame);
        	avcodec_close(codecCtx);
        	avformat_close_input(&formatCtx);
        }
    }