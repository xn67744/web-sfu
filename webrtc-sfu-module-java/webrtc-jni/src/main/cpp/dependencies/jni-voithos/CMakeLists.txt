cmake_minimum_required(VERSION 3.13)
project(jni-voithos)
message(STATUS "======> jni-voithos add_library start ")
add_library(${PROJECT_NAME} STATIC)
message(STATUS "======> jni-voithos add_library close ")
message(STATUS "======> jni-voithos target_sources - ${PROJECT_NAME} start ")
target_sources(${PROJECT_NAME}
	INTERFACE
		include/jni/jni.h
		include/Exception.h
		include/JavaArray.h
		include/JavaArrayList.h
		include/JavaBigInteger.h
		include/JavaClasses.h
		include/JavaClass.h
		include/JavaClassLoader.h
		include/JavaClassUtils.h
		include/JavaContext.h
		include/JavaDimension.h
		include/JavaEnum.h
		include/JavaEnums.h
		include/JavaError.h
		include/JavaFactories.h
		include/JavaFactory.h
		include/JavaHashMap.h
		include/JavaIOException.h
		include/JavaIterable.h
		include/JavaList.h
		include/JavaMapIterator.h
		include/JavaNullPointerException.h
		include/JavaObject.h
		include/JavaPrimitive.h
		include/JavaRectangle.h
		include/JavaRef.h
		include/JavaRuntimeException.h
		include/JavaString.h
		include/JavaThreadEnv.h
		include/JavaThrowable.h
		include/JavaUtils.h
		include/JavaWrappedException.h
	PRIVATE
		src/Exception.cpp
		src/JavaArrayList.cpp
		src/JavaBigInteger.cpp
		src/JavaClassLoader.cpp
		src/JavaClassUtils.cpp
		src/JavaContext.cpp
		src/JavaDimension.cpp
		src/JavaHashMap.cpp
		src/JavaIterable.cpp
		src/JavaList.cpp
		src/JavaMapIterator.cpp
		src/JavaObject.cpp
		src/JavaRectangle.cpp
		src/JavaString.cpp
		src/JavaThreadEnv.cpp
		src/JavaThrowable.cpp
		src/JavaUtils.cpp
		src/JavaWrappedException.cpp
)
message(STATUS "======> jni-voithos target_sources close ")
if(APPLE)
	set(JNI_PLATFORM "darwin")
	set_source_files_properties(src/*.cpp PROPERTIES COMPILE_FLAGS "-x objective-c++")
elseif(LINUX)
	set(JNI_PLATFORM "linux")
elseif(WIN32)
    message(STATUS "======> jni-voithos WIN32 ")
	set(JNI_PLATFORM "windows")
endif()
message(STATUS "======> jni-voithos set_target_properties start ")
set_target_properties(${PROJECT_NAME} PROPERTIES
	CXX_STANDARD 14
	CXX_STANDARD_REQUIRED ON
	CXX_EXTENSIONS OFF
)
message(STATUS "======> jni-voithos set_target_properties end ")
message(STATUS "======> jni-voithos target_include_directories ${PROJECT_NAME}, ${JNI_PLATFORM} ")
target_include_directories(${PROJECT_NAME}
	PUBLIC
		include
		include/jni
		include/jni/${JNI_PLATFORM}
)
message(STATUS "======> jni-voithos target_include_directories end ")