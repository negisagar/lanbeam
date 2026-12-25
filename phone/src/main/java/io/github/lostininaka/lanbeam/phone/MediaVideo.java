package io.github.lostininaka.lanbeam.phone;

import android.net.Uri;

import java.util.Locale;

/**
 * Metadata for a local video row discovered via MediaStore for visual selection.
 */
final class MediaVideo {
    final long id;
    final Uri uri;
    final String displayName;
    final String bucketName;
    final String relativePath;
    final long durationMs;
    final long sizeBytes;
    final int width;
    final int height;
    final String mimeType;

    MediaVideo(long id, Uri uri, String displayName, String bucketName, String relativePath,
               long durationMs, long sizeBytes, int width, int height, String mimeType) {
        this.id = id;
        this.uri = uri;
        this.displayName = displayName != null && !displayName.isEmpty() ? displayName : "Video";
        this.bucketName = bucketName != null && !bucketName.isEmpty() ? bucketName : "Device";
        this.relativePath = relativePath != null ? relativePath : "";
        this.durationMs = Math.max(0L, durationMs);
        this.sizeBytes = Math.max(0L, sizeBytes);
        this.width = Math.max(0, width);
        this.height = Math.max(0, height);
        this.mimeType = mimeType != null ? mimeType : "video/*";
    }

    String formattedDuration() {
        long sec = durationMs / 1000L;
        long h = sec / 3600L;
        long m = (sec % 3600L) / 60L;
        long s = sec % 60L;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    String qualityTag() {
        int shortEdge = Math.min(width, height);
        if (shortEdge >= 2000) return "4K";
        if (shortEdge >= 1400) return "1440p";
        if (shortEdge >= 1000) return "1080p";
        if (shortEdge >= 700) return "720p";
        return "";
    }

    String extensionTag() {
        int dot = displayName.lastIndexOf('.');
        if (dot > 0 && dot < displayName.length() - 1 && displayName.length() - dot <= 6) {
            return displayName.substring(dot + 1).toUpperCase(Locale.US);
        }
        if ("video/x-matroska".equals(mimeType)) return "MKV";
        if ("video/webm".equals(mimeType)) return "WEBM";
        return "MP4";
    }

    String formattedSize() {
        return formatSize(sizeBytes);
    }

    static String formatSize(long bytes) {
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.US, "%d KB", Math.max(1L, bytes / 1024L));
        }
        if (bytes < 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    String stem() {
        int dot = displayName.lastIndexOf('.');
        return dot > 0 ? displayName.substring(0, dot) : displayName;
    }
}
