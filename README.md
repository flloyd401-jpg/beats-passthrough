# SurroundMe

![SurroundMe icon](docs/icon.png)

Hear the surroundings around you, in any situation and environment.

Transparency-style active passthrough for **any Bluetooth headphones with a
mic** — Beats (e.g. Studio3, which has ANC but no transparency mode), Apple
AirPods and other Apple headphones, Sony, Bose and any other brand. Generic
SCO/HFP + BLE headset detection shows the connected headphones by name and
whether a headphone mic was found; if there is no mic it falls back to the
phone microphone, which picks up the room and plays it into the headphones
with the lowest latency Android allows.

- Package: `com.tookus.beatspassthrough`, minSdk 19 (Android 4.4+), targetSdk 34
- In-app updates from GitHub releases (flloyd401-jpg/beats-passthrough): auto-check ~40s after opening (default on), manual check, what's-new latest only, PackageInstaller install with signature verification (classic installer intent on Android 4.4, TLS 1.2 explicitly enabled there for GitHub).
- Old Android / old Bluetooth (v1.8): minSdk 19. API 23+ code (AudioDeviceInfo/Callback, builders, preferred-device pinning) isolated in Api23, notification channels in Api26, communication-device/BLE routing in Api31; older versions use Bluetooth HEADSET/A2DP profile detection, ACL-disconnect auto-stop, legacy AudioRecord/AudioTrack constructors and stream routing. Headphone mic retries 16 kHz mSBC -> 8 kHz CVSD; phone mic retries 48/44.1/16/8 kHz and UNPROCESSED -> VOICE_RECOGNITION -> MIC sources. A2DP codec (SBC/AAC/etc.) is negotiated by the Bluetooth stack; Android gives apps no codec choice. Degraded on old versions: no BLE/LE Audio routing pre-Android 12, no per-device pinning pre-Android 6, 8 kHz CVSD is duller, update checks need the old cert store to trust GitHub.
- Latest release: https://github.com/flloyd401-jpg/beats-passthrough/releases/latest
- Low delay ON by default for BOTH mics (v1.9, aggressive): 128-256
  frame chunks (~5-8 ms), minimum mic/output buffers, low-latency
  AudioTrack, urgent audio thread, 128-point cleanup FFT (256 @48 kHz),
  no extra queueing. Uses a bit more phone + headphone battery; toggle
  off for gentler battery/more delay. Bluetooth link delay itself
  (A2DP ~100-200 ms, SCO call link) cannot be removed in software.
- Enhanced sound ON by default (A/B toggle, v1.9 clarity chain): FFT
  spectral noise suppression (minima-tracked, speech-presence-gated noise
  estimate; decision-directed a-priori-SNR gain, Ephraim-Malah family),
  wind/rumble cut, stronger de-mud dip 200-400 Hz, presence lift 2-5 kHz
  plus consonant lift ~5.5 kHz, careful harmonic exciter (soft-saturated
  high-passed copy mixed low, voice-gated) that adds back brightness the
  dull call link strips, AGC (faster up than down), adaptive noise gate,
  peak limiter. Same chain for Beats, AirPods, Sony, Bose, any headphone
  mic, and the phone mic. Headphone mic is 16 kHz mSBC, so enhancement
  cleans within that ceiling — it cannot invent detail above ~8 kHz.
  Conversation is the clarity preset/default.
- Dual mic (v1.9, toggle, on by default with Headphone mic): headphone
  mic + phone mic captured simultaneously, phone signal delayed by the
  offset found via normalized cross-correlation (search 0-220 ms,
  speech-band differenced, re-estimated periodically; coarser/cheaper in
  Battery Saver), RMS level-matched and blended up to ~40% weighted by
  correlation confidence (held back when no clear match). Phone mic is
  pinned to the built-in mic on Android 6+; any failure falls back to
  headphone mic only with a plain status. Honest hardware note: a
  Bluetooth headset sends ONE mono mix — its own multiple mics are
  combined inside the headphones before sending, and Android never sees
  them separately, so no app can combine those individually. Dual mic
  adds the phone as the second ear instead. Uses a bit more battery.
- headphone battery: Phone mic (A2DP) is gentlest on the headphones. Headphone mic
  inherently uses Bluetooth call-link power (like a phone call); minimized
  with Battery Saver buffers, no polling/keepalives, disconnect auto-stop,
  and stop-after-15-minutes-of-quiet (default on, toggleable).
- Mic choice: Phone mic (default, A2DP, music mixes) or Headphone mic
  (Bluetooth HFP/SCO call link, VOICE_COMMUNICATION, 16 kHz mSBC;
  music pauses, call-quality; 6 s connect timeout falls back to phone mic
  with a plain status). Choice remembered.
- Clearer phone audio: gentler high-pass (60-70 Hz), presence shelf
  lifting 2-5 kHz, limiter only on peaks (0.88), Conversation/Room
  24 kHz in Battery Saver.
- Battery Saver ON by default (ultra low power): adaptive sample rate
  (24 kHz Conversation/Room, 16 kHz Outdoors/Headphone mic), 1024-frame chunks, ~4-chunk
  buffers, mono in/out, deep-buffer output, normal audio priority, level
  meter ~4x/sec, UI poll 1x/sec. Rough estimate 1-2% battery/hour.
- Battery Saver OFF = High quality: 48 kHz, 512-frame chunks, low-latency
  output, urgent audio priority. Rough estimate 3-5% battery/hour.
- AudioRecord (UNPROCESSED if supported, else VOICE_RECOGNITION, else MIC)
  -> high-pass -> gain -> soft limiter/compressor -> AudioTrack (USAGE_MEDIA)
- Preferred output pinned to Bluetooth A2DP/BLE headset when present;
  warns if the route falls to SCO (mono call audio) or the phone speaker
- Foreground service (microphone type); partial wake lock held ONLY while
  the screen is off (released when screen on), no alarms/network — doze
  friendly. Notification has a Stop action.
- Auto-stops the mic when Bluetooth headphones disconnect
- Gain slider 0–300%, live route + buffer-latency readout

## Limits (honest)

- Phone-mic mode: keep the phone out of a pocket, mic unobstructed, ideally chest/desk height. Headphone-mic mode hears from your ears. Stereo direction cues are lost (mono).
- Bluetooth A2DP adds roughly 100–200 ms on top of phone buffers (~20–40 ms High quality; Battery Saver adds roughly 60–130 ms more from larger chunks/buffers)
  buffers. Voices will feel slightly delayed/echoey against ANC leakage;
  this is a hardware/codec limit, not fixable in software over Bluetooth.
- Feedback: the limiter caps runaway, but at high gain with the phone near
  an ear cup you can still get squeal. Start at 100% and raise slowly.
- Music: passthrough is a media stream, so it normally mixes with music
  apps. Some apps duck or pause when the mic opens; that is their choice.
- This does not modify headphone firmware; ANC stays as-is. Turn ANC OFF for passthrough (Beats Studio3: double-press power); ANC on fights the passthrough.

## Build

`./build.sh` — aapt2 + javac + d8 + zipalign + apksigner, no Gradle.
Signs with `release/beats-passthrough.keystore` (generated locally on first
build, password in `release/keystore-password.txt`; never commit either).
Output: `~/workspace/your_files/SurroundMe.apk` (also copied to `Beats-Passthrough.apk`).
Formerly Beats Passthrough; package `com.tookus.beatspassthrough` and repo/updater URL unchanged so updates install over older versions.

## License

MIT © Justin Greene. See [LICENSE](LICENSE).
