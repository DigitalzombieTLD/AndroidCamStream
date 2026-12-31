package com.digitalzombie.camstream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MotionTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final int W = 640;
    private static final int H = 360;

    private static ByteBuffer frame(int luma, int boxX, int boxY, int boxW, int boxH, int boxLuma) {
        byte[] y = new byte[W * H];
        java.util.Arrays.fill(y, (byte) luma);
        for (int j = boxY; j < boxY + boxH; j++) {
            for (int i = boxX; i < boxX + boxW; i++) y[j * W + i] = (byte) boxLuma;
        }
        return ByteBuffer.wrap(y);
    }

    @Test
    public void detectsMovingObjectButNotNoiseOrStillScene() {
        MotionDetector d = new MotionDetector();
        MotionConfig c = new MotionConfig();
        int thr = c.pixelThreshold();
        double area = c.minAreaPercent / 100.0;

        assertFalse(d.analyze(frame(100, 0, 0, 0, 0, 0), W, W, H, thr, area).motion); // first frame = background
        assertFalse(d.analyze(frame(101, 0, 0, 0, 0, 0), W, W, H, thr, area).motion); // sensor noise
        MotionDetector.Result r = d.analyze(frame(100, 200, 100, 120, 100, 220), W, W, H, thr, area);
        assertTrue(r.motion); // a bright object appears
        assertTrue(r.changedFraction > 0.02 && r.changedFraction < 0.2);
    }

    @Test
    public void tinyChangeBelowAreaIsIgnored() {
        MotionDetector d = new MotionDetector();
        d.analyze(frame(100, 0, 0, 0, 0, 0), W, W, H, 20, 0.05);
        assertFalse(d.analyze(frame(100, 10, 10, 20, 20, 250), W, W, H, 20, 0.05).motion);
    }

    @Test
    public void globalBrightnessJumpIsLightingNotMotion() {
        MotionDetector d = new MotionDetector();
        d.analyze(frame(60, 0, 0, 0, 0, 0), W, W, H, 20, 0.02);
        MotionDetector.Result r = d.analyze(frame(200, 0, 0, 0, 0, 0), W, W, H, 20, 0.02);
        assertFalse(r.motion);
        assertTrue(r.lightingChange);
        assertFalse(d.analyze(frame(200, 0, 0, 0, 0, 0), W, W, H, 20, 0.02).motion); // background re-learned
    }

    @Test
    public void stillObjectIsAbsorbedIntoTheBackground() {
        MotionDetector d = new MotionDetector();
        d.analyze(frame(100, 0, 0, 0, 0, 0), W, W, H, 20, 0.02);
        boolean stillMoving = true;
        for (int i = 0; i < 60 && stillMoving; i++) {
            stillMoving = d.analyze(frame(100, 200, 100, 120, 100, 220), W, W, H, 20, 0.02).motion;
        }
        assertFalse("a parked object must stop counting as motion", stillMoving);
    }

    @Test
    public void rateLimiterAllowsNPerWindow() {
        RateLimiter l = new RateLimiter(3, 60_000);
        assertTrue(l.tryAcquire(0));
        assertTrue(l.tryAcquire(1000));
        assertTrue(l.tryAcquire(2000));
        assertFalse(l.tryAcquire(3000));
        assertEquals(3, l.used(3000));
        assertTrue(l.tryAcquire(60_500)); // the first one left the window
        l.configure(0, 60_000); // 0 = unlimited
        for (int i = 0; i < 100; i++) assertTrue(l.tryAcquire(61_000 + i));
    }

    @Test
    public void ringStartsClipOnKeyFrameBeforeTheTrigger() {
        EncodedRing ring = new EncodedRing(5_000_000);
        long us = 1_000_000;
        for (int sec = 0; sec < 8; sec++) { // one key frame per second, 4 frames each, plus audio
            for (int f = 0; f < 4; f++) {
                long pts = sec * us + f * 250_000L;
                ring.addVideo(new byte[]{1}, 0, 1, pts, f == 0);
                ring.addAudio(new byte[]{2}, 0, 1, pts);
            }
        }
        // trigger at 7.5 s with 3 s pre-roll: the clip must start at the key frame at or before 4.5 s -> 4.0 s
        List<EncodedRing.Sample> s = ring.snapshotFrom(7_500_000, 3_000_000);
        assertTrue(s.get(0).video && s.get(0).key);
        assertEquals(4_000_000, s.get(0).ptsUs);
        for (EncodedRing.Sample x : s) assertTrue(x.ptsUs >= 4_000_000);
        // the buffer is bounded: it does not keep the first seconds forever
        assertTrue(ring.snapshotFrom(7_500_000, 60_000_000).get(0).ptsUs >= 2_000_000);
    }

    @Test
    public void audioDoesNotPileUpWhenVideoStops() {
        EncodedRing ring = new EncodedRing(5_000_000);
        ring.addVideo(new byte[]{1}, 0, 1, 0, true); // then the camera dies, but the microphone keeps going
        for (int i = 0; i < 100_000; i++) ring.addAudio(new byte[]{2}, 0, 1, i * 23_000L);
        int audio = 0;
        for (EncodedRing.Sample x : ring.snapshotFrom(100_000L * 23_000L, 0)) if (!x.video) audio++;
        assertTrue("audio must be bounded, was " + audio, audio < 1000);
    }

    @Test
    public void cameraAndMicrophoneAreReleasedWhenNothingNeedsThem() {
        // nothing active: everything off (the web interface does not depend on any of it)
        assertFalse(CapturePlan.cameraNeeded(false, false, false, false));
        assertFalse(CapturePlan.encoderNeeded(false, false));
        assertFalse(CapturePlan.microphoneNeeded(true, false, false));

        // each user alone keeps the camera on
        assertTrue(CapturePlan.cameraNeeded(true, false, false, false));
        assertTrue(CapturePlan.cameraNeeded(false, true, false, false)); // timelapse without streaming
        assertTrue(CapturePlan.cameraNeeded(false, false, true, false)); // motion detection
        assertTrue(CapturePlan.cameraNeeded(false, false, false, true)); // second camera for motion

        // a timelapse alone needs neither the encoder nor the microphone
        assertFalse(CapturePlan.encoderNeeded(false, false));
        assertFalse(CapturePlan.microphoneNeeded(true, false, false));
        // motion clips need the encoder, and the microphone only if audio is enabled
        assertTrue(CapturePlan.encoderNeeded(false, true));
        assertTrue(CapturePlan.microphoneNeeded(true, false, true));
        assertFalse(CapturePlan.microphoneNeeded(false, true, true));
    }

    @Test
    public void ringWithoutKeyFrameGivesNothing() {
        EncodedRing ring = new EncodedRing(5_000_000);
        ring.addVideo(new byte[]{1}, 0, 1, 1000, false);
        assertTrue(ring.snapshotFrom(2000, 0).isEmpty());
    }

    @Test
    public void motionLogAppendsReadsAndClears() throws Exception {
        MotionLog log = new MotionLog(new File(tmp.newFolder("m"), "motion.log"), 400);
        for (int i = 0; i < 50; i++) log.add("[back] event number " + i);
        String text = log.read(10000);
        assertTrue(text.contains("event number 49"));
        assertFalse("old lines are trimmed once the size cap is hit", text.contains("event number 0\n"));
        assertTrue(text.length() < 800);
        log.clear();
        assertEquals("", log.read(100));
    }

    @Test
    public void clipStoreKeepsOnlyTheNewest() throws Exception {
        MotionStore s = new MotionStore(tmp.newFolder("clips"));
        for (int i = 0; i < 5; i++) {
            File f = new File(s.dir(), "back_" + i + ".mp4");
            f.createNewFile();
            f.setLastModified(1_000_000L + i * 1000L);
        }
        s.enforceKeep(2);
        assertEquals(2, s.list().length());
        assertEquals("back_4.mp4", s.list().getJSONObject(0).getString("name"));
        assertFalse(s.delete("../x.mp4"));
        assertTrue(s.delete("back_4.mp4"));
    }

    @Test
    public void motionConfigValidatesAndExpandsTemplates() throws Exception {
        MotionConfig c = new MotionConfig();
        c.merge(new JSONObject().put("smsNumber", "+49 170 1234567").put("url", "https://example.org/hook?c={camera}")
                .put("sensitivity", 99).put("clipSeconds", 1));
        assertEquals(10, c.sensitivity);
        assertEquals(5, c.clipSeconds);
        assertEquals(10, c.pixelThreshold());

        try {
            c.merge(new JSONObject().put("url", "ftp://nope"));
            org.junit.Assert.fail();
        } catch (IllegalArgumentException expected) {
            // ok
        }
        try {
            c.merge(new JSONObject().put("smsNumber", "call me; rm -rf"));
            org.junit.Assert.fail();
        } catch (IllegalArgumentException expected) {
            // ok
        }
        Map<String, String> v = new HashMap<>();
        v.put("title", "Garage Cam");
        v.put("time", "12:30:00");
        assertEquals("Motion on Garage Cam at 12:30:00", MotionConfig.expand("Motion on {title} at {time}", v, false));
        assertEquals("x=Garage+Cam", MotionConfig.expand("x={title}", v, true));
    }
}
