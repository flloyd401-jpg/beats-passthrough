# SurroundMe releases

## v1.10
- Static fix: v1.9 was just static on real hardware. Root causes fixed: 128-frame chunks with minimum/shrunk output buffers starved the Bluetooth audio HAL (underrun static), and Dual mic's second capture fought the Bluetooth call link. Now: 256+ frame chunks, 3 chunks of buffer headroom, output buffer never shrunk below platform minimum, 256-point cleanup, exciter removed, gentler suppression/EQ/auto-level.
- Dual mic is OFF by default and forced off once on upgrade (toggle remains for testing, blend capped lower with stricter match).
- Hear the surroundings around you, in any situation and environment. Android 4.4+.

## v1.9
- Hear the surroundings around you, in any situation and environment.
- Much clearer, less cloudy voices on Beats and every other headphone mic (and the phone mic): decision-directed spectral cleanup tuned for speech, stronger de-mud + presence/consonant lift, careful harmonic exciter that adds back brightness the Bluetooth call link strips, smarter auto-level and gate.
- Low delay now aggressive for both mics by default: 128-256 frame chunks, smallest buffers, low-latency output, urgent thread, 128-point cleanup. Uses a bit more battery; toggle off for gentler battery with more delay. Bluetooth link delay itself remains.
- Dual mic (new toggle, on by default with Headphone mic): also listens through the phone mic and blends the two, time-aligned by cross-correlation and weighted by match confidence, for clearer voices. Honest note: headphones already combine their own mics into one mono signal before sending it over Bluetooth — no app can get those separately — so Dual mic adds the phone as the second ear. Falls back to headphone mic only if the phone mic cannot open or does not match. Uses a bit more battery; keep the phone uncovered.

## v1.8
- Now runs on Android 4.4 (API 19) and up, down from Android 8.0 — older phones and tablets included, same features.
- Older Bluetooth headsets: headphone mic tries 16 kHz (mSBC) first, then falls back to 8 kHz (CVSD, the original call codec); phone mic falls back through 44.1/16/8 kHz. A2DP music link negotiates SBC or better in the Bluetooth stack as before.
- Old-Android fallbacks: Bluetooth profile detection + disconnect stop, legacy audio routing, classic installer on Android 4.4, TLS 1.2 enabled for update checks.
- Honest limits on very old Android: no BLE/LE Audio headset routing (needs Android 12+), no per-device audio pinning before Android 6, headphone-mic sound is call-quality and duller at 8 kHz CVSD, and update checks depend on the old phone's certificate store still trusting GitHub.

## v1.7
- New name: SurroundMe (formerly Beats Passthrough) — same app, updates install right over the old version.
- Hear the room through any Bluetooth headphones with a mic; new generic headphones icon, no brand logo.

## v1.6
- Works with any Bluetooth headphones that have a mic — Beats, AirPods, Sony, Bose and more (generic SCO/HFP + BLE headset detection, any brand).
- Shows your connected headphones by name and whether a headphone mic was found; falls back to Phone mic plainly if not.
- Labels now say Headphone mic; Low delay, Enhanced sound and Battery Saver unchanged.

## v1.5
- Low delay Beats mic (on by default): 256-frame chunks, smallest mic/output buffers, low-latency output, urgent audio thread, lighter 256-point cleanup — voices feel much more in sync.
- Tradeoff: uses a bit more phone + Beats battery. Turn Low delay off in the app for gentler battery with more delay; Battery Saver still applies to Phone mic.

## v1.4
- Enhanced sound (on by default, A/B toggle): Beats-mic audio cleaned up on the phone — spectral noise suppression, wind/rumble cut, de-mud + voice presence lift, auto level, noise gate, limiter.
- Gentler on Beats battery: bigger buffers in Battery Saver, no extra polling, auto-stop after 15 minutes of quiet (toggle), stops on disconnect. Phone mic remains gentlest on Beats battery; Beats mic uses call-link power, minimized.

## v1.3
- Updates itself from GitHub releases (flloyd401-jpg/beats-passthrough), like Couch Commander: auto-check about 40 seconds after opening (on by default), manual Check for updates, what's-new latest only, download + install in-app with signature check.
- Beats mic / Phone mic choice, clearer less-cloudy audio, friendlier UI, ultra-low-power Battery Saver.

## v1.2
- Beats mic (Bluetooth call link) or Phone mic choice, clearer audio, friendlier UI.

## v1.1
- Ultra-low-power Battery Saver on by default.

## v1.0
- First release: phone-mic transparency-style passthrough for Beats Studio3.
