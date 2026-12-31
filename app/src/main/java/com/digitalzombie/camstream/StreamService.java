package com.digitalzombie.camstream;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.Image;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Set;

/** Foreground service that owns the camera, microphone, encoders and the HTTP / RTSP servers. */
public class StreamService extends Service implements StreamBackend, CameraController.Listener {
    private static final String TAG = "StreamService";
    private static final String CHANNEL = "stream";
    private static final int NOTIFICATION_ID = 1;
    private static final String ACTION_STOP = "com.digitalzombie.camstream.STOP";

    private static volatile StreamService instance;

    static boolean isRunning() {
        return instance != null;
    }

    static StreamService instance() {
        return instance;
    }

    static void start(Context c) {
        Intent i = new Intent(c, StreamService.class);
        try {
            c.startForegroundService(i);
        } catch (RuntimeException e) {
            // e.g. background start restrictions on newer Android; the watchdog alarm will retry
            Log.w(TAG, "cannot start service", e);
        }
    }

    static void stop(Context c) {
        AppPrefs.setEnabled(c, false);
        Watchdog.cancel(c);
        c.stopService(new Intent(c, StreamService.class));
    }

    private final Object lock = new Object();
    private HandlerThread workerThread;
    private Handler worker;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private final JpegHub jpegHub = new JpegHub();
    private final Auth auth = new Auth();
    private HttpServer http;
    private RtspServer rtsp;
    private CameraController camera;
    private FramePipeline pipeline;
    private H264Encoder h264;
    private AacEncoder aac;
    private AudioCapture audioCapture;
    private volatile AudioHub audioHub;

    private List<CameraCaps> cams;
    private String capabilitiesCache = "{}";
    private StreamSettings settings = new StreamSettings();
    private volatile String error = "";
    private volatile boolean started;
    private volatile boolean destroyed;
    private long startedAtMs;
    private byte[] webUi;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        workerThread = new HandlerThread("stream-service");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stop(this);
            return START_NOT_STICKY;
        }
        AppPrefs.setEnabled(this, true);
        Watchdog.schedule(this, Watchdog.INTERVAL_MS);
        try {
            enterForeground();
        } catch (RuntimeException e) {
            // e.g. permission missing or background start not allowed: give up quietly, the watchdog tries again
            Log.e(TAG, "cannot enter foreground", e);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!started) {
            started = true;
            worker.post(this::startStreaming);
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // swiping the app away must not stop streaming; make sure we come back if the process is killed
        if (AppPrefs.enabled(this)) Watchdog.schedule(this, 5000);
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        instance = null;
        worker.removeCallbacksAndMessages(null);
        stopStreaming();
        releaseLocks();
        workerThread.quitSafely();
        super.onDestroy();
    }

    private void enterForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Streaming", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int type = 0;
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }
            startForeground(NOTIFICATION_ID, n, type);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, StreamService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        StringBuilder text = new StringBuilder();
        List<String> ips = NetUtil.ipv4Addresses();
        if (ips.isEmpty()) text.append("No network");
        else text.append("http://").append(ips.get(0)).append(':').append(AppPrefs.httpPort(this));
        if (!error.isEmpty()) text.append(" - ").append(error);

        Notification.Builder b = new Notification.Builder(this, CHANNEL);
        b.setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("CamStream is streaming")
                .setContentText(text)
                .setContentIntent(openPi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stopPi).build());
        return b.build();
    }

    private void acquireLocks() {
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "camstream:stream");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        if (wifiLock == null) {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null) {
                int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "camstream:wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        }
    }

    private void releaseLocks() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        wakeLock = null;
        wifiLock = null;
    }

    // ------------------------------------------------------------------ start / stop (worker thread)

    private void startStreaming() {
        if (destroyed) return;
        acquireLocks();
        try {
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                throw new IllegalStateException("Camera permission missing - open the app once");
            }
            cams = CameraCaps.readAll(this);
            if (cams.isEmpty()) throw new IllegalStateException("No usable camera found");
            synchronized (lock) {
                settings = AppPrefs.loadSettings(this);
                settings.sanitize(cams);
                AppPrefs.saveSettings(this, settings);
            }
            JSONObject caps = new JSONObject();
            JSONArray arr = new JSONArray();
            for (CameraCaps c : cams) arr.put(c.toJson());
            caps.put("cameras", arr);
            caps.put("fonts", new JSONArray(StreamSettings.OVERLAY_FONTS));
            caps.put("positions", new JSONArray(StreamSettings.OVERLAY_POSITIONS));
            capabilitiesCache = caps.toString();

            auth.set(AppPrefs.user(this), AppPrefs.password(this));
            if (http == null) {
                http = new HttpServer(AppPrefs.httpPort(this), auth, this);
                http.start();
            }
            if (rtsp == null) {
                rtsp = new RtspServer(AppPrefs.rtspPort(this), auth, media);
                rtsp.start();
            }
            camera = new CameraController(this, this);
            startCapture();
            error = "";
            startedAtMs = System.currentTimeMillis();
            worker.postDelayed(tick, 5000);
        } catch (Exception e) {
            Log.e(TAG, "start failed", e);
            error = String.valueOf(e.getMessage());
            // retry: the camera may be busy, the network not up yet, or the permission not granted yet
            if (!destroyed) worker.postDelayed(this::retryStart, 5000);
        }
        updateNotification();
    }

    private void retryStart() {
        if (destroyed) return;
        stopStreaming();
        startStreaming();
    }

    /** (Re)creates encoders, audio capture, pipeline and opens the camera with the current settings. */
    private void startCapture() throws Exception {
        stopCapture();
        StreamSettings s;
        synchronized (lock) {
            s = settings.copy();
        }
        boolean swap = s.rotation == 90 || s.rotation == 270;
        int ow = swap ? s.height : s.width;
        int oh = swap ? s.width : s.height;

        if (s.audio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try {
                audioHub = new AudioHub(AudioCapture.SAMPLE_RATE, AudioCapture.CHANNELS);
                aac = new AacEncoder(AudioCapture.SAMPLE_RATE, AudioCapture.CHANNELS, 128000,
                        (d, o, l, pts) -> {
                            RtspServer r = rtsp;
                            if (r != null) r.sendAudio(d, o, l, pts);
                        });
                aac.start();
                audioCapture = new AudioCapture(this::onPcm);
                audioCapture.start();
            } catch (Exception e) {
                Log.w(TAG, "audio unavailable", e);
                error = "Audio: " + e.getMessage();
                stopAudio();
            }
        }

        try {
            h264 = new H264Encoder(ow, oh, s.fps, s.bitrateKbps, (d, o, l, pts) -> {
                RtspServer r = rtsp;
                if (r != null) r.sendVideo(d, o, l, pts);
            });
            h264.start();
        } catch (Exception e) {
            Log.w(TAG, "H.264 encoder unavailable - RTSP disabled", e);
            error = "H.264: " + e.getMessage();
            if (h264 != null) h264.stop();
            h264 = null;
        }

        jpegHub.reset();
        pipeline = new FramePipeline(jpegHub, h264, rtsp, s);
        CameraCaps cam = camById(s.cameraId);
        camera.open(cam, s);
    }

    private void stopAudio() {
        if (audioCapture != null) audioCapture.stop();
        audioCapture = null;
        if (aac != null) aac.stop();
        aac = null;
        audioHub = null;
    }

    private void stopCapture() {
        if (camera != null) camera.close();
        if (pipeline != null) pipeline.stop();
        pipeline = null;
        if (h264 != null) h264.stop();
        h264 = null;
        stopAudio();
        if (rtsp != null) rtsp.closeAllClients(); // stream parameters change, clients must reconnect
    }

    private void stopStreaming() {
        worker.removeCallbacks(tick);
        stopCapture();
        if (camera != null) camera.release();
        camera = null;
        if (rtsp != null) rtsp.stop();
        rtsp = null;
        if (http != null) http.stop();
        http = null;
    }

    private CameraCaps camById(String id) {
        for (CameraCaps c : cams) if (c.id.equals(id)) return c;
        return cams.get(0);
    }

    private void onPcm(byte[] pcm, int len, long ptsUs) {
        AudioHub hub = audioHub;
        if (hub != null) hub.publish(pcm, len);
        AacEncoder enc = aac;
        RtspServer r = rtsp;
        if (enc != null && r != null && r.wantsAudio()) enc.encode(pcm, len, ptsUs);
    }

    private long lastNotifyMs;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            try {
                long now = System.currentTimeMillis();
                if (now - lastNotifyMs > 30000) updateNotification();
                AudioCapture ac = audioCapture;
                if (ac != null && !ac.isRunning()) {
                    Log.w(TAG, "audio capture stopped, restarting capture", null);
                    startCapture();
                }
            } catch (Exception e) {
                Log.w(TAG, "tick failed", e);
            }
            worker.postDelayed(this, 5000);
        }
    };

    private void updateNotification() {
        lastNotifyMs = System.currentTimeMillis();
        try {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIFICATION_ID, buildNotification());
        } catch (RuntimeException ignored) {
        }
    }

    // ------------------------------------------------------------------ CameraController.Listener

    @Override
    public void onImage(Image image) {
        FramePipeline p = pipeline;
        if (p != null) p.onImage(image);
    }

    // ------------------------------------------------------------------ RTSP media info

    private final RtspServer.Media media = new RtspServer.Media() {
        @Override
        public byte[] sps() {
            H264Encoder e = h264;
            return e == null ? null : e.sps();
        }

        @Override
        public byte[] pps() {
            H264Encoder e = h264;
            return e == null ? null : e.pps();
        }

        @Override
        public boolean hasAudio() {
            return aac != null;
        }

        @Override
        public int audioSampleRate() {
            return AudioCapture.SAMPLE_RATE;
        }

        @Override
        public int audioChannels() {
            return AudioCapture.CHANNELS;
        }

        @Override
        public void awaitVideoConfig(long timeoutMs) {
            H264Encoder e = h264;
            if (e != null) e.awaitConfig(timeoutMs);
        }

        @Override
        public void requestKeyFrame() {
            H264Encoder e = h264;
            if (e != null) e.requestKeyFrame();
        }
    };

    // ------------------------------------------------------------------ StreamBackend

    @Override
    public String capabilitiesJson() {
        try {
            JSONObject o = new JSONObject(capabilitiesCache);
            o.put("settings", currentSettings().toJson());
            o.put("audioAvailable", audioHub != null);
            o.put("rtspAvailable", h264 != null);
            o.put("httpPort", AppPrefs.httpPort(this));
            o.put("rtspPort", AppPrefs.rtspPort(this));
            return o.toString();
        } catch (JSONException e) {
            return capabilitiesCache;
        }
    }

    @Override
    public String settingsJson() {
        return currentSettings().toJson().toString();
    }

    StreamSettings currentSettings() {
        synchronized (lock) {
            return settings.copy();
        }
    }

    @Override
    public String statusJson() {
        try {
            JSONObject o = new JSONObject();
            FramePipeline p = pipeline;
            CameraController c = camera;
            RtspServer r = rtsp;
            AudioHub a = audioHub;
            o.put("streaming", c != null && c.isStreaming());
            o.put("fps", p == null ? 0 : Math.round(p.measuredFps() * 10) / 10.0);
            o.put("width", p == null ? 0 : p.outWidth());
            o.put("height", p == null ? 0 : p.outHeight());
            o.put("mjpegClients", jpegHub.clientCount());
            o.put("rtspClients", r == null ? 0 : r.playingClients());
            o.put("audioClients", a == null ? 0 : a.subscriberCount());
            o.put("droppedJpeg", p == null ? 0 : p.droppedJpeg());
            o.put("droppedVideo", p == null ? 0 : p.droppedVideo());
            o.put("uptimeSec", startedAtMs == 0 ? 0 : (System.currentTimeMillis() - startedAtMs) / 1000);
            String err = error;
            if (err.isEmpty() && c != null) err = c.lastError();
            o.put("error", err);
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    /** Merge, validate and apply settings. Capture is restarted only if the change needs it. */
    @Override
    public String applySettings(String patchJson) throws Exception {
        final StreamSettings updated;
        final Set<String> changed;
        if (cams == null) throw new IllegalStateException("Service is still starting");
        synchronized (lock) {
            JSONObject before = settings.toJson();
            StreamSettings candidate = settings.copy();
            candidate.merge(new JSONObject(patchJson));
            candidate.sanitize(cams);
            changed = StreamSettings.diff(before, candidate.toJson());
            settings = candidate;
            updated = candidate.copy();
        }
        AppPrefs.saveSettings(this, updated);

        boolean restart = false;
        for (String k : changed) if (StreamSettings.RESTART_KEYS.contains(k)) restart = true;
        final boolean bitrateChanged = changed.contains("bitrateKbps");
        final boolean restartCapture = restart;
        worker.post(() -> {
            try {
                if (restartCapture) {
                    startCapture();
                } else {
                    FramePipeline p = pipeline;
                    if (p != null) p.updateSettings(updated);
                    if (camera != null) camera.update(updated);
                    if (bitrateChanged && h264 != null) h264.setBitrate(updated.bitrateKbps);
                }
            } catch (Exception e) {
                Log.e(TAG, "applying settings failed", e);
                error = String.valueOf(e.getMessage());
            }
        });
        return updated.toJson().toString();
    }

    @Override
    public byte[] webUi() {
        if (webUi == null) {
            try (InputStream in = getAssets().open("index.html")) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                webUi = bo.toByteArray();
            } catch (Exception e) {
                webUi = "web UI missing".getBytes();
            }
        }
        return webUi;
    }

    @Override
    public JpegHub jpeg() {
        return jpegHub;
    }

    @Override
    public AudioHub audio() {
        return audioHub;
    }
}
