package com.tookus.beatspassthrough;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.net.Uri;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final int BG = 0xFF0B0B0F;
    private static final int CARD = 0xFF17171F;
    private static final int STROKE = 0xFF33333F;
    private static final int ACCENT = 0xFF2EE66B;
    private static final int RED = 0xFFE63B3B;
    private static final int TEXT = 0xFFF2F2F5;
    private static final int MUTED = 0xFF9A9AA6;

    private static final String[] PRESET_NAMES = {"Conversation", "Room", "Outdoors"};
    private static final float[] PRESET_GAIN = {1.4f, 1.0f, 0.8f};
    private static final String[] PRESET_HINT = {
            "Clearest voices — best for talking",
            "Whole room, natural level",
            "Wind and rumble cut down"};

    private Button toggleBtn;
    private final Button[] presetBtns = new Button[3];
    private final Button[] micBtns = new Button[2];
    private TextView statusText, detailText, gainText, presetHint, guideCard, batteryText, micHint;
    private Switch saverSwitch;
    private Switch enhancedSwitch;
    private Switch quietSwitch;
    private TextView enhancedText;
    private Switch autoUpdateSwitch;
    private TextView updateText;
    private Button updateBtn;
    private String pendingInstallPath;
    private boolean updateChecking;
    private String lastStatus = "", lastDetail = "", lastToggle = "";
    private boolean lastOn = false;
    private String cachedBt = null;
    private long cachedBtAt = 0;
    private SeekBar gainBar;
    private MeterView meter;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            refresh();
            // Battery Saver: wake the UI once a second, not 3x/sec.
            handler.postDelayed(this, PassthroughService.batterySaver ? 1000 : 300);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("beats", MODE_PRIVATE);
        PassthroughService.gain = prefs.getFloat("gain", PRESET_GAIN[0]);
        PassthroughService.preset = prefs.getInt("preset", 0); // Conversation default
        PassthroughService.batterySaver = prefs.getBoolean("battery_saver", true);
        PassthroughService.micMode = prefs.getInt("mic_mode", 0); // Phone mic default
        PassthroughService.enhanced = prefs.getBoolean("enhanced", true);
        PassthroughService.quietAutoStop = prefs.getBoolean("quiet_auto_stop", true);
        PassthroughService.lowLatency = prefs.getBoolean("low_latency", true);
        // v1.10 static fix: Dual mic caused static on real hardware
        // (second capture fighting the Bluetooth call link). Force it
        // OFF once on upgrade; user can re-enable it manually.
        if (!prefs.getBoolean("dual_mic_reset_v110", false)) {
            prefs.edit().putBoolean("dual_mic", false)
                    .putBoolean("dual_mic_reset_v110", true).apply();
        }
        PassthroughService.dualMic = prefs.getBoolean("dual_mic", false);
        buildUi();
        if (prefs.getBoolean("auto_update", true)) {
            handler.postDelayed(() -> checkForUpdates(false),
                    UpdateProtocol.AUTO_CHECK_DELAY_MS);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(poll);
        if (pendingInstallPath != null && canInstallPackages()) {
            String path = pendingInstallPath;
            pendingInstallPath = null;
            installApk(new File(path));
        }
    }
    @Override protected void onPause() { super.onPause(); handler.removeCallbacks(poll); }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private GradientDrawable rounded(int color, int radiusDp, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) d.setStroke(dp(1), strokeColor);
        return d;
    }

    private TextView text(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(CARD, 18, STROKE));
        c.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        c.setLayoutParams(lp);
        return c;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(22), dp(28), dp(22), dp(28));
        scroll.addView(root);

        root.addView(text("SurroundMe", 30, TEXT, true));
        TextView sub = text("Hear the surroundings around you, in any situation and environment", 15, MUTED, false);
        sub.setPadding(0, dp(4), 0, dp(18));
        root.addView(sub);

        // First-run 3-step guide (dismissible, remembered).
        if (!prefs.getBoolean("guide_done", false)) {
            LinearLayout guide = card();
            guide.addView(text("Getting started", 18, TEXT, true));
            TextView steps = text(
                    "1. Connect your Bluetooth headphones — Beats, AirPods, Sony, Bose, any with a mic.\n"
                    + "2. If they have noise cancelling (ANC), turn it OFF — "
                    + "on Beats, double-press the power button until you hear the tone.\n"
                    + "3. Pick Headphone mic or Phone mic below, then tap the "
                    + "big green button.\n\n"
                    + "Phone mic sounds clearer with music. Headphone mic hears "
                    + "from your ears, but music pauses.",
                    15, MUTED, false);
            steps.setPadding(0, dp(8), 0, dp(12));
            steps.setLineSpacing(0, 1.3f);
            guide.addView(steps);
            Button got = new Button(this);
            got.setText("Got it");
            got.setAllCaps(false);
            got.setTextSize(16);
            got.setTextColor(Color.BLACK);
            got.setBackground(rounded(ACCENT, 14, 0));
            got.setOnClickListener(v -> {
                prefs.edit().putBoolean("guide_done", true).apply();
                guide.setVisibility(View.GONE);
            });
            guide.addView(got);
            root.addView(guide);
        }

        toggleBtn = new Button(this);
        toggleBtn.setTextSize(23);
        toggleBtn.setTypeface(Typeface.DEFAULT_BOLD);
        toggleBtn.setTextColor(Color.BLACK);
        toggleBtn.setAllCaps(false);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(88));
        tp.bottomMargin = dp(14);
        toggleBtn.setLayoutParams(tp);
        toggleBtn.setOnClickListener(v -> toggle());
        root.addView(toggleBtn);

        LinearLayout statusCard = card();
        statusText = text("", 18, TEXT, true);
        statusCard.addView(statusText);
        detailText = text("", 14, MUTED, false);
        detailText.setPadding(0, dp(4), 0, dp(10));
        statusCard.addView(detailText);
        meter = new MeterView(this);
        meter.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(18)));
        statusCard.addView(meter);
        root.addView(statusCard);

        LinearLayout micCard = card();
        LinearLayout micTitleRow = new LinearLayout(this);
        micTitleRow.setOrientation(LinearLayout.HORIZONTAL);
        micTitleRow.setGravity(Gravity.CENTER_VERTICAL);
        IconView micIcon = new IconView(this, IconView.HEADPHONES);
        micIcon.setLayoutParams(new LinearLayout.LayoutParams(dp(26), dp(26)));
        micTitleRow.addView(micIcon);
        TextView micTitle = text("  Where should it listen from?", 17, TEXT, true);
        micTitleRow.addView(micTitle);
        micCard.addView(micTitleRow);
        LinearLayout micRow = new LinearLayout(this);
        micRow.setOrientation(LinearLayout.HORIZONTAL);
        micRow.setPadding(0, dp(12), 0, dp(8));
        String[] micNames = {"Headphone mic", "Phone mic"};
        for (int i = 0; i < 2; i++) {
            final int mode = i == 0 ? 1 : 0; // Headphone first, one tap away
            Button b = new Button(this);
            b.setAllCaps(false);
            b.setTextSize(16);
            b.setSingleLine(true);
            b.setPadding(dp(4), 0, dp(4), 0);
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(0, dp(60), 1f);
            if (i > 0) bp.leftMargin = dp(8);
            b.setLayoutParams(bp);
            b.setContentDescription(micNames[i]);
            b.setOnClickListener(v -> applyMicMode(mode));
            micBtns[i] = b;
            micRow.addView(b);
        }
        micCard.addView(micRow);
        micHint = text("", 14, MUTED, false);
        micHint.setLineSpacing(0, 1.3f);
        micCard.addView(micHint);
        LinearLayout dualRow = new LinearLayout(this);
        dualRow.setOrientation(LinearLayout.HORIZONTAL);
        dualRow.setGravity(Gravity.CENTER_VERTICAL);
        dualRow.setPadding(0, dp(10), 0, 0);
        TextView dualTitle = text("Dual mic (headphone + phone, optional)", 15, TEXT, false);
        dualTitle.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        dualRow.addView(dualTitle);
        Switch dualSwitch = new Switch(this);
        dualSwitch.setChecked(PassthroughService.dualMic);
        dualSwitch.setContentDescription("Dual mic headphone plus phone");
        dualSwitch.setOnCheckedChangeListener((v, checked) -> {
            PassthroughService.dualMic = checked;
            prefs.edit().putBoolean("dual_mic", checked).apply();
            Toast.makeText(this, checked
                    ? "Dual mic on — phone mic blended in for clearer sound (a bit more battery)"
                    : "Dual mic off — headphone mic only, gentler battery",
                    Toast.LENGTH_LONG).show();
            if (PassthroughService.running) startService(new Intent(this, PassthroughService.class)
                    .setAction(PassthroughService.ACTION_RESTART));
        });
        dualRow.addView(dualSwitch);
        micCard.addView(dualRow);
        TextView dualHint = text("With Headphone mic, also listens through the "
                + "phone mic and blends the two together, lined up in time, "
                + "for clearer voices. Your headphones already combine their "
                + "own mics into one signal before sending it — no app can "
                + "get those separately, so this adds the phone as the second "
                + "ear. Uses a bit more battery; keep the phone uncovered.",
                14, MUTED, false);
        dualHint.setPadding(0, dp(6), 0, 0);
        dualHint.setLineSpacing(0, 1.3f);
        micCard.addView(dualHint);
        root.addView(micCard);

        LinearLayout presetCard = card();
        presetCard.addView(text("What are you listening to?", 17, TEXT, true));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(12), 0, dp(8));
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            Button b = new Button(this);
            b.setText(PRESET_NAMES[i]);
            b.setAllCaps(false);
            b.setTextSize(14);
            b.setSingleLine(true);
            b.setPadding(dp(2), 0, dp(2), 0);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(0, dp(58), 1f);
            if (i > 0) bp.leftMargin = dp(8);
            b.setLayoutParams(bp);
            b.setOnClickListener(v -> applyPreset(idx));
            presetBtns[i] = b;
            row.addView(b);
        }
        presetCard.addView(row);
        presetHint = text("", 14, MUTED, false);
        presetCard.addView(presetHint);
        root.addView(presetCard);

        LinearLayout gainCard = card();
        gainText = text("", 17, TEXT, true);
        gainCard.addView(gainText);
        gainBar = new SeekBar(this);
        gainBar.setMax(300);
        gainBar.setProgress((int) (PassthroughService.gain * 100));
        gainBar.setPadding(0, dp(14), 0, dp(4));
        gainBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                PassthroughService.gain = p / 100f;
                prefs.edit().putFloat("gain", PassthroughService.gain).apply();
                updateGainLabel();
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        gainCard.addView(gainBar);
        TextView gainHint = text("If it squeals, turn this down or move the phone "
                + "away from your ears.", 14, MUTED, false);
        gainCard.addView(gainHint);
        root.addView(gainCard);

        LinearLayout enhancedCard = card();
        LinearLayout enhancedRow = new LinearLayout(this);
        enhancedRow.setOrientation(LinearLayout.HORIZONTAL);
        enhancedRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView enhancedTitle = text("Enhanced sound", 17, TEXT, true);
        enhancedTitle.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        enhancedRow.addView(enhancedTitle);
        enhancedSwitch = new Switch(this);
        enhancedSwitch.setChecked(PassthroughService.enhanced);
        enhancedSwitch.setContentDescription("Enhanced sound");
        enhancedSwitch.setOnCheckedChangeListener((v, checked) -> {
            PassthroughService.enhanced = checked;
            prefs.edit().putBoolean("enhanced", checked).apply();
            updateEnhancedText();
            Toast.makeText(this, checked ? "Enhanced sound on — clearer voices, less noise"
                    : "Enhanced sound off — plain passthrough", Toast.LENGTH_SHORT).show();
        });
        enhancedRow.addView(enhancedSwitch);
        enhancedCard.addView(enhancedRow);
        enhancedText = text("", 14, MUTED, false);
        enhancedText.setPadding(0, dp(8), 0, dp(4));
        enhancedText.setLineSpacing(0, 1.3f);
        enhancedCard.addView(enhancedText);
        LinearLayout quietRow = new LinearLayout(this);
        quietRow.setOrientation(LinearLayout.HORIZONTAL);
        quietRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView quietTitle = text("Stop after 15 min of quiet", 15, TEXT, false);
        quietTitle.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        quietRow.addView(quietTitle);
        quietSwitch = new Switch(this);
        quietSwitch.setChecked(PassthroughService.quietAutoStop);
        quietSwitch.setContentDescription("Stop after 15 minutes of quiet");
        quietSwitch.setOnCheckedChangeListener((v, checked) -> {
            PassthroughService.quietAutoStop = checked;
            prefs.edit().putBoolean("quiet_auto_stop", checked).apply();
        });
        quietRow.addView(quietSwitch);
        enhancedCard.addView(quietRow);
        LinearLayout lowRow = new LinearLayout(this);
        lowRow.setOrientation(LinearLayout.HORIZONTAL);
        lowRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView lowTitle = text("Low delay (both mics)", 15, TEXT, false);
        lowTitle.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        lowRow.addView(lowTitle);
        Switch lowSwitch = new Switch(this);
        lowSwitch.setChecked(PassthroughService.lowLatency);
        lowSwitch.setContentDescription("Low delay both mics");
        lowSwitch.setOnCheckedChangeListener((v, checked) -> {
            PassthroughService.lowLatency = checked;
            prefs.edit().putBoolean("low_latency", checked).apply();
            Toast.makeText(this, checked
                    ? "Low delay on — fastest both mics, uses a bit more battery"
                    : "Low delay off — gentler battery, more delay", Toast.LENGTH_SHORT).show();
            if (PassthroughService.running) startService(new Intent(this, PassthroughService.class)
                    .setAction(PassthroughService.ACTION_RESTART));
        });
        lowRow.addView(lowSwitch);
        enhancedCard.addView(lowRow);
        TextView lowHint = text("On by default for both mics: tiny chunks, "
                + "smallest buffers, lighter cleanup so voices feel in sync. "
                + "Uses a bit more phone + headphone battery — turn off for "
                + "gentler battery with more delay.", 14, MUTED, false);
        enhancedCard.addView(lowHint);
        root.addView(enhancedCard);

        LinearLayout batteryCard = card();
        LinearLayout batteryRow = new LinearLayout(this);
        batteryRow.setOrientation(LinearLayout.HORIZONTAL);
        batteryRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView batteryTitle = text("Battery Saver", 17, TEXT, true);
        batteryTitle.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        batteryRow.addView(batteryTitle);
        saverSwitch = new Switch(this);
        saverSwitch.setChecked(PassthroughService.batterySaver);
        saverSwitch.setContentDescription("Battery Saver");
        saverSwitch.setOnCheckedChangeListener((v, checked) -> {
            PassthroughService.batterySaver = checked;
            prefs.edit().putBoolean("battery_saver", checked).apply();
            updateBatteryText();
            if (PassthroughService.running) {
                startService(new Intent(this, PassthroughService.class)
                        .setAction(PassthroughService.ACTION_RESTART));
            }
            refresh();
        });
        batteryRow.addView(saverSwitch);
        batteryCard.addView(batteryRow);
        batteryText = text("", 14, MUTED, false);
        batteryText.setPadding(0, dp(8), 0, 0);
        batteryText.setLineSpacing(0, 1.3f);
        batteryCard.addView(batteryText);
        root.addView(batteryCard);

        LinearLayout updatesCard = card();
        updatesCard.addView(text("Updates", 17, TEXT, true));
        updateText = text("Current version: " + currentVersionName()
                + "\nWhat's new in 1.10:\n"
                + "• Fixed the static from 1.9 — safe buffers, gentler cleanup.\n"
                + "• Dual mic is off by default now (it caused the static); turn it on only to test.",
                14, MUTED, false);
        updateText.setPadding(0, dp(8), 0, dp(10));
        updateText.setLineSpacing(0, 1.3f);
        updatesCard.addView(updateText);
        LinearLayout autoRow = new LinearLayout(this);
        autoRow.setOrientation(LinearLayout.HORIZONTAL);
        autoRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView autoTitle = text("Check automatically", 15, TEXT, false);
        autoTitle.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        autoRow.addView(autoTitle);
        autoUpdateSwitch = new Switch(this);
        autoUpdateSwitch.setChecked(prefs.getBoolean("auto_update", true));
        autoUpdateSwitch.setContentDescription("Check for updates automatically");
        autoUpdateSwitch.setOnCheckedChangeListener((v, checked) ->
                prefs.edit().putBoolean("auto_update", checked).apply());
        autoRow.addView(autoUpdateSwitch);
        updatesCard.addView(autoRow);
        updateBtn = new Button(this);
        updateBtn.setText("Check for updates");
        updateBtn.setAllCaps(false);
        updateBtn.setTextSize(16);
        updateBtn.setTextColor(Color.BLACK);
        updateBtn.setBackground(rounded(ACCENT, 14, 0));
        LinearLayout.LayoutParams ubp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56));
        ubp.topMargin = dp(10);
        updateBtn.setLayoutParams(ubp);
        updateBtn.setOnClickListener(v -> checkForUpdates(true));
        updatesCard.addView(updateBtn);
        root.addView(updatesCard);

        TextView tips = text(
                "Good to know\n"
                + "• Works with the screen off — use the notification to stop.\n"
                + "• Phone mic: music usually keeps playing underneath.\n"
                + "• Headphone mic: music pauses and sound is call-quality, "
                + "but it hears from your ears.\n"
                + "• Sound is a split-second behind real life (Bluetooth). "
                + "Voices may feel slightly echoey — that's normal.\n"
                + "• Phone mic: keep the phone uncovered, out of your pocket.\n"
                + "• It stops by itself if your headphones disconnect, and after 15 "
                + "minutes of quiet (saves both batteries).\n"
                + "• Phone mic is gentlest on headphone battery; Headphone mic "
                + "uses call-link power, minimized.",
                14, MUTED, false);
        tips.setLineSpacing(0, 1.3f);
        root.addView(tips);

        setContentView(scroll);
        updateGainLabel();
        updatePresetButtons();
        updateMicButtons();
        updateBatteryText();
        updateEnhancedText();
        refresh();
    }

    private void applyMicMode(int mode) {
        if (PassthroughService.micMode == mode) return;
        PassthroughService.micMode = mode;
        prefs.edit().putInt("mic_mode", mode).apply();
        updateMicButtons();
        updateBatteryText();
        if (!PassthroughService.running) {
            Toast.makeText(this, mode == 1
                    ? "Headphone mic uses more headphone battery (call link), kept as low as possible"
                    : "Phone mic is gentlest on headphone battery",
                    Toast.LENGTH_LONG).show();
        }
        if (PassthroughService.running) {
            Toast.makeText(this, mode == 1
                    ? "Switching to Headphone mic — uses more headphone battery (call link)"
                    : "Switching to Phone mic — gentlest on headphone battery",
                    Toast.LENGTH_LONG).show();
            startService(new Intent(this, PassthroughService.class)
                    .setAction(PassthroughService.ACTION_RESTART));
        }
        refresh();
    }

    private void updateMicButtons() {
        boolean beats = PassthroughService.micMode == 1;
        String[] names = {"Headphone mic", "Phone mic"};
        boolean[] sel = {beats, !beats};
        for (int i = 0; i < 2; i++) {
            micBtns[i].setText((sel[i] ? "✓ " : "") + names[i]);
            micBtns[i].setBackground(rounded(sel[i] ? ACCENT : CARD, 14, sel[i] ? 0 : STROKE));
            micBtns[i].setTextColor(sel[i] ? Color.BLACK : TEXT);
        }
        micHint.setText(beats
                ? "Hears from the mic on your headphones (Beats, AirPods, any brand). Music will pause and "
                        + "sound is call-quality — that's the Bluetooth call link. "
                        + "It uses more headphone battery than Phone mic (like a "
                        + "phone call does), kept as low as possible."
                : "Clearer sound, music keeps playing, and easiest on your "
                        + "headphone battery. Keep the phone uncovered so it can "
                        + "hear the room.");
    }

    private void applyPreset(int idx) {
        PassthroughService.preset = idx;
        PassthroughService.gain = PRESET_GAIN[idx];
        prefs.edit().putInt("preset", idx).putFloat("gain", PRESET_GAIN[idx]).apply();
        gainBar.setProgress((int) (PRESET_GAIN[idx] * 100));
        updateGainLabel();
        updatePresetButtons();
        updateBatteryText();
        if (PassthroughService.running) {
            startService(new Intent(this, PassthroughService.class)
                    .setAction(PassthroughService.ACTION_RESTART));
        }
    }

    private void updateEnhancedText() {
        if (enhancedText == null) return;
        enhancedText.setText(PassthroughService.enhanced
                ? "On — cleans up any headphone mic on the phone: cuts fan/room "
                        + "noise and wind, lifts voices and consonants, adds back "
                        + "brightness, evens out loud and quiet. Flip it off and "
                        + "on to hear the difference."
                : "Off — plain passthrough, no cleanup. Turn on for clearer "
                        + "voices and less background noise.");
    }

    private void updateBatteryText() {
        if (batteryText == null) return;
        if (PassthroughService.batterySaver) {
            int khz = PassthroughService.sampleRateFor(
                    PassthroughService.preset, true) / 1000;
            batteryText.setText("On — ultra low power. Clear speech sound ("
                    + khz + " kHz), bigger buffers, screen-off friendly. "
                    + "Roughly 1–2% battery per hour. "
                    + (PassthroughService.lowLatency
                            ? "Low delay stays on (a bit more battery) so voices stay in sync."
                            : "Sound is a little more delayed than High quality."));
        } else {
            batteryText.setText(PassthroughService.micMode == 1
                    ? "Off — High quality. Headphone mic stays call-quality "
                            + "(16 kHz) either way; roughly 3–5% battery per hour."
                    : "Off — High quality. Full 48 kHz sound and the "
                            + "shortest delay, but roughly 3–5% battery per hour.");
        }
    }

    private void updatePresetButtons() {
        for (int i = 0; i < 3; i++) {
            boolean sel = PassthroughService.preset == i;
            presetBtns[i].setText((sel ? "✓ " : "") + PRESET_NAMES[i]);
            presetBtns[i].setBackground(rounded(sel ? ACCENT : CARD, 14, sel ? 0 : STROKE));
            presetBtns[i].setTextColor(sel ? Color.BLACK : TEXT);
        }
        presetHint.setText(PRESET_HINT[PassthroughService.preset]);
    }

    private void updateGainLabel() {
        gainText.setText("How loud the room sounds: "
                + Math.round(PassthroughService.gain * 100) + "%");
    }

    /** Plain-language Bluetooth check. Returns device name or null. */
    private String bluetoothHeadphones() {
        long now = System.currentTimeMillis();
        if (now - cachedBtAt < 2000) return cachedBt;
        cachedBtAt = now;
        cachedBt = bluetoothHeadphonesNow();
        return cachedBt;
    }

    private String bluetoothHeadphonesNow() {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        // Any brand: A2DP/SCO/BLE output + SCO/BLE mic input, by real name.
        return PassthroughService.detectHeadset(this, am);
    }

    private void refresh() {
        boolean on = PassthroughService.running;
        String bt = bluetoothHeadphones();
        String toggle = on ? "Stop" : "Start hearing around me";
        if (!toggle.equals(lastToggle) || on != lastOn) {
            lastToggle = toggle;
            lastOn = on;
            toggleBtn.setText(toggle);
            toggleBtn.setBackground(rounded(on ? RED : ACCENT, 20, 0));
        }
        String status, detail;
        int statusColor;
        if (on) {
            status = "On — you're hearing the room";
            statusColor = ACCENT;
            String route = PassthroughService.routeText;
            String dual = PassthroughService.dualText;
            detail = (route.startsWith("WARNING") || route.startsWith("Headphone mic")
                    || route.startsWith("Connecting")
                    ? route + " · " + PassthroughService.modeText + ". " + PassthroughService.latencyText + "."
                    : "Playing into " + (bt != null ? bt : "your headphones")
                            + " · " + PassthroughService.modeText
                            + ". Delay is about a split second (Bluetooth).")
                    + (dual == null || dual.isEmpty() ? "" : " " + dual + ".");
        } else if (bt != null) {
            status = "Ready — " + bt + " connected";
            statusColor = TEXT;
            String stopped = PassthroughService.routeText;
            detail = stopped.startsWith("Stopped")
                    ? stopped + ". Tap Start when they're back."
                    : !PassthroughService.headphoneMicAvailable
                            ? "No headphone mic found on " + bt + " — Phone mic will be used. ANC off, phone uncovered."
                            : PassthroughService.micMode == 1
                            ? "Headphone mic found. ANC off on your headphones; music will pause while it is on."
                            : "Headphone mic found. ANC off on your headphones, phone mic uncovered.";
        } else {
            status = "Connect your headphones first";
            statusColor = RED;
            detail = "No Bluetooth headphones found. Connect them (Beats, AirPods, any brand), "
                    + "then tap Start.";
        }
        if (!status.equals(lastStatus)) {
            lastStatus = status;
            statusText.setText(status);
            statusText.setTextColor(statusColor);
        }
        if (!detail.equals(lastDetail)) {
            lastDetail = detail;
            detailText.setText(detail);
        }
        meter.setLevel(on ? PassthroughService.level : 0f, PassthroughService.limiting);
    }

    private void toggle() {
        if (PassthroughService.running) {
            startService(new Intent(this, PassthroughService.class)
                    .setAction(PassthroughService.ACTION_STOP));
        } else {
            if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(
                    Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                requestNeededPermissions();
                Toast.makeText(this, "Allow the microphone, then tap Start again",
                        Toast.LENGTH_LONG).show();
                return;
            }
            if (bluetoothHeadphones() == null) {
                Toast.makeText(this, "Connect your headphones first — otherwise this "
                        + "plays on the phone speaker", Toast.LENGTH_LONG).show();
            }
            Intent i = new Intent(this, PassthroughService.class)
                    .setAction(PassthroughService.ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        }
        cachedBtAt = 0;
        handler.postDelayed(this::refresh, 350);
    }

    private void requestNeededPermissions() {
        if (Build.VERSION.SDK_INT < 23) return; // install-time permissions
        List<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(
                Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1);
    }


    // ---------- in-app updates (GitHub releases, like Couch Commander) ----------
    String currentVersionName() {
        try {
            String v = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "1.10" : v;
        } catch (Exception e) { return "1.10"; }
    }

    void checkForUpdates(final boolean manual) {
        if (updateChecking) return;
        updateChecking = true;
        if (manual && updateBtn != null) {
            updateBtn.setEnabled(false);
            updateBtn.setText("Checking…");
        }
        new Thread(() -> {
            String tag = null, body = "", html = UpdateProtocol.RELEASES_PAGE_URL;
            String apkUrl = null, digest = "";
            long apkSize = 0;
            String error = null;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(
                        UpdateProtocol.LATEST_RELEASE_URL).openConnection();
                enableTls12(c);
                c.setConnectTimeout(10000);
                c.setReadTimeout(15000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent",
                        "SurroundMe/" + currentVersionName() + " (Android)");
                int code = c.getResponseCode();
                if (code != 200) throw new Exception("GitHub returned " + code);
                StringBuilder sb = new StringBuilder();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[8192]; int n;
                    while ((n = in.read(buf)) > 0)
                        sb.append(new String(buf, 0, n, "UTF-8"));
                }
                JSONObject rel = new JSONObject(sb.toString());
                tag = rel.optString("tag_name", "");
                body = rel.optString("body", "");
                html = rel.optString("html_url", html);
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    String[] names = new String[assets.length()];
                    for (int i = 0; i < assets.length(); i++)
                        names[i] = assets.getJSONObject(i).optString("name", "");
                    int pick = UpdateProtocol.pickApkIndex(names);
                    if (pick >= 0) {
                        JSONObject a = assets.getJSONObject(pick);
                        apkUrl = a.optString("browser_download_url", null);
                        apkSize = a.optLong("size", 0);
                        digest = UpdateProtocol.sha256FromDigest(
                                a.optString("digest", ""));
                    }
                }
            } catch (Exception e) {
                error = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
            }
            final String fTag = tag, fBody = body, fHtml = html;
            final String fApk = apkUrl, fDigest = digest, fErr = error;
            final long fSize = apkSize;
            handler.post(() -> {
                updateChecking = false;
                if (updateBtn != null) {
                    updateBtn.setEnabled(true);
                    updateBtn.setText("Check for updates");
                }
                if (isFinishing() || isDestroyed()) return;
                prefs.edit().putLong("update_last_check",
                        System.currentTimeMillis()).apply();
                if (fErr != null || fTag == null || fTag.isEmpty()) {
                    if (manual) Toast.makeText(this,
                            "Couldn't check for updates"
                            + (fErr == null ? "" : ": " + fErr),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                String latest = UpdateProtocol.normalizeVersion(fTag);
                if (!UpdateProtocol.isNewer(fTag, currentVersionName())) {
                    if (manual) Toast.makeText(this,
                            "You're on " + currentVersionName()
                            + " — that's the latest version.",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                String notes = UpdateProtocol.formatReleaseNotes(fBody, 2000);
                String msg = "Version " + latest + " is available"
                        + (fSize > 0 ? " (" + String.format(Locale.US,
                                "%.1f MB", fSize / 1048576.0) + ")" : "")
                        + ". You're on " + currentVersionName() + "."
                        + (notes.isEmpty() ? ""
                                : "\n\nWhat's new:\n" + notes);
                AlertDialog.Builder b = new AlertDialog.Builder(this)
                        .setTitle("Update available")
                        .setMessage(msg)
                        .setNegativeButton("Later", null);
                if (fApk != null) {
                    b.setPositiveButton("Update", (d, w) ->
                            downloadUpdate(fApk, latest, fSize, fDigest));
                } else {
                    b.setPositiveButton("View release", (d, w) -> {
                        try { startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse(fHtml))); } catch (Exception ignored) {}
                    });
                }
                b.show();
            });
        }, "update-check").start();
    }

    void downloadUpdate(final String apkUrl, final String version,
            final long expectedSize, final String expectedDigest) {
        Toast.makeText(this, "Downloading update…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            File out = new File(getCacheDir(),
                    UpdateProtocol.apkFileName(version));
            String error = null;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(apkUrl)
                        .openConnection();
                enableTls12(c);
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent",
                        "SurroundMe/" + currentVersionName() + " (Android)");
                if (c.getResponseCode() != 200)
                    throw new Exception("download returned "
                            + c.getResponseCode());
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                long total = 0;
                try (InputStream in = c.getInputStream();
                     OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) {
                        os.write(buf, 0, n);
                        md.update(buf, 0, n);
                        total += n;
                    }
                }
                if (expectedSize > 0 && total != expectedSize)
                    throw new Exception("download was incomplete");
                if (expectedDigest != null && !expectedDigest.isEmpty()
                        && !expectedDigest.equals(
                                UpdateProtocol.hex(md.digest())))
                    throw new Exception("download didn't match its checksum");
            } catch (Exception e) {
                error = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
                out.delete();
            }
            final String fErr = error;
            handler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (fErr != null) {
                    Toast.makeText(this, "Download failed: " + fErr,
                            Toast.LENGTH_LONG).show();
                    return;
                }
                installApk(out);
            });
        }, "update-download").start();
    }

    void installApk(final File apk) {
        if (apk == null || !apk.isFile()) {
            Toast.makeText(this, "Update file is missing — download it again",
                    Toast.LENGTH_LONG).show();
            return;
        }
        // Verify package, newer version, same signing certificate.
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            int flags = Build.VERSION.SDK_INT >= 28
                    ? android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                    : android.content.pm.PackageManager.GET_SIGNATURES;
            android.content.pm.PackageInfo arc =
                    pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            android.content.pm.PackageInfo cur =
                    pm.getPackageInfo(getPackageName(), flags);
            String why = null;
            if (arc == null) why = "downloaded file is not a valid APK";
            else if (!getPackageName().equals(arc.packageName))
                why = "wrong app in download (" + arc.packageName + ")";
            else if (arc.versionCode <= cur.versionCode)
                why = "download is not newer (v" + arc.versionName + ")";
            else {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] a = null, bb = null;
                if (Build.VERSION.SDK_INT >= 28 && arc.signingInfo != null
                        && cur.signingInfo != null) {
                    a = md.digest(arc.signingInfo
                            .getApkContentsSigners()[0].toByteArray());
                    bb = md.digest(cur.signingInfo
                            .getApkContentsSigners()[0].toByteArray());
                } else if (arc.signatures != null && cur.signatures != null
                        && arc.signatures.length > 0
                        && cur.signatures.length > 0) {
                    a = md.digest(arc.signatures[0].toByteArray());
                    bb = md.digest(cur.signatures[0].toByteArray());
                }
                if (a != null && bb != null && !Arrays.equals(a, bb))
                    why = "signing certificate does not match";
            }
            if (why != null) {
                apk.delete();
                Toast.makeText(this, "Update not installed: " + why
                        + " — download it again", Toast.LENGTH_LONG).show();
                return;
            }
        } catch (Exception ignored) {}
        if (!canInstallPackages()) {
            pendingInstallPath = apk.getAbsolutePath();
            new AlertDialog.Builder(this)
                    .setTitle("Allow installs from SurroundMe?")
                    .setMessage("Android needs your OK before SurroundMe "
                            + "can install its own update. On "
                            + "the next screen, turn on “Allow from this "
                            + "source”, then come back — the update is "
                            + "already downloaded.")
                    .setPositiveButton("Open settings", (d, w) -> {
                        try {
                            startActivity(new Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (Exception e) {
                            try { startActivity(new Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + getPackageName())));
                            } catch (Exception ignored) {}
                        }
                    })
                    .setNegativeButton("Later",
                            (d, w) -> pendingInstallPath = null)
                    .show();
            return;
        }
        Toast.makeText(this, "Preparing install…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String err = installViaSession(apk);
            if (err != null) handler.post(() -> Toast.makeText(this,
                    "Install failed: " + err, Toast.LENGTH_LONG).show());
        }, "update-install").start();
    }

    /** API 26+ unknown-sources gate; older Android installs directly. */
    boolean canInstallPackages() {
        return Build.VERSION.SDK_INT < 26
                || getPackageManager().canRequestPackageInstalls();
    }

    /** Android 4.4 supports TLS 1.2 but does not enable it by default;
     *  GitHub requires it. Wrap the socket factory to turn it on. */
    static void enableTls12(HttpURLConnection c) {
        if (Build.VERSION.SDK_INT >= 20) return; // TLS 1.2 on by default
        if (!(c instanceof HttpsURLConnection)) return;
        try {
            SSLContext ctx = SSLContext.getInstance("TLSv1.2");
            ctx.init(null, null, null);
            final SSLSocketFactory base = ctx.getSocketFactory();
            ((HttpsURLConnection) c).setSSLSocketFactory(new SSLSocketFactory() {
                private java.net.Socket enable(java.net.Socket s) {
                    if (s instanceof SSLSocket) {
                        ((SSLSocket) s).setEnabledProtocols(
                                new String[]{"TLSv1.2", "TLSv1.1", "TLSv1"});
                    }
                    return s;
                }
                @Override public String[] getDefaultCipherSuites() {
                    return base.getDefaultCipherSuites(); }
                @Override public String[] getSupportedCipherSuites() {
                    return base.getSupportedCipherSuites(); }
                @Override public java.net.Socket createSocket(
                        java.net.Socket s, String host, int port, boolean autoClose)
                        throws java.io.IOException {
                    return enable(base.createSocket(s, host, port, autoClose)); }
                @Override public java.net.Socket createSocket(String host, int port)
                        throws java.io.IOException {
                    return enable(base.createSocket(host, port)); }
                @Override public java.net.Socket createSocket(String host, int port,
                        java.net.InetAddress local, int localPort)
                        throws java.io.IOException {
                    return enable(base.createSocket(host, port, local, localPort)); }
                @Override public java.net.Socket createSocket(
                        java.net.InetAddress host, int port) throws java.io.IOException {
                    return enable(base.createSocket(host, port)); }
                @Override public java.net.Socket createSocket(
                        java.net.InetAddress addr, int port,
                        java.net.InetAddress local, int localPort)
                        throws java.io.IOException {
                    return enable(base.createSocket(addr, port, local, localPort)); }
            });
        } catch (Exception ignored) {}
    }

    String installViaSession(File apk) {
        if (Build.VERSION.SDK_INT < 21) {
            // PackageInstaller sessions arrived in API 21; older Android
            // uses the classic installer intent (file:// is allowed there).
            try {
                Intent view = new Intent(Intent.ACTION_VIEW);
                view.setDataAndType(Uri.fromFile(apk),
                        "application/vnd.android.package-archive");
                view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(view);
                return null;
            } catch (Exception e) {
                return e.getClass().getSimpleName()
                        + (e.getMessage() == null ? "" : ": " + e.getMessage());
            }
        }
        return installViaSession21(apk);
    }

    @android.annotation.TargetApi(21)
    String installViaSession21(File apk) {
        android.content.pm.PackageInstaller installer =
                getPackageManager().getPackageInstaller();
        int sessionId = -1;
        try {
            android.content.pm.PackageInstaller.SessionParams params =
                    new android.content.pm.PackageInstaller.SessionParams(
                            android.content.pm.PackageInstaller
                                    .SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(getPackageName());
            params.setSize(apk.length());
            sessionId = installer.createSession(params);
            android.content.pm.PackageInstaller.Session session =
                    installer.openSession(sessionId);
            try {
                OutputStream out = session.openWrite(
                        "surroundme.apk", 0, apk.length());
                try (InputStream in = new FileInputStream(apk)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                session.fsync(out);
                out.close();
                Intent result = new Intent(this, InstallResultReceiver.class);
                result.setAction(InstallResultReceiver.ACTION);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31)
                    flags |= PendingIntent.FLAG_MUTABLE;
                PendingIntent pi = PendingIntent.getBroadcast(
                        this, sessionId, result, flags);
                session.commit(pi.getIntentSender());
            } finally {
                session.close();
            }
            return null;
        } catch (Exception e) {
            if (sessionId >= 0) {
                try { installer.abandonSession(sessionId); }
                catch (Exception ignored) {}
            }
            return e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage());
        }
    }

    /** Simple drawn icons (no emoji): headphones / phone. */
    static class IconView extends View {
        static final int HEADPHONES = 0;
        final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        IconView(Context c, int kind) { super(c); this.kind = kind; }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(w * 0.09f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(ACCENT);
            // headband arc + two ear pads
            canvas.drawArc(new RectF(w*0.18f, h*0.10f, w*0.82f, h*0.85f),
                    180, 180, false, paint);
            paint.setStyle(Paint.Style.FILL);
            RectF left = new RectF(w*0.08f, h*0.48f, w*0.30f, h*0.88f);
            RectF right = new RectF(w*0.70f, h*0.48f, w*0.92f, h*0.88f);
            if (Build.VERSION.SDK_INT >= 21) {
                canvas.drawRoundRect(left, w*0.08f, w*0.08f, paint);
                canvas.drawRoundRect(right, w*0.08f, w*0.08f, paint);
            } else {
                canvas.drawRect(left, paint);
                canvas.drawRect(right, paint);
            }
        }
    }

    /** Segmented level meter, green -> amber -> red, whole outline. */
    static class MeterView extends View {
        private float level = 0f;
        private boolean limiting = false;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        MeterView(Context c) { super(c); }

        void setLevel(float l, boolean lim) {
            float nl = Math.max(0f, Math.min(1f, l));
            // Only redraw when a segment would actually change.
            if (Math.round(nl * 24) == Math.round(level * 24) && lim == limiting) return;
            level = nl;
            limiting = lim;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int segs = 24;
            float w = getWidth(), h = getHeight();
            float gap = w * 0.008f;
            float segW = (w - gap * (segs - 1)) / segs;
            int lit = Math.round(level * segs);
            for (int i = 0; i < segs; i++) {
                float x = i * (segW + gap);
                int color;
                if (i < lit) {
                    float f = i / (float) segs;
                    color = limiting && i >= segs - 3 ? 0xFFE63B3B
                            : f < 0.65f ? 0xFF2EE66B : f < 0.85f ? 0xFFFFB02E : 0xFFE63B3B;
                } else {
                    color = 0xFF26262F;
                }
                paint.setColor(color);
                paint.setStyle(Paint.Style.FILL);
                RectF seg = new RectF(x, 0, x + segW, h);
                if (Build.VERSION.SDK_INT >= 21)
                    canvas.drawRoundRect(seg, h / 3f, h / 3f, paint);
                else canvas.drawRect(seg, paint);
            }
        }
    }
}
