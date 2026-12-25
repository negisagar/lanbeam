package io.github.lostininaka.lanbeam.core;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class SingleFileHttpServerTest {

    private byte[] payload;
    private byte[] subPayload;
    private SingleFileHttpServer server;
    private int port;

    @Before
    public void setUp() throws IOException {
        payload = new byte[256 * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) ((i * 31 + 7) & 0xFF);
        }
        subPayload = "1\n00:00:00,000 --> 00:00:02,000\nHello TV\n".getBytes(StandardCharsets.UTF_8);

        SingleFileHttpServer.ByteSource video = new SingleFileHttpServer.ByteSource() {
            @Override public String fileName() { return "sample.mkv"; }
            @Override public String mimeType() { return "video/x-matroska"; }
            @Override public long size() { return payload.length; }
            @Override public InputStream openStream(long offset) {
                return new ByteArrayInputStream(payload, (int) offset, payload.length - (int) offset);
            }
        };
        SingleFileHttpServer.ByteSource sub = new SingleFileHttpServer.ByteSource() {
            @Override public String fileName() { return "sample.srt"; }
            @Override public String mimeType() { return "application/x-subrip"; }
            @Override public long size() { return subPayload.length; }
            @Override public InputStream openStream(long offset) {
                return new ByteArrayInputStream(subPayload, (int) offset, subPayload.length - (int) offset);
            }
        };
        server = new SingleFileHttpServer(video, sub, null);
        port = server.start();
    }

    @After
    public void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    public void tokenAuthorizationAndHeadAndFullGet() throws IOException {
        assertEquals(403, request("GET", "/v/wrongtoken/sample.mkv", null).status);
        assertEquals(403, request("GET", "/s/wrongtoken/sample.srt", null).status);
        assertEquals(404, request("GET", "/unknown", null).status);

        Response head = request("HEAD", "/v/" + server.token() + "/sample.mkv", null);
        assertEquals(200, head.status);
        assertEquals(0, head.body.length);

        Response full = request("GET", "/v/" + server.token() + "/sample.mkv", null);
        assertEquals(200, full.status);
        assertArrayEquals(payload, full.body);

        Response sub = request("GET", "/s/" + server.token() + "/sample.srt", null);
        assertEquals(200, sub.status);
        assertArrayEquals(subPayload, sub.body);
    }

    @Test
    public void supportsByteRangesSuffixAnd416() throws IOException {
        Response middle = request("GET", "/v/" + server.token() + "/sample.mkv", "bytes=1024-4095");
        assertEquals(206, middle.status);
        assertArrayEquals(Arrays.copyOfRange(payload, 1024, 4096), middle.body);

        Response suffix = request("GET", "/v/" + server.token() + "/sample.mkv", "bytes=-512");
        assertEquals(206, suffix.status);
        assertArrayEquals(Arrays.copyOfRange(payload, payload.length - 512, payload.length), suffix.body);

        Response tail = request("GET", "/v/" + server.token() + "/sample.mkv", "bytes=260000-");
        assertEquals(206, tail.status);
        assertArrayEquals(Arrays.copyOfRange(payload, 260000, payload.length), tail.body);

        Response oob = request("GET", "/v/" + server.token() + "/sample.mkv", "bytes=999999-");
        assertEquals(416, oob.status);
    }

    @Test
    public void concurrentScrubbingAndAbruptDisconnectsLeaveZeroActiveClients() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Callable<Boolean>> jobs = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                final int idx = i;
                jobs.add(() -> {
                    int start = (idx * 8192) % (payload.length - 4096);
                    int end = start + 4095;
                    Response r = request("GET", "/v/" + server.token() + "/sample.mkv", "bytes=" + start + "-" + end);
                    return r.status == 206 && Arrays.equals(Arrays.copyOfRange(payload, start, end + 1), r.body);
                });
            }
            for (int i = 0; i < 4; i++) {
                jobs.add(() -> {
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress("127.0.0.1", port), 1500);
                        OutputStream os = s.getOutputStream();
                        String req = "GET /v/" + server.token() + "/sample.mkv HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n";
                        os.write(req.getBytes(StandardCharsets.US_ASCII));
                        os.flush();
                        byte[] partial = new byte[128];
                        s.getInputStream().read(partial);
                    }
                    return true;
                });
            }
            List<Future<Boolean>> results = pool.invokeAll(jobs);
            for (Future<Boolean> f : results) {
                assertTrue(f.get());
            }
            long deadline = System.currentTimeMillis() + 2000L;
            while (server.activeClients() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertEquals(0, server.activeClients());
        } finally {
            pool.shutdownNow();
        }
    }

    private Response request(String method, String path, String range) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        if (range != null) conn.setRequestProperty("Range", range);
        int status = conn.getResponseCode();
        InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        byte[] body = readAll(in);
        conn.disconnect();
        return new Response(status, body);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) baos.write(buf, 0, n);
        return baos.toByteArray();
    }

    private static final class Response {
        final int status;
        final byte[] body;

        Response(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }
    }
}
