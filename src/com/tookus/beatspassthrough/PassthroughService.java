package com.tookus.beatspassthrough;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;

/**
 * Phone mic -> Bluetooth headphones passthrough, ultra-low-power by default.
 *
 * Battery Saver ON (default): adaptive sample rate (16 kHz speech presets,
 * 24 kHz Room), large buffers, mono in/out, deep-buffer (non-low-latency)
 * output, normal audio thread priority, level updates throttled, wake lock
 * held only while the screen is off.
 * Battery Saver OFF ("High quality"): 48 kHz, small buffers, low-latency
 * output, urgent audio priority — lowest delay, more battery.
 */
public class PassthroughService extends Service {
    public static final String ACTION_START = "com.tookus.beatspassthrough.START";
    public static final String ACTION_STOP = "com.tookus.beatspassthrough.STOP";
    public static final String ACTION_RESTART = "com.tookus.beatspassthrough.RESTART";

    private static final String CHANNEL_ID = "passthrough";
    private static final int NOTIF_ID = 1;

    // Shared state read by MainActivity (polled, throttled).
    public static volatile boolean running = false;
    public static volatile float gain = 1.6f;
    public static volatile String routeText = "Not running";
    public static volatile String sourceText = "";
    public static volatile String modeText = "";
    public static volatile int bufferLatencyMs = 0;
    public static volatile float level = 0f; // 0..1 peak
    public static volatile boolean limiting = false;
    public static volatile int preset = 0; // 0 Conversation, 1 Room, 2 Outdoors
    public static volatile boolean batterySaver = true;
    public static volatile int micMode = 0; // 0 Phone mic, 1 Headphone mic (SCO/HFP, any brand)
    public static volatile String headsetName = ""; // connected BT headphones, any brand
    public static volatile boolean headphoneMicAvailable = false;
    public static volatile boolean enhanced = true; // Enhanced sound DSP (A/B)
    public static volatile boolean quietAutoStop = true; // stop after long quiet
    public static volatile boolean lowLatency = true; // Headphone mic: smallest buffers by default
    public static volatile String latencyText = "";

    private final Object lock = new Object();
    private Thread audioThread;
    private volatile boolean stopFlag = false;
    private PowerManager.WakeLock wakeLock;
    private AudioManager audioManager;
    private AudioDeviceCallback deviceCallback;
    private BroadcastReceiver screenReceiver;
    private boolean receiversRegistered = false;

    /** Sample rate for current preset + power mode + mic choice. */
    static int sampleRateFor(int preset, boolean saver, int micMode) {
        if (micMode == 1) return 16000; // Bluetooth call link (mSBC) tops out here
        if (!saver) return 48000;
        // Conversation/Room 24 kHz in Saver (clearer than 16 kHz, still light);
        // Outdoors 16 kHz where wind/rumble dominate anyway.
        return preset == 2 ? 16000 : 24000;
    }
    static int sampleRateFor(int preset, boolean saver) {
        return sampleRateFor(preset, saver, micMode);
    }

    /** Frames per chunk: large in saver (fewer wakeups), small in high. */
    static int framesFor(int sampleRate, boolean saver) {
        if (!saver) return 512;                    // ~10.7 ms @48k
        return 1024;                               // ~42.7 ms @24k, 64 ms @16k
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopPassthrough();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            if (running) new Thread(this::restartPassthrough, "passthrough-restart").start();
            return START_STICKY;
        }
        if (!running) startPassthrough();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopPassthrough();
        super.onDestroy();
    }

    private void startPassthrough() {
        synchronized (lock) {
            if (running) return;
            createChannel();
            Notification n = buildNotification(notificationText());
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF_ID, n);
            }
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            registerWatchersLocked();
            updateWakeLockLocked();
            stopFlag = false;
            running = true;
            audioThread = new Thread(this::audioLoop, "passthrough-audio");
            // Saver: normal priority lets the CPU use efficient cores/clocks.
            audioThread.setPriority((batterySaver && micMode != 1 && !lowLatency) ? Thread.NORM_PRIORITY : Thread.MAX_PRIORITY);
            audioThread.start();
        }
    }

    private void restartPassthrough() {
        // Preset/power-mode changed while running: rebuild the pipeline at
        // the new sample rate. Keep foreground + watchers in place.
        Thread old;
        synchronized (lock) {
            if (!running) return;
            stopFlag = true;
            old = audioThread;
            audioThread = null;
        }
        if (old != null) {
            try { old.join(800); } catch (InterruptedException ignored) {}
        }
        synchronized (lock) {
            if (!running) return; // stopped meanwhile (e.g. BT disconnect)
            stopFlag = false;
            updateWakeLockLocked();
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification(notificationText()));
            audioThread = new Thread(this::audioLoop, "passthrough-audio");
            audioThread.setPriority((batterySaver && micMode != 1 && !lowLatency) ? Thread.NORM_PRIORITY : Thread.MAX_PRIORITY);
            audioThread.start();
        }
    }

    private void stopPassthrough() {
        Thread old;
        synchronized (lock) {
            stopFlag = true;
            running = false;
            level = 0f;
            limiting = false;
            old = audioThread;
            audioThread = null;
            unregisterWatchersLocked();
            releaseWakeLockLocked();
        }
        if (old != null && old != Thread.currentThread()) {
            try { old.join(600); } catch (InterruptedException ignored) {}
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    private String notificationText() {
        String mic = micMode == 1 ? "your headphone mic" : "your phone mic";
        return (micMode == 1 && lowLatency)
                ? "Listening through " + mic + " · Low delay"
                : batterySaver
                ? "Listening through " + mic + " · Battery Saver on"
                : "Listening through " + mic + " · High quality";
    }

    // ---- Power: wake lock only while screen is off (when it's needed) ----

    private void registerWatchersLocked() {
        if (receiversRegistered) return;
        receiversRegistered = true;

        screenReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                synchronized (lock) { if (running) updateWakeLockLocked(); }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenReceiver, f);

        // Stop the mic the moment the headphones disconnect: saves battery
        // and prevents speaker feedback.
        deviceCallback = new AudioDeviceCallback() {
            @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                if (!running) return;
                boolean btGone = true;
                for (AudioDeviceInfo d : audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    int t = d.getType();
                    if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                            || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                            || t == AudioDeviceInfo.TYPE_BLE_SPEAKER) {
                        btGone = false;
                        break;
                    }
                }
                if (btGone) {
                    routeText = "Stopped — headphones disconnected";
                    stopPassthrough();
                    stopSelf();
                }
            }
        };
        audioManager.registerAudioDeviceCallback(deviceCallback, new Handler(Looper.getMainLooper()));
    }

    private void unregisterWatchersLocked() {
        if (!receiversRegistered) return;
        receiversRegistered = false;
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) {}
        if (audioManager != null && deviceCallback != null) {
            try { audioManager.unregisterAudioDeviceCallback(deviceCallback); }
            catch (Exception ignored) {}
        }
        screenReceiver = null;
        deviceCallback = null;
    }

    private void updateWakeLockLocked() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean screenOn = pm.isInteractive();
        if (!screenOn) {
            // Screen off: partial wake lock is the minimum needed to keep
            // mic capture + Bluetooth audio flowing in doze. No alarms,
            // no network, nothing else wakes the device.
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BeatsPassthrough:audio");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire();
        } else {
            // Screen on: CPU is awake anyway — hold nothing.
            releaseWakeLockLocked();
        }
    }

    private void releaseWakeLockLocked() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    // ---- Audio pipeline ----

    private volatile boolean scoConnected = false;
    private BroadcastReceiver scoReceiver;

    /** Try to bring up the Bluetooth call link (HFP/SCO) for the headphone mic
     *  (any brand: Beats, AirPods, Sony, Bose, …).
     *  Returns true when SCO audio is actually connected. */
    private boolean startSco(AudioManager am) {
        scoConnected = am.isBluetoothScoOn();
        scoReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                int state = i.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE,
                        AudioManager.SCO_AUDIO_STATE_DISCONNECTED);
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) scoConnected = true;
                else if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) scoConnected = false;
            }
        };
        registerReceiver(scoReceiver,
                new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED));
        routeText = "Connecting to your headphone mic…";
        try {
            am.setMode(AudioManager.MODE_IN_COMMUNICATION);
            if (Build.VERSION.SDK_INT >= 31) {
                for (AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                    if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || d.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                        am.setCommunicationDevice(d);
                        break;
                    }
                }
            }
            if (!am.isBluetoothScoAvailableOffCall()) {
                // Some phones only allow SCO during calls; still try below.
            }
            am.startBluetoothSco();
            am.setBluetoothScoOn(true);
        } catch (Exception ignored) {}
        long deadline = System.currentTimeMillis() + 6000;
        while (!scoConnected && !stopFlag && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(120); } catch (InterruptedException ignored) {}
            if (am.isBluetoothScoOn()) scoConnected = true;
        }
        return scoConnected;
    }

    private void stopSco(AudioManager am) {
        if (scoReceiver != null) {
            try { unregisterReceiver(scoReceiver); } catch (Exception ignored) {}
            scoReceiver = null;
        }
        try {
            am.setBluetoothScoOn(false);
            am.stopBluetoothSco();
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice();
            am.setMode(AudioManager.MODE_NORMAL);
        } catch (Exception ignored) {}
        scoConnected = false;
    }

    /** Any-brand Bluetooth headset detection: name + whether it exposes a
     *  mic (SCO/HFP or BLE headset input). Works for Beats, AirPods, Sony,
     *  Bose and any other Bluetooth headphones with a mic. */
    public static String detectHeadset(AudioManager am) {
        String name = null;
        boolean mic = false;
        try {
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || t == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                    mic = true;
                    CharSequence n = d.getProductName();
                    if (n != null && n.length() > 0) name = n.toString();
                }
            }
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                        || t == AudioDeviceInfo.TYPE_BLE_SPEAKER) {
                    CharSequence n = d.getProductName();
                    if (name == null && n != null && n.length() > 0) name = n.toString();
                    else if (name == null) name = "Bluetooth headphones";
                }
            }
        } catch (Exception ignored) {}
        headsetName = name != null ? name : "";
        headphoneMicAvailable = mic;
        return name;
    }

    private AudioDeviceInfo findDevice(AudioManager am, int type, boolean output) {
        for (AudioDeviceInfo d : am.getDevices(output
                ? AudioManager.GET_DEVICES_OUTPUTS : AudioManager.GET_DEVICES_INPUTS)) {
            if (d.getType() == type) return d;
        }
        return null;
    }

    private void audioLoop() {
        boolean saver = batterySaver;
        int presetSnapshot = preset;
        int micSnapshot = micMode;
        boolean beatsMic = micSnapshot == 1;
        boolean beatsLow = beatsMic && lowLatency;
        Process.setThreadPriority(saver && !beatsLow
                ? Process.THREAD_PRIORITY_AUDIO
                : Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        detectHeadset(am);

        boolean scoUp = false;
        if (beatsMic) {
            scoUp = startSco(am);
            if (!scoUp && !stopFlag) {
                // Plain fallback: keep hearing the room via the phone.
                routeText = "Headphone mic didn't connect — using your phone mic instead";
                stopSco(am);
                beatsMic = false;
            }
        }
        if (stopFlag) { if (scoUp) stopSco(am); return; }

        beatsLow = beatsMic && lowLatency;
        int sampleRate = sampleRateFor(presetSnapshot, saver, beatsMic ? 1 : 0);
        int frames = beatsMic ? (beatsLow ? 256 : saver ? 1024 : 512) : framesFor(sampleRate, saver); // 256 @16k = 16 ms

        int source;
        if (beatsMic) {
            source = MediaRecorder.AudioSource.VOICE_COMMUNICATION;
            sourceText = "Headphone mic";
        } else {
            source = pickSource(am);
            sourceText = source == MediaRecorder.AudioSource.UNPROCESSED ? "Phone mic"
                    : source == MediaRecorder.AudioSource.VOICE_RECOGNITION ? "Phone mic"
                    : "Phone mic";
        }
        modeText = (beatsMic ? "Headphone mic · " : "Phone mic · ")
                + (enhanced ? "Enhanced · " : "")
                + (beatsLow ? "Low delay · " : saver ? "Battery Saver · " : "High quality · ")
                + (sampleRate / 1000) + " kHz";

        int minIn = AudioRecord.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int minOut = AudioTrack.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minIn <= 0 || minOut <= 0) {
            if (scoUp) stopSco(am);
            fail("Audio buffers unavailable"); return;
        }

        AudioRecord record;
        try {
            record = new AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build())
                    .setBufferSizeInBytes(Math.max(minIn, frames * 2 * (beatsLow ? 1 : saver && !beatsMic ? 4 : 2)))
                    .build();
        } catch (Exception e) {
            if (scoUp) stopSco(am);
            fail("Mic open failed: " + e.getMessage()); return;
        }
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release(); if (scoUp) stopSco(am);
            fail("Mic did not initialize (permission?)"); return;
        }
        if (beatsMic) {
            AudioDeviceInfo scoIn = findDevice(am, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, false);
            if (scoIn == null) scoIn = findDevice(am, AudioDeviceInfo.TYPE_BLE_HEADSET, false);
            if (scoIn != null) record.setPreferredDevice(scoIn);
        }

        AudioTrack track;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(beatsMic
                                    ? AudioAttributes.USAGE_VOICE_COMMUNICATION
                                    : AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(Math.max(minOut, frames * 2 * (beatsLow ? 1 : saver && !beatsMic ? 4 : 2)))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(saver && !beatsLow
                            ? AudioTrack.PERFORMANCE_MODE_NONE
                            : AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();
        } catch (Exception e) {
            record.release(); if (scoUp) stopSco(am);
            fail("Output open failed: " + e.getMessage()); return;
        }
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            record.release(); track.release(); if (scoUp) stopSco(am);
            fail("Output did not initialize"); return;
        }

        if (beatsMic) {
            AudioDeviceInfo scoOut = findDevice(am, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, true);
            if (scoOut == null) scoOut = findDevice(am, AudioDeviceInfo.TYPE_BLE_HEADSET, true);
            if (scoOut != null) track.setPreferredDevice(scoOut);
            routeText = "Headphone mic on — music pauses in this mode";
        } else if (!routeText.startsWith("Headphone mic didn't")) {
            pinBluetoothOutput(am, track);
        } else {
            pinBluetoothOutput(am, track);
            routeText = "Headphone mic didn't connect — using your phone mic instead";
        }
        if (beatsLow) {
            try { track.setBufferSizeInFrames(frames); } catch (Exception ignored) {}
        }
        bufferLatencyMs = (int) Math.round(1000.0 *
                (frames + track.getBufferSizeInFrames() / 2.0) / sampleRate);
        latencyText = "Delay check: " + Math.round(1000.0 * frames / sampleRate)
                + " ms chunks · mic buffer " + record.getBufferSizeInFrames()
                + " · out buffer " + track.getBufferSizeInFrames() + " frames";

        short[] in = new short[frames];
        short[] out = new short[frames + 2048];
        float[] floatIn = new float[frames];
        float[] floatOut = new float[frames + 2048];
        EnhancedDsp dsp = new EnhancedDsp(sampleRate, presetSnapshot, beatsMic, saver, beatsLow);
        boolean dspOn = enhanced;
        float hpPrevIn = 0f, hpPrevOut = 0f;
        float lpState = 0f;
        float envelope = 0f;
        float hpAlpha = hpAlphaFor(presetSnapshot, sampleRate);
        float lpCoeff = (float) (1.0 - Math.exp(-2.0 * Math.PI * 1800.0 / sampleRate));
        float presence = presenceFor(presetSnapshot, beatsMic);
        float envDecay = (float) Math.exp(-1.0 / (sampleRate * 0.15));
        int levelEveryFrames = Math.max(1, (int) Math.round(
                sampleRate * (saver ? 0.25 : 0.10) / frames));
        int chunkCount = 0;
        float pendingPeak = 0f;
        boolean pendingLimited = false;
        long lastSoundMs = System.currentTimeMillis();

        try {
            record.startRecording();
            track.play();
            long lastRouteCheck = System.currentTimeMillis();
            long routeCheckMs = saver ? 4000 : 1500;
            while (!stopFlag) {
                int read = record.read(in, 0, frames);
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_INVALID_OPERATION) break;
                    continue;
                }
                if (preset != presetSnapshot) {
                    presetSnapshot = preset;
                    hpAlpha = hpAlphaFor(presetSnapshot, sampleRate);
                    presence = presenceFor(presetSnapshot, beatsMic);
                    dsp.setPreset(presetSnapshot);
                }
                if (enhanced != dspOn) {
                    dspOn = enhanced;
                    dsp = new EnhancedDsp(sampleRate, presetSnapshot, beatsMic, saver, beatsLow);
                    modeText = (beatsMic ? "Headphone mic · " : "Phone mic · ")
                            + (dspOn ? "Enhanced · " : "")
                            + (beatsLow ? "Low delay · " : saver ? "Battery Saver · " : "High quality · ")
                            + (sampleRate / 1000) + " kHz";
                }
                float g = gain;
                float peak = 0f;
                boolean limited = false;
                int outCount;
                if (dspOn) {
                    for (int i = 0; i < read; i++)
                        floatIn[i] = in[i] * 0.000030517578125f;
                    outCount = dsp.process(floatIn, read, floatOut, g);
                    for (int i = 0; i < outCount; i++) {
                        float y = floatOut[i];
                        float ay = Math.abs(y);
                        if (ay > peak) peak = ay;
                        if (ay > 0.9f) limited = true;
                        out[i] = (short) (y * 32767f);
                    }
                } else {
                    outCount = read;
                    for (int i = 0; i < read; i++) {
                        float x = in[i] * 0.000030517578125f;
                        float hp = hpAlpha * (hpPrevOut + x - hpPrevIn);
                        hpPrevIn = x; hpPrevOut = hp;
                        lpState += lpCoeff * (hp - lpState);
                        float clear = hp + presence * (hp - lpState);
                        float y = clear * g;
                        float a = Math.abs(y);
                        float decayed = envelope * envDecay;
                        envelope = a > decayed ? a : decayed;
                        if (envelope > 0.88f) {
                            float gr = 0.88f + (envelope - 0.88f) * 0.45f;
                            y *= gr / envelope;
                            limited = true;
                        }
                        if (y > 0.97f) { y = 0.97f + (y - 0.97f) * 0.1f; limited = true; }
                        else if (y < -0.97f) { y = -0.97f + (y + 0.97f) * 0.1f; limited = true; }
                        if (y > 1f) y = 1f; else if (y < -1f) y = -1f;
                        float ay = Math.abs(y);
                        if (ay > peak) peak = ay;
                        out[i] = (short) (y * 32767f);
                    }
                }
                if (peak > pendingPeak) pendingPeak = peak;
                pendingLimited |= limited;
                if (peak > 0.02f) lastSoundMs = System.currentTimeMillis();
                if (++chunkCount >= levelEveryFrames) {
                    chunkCount = 0;
                    level = Math.max(pendingPeak, level * 0.6f);
                    limiting = pendingLimited;
                    pendingPeak = 0f;
                    pendingLimited = false;
                }
                if (outCount > 0) track.write(out, 0, outCount);
                // Beats-battery saver: after 15 minutes of quiet, stop the
                // call link entirely instead of draining both batteries.
                if (quietAutoStop
                        && System.currentTimeMillis() - lastSoundMs > 15 * 60 * 1000L) {
                    routeText = "Stopped after 15 minutes of quiet to save battery";
                    break;
                }

                long now = System.currentTimeMillis();
                if (!beatsMic && now - lastRouteCheck > routeCheckMs) {
                    lastRouteCheck = now;
                    boolean fellBack = routeText.startsWith("Headphone mic didn't");
                    pinBluetoothOutput(am, track);
                    if (fellBack) routeText =
                            "Headphone mic didn't connect — using your phone mic instead";
                }
            }
        } catch (Exception e) {
            if (!stopFlag) fail("Audio error: " + e.getMessage());
        } finally {
            try { record.stop(); } catch (Exception ignored) {}
            try { track.stop(); } catch (Exception ignored) {}
            record.release();
            track.release();
            if (scoUp) stopSco(am);
            if (!stopFlag && routeText.startsWith("Stopped after 15 minutes")) {
                new Handler(Looper.getMainLooper()).post(() -> {
                    stopPassthrough();
                    stopSelf();
                });
            }
        }
    }

    private float presenceFor(int preset, boolean beatsMic) {
        if (beatsMic) return 0.20f;
        return preset == 0 ? 0.55f : preset == 1 ? 0.40f : 0.25f;
    }

    private float hpAlphaFor(int preset, int sampleRate) {
        double fc = preset == 2 ? 180.0 : preset == 1 ? 60.0 : 70.0;
        return (float) Math.exp(-2.0 * Math.PI * fc / sampleRate);
    }

    private int pickSource(AudioManager am) {
        String sup = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED);
        if ("true".equals(sup)) return MediaRecorder.AudioSource.UNPROCESSED;
        return MediaRecorder.AudioSource.VOICE_RECOGNITION;
    }

    /** Pin output to Bluetooth A2DP/BLE if present; never start SCO. */
    private void pinBluetoothOutput(AudioManager am, AudioTrack track) {
        AudioDeviceInfo bt = null;
        boolean scoPresent = false;
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                    || t == AudioDeviceInfo.TYPE_BLE_SPEAKER) {
                bt = d;
            } else if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                scoPresent = true;
            }
        }
        if (bt != null) {
            track.setPreferredDevice(bt);
            String name = "Bluetooth";
            try {
                CharSequence pn = bt.getProductName();
                if (pn != null && pn.length() > 0) name = pn.toString();
            } catch (Exception ignored) {}
            routeText = "Output: " + name + " (A2DP)";
        } else if (am.isBluetoothScoOn() || scoPresent) {
            routeText = "WARNING: Bluetooth SCO call audio (mono, poor quality). "
                    + "End the call / reconnect headphones for A2DP.";
        } else {
            routeText = "WARNING: no Bluetooth headphones found — "
                    + "sound may play on the phone speaker (feedback risk). "
                    + "Connect your headphones first.";
        }
    }

    private void fail(String msg) {
        routeText = msg;
        stopPassthrough();
        stopSelf();
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                    "Passthrough", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Active passthrough running");
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, PassthroughService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Beats Passthrough on")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, "Stop", stopPi).build())
                .setOngoing(true)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .build();
    }
}
