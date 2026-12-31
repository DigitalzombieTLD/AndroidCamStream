package com.digitalzombie.camstream;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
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
    private final javax.net.ServerSocketFactory socketFactory; // null = plain HTTP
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
        this(port, auth, backend, null);
    }

    /** @param socketFactory an SSLServerSocketFactory for HTTPS, or null for plain HTTP */
    HttpServer(int port, Auth auth, StreamBackend backend, javax.net.ServerSocketFactory socketFactory) {
        this.port = port;
        this.auth = auth;
        this.backend = backend;
        this.socketFactory = socketFactory;
    }

    void start() throws IOException {
        ServerSocket s = socketFactory != null ? socketFactory.createServerSocket() : new ServerSocket();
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
        String query = "";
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
        } catch (SocketException | javax.net.ssl.SSLException e) {
            // client went away or failed the TLS handshake (scanners, untrusted-certificate warnings, ...)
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
        } else if (get && !backend.streamingEnabled() && (path.equals("/stream.mjpg") || path.equals("/video")
                || path.equals("/video.mjpg") || path.equals("/snapshot.jpg") || path.equals("/snapshot")
                || path.equals("/audio.wav") || path.equals("/audio"))) {
            respond(out, 503, "text/plain", "Streaming is switched off".getBytes(StandardCharsets.UTF_8), "");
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
        } else if (get && path.equals("/favicon.ico")) {
            respond(out, 204, "image/x-icon", new byte[0], "");
        } else if (get && path.equals("/api/overlay")) {
            // Plain GET on purpose, so the text can be changed from a browser address bar or a simple script.
            Map<String, String> q = parseQuery(req.query);
            String both = q.get("text");
            String stream = q.containsKey("stream") ? q.get("stream") : both;
            String timelapse = q.containsKey("timelapse") ? q.get("timelapse") : both;
            try {
                respondJson(out, 200, backend.setOverlayText(stream, timelapse));
            } catch (Exception e) {
                respondJson(out, 400, "{\"error\":" + org.json.JSONObject.quote(String.valueOf(e.getMessage())) + "}");
            }
        } else if (get && path.equals("/api/https")) {
            respondJson(out, 200, backend.httpsJson());
        } else if (req.method.equals("POST") && path.equals("/api/https")) {
            if (!isJson(req)) {
                respondJson(out, 415, "{\"error\":\"Content-Type must be application/json\"}");
                return;
            }
            String body = new String(req.body, StandardCharsets.UTF_8);
            try {
                org.json.JSONObject o = new org.json.JSONObject(body);
                // The KAS password may only be changed from the web when the interface itself is password protected.
                if (!o.optString("kasPassword", "").isEmpty() && !auth.enabled()) {
                    respondJson(out, 403, "{\"error\":\"Set a web password in the app first, then the KAS password can be entered here\"}");
                    return;
                }
                respondJson(out, 200, backend.httpsAction(body));
            } catch (Exception e) {
                respondJson(out, 400, "{\"error\":" + org.json.JSONObject.quote(String.valueOf(e.getMessage())) + "}");
            }
        } else if (get && path.equals("/api/motion/log")) {
            respond(out, 200, "text/plain; charset=utf-8", backend.motionLogText().getBytes(StandardCharsets.UTF_8),
                    "Cache-Control: no-store\r\n");
        } else if (get && path.equals("/api/motion")) {
            respondJson(out, 200, backend.motionJson());
        } else if (req.method.equals("POST") && path.equals("/api/motion")) {
            if (!isJson(req)) {
                respondJson(out, 415, "{\"error\":\"Content-Type must be application/json\"}");
                return;
            }
            try {
                respondJson(out, 200, backend.motionAction(new String(req.body, StandardCharsets.UTF_8)));
            } catch (Exception e) {
                respondJson(out, 400, "{\"error\":" + org.json.JSONObject.quote(String.valueOf(e.getMessage())) + "}");
            }
        } else if (get && path.startsWith("/motion/")) {
            MotionStore ms = backend.motionStore();
            File f = ms == null ? null : ms.file(path.substring("/motion/".length()));
            if (f == null || !f.isFile()) {
                respond(out, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8), "");
            } else {
                serveFile(out, f, "video/mp4", req.headers.get("range"), req.query.contains("download=1") ? f.getName() : null);
            }
        } else if (get && path.equals("/api/timelapse")) {
            respondJson(out, 200, backend.timelapseJson());
        } else if (req.method.equals("POST") && path.equals("/api/timelapse")) {
            if (!isJson(req)) {
                respondJson(out, 415, "{\"error\":\"Content-Type must be application/json\"}");
                return;
            }
            try {
                respondJson(out, 200, backend.timelapseAction(new String(req.body, StandardCharsets.UTF_8)));
            } catch (Exception e) {
                respondJson(out, 400, "{\"error\":" + org.json.JSONObject.quote(String.valueOf(e.getMessage())) + "}");
            }
        } else if (get && path.startsWith("/timelapse/")) {
            serveTimelapse(req, out);
        } else if (req.method.equals("POST") && path.equals("/api/settings")) {
            // Requiring JSON content type blocks cross-site form posts (they would need a CORS preflight).
            if (!isJson(req)) {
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

    static Map<String, String> parseQuery(String query) {
        Map<String, String> m = new HashMap<>();
        if (query == null || query.isEmpty()) return m;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            try {
                String k = java.net.URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), "UTF-8");
                String v = eq < 0 ? "" : java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                m.put(k, v);
            } catch (java.io.UnsupportedEncodingException | IllegalArgumentException ignored) {
                // skip malformed pairs
            }
        }
        return m;
    }

    private static boolean isJson(Request req) {
        String ct = req.headers.get("content-type");
        return ct != null && ct.toLowerCase(Locale.ROOT).startsWith("application/json");
    }

    /** /timelapse/&lt;session&gt;/video.mp4 | images.zip | last.jpg  (add ?download=1 to force a download). */
    private void serveTimelapse(Request req, OutputStream out) throws IOException {
        TimelapseStore store = backend.timelapseStore();
        String[] parts = req.path.split("/");
        if (store == null || parts.length != 4 || !TimelapseStore.validName(parts[2])) {
            respond(out, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8), "");
            return;
        }
        String session = parts[2];
        String file = parts[3];
        boolean download = req.query.contains("download=1");
        File dir = store.sessionDir(session);
        if (dir == null || !dir.isDirectory()) {
            respond(out, 404, "text/plain", "No such session".getBytes(StandardCharsets.UTF_8), "");
        } else if (file.equals("video.mp4")) {
            File video = new File(dir, TimelapseStore.VIDEO_FILE);
            if (!video.isFile()) {
                respond(out, 404, "text/plain", "No video in this session".getBytes(StandardCharsets.UTF_8), "");
                return;
            }
            serveFile(out, video, "video/mp4", req.headers.get("range"), download ? session + ".mp4" : null);
        } else if (file.equals("images.zip")) {
            String head = "HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\n"
                    + "Content-Disposition: attachment; filename=\"" + session + ".zip\"\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            store.writeZip(session, out);
            out.flush();
        } else if (file.equals("last.jpg")) {
            File last = store.latestFrame(session, backend.timelapseActiveFrames(session));
            if (last == null) {
                respond(out, 404, "text/plain", "No frames yet".getBytes(StandardCharsets.UTF_8), "");
                return;
            }
            serveFile(out, last, "image/jpeg", null, null);
        } else {
            respond(out, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8), "");
        }
    }

    /** Serves a file with single-range support (needed for seeking in browser video players). */
    private static void serveFile(OutputStream out, File f, String type, String rangeHeader, String downloadName)
            throws IOException {
        long size = f.length();
        long start = 0;
        long end = size - 1;
        boolean partial = false;
        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && !rangeHeader.contains(",")) {
            String[] r = rangeHeader.substring(6).trim().split("-", -1);
            try {
                if (r[0].isEmpty()) { // suffix range: last N bytes
                    start = Math.max(0, size - Long.parseLong(r[1]));
                } else {
                    start = Long.parseLong(r[0]);
                    if (r.length > 1 && !r[1].isEmpty()) end = Math.min(end, Long.parseLong(r[1]));
                }
                partial = true;
            } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
                partial = false;
                start = 0;
                end = size - 1;
            }
            if (partial && (start > end || start >= size)) {
                respond(out, 416, "text/plain", new byte[0], "Content-Range: bytes */" + size + "\r\n");
                return;
            }
        }
        long length = end - start + 1;
        StringBuilder h = new StringBuilder();
        h.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: ").append(type).append("\r\n");
        h.append("Content-Length: ").append(length).append("\r\n");
        h.append("Accept-Ranges: bytes\r\n");
        if (partial) h.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size)
                .append("\r\n");
        if (downloadName != null) {
            h.append("Content-Disposition: attachment; filename=\"").append(downloadName).append("\"\r\n");
        }
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
        try (FileInputStream in = new FileInputStream(f)) {
            long skipped = 0;
            while (skipped < start) {
                long n = in.skip(start - skipped);
                if (n <= 0) break;
                skipped += n;
            }
            byte[] buf = new byte[64 * 1024];
            long left = length;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
        }
        out.flush();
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
            while (running && backend.streamingEnabled()) {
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
            while (running && backend.streamingEnabled()) {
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
            case 204: return "No Content";
            case 206: return "Partial Content";
            case 403: return "Forbidden";
            case 415: return "Unsupported Media Type";
            case 416: return "Range Not Satisfiable";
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
        r.query = q >= 0 ? target.substring(q + 1) : "";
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
