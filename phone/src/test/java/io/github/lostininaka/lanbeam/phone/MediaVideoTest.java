package io.github.lostininaka.lanbeam.phone;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class MediaVideoTest {

    @Test
    public void formatsDurationsSizesExtensionsAndQualityTagsCleanly() {
        MediaVideo fourK = new MediaVideo(1L, null, "Inception.2010.mkv", "Movies", "Movies/",
                8880_000L, 4_294_967_296L, 3840, 2160, "video/x-matroska");
        assertEquals("2:28:00", fourK.formattedDuration());
        assertEquals("4K", fourK.qualityTag());
        assertEquals("MKV", fourK.extensionTag());
        assertEquals("4.00 GB", fourK.formattedSize());
        assertEquals("Inception.2010", fourK.stem());

        MediaVideo hd = new MediaVideo(2L, null, "clip.mp4", "Camera", "DCIM/Camera/",
                75_000L, 25_165_824L, 1920, 1080, "video/mp4");
        assertEquals("01:15", hd.formattedDuration());
        assertEquals("1080p", hd.qualityTag());
        assertEquals("MP4", hd.extensionTag());
        assertEquals("24.0 MB", hd.formattedSize());

        MediaVideo fallback = new MediaVideo(3L, null, "", "", null, -5L, 512L, 640, 480, "video/webm");
        assertEquals("Video", fallback.displayName);
        assertEquals("Device", fallback.bucketName);
        assertEquals("00:00", fallback.formattedDuration());
        assertEquals("", fallback.qualityTag());
        assertEquals("WEBM", fallback.extensionTag());
        assertEquals("1 KB", fallback.formattedSize());
    }
}
