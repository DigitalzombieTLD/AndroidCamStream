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

import java.io.File;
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
        AppPrefs.setTimelapseActive(c, false);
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
    private HttpServer https;
    private RtspServer rtsp;
    private final TimelapseRecorder timelapse = new TimelapseRecorder(this::store);
    private final Object storeLock = new Object();
    private final Object motionLock = new Object(); // guards read-modify-write of motion settings only
    private TimelapseStore tlStore;
    private File tlStoreRoot;
    private MotionLog motionLogInstance;
    private final Object logLock = new Object();
    private volatile MotionEngine primaryMotion;
    private volatile SecondaryCapture secondary;
    private volatile String secondaryState = "off";
    private long secondaryStartedMs;
    private int mainFailsAtProbe;
    private long lastCertCheckMs;
    private long lastRenewAttemptMs;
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
        CertManager.setListener(() -> worker.post(this::reloadWebServersInternal));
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
        CertManager.setListener(null);
        timelapse.stop(); // finalises the MP4 of a running session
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
                .setContentTitle(settings.streaming ? settings.title + " is streaming"
                        : settings.title + " (streaming off)")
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

    /**
     * Brings the service up. The web interface (HTTP/HTTPS) and the RTSP listener come first and do not depend on the
     * camera in any way: no camera permission, a busy camera or switched-off streaming never takes them down.
     */
    private void startStreaming() {
        if (destroyed) return;
        acquireLocks();
        try {
            loadCameras();
            auth.set(AppPrefs.user(this), AppPrefs.password(this));
            motionStore().deletePartFiles(); // unfinished clips from before a crash are not playable
            startWebServers();
            if (rtsp == null) {
                rtsp = new RtspServer(AppPrefs.rtspPort(this), auth, media);
                rtsp.start();
            }
            if (camera == null) camera = new CameraController(this, this);
            startedAtMs = System.currentTimeMillis();
            error = "";
        } catch (Exception e) {
            Log.e(TAG, "web server start failed", e);
            error = String.valueOf(e.getMessage());
            if (!destroyed) worker.postDelayed(this::retryStart, 5000); // e.g. the port is still in use
            updateNotification();
            return;
        }
        syncTimelapse(); // a timelapse that was running before a restart continues
        reconcileCapture(true); // opens the camera only if streaming, a timelapse or motion detection needs it
        worker.postDelayed(tick, 5000);
        updateNotification();
    }

    private void retryStart() {
        if (destroyed) return;
        stopStreaming();
        startStreaming();
    }

    /** Reads the camera list and the settings (needs no permission); also fills the capabilities for the web UI. */
    private void loadCameras() throws Exception {
        cams = CameraCaps.readAll(this);
        synchronized (lock) {
            settings = AppPrefs.loadSettings(this);
            settings.sanitize(cams);
            if (!cams.isEmpty()) AppPrefs.saveSettings(this, settings);
        }
        JSONObject caps = new JSONObject();
        JSONArray arr = new JSONArray();
        for (CameraCaps c : cams) arr.put(c.toJson());
        caps.put("cameras", arr);
        caps.put("fonts", new JSONArray(StreamSettings.OVERLAY_FONTS));
        caps.put("positions", new JSONArray(StreamSettings.OVERLAY_POSITIONS));
        capabilitiesCache = caps.toString();
    }

    // ------------------------------------------------------------------ what keeps the camera on

    /** A second camera is configured AND could actually run (so it never keeps the main camera on for nothing). */
    private boolean secondaryWanted(StreamSettings s) {
        String want = AppPrefs.motionSecondary(this);
        if (want.isEmpty() || want.equals(s.cameraId) || !AppPrefs.motionConfig(this, want).enabled) return false;
        boolean exists = false;
        if (cams != null) for (CameraCaps c : cams) if (c.id.equals(want)) exists = true;
        if (!exists) return false;
        if (!AppPrefs.concurrentUnsupported(this, s.cameraId + "+" + want).isEmpty()) return false;
        return !Boolean.FALSE.equals(CameraCaps.supportsConcurrent(this, s.cameraId, want));
    }

    private boolean clipsWanted(StreamSettings s) {
        MotionConfig pm = AppPrefs.motionConfig(this, s.cameraId);
        boolean secondaryClips = secondaryWanted(s) && AppPrefs.motionConfig(this, AppPrefs.motionSecondary(this)).clipEnabled;
        return (pm.enabled && pm.clipEnabled) || secondaryClips;
    }

    /** The camera stays on for the stream, a running timelapse, or motion detection - otherwise it is released. */
    private boolean cameraNeeded(StreamSettings s) {
        return CapturePlan.cameraNeeded(s.streaming, AppPrefs.timelapseActive(this),
                AppPrefs.motionConfig(this, s.cameraId).enabled, secondaryWanted(s));
    }

    private String captureSignature(StreamSettings s) {
        boolean clips = clipsWanted(s);
        return s.cameraId + "|" + s.width + "x" + s.height + "@" + s.fps + "|r" + s.rotation + "|a" + s.audio
                + "|s" + s.streaming + "|enc" + CapturePlan.encoderNeeded(s.streaming, clips)
                + "|mic" + CapturePlan.microphoneNeeded(s.audio, s.streaming, clips);
    }

    private String captureSig = "";
    private boolean captureOk = true;

    /**
     * Makes the running capture match what is needed right now. Cheap when nothing changed, so it is also called on
     * every tick (that is what retries a camera that was busy or whose permission was just granted).
     */
    private long lastCameraListMs;

    private void reconcileCapture(boolean force) {
        if (destroyed || camera == null) return;
        long nowMs = System.currentTimeMillis();
        if ((cams == null || cams.isEmpty()) && nowMs - lastCameraListMs > 5000) {
            lastCameraListMs = nowMs; // the camera service may not have been ready yet (boot): look again
            try {
                loadCameras();
            } catch (Exception e) {
                Log.w(TAG, "camera list unavailable", e);
            }
        }
        StreamSettings s = currentSettings();
        boolean need = cameraNeeded(s) && cams != null && !cams.isEmpty();
        String sig = need ? captureSignature(s) : "";
        if (!force && sig.equals(captureSig) && (captureOk || !need)) return;
        try {
            if (!need) {
                stopCapture(); // nothing needs the camera: release it (and the microphone and encoders) to save battery
                captureSig = "";
                captureOk = true;
                error = cams != null && cams.isEmpty() ? "No usable camera found" : "";
                updateNotification();
                return;
            }
            error = ""; // set again below if this attempt has a problem (permission, audio, encoder, ...)
            startCapture();
            captureSig = sig;
            captureOk = true;
        } catch (Exception e) {
            Log.w(TAG, "capture start failed", e);
            captureSig = "";
            captureOk = false;
            error = String.valueOf(e.getMessage());
        }
        updateNotification();
    }

    /** (Re)creates encoders, audio capture, pipeline and opens the camera with the current settings. */
    private void startCapture() throws Exception {
        stopCapture();
        StreamSettings s;
        synchronized (lock) {
            s = settings.copy();
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            throw new IllegalStateException("Camera permission missing - open the app once");
        }
        if (cams == null || cams.isEmpty()) throw new IllegalStateException("No usable camera found");
        boolean swap = s.rotation == 90 || s.rotation == 270;
        int ow = swap ? s.height : s.width;
        int oh = swap ? s.width : s.height;
        boolean stream = s.streaming;
        boolean clips = clipsWanted(s);

        // microphone and encoders only run for the stream or for motion clips
        if (CapturePlan.microphoneNeeded(s.audio, stream, clips)
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try {
                audioHub = stream ? new AudioHub(AudioCapture.SAMPLE_RATE, AudioCapture.CHANNELS) : null;
                aac = new AacEncoder(AudioCapture.SAMPLE_RATE, AudioCapture.CHANNELS, 128000,
                        (d, o, l, pts) -> {
                            RtspServer r = rtsp;
                            if (r != null) r.sendAudio(d, o, l, pts);
                            MotionEngine m = primaryMotion;
                            if (m != null) m.onAudio(d, o, l, pts);
                            SecondaryCapture sc = secondary;
                            if (sc != null) sc.engine().onAudio(d, o, l, pts);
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

        if (CapturePlan.encoderNeeded(stream, clips)) try {
            h264 = new H264Encoder(ow, oh, s.fps, s.bitrateKbps, (d, o, l, pts, key) -> {
                RtspServer r = rtsp;
                if (r != null) r.sendVideo(d, o, l, pts);
                MotionEngine m = primaryMotion;
                if (m != null) m.onVideo(d, o, l, pts, key);
            });
            h264.start();
        } catch (Exception e) {
            Log.w(TAG, "H.264 encoder unavailable - RTSP and clips disabled", e);
            error = "H.264: " + e.getMessage();
            if (h264 != null) h264.stop();
            h264 = null;
        }

        jpegHub.reset();
        CameraCaps cam = camById(s.cameraId);
        final int outW = ow;
        final int outH = oh;
        MotionEngine motion = new MotionEngine(this, cam.id, cam.facingName() + "_" + cam.id, motionLog(), motionStore(),
                new MotionClipRecorder.Source() {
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
                    public int width() {
                        return outW;
                    }

                    @Override
                    public int height() {
                        return outH;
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
                }, this::store, () -> AppPrefs.timelapseConfig(this), () -> currentSettings().title);
        motion.setConfig(AppPrefs.motionConfig(this, cam.id));
        primaryMotion = motion;
        pipeline = new FramePipeline(jpegHub, h264, rtsp, timelapse, motion, s);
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
        stopSecondary(); // re-checked by the tick once the main camera streams again
        MotionEngine pm = primaryMotion;
        primaryMotion = null;
        if (pm != null) pm.shutdown();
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
        stopWebServers();
    }

    // ------------------------------------------------------------------ HTTP / HTTPS

    /**
     * Starts HTTPS (if enabled and a usable certificate exists) and plain HTTP. With "HTTPS only" the plain
     * server is left off - but only while HTTPS is really up, so a missing/expired certificate cannot lock
     * you out of the web interface.
     */
    private void startWebServers() throws Exception {
        if (https == null && AppPrefs.httpsEnabled(this) && CertManager.hasUsableCertificate(this)) {
            try {
                javax.net.ssl.SSLContext ctx = CertManager.sslContext(this);
                HttpServer s = new HttpServer(AppPrefs.httpsPort(this), auth, this, ctx.getServerSocketFactory());
                s.start();
                https = s;
            } catch (Exception e) {
                Log.e(TAG, "HTTPS server could not start", e);
                error = "HTTPS: " + e.getMessage();
            }
        }
        boolean plain = !(AppPrefs.httpsOnly(this) && https != null);
        if (plain && http == null) {
            HttpServer s = new HttpServer(AppPrefs.httpPort(this), auth, this);
            s.start();
            http = s;
        } else if (!plain && http != null) {
            http.stop();
            http = null;
        }
    }

    private void stopWebServers() {
        if (http != null) http.stop();
        http = null;
        if (https != null) https.stop();
        https = null;
    }

    private void reloadWebServersInternal() {
        if (destroyed || !started) return;
        try {
            stopWebServers();
            auth.set(AppPrefs.user(this), AppPrefs.password(this));
            startWebServers();
        } catch (Exception e) {
            Log.e(TAG, "reloading web servers failed", e);
            error = String.valueOf(e.getMessage());
        }
        updateNotification();
    }

    /** Applies changed HTTPS options (called from the app). */
    void reloadWebServers() {
        worker.post(this::reloadWebServersInternal);
    }

    /** Every 10 minutes: drop HTTPS if its certificate became unusable; every 6 hours: renew if due. */
    private void certMaintenance(long now) {
        if (!AppPrefs.httpsEnabled(this)) return;
        if (https != null && !CertManager.hasUsableCertificate(this)) {
            reloadWebServersInternal(); // certificate expired: HTTPS stops and plain HTTP comes back
        }
        if (AppPrefs.certAutoRenew(this) && now - lastRenewAttemptMs > 6 * 3600 * 1000L && !CertManager.isBusy()
                && CertManager.needsRenewal(this) && !AppPrefs.certDomain(this).isEmpty()
                && !AppPrefs.kasUser(this).isEmpty() && AppPrefs.hasKasPassword(this)) {
            lastRenewAttemptMs = now;
            CertManager.requestAsync(this, null);
        }
    }

    // ------------------------------------------------------------------ HTTPS settings (web UI)

    @Override
    public String httpsJson() {
        try {
            JSONObject o = new JSONObject()
                    .put("enabled", AppPrefs.httpsEnabled(this))
                    .put("httpsOnly", AppPrefs.httpsOnly(this))
                    .put("port", AppPrefs.httpsPort(this))
                    .put("domain", AppPrefs.certDomain(this))
                    .put("kasUser", AppPrefs.kasUser(this))
                    .put("kasPasswordSet", AppPrefs.hasKasPassword(this))
                    .put("email", AppPrefs.acmeEmail(this))
                    .put("staging", AppPrefs.acmeStaging(this))
                    .put("autoRenew", AppPrefs.certAutoRenew(this))
                    .put("forgetPassword", AppPrefs.kasForgetPassword(this))
                    .put("renewalNeedsPassword", AppPrefs.httpsEnabled(this) && !AppPrefs.hasKasPassword(this)
                            && !AppPrefs.certDomain(this).isEmpty() && CertManager.needsRenewal(this))
                    .put("dnsWait", AppPrefs.dnsWaitSeconds(this))
                    .put("active", https != null)
                    .put("busy", CertManager.isBusy())
                    .put("lastResult", AppPrefs.certLastResult(this))
                    .put("webPasswordSet", auth.enabled())
                    .put("log", new JSONArray(CertManager.logLines()));
            CertManager.Info i = CertManager.info(this);
            if (i != null) {
                o.put("cert", new JSONObject()
                        .put("names", new JSONArray(i.names))
                        .put("issuer", i.issuer)
                        .put("notBefore", i.notBefore.getTime())
                        .put("notAfter", i.notAfter.getTime())
                        .put("usable", CertManager.hasUsableCertificate(this)));
            }
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    @Override
    public String httpsAction(String json) throws Exception {
        JSONObject req = new JSONObject(json);
        String action = req.optString("action");
        switch (action) {
            case "config": {
                boolean enabled = req.optBoolean("enabled", AppPrefs.httpsEnabled(this));
                boolean only = req.optBoolean("httpsOnly", AppPrefs.httpsOnly(this));
                int port = req.optInt("port", AppPrefs.httpsPort(this));
                String domain = req.optString("domain", AppPrefs.certDomain(this)).trim().toLowerCase(java.util.Locale.ROOT);
                int wait = Math.max(20, Math.min(600, req.optInt("dnsWait", AppPrefs.dnsWaitSeconds(this))));
                if (port < 1024 || port > 65535 || port == AppPrefs.httpPort(this) || port == AppPrefs.rtspPort(this)) {
                    throw new IllegalArgumentException("HTTPS port must be 1024-65535 and differ from the HTTP and RTSP ports");
                }
                if (!domain.isEmpty() && !domain.matches("[a-z0-9]([a-z0-9.-]*[a-z0-9])?")) {
                    throw new IllegalArgumentException("Invalid domain name");
                }
                String password = req.optString("kasPassword", "");
                if (!password.isEmpty()) AppPrefs.setKasPassword(this, password); // encrypted; "" would keep the old one
                AppPrefs.saveHttps(this, enabled, only, port, domain,
                        req.optString("kasUser", AppPrefs.kasUser(this)).trim(),
                        req.optString("email", AppPrefs.acmeEmail(this)).trim(),
                        req.optBoolean("staging", AppPrefs.acmeStaging(this)),
                        req.optBoolean("autoRenew", AppPrefs.certAutoRenew(this)), wait,
                        req.optBoolean("forgetPassword", AppPrefs.kasForgetPassword(this)));
                reloadWebServers();
                break;
            }
            case "request":
                if (CertManager.isBusy()) throw new IllegalStateException("A certificate request is already running");
                CertManager.requestAsync(this, null);
                break;
            case "forgetpassword":
                AppPrefs.setKasPassword(this, "");
                break;
            default:
                throw new IllegalArgumentException("Unknown action '" + action + "'");
        }
        return httpsJson();
    }

    // ------------------------------------------------------------------ motion detection

    private File motionDir() {
        return MotionStore.defaultDir(this);
    }

    @Override
    public MotionStore motionStore() {
        return new MotionStore(motionDir());
    }

    private MotionLog motionLog() {
        synchronized (logLock) { // not the service monitor: that one is held by slow operations
            if (motionLogInstance == null) {
                motionLogInstance = new MotionLog(new File(motionDir(), "motion.log"), 256 * 1024);
            }
            return motionLogInstance;
        }
    }

    @Override
    public String motionLogText() {
        return motionLog().read(60000);
    }

    private MotionEngine engineFor(String cameraId) {
        MotionEngine p = primaryMotion;
        if (p != null && p.cameraId.equals(cameraId)) return p;
        SecondaryCapture sc = secondary;
        if (sc != null && sc.engine().cameraId.equals(cameraId)) return sc.engine();
        return null;
    }

    private void stopSecondary() {
        SecondaryCapture sc = secondary;
        secondary = null;
        if (sc != null) sc.stop();
    }

    private void markUnsupported(String mainId, String otherId, String reason) {
        String why = reason == null || reason.isEmpty()
                ? "the second camera could not be used while the first one is running" : reason;
        AppPrefs.setConcurrentUnsupported(this, mainId + "+" + otherId, why);
        secondaryState = "not supported: " + why;
        motionLog().add("[system] Second camera disabled: " + why);
        reconcileCapture(false); // the main camera may no longer be needed
    }

    /** Starts, probes or stops the second (motion-only) camera. Runs on the worker thread. */
    private void updateSecondary() {
        try {
            if (cams == null) return;
            String want = AppPrefs.motionSecondary(this);
            StreamSettings s = currentSettings();
            CameraCaps wantCam = null;
            for (CameraCaps c : cams) if (c.id.equals(want)) wantCam = c;
            MotionConfig mc = want.isEmpty() ? new MotionConfig() : AppPrefs.motionConfig(this, want);
            boolean should = wantCam != null && !want.equals(s.cameraId) && mc.enabled;
            if (!should) {
                if (secondary != null) stopSecondary();
                secondaryState = want.isEmpty() ? "off" : wantCam == null ? "camera not found"
                        : want.equals(s.cameraId) ? "off (this is the streamed camera)"
                        : "off (motion detection is disabled for this camera)";
                return;
            }
            SecondaryCapture sc = secondary;
            if (sc != null) {
                if (!sc.engine().cameraId.equals(want)) {
                    stopSecondary();
                } else {
                    sc.engine().setConfig(mc);
                    long age = System.currentTimeMillis() - secondaryStartedMs;
                    // Checked on every tick, not just at the start: on phones that cannot run two cameras the two
                    // sessions evict each other, which shows up as the main camera having to reopen.
                    boolean mainDisturbed = camera != null && camera.failCount() > mainFailsAtProbe;
                    if (mainDisturbed || sc.failCount() >= 3) {
                        String why = mainDisturbed
                                ? "the main camera was interrupted when the second camera was opened"
                                : "the second camera keeps failing: " + sc.lastError();
                        stopSecondary();
                        markUnsupported(s.cameraId, want, why);
                        return;
                    }
                    if (secondaryState.equals("starting")) {
                        boolean healthy = sc.isStreaming() && camera != null && camera.isStreaming();
                        if (healthy && age > 20000) { // only trust it after it has run stably for a while
                            secondaryState = "running";
                            motionLog().add("[system] Second camera running: " + sc.engine().label);
                        } else if (!healthy && age > 40000) {
                            String err = sc.lastError();
                            stopSecondary();
                            markUnsupported(s.cameraId, want, err.isEmpty()
                                    ? "the second camera did not start within 40 s" : err);
                        }
                    }
                    return;
                }
            }
            String pair = s.cameraId + "+" + want;
            String known = AppPrefs.concurrentUnsupported(this, pair);
            if (!known.isEmpty()) {
                secondaryState = "not supported: " + known;
                return;
            }
            if (Boolean.FALSE.equals(CameraCaps.supportsConcurrent(this, s.cameraId, want))) {
                markUnsupported(s.cameraId, want, "Android reports that this phone cannot use these two cameras at the same time");
                return;
            }
            if (camera == null || !camera.isStreaming()) {
                secondaryState = "waiting for the main camera";
                return;
            }
            SecondaryCapture created = new SecondaryCapture(this, wantCam, motionLog(), motionStore(), this::store,
                    () -> AppPrefs.timelapseConfig(this), () -> currentSettings().title, () -> aac != null);
            created.engine().setConfig(mc);
            mainFailsAtProbe = camera.failCount();
            created.start();
            secondary = created;
            secondaryState = "starting";
            secondaryStartedMs = System.currentTimeMillis();
        } catch (RuntimeException e) {
            Log.w(TAG, "second camera handling failed", e);
            secondaryState = "error: " + e.getMessage();
        }
    }

    @Override
    public String motionJson() {
        try {
            StreamSettings s = currentSettings();
            JSONObject o = new JSONObject();
            JSONArray arr = new JSONArray();
            String want = AppPrefs.motionSecondary(this);
            if (cams != null) {
                for (CameraCaps c : cams) {
                    JSONObject cj = new JSONObject()
                            .put("id", c.id)
                            .put("facing", c.facingName())
                            .put("role", c.id.equals(s.cameraId) ? "stream" : c.id.equals(want) ? "secondary" : "idle")
                            .put("config", AppPrefs.motionConfig(this, c.id).toJson());
                    MotionEngine e = engineFor(c.id);
                    if (e != null) cj.put("status", e.statusJson());
                    arr.put(cj);
                }
            }
            o.put("cameras", arr).put("secondary", want).put("secondaryState", secondaryState);
            Boolean conc = want.isEmpty() ? null : CameraCaps.supportsConcurrent(this, s.cameraId, want);
            o.put("concurrentSupported", conc == null ? JSONObject.NULL : conc);
            o.put("androidKnowsConcurrency", android.os.Build.VERSION.SDK_INT >= 30);

            MotionStore st = motionStore();
            JSONArray clips = st.list();
            long used = 0;
            for (int i = 0; i < clips.length(); i++) used += clips.getJSONObject(i).getLong("bytes");
            o.put("clips", clips).put("usedBytes", used).put("freeBytes", st.freeBytes())
                    .put("totalBytes", st.dir().getTotalSpace()).put("path", st.dir().getAbsolutePath());
            o.put("smsPermission", checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED);
            o.put("telephony", getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEPHONY));
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    @Override
    public String motionAction(String json) throws Exception {
        JSONObject req = new JSONObject(json);
        String action = req.optString("action");
        String result = "";
        switch (action) {
            case "config": {
                String id = requireCamera(req.getString("camera"));
                MotionConfig cfg;
                synchronized (motionLock) {
                    cfg = AppPrefs.motionConfig(this, id);
                    cfg.merge(req);
                    AppPrefs.saveMotionConfig(this, id, cfg);
                }
                MotionEngine e = engineFor(id);
                if (e != null) e.setConfig(cfg);
                worker.post(() -> {
                    reconcileCapture(false);
                    updateSecondary();
                });
                break;
            }
            case "secondary": {
                String id = req.getString("camera");
                if (!id.isEmpty()) requireCamera(id);
                AppPrefs.setMotionSecondary(this, id);
                for (CameraCaps c : cams) AppPrefs.setConcurrentUnsupported(this, currentSettings().cameraId + "+" + c.id, "");
                worker.post(() -> {
                    reconcileCapture(false);
                    updateSecondary();
                });
                break;
            }
            case "retrysecondary":
                for (CameraCaps c : cams) {
                    for (CameraCaps d : cams) AppPrefs.setConcurrentUnsupported(this, c.id + "+" + d.id, "");
                }
                worker.post(this::updateSecondary);
                break;
            case "simulate": {
                MotionEngine e = engineFor(requireCamera(req.getString("camera")));
                if (e == null) throw new IllegalStateException("This camera is not running right now");
                e.simulate();
                break;
            }
            case "testsms":
            case "testurl": {
                String id = requireCamera(req.getString("camera"));
                MotionEngine e = engineFor(id);
                MotionEngine temp = null;
                if (e == null) { // idle camera: a throw-away engine is enough to send the test message
                    CameraCaps c = camById(id);
                    temp = new MotionEngine(this, id, c.facingName() + "_" + id, motionLog(), motionStore(),
                            new MotionClipRecorder.Source() {
                                public byte[] sps() { return null; }
                                public byte[] pps() { return null; }
                                public int width() { return 0; }
                                public int height() { return 0; }
                                public boolean hasAudio() { return false; }
                                public int audioSampleRate() { return AudioCapture.SAMPLE_RATE; }
                                public int audioChannels() { return AudioCapture.CHANNELS; }
                            }, this::store, () -> AppPrefs.timelapseConfig(this), () -> currentSettings().title);
                    temp.setConfig(AppPrefs.motionConfig(this, id));
                    e = temp;
                }
                result = action.equals("testsms") ? e.testSms() : e.testUrl();
                if (temp != null) temp.shutdown();
                break;
            }
            case "delete":
                if (!motionStore().delete(req.getString("name"))) throw new IllegalArgumentException("Could not delete the clip");
                break;
            case "clearlog":
                motionLog().clear();
                break;
            default:
                throw new IllegalArgumentException("Unknown action '" + action + "'");
        }
        return new JSONObject(motionJson()).put("result", result).toString();
    }

    private String requireCamera(String id) {
        if (cams != null) for (CameraCaps c : cams) if (c.id.equals(id)) return id;
        throw new IllegalArgumentException("Unknown camera '" + id + "'");
    }

    // ------------------------------------------------------------------ timelapse

    private TimelapseStore store() {
        File base = getExternalFilesDir("timelapse");
        if (base == null) base = new File(createDeviceProtectedStorageContext().getFilesDir(), "timelapse");
        base.mkdirs();
        synchronized (storeLock) { // one instance, so its listing cache actually works
            if (tlStore == null || !base.equals(tlStoreRoot)) {
                tlStore = new TimelapseStore(base);
                tlStoreRoot = base;
            }
            return tlStore;
        }
    }

    /** Makes the recorder match the persisted "timelapse active" flag. */
    private synchronized void syncTimelapse() {
        boolean want = AppPrefs.timelapseActive(this);
        if (want && !timelapse.isActive()) timelapse.start(AppPrefs.timelapseConfig(this));
        else if (!want && timelapse.isActive()) timelapse.stop();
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
        if (enc != null && r != null && (r.wantsAudio() || motionNeedsAudio())) enc.encode(pcm, len, ptsUs);
    }

    private boolean motionNeedsAudio() {
        MotionEngine m = primaryMotion;
        SecondaryCapture sc = secondary;
        return (m != null && m.needsAudio()) || (sc != null && sc.engine().needsAudio());
    }

    private long lastNotifyMs;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            try {
                long now = System.currentTimeMillis();
                if (now - lastNotifyMs > 30000) updateNotification();
                if (AppPrefs.timelapseActive(StreamService.this) && !timelapse.isActive()
                        && !timelapse.errorMessage().isEmpty()) {
                    AppPrefs.setTimelapseActive(StreamService.this, false); // stopped itself (e.g. storage full)
                }
                if (now - lastCertCheckMs > 10 * 60 * 1000L && now - startedAtMs > 60000) {
                    lastCertCheckMs = now;
                    certMaintenance(now);
                }
                AudioCapture ac = audioCapture;
                if (ac != null && !ac.isRunning()) {
                    Log.w(TAG, "audio capture stopped, restarting capture", null);
                    reconcileCapture(true);
                } else {
                    reconcileCapture(false); // also retries a camera that could not be opened
                }
                updateSecondary();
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
        public String title() {
            return currentSettings().title;
        }

        @Override
        public boolean streamingEnabled() {
            return StreamService.this.streamingEnabled();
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
            o.put("https", new JSONObject().put("active", https != null).put("port", AppPrefs.httpsPort(this))
                    .put("domain", AppPrefs.certDomain(this)));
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
            o.put("streamingEnabled", streamingEnabled());
            o.put("cameraActive", c != null && c.isStreaming());
            o.put("fps", p == null ? 0 : Math.round(p.measuredFps() * 10) / 10.0);
            o.put("width", p == null ? 0 : p.outWidth());
            o.put("height", p == null ? 0 : p.outHeight());
            o.put("mjpegClients", jpegHub.clientCount());
            o.put("rtspClients", r == null ? 0 : r.playingClients());
            o.put("audioClients", a == null ? 0 : a.subscriberCount());
            o.put("droppedJpeg", p == null ? 0 : p.droppedJpeg());
            o.put("droppedVideo", p == null ? 0 : p.droppedVideo());
            o.put("battery", batteryJson());
            o.put("uptimeSec", startedAtMs == 0 ? 0 : (System.currentTimeMillis() - startedAtMs) / 1000);
            String err = error;
            if (err.isEmpty() && c != null) err = c.lastError();
            o.put("error", err);
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    private JSONObject batteryJson() throws JSONException {
        Intent b = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        JSONObject o = new JSONObject();
        if (b == null) return o.put("percent", -1).put("charging", false);
        int level = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
        int scale = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
        int status = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
        boolean charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                || status == android.os.BatteryManager.BATTERY_STATUS_FULL
                || b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0;
        return o.put("percent", level < 0 || scale <= 0 ? -1 : level * 100 / scale).put("charging", charging);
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
                    reconcileCapture(true);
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
    public String setOverlayText(String stream, String timelapseText) throws Exception {
        if (stream != null) applySettings(new JSONObject().put("overlayText", stream).toString());
        if (timelapseText != null) {
            timelapseAction(new JSONObject().put("action", "config").put("overlayText", timelapseText).toString());
        }
        TimelapseConfig cfg = AppPrefs.timelapseConfig(this);
        return new JSONObject()
                .put("stream", currentSettings().overlayText)
                .put("timelapse", cfg.overlayText)
                .put("timelapseOverlayEnabled", cfg.overlay)
                .toString();
    }

    @Override
    public long timelapseActiveFrames(String session) {
        return timelapse.isActive() && session.equals(timelapse.activeSessionName()) ? timelapse.frameCount() : -1;
    }

    @Override
    public TimelapseStore timelapseStore() {
        return store();
    }

    @Override
    public String timelapseJson() {
        try {
            TimelapseStore st = store();
            JSONObject o = timelapse.statusJson();
            o.put("config", AppPrefs.timelapseConfig(this).toJson());
            JSONArray sessions = st.list(timelapse.activeSessionName(), timelapse.frameCount(), timelapse.imageBytes());
            long used = 0;
            for (int i = 0; i < sessions.length(); i++) {
                JSONObject s = sessions.getJSONObject(i);
                used += s.getLong("imageBytes") + s.getLong("videoBytes");
            }
            o.put("sessions", sessions);
            o.put("usedBytes", used);
            o.put("freeBytes", st.freeBytes());
            o.put("totalBytes", st.root().getTotalSpace());
            o.put("path", st.root().getAbsolutePath());
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    /** start | stop | config | delete | rename; see {@link StreamBackend#timelapseAction}. */
    @Override
    public synchronized String timelapseAction(String json) throws Exception {
        JSONObject req = new JSONObject(json);
        String action = req.optString("action");
        TimelapseStore st = store();
        switch (action) {
            case "config": {
                TimelapseConfig cfg = AppPrefs.timelapseConfig(this);
                cfg.merge(req);
                AppPrefs.saveTimelapseConfig(this, cfg);
                if (timelapse.isActive()) timelapse.updateConfig(cfg);
                break;
            }
            case "start": {
                TimelapseConfig cfg = AppPrefs.timelapseConfig(this);
                cfg.merge(req);
                AppPrefs.saveTimelapseConfig(this, cfg);
                AppPrefs.setTimelapseActive(this, true);
                syncTimelapse();
                worker.post(() -> reconcileCapture(false)); // the camera has to run for it
                break;
            }
            case "stop":
                AppPrefs.setTimelapseActive(this, false);
                syncTimelapse();
                worker.post(() -> reconcileCapture(false)); // may release the camera if nothing else needs it
                break;
            case "delete": {
                String name = req.getString("session");
                if (isActiveSession(name)) throw new IllegalStateException("Stop the running timelapse first");
                if (!st.delete(name)) throw new IllegalArgumentException("Could not delete '" + name + "'");
                break;
            }
            case "rename": {
                String name = req.getString("session");
                if (isActiveSession(name)) throw new IllegalStateException("Stop the running timelapse first");
                st.rename(name, req.getString("name"));
                break;
            }
            default:
                throw new IllegalArgumentException("Unknown action '" + action + "'");
        }
        return timelapseJson();
    }

    private boolean isActiveSession(String name) {
        return timelapse.isActive() && name.equals(timelapse.activeSessionName());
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
    public boolean streamingEnabled() {
        synchronized (lock) {
            return settings.streaming;
        }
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
