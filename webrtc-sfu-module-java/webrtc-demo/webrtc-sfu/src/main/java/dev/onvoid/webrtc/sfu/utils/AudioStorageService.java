package dev.onvoid.webrtc.sfu.utils;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;

import java.io.File;
import java.io.IOException;

@Slf4j
public class AudioStorageService {

    private final File tempFile;

    public AudioStorageService(String filepath) throws IOException {
        tempFile = new File(filepath);
        log.info("Temporary audio data file created at: {}", tempFile.toPath().toAbsolutePath());
    }

    public void saveAudioData(byte[] data) {
        try {
            FileUtils.writeByteArrayToFile(tempFile, data, true);
            log.trace("Audio data written to temporary file");
        } catch (IOException e) {
            log.error("Failed to write audio data to temporary file", e);
        }
    }

}
