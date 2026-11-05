package dev.onvoid.webrtc.sfu.utils;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;

import java.io.File;
import java.io.IOException;

@Slf4j
public class VideoStorageService {

    private final File tempFile;

    public VideoStorageService(String filepath) throws IOException {
        tempFile = new File(filepath);
        log.info("Temporary video data file created at: {}", tempFile.toPath().toAbsolutePath());
    }

    public void saveVideoData(byte[] data) {
        try {
            FileUtils.writeByteArrayToFile(tempFile, data, true);
        } catch (IOException e) {
            log.error("Failed to write video data to temporary file", e);
        }
    }
}
