package com.tookus.beatspassthrough;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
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

import java.util.List;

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
    public static volatile boolean lowLatency = true; // Both mics: smallest buffers by default
    public static volatile boolean dualMic = false; // v1.10: off by default (static on hardware) // Headphone + phone mic blended, aligned
    public static volatile String dualText = "";
    public static volatile String latencyText = "";

    private final Object lock = new Object();
    private Thread audioThread;
    private volatile boolean stopFlag = false;
    private PowerManager.WakeLock wakeLock;
    private AudioManager audioManager;
    private Object deviceCallback; // AudioDeviceCallback (API 23+), kept as Object for API 19
    private BroadcastReceiver aclReceiver;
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
                startForeground(NOTIF_ID, n, 128 /* FOREGROUND_SERVICE_TYPE_MICROPHONE, API 29+ */);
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
            audioThread.setPriority((batterySaver && !lowLatency) ? Thread.NORM_PRIORITY : Thread.MAX_PRIORITY);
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
            audioThread.setPriority((batterySaver && !lowLatency) ? Thread.NORM_PRIORITY : Thread.MAX_PRIORITY);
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
        if (Build.VERSION.SDK_INT >= 24) stopForeground(1 /* STOP_FOREGROUND_REMOVE */);
        else stopForeground(true);
    }

    private String notificationText() {
        String mic = micMode == 1 ? (dualMic ? "headphone + phone mics" : "your headphone mic") : "your phone mic";
        return lowLatency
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
        // and prevents speaker feedback. API 23+ gets the precise audio
        // device callback; every version also gets the Bluetooth ACL
        // disconnect broadcast, checked after a short delay so another
        // device disconnecting does not stop passthrough.
        if (Build.VERSION.SDK_INT >= 23) {
            deviceCallback = Api23.registerDisconnectWatcher(this, audioManager);
        }
        aclReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override public void run() {
                        if (running && detectHeadset(PassthroughService.this,
                                audioManager) == null) {
                            routeText = "Stopped \u2014 headphones disconnected";
                            stopPassthrough();
                            stopSelf();
                        }
                    }
                }, 900);
            }
        };
        registerReceiver(aclReceiver,
                new IntentFilter(BluetoothDevice.ACTION_ACL_DISCONNECTED));
    }

    private void unregisterWatchersLocked() {
        if (!receiversRegistered) return;
        receiversRegistered = false;
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) {}
        try { unregisterReceiver(aclReceiver); } catch (Exception ignored) {}
        if (audioManager != null && deviceCallback != null
                && Build.VERSION.SDK_INT >= 23) {
            Api23.unregisterDisconnectWatcher(audioManager, deviceCallback);
        }
        screenReceiver = null;
        aclReceiver = null;
        deviceCallback = null;
    }

    private void updateWakeLockLocked() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean screenOn = Build.VERSION.SDK_INT >= 20 ? pm.isInteractive() : pm.isScreenOn();
        if (!screenOn) {
            // Screen off: partial wake lock is the minimum needed to keep
            // mic capture + Bluetooth audio flowing in doze. No alarms,
            // no network, nothing else wakes the device.
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SurroundMe:audio");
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
            if (Build.VERSION.SDK_INT >= 31) Api31.setScoCommunicationDevice(am);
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
            if (Build.VERSION.SDK_INT >= 31) Api31.clearCommunicationDevice(am);
            am.setMode(AudioManager.MODE_NORMAL);
        } catch (Exception ignored) {}
        scoConnected = false;
    }

    /** Any-brand Bluetooth headset detection: name + whether it exposes a
     *  mic. API 23+ uses AudioDeviceInfo (SCO/HFP, A2DP, BLE headset);
     *  older Android uses Bluetooth profile connection state (HEADSET =
     *  HFP mic, A2DP = music) with names from the profile proxies. */
    public static String detectHeadset(Context ctx, AudioManager am) {
        if (Build.VERSION.SDK_INT >= 23) return Api23.detectHeadset(am);
        return detectHeadsetLegacy(ctx, am);
    }

    /** Back-compat overload (no context: legacy name lookup unavailable). */
    public static String detectHeadset(AudioManager am) {
        if (Build.VERSION.SDK_INT >= 23) return Api23.detectHeadset(am);
        return detectHeadsetLegacy(null, am);
    }

    private static BluetoothProfile headsetProxy, a2dpProxy;
    private static boolean legacyProxiesRequested = false;

    private static String detectHeadsetLegacy(Context ctx, AudioManager am) {
        String name = null;
        boolean mic = false, connected = false;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null && adapter.isEnabled()) {
                if (ctx != null && !legacyProxiesRequested) {
                    legacyProxiesRequested = true;
                    BluetoothProfile.ServiceListener listener =
                            new BluetoothProfile.ServiceListener() {
                        @Override public void onServiceConnected(int profile,
                                BluetoothProfile proxy) {
                            if (profile == BluetoothProfile.HEADSET) headsetProxy = proxy;
                            else if (profile == BluetoothProfile.A2DP) a2dpProxy = proxy;
                        }
                        @Override public void onServiceDisconnected(int profile) {
                            if (profile == BluetoothProfile.HEADSET) headsetProxy = null;
                            else if (profile == BluetoothProfile.A2DP) a2dpProxy = null;
                        }
                    };
                    try {
                        adapter.getProfileProxy(ctx.getApplicationContext(),
                                listener, BluetoothProfile.HEADSET);
                        adapter.getProfileProxy(ctx.getApplicationContext(),
                                listener, BluetoothProfile.A2DP);
                    } catch (Exception ignored) {}
                }
                mic = adapter.getProfileConnectionState(BluetoothProfile.HEADSET)
                        == BluetoothProfile.STATE_CONNECTED;
                connected = mic || adapter.getProfileConnectionState(
                        BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED;
                BluetoothProfile[] proxies = {headsetProxy, a2dpProxy};
                for (BluetoothProfile proxy : proxies) {
                    if (proxy == null) continue;
                    List<BluetoothDevice> devices = proxy.getConnectedDevices();
                    if (devices != null && !devices.isEmpty()) {
                        connected = true;
                        try { name = devices.get(0).getName(); }
                        catch (Exception ignored) {}
                        if (name != null && name.length() > 0) break;
                        name = null;
                    }
                }
            }
        } catch (Exception ignored) {}
        if (!connected && am != null
                && (am.isBluetoothA2dpOn() || am.isBluetoothScoOn())) {
            connected = true;
            mic = mic || am.isBluetoothScoOn();
        }
        if (connected && name == null) name = "Bluetooth headphones";
        headsetName = name != null ? name : "";
        headphoneMicAvailable = mic;
        return name;
    }

    private void audioLoop() {
        boolean saver = batterySaver;
        int presetSnapshot = preset;
        int micSnapshot = micMode;
        boolean beatsMic = micSnapshot == 1;
        boolean lowMode = lowLatency;
        Process.setThreadPriority(saver && !lowMode
                ? Process.THREAD_PRIORITY_AUDIO
                : Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        detectHeadset(this, am);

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

        lowMode = lowLatency;
        // Older Bluetooth codecs: headphone mic tries 16 kHz mSBC first,
        // then 8 kHz CVSD (the original HFP codec) if the link/device
        // will not open at 16 kHz. Phone mic falls back through common
        // rates old devices always support. A2DP itself negotiates SBC
        // (or better) in the Bluetooth stack; no app API chooses it.
        int primaryRate = sampleRateFor(presetSnapshot, saver, beatsMic ? 1 : 0);
        int[] rates = beatsMic ? new int[]{16000, 8000}
                : primaryRate == 48000 ? new int[]{48000, 44100, 16000}
                : primaryRate == 24000 ? new int[]{24000, 16000, 8000}
                : new int[]{16000, 8000};
        int[] sources = beatsMic
                ? new int[]{MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        MediaRecorder.AudioSource.MIC}
                : new int[]{pickSource(am),
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        MediaRecorder.AudioSource.MIC};
        sourceText = beatsMic ? "Headphone mic" : "Phone mic";
        String lastError = "Audio did not initialize";
        for (int rate : rates) {
            boolean retryRate = false;
            for (int source : sources) {
                if (stopFlag) break;
                int result = runPipeline(am, rate, source, presetSnapshot,
                        saver, beatsMic, lowMode);
                if (result == PIPELINE_DONE) {
                    if (scoUp) stopSco(am);
                    return;
                }
                if (result == PIPELINE_RETRY_RATE) { retryRate = true; break; }
                // else retry with the next mic source at the same rate
            }
            if (stopFlag) break;
            if (!retryRate) {
                // All sources failed at this rate: try the next rate too
                // (old SCO/CVSD links often only open at 8 kHz).
                continue;
            }
        }
        if (scoUp) stopSco(am);
        if (!stopFlag) fail(lastError);
    }

    private static final int PIPELINE_DONE = 0;
    private static final int PIPELINE_RETRY_SOURCE = 1;
    private static final int PIPELINE_RETRY_RATE = 2;

    private int runPipeline(AudioManager am, int sampleRate, int source,
            int presetSnapshot, boolean saver, boolean beatsMic,
            boolean lowMode) {
        // Low delay (default, both mics): 128-256 frame chunks (~5-8 ms),
        // minimum buffers, low-latency output, urgent thread, 128-point
        // cleanup FFT. Battery tradeoff: more wakeups, a bit more drain.
        int frames = lowMode
                ? Math.max(256, Math.min(512, sampleRate * 16 / 1000))
                : beatsMic
                ? Math.max(128, sampleRate * (saver ? 64 : 32) / 1000)
                : framesFor(sampleRate, saver);
        boolean dual = beatsMic && dualMic;
        modeText = (dual ? "Dual mic · " : beatsMic ? "Headphone mic · " : "Phone mic · ")
                + (enhanced ? "Enhanced · " : "")
                + (lowMode ? "Low delay · " : saver ? "Battery Saver · " : "High quality · ")
                + (sampleRate == 8000 ? "8 kHz (older Bluetooth call codec)"
                        : (sampleRate / 1000) + " kHz");

        int minIn = AudioRecord.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int minOut = AudioTrack.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minIn <= 0 || minOut <= 0) return PIPELINE_RETRY_RATE;
        // v1.10 static fix: minimum buffers underran on real hardware
        // (128-frame chunks + shrunk output buffer = constant static).
        // Keep at least 3 chunks of headroom even in Low delay.
        int inBufBytes = Math.max(minIn,
                frames * 2 * (lowMode ? 3 : saver ? 4 : 2));
        int outBufBytes = Math.max(minOut,
                frames * 2 * (lowMode ? 3 : saver ? 4 : 2));

        AudioRecord record;
        try {
            record = Build.VERSION.SDK_INT >= 23
                    ? Api23.createRecord(source, sampleRate, inBufBytes)
                    : new AudioRecord(source, sampleRate,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, inBufBytes);
        } catch (Exception e) {
            return PIPELINE_RETRY_SOURCE;
        }
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            return PIPELINE_RETRY_SOURCE;
        }
        if (beatsMic && Build.VERSION.SDK_INT >= 23) {
            Api23.pinScoInput(am, record);
        }

        AudioTrack track;
        try {
            track = Build.VERSION.SDK_INT >= 23
                    ? Api23.createTrack(beatsMic, saver, lowMode,
                            sampleRate, outBufBytes)
                    : new AudioTrack(beatsMic
                                    ? AudioManager.STREAM_VOICE_CALL
                                    : AudioManager.STREAM_MUSIC,
                            sampleRate, AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, outBufBytes,
                            AudioTrack.MODE_STREAM);
        } catch (Exception e) {
            record.release();
            return PIPELINE_RETRY_RATE;
        }
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            record.release(); track.release();
            return PIPELINE_RETRY_RATE;
        }

        if (beatsMic) {
            if (Build.VERSION.SDK_INT >= 23) Api23.pinScoOutput(am, track);
            routeText = "Headphone mic on \u2014 music pauses in this mode";
        } else {
            boolean fellBack = routeText.startsWith("Headphone mic didn't");
            pinBluetoothOutput(am, track);
            if (fellBack) routeText =
                    "Headphone mic didn't connect \u2014 using your phone mic instead";
        }
        // v1.10: do NOT shrink the output buffer below the platform
        // minimum; that starved the Bluetooth HAL and made static.
        int inBufFrames = inBufBytes / 2, outBufFrames = outBufBytes / 2;
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                inBufFrames = record.getBufferSizeInFrames();
                outBufFrames = track.getBufferSizeInFrames();
            } catch (Exception ignored) {}
        }
        bufferLatencyMs = (int) Math.round(1000.0 *
                (frames + outBufFrames / 2.0) / sampleRate);
        latencyText = "Delay check: " + Math.round(1000.0 * frames / sampleRate)
                + " ms chunks \u00b7 mic buffer " + inBufFrames
                + " \u00b7 out buffer " + outBufFrames + " frames";

        short[] in = new short[frames];
        short[] out = new short[frames + 2048];
        float[] floatIn = new float[frames];
        float[] floatOut = new float[frames + 2048];
        EnhancedDsp dsp = new EnhancedDsp(sampleRate, presetSnapshot, beatsMic, saver, lowMode);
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

        // Dual mic: second capture from the phone's own microphone,
        // blended into the headphone-mic audio after time alignment.
        // The headset's own mics arrive as one mono mix over Bluetooth
        // (combined inside the headphones); the phone mic is the second
        // source an app can actually add. Any failure = single mic.
        final DualMicMixer mixer = dual ? new DualMicMixer(sampleRate, saver) : null;
        AudioRecord phoneRecord = null;
        Thread phoneThread = null;
        final boolean[] phoneStop = {false};
        if (dual) {
            dualText = "Dual mic: starting phone mic\u2026";
            phoneRecord = openPhoneMic(am, sampleRate, saver, lowMode);
            if (phoneRecord == null) {
                dualText = "Dual mic unavailable on this phone \u2014 headphone mic only";
            } else {
                final AudioRecord pr = phoneRecord;
                final int pFrames = frames;
                phoneThread = new Thread(() -> {
                    Process.setThreadPriority(lowMode
                            ? Process.THREAD_PRIORITY_URGENT_AUDIO
                            : Process.THREAD_PRIORITY_AUDIO);
                    short[] buf = new short[pFrames];
                    float[] fbuf = new float[pFrames];
                    try {
                        pr.startRecording();
                        while (!phoneStop[0] && !stopFlag) {
                            int r = pr.read(buf, 0, pFrames);
                            if (r <= 0) {
                                if (r == AudioRecord.ERROR_INVALID_OPERATION) break;
                                continue;
                            }
                            for (int i = 0; i < r; i++)
                                fbuf[i] = buf[i] * 0.000030517578125f;
                            mixer.offerSecondary(fbuf, r);
                        }
                    } catch (Exception ignored) {
                    } finally {
                        try { pr.stop(); } catch (Exception ignored) {}
                        pr.release();
                    }
                }, "surroundme-phone-mic");
                phoneThread.start();
            }
        } else {
            dualText = "";
        }

        try {
            record.startRecording();
            track.play();
            long lastRouteCheck = System.currentTimeMillis();
            int successfulReads = 0;
            long routeCheckMs = saver ? 4000 : 1500;
            while (!stopFlag) {
                int read = record.read(in, 0, frames);
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_INVALID_OPERATION) {
                        // Never got audio at this rate/source (classic
                        // CVSD-only SCO): let the caller retry lower.
                        if (successfulReads == 0 && !stopFlag)
                            return PIPELINE_RETRY_RATE;
                        break;
                    }
                    continue;
                }
                successfulReads++;
                if (preset != presetSnapshot) {
                    presetSnapshot = preset;
                    hpAlpha = hpAlphaFor(presetSnapshot, sampleRate);
                    presence = presenceFor(presetSnapshot, beatsMic);
                    dsp.setPreset(presetSnapshot);
                }
                if (enhanced != dspOn) {
                    dspOn = enhanced;
                    dsp = new EnhancedDsp(sampleRate, presetSnapshot, beatsMic, saver, lowMode);
                    modeText = (dual ? "Dual mic · " : beatsMic ? "Headphone mic · " : "Phone mic · ")
                            + (dspOn ? "Enhanced · " : "")
                            + (lowMode ? "Low delay · " : saver ? "Battery Saver · " : "High quality · ")
                            + (sampleRate / 1000) + " kHz";
                }
                float g = gain;
                float peak = 0f;
                boolean limited = false;
                int outCount;
                for (int i = 0; i < read; i++)
                    floatIn[i] = in[i] * 0.000030517578125f;
                if (mixer != null && phoneRecord != null) {
                    mixer.mix(floatIn, read);
                    if (chunkCount == 0) {
                        int dMs = mixer.delayMs();
                        dualText = !mixer.secondaryFlowing()
                                ? "Dual mic: waiting for phone mic\u2026"
                                : dMs < 0 ? "Dual mic: lining up the two mics\u2026"
                                : mixer.blendWeight() >= 0.02f
                                ? "Dual mic on \u00b7 phone mic blended "
                                        + Math.round(mixer.blendWeight() * 100)
                                        + "% \u00b7 aligned ~" + dMs + " ms"
                                : "Dual mic: phone mic held back (no clear match yet)";
                    }
                }
                if (dspOn) {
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
                        float x = floatIn[i];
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
            if (!stopFlag) routeText = "Audio error: " + e.getMessage();
        } finally {
            phoneStop[0] = true;
            if (phoneThread != null) {
                try { phoneThread.join(400); } catch (InterruptedException ignored) {}
            }
            try { record.stop(); } catch (Exception ignored) {}
            try { track.stop(); } catch (Exception ignored) {}
            record.release();
            track.release();
            if (!stopFlag && routeText.startsWith("Stopped after 15 minutes")) {
                new Handler(Looper.getMainLooper()).post(() -> {
                    stopPassthrough();
                    stopSelf();
                });
            }
        }
        return PIPELINE_DONE;
    }

    /** Open the phone's built-in mic for Dual mic. Prefers a plain MIC
     *  source pinned to the built-in mic (API 23+) so the Bluetooth call
     *  link does not steal it; older Android tries MIC and accepts that
     *  some phones may route it to the headset (blend then just matches
     *  itself and confidence weighting keeps it harmless). */
    private AudioRecord openPhoneMic(AudioManager am, int sampleRate,
            boolean saver, boolean lowMode) {
        int frames = lowMode ? Math.max(256, Math.min(512, sampleRate * 16 / 1000))
                : Math.max(128, sampleRate * (saver ? 64 : 32) / 1000);
        int minIn = AudioRecord.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minIn <= 0) return null;
        int bufBytes = Math.max(minIn, frames * 2 * (lowMode ? 2 : 4));
        int[] sources = {MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.CAMCORDER};
        for (int source : sources) {
            try {
                AudioRecord r = Build.VERSION.SDK_INT >= 23
                        ? Api23.createRecord(source, sampleRate, bufBytes)
                        : new AudioRecord(source, sampleRate,
                                AudioFormat.CHANNEL_IN_MONO,
                                AudioFormat.ENCODING_PCM_16BIT, bufBytes);
                if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                    r.release();
                    continue;
                }
                if (Build.VERSION.SDK_INT >= 23) Api23.pinBuiltinMicInput(am, r);
                return r;
            } catch (Exception ignored) {}
        }
        return null;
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
        if (Build.VERSION.SDK_INT >= 24) {
            // UNPROCESSED (9) + its support property arrived in API 24.
            String sup = am.getProperty(
                    "android.media.property.SUPPORT_AUDIO_SOURCE_UNPROCESSED");
            if ("true".equals(sup)) return 9;
        }
        return MediaRecorder.AudioSource.VOICE_RECOGNITION;
    }

    /** Pin output to Bluetooth A2DP/BLE if present; never start SCO.
     *  Pre-API 23 there is no per-device pinning: STREAM_MUSIC routes to
     *  A2DP (SBC or better, negotiated by the stack) automatically. */
    private void pinBluetoothOutput(AudioManager am, AudioTrack track) {
        if (Build.VERSION.SDK_INT >= 23) {
            routeText = Api23.pinBluetoothOutput(am, track);
            return;
        }
        if (am.isBluetoothA2dpOn()) {
            String name = headsetName.length() > 0 ? headsetName : "Bluetooth";
            routeText = "Output: " + name + " (A2DP)";
        } else if (am.isBluetoothScoOn()) {
            routeText = "WARNING: Bluetooth SCO call audio (mono, poor quality). "
                    + "End the call / reconnect headphones for A2DP.";
        } else {
            routeText = "WARNING: no Bluetooth headphones found \u2014 "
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
        if (Build.VERSION.SDK_INT < 26) return; // channels arrived in Oreo
        Api26.createChannel(this, CHANNEL_ID);
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open, piFlags);
        Intent stop = new Intent(this, PassthroughService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, piFlags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("SurroundMe on")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(openPi)
                .addAction(android.R.drawable.ic_media_pause, "Stop", stopPi)
                .setOngoing(true)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setPriority(Notification.PRIORITY_LOW)
                .build();
    }

    /** API 23+ audio-device code, isolated so API 19-22 never loads it. */
    @android.annotation.TargetApi(23)
    static final class Api23 {
        private Api23() {}

        static Object registerDisconnectWatcher(final PassthroughService svc,
                final AudioManager am) {
            android.media.AudioDeviceCallback cb =
                    new android.media.AudioDeviceCallback() {
                @Override public void onAudioDevicesRemoved(
                        android.media.AudioDeviceInfo[] removed) {
                    if (!running) return;
                    boolean btGone = true;
                    for (android.media.AudioDeviceInfo d : am.getDevices(
                            AudioManager.GET_DEVICES_OUTPUTS)) {
                        int ty = d.getType();
                        if (ty == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                                || ty == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                                || ty == 26 /* TYPE_BLE_HEADSET, API 31+ */
                                || ty == 27 /* TYPE_BLE_SPEAKER, API 31+ */) {
                            btGone = false;
                            break;
                        }
                    }
                    if (btGone) {
                        routeText = "Stopped \u2014 headphones disconnected";
                        svc.stopPassthrough();
                        svc.stopSelf();
                    }
                }
            };
            am.registerAudioDeviceCallback(cb, new Handler(Looper.getMainLooper()));
            return cb;
        }

        static void unregisterDisconnectWatcher(AudioManager am, Object cb) {
            try {
                am.unregisterAudioDeviceCallback(
                        (android.media.AudioDeviceCallback) cb);
            } catch (Exception ignored) {}
        }

        static String detectHeadset(AudioManager am) {
            String name = null;
            boolean mic = false;
            try {
                for (android.media.AudioDeviceInfo d : am.getDevices(
                        AudioManager.GET_DEVICES_INPUTS)) {
                    int ty = d.getType();
                    if (ty == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || ty == 26 /* TYPE_BLE_HEADSET */) {
                        mic = true;
                        CharSequence n = d.getProductName();
                        if (n != null && n.length() > 0) name = n.toString();
                    }
                }
                for (android.media.AudioDeviceInfo d : am.getDevices(
                        AudioManager.GET_DEVICES_OUTPUTS)) {
                    int ty = d.getType();
                    if (ty == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                            || ty == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || ty == 26 || ty == 27) {
                        CharSequence n = d.getProductName();
                        if (name == null && n != null && n.length() > 0)
                            name = n.toString();
                        else if (name == null) name = "Bluetooth headphones";
                    }
                }
            } catch (Exception ignored) {}
            headsetName = name != null ? name : "";
            headphoneMicAvailable = mic;
            return name;
        }

        private static android.media.AudioDeviceInfo find(AudioManager am,
                int type, boolean output) {
            for (android.media.AudioDeviceInfo d : am.getDevices(output
                    ? AudioManager.GET_DEVICES_OUTPUTS
                    : AudioManager.GET_DEVICES_INPUTS)) {
                if (d.getType() == type) return d;
            }
            return null;
        }

        static void pinScoInput(AudioManager am, AudioRecord record) {
            android.media.AudioDeviceInfo d = find(am,
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO, false);
            if (d == null) d = find(am, 26, false);
            if (d != null) record.setPreferredDevice(d);
        }

        static boolean pinBuiltinMicInput(AudioManager am, AudioRecord record) {
            // Dual mic: force the phone's own mic even while the Bluetooth
            // call link is up. TYPE_BUILTIN_MIC = 15.
            android.media.AudioDeviceInfo d = find(am, 15, false);
            if (d != null) { record.setPreferredDevice(d); return true; }
            return false;
        }

        static void pinScoOutput(AudioManager am, AudioTrack track) {
            android.media.AudioDeviceInfo d = find(am,
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO, true);
            if (d == null) d = find(am, 26, true);
            if (d != null) track.setPreferredDevice(d);
        }

        static AudioRecord createRecord(int source, int sampleRate, int bufBytes) {
            return new AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(new android.media.AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build())
                    .setBufferSizeInBytes(bufBytes)
                    .build();
        }

        static AudioTrack createTrack(boolean beatsMic, boolean saver,
                boolean lowMode, int sampleRate, int bufBytes) {
            AudioTrack.Builder b = new AudioTrack.Builder()
                    .setAudioAttributes(new android.media.AudioAttributes.Builder()
                            .setUsage(beatsMic
                                    ? android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION
                                    : android.media.AudioAttributes.USAGE_MEDIA)
                            .setContentType(
                                    android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new android.media.AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM);
            if (Build.VERSION.SDK_INT >= 26) {
                b.setPerformanceMode(saver && !lowMode
                        ? AudioTrack.PERFORMANCE_MODE_NONE
                        : AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            }
            return b.build();
        }

        static String pinBluetoothOutput(AudioManager am, AudioTrack track) {
            android.media.AudioDeviceInfo bt = null;
            boolean scoPresent = false;
            for (android.media.AudioDeviceInfo d : am.getDevices(
                    AudioManager.GET_DEVICES_OUTPUTS)) {
                int ty = d.getType();
                if (ty == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || ty == 26 || ty == 27) {
                    bt = d;
                } else if (ty == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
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
                return "Output: " + name + " (A2DP)";
            } else if (am.isBluetoothScoOn() || scoPresent) {
                return "WARNING: Bluetooth SCO call audio (mono, poor quality). "
                        + "End the call / reconnect headphones for A2DP.";
            } else {
                return "WARNING: no Bluetooth headphones found \u2014 "
                        + "sound may play on the phone speaker (feedback risk). "
                        + "Connect your headphones first.";
            }
        }
    }

    /** API 26+ notification channel, isolated for older Android. */
    @android.annotation.TargetApi(26)
    static final class Api26 {
        private Api26() {}
        static void createChannel(Context ctx, String channelId) {
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(channelId) == null) {
                android.app.NotificationChannel ch =
                        new android.app.NotificationChannel(channelId,
                                "Passthrough", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Active passthrough running");
                nm.createNotificationChannel(ch);
            }
        }
    }

    /** API 31+ communication-device routing (BLE headset included). */
    @android.annotation.TargetApi(31)
    static final class Api31 {
        private Api31() {}
        static void setScoCommunicationDevice(AudioManager am) {
            for (android.media.AudioDeviceInfo d
                    : am.getAvailableCommunicationDevices()) {
                if (d.getType() == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || d.getType() == 26 /* TYPE_BLE_HEADSET */) {
                    am.setCommunicationDevice(d);
                    break;
                }
            }
        }
        static void clearCommunicationDevice(AudioManager am) {
            am.clearCommunicationDevice();
        }
    }
}
