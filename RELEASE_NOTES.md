# SurroundMe releases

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
