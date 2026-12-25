package io.github.lostininaka.lanbeam.core;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Token-scoped single-file HTTP/1.1 byte-range server (`HEAD`, `GET`, `206 Partial Content`).
 * Serves strictly one video source and one optional sidecar subtitle under an ephemeral random token;
 * every other path or wrong token returns 403/404.
 */
public final class SingleFileHttpServer {

    public interface ByteSource {
        String fileName();
        String mimeType();
        long size();
        /** Returns a stream already positioned at {@code offset} bytes. Caller closes the stream. */
        InputStream openStream(long offset) throws IOException;
    }

    public interface StatusListener {
        void onActiveClientsChanged(int activeClients);
    }

    private static final int COPY_BUFFER = 64 * 1024;

    private final ByteSource video;
    private final ByteSource subtitle;
    private final String token;
    private final StatusListener listener;
    private final AtomicInteger activeClients = new AtomicInteger(0);
    private final ExecutorService workers = Executors.newCachedThreadPool();

    private volatile boolean running;
    private ServerSocket serverSocket;
    private int boundPort;

    public SingleFileHttpServer(ByteSource video, ByteSource subtitle, StatusListener listener) {
        this.video = video;
        this.subtitle = subtitle;
        this.token = randomToken();
        this.listener = listener;
    }

    public String token() {
        return token;
    }

    public int port() {
        return boundPort;
    }

    public int activeClients() {
        return activeClients.get();
    }

    public synchronized int start() throws IOException {
        if (running) return boundPort;
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(0));
        boundPort = serverSocket.getLocalPort();
        running = true;
        workers.execute(this::acceptLoop);
        return boundPort;
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        workers.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                workers.execute(() -> handleClient(client));
            } catch (IOException e) {
                if (running) break;
            }
        }
    }

    private void handleClient(Socket client) {
        int count = activeClients.incrementAndGet();
        if (listener != null) listener.onActiveClientsChanged(count);
        try {
            client.setSoTimeout(30_000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) return;

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                sendSimple(client.getOutputStream(), 400, "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String path = parts[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);

            String rangeHeader = null;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.regionMatches(true, 0, "Range:", 0, 6)) {
                    rangeHeader = line.substring(6).trim();
                }
            }

            OutputStream out = new BufferedOutputStream(client.getOutputStream(), COPY_BUFFER);
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                sendSimple(out, 405, "Method Not Allowed");
                return;
            }

            ByteSource target = resolveTarget(path);
            if (target == DENIED) {
                sendSimple(out, 403, "Forbidden");
                return;
            }
            if (target == null) {
                sendSimple(out, 404, "Not Found");
                return;
            }

            serveSource(out, target, "HEAD".equals(method), rangeHeader);
        } catch (IOException ignored) {
            // Client closed or scrubbed away cleanly
        } finally {
            try {
                client.close();
            } catch (IOException ignored) {
            }
            int remaining = activeClients.decrementAndGet();
            if (listener != null) listener.onActiveClientsChanged(Math.max(0, remaining));
        }
    }

    private static final ByteSource DENIED = new ByteSource() {
        @Override public String fileName() { return ""; }
        @Override public String mimeType() { return ""; }
        @Override public long size() { return 0; }
        @Override public InputStream openStream(long offset) { return null; }
    };

    private ByteSource resolveTarget(String path) {
        if (path == null) return null;
        String videoPrefix = "/v/" + token;
        String subPrefix = "/s/" + token;
        if (path.equals(videoPrefix) || path.startsWith(videoPrefix + "/")) {
            return video;
        }
        if (subtitle != null && (path.equals(subPrefix) || path.startsWith(subPrefix + "/"))) {
            return subtitle;
        }
        if (path.startsWith("/v/") || path.startsWith("/s/")) {
            return DENIED;
        }
        return null;
    }

    private void serveSource(OutputStream out, ByteSource source, boolean headOnly, String rangeHeader)
            throws IOException {
        long total = source.size();
        if (total < 0) total = 0;

        long start = 0;
        long end = Math.max(0, total - 1);
        boolean partial = false;

        if (rangeHeader != null && total > 0) {
            long[] parsed = parseRange(rangeHeader, total);
            if (parsed == null) {
                String hdr = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                        + "Content-Range: bytes */" + total + "\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return;
            }
            start = parsed[0];
            end = parsed[1];
            partial = true;
        }

        long length = total == 0 ? 0 : (end - start + 1);
        StringBuilder hdr = new StringBuilder();
        hdr.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        hdr.append("Content-Type: ").append(source.mimeType()).append("\r\n");
        hdr.append("Accept-Ranges: bytes\r\n");
        hdr.append("Content-Length: ").append(length).append("\r\n");
        if (partial) {
            hdr.append("Content-Range: bytes ").append(start).append('-').append(end)
                    .append('/').append(total).append("\r\n");
        }
        hdr.append("Cache-Control: no-store\r\n");
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();

        if (headOnly || length == 0) return;

        try (InputStream in = source.openStream(start)) {
            byte[] buf = new byte[COPY_BUFFER];
            long remaining = length;
            while (remaining > 0 && running) {
                int toRead = (int) Math.min(buf.length, remaining);
                int read = in.read(buf, 0, toRead);
                if (read < 0) break;
                out.write(buf, 0, read);
                remaining -= read;
            }
            out.flush();
        }
    }

    /** Parses a single HTTP Range spec (`bytes=start-end`, `bytes=start-`, `bytes=-suffix`). */
    public static long[] parseRange(String header, long totalSize) {
        if (header == null || totalSize <= 0) return null;
        String lower = header.trim().toLowerCase(Locale.ROOT);
        if (!lower.startsWith("bytes=")) return null;
        String spec = lower.substring(6).trim();
        int comma = spec.indexOf(',');
        if (comma >= 0) spec = spec.substring(0, comma).trim();
        int dash = spec.indexOf('-');
        if (dash < 0) return null;

        String a = spec.substring(0, dash).trim();
        String b = spec.substring(dash + 1).trim();
        try {
            long start;
            long end;
            if (a.isEmpty()) {
                long suffix = Long.parseLong(b);
                if (suffix <= 0) return null;
                start = Math.max(0, totalSize - suffix);
                end = totalSize - 1;
            } else {
                start = Long.parseLong(a);
                end = b.isEmpty() ? totalSize - 1 : Math.min(totalSize - 1, Long.parseLong(b));
            }
            if (start < 0 || start >= totalSize || end < start) return null;
            return new long[]{start, end};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Skips exact byte count on non-channel streams. */
    public static void skipFully(InputStream in, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped > 0) {
                remaining -= skipped;
            } else {
                int b = in.read();
                if (b < 0) throw new EOFException("Unexpected EOF while skipping");
                remaining--;
            }
        }
    }

    private static void sendSimple(OutputStream out, int code, String reason) throws IOException {
        String body = code + " " + reason + "\n";
        String msg = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: text/plain\r\n"
                + "Content-Length: " + body.length() + "\r\n"
                + "Connection: close\r\n\r\n" + body;
        out.write(msg.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String randomToken() {
        byte[] bytes = new byte[12];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(24);
        for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        return sb.toString();
    }
}
