package io.github.lostininaka.lanbeam.phone;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;

import io.github.lostininaka.lanbeam.core.ShareItem;
import io.github.lostininaka.lanbeam.core.SingleFileHttpServer;

/**
 * Exposes a single SAF / Share Sheet {@link Uri} directly through {@link ContentResolver}
 * with instant kernel-level byte-range seeking (`FileChannel.position`) when backed by a file descriptor.
 */
final class UriByteSource implements SingleFileHttpServer.ByteSource {
    private final ContentResolver resolver;
    private final Uri uri;
    private final String name;
    private final String mime;
    private final long fileSize;

    private UriByteSource(ContentResolver resolver, Uri uri, String name, String mime, long fileSize) {
        this.resolver = resolver;
        this.uri = uri;
        this.name = name;
        this.mime = mime;
        this.fileSize = fileSize;
    }

    static UriByteSource open(Context ctx, Uri uri, String fallbackName, String fallbackMime) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        String name = fallbackName;
        long size = -1L;

        try (Cursor cursor = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    String queried = cursor.getString(nameIdx);
                    if (queried != null && !queried.trim().isEmpty()) name = queried.trim();
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx);
                }
            }
        } catch (Exception ignored) {
        }

        if (size < 0) {
            try (AssetFileDescriptor afd = cr.openAssetFileDescriptor(uri, "r")) {
                if (afd != null && afd.getLength() >= 0) size = afd.getLength();
            }
        }
        if (size < 0) throw new IOException("Cannot read size for " + uri);

        String mime = cr.getType(uri);
        if (mime == null || mime.isEmpty() || "application/octet-stream".equals(mime)) {
            mime = fallbackMime != null ? fallbackMime : ShareItem.inferVideoMime(name);
        }
        return new UriByteSource(cr, uri, name, mime, size);
    }

    @Override
    public String fileName() {
        return name;
    }

    @Override
    public String mimeType() {
        return mime;
    }

    @Override
    public long size() {
        return fileSize;
    }

    @Override
    public InputStream openStream(long offset) throws IOException {
        AssetFileDescriptor afd = resolver.openAssetFileDescriptor(uri, "r");
        if (afd == null) throw new IOException("Cannot open stream");
        try {
            FileInputStream fis = afd.createInputStream();
            if (offset > 0) {
                long startOffset = Math.max(0L, afd.getStartOffset());
                boolean positioned = false;
                try {
                    FileChannel ch = fis.getChannel();
                    ch.position(startOffset + offset);
                    positioned = true;
                } catch (IOException ignored) {
                }
                if (!positioned) {
                    SingleFileHttpServer.skipFully(fis, offset);
                }
            }
            return new FilterInputStream(fis) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        try {
                            afd.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
            };
        } catch (IOException | RuntimeException e) {
            try {
                afd.close();
            } catch (IOException ignored) {
            }
            throw e instanceof IOException ? (IOException) e : new IOException(e);
        }
    }
}
