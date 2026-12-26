# Beats Passthrough

![Beats Passthrough icon](docs/icon.png)

Transparency-style active passthrough for Beats Studio3 (which has ANC but no
transparency mode and signed/closed firmware): the phone microphone picks up
the room and plays it into the Bluetooth headphones with the lowest latency
Android allows.

- Package: `com.tookus.beatspassthrough`, minSdk 26, targetSdk 34
- In-app updates from GitHub releases (flloyd401-jpg/beats-passthrough): auto-check ~40s after opening (default on), manual check, what's-new latest only, PackageInstaller install with signature verification.
- Latest release: https://github.com/flloyd401-jpg/beats-passthrough/releases/latest
- Low delay Beats mic ON by default (v1.5): 256-frame chunks, smallest buffers, low-latency output, lighter 256-point cleanup. Uses a bit more battery; toggle off for gentler battery/more delay.
- Enhanced sound ON by default (A/B toggle): FFT spectral noise
  suppression (minima-tracked noise estimate, Wiener gain, smoothing),
  wind/rumble cut, de-mud dip 200-400 Hz, presence lift 2-5 kHz, slow
  AGC, adaptive noise gate, peak limiter. Beats mic is 16 kHz mSBC, so
  enhancement cleans within that ceiling — it cannot invent detail above
  ~8 kHz. Conversation is the clarity preset/default.
- Beats battery: Phone mic (A2DP) is gentlest on the Beats. Beats mic
  inherently uses Bluetooth call-link power (like a phone call); minimized
  with Battery Saver buffers, no polling/keepalives, disconnect auto-stop,
  and stop-after-15-minutes-of-quiet (default on, toggleable).
- Mic choice: Phone mic (default, A2DP, music mixes) or Beats mic
  (Bluetooth HFP/SCO call link, VOICE_COMMUNICATION, 16 kHz mSBC;
  music pauses, call-quality; 6 s connect timeout falls back to phone mic
  with a plain status). Choice remembered.
- Clearer phone audio: gentler high-pass (60-70 Hz), presence shelf
  lifting 2-5 kHz, limiter only on peaks (0.88), Conversation/Room
  24 kHz in Battery Saver.
- Battery Saver ON by default (ultra low power): adaptive sample rate
  (24 kHz Conversation/Room, 16 kHz Outdoors/Beats mic), 1024-frame chunks, ~4-chunk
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

- The mic is the phone's, not the headphones': keep the phone out of a
  pocket, mic unobstructed, ideally chest/desk height. Stereo direction
  cues are lost (mono mic duplicated to both ears).
- Bluetooth A2DP adds roughly 100–200 ms on top of phone buffers (~20–40 ms High quality; Battery Saver adds roughly 60–130 ms more from larger chunks/buffers)
  buffers. Voices will feel slightly delayed/echoey against ANC leakage;
  this is a hardware/codec limit, not fixable in software on Studio3.
- Feedback: the limiter caps runaway, but at high gain with the phone near
  an ear cup you can still get squeal. Start at 100% and raise slowly.
- Music: passthrough is a media stream, so it normally mixes with music
  apps. Some apps duck or pause when the mic opens; that is their choice.
- This does not modify the Beats firmware; ANC stays as-is. Turn ANC OFF on the Studio3 for passthrough (double-press power); ANC on fights the passthrough. Originally: turn ANC on
  for the full effect, or on to blend with
  natural leakage.

## Build

`./build.sh` — aapt2 + javac + d8 + zipalign + apksigner, no Gradle.
Signs with `release/beats-passthrough.keystore` (generated locally on first
build, password in `release/keystore-password.txt`; never commit either).
Output: `~/workspace/your_files/Beats-Passthrough.apk`.

## License

MIT © Justin Greene. See [LICENSE](LICENSE).
