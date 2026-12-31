package com.digitalzombie.camstream;

import android.content.Context;
import android.media.Image;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Motion detection and reactions for ONE camera: SMS, URL call, clip recording and a short timelapse.
 * Frames come in on the camera thread; everything slow happens on the engine's own thread.
 */
final class MotionEngine implements MotionClipRecorder.Listener {
    private static final String TAG = "MotionEngine";
    private static final long ANALYZE_INTERVAL_NS = 200_000_000L; // 5 analyses per second
    private static final long MIN_FREE_BYTES = 300L * 1024 * 1024;

    private final Context context;
    final String cameraId;
    final String label;
    private final MotionLog log;
    private final MotionStore store;
    private final Supplier<String> titleSupplier;
    private final Supplier<TimelapseConfig> timelapseDefaults;
    private final MotionClipRecorder clip;
    private final TimelapseRecorder timelapse;
    private final MotionClipRecorder.Source source;
    private final MotionDetector detector = new MotionDetector();
    private final ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "motion-engine");
        t.setDaemon(true);
        return t;
    });
    // network and SMS work happens here, never on the engine thread (a slow URL must not delay clips)
    private final java.util.concurrent.ExecutorService io = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "motion-io");
        t.setDaemon(true);
        return t;
    });

    // Process-wide, so limits and pauses survive engine rebuilds (capture restarts) and are shared by both cameras
    // for the same number / URL.
    private static final Map<String, RateLimiter> LIMITERS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, Long> LAST_EVENT = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, Long> LAST_TEST = new java.util.concurrent.ConcurrentHashMap<>();

    private volatile MotionConfig cfg = new MotionConfig();
    private long nextAnalyzeNs;
    private int warmup = 10; // ignore the first analyses: the camera is still adjusting exposure
    private int consecutive;
    private ScheduledFuture<?> timelapseStop;

    private volatile long lastMotionMs;
    private volatile int events;
    private volatile String lastSms = "";
    private volatile String lastUrl = "";
    private volatile String lastClip = "";
    private volatile double lastPercent;

    MotionEngine(Context context, String cameraId, String label, MotionLog log, MotionStore store,
                 MotionClipRecorder.Source source, TimelapseRecorder.StoreProvider timelapseStore,
                 Supplier<TimelapseConfig> timelapseDefaults, Supplier<String> titleSupplier) {
        this.context = context.getApplicationContext();
        this.cameraId = cameraId;
        this.label = label;
        this.log = log;
        this.store = store;
        this.source = source;
        this.timelapseDefaults = timelapseDefaults;
        this.titleSupplier = titleSupplier;
        this.clip = new MotionClipRecorder(source);
        this.timelapse = new TimelapseRecorder(timelapseStore);
        // finalise a clip whose video feed dried up (e.g. clips were switched off while recording)
        executor.scheduleWithFixedDelay(() -> clip.finishIfStale(5_000_000_000L), 2, 2, TimeUnit.SECONDS);
    }

    private static RateLimiter limiter(String key, int max, long windowMs) {
        RateLimiter l = LIMITERS.get(key);
        if (l == null) {
            RateLimiter created = new RateLimiter(max, windowMs);
            l = LIMITERS.putIfAbsent(key, created);
            if (l == null) l = created;
        }
        l.configure(max, windowMs);
        return l;
    }

    boolean isClipRecording() {
        return clip.isRecording();
    }

    // ------------------------------------------------------------------ configuration

    void setConfig(MotionConfig c) {
        MotionConfig old = cfg;
        cfg = c.copy();
        clip.setPreRollUs(c.clipPreSec * 1_000_000L);
        if (!c.enabled || !c.clipEnabled) {
            clip.stop(); // finish a running clip instead of leaving the muxer open
            clip.clearBuffer();
        }
        if (c.enabled && !old.enabled) {
            detector.reset();
            warmup = 10;
            consecutive = 0;
            log("Motion detection enabled");
        } else if (!c.enabled && old.enabled) {
            log("Motion detection disabled");
        }
    }

    MotionConfig config() {
        return cfg;
    }

    boolean enabled() {
        return cfg.enabled;
    }

    /** True if encoded video should keep flowing into the clip buffer. */
    boolean needsEncoder() {
        MotionConfig c = cfg;
        return c.enabled && c.clipEnabled;
    }

    boolean needsAudio() {
        return needsEncoder() && source.hasAudio();
    }

    TimelapseRecorder timelapse() {
        return timelapse;
    }

    // ------------------------------------------------------------------ input (camera / encoder threads)

    /** Called for every camera frame; analyses at most 5 per second. */
    void analyze(Image image) {
        MotionConfig c = cfg;
        if (!c.enabled) return;
        long now = System.nanoTime();
        if (now < nextAnalyzeNs) return;
        nextAnalyzeNs = now + ANALYZE_INTERVAL_NS;

        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer y = plane.getBuffer();
        MotionDetector.Result r = detector.analyze(y, plane.getRowStride(), image.getWidth(), image.getHeight(),
                c.pixelThreshold(), c.minAreaPercent / 100.0);
        if (warmup > 0) {
            warmup--;
            return;
        }
        if (r.lightingChange) { // lights switched or exposure jumped: not motion, let the background settle
            warmup = 5;
            consecutive = 0;
            return;
        }
        if (r.motion) {
            consecutive++; // two analyses in a row, so a single noisy frame does not trigger
            if (consecutive >= 2) {
                final double pct = r.changedFraction * 100;
                lastMotionMs = System.currentTimeMillis();
                executor.execute(() -> onMotion(pct, false));
            }
        } else {
            consecutive = 0;
        }
    }

    void onVideo(byte[] d, int off, int len, long ptsUs, boolean key) {
        if (needsEncoder() || clip.isRecording()) clip.onVideo(d, off, len, ptsUs, key);
    }

    void onAudio(byte[] d, int off, int len, long ptsUs) {
        if (needsEncoder() || clip.isRecording()) clip.onAudio(d, off, len, ptsUs);
    }

    // ------------------------------------------------------------------ reactions (engine thread)

    /** Simulated motion event (test button): ignores the cooldown and the enabled switch. */
    void simulate() {
        executor.execute(() -> onMotion(0, true));
    }

    private void onMotion(double percent, boolean simulated) {
        try {
            MotionConfig c = cfg;
            long nowMs = System.currentTimeMillis();
            long nowPts = System.nanoTime() / 1000;
            lastPercent = percent;
            if (!simulated) {
                if (clip.isRecording()) { // an event is already being recorded: keep it going while motion continues
                    if (c.clipExtend) clip.extendTo(nowPts + c.clipSeconds * 1_000_000L);
                }
                extendTimelapse(c);
                Long last = LAST_EVENT.get(cameraId);
                if ((last != null && nowMs - last < c.cooldownSec * 1000L) || clip.isRecording()) return;
            }
            LAST_EVENT.put(cameraId, nowMs);
            events++;
            log(simulated ? "Simulated motion event" : String.format(Locale.US,
                    "Motion detected (%.1f%% of the picture changed)", percent));
            react(c, nowMs, nowPts);
        } catch (RuntimeException e) {
            Log.w(TAG, "motion handling failed", e);
            log("Error while handling motion: " + e.getMessage());
        }
    }

    private void react(MotionConfig c, long nowMs, long nowPts) {
        // the time-critical parts first: the clip needs its pre-roll while it is still in the buffer
        if (c.clipEnabled) startClip(c, nowPts);
        if (c.tlEnabled) startTimelapse(c);

        final Map<String, String> vars = variables(nowMs);

        if (c.smsEnabled) {
            if (c.smsNumber.isEmpty()) {
                log("SMS skipped: no phone number set");
            } else if (limiter("sms|" + c.smsNumber, c.smsMaxCount, c.smsWindowMin * 60_000L).tryAcquire(nowMs)) {
                final String number = c.smsNumber;
                final String text = MotionConfig.expand(c.smsText, vars, false);
                io.execute(() -> {
                    String r = SmsSender.send(context, number, text);
                    lastSms = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(nowMs)) + " " + r;
                    log("SMS to " + number + ": " + r);
                });
            } else {
                log("SMS suppressed: limit of " + c.smsMaxCount + " per " + c.smsWindowMin + " min reached");
            }
        }

        if (c.urlEnabled) {
            if (c.url.isEmpty()) {
                log("URL call skipped: no URL set");
            } else if (limiter("url|" + c.url, c.urlMaxCount, c.urlWindowMin * 60_000L).tryAcquire(nowMs)) {
                final MotionConfig cc = c;
                io.execute(() -> lastUrl = callUrl(cc, vars, nowMs));
            } else {
                log("URL call suppressed: limit of " + c.urlMaxCount + " per " + c.urlWindowMin + " min reached");
            }
        }
    }

    private String callUrl(MotionConfig c, Map<String, String> vars, long nowMs) {
        String target = MotionConfig.expand(c.url, vars, true);
        String body = "";
        if (c.urlMethod.equals("POST")) {
            try {
                JSONObject o = new JSONObject();
                for (Map.Entry<String, String> e : vars.entrySet()) o.put(e.getKey(), e.getValue());
                body = o.put("event", "motion").toString();
            } catch (JSONException ignored) {
                body = "{}";
            }
        }
        String r = UrlCaller.call(target, c.urlMethod, body);
        String shown = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(nowMs)) + " " + r;
        log("URL " + c.urlMethod + " " + target + " -> " + r);
        return shown;
    }

    private void startClip(MotionConfig c, long nowPts) {
        if (source.sps() == null) {
            log("Clip skipped: no H.264 encoder available");
            return;
        }
        if (store.freeBytes() < MIN_FREE_BYTES) {
            log("Clip skipped: storage almost full");
            return;
        }
        try {
            File f = store.newClipFile(label, new Date());
            long end = nowPts + c.clipSeconds * 1_000_000L;
            long hardEnd = nowPts + Math.max(c.clipSeconds, 600) * 1_000_000L; // extension stops after 10 minutes
            if (clip.start(f, nowPts, c.clipPreSec * 1_000_000L, end, hardEnd, this)) {
                lastClip = f.getName();
                log("Recording clip " + f.getName() + " (" + c.clipPreSec + " s before + " + c.clipSeconds + " s)");
            } else {
                log("Clip not started (already recording or encoder not ready)");
            }
        } catch (Exception e) {
            log("Clip failed to start: " + e.getMessage());
        }
    }

    @Override
    public void onClipFinished(File f, boolean ok) {
        if (f == null) return;
        if (ok) {
            log("Clip saved: " + f.getName() + " (" + (f.length() / 1024) + " KB)");
            store.enforceKeep(cfg.keepClips);
        } else {
            log("Clip FAILED: " + f.getName());
        }
    }

    private void startTimelapse(MotionConfig c) {
        if (timelapse.isActive()) {
            extendTimelapse(c);
            return;
        }
        try {
            TimelapseConfig tc = timelapseDefaults.get();
            tc.merge(new JSONObject().put("intervalSec", c.tlIntervalSec));
            timelapse.start(tc, "motion_" + label + "_");
            scheduleTimelapseStop(c);
            log("Motion timelapse started: every " + c.tlIntervalSec + " s for " + c.tlDurationMin + " min");
        } catch (Exception e) {
            log("Timelapse failed to start: " + e.getMessage());
        }
    }

    private synchronized void scheduleTimelapseStop(MotionConfig c) {
        if (timelapseStop != null) timelapseStop.cancel(false);
        timelapseStop = executor.schedule(() -> {
            timelapse.stop();
            log("Motion timelapse finished");
        }, c.tlDurationMin, TimeUnit.MINUTES);
    }

    private void extendTimelapse(MotionConfig c) {
        if (c.tlEnabled && timelapse.isActive()) scheduleTimelapseStop(c); // more motion: run for another full period
    }

    /** SMS and URL test buttons: use the saved settings, ignore the enabled switches and the limits. */
    /** At most one test per kind every 10 s: the test buttons must not be usable to flood a number or a server. */
    private boolean throttled(String kind) {
        long now = System.currentTimeMillis();
        Long last = LAST_TEST.get(kind);
        if (last != null && now - last < 10_000) return true;
        LAST_TEST.put(kind, now);
        return false;
    }

    String testSms() {
        MotionConfig c = cfg;
        if (c.smsNumber.isEmpty()) return "Enter a phone number first";
        if (throttled("sms")) return "Please wait 10 seconds between tests";
        String r = SmsSender.send(context, c.smsNumber,
                MotionConfig.expand(c.smsText, variables(System.currentTimeMillis()), false));
        log("Test SMS to " + c.smsNumber + ": " + r);
        return r;
    }

    String testUrl() {
        MotionConfig c = cfg;
        if (c.url.isEmpty()) return "Enter a URL first";
        if (throttled("url")) return "Please wait 10 seconds between tests";
        return callUrl(c, variables(System.currentTimeMillis()), System.currentTimeMillis());
    }

    private Map<String, String> variables(long nowMs) {
        Date d = new Date(nowMs);
        Map<String, String> v = new HashMap<>();
        v.put("title", titleSupplier.get());
        v.put("camera", label);
        v.put("time", new SimpleDateFormat("HH:mm:ss", Locale.US).format(d));
        v.put("date", new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(d));
        v.put("datetime", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(d));
        v.put("timestamp", String.valueOf(nowMs / 1000));
        v.put("percent", String.format(Locale.US, "%.1f", lastPercent));
        return v;
    }

    private void log(String message) {
        log.add("[" + label + "] " + message);
    }

    // ------------------------------------------------------------------ status

    JSONObject statusJson() {
        long now = System.currentTimeMillis();
        MotionConfig c = cfg;
        try {
            return new JSONObject()
                    .put("id", cameraId)
                    .put("label", label)
                    .put("enabled", c.enabled)
                    .put("events", events)
                    .put("lastMotionMs", lastMotionMs)
                    .put("lastEventMs", LAST_EVENT.containsKey(cameraId) ? LAST_EVENT.get(cameraId) : 0)
                    .put("recordingClip", clip.isRecording())
                    .put("timelapseActive", timelapse.isActive())
                    .put("smsUsed", used("sms|" + c.smsNumber, now))
                    .put("urlUsed", used("url|" + c.url, now))
                    .put("lastSms", lastSms)
                    .put("lastUrl", lastUrl)
                    .put("lastClip", lastClip);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static int used(String key, long now) {
        RateLimiter l = LIMITERS.get(key);
        return l == null ? 0 : l.used(now);
    }

    void shutdown() {
        executor.shutdownNow();
        io.shutdown(); // a running SMS / URL call may finish, nothing new is accepted
        clip.stop();
        timelapse.stop();
    }
}
