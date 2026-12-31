package com.digitalzombie.camstream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Minimal HTTP/1.1 server: web UI, REST API, MJPEG stream, snapshots and a WAV audio stream.
 * One thread per connection, every response closes the connection.
 */
final class HttpServer {
    private static final String TAG = "HttpServer";
    private static final String BOUNDARY = "camstreamframe";
    private static final int MAX_BODY = 64 * 1024;

    private final int port;
    private final Auth auth;
    private final StreamBackend backend;
    private final ExecutorService pool = Executors.newCachedThreadPool(new ThreadFactory() {
        private int n;

        @Override
        public synchronized Thread newThread(Runnable r) {
            Thread t = new Thread(r, "http-" + (n++));
            t.setDaemon(true);
            return t;
        }
    });
    private volatile ServerSocket server;
    private volatile boolean running;

    HttpServer(int port, Auth auth, StreamBackend backend) {
        this.port = port;
        this.auth = auth;
        this.backend = backend;
    }

    void start() throws IOException {
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(port));
        server = s;
        running = true;
        Thread t = new Thread(this::acceptLoop, "http-accept");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket c = server.accept();
                c.setTcpNoDelay(true);
                pool.execute(() -> handle(c));
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept failed", e);
            }
        }
    }

    // ------------------------------------------------------------------ request handling

    private static final class Request {
        String method;
        String path;
        Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(15000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            Request req = readRequest(in);
            if (req == null) return;
            socket.setSoTimeout(0);

            if (!auth.check(req.headers.get("authorization"))) {
                byte[] b = "Authentication required".getBytes(StandardCharsets.UTF_8);
                respond(out, 401, "text/plain", b, "WWW-Authenticate: Basic realm=\"CamStream\"\r\n");
                return;
            }
            route(req, out);
        } catch (SocketException e) {
            // client went away
        } catch (Exception e) {
            Log.w(TAG, "request failed", e);
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void route(Request req, OutputStream out) throws Exception {
        String path = req.path;
        boolean get = req.method.equals("GET") || req.method.equals("HEAD");
        if (get && (path.equals("/") || path.equals("/index.html"))) {
            respond(out, 200, "text/html; charset=utf-8", backend.webUi(), "");
        } else if (get && (path.equals("/stream.mjpg") || path.equals("/video") || path.equals("/video.mjpg"))) {
            serveMjpeg(out);
        } else if (get && (path.equals("/snapshot.jpg") || path.equals("/snapshot"))) {
            JpegHub.Frame f = backend.jpeg().snapshot(4000);
            if (f == null) {
                respond(out, 503, "text/plain", "No frame available".getBytes(StandardCharsets.UTF_8), "");
            } else {
                respond(out, 200, "image/jpeg", f.data, "Cache-Control: no-store\r\n");
            }
        } else if (get && (path.equals("/audio.wav") || path.equals("/audio"))) {
            serveAudio(out);
        } else if (get && path.equals("/api/capabilities")) {
            respondJson(out, 200, backend.capabilitiesJson());
        } else if (get && path.equals("/api/status")) {
            respondJson(out, 200, backend.statusJson());
        } else if (get && path.equals("/api/settings")) {
            respondJson(out, 200, backend.settingsJson());
        } else if (req.method.equals("POST") && path.equals("/api/settings")) {
            // Requiring JSON content type blocks cross-site form posts (they would need a CORS preflight).
            String ct = req.headers.get("content-type");
            if (ct == null || !ct.toLowerCase(Locale.ROOT).startsWith("application/json")) {
                respondJson(out, 415, "{\"error\":\"Content-Type must be application/json\"}");
                return;
            }
            try {
                respondJson(out, 200, backend.applySettings(new String(req.body, StandardCharsets.UTF_8)));
            } catch (Exception e) {
                respondJson(out, 400, "{\"error\":" + org.json.JSONObject.quote(String.valueOf(e.getMessage())) + "}");
            }
        } else {
            respond(out, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8), "");
        }
    }

    private void serveMjpeg(OutputStream out) throws IOException {
        JpegHub hub = backend.jpeg();
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: multipart/x-mixed-replace; boundary=" + BOUNDARY + "\r\n"
                + "Cache-Control: no-store, no-cache, must-revalidate\r\n"
                + "Pragma: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        hub.clientConnected();
        try {
            long seq = 0;
            while (running) {
                JpegHub.Frame f = hub.awaitNext(seq, 5000);
                if (f == null) continue;
                seq = f.seq;
                String part = "--" + BOUNDARY + "\r\nContent-Type: image/jpeg\r\nContent-Length: "
                        + f.data.length + "\r\n\r\n";
                out.write(part.getBytes(StandardCharsets.ISO_8859_1));
                out.write(f.data);
                out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            }
        } catch (InterruptedException ignored) {
        } finally {
            hub.clientDisconnected();
        }
    }

    private void serveAudio(OutputStream out) throws IOException {
        AudioHub hub = backend.audio();
        if (hub == null) {
            respond(out, 404, "text/plain", "Audio is disabled".getBytes(StandardCharsets.UTF_8), "");
            return;
        }
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: audio/wav\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(wavHeader(hub.sampleRate, hub.channels));
        out.flush();
        BlockingQueue<byte[]> q = hub.subscribe();
        try {
            while (running) {
                byte[] chunk = q.poll(2, TimeUnit.SECONDS);
                if (chunk == null) {
                    if (backend.audio() != hub) return; // capture restarted: end the response so the client reconnects
                    continue;
                }
                out.write(chunk);
                out.flush();
            }
        } catch (InterruptedException ignored) {
        } finally {
            hub.unsubscribe(q);
        }
    }

    /** WAV header with "unknown length" sizes so players keep reading a live stream. */
    static byte[] wavHeader(int sampleRate, int channels) {
        ByteArrayOutputStream b = new ByteArrayOutputStream(44);
        int byteRate = sampleRate * channels * 2;
        b.write('R'); b.write('I'); b.write('F'); b.write('F');
        le32(b, 0xFFFFFFFF);
        b.write('W'); b.write('A'); b.write('V'); b.write('E');
        b.write('f'); b.write('m'); b.write('t'); b.write(' ');
        le32(b, 16);
        le16(b, 1);
        le16(b, channels);
        le32(b, sampleRate);
        le32(b, byteRate);
        le16(b, channels * 2);
        le16(b, 16);
        b.write('d'); b.write('a'); b.write('t'); b.write('a');
        le32(b, 0xFFFFFFFF);
        return b.toByteArray();
    }

    private static void le16(ByteArrayOutputStream b, int v) {
        b.write(v & 0xFF);
        b.write((v >> 8) & 0xFF);
    }

    private static void le32(ByteArrayOutputStream b, int v) {
        le16(b, v & 0xFFFF);
        le16(b, (v >>> 16) & 0xFFFF);
    }

    private static void respondJson(OutputStream out, int code, String json) throws IOException {
        respond(out, code, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8),
                "Cache-Control: no-store\r\n");
    }

    private static void respond(OutputStream out, int code, String type, byte[] body, String extraHeaders)
            throws IOException {
        String head = "HTTP/1.1 " + code + " " + reason(code) + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n"
                + extraHeaders + "\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 404: return "Not Found";
            case 415: return "Unsupported Media Type";
            case 503: return "Service Unavailable";
            default: return "Error";
        }
    }

    // ------------------------------------------------------------------ parsing

    static String readLine(InputStream in, int max) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                int n = sb.length();
                if (n > 0 && sb.charAt(n - 1) == '\r') sb.setLength(n - 1);
                return sb.toString();
            }
            sb.append((char) c);
            if (sb.length() > max) throw new IOException("line too long");
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static Request readRequest(InputStream in) throws IOException {
        String line = readLine(in, 8192);
        if (line == null || line.isEmpty()) return null;
        String[] parts = line.split(" ");
        if (parts.length < 2) return null;
        Request r = new Request();
        r.method = parts[0].toUpperCase(Locale.ROOT);
        String target = parts[1];
        int q = target.indexOf('?');
        r.path = q >= 0 ? target.substring(0, q) : target;
        for (int i = 0; i < 100; i++) {
            String h = readLine(in, 8192);
            if (h == null || h.isEmpty()) break;
            int colon = h.indexOf(':');
            if (colon > 0) {
                r.headers.put(h.substring(0, colon).trim().toLowerCase(Locale.ROOT), h.substring(colon + 1).trim());
            }
        }
        String cl = r.headers.get("content-length");
        if (cl != null) {
            int len;
            try {
                len = Integer.parseInt(cl);
            } catch (NumberFormatException e) {
                throw new IOException("bad content-length");
            }
            if (len < 0 || len > MAX_BODY) throw new IOException("body too large");
            byte[] body = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(body, off, len - off);
                if (n < 0) throw new IOException("truncated body");
                off += n;
            }
            r.body = body;
        }
        return r;
    }
}
