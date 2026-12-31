package com.digitalzombie.camstream;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.util.Range;
import android.util.Size;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

/** What a single camera supports, read from Camera2 CameraCharacteristics. */
final class CameraCaps {
    private static final int MAX_DIMENSION = 1920;

    final String id;
    final CameraCharacteristics characteristics;
    final int facing;
    final int sensorOrientation;
    final int hardwareLevel;
    final List<Size> sizes = new ArrayList<>();
    final List<int[]> fpsRanges = new ArrayList<>();
    private final java.util.Map<Size, Integer> maxFpsBySize = new java.util.HashMap<>();
    final Rect activeArray;
    final float maxZoom;
    final int evMin;
    final int evMax;
    final float evStep;
    final int[] afModes;
    final int[] awbModes;
    final int[] effectModes;
    final int[] antibandingModes;
    final boolean flash;
    final boolean aeLockAvailable;
    final boolean awbLockAvailable;
    final boolean supportsStabilization;
    final float minFocusDistance; // in diopters; 0 means fixed focus

    private CameraCaps(String id, CameraCharacteristics c) {
        this.id = id;
        this.characteristics = c;
        Integer f = c.get(CameraCharacteristics.LENS_FACING);
        facing = f == null ? -1 : f;
        Integer so = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
        sensorOrientation = so == null ? 0 : so;
        Integer hl = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        hardwareLevel = hl == null ? 0 : hl;

        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map != null) {
            Size[] out = map.getOutputSizes(ImageFormat.YUV_420_888);
            if (out != null) {
                for (Size s : out) {
                    if (s.getWidth() <= MAX_DIMENSION && s.getHeight() <= MAX_DIMENSION
                            && s.getWidth() % 2 == 0 && s.getHeight() % 2 == 0
                            && s.getWidth() >= 160 && s.getHeight() >= 120) {
                        sizes.add(s);
                        long minDurationNs = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, s);
                        if (minDurationNs > 0) maxFpsBySize.put(s, (int) (1000000000L / minDurationNs));
                    }
                }
            }
        }
        Collections.sort(sizes, (a, b) -> Integer.compare(b.getWidth() * b.getHeight(), a.getWidth() * a.getHeight()));

        Range<Integer>[] ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges != null) {
            for (Range<Integer> r : ranges) fpsRanges.add(new int[]{r.getLower(), r.getUpper()});
        }
        if (fpsRanges.isEmpty()) fpsRanges.add(new int[]{15, 30});

        Rect aa = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        activeArray = aa == null ? new Rect(0, 0, 1, 1) : aa;
        Float mz = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        maxZoom = mz == null ? 1f : mz;

        Range<Integer> ev = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        evMin = ev == null ? 0 : ev.getLower();
        evMax = ev == null ? 0 : ev.getUpper();
        android.util.Rational step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        evStep = step == null ? 0f : step.floatValue();

        afModes = orEmpty(c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES));
        awbModes = orEmpty(c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES));
        effectModes = orEmpty(c.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS));
        antibandingModes = orEmpty(c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES));
        Boolean fl = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        flash = fl != null && fl;
        Boolean ael = c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE);
        aeLockAvailable = ael != null && ael;
        Boolean awl = c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE);
        awbLockAvailable = awl != null && awl;
        int[] stab = orEmpty(c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES));
        boolean st = false;
        for (int m : stab) if (m == 1) st = true;
        supportsStabilization = st;
        Float mf = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        minFocusDistance = mf == null ? 0f : mf;
    }

    private static int[] orEmpty(int[] a) {
        return a == null ? new int[0] : a;
    }

    static List<CameraCaps> readAll(Context ctx) {
        List<CameraCaps> out = new ArrayList<>();
        try {
            CameraManager m = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            for (String id : m.getCameraIdList()) {
                try {
                    CameraCaps c = new CameraCaps(id, m.getCameraCharacteristics(id));
                    if (!c.sizes.isEmpty()) out.add(c);
                } catch (CameraAccessException | RuntimeException e) {
                    Log.w("CameraCaps", "skipping camera " + id, e);
                }
            }
        } catch (CameraAccessException | RuntimeException e) {
            Log.w("CameraCaps", "cannot list cameras", e);
        }
        return out;
    }

    /**
     * Whether Android says both cameras can be open at the same time: true/false on Android 11+, null (unknown, only
     * trying tells) on older versions.
     */
    static Boolean supportsConcurrent(Context ctx, String idA, String idB) {
        if (android.os.Build.VERSION.SDK_INT < 30) return null;
        try {
            CameraManager m = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            for (java.util.Set<String> set : m.getConcurrentCameraIds()) {
                if (set.contains(idA) && set.contains(idB)) return true;
            }
            return false;
        } catch (CameraAccessException | RuntimeException e) {
            return null;
        }
    }

    String facingName() {
        return facing == CameraCharacteristics.LENS_FACING_BACK ? "back"
                : facing == CameraCharacteristics.LENS_FACING_FRONT ? "front" : "external";
    }

    boolean isBack() {
        return facing == CameraCharacteristics.LENS_FACING_BACK;
    }

    boolean supportsSize(int w, int h) {
        for (Size s : sizes) if (s.getWidth() == w && s.getHeight() == h) return true;
        return false;
    }

    /** Largest 16:9 size up to 1280x720; if there is none, the largest size up to 1280x720; else the smallest. */
    int[] defaultSize() {
        Size wide = null;
        Size any = null;
        for (Size s : sizes) { // sorted by area, descending
            if (s.getWidth() > 1280 || s.getHeight() > 720) continue;
            if (any == null) any = s;
            if (wide == null && s.getWidth() * 9 == s.getHeight() * 16) wide = s;
        }
        Size best = wide != null ? wide : any != null ? any : sizes.get(sizes.size() - 1);
        return new int[]{best.getWidth(), best.getHeight()};
    }

    /** Highest frame rate the sensor pipeline can deliver at this size (30 if the camera does not say). */
    int maxFpsFor(int w, int h) {
        for (java.util.Map.Entry<Size, Integer> e : maxFpsBySize.entrySet()) {
            if (e.getKey().getWidth() == w && e.getKey().getHeight() == h) return Math.max(5, e.getValue());
        }
        return 30;
    }

    /** Frame rates (AE target range upper bounds) usable at the given size. */
    List<Integer> fpsOptions(int w, int h) {
        int max = maxFpsFor(w, h);
        TreeSet<Integer> set = new TreeSet<>();
        for (int[] r : fpsRanges) if (r[1] >= 5 && r[1] <= max) set.add(r[1]);
        if (set.isEmpty()) { // nothing fits: use the slowest range the camera offers
            int lowest = Integer.MAX_VALUE;
            for (int[] r : fpsRanges) lowest = Math.min(lowest, r[1]);
            set.add(lowest);
        }
        return new ArrayList<>(set);
    }

    int nearestFps(int w, int h, int wanted) {
        int best = -1;
        for (int f : fpsOptions(w, h)) {
            if (best < 0 || Math.abs(f - wanted) < Math.abs(best - wanted)
                    || (Math.abs(f - wanted) == Math.abs(best - wanted) && f < best)) {
                best = f;
            }
        }
        return best < 0 ? wanted : best;
    }

    /** AE target range with the given upper bound, preferring the highest lower bound (steady frame rate). */
    int[] fpsRangeFor(int fps) {
        int[] best = null;
        for (int[] r : fpsRanges) {
            if (r[1] != fps) continue;
            if (best == null || r[0] > best[0]) best = r;
        }
        return best != null ? best : fpsRanges.get(0);
    }

    /** Returns {@code value} if supported, else the first supported of the preferences, else the first mode. */
    int validMode(int[] supported, int value, int... preferences) {
        for (int m : supported) if (m == value) return value;
        for (int p : preferences) for (int m : supported) if (m == p) return p;
        return supported.length > 0 ? supported[0] : value;
    }

    private static List<MediaCodecInfo.VideoCapabilities> avcEncoders() {
        List<MediaCodecInfo.VideoCapabilities> out = new ArrayList<>();
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!type.equalsIgnoreCase("video/avc")) continue;
                    MediaCodecInfo.VideoCapabilities v = info.getCapabilitiesForType(type).getVideoCapabilities();
                    if (v != null) out.add(v);
                }
            }
        } catch (RuntimeException e) {
            Log.w("CameraCaps", "codec query failed", e);
        }
        return out;
    }

    /** True if a hardware/software H.264 encoder accepts this size in either orientation. */
    private static boolean h264Supports(List<MediaCodecInfo.VideoCapabilities> encoders, int w, int h) {
        for (MediaCodecInfo.VideoCapabilities v : encoders) {
            if (v.isSizeSupported(w, h) && v.isSizeSupported(h, w)) return true;
        }
        return false;
    }

    JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("facing", facingName());
        o.put("sensorOrientation", sensorOrientation);
        o.put("hardwareLevel", hardwareLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY ? "legacy"
                : hardwareLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED ? "limited"
                : hardwareLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ? "full" : "level3");

        List<MediaCodecInfo.VideoCapabilities> encoders = avcEncoders();
        JSONArray sz = new JSONArray();
        for (Size s : sizes) {
            JSONObject so = new JSONObject();
            so.put("width", s.getWidth());
            so.put("height", s.getHeight());
            so.put("h264", h264Supports(encoders, s.getWidth(), s.getHeight()));
            so.put("fps", new JSONArray(fpsOptions(s.getWidth(), s.getHeight())));
            sz.put(so);
        }
        o.put("sizes", sz);
        o.put("zoomMax", maxZoom);
        o.put("exposure", new JSONObject().put("min", evMin).put("max", evMax).put("step", evStep));
        o.put("afModes", Modes.describe(afModes, Modes.AF));
        o.put("awbModes", Modes.describe(awbModes, Modes.AWB));
        o.put("effects", Modes.describe(effectModes, Modes.EFFECT));
        o.put("antibanding", Modes.describe(antibandingModes, Modes.ANTIBANDING));
        o.put("flash", flash);
        o.put("aeLock", aeLockAvailable);
        o.put("awbLock", awbLockAvailable);
        o.put("stabilization", supportsStabilization);
        o.put("minFocusDistance", minFocusDistance);
        return o;
    }
}
