package com.digitalzombie.camstream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RTSP server (H.264 + AAC over RTP, UDP or TCP-interleaved) for players like VLC / ffplay.
 * Encoded data is pushed in via {@link #sendVideo} and {@link #sendAudio}.
 */
final class RtspServer {
    private static final String TAG = "RtspServer";
    private static final int VIDEO_PT = 96;
    private static final int AUDIO_PT = 97;
    private static final int MAX_PAYLOAD = 1300;
    private static final int AAC_FRAME_SAMPLES = 1024;

    /** Information the server needs about the running stream. */
    interface Media {
        byte[] sps();

        byte[] pps();

        String title();

        /** False while streaming is switched off: no new sessions. */
        boolean streamingEnabled();

        boolean hasAudio();

        int audioSampleRate();

        int audioChannels();

        /** Blocks until SPS/PPS are known (the encoder only produces them once frames flow). */
        void awaitVideoConfig(long timeoutMs);

        void requestKeyFrame();
    }

    /** Per-track RTP state shared by all clients (the same packets are sent to everyone). */
    private static final class RtpStream {
        final int payloadType;
        final int clockRate;
        final int ssrc;
        final int tsBase;
        int seq;
        long lastTs; // RTP timestamp of the last packet
        long lastPtsUs; // capture time of the last packet
        boolean started;
        long nextAudioTs = -1;
        volatile long packets;
        volatile long octets;

        RtpStream(int payloadType, int clockRate, SecureRandom rnd) {
            this.payloadType = payloadType;
            this.clockRate = clockRate;
            this.ssrc = rnd.nextInt();
            this.tsBase = rnd.nextInt();
            this.seq = rnd.nextInt(0xFFFF);
        }
    }

    private final int port;
    private final Auth auth;
    private final Media media;
    private final SecureRandom rnd = new SecureRandom();
    private final RtpStream video = new RtpStream(VIDEO_PT, 90000, rnd);
    private final RtpStream audio;
    private final long t0Us = System.nanoTime() / 1000;
    private final CopyOnWriteArrayList<Client> clients = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "rtsp-rtcp");
        t.setDaemon(true);
        return t;
    });
    private volatile ServerSocket server;
    private volatile boolean running;

    RtspServer(int port, Auth auth, Media media) {
        this.port = port;
        this.auth = auth;
        this.media = media;
        this.audio = new RtpStream(AUDIO_PT, media.audioSampleRate() > 0 ? media.audioSampleRate() : 44100, rnd);
    }

    void start() throws IOException {
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(port));
        server = s;
        running = true;
        Thread t = new Thread(this::acceptLoop, "rtsp-accept");
        t.setDaemon(true);
        t.start();
        timer.scheduleWithFixedDelay(this::sendReports, 3, 3, TimeUnit.SECONDS);
    }

    void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        timer.shutdownNow();
        closeAllClients();
    }

    void closeAllClients() {
        for (Client c : clients) c.close();
    }

    /** Number of clients currently receiving video. */
    int playingClients() {
        int n = 0;
        for (Client c : clients) if (c.playing) n++;
        return n;
    }

    boolean wantsVideo() {
        for (Client c : clients) if (c.playing && c.tracks[0].setup) return true;
        return false;
    }

    boolean wantsAudio() {
        for (Client c : clients) if (c.playing && c.tracks[1].setup) return true;
        return false;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                s.setTcpNoDelay(true);
                Client c = new Client(s);
                clients.add(c);
                Thread t = new Thread(c, "rtsp-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept failed", e);
            }
        }
    }

    // ------------------------------------------------------------------ media input

    /**
     * @param data  Annex-B H.264 access unit (start-code delimited NAL units)
     * @param ptsUs capture time in the System.nanoTime()/1000 domain
     */
    void sendVideo(byte[] data, int off, int len, long ptsUs) {
        if (!wantsVideo()) return;
        List<int[]> nals = H264Util.findNals(data, off, len);
        if (nals.isEmpty()) return;
        boolean idr = false;
        boolean hasSps = false;
        for (int[] n : nals) {
            int type = data[n[0]] & 0x1F;
            if (type == 5) idr = true;
            if (type == 7) hasSps = true;
        }

        List<byte[]> packets = new ArrayList<>();
        long ts = (video.tsBase + (ptsUs - t0Us) * 9 / 100) & 0xFFFFFFFFL;
        synchronized (video) {
            byte[] sps = media.sps();
            byte[] pps = media.pps();
            if (idr && !hasSps && sps != null && pps != null) {
                packetizeNal(packets, sps, 0, sps.length, ts, false);
                packetizeNal(packets, pps, 0, pps.length, ts, false);
            }
            for (int i = 0; i < nals.size(); i++) {
                int[] n = nals.get(i);
                packetizeNal(packets, data, n[0], n[1], ts, i == nals.size() - 1);
            }
            video.lastTs = ts;
            video.lastPtsUs = ptsUs;
            video.started = true;
            for (byte[] p : packets) {
                video.packets++;
                video.octets += p.length - 12;
            }
        }

        for (Client c : clients) {
            if (!c.playing || !c.tracks[0].setup) continue;
            if (!c.videoGate) {
                if (!idr) continue; // clients must start on a key frame
                c.videoGate = true;
            }
            for (byte[] p : packets) c.send(0, p);
        }
    }

    /** @param data one raw AAC access unit (no ADTS header) */
    void sendAudio(byte[] data, int off, int len, long ptsUs) {
        if (!wantsAudio() || len <= 0 || len > 0x1FFF) return;
        byte[] pkt = new byte[12 + 4 + len];
        synchronized (audio) {
            long wallTs = (audio.tsBase + (ptsUs - t0Us) * audio.clockRate / 1000000L) & 0xFFFFFFFFL;
            // Use a steady sample-count timeline, only resyncing to the wall clock after gaps.
            if (audio.nextAudioTs < 0 || Math.abs(signedDiff(wallTs, audio.nextAudioTs)) > audio.clockRate / 2) {
                audio.nextAudioTs = wallTs;
            }
            long ts = audio.nextAudioTs;
            audio.nextAudioTs = (ts + AAC_FRAME_SAMPLES) & 0xFFFFFFFFL;
            writeRtpHeader(pkt, audio, ts, true);
            pkt[12] = 0;
            pkt[13] = 16; // AU-headers-length: one 16 bit header
            pkt[14] = (byte) (len >> 5);
            pkt[15] = (byte) ((len & 0x1F) << 3);
            System.arraycopy(data, off, pkt, 16, len);
            audio.lastTs = ts;
            audio.lastPtsUs = ptsUs;
            audio.started = true;
            audio.packets++;
            audio.octets += len + 4;
        }
        for (Client c : clients) {
            if (c.playing && c.tracks[1].setup) c.send(1, pkt);
        }
    }

    private static long signedDiff(long a, long b) {
        return (int) (a - b);
    }

    // ------------------------------------------------------------------ RTP packetization

    private void writeRtpHeader(byte[] pkt, RtpStream s, long ts, boolean marker) {
        pkt[0] = (byte) 0x80;
        pkt[1] = (byte) ((marker ? 0x80 : 0) | s.payloadType);
        int seq = s.seq++ & 0xFFFF;
        pkt[2] = (byte) (seq >> 8);
        pkt[3] = (byte) seq;
        pkt[4] = (byte) (ts >> 24);
        pkt[5] = (byte) (ts >> 16);
        pkt[6] = (byte) (ts >> 8);
        pkt[7] = (byte) ts;
        pkt[8] = (byte) (s.ssrc >> 24);
        pkt[9] = (byte) (s.ssrc >> 16);
        pkt[10] = (byte) (s.ssrc >> 8);
        pkt[11] = (byte) s.ssrc;
    }

    /** RFC 6184: single NAL unit packet, or FU-A fragments if the NAL is too large. */
    private void packetizeNal(List<byte[]> out, byte[] d, int off, int len, long ts, boolean lastOfAu) {
        if (len <= 0) return;
        if (len <= MAX_PAYLOAD) {
            byte[] pkt = new byte[12 + len];
            writeRtpHeader(pkt, video, ts, lastOfAu);
            System.arraycopy(d, off, pkt, 12, len);
            out.add(pkt);
            return;
        }
        int header = d[off] & 0xFF;
        int fuIndicator = (header & 0xE0) | 28;
        int type = header & 0x1F;
        int pos = off + 1;
        int end = off + len;
        boolean first = true;
        while (pos < end) {
            int chunk = Math.min(MAX_PAYLOAD - 2, end - pos);
            boolean last = pos + chunk >= end;
            byte[] pkt = new byte[12 + 2 + chunk];
            writeRtpHeader(pkt, video, ts, last && lastOfAu);
            pkt[12] = (byte) fuIndicator;
            pkt[13] = (byte) ((first ? 0x80 : 0) | (last ? 0x40 : 0) | type);
            System.arraycopy(d, pos, pkt, 14, chunk);
            out.add(pkt);
            pos += chunk;
            first = false;
        }
    }

    // ------------------------------------------------------------------ RTCP

    private void sendReports() {
        try {
            for (Client c : clients) {
                if (!c.playing) continue;
                for (int i = 0; i < 2; i++) {
                    RtpStream s = i == 0 ? video : audio;
                    if (!c.tracks[i].setup) continue;
                    byte[] sr = senderReport(s);
                    if (sr != null) c.sendRtcp(i, sr);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "rtcp failed", t);
        }
    }

    private byte[] senderReport(RtpStream s) {
        long lastTs;
        long lastPts;
        synchronized (s) {
            if (!s.started) return null;
            lastTs = s.lastTs;
            lastPts = s.lastPtsUs;
        }
        long nowUs = System.nanoTime() / 1000;
        long rtpNow = (lastTs + (nowUs - lastPts) * s.clockRate / 1000000L) & 0xFFFFFFFFL;
        long ms = System.currentTimeMillis();
        long ntpSec = ms / 1000 + 2208988800L;
        long ntpFrac = ((ms % 1000) << 32) / 1000;

        byte[] cname = "camstream@android".getBytes(StandardCharsets.US_ASCII);
        int sdesItemLen = 2 + cname.length + 1; // type, length, text, terminating null
        int sdesPad = (4 - (4 + sdesItemLen) % 4) % 4;
        int sdesLen = 4 + 4 + sdesItemLen + sdesPad; // header + ssrc + items
        byte[] p = new byte[28 + sdesLen];
        p[0] = (byte) 0x80;
        p[1] = (byte) 200;
        p[3] = 6;
        put32(p, 4, s.ssrc);
        put32(p, 8, (int) ntpSec);
        put32(p, 12, (int) ntpFrac);
        put32(p, 16, (int) rtpNow);
        put32(p, 20, (int) s.packets);
        put32(p, 24, (int) s.octets);
        int o = 28;
        p[o] = (byte) 0x81;
        p[o + 1] = (byte) 202;
        int words = sdesLen / 4 - 1;
        p[o + 2] = (byte) (words >> 8);
        p[o + 3] = (byte) words;
        put32(p, o + 4, s.ssrc);
        p[o + 8] = 1; // CNAME
        p[o + 9] = (byte) cname.length;
        System.arraycopy(cname, 0, p, o + 10, cname.length);
        return p;
    }

    private static void put32(byte[] b, int o, int v) {
        b[o] = (byte) (v >> 24);
        b[o + 1] = (byte) (v >> 16);
        b[o + 2] = (byte) (v >> 8);
        b[o + 3] = (byte) v;
    }

    // ------------------------------------------------------------------ SDP

    private String buildSdp(String host) {
        byte[] sps = media.sps();
        byte[] pps = media.pps();
        java.util.Base64.Encoder b64 = java.util.Base64.getEncoder();
        StringBuilder sb = new StringBuilder();
        sb.append("v=0\r\n");
        sb.append("o=- ").append(System.currentTimeMillis() / 1000).append(" 1 IN IP4 ").append(host).append("\r\n");
        String title = media.title() == null ? "CamStream" : media.title().replaceAll("[\\r\\n]+", " ");
        sb.append("s=").append(title).append("\r\n");
        sb.append("c=IN IP4 0.0.0.0\r\n");
        sb.append("t=0 0\r\n");
        sb.append("a=control:*\r\n");
        sb.append("m=video 0 RTP/AVP ").append(VIDEO_PT).append("\r\n");
        sb.append("a=rtpmap:").append(VIDEO_PT).append(" H264/90000\r\n");
        sb.append("a=fmtp:").append(VIDEO_PT).append(" packetization-mode=1");
        if (sps != null && sps.length >= 4) {
            sb.append(String.format(Locale.US, ";profile-level-id=%02X%02X%02X",
                    sps[1] & 0xFF, sps[2] & 0xFF, sps[3] & 0xFF));
            sb.append(";sprop-parameter-sets=").append(b64.encodeToString(sps));
            if (pps != null) sb.append(",").append(b64.encodeToString(pps));
        }
        sb.append("\r\n");
        sb.append("a=control:trackID=0\r\n");
        if (media.hasAudio()) {
            int rate = media.audioSampleRate();
            int ch = media.audioChannels();
            sb.append("m=audio 0 RTP/AVP ").append(AUDIO_PT).append("\r\n");
            sb.append("a=rtpmap:").append(AUDIO_PT).append(" mpeg4-generic/").append(rate).append("/").append(ch)
                    .append("\r\n");
            sb.append("a=fmtp:").append(AUDIO_PT)
                    .append(" streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;")
                    .append("indexdeltalength=3;config=").append(AacConfig.hex(rate, ch)).append("\r\n");
            sb.append("a=control:trackID=1\r\n");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ client connection

    private static final class Track {
        volatile boolean setup;
        boolean tcp;
        int channel; // interleaved RTP channel (RTCP = channel + 1)
        DatagramSocket rtpSocket;
        DatagramSocket rtcpSocket;
        int clientRtpPort;
        int clientRtcpPort;
        boolean srSent; // an RTCP sender report goes out before the first RTP packet
    }

    private static final Pattern INTERLEAVED = Pattern.compile("interleaved=(\\d+)(?:-(\\d+))?");
    private static final Pattern CLIENT_PORT = Pattern.compile("client_port=(\\d+)(?:-(\\d+))?");

    private final class Client implements Runnable {
        final Socket socket;
        final Track[] tracks = {new Track(), new Track()};
        final String sessionId = Long.toHexString(rnd.nextLong() & Long.MAX_VALUE);
        final Object writeLock = new Object();
        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(800);
        volatile boolean playing;
        volatile boolean videoGate;
        volatile boolean closed;
        InputStream in;
        OutputStream out;
        Thread writer;

        Client(Socket socket) {
            this.socket = socket;
        }

        void close() {
            if (closed) return;
            closed = true;
            playing = false;
            clients.remove(this);
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            for (Track t : tracks) {
                if (t.rtpSocket != null) t.rtpSocket.close();
                if (t.rtcpSocket != null) t.rtcpSocket.close();
            }
            if (writer != null) writer.interrupt();
        }

        /** Sends one RTP packet of track {@code idx}; never blocks the encoder threads for long. */
        void send(int idx, byte[] pkt) {
            Track t = tracks[idx];
            if (!t.srSent) {
                t.srSent = true;
                byte[] sr = senderReport(idx == 0 ? video : audio);
                if (sr != null) sendRtcp(idx, sr);
            }
            try {
                if (t.tcp) {
                    byte[] framed = new byte[4 + pkt.length];
                    framed[0] = '$';
                    framed[1] = (byte) t.channel;
                    framed[2] = (byte) (pkt.length >> 8);
                    framed[3] = (byte) pkt.length;
                    System.arraycopy(pkt, 0, framed, 4, pkt.length);
                    if (!queue.offer(framed)) {
                        // client too slow: drop everything and resync on the next key frame
                        queue.clear();
                        videoGate = false;
                    }
                } else if (t.rtpSocket != null) {
                    t.rtpSocket.send(new DatagramPacket(pkt, pkt.length, socket.getInetAddress(), t.clientRtpPort));
                }
            } catch (IOException e) {
                // UDP errors are ignored; the TCP control connection decides when the client is gone
            }
        }

        void sendRtcp(int idx, byte[] pkt) {
            Track t = tracks[idx];
            try {
                if (t.tcp) {
                    byte[] framed = new byte[4 + pkt.length];
                    framed[0] = '$';
                    framed[1] = (byte) (t.channel + 1);
                    framed[2] = (byte) (pkt.length >> 8);
                    framed[3] = (byte) pkt.length;
                    System.arraycopy(pkt, 0, framed, 4, pkt.length);
                    queue.offer(framed);
                } else if (t.rtcpSocket != null) {
                    t.rtcpSocket.send(new DatagramPacket(pkt, pkt.length, socket.getInetAddress(), t.clientRtcpPort));
                }
            } catch (IOException ignored) {
            }
        }

        @Override
        public void run() {
            try {
                socket.setSoTimeout(120000);
                in = new BufferedInputStream(socket.getInputStream());
                out = new BufferedOutputStream(socket.getOutputStream());
                while (!closed) {
                    int first;
                    try {
                        first = in.read();
                    } catch (SocketTimeoutException e) {
                        if (playing && (tracks[0].tcp || tracks[1].tcp)) continue; // interleaved clients may stay quiet
                        break;
                    }
                    if (first < 0) break;
                    if (first == '$') { // RTCP from the client over the interleaved channel: ignore
                        in.read();
                        int len = (in.read() << 8) | in.read();
                        long skipped = 0;
                        while (skipped < len) {
                            long n = in.skip(len - skipped);
                            if (n <= 0) {
                                if (in.read() < 0) throw new IOException("eof");
                                n = 1;
                            }
                            skipped += n;
                        }
                        continue;
                    }
                    String line = ((char) first) + nullToEmpty(HttpServer.readLine(in, 8192));
                    if (line.trim().isEmpty()) continue;
                    handleRequest(line);
                }
            } catch (IOException e) {
                // connection ended
            } catch (Throwable t) {
                Log.w(TAG, "client error", t);
            } finally {
                close();
            }
        }

        private String nullToEmpty(String s) {
            return s == null ? "" : s;
        }

        private void handleRequest(String requestLine) throws IOException {
            String[] parts = requestLine.trim().split(" ");
            String method = parts[0].toUpperCase(Locale.ROOT);
            String uri = parts.length > 1 ? parts[1] : "";
            Map<String, String> h = new HashMap<>();
            for (int i = 0; i < 100; i++) {
                String l = HttpServer.readLine(in, 8192);
                if (l == null || l.isEmpty()) break;
                int c = l.indexOf(':');
                if (c > 0) h.put(l.substring(0, c).trim().toLowerCase(Locale.ROOT), l.substring(c + 1).trim());
            }
            String cl = h.get("content-length");
            if (cl != null) {
                int n = Integer.parseInt(cl);
                if (n < 0 || n > 65536) throw new IOException("body too large");
                byte[] skip = new byte[n];
                int off = 0;
                while (off < n) {
                    int r = in.read(skip, off, n - off);
                    if (r < 0) throw new IOException("eof");
                    off += r;
                }
            }
            String cseq = h.containsKey("cseq") ? h.get("cseq") : "0";

            if (!method.equals("OPTIONS") && !auth.check(h.get("authorization"))) {
                reply(cseq, 401, "Unauthorized", "WWW-Authenticate: Basic realm=\"CamStream\"\r\n", null);
                return;
            }

            switch (method) {
                case "OPTIONS":
                    reply(cseq, 200, "OK",
                            "Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER\r\n",
                            null);
                    break;
                case "DESCRIBE": {
                    if (!media.streamingEnabled()) {
                        reply(cseq, 503, "Service Unavailable", "", null);
                        break;
                    }
                    media.awaitVideoConfig(5000);
                    if (media.sps() == null) {
                        reply(cseq, 503, "Service Unavailable", "", null);
                        break;
                    }
                    String host = socket.getLocalAddress().getHostAddress();
                    String base = "rtsp://" + host + ":" + port + "/live/";
                    reply(cseq, 200, "OK",
                            "Content-Base: " + base + "\r\nContent-Type: application/sdp\r\n",
                            buildSdp(host));
                    break;
                }
                case "SETUP":
                    setup(cseq, uri, h.get("transport"));
                    break;
                case "PLAY":
                    if (!tracks[0].setup && !tracks[1].setup) {
                        reply(cseq, 455, "Method Not Valid in This State", "", null);
                        break;
                    }
                    startWriterIfNeeded();
                    videoGate = false;
                    playing = true;
                    media.requestKeyFrame();
                    reply(cseq, 200, "OK", "Range: npt=0.000-\r\nSession: " + sessionId + "\r\n", null);
                    break;
                case "PAUSE":
                    playing = false;
                    reply(cseq, 200, "OK", "Session: " + sessionId + "\r\n", null);
                    break;
                case "TEARDOWN":
                    reply(cseq, 200, "OK", "Session: " + sessionId + "\r\n", null);
                    close();
                    break;
                case "GET_PARAMETER":
                case "SET_PARAMETER":
                    reply(cseq, 200, "OK", "Session: " + sessionId + "\r\n", null);
                    break;
                default:
                    reply(cseq, 501, "Not Implemented", "", null);
            }
        }

        private void setup(String cseq, String uri, String transport) throws IOException {
            int idx = uri.contains("trackID=1") ? 1 : 0;
            if (idx == 1 && !media.hasAudio()) {
                reply(cseq, 404, "Not Found", "", null);
                return;
            }
            if (transport == null) {
                reply(cseq, 461, "Unsupported Transport", "", null);
                return;
            }
            Track t = tracks[idx];
            RtpStream stream = idx == 0 ? video : audio;
            String lower = transport.toLowerCase(Locale.ROOT);
            String resp;
            if (lower.contains("multicast")) {
                reply(cseq, 461, "Unsupported Transport", "", null);
                return;
            } else if (lower.contains("/tcp")) {
                Matcher m = INTERLEAVED.matcher(lower);
                int ch = m.find() ? Integer.parseInt(m.group(1)) : idx * 2;
                t.tcp = true;
                t.channel = ch;
                resp = "RTP/AVP/TCP;unicast;interleaved=" + ch + "-" + (ch + 1) + ";ssrc="
                        + String.format(Locale.US, "%08X", stream.ssrc);
            } else {
                Matcher m = CLIENT_PORT.matcher(lower);
                if (!m.find()) {
                    reply(cseq, 461, "Unsupported Transport", "", null);
                    return;
                }
                t.clientRtpPort = Integer.parseInt(m.group(1));
                t.clientRtcpPort = m.group(2) != null ? Integer.parseInt(m.group(2)) : t.clientRtpPort + 1;
                int serverPort = openUdpPair(t);
                if (serverPort < 0) {
                    reply(cseq, 500, "Internal Server Error", "", null);
                    return;
                }
                resp = "RTP/AVP;unicast;client_port=" + t.clientRtpPort + "-" + t.clientRtcpPort
                        + ";server_port=" + serverPort + "-" + (serverPort + 1)
                        + ";ssrc=" + String.format(Locale.US, "%08X", stream.ssrc);
            }
            t.setup = true;
            reply(cseq, 200, "OK", "Transport: " + resp + "\r\nSession: " + sessionId + ";timeout=60\r\n", null);
        }

        private int openUdpPair(Track t) {
            for (int i = 0; i < 100; i++) {
                int p = 20000 + (rnd.nextInt(20000) & ~1);
                DatagramSocket a = null;
                try {
                    a = new DatagramSocket(p);
                    DatagramSocket b = new DatagramSocket(p + 1);
                    t.rtpSocket = a;
                    t.rtcpSocket = b;
                    return p;
                } catch (IOException e) {
                    if (a != null) a.close();
                }
            }
            return -1;
        }

        private void startWriterIfNeeded() {
            if (writer != null || !(tracks[0].tcp || tracks[1].tcp)) return;
            writer = new Thread(() -> {
                try {
                    while (!closed) {
                        byte[] b = queue.take();
                        synchronized (writeLock) {
                            out.write(b);
                            out.flush();
                        }
                    }
                } catch (InterruptedException | IOException e) {
                    close();
                }
            }, "rtsp-writer");
            writer.setDaemon(true);
            writer.start();
        }

        private void reply(String cseq, int code, String text, String headers, String body) throws IOException {
            StringBuilder sb = new StringBuilder();
            sb.append("RTSP/1.0 ").append(code).append(' ').append(text).append("\r\n");
            sb.append("CSeq: ").append(cseq).append("\r\n");
            sb.append(headers);
            byte[] b = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
            if (b != null) sb.append("Content-Length: ").append(b.length).append("\r\n");
            sb.append("\r\n");
            synchronized (writeLock) {
                out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
                if (b != null) out.write(b);
                out.flush();
            }
        }
    }
}
