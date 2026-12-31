package com.digitalzombie.camstream;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Control panel: start/stop, camera, resolution, fps, overlay and server options. */
public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 10;
    private static final int REQ_SMS = 11;
    private static final String[] POSITION_LABELS = {"Top left", "Top center", "Top right", "Middle left",
            "Center", "Middle right", "Bottom left", "Bottom center", "Bottom right"};
    private static final String[] QUICK_COLORS = {"#FFFFFF", "#000000", "#FF0000", "#00C853", "#2979FF",
            "#FFEB3B", "#00E5FF", "#FF9100"};
    private static final String[] TIME_FORMATS = {"datetime", "time", "date"};
    private static final int[] ROTATIONS = {0, 90, 180, 270};
    private static final Pattern HEX = Pattern.compile("#[0-9a-fA-F]{6}");

    private final Handler ui = new Handler(android.os.Looper.getMainLooper());
    private boolean updating;
    private List<CameraCaps> cams = new ArrayList<>();
    private CameraCaps cam;

    private TextView statusText;
    private TextView urlText;
    private Button toggleButton;
    private Switch streamingSwitch;
    private Switch frontSwitch;
    private Spinner sizeSpinner;
    private Spinner fpsSpinner;
    private Spinner rotationSpinner;
    private CheckBox mirrorBox;
    private EditText overlayText;
    private Spinner posSpinner;
    private Spinner fontSpinner;
    private CheckBox boldBox;
    private CheckBox italicBox;
    private SeekBar sizeBar;
    private TextView sizeLabel;
    private EditText colorEdit;
    private EditText httpPortEdit;
    private EditText rtspPortEdit;
    private EditText userEdit;
    private EditText passEdit;
    private Switch autostartSwitch;
    private EditText titleEdit;

    // timelapse
    private TextView tlStatus;
    private Button tlToggle;
    private EditText tlInterval;
    private EditText tlFps;
    private CheckBox tlImages;
    private CheckBox tlVideo;
    private OvGroup tlTextGroup;
    private OvGroup tlTimeGroup;

    // motion detection
    private Spinner mCamera;
    private Spinner mSecondary;
    private TextView mSecState;
    private CheckBox mEnabled;
    private SeekBar mSens;
    private TextView mSensLabel;
    private EditText mArea;
    private EditText mCooldown;
    private CheckBox mSmsOn;
    private EditText mSmsNumber;
    private EditText mSmsText;
    private EditText mSmsMax;
    private EditText mSmsWin;
    private CheckBox mUrlOn;
    private EditText mUrl;
    private Spinner mUrlMethod;
    private EditText mUrlMax;
    private EditText mUrlWin;
    private CheckBox mClipOn;
    private EditText mClipPre;
    private EditText mClipLen;
    private CheckBox mTlOn;
    private EditText mTlInt;
    private EditText mTlDur;
    private TextView mStatus;
    private TextView mLogView;
    private String motionCamId = "";
    private List<CameraCaps> motionCams = new ArrayList<>();

    // https
    private Switch httpsSwitch;
    private Switch httpsOnlySwitch;
    private Switch renewSwitch;
    private CheckBox stagingBox;
    private CheckBox forgetBox;
    private EditText httpsPortEdit;
    private EditText domainEdit;
    private EditText kasUserEdit;
    private EditText kasPassEdit;
    private EditText emailEdit;
    private EditText dnsWaitEdit;
    private TextView certStatus;
    private Button certButton;

    private List<Size> sizeItems = new ArrayList<>();
    private List<Integer> fpsItems = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        cams = CameraCaps.readAll(this);
        buildUi();
        refreshFromSettings();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus.run();
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(refreshStatus);
        super.onPause();
    }

    // ------------------------------------------------------------------ UI construction

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(12), dp(16), dp(24));
        scroll.addView(root);
        setContentView(scroll);

        statusText = text(root, "", 18, true);
        urlText = text(root, "", 14, false);
        urlText.setTextIsSelectable(true);
        toggleButton = button(root, "Start service", v -> toggleStreaming());
        streamingSwitch = new Switch(this);
        streamingSwitch.setText("Video / audio streaming");
        streamingSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (updating) return;
            try {
                apply(new JSONObject().put("streaming", checked));
            } catch (Exception e) {
                toast(e.getMessage());
            }
        });
        root.addView(streamingSwitch);
        text(root, "The service always runs the web interface. Turning streaming off releases the camera and "
                + "microphone to save battery - unless a timelapse or motion detection needs them.", 12, false);

        header(root, "Name");
        titleEdit = edit(root, "Title (shown in the web interface and browser tab)", InputType.TYPE_CLASS_TEXT);
        button(root, "Apply name", v -> applyTitle());

        header(root, "Camera");
        frontSwitch = new Switch(this);
        frontSwitch.setText("Use front camera");
        frontSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (!updating) switchFacing(checked);
        });
        root.addView(frontSwitch);

        label(root, "Resolution");
        sizeSpinner = spinner(root);
        sizeSpinner.setOnItemSelectedListener(new SimpleSelection() {
            @Override
            void onSelected(int pos) {
                if (!updating) populateFps(pos, -1);
            }
        });
        label(root, "Frame rate");
        fpsSpinner = spinner(root);
        label(root, "Rotation");
        rotationSpinner = spinner(root);
        rotationSpinner.setAdapter(adapter(new String[]{"0°", "90°", "180°", "270°"}));
        mirrorBox = new CheckBox(this);
        mirrorBox.setText("Mirror horizontally");
        root.addView(mirrorBox);
        button(root, "Apply video settings", v -> applyVideo());

        header(root, "Text overlay");
        overlayText = edit(root, "Text shown on the stream (empty = off)", InputType.TYPE_CLASS_TEXT);
        label(root, "Position");
        posSpinner = spinner(root);
        posSpinner.setAdapter(adapter(POSITION_LABELS));
        label(root, "Font");
        fontSpinner = spinner(root);
        fontSpinner.setAdapter(adapter(StreamSettings.OVERLAY_FONTS.toArray(new String[0])));
        LinearLayout styleRow = row(root);
        boldBox = new CheckBox(this);
        boldBox.setText("Bold");
        italicBox = new CheckBox(this);
        italicBox.setText("Italic");
        styleRow.addView(boldBox);
        styleRow.addView(italicBox);
        sizeLabel = label(root, "Size");
        sizeBar = new SeekBar(this);
        sizeBar.setMax(19); // 1..20 % of frame height
        sizeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                sizeLabel.setText("Size: " + (progress + 1) + " % of frame height");
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
        root.addView(sizeBar);
        label(root, "Color");
        colorEdit = edit(root, "#RRGGBB", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        LinearLayout colors = row(root);
        for (final String hex : QUICK_COLORS) {
            Button b = new Button(this);
            b.setBackgroundColor(Color.parseColor(hex));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(36), dp(36));
            lp.setMargins(dp(2), dp(4), dp(2), dp(4));
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> colorEdit.setText(hex));
            colors.addView(b);
        }
        button(root, "Apply overlay", v -> applyOverlay());

        header(root, "Server");
        httpPortEdit = edit(root, "Web / MJPEG port", InputType.TYPE_CLASS_NUMBER);
        rtspPortEdit = edit(root, "RTSP port", InputType.TYPE_CLASS_NUMBER);
        userEdit = edit(root, "Username", InputType.TYPE_CLASS_TEXT);
        passEdit = edit(root, "Password (empty = no authentication)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        button(root, "Save server settings", v -> saveServer());

        buildTimelapseUi(root);
        buildMotionUi(root);
        buildHttpsUi(root);

        header(root, "Reliability");
        autostartSwitch = new Switch(this);
        autostartSwitch.setText("Resume streaming after reboot");
        autostartSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (!updating) AppPrefs.setAutostart(this, checked);
        });
        root.addView(autostartSwitch);
        button(root, "Disable battery optimization", v -> requestBatteryExemption());
        text(root, "Tip: for unattended phones remove the screen lock (PIN/pattern); otherwise Android keeps the "
                + "app asleep after a reboot until someone unlocks the phone once.", 12, false);
    }

    private TextView text(LinearLayout parent, String s, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setPadding(0, dp(4), 0, dp(4));
        parent.addView(t);
        return t;
    }

    private TextView header(LinearLayout parent, String s) {
        TextView t = text(parent, s, 20, true);
        t.setPadding(0, dp(24), 0, dp(4));
        return t;
    }

    private TextView label(LinearLayout parent, String s) {
        TextView t = text(parent, s, 14, false);
        t.setPadding(0, dp(8), 0, 0);
        return t;
    }

    private Button button(LinearLayout parent, String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setOnClickListener(l);
        parent.addView(b);
        return b;
    }

    private Spinner spinner(LinearLayout parent) {
        Spinner s = new Spinner(this);
        parent.addView(s, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return s;
    }

    private EditText edit(LinearLayout parent, String hint, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(inputType);
        e.setSingleLine(true);
        parent.addView(e);
        return e;
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        parent.addView(r);
        return r;
    }

    private ArrayAdapter<String> adapter(String[] items) {
        ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return a;
    }

    private abstract static class SimpleSelection implements AdapterView.OnItemSelectedListener {
        abstract void onSelected(int pos);

        @Override
        public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
            onSelected(position);
        }

        @Override
        public void onNothingSelected(AdapterView<?> parent) {
        }
    }

    // ------------------------------------------------------------------ state <-> UI

    private StreamSettings currentSettings() {
        StreamService svc = StreamService.instance();
        if (svc != null) return svc.currentSettings();
        StreamSettings s = AppPrefs.loadSettings(this);
        s.sanitize(cams);
        return s;
    }

    private CameraCaps camById(String id) {
        for (CameraCaps c : cams) if (c.id.equals(id)) return c;
        return cams.isEmpty() ? null : cams.get(0);
    }

    private CameraCaps firstWithFacing(boolean front) {
        for (CameraCaps c : cams) {
            boolean isFront = "front".equals(c.facingName());
            if (isFront == front) return c;
        }
        return null;
    }

    private void refreshFromSettings() {
        updating = true;
        try {
            StreamSettings s = currentSettings();
            cam = camById(s.cameraId);

            boolean hasFront = firstWithFacing(true) != null;
            boolean hasBack = firstWithFacing(false) != null;
            frontSwitch.setChecked(cam != null && "front".equals(cam.facingName()));
            frontSwitch.setEnabled(hasFront && hasBack);

            sizeItems = new ArrayList<>();
            List<String> sizeLabels = new ArrayList<>();
            int sel = 0;
            if (cam != null) {
                for (Size sz : cam.sizes) {
                    if (sz.getWidth() == s.width && sz.getHeight() == s.height) sel = sizeItems.size();
                    sizeItems.add(sz);
                    sizeLabels.add(sz.getWidth() + " x " + sz.getHeight() + "  (max "
                            + cam.maxFpsFor(sz.getWidth(), sz.getHeight()) + " fps)");
                }
            }
            sizeSpinner.setAdapter(adapter(sizeLabels.toArray(new String[0])));
            sizeSpinner.setSelection(sel);
            populateFps(sel, s.fps);

            int rot = 0;
            for (int i = 0; i < ROTATIONS.length; i++) if (ROTATIONS[i] == s.rotation) rot = i;
            rotationSpinner.setSelection(rot);
            mirrorBox.setChecked(s.mirror);

            overlayText.setText(s.overlayText);
            posSpinner.setSelection(Math.max(0, StreamSettings.OVERLAY_POSITIONS.indexOf(s.overlayPos)));
            fontSpinner.setSelection(Math.max(0, StreamSettings.OVERLAY_FONTS.indexOf(s.overlayFont)));
            boldBox.setChecked(s.overlayBold);
            italicBox.setChecked(s.overlayItalic);
            sizeBar.setProgress(s.overlaySize - 1);
            sizeLabel.setText("Size: " + s.overlaySize + " % of frame height");
            colorEdit.setText(s.overlayColor.toUpperCase());

            httpPortEdit.setText(String.valueOf(AppPrefs.httpPort(this)));
            rtspPortEdit.setText(String.valueOf(AppPrefs.rtspPort(this)));
            userEdit.setText(AppPrefs.user(this));
            passEdit.setText(AppPrefs.password(this));
            autostartSwitch.setChecked(AppPrefs.autostart(this));
            titleEdit.setText(s.title);
            streamingSwitch.setChecked(s.streaming);
            fillTimelapse();
            fillMotion(false);
            fillHttps();
        } finally {
            updating = false;
        }
    }

    /** Fills the fps spinner with the rates available at the selected resolution. */
    private void populateFps(int sizeIndex, int preferred) {
        boolean was = updating;
        updating = true;
        try {
            fpsItems = new ArrayList<>();
            List<String> labels = new ArrayList<>();
            if (cam != null && sizeIndex >= 0 && sizeIndex < sizeItems.size()) {
                Size sz = sizeItems.get(sizeIndex);
                int current = preferred > 0 ? preferred : selectedFps();
                int sel = 0;
                int best = Integer.MAX_VALUE;
                int i = 0;
                for (int f : cam.fpsOptions(sz.getWidth(), sz.getHeight())) {
                    fpsItems.add(f);
                    labels.add(f + " fps");
                    if (Math.abs(f - current) < best) {
                        best = Math.abs(f - current);
                        sel = i;
                    }
                    i++;
                }
                fpsSpinner.setAdapter(adapter(labels.toArray(new String[0])));
                fpsSpinner.setSelection(sel);
            } else {
                fpsSpinner.setAdapter(adapter(new String[0]));
            }
        } finally {
            updating = was;
        }
    }

    private int selectedFps() {
        int i = fpsSpinner.getSelectedItemPosition();
        return i >= 0 && i < fpsItems.size() ? fpsItems.get(i) : 30;
    }

    private final Runnable refreshStatus = new Runnable() {
        @Override
        public void run() {
            StreamService svc = StreamService.instance();
            boolean enabled = AppPrefs.enabled(MainActivity.this);
            if (svc != null) {
                try {
                    JSONObject st = new JSONObject(svc.statusJson());
                    StringBuilder sb = new StringBuilder();
                    boolean streamOn = st.optBoolean("streamingEnabled", true);
                    sb.append(!streamOn ? "Web interface running, streaming off"
                            + (st.optBoolean("cameraActive") ? " (camera on for timelapse / motion)" : "")
                            : st.optBoolean("streaming") ? "Streaming" : "Starting...");
                    if (streamOn && st.optBoolean("streaming")) {
                        sb.append(" ").append(st.optInt("width")).append("x").append(st.optInt("height"))
                                .append(" @ ").append(st.optDouble("fps")).append(" fps");
                    }
                    sb.append("\nViewers: ").append(st.optInt("mjpegClients")).append(" MJPEG, ")
                            .append(st.optInt("rtspClients")).append(" RTSP");
                    String err = st.optString("error");
                    if (!err.isEmpty()) sb.append("\n").append(err);
                    statusText.setText(sb.toString());
                } catch (Exception e) {
                    statusText.setText("Running");
                }
            } else {
                statusText.setText(enabled ? "Waiting for service..." : "Stopped");
            }
            toggleButton.setText(enabled ? "Stop service (web interface stops too)" : "Start service");

            StringBuilder urls = new StringBuilder();
            List<String> ips = NetUtil.ipv4Addresses();
            String cred = AppPrefs.password(MainActivity.this).isEmpty() ? ""
                    : AppPrefs.user(MainActivity.this) + ":<password>@";
            for (String ip : ips) {
                urls.append("Web:   http://").append(ip).append(':').append(AppPrefs.httpPort(MainActivity.this))
                        .append("/\n");
                urls.append("MJPEG: http://").append(cred).append(ip).append(':')
                        .append(AppPrefs.httpPort(MainActivity.this)).append("/stream.mjpg\n");
                urls.append("RTSP:  rtsp://").append(cred).append(ip).append(':')
                        .append(AppPrefs.rtspPort(MainActivity.this)).append("/live\n");
            }
            if (ips.isEmpty()) urls.append("No network connection");
            urlText.setText(urls.toString().trim());
            refreshTimelapseStatus();
            refreshMotionStatus();
            refreshCertStatus();
            ui.postDelayed(this, 1000);
        }
    };

    // ------------------------------------------------------------------ actions

    private void toggleStreaming() {
        if (AppPrefs.enabled(this)) {
            StreamService.stop(this);
            return;
        }
        List<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.CAMERA);
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            missing.add("android.permission.POST_NOTIFICATIONS");
        }
        if (missing.isEmpty()) {
            StreamService.start(this);
        } else {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_SMS) {
            if (checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) {
                sendTestSms();
            } else {
                toast("SMS permission denied");
            }
            return;
        }
        if (requestCode != REQ_PERMISSIONS) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            StreamService.start(this);
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                toast("Microphone permission denied - streaming without audio");
            }
        } else {
            toast("Camera permission is required");
        }
    }

    private void switchFacing(boolean front) {
        CameraCaps target = firstWithFacing(front);
        if (target == null) {
            refreshFromSettings();
            return;
        }
        try {
            JSONObject patch = new JSONObject().put("cameraId", target.id);
            apply(patch);
        } catch (Exception e) {
            toast(e.getMessage());
        }
        refreshFromSettings();
    }

    private void applyVideo() {
        int si = sizeSpinner.getSelectedItemPosition();
        if (si < 0 || si >= sizeItems.size()) return;
        try {
            Size sz = sizeItems.get(si);
            JSONObject patch = new JSONObject()
                    .put("width", sz.getWidth())
                    .put("height", sz.getHeight())
                    .put("fps", selectedFps())
                    .put("rotation", ROTATIONS[Math.max(0, rotationSpinner.getSelectedItemPosition())])
                    .put("mirror", mirrorBox.isChecked());
            apply(patch);
            toast("Video settings applied");
        } catch (Exception e) {
            toast(e.getMessage());
        }
        refreshFromSettings();
    }

    private void applyOverlay() {
        String color = colorEdit.getText().toString().trim();
        if (!HEX.matcher(color).matches()) {
            toast("Color must look like #RRGGBB");
            return;
        }
        try {
            JSONObject patch = new JSONObject()
                    .put("overlayText", overlayText.getText().toString())
                    .put("overlayPos", StreamSettings.OVERLAY_POSITIONS.get(posSpinner.getSelectedItemPosition()))
                    .put("overlayFont", StreamSettings.OVERLAY_FONTS.get(fontSpinner.getSelectedItemPosition()))
                    .put("overlayBold", boldBox.isChecked())
                    .put("overlayItalic", italicBox.isChecked())
                    .put("overlaySize", sizeBar.getProgress() + 1)
                    .put("overlayColor", color);
            apply(patch);
            toast("Overlay applied");
        } catch (Exception e) {
            toast(e.getMessage());
        }
    }

    private void apply(JSONObject patch) throws Exception {
        StreamService svc = StreamService.instance();
        if (svc != null) svc.applySettings(patch.toString());
        else AppPrefs.updateStored(this, patch, cams);
    }

    private void saveServer() {
        int http;
        int rtsp;
        try {
            http = Integer.parseInt(httpPortEdit.getText().toString().trim());
            rtsp = Integer.parseInt(rtspPortEdit.getText().toString().trim());
        } catch (NumberFormatException e) {
            toast("Invalid port");
            return;
        }
        if (http < 1024 || http > 65535 || rtsp < 1024 || rtsp > 65535 || http == rtsp) {
            toast("Ports must be different and between 1024 and 65535");
            return;
        }
        AppPrefs.saveServer(this, http, rtsp, userEdit.getText().toString().trim(),
                passEdit.getText().toString());
        if (StreamService.isRunning()) {
            StreamService.stop(this);
            StreamService.start(this); // restart so the new ports / credentials take effect
        }
        toast("Saved");
    }

    private void requestBatteryExemption() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
            toast("Already exempt from battery optimization");
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    // ------------------------------------------------------------------ name

    private void applyTitle() {
        try {
            apply(new JSONObject().put("title", titleEdit.getText().toString()));
            toast("Name applied");
        } catch (Exception e) {
            toast(e.getMessage());
        }
    }

    // ------------------------------------------------------------------ timelapse

    /** One group of overlay controls (enable, optional text, optional time format, position, font, color, size). */
    private final class OvGroup {
        final String[] keys; // enable, text, format, pos, font, bold, italic, color, size
        CheckBox enable;
        EditText text;
        Spinner format;
        Spinner pos;
        Spinner font;
        CheckBox bold;
        CheckBox italic;
        SeekBar size;
        TextView sizeLabel;
        EditText color;

        OvGroup(String[] keys) {
            this.keys = keys;
        }

        void build(LinearLayout root, String enableLabel, boolean withText, boolean withFormat) {
            enable = new CheckBox(MainActivity.this);
            enable.setText(enableLabel);
            root.addView(enable);
            if (withText) text = edit(root, "Custom text", InputType.TYPE_CLASS_TEXT);
            if (withFormat) {
                label(root, "Format");
                format = spinner(root);
                format.setAdapter(adapter(new String[]{"Date + time", "Time only", "Date only"}));
            }
            label(root, "Position");
            pos = spinner(root);
            pos.setAdapter(adapter(POSITION_LABELS));
            label(root, "Font");
            font = spinner(root);
            font.setAdapter(adapter(StreamSettings.OVERLAY_FONTS.toArray(new String[0])));
            LinearLayout style = row(root);
            bold = new CheckBox(MainActivity.this);
            bold.setText("Bold");
            italic = new CheckBox(MainActivity.this);
            italic.setText("Italic");
            style.addView(bold);
            style.addView(italic);
            sizeLabel = label(root, "Size");
            size = new SeekBar(MainActivity.this);
            size.setMax(19);
            size.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                    sizeLabel.setText("Size: " + (progress + 1) + " % of frame height");
                }

                @Override
                public void onStartTrackingTouch(SeekBar s) {
                }

                @Override
                public void onStopTrackingTouch(SeekBar s) {
                }
            });
            root.addView(size);
            label(root, "Color");
            color = edit(root, "#RRGGBB", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
            LinearLayout colors = row(root);
            for (final String hex : QUICK_COLORS) {
                Button b = new Button(MainActivity.this);
                b.setBackgroundColor(Color.parseColor(hex));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(36), dp(36));
                lp.setMargins(dp(2), dp(4), dp(2), dp(4));
                b.setLayoutParams(lp);
                b.setOnClickListener(v -> color.setText(hex));
                colors.addView(b);
            }
        }

        void fill(JSONObject c) {
            enable.setChecked(c.optBoolean(keys[0]));
            if (text != null) text.setText(c.optString(keys[1]));
            if (format != null) {
                for (int i = 0; i < TIME_FORMATS.length; i++) {
                    if (TIME_FORMATS[i].equals(c.optString(keys[2]))) format.setSelection(i);
                }
            }
            pos.setSelection(Math.max(0, StreamSettings.OVERLAY_POSITIONS.indexOf(c.optString(keys[3]))));
            font.setSelection(Math.max(0, StreamSettings.OVERLAY_FONTS.indexOf(c.optString(keys[4]))));
            bold.setChecked(c.optBoolean(keys[5]));
            italic.setChecked(c.optBoolean(keys[6]));
            size.setProgress(c.optInt(keys[8], 3) - 1);
            sizeLabel.setText("Size: " + c.optInt(keys[8], 3) + " % of frame height");
            color.setText(c.optString(keys[7]).toUpperCase());
        }

        void putInto(JSONObject o) throws Exception {
            String c = color.getText().toString().trim();
            if (!HEX.matcher(c).matches()) throw new IllegalArgumentException("Color must look like #RRGGBB");
            o.put(keys[0], enable.isChecked());
            if (text != null) o.put(keys[1], text.getText().toString());
            if (format != null) o.put(keys[2], TIME_FORMATS[Math.max(0, format.getSelectedItemPosition())]);
            o.put(keys[3], StreamSettings.OVERLAY_POSITIONS.get(pos.getSelectedItemPosition()));
            o.put(keys[4], StreamSettings.OVERLAY_FONTS.get(font.getSelectedItemPosition()));
            o.put(keys[5], bold.isChecked());
            o.put(keys[6], italic.isChecked());
            o.put(keys[7], c);
            o.put(keys[8], size.getProgress() + 1);
        }
    }

    private void buildTimelapseUi(LinearLayout root) {
        header(root, "Timelapse");
        tlStatus = text(root, "", 14, false);
        tlToggle = button(root, "Start timelapse", v -> toggleTimelapse());
        label(root, "Interval between images (seconds)");
        tlInterval = edit(root, "10", InputType.TYPE_CLASS_NUMBER);
        LinearLayout saveRow = row(root);
        tlImages = new CheckBox(this);
        tlImages.setText("Save images");
        tlVideo = new CheckBox(this);
        tlVideo.setText("Create video");
        saveRow.addView(tlImages);
        saveRow.addView(tlVideo);
        label(root, "Video frame rate (fps)");
        tlFps = edit(root, "25", InputType.TYPE_CLASS_NUMBER);
        text(root, "Every start creates a new session. Images are the safest choice: an MP4 is only finished "
                + "when the timelapse is stopped. Sessions are listed, downloaded, renamed and deleted in the web "
                + "interface.", 12, false);

        TextView h1 = header(root, "Timelapse: custom text");
        h1.setTextSize(16);
        tlTextGroup = new OvGroup(new String[]{"overlay", "overlayText", null, "overlayPos", "overlayFont",
                "overlayBold", "overlayItalic", "overlayColor", "overlaySize"});
        tlTextGroup.build(root, "Show custom text", true, false);

        TextView h2 = header(root, "Timelapse: date / time");
        h2.setTextSize(16);
        tlTimeGroup = new OvGroup(new String[]{"timeOverlay", null, "timeFormat", "timePos", "timeFont",
                "timeBold", "timeItalic", "timeColor", "timeSize"});
        tlTimeGroup.build(root, "Show date / time", false, true);

        button(root, "Save timelapse settings", v -> saveTimelapse());
    }

    private void fillTimelapse() {
        JSONObject c = AppPrefs.timelapseConfig(this).toJson();
        tlInterval.setText(String.valueOf(c.optInt("intervalSec")));
        tlImages.setChecked(c.optBoolean("images"));
        tlVideo.setChecked(c.optBoolean("video"));
        tlFps.setText(String.valueOf(c.optInt("videoFps")));
        tlTextGroup.fill(c);
        tlTimeGroup.fill(c);
    }

    private JSONObject timelapseForm() throws Exception {
        JSONObject o = new JSONObject()
                .put("intervalSec", Integer.parseInt(tlInterval.getText().toString().trim()))
                .put("images", tlImages.isChecked())
                .put("video", tlVideo.isChecked())
                .put("videoFps", Integer.parseInt(tlFps.getText().toString().trim()));
        tlTextGroup.putInto(o);
        tlTimeGroup.putInto(o);
        return o;
    }

    /** Applies a timelapse action: through the running service, or via stored settings if it is not running. */
    private void timelapseAction(String action, JSONObject form) throws Exception {
        StreamService svc = StreamService.instance();
        JSONObject req = form == null ? new JSONObject() : form;
        req.put("action", action);
        if (svc != null) {
            svc.timelapseAction(req.toString());
            return;
        }
        TimelapseConfig cfg = AppPrefs.timelapseConfig(this);
        if (form != null) cfg.merge(form);
        AppPrefs.saveTimelapseConfig(this, cfg);
        if (action.equals("start")) {
            AppPrefs.setTimelapseActive(this, true);
            StreamService.start(this); // the service begins the session as soon as the camera is up
        } else if (action.equals("stop")) {
            AppPrefs.setTimelapseActive(this, false);
        }
    }

    private void saveTimelapse() {
        try {
            timelapseAction("config", timelapseForm());
            toast("Timelapse settings saved");
        } catch (NumberFormatException e) {
            toast("Enter whole numbers for interval and fps");
        } catch (Exception e) {
            toast(e.getMessage());
        }
    }

    private void toggleTimelapse() {
        try {
            if (AppPrefs.timelapseActive(this)) {
                timelapseAction("stop", null);
            } else {
                timelapseAction("start", timelapseForm());
            }
        } catch (NumberFormatException e) {
            toast("Enter whole numbers for interval and fps");
        } catch (Exception e) {
            toast(e.getMessage());
        }
    }

    private static String fmtBytes(long b) {
        if (b >= 1L << 30) return String.format(java.util.Locale.US, "%.2f GB", b / (double) (1L << 30));
        if (b >= 1L << 20) return String.format(java.util.Locale.US, "%.1f MB", b / (double) (1L << 20));
        return (b / 1024) + " KB";
    }

    private void refreshTimelapseStatus() {
        boolean active = AppPrefs.timelapseActive(this);
        tlToggle.setText(active ? "Stop timelapse" : "Start timelapse");
        StreamService svc = StreamService.instance();
        StringBuilder sb = new StringBuilder();
        if (svc != null) {
            try {
                JSONObject t = new JSONObject(svc.timelapseJson());
                if (t.optBoolean("active")) {
                    sb.append("Recording ").append(t.optString("session")).append(" - ")
                            .append(t.optLong("frames")).append(" frames");
                } else {
                    sb.append(active ? "Starting..." : "Idle");
                    if (!t.optString("error").isEmpty()) sb.append(" (").append(t.optString("error")).append(")");
                }
                sb.append("\nFree space: ").append(fmtBytes(t.optLong("freeBytes")))
                        .append("  |  timelapses use ").append(fmtBytes(t.optLong("usedBytes")))
                        .append("\n").append(t.optString("path"));
            } catch (Exception e) {
                sb.append("Idle");
            }
        } else {
            sb.append(active ? "Waiting for the service to start..." : "Idle");
        }
        tlStatus.setText(sb.toString());
    }

    // ------------------------------------------------------------------ motion detection

    private void buildMotionUi(LinearLayout root) {
        motionCams = cams;
        header(root, "Motion detection");
        text(root, "Every camera has its own settings. A second camera can run in the background for motion "
                + "detection only, if the phone supports using both cameras at once (many Android 9 phones do not). "
                + "Clips, the log and more options are in the web interface.", 12, false);
        label(root, "Camera");
        mCamera = spinner(root);
        List<String> names = new ArrayList<>();
        for (CameraCaps c : motionCams) names.add(c.facingName() + " (" + c.id + ")");
        mCamera.setAdapter(adapter(names.toArray(new String[0])));
        mCamera.setOnItemSelectedListener(new SimpleSelection() {
            @Override
            void onSelected(int pos) {
                if (!updating && pos >= 0 && pos < motionCams.size()) {
                    motionCamId = motionCams.get(pos).id;
                    fillMotion(true);
                }
            }
        });
        mEnabled = new CheckBox(this);
        mEnabled.setText("Detect motion with this camera");
        root.addView(mEnabled);
        mSensLabel = label(root, "Sensitivity");
        mSens = new SeekBar(this);
        mSens.setMax(9);
        mSens.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                mSensLabel.setText("Sensitivity: " + (p + 1) + " / 10");
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
        root.addView(mSens);
        label(root, "Minimum changed area (% of the picture)");
        mArea = edit(root, "2", InputType.TYPE_CLASS_NUMBER);
        label(root, "Pause between events (seconds)");
        mCooldown = edit(root, "60", InputType.TYPE_CLASS_NUMBER);

        TextView h1 = header(root, "Motion: SMS");
        h1.setTextSize(16);
        mSmsOn = new CheckBox(this);
        mSmsOn.setText("Send an SMS");
        root.addView(mSmsOn);
        mSmsNumber = edit(root, "Phone number, e.g. +49 170 1234567", InputType.TYPE_CLASS_PHONE);
        mSmsText = edit(root, "Text ({title} {camera} {time} {date} {datetime})", InputType.TYPE_CLASS_TEXT);
        mSmsMax = edit(root, "Max. SMS per period (0 = unlimited)", InputType.TYPE_CLASS_NUMBER);
        mSmsWin = edit(root, "Period in minutes", InputType.TYPE_CLASS_NUMBER);
        button(root, "Send test SMS", v -> sendTestSms());

        TextView h2 = header(root, "Motion: call a URL");
        h2.setTextSize(16);
        mUrlOn = new CheckBox(this);
        mUrlOn.setText("Call a URL");
        root.addView(mUrlOn);
        mUrl = edit(root, "https://example.org/hook?cam={camera}", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        mUrlMethod = spinner(root);
        mUrlMethod.setAdapter(adapter(new String[]{"GET", "POST"}));
        mUrlMax = edit(root, "Max. calls per period (0 = unlimited)", InputType.TYPE_CLASS_NUMBER);
        mUrlWin = edit(root, "Period in minutes", InputType.TYPE_CLASS_NUMBER);
        button(root, "Call URL now", v -> motionTest("testurl"));

        TextView h3 = header(root, "Motion: save video");
        h3.setTextSize(16);
        mClipOn = new CheckBox(this);
        mClipOn.setText("Save a video clip");
        root.addView(mClipOn);
        mClipPre = edit(root, "Seconds before the motion (0-10)", InputType.TYPE_CLASS_NUMBER);
        mClipLen = edit(root, "Clip length in seconds (5-600)", InputType.TYPE_CLASS_NUMBER);

        TextView h4 = header(root, "Motion: save timelapse");
        h4.setTextSize(16);
        mTlOn = new CheckBox(this);
        mTlOn.setText("Start a timelapse after motion");
        root.addView(mTlOn);
        mTlInt = edit(root, "Interval in seconds", InputType.TYPE_CLASS_NUMBER);
        mTlDur = edit(root, "Duration in minutes", InputType.TYPE_CLASS_NUMBER);

        button(root, "Save motion settings", v -> saveMotion());
        button(root, "Simulate motion", v -> motionTest("simulate"));
        mStatus = text(root, "", 13, false);

        TextView h5 = header(root, "Motion: second camera");
        h5.setTextSize(16);
        mSecondary = spinner(root);
        mSecState = text(root, "", 13, false);
        button(root, "Try the second camera again", v -> {
            try {
                motionRequest(new JSONObject().put("action", "retrysecondary"));
            } catch (Exception e) {
                toast(e.getMessage());
            }
        });

        TextView h6 = header(root, "Motion: log");
        h6.setTextSize(16);
        mLogView = text(root, "", 11, false);
        mLogView.setTypeface(android.graphics.Typeface.MONOSPACE);
        button(root, "Clear log", v -> {
            try {
                motionRequest(new JSONObject().put("action", "clearlog"));
            } catch (Exception e) {
                toast(e.getMessage());
            }
        });
    }

    private void fillMotion(boolean cameraChanged) {
        if (motionCams.isEmpty()) return;
        boolean was = updating;
        updating = true;
        try {
            if (motionCamId.isEmpty() || !hasMotionCam(motionCamId)) {
                StreamSettings s = currentSettings();
                motionCamId = s.cameraId;
                if (!hasMotionCam(motionCamId)) motionCamId = motionCams.get(0).id;
            }
            for (int i = 0; i < motionCams.size(); i++) if (motionCams.get(i).id.equals(motionCamId)) mCamera.setSelection(i);
            JSONObject c = AppPrefs.motionConfig(this, motionCamId).toJson();
            mEnabled.setChecked(c.optBoolean("enabled"));
            mSens.setProgress(c.optInt("sensitivity", 5) - 1);
            mSensLabel.setText("Sensitivity: " + c.optInt("sensitivity", 5) + " / 10");
            mArea.setText(String.valueOf(c.optInt("minAreaPercent")));
            mCooldown.setText(String.valueOf(c.optInt("cooldownSec")));
            mSmsOn.setChecked(c.optBoolean("smsEnabled"));
            mSmsNumber.setText(c.optString("smsNumber"));
            mSmsText.setText(c.optString("smsText"));
            mSmsMax.setText(String.valueOf(c.optInt("smsMaxCount")));
            mSmsWin.setText(String.valueOf(c.optInt("smsWindowMin")));
            mUrlOn.setChecked(c.optBoolean("urlEnabled"));
            mUrl.setText(c.optString("url"));
            mUrlMethod.setSelection("POST".equals(c.optString("urlMethod")) ? 1 : 0);
            mUrlMax.setText(String.valueOf(c.optInt("urlMaxCount")));
            mUrlWin.setText(String.valueOf(c.optInt("urlWindowMin")));
            mClipOn.setChecked(c.optBoolean("clipEnabled"));
            mClipPre.setText(String.valueOf(c.optInt("clipPreSec")));
            mClipLen.setText(String.valueOf(c.optInt("clipSeconds")));
            mTlOn.setChecked(c.optBoolean("tlEnabled"));
            mTlInt.setText(String.valueOf(c.optInt("tlIntervalSec")));
            mTlDur.setText(String.valueOf(c.optInt("tlDurationMin")));

            if (!cameraChanged) {
                List<String> items = new ArrayList<>();
                items.add("Off");
                String want = AppPrefs.motionSecondary(this);
                int sel = 0;
                StreamSettings s = currentSettings();
                final List<String> ids = new ArrayList<>();
                ids.add("");
                for (CameraCaps cc : motionCams) {
                    if (cc.id.equals(s.cameraId)) continue;
                    if (cc.id.equals(want)) sel = ids.size();
                    ids.add(cc.id);
                    items.add(cc.facingName() + " (" + cc.id + ")");
                }
                mSecondary.setAdapter(adapter(items.toArray(new String[0])));
                mSecondary.setSelection(sel);
                mSecondary.setTag(ids);
                mSecondary.setOnItemSelectedListener(new SimpleSelection() {
                    @Override
                    void onSelected(int pos) {
                        if (updating || pos < 0 || pos >= ids.size()) return;
                        try {
                            motionRequest(new JSONObject().put("action", "secondary").put("camera", ids.get(pos)));
                        } catch (Exception e) {
                            toast(e.getMessage());
                        }
                    }
                });
            }
        } finally {
            updating = was;
        }
    }

    private boolean hasMotionCam(String id) {
        for (CameraCaps c : motionCams) if (c.id.equals(id)) return true;
        return false;
    }

    private JSONObject motionForm() throws Exception {
        return new JSONObject()
                .put("enabled", mEnabled.isChecked())
                .put("sensitivity", mSens.getProgress() + 1)
                .put("minAreaPercent", Integer.parseInt(mArea.getText().toString().trim()))
                .put("cooldownSec", Integer.parseInt(mCooldown.getText().toString().trim()))
                .put("smsEnabled", mSmsOn.isChecked())
                .put("smsNumber", mSmsNumber.getText().toString().trim())
                .put("smsText", mSmsText.getText().toString())
                .put("smsMaxCount", Integer.parseInt(mSmsMax.getText().toString().trim()))
                .put("smsWindowMin", Integer.parseInt(mSmsWin.getText().toString().trim()))
                .put("urlEnabled", mUrlOn.isChecked())
                .put("url", mUrl.getText().toString().trim())
                .put("urlMethod", mUrlMethod.getSelectedItemPosition() == 1 ? "POST" : "GET")
                .put("urlMaxCount", Integer.parseInt(mUrlMax.getText().toString().trim()))
                .put("urlWindowMin", Integer.parseInt(mUrlWin.getText().toString().trim()))
                .put("clipEnabled", mClipOn.isChecked())
                .put("clipPreSec", Integer.parseInt(mClipPre.getText().toString().trim()))
                .put("clipSeconds", Integer.parseInt(mClipLen.getText().toString().trim()))
                .put("tlEnabled", mTlOn.isChecked())
                .put("tlIntervalSec", Integer.parseInt(mTlInt.getText().toString().trim()))
                .put("tlDurationMin", Integer.parseInt(mTlDur.getText().toString().trim()));
    }

    /** Runs a motion action through the service, or - while it is not running - against the saved settings. */
    private String motionRequest(JSONObject req) throws Exception {
        StreamService svc = StreamService.instance();
        String action = req.getString("action");
        if (svc != null) {
            JSONObject r = new JSONObject(svc.motionAction(req.toString()));
            return r.optString("result");
        }
        switch (action) {
            case "config": {
                MotionConfig cfg = AppPrefs.motionConfig(this, req.getString("camera"));
                cfg.merge(req);
                AppPrefs.saveMotionConfig(this, req.getString("camera"), cfg);
                return "";
            }
            case "secondary":
                AppPrefs.setMotionSecondary(this, req.getString("camera"));
                return "";
            case "clearlog":
                new MotionLog(new File(MotionStore.defaultDir(this), "motion.log"), 256 * 1024).clear();
                return "";
            case "retrysecondary":
                return "";
            default:
                return "Start streaming first (the camera has to be running)";
        }
    }

    private void saveMotion() {
        try {
            JSONObject req = motionForm().put("action", "config").put("camera", motionCamId);
            motionRequest(req);
            toast("Motion settings saved");
        } catch (NumberFormatException e) {
            toast("Please fill in all numbers");
        } catch (Exception e) {
            toast(e.getMessage());
        }
    }

    private void motionTest(String action) {
        try {
            motionRequest(motionForm().put("action", "config").put("camera", motionCamId));
            String r = motionRequest(new JSONObject().put("action", action).put("camera", motionCamId));
            toast(r.isEmpty() ? "Done" : r);
        } catch (NumberFormatException e) {
            toast("Please fill in all numbers");
        } catch (Exception e) {
            toast(e.getMessage());
        }
    }

    private void sendTestSms() {
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.SEND_SMS}, REQ_SMS);
            return;
        }
        motionTest("testsms");
    }

    private void refreshMotionStatus() {
        StreamService svc = StreamService.instance();
        StringBuilder sb = new StringBuilder();
        if (svc != null) {
            try {
                JSONObject m = new JSONObject(svc.motionJson());
                mSecState.setText("State: " + m.optString("secondaryState"));
                org.json.JSONArray arr = m.optJSONArray("cameras");
                for (int i = 0; arr != null && i < arr.length(); i++) {
                    JSONObject cam = arr.getJSONObject(i);
                    JSONObject st = cam.optJSONObject("status");
                    if (st == null) continue;
                    sb.append(cam.optString("facing")).append(": ").append(st.optBoolean("enabled") ? "watching" : "off")
                            .append(", ").append(st.optInt("events")).append(" events");
                    if (st.optBoolean("recordingClip")) sb.append(", recording clip");
                    sb.append("\n");
                }
            } catch (Exception e) {
                sb.append("");
            }
        } else {
            mSecState.setText("Start streaming to use motion detection");
        }
        mStatus.setText(sb.toString().trim());
        String log = new MotionLog(new File(MotionStore.defaultDir(this), "motion.log"), 256 * 1024).read(1500);
        mLogView.setText(log.isEmpty() ? "(log is empty)" : log);
    }

    // ------------------------------------------------------------------ https / certificate

    private void buildHttpsUi(LinearLayout root) {
        header(root, "HTTPS (Let's Encrypt via All-Inkl KAS)");
        text(root, "The certificate is requested with a DNS challenge through the All-Inkl KAS API, so the phone "
                + "does not have to be reachable from the internet. Point a DNS name at the phone's LAN address "
                + "and open the stream via that name.", 12, false);
        httpsSwitch = new Switch(this);
        httpsSwitch.setText("Enable HTTPS");
        root.addView(httpsSwitch);
        httpsPortEdit = edit(root, "HTTPS port (default 8443)", InputType.TYPE_CLASS_NUMBER);
        domainEdit = edit(root, "Domain name, e.g. cam1.example.com", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        kasUserEdit = edit(root, "All-Inkl KAS login", InputType.TYPE_CLASS_TEXT);
        kasPassEdit = edit(root, "KAS password", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        emailEdit = edit(root, "E-mail for expiry notices (optional)", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        dnsWaitEdit = edit(root, "Seconds to wait for DNS propagation (default 90)", InputType.TYPE_CLASS_NUMBER);
        stagingBox = new CheckBox(this);
        stagingBox.setText("Use Let's Encrypt staging (test, browsers will not trust it)");
        root.addView(stagingBox);
        renewSwitch = new Switch(this);
        renewSwitch.setText("Renew automatically");
        root.addView(renewSwitch);
        forgetBox = new CheckBox(this);
        forgetBox.setText("Delete the KAS password after the certificate was issued (renewals then need it again)");
        root.addView(forgetBox);
        httpsOnlySwitch = new Switch(this);
        httpsOnlySwitch.setText("HTTPS only: turn plain HTTP off while a working certificate is installed");
        root.addView(httpsOnlySwitch);
        button(root, "Save HTTPS settings", v -> saveHttps());
        certButton = button(root, "Request / renew certificate", v -> requestCertificate());
        certStatus = text(root, "", 13, false);
        certStatus.setTextIsSelectable(true);
    }

    private void fillHttps() {
        httpsSwitch.setChecked(AppPrefs.httpsEnabled(this));
        httpsOnlySwitch.setChecked(AppPrefs.httpsOnly(this));
        renewSwitch.setChecked(AppPrefs.certAutoRenew(this));
        stagingBox.setChecked(AppPrefs.acmeStaging(this));
        forgetBox.setChecked(AppPrefs.kasForgetPassword(this));
        httpsPortEdit.setText(String.valueOf(AppPrefs.httpsPort(this)));
        domainEdit.setText(AppPrefs.certDomain(this));
        kasUserEdit.setText(AppPrefs.kasUser(this));
        kasPassEdit.setText(""); // never shown again; empty = keep the saved one
        kasPassEdit.setHint(AppPrefs.hasKasPassword(this) ? "KAS password saved (encrypted) - leave empty to keep"
                : "KAS password");
        emailEdit.setText(AppPrefs.acmeEmail(this));
        dnsWaitEdit.setText(String.valueOf(AppPrefs.dnsWaitSeconds(this)));
    }

    private boolean saveHttpsPrefs() {
        int port;
        int wait;
        try {
            port = Integer.parseInt(httpsPortEdit.getText().toString().trim());
            wait = Integer.parseInt(dnsWaitEdit.getText().toString().trim());
        } catch (NumberFormatException e) {
            toast("Port and DNS wait must be numbers");
            return false;
        }
        if (port < 1024 || port > 65535 || port == AppPrefs.httpPort(this) || port == AppPrefs.rtspPort(this)) {
            toast("HTTPS port must be 1024-65535 and differ from the HTTP and RTSP ports");
            return false;
        }
        AppPrefs.saveHttps(this, httpsSwitch.isChecked(), httpsOnlySwitch.isChecked(), port,
                domainEdit.getText().toString().trim().toLowerCase(java.util.Locale.ROOT),
                kasUserEdit.getText().toString().trim(),
                emailEdit.getText().toString().trim(), stagingBox.isChecked(), renewSwitch.isChecked(),
                Math.max(20, Math.min(600, wait)), forgetBox.isChecked());
        String password = kasPassEdit.getText().toString();
        if (!password.isEmpty()) {
            try {
                AppPrefs.setKasPassword(this, password); // encrypted with the Android Keystore
                kasPassEdit.setText("");
                kasPassEdit.setHint("KAS password saved (encrypted) - leave empty to keep");
            } catch (Exception e) {
                toast("Could not store the password securely: " + e.getMessage());
                return false;
            }
        }
        return true;
    }

    private void saveHttps() {
        if (!saveHttpsPrefs()) return;
        StreamService svc = StreamService.instance();
        if (svc != null) svc.reloadWebServers();
        toast("Saved");
    }

    private void requestCertificate() {
        if (!saveHttpsPrefs()) return;
        if (CertManager.isBusy()) {
            toast("A certificate request is already running");
            return;
        }
        CertManager.requestAsync(this, null);
        toast("Requesting certificate - this takes a couple of minutes");
    }

    private void refreshCertStatus() {
        StringBuilder sb = new StringBuilder();
        CertManager.Info info = CertManager.info(this);
        if (info == null) {
            sb.append("No certificate installed");
        } else {
            sb.append("Certificate: ").append(info.names.isEmpty() ? info.subject : info.names.get(0))
                    .append("\nIssuer: ").append(info.issuer)
                    .append("\nValid until: ").append(info.notAfter);
            sb.append(CertManager.hasUsableCertificate(this) ? "" : "\n(not usable: expired or wrong domain)");
        }
        if (info != null && AppPrefs.httpsEnabled(this) && !AppPrefs.hasKasPassword(this) && CertManager.needsRenewal(this)) {
            sb.append("\nRenewal is due: enter the KAS password and press \"Request / renew certificate\"");
        }
        String last = AppPrefs.certLastResult(this);
        if (!last.isEmpty()) sb.append("\nLast result: ").append(last);
        if (CertManager.isBusy()) {
            sb.append("\n--- working ---");
            for (String l : CertManager.logLines()) sb.append("\n").append(l);
        }
        certButton.setEnabled(!CertManager.isBusy());
        certStatus.setText(sb.toString());
    }

    private void toast(String m) {
        Toast.makeText(this, m, Toast.LENGTH_SHORT).show();
    }
}
