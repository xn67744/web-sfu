// #include "Exception.h"
// #include "api/video/i420_buffer.h"
// #include "libyuv/convert.h"
// #include "system_wrappers/include/sleep.h"
// #include "libyuv/video_common.h"
// #include "media/video/FileTrackDeviceSource.h"
// #include "media/base/adapted_video_track_source.h"


// extern "C" {
// #include "D:/msys64/mingw64/include/libavcodec/avcodec.h"
// #include "D:/msys64/mingw64/include/libavformat/avformat.h"
// #include "D:/msys64/mingw64/include/libswscale/swscale.h"
// #include "D:/msys64/mingw64/include/libavutil/imgutils.h"
// }

// namespace jni
// {
// 	FileTrackDeviceSource::FileTrackDeviceSource(const std::string &filePath) :
// 		VideoTrackSource(false), filePath(filePath) {
// 	}

// 	FileTrackDeviceSource::~FileTrackDeviceSource()
// 	{
// 		stop();
// 	}

// 	void FileTrackDeviceSource::start()
// 	{
// 		isCapturing = true;

// 		captureThread = rtc::Thread::Create();
// 		captureThread->Start();
// 		captureThread->PostTask(RTC_FROM_HERE, [&] { capture(); });
// 	}

// 	void FileTrackDeviceSource::stop()
// 	{
// 		if (isCapturing) {
// 			isCapturing = false;

// 			captureThread->Stop();
// 			captureThread.reset();
// 		}
// 	}

// 	bool FileTrackDeviceSource::is_screencast() const {
// 		return true;
// 	}

// 	absl::optional<bool> FileTrackDeviceSource::needs_denoising() const {
// 		return false;
// 	}

// 	webrtc::MediaSourceInterface::SourceState FileTrackDeviceSource::state() const {
// 		return sourceState;
// 	}

// 	bool FileTrackDeviceSource::remote() const {
// 		return false;
// 	}

// 	void FileTrackDeviceSource::capture()
// 	{
//         AVFormatContext *formatCtx = nullptr;
//         AVCodecContext *codecCtx = nullptr;
//         AVFrame *frame = nullptr;
//         AVFrame *frameRGB = nullptr;
//         struct SwsContext *swsCtx = nullptr;
//         int videoStreamIndex = -1;
//         rtc::scoped_refptr<webrtc::I420Buffer> buffer;

//         if (avformat_open_input(&formatCtx, filePath.c_str(), nullptr, nullptr) != 0) {
//             return;
//         }

//         if (avformat_find_stream_info(formatCtx, nullptr) < 0) {
//             return;
//         }

//         for (unsigned int i = 0; i < formatCtx->nb_streams; i++) {
//             if (formatCtx->streams[i]->codecpar->codec_type == AVMEDIA_TYPE_VIDEO) {
//                 videoStreamIndex = i;
//                 break;
//             }
//         }

//         if (videoStreamIndex == -1) {
//             return;
//         }

//         AVCodecParameters *codecParams = formatCtx->streams[videoStreamIndex]->codecpar;
//         const AVCodec *codec = avcodec_find_decoder(codecParams->codec_id);

//         if (codec == nullptr) {
//             return;
//         }

//         codecCtx = avcodec_alloc_context3(codec);
//         avcodec_parameters_to_context(codecCtx, codecParams);

//         if (avcodec_open2(codecCtx, codec, nullptr) < 0) {
//             return;
//         }

//         frame = av_frame_alloc();
//         frameRGB = av_frame_alloc();

//         if (frame == nullptr || frameRGB == nullptr) {
//             return;
//         }

//         int numBytes = av_image_get_buffer_size(AV_PIX_FMT_RGB24, codecCtx->width, codecCtx->height, 1);
//         uint8_t *bufferData = (uint8_t *)av_malloc(numBytes * sizeof(uint8_t));
//         av_image_fill_arrays(frameRGB->data, frameRGB->linesize, bufferData, AV_PIX_FMT_RGB24, codecCtx->width, codecCtx->height, 1);
//         swsCtx = sws_getContext(codecCtx->width, codecCtx->height, codecCtx->pix_fmt, codecCtx->width, codecCtx->height, AV_PIX_FMT_RGB24, SWS_BILINEAR, nullptr, nullptr, nullptr);

//         AVPacket packet;

//         while (isCapturing) {
//             if (av_read_frame(formatCtx, &packet) >= 0) {
//                 if (packet.stream_index == videoStreamIndex) {
//                     avcodec_send_packet(codecCtx, &packet);
//                     avcodec_receive_frame(codecCtx, frame);

//                     sws_scale(swsCtx, (const uint8_t *const *)frame->data, frame->linesize, 0, codecCtx->height, frameRGB->data, frameRGB->linesize);

//                     if (!buffer || buffer->width() != codecCtx->width || buffer->height() != codecCtx->height) {
//                         buffer = webrtc::I420Buffer::Create(codecCtx->width, codecCtx->height);
//                     }

//                     libyuv::RGB24ToI420(frameRGB->data[0], frameRGB->linesize[0], buffer->MutableDataY(), buffer->StrideY(), buffer->MutableDataU(), buffer->StrideU(), buffer->MutableDataV(), buffer->StrideV(), codecCtx->width, codecCtx->height);

//                     webrtc::VideoFrame video_frame = webrtc::VideoFrame::Builder()
//                                                          .set_video_frame_buffer(buffer)
//                                                          .set_rotation(webrtc::kVideoRotation_0)
//                                                          .set_timestamp_ms(rtc::TimeMillis())
//                                                          .build();
//                      source()->OnFrame(video_frame);
//                     //OnFrame(webrtc::VideoFrame(buffer, webrtc::kVideoRotation_0, rtc::TimeMillis()), codecCtx->width, codecCtx->height);
//                     //OnFrame(webrtc::VideoFrame::Builder().set_video_frame_buffer(buffer).set_rotation(webrtc::kVideoRotation_0).set_timestamp_ms(rtc::TimeMillis()).build());
//                 }
//             }

//             av_packet_unref(&packet);
//             webrtc::SleepMs(33);
//         }

//         av_free(bufferData);
//         av_frame_free(&frame);
//         av_frame_free(&frameRGB);
//         avcodec_close(codecCtx);
//         avcodec_free_context(&codecCtx);
//         avformat_close_input(&formatCtx);
//         sws_freeContext(swsCtx);
//     }


//     rtc::VideoSourceInterface<webrtc::VideoFrame> * FileTrackDeviceSource ::source()
//     {
//         return this;
//     }

// }