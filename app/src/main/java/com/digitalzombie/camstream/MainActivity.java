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

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Control panel: start/stop, camera, resolution, fps, overlay and server options. */
public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 10;
    private static final String[] POSITION_LABELS = {"Top left", "Top center", "Top right", "Middle left",
            "Center", "Middle right", "Bottom left", "Bottom center", "Bottom right"};
    private static final String[] QUICK_COLORS = {"#FFFFFF", "#000000", "#FF0000", "#00C853", "#2979FF",
            "#FFEB3B", "#00E5FF", "#FF9100"};
    private static final int[] ROTATIONS = {0, 90, 180, 270};
    private static final Pattern HEX = Pattern.compile("#[0-9a-fA-F]{6}");

    private final Handler ui = new Handler(android.os.Looper.getMainLooper());
    private boolean updating;
    private List<CameraCaps> cams = new ArrayList<>();
    private CameraCaps cam;

    private TextView statusText;
    private TextView urlText;
    private Button toggleButton;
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
        toggleButton = button(root, "Start streaming", v -> toggleStreaming());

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
                    sb.append(st.optBoolean("streaming") ? "Streaming" : "Starting...");
                    if (st.optBoolean("streaming")) {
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
            toggleButton.setText(enabled ? "Stop streaming" : "Start streaming");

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

    private void toast(String m) {
        Toast.makeText(this, m, Toast.LENGTH_SHORT).show();
    }
}
