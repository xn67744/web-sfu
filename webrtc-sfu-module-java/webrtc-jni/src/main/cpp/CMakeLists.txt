cmake_minimum_required(VERSION 3.13)
project(webrtc-java)

if(UNIX AND NOT APPLE)
	set(LINUX TRUE)
endif()

set(WEBRTC_BRANCH "branch-heads/4692")
set(WEBRTC_SRC_DIR "E:/webrtc/")
set(WEBRTC_INSTALL_DIR "E:/webrtc/src/build")
set(CMAKE_BUILD_TYPE "Release")
set(DCMAKE_INSTALL_PREFIX "D:/codes/workspace-mayun/webrtc-sfu/webrtc-sfu-module-java/webrtc-jni/target")


if(APPLE)
	set(CMAKE_CXX_VISIBILITY_PRESET hidden)
	set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -s")
	set(SOURCE_TARGET macos)
elseif(LINUX)
	set(CMAKE_POSITION_INDEPENDENT_CODE ON)
	set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -s")
	set(SOURCE_TARGET linux)
elseif(WIN32)
	set(CMAKE_CXX_FLAGS_RELEASE "/MT")
	set(CMAKE_CXX_FLAGS_DEBUG "/MTd")
	set(SOURCE_TARGET windows)
endif()

add_subdirectory(dependencies/webrtc)
add_subdirectory(dependencies/jni-voithos)

file(GLOB SOURCES_ROOT "src/*.cpp")
file(GLOB SOURCES_API "src/api/*.cpp")
file(GLOB SOURCES_MEDIA "src/media/*.cpp")
file(GLOB SOURCES_MEDIA_AUDIO "src/media/audio/*.cpp")
file(GLOB SOURCES_MEDIA_AUDIO_OS "src/media/audio/${SOURCE_TARGET}/*.cpp")
file(GLOB SOURCES_MEDIA_VIDEO "src/media/video/*.cpp")
file(GLOB SOURCES_MEDIA_VIDEO_DESKTOP "src/media/video/desktop/*.cpp")
file(GLOB SOURCES_MEDIA_VIDEO_OS "src/media/video/${SOURCE_TARGET}/*.cpp")
file(GLOB SOURCES_PLATFORM "src/platform/${SOURCE_TARGET}/*.cpp")
file(GLOB SOURCES_RTC "src/rtc/*.cpp")

list(APPEND SOURCES
	${SOURCES_ROOT}
	${SOURCES_API}
	${SOURCES_MEDIA}
	${SOURCES_MEDIA_AUDIO}
	${SOURCES_MEDIA_AUDIO_OS}
	${SOURCES_MEDIA_VIDEO}
	${SOURCES_MEDIA_VIDEO_DESKTOP}
	${SOURCES_MEDIA_VIDEO_OS}
	${SOURCES_PLATFORM}
	${SOURCES_RTC}
)

add_library(${PROJECT_NAME} SHARED ${SOURCES})

target_include_directories(${PROJECT_NAME}
	PRIVATE
		include
		include/api
		include/media
		include/rtc
		# D:/msys64/mingw64/include/libavcodec
		# D:/msys64/mingw64/include/libavdevice
		# D:/msys64/mingw64/include/libavfilter
		# D:/msys64/mingw64/include/libavformat
		# D:/msys64/mingw64/include/libavutil
		# D:/msys64/mingw64/include/libswresample
		# D:/msys64/mingw64/include/libswscale

)

set_target_properties(${PROJECT_NAME} PROPERTIES
	CXX_STANDARD 14
	CXX_STANDARD_REQUIRED ON
	CXX_EXTENSIONS OFF
)

#将jni-voithos,webrtc添加到webrtc-java共享库中
target_link_libraries(${PROJECT_NAME} jni-voithos)
target_link_libraries(${PROJECT_NAME} webrtc)
message(STATUS "======> target_link_libraries CLOSE")
if(APPLE)
	set_source_files_properties(${SOURCES} PROPERTIES COMPILE_FLAGS "-x objective-c++")
	target_link_libraries(${PROJECT_NAME} "-framework Foundation" "-framework AVFoundation" "-framework CoreMedia" "-framework CoreAudio")
elseif(LINUX)
	target_link_libraries(${PROJECT_NAME} -static-libgcc -static-libstdc++ pulse udev)
elseif(WIN32)
    message(STATUS "======> SYSTEM WIN32")
	target_link_libraries(${PROJECT_NAME} mf.lib mfreadwrite.lib mfplat.lib mfuuid.lib)
	# target_link_libraries(${PROJECT_NAME}
    # 	"D:/msys64/mingw64/bin/avcodec-60.dll"
    # 	"D:/msys64/mingw64/bin/avdevice-60.dll"
    # 	"D:/msys64/mingw64/bin/avfilter-9.dll"
    # 	"D:/msys64/mingw64/bin/avformat-60.dll"
    # 	"D:/msys64/mingw64/bin/avutil-58.dll"
    # )
endif()
message(STATUS "======> TARGETS ${PROJECT_NAME},  ${CMAKE_INSTALL_PREFIX} ")
install(TARGETS ${PROJECT_NAME}
	RUNTIME DESTINATION ${CMAKE_INSTALL_PREFIX} COMPONENT Runtime
	LIBRARY DESTINATION ${CMAKE_INSTALL_PREFIX} COMPONENT Runtime
)

message(STATUS "======> make install close ")