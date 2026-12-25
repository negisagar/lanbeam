package io.github.lostininaka.lanbeam.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ShareItemTest {

    @Test
    public void infersMimeTypesAndFormatsSizes() {
        assertEquals("video/x-matroska", ShareItem.inferVideoMime("film.MKV"));
        assertEquals("video/webm", ShareItem.inferVideoMime("clip.webm"));
        assertEquals("video/quicktime", ShareItem.inferVideoMime("Screen.MOV"));
        assertEquals("video/mp2t", ShareItem.inferVideoMime("stream.m2ts"));
        assertEquals("video/mp4", ShareItem.inferVideoMime("demo.mp4"));

        ShareItem item = new ShareItem("1", "OnePlus 15", "phone", "Sample Video.mkv",
                1_610_612_736L, null, "http://192.168.1.2:9000/v/abc/Sample%20Video.mkv",
                "Sample Video.srt", "http://192.168.1.2:9000/s/abc/Sample%20Video.srt", 100L);
        assertTrue(item.hasSubtitle());
        assertEquals("1.50 GB", item.formattedSize());
        assertEquals("video/*", item.mimeType);

        ShareItem noSub = new ShareItem("2", "Mac", "mac", "short.mp4", 512_000L, "video/mp4",
                "http://192.168.1.3:9000/v/xyz/short.mp4", "", "", 100L);
        assertFalse(noSub.hasSubtitle());
        assertEquals("500 KB", noSub.formattedSize());
        assertEquals("Hello%20World.mkv", ShareItem.urlEncode("Hello World.mkv"));
    }
}
