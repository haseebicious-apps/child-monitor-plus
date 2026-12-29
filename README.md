# Child Monitor Plus

![Child Monitor Plus](fastlane/metadata/android/en-US/images/featureGraphic.png)

An open-source local Wi-Fi baby monitor for Android. Place one phone in your child's room and listen from one or more parent phones on your home network, with no cloud servers or accounts.

This project is a modified fork of [Child Monitor](https://github.com/rochefort/child-monitor) by Enguerrand de Rochefort, which was forked from [Protect Baby Monitor](https://github.com/brarcher/protect-baby-monitor) by Branden Archer. Modified in 2026 under the GNU General Public License v3 (GPLv3).

## Screenshots

<p align="center">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.jpg" width="22%" alt="Home Screen" />
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.jpg" width="22%" alt="Child Device Mode" />
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.jpg" width="22%" alt="Parent Discovery" />
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4.jpg" width="22%" alt="Parent Listening" />
</p>

## Features

- **Reliable local discovery:** Combines active UDP LAN discovery (broadcast probes with direct unicast replies) with Android `NsdManager` mDNS (`registerServiceInfoCallback` on Android 14+ and a serialized retry queue on Android 8-13). Prefers reachable IPv4 addresses and saves your most recent child device for one-tap reconnect.
- **Multiple parent listeners:** Up to 8 parent phones can listen at the same time. Each connection uses an isolated bounded audio queue so a temporary Wi-Fi drop on one phone does not interrupt other listeners.
- **Live listener presence:** Give each device a custom name (such as Dad's Phone or Mom's Phone). Both the child screen and parent screens show who is currently listening.
- **Parent-to-parent walkie-talkie and call:** Hold the talk button next to another listening parent's name to send a quick voice message out of their phone's speaker, or start a two-way call with echo cancellation. Baby monitor audio keeps playing underneath (gently lowered while the other parent speaks), and parent voice traffic is never played on the child device.
- **Crystal-clear open-source Opus audio:** Automatically streams 48 kHz fullband nursery audio using Android's built-in open-source Opus codec (~24 kbps, less than half the bandwidth of 8 kHz G.711) on Android 10+, with seamless G.711 fallback on Android 8–9.
- **Auto-negotiated hardware HEVC (H.265) & H.264 camera (up to 4K, ≤ 30 fps), zoom, exposure, and red night-light:** Automatically negotiates hardware-accelerated HEVC when both devices support it (~40% lower Wi-Fi traffic and smaller recordings, cleaner dark-room image) with seamless H.264 fallback and low-latency decoding. Preserves each camera's full native aspect ratio (including non-4K front cameras and wide landscape tablets), caps frame rate at ≤ 30 fps for better dark-room light intake, supports GPU pinch-to-zoom and pan, selectable/auto-adaptive quality, live dark-room exposure control, and a sleep-safe **Red**-by-default child screen night-light (with locked White light and sleep-science info). Audio always takes priority over video frames.
- **Optional parent-side 5-minute clip recording:** Record live monitoring directly on the parent device into crash-safe 5-minute `.mp4` (video + audio) or `.m4a` (audio-only) clips saved to `Movies` / `Music → Child Monitor Plus`, with an upfront battery/storage warning, live remaining space readout, and automatic stop below 500 MB free.
- **Opt-in Advanced Remote Rear Flash (for tripod + red-filter setups):** Disabled by default and completely hidden on parent devices until explicitly enabled and verified with a 3-second test flash on the child device (after a red-filter safety guide). Supports 30-second auto-off or Keep On, native multi-level brightness slider where Android supports it (or On/Off on older devices), seamless handoff between torch mode and live rear camera streaming, and automatic turn-off when switching to the front camera.
- **Two-step Talk to Baby Room:** Speak directly out of the child device's speaker behind a safety lock (tap to unlock, then hold to speak, with automatic re-lock so you never wake your child accidentally). Other listening parents hear your voice and see who is speaking to the child's room.
- **Smart Auto-Volume Boost (safety net for lowered phone volume):** Tracks each room's live background noise floor (adapting automatically to fans, AC, or white-noise machines while filtering low-frequency rumble) and immediately raises lowered parent media volume to your chosen target (`80–100%`, safely capped at `65%` on headphones) whenever a cry or sustained child sound is detected. Includes configurable sensitivity (`High`/`Medium`/`Low`), one-tap **Restore**, optional 30s auto-restore after silence, and automatic snooze if you press Volume Down manually.
- **Disconnect safety alarm:** If the audio stream stops or disconnects unexpectedly, the parent device sounds a loud repeating triple-beep alarm (with vibration) until connection recovers or you tap **Silence Alarm**.
- **4-digit PIN protection and trusted devices:** Set an optional 4-digit PIN on the child device. New parent devices authenticate once via HMAC-SHA256 challenge-response (with brute-force lockout), receive a per-device token, and reconnect automatically afterward. Any trusted device can be revoked from the child screen.
- **Overnight background stability:** Holds partial wake, Wi-Fi, and multicast locks, monitors network changes via `NetworkCallback`, uses keepalive heartbeats, reconnects automatically after brief Wi-Fi drops, and works with the screen turned off.
- **Themes:** Supports System, Light, and Dark themes, with an option to always keep Child Mode dark.
- **Compatibility:** Supports Android 8.0 (API 26) and newer.

## Installation

1. **Direct download:** Download the latest `child-monitor-plus-v*.apk` from the [GitHub Releases](https://github.com/haseebicious-apps/child-monitor-plus/releases) page and install it on your devices. GitHub builds include a manual **Check for Updates** button on the home screen so you can install newer releases in one tap.
2. **Automatic updates with Obtainium:** Add this repository URL in [Obtainium](https://github.com/ImranR98/Obtainium):
   ```text
   https://github.com/haseebicious-apps/child-monitor-plus
   ```

## Build Flavors

- `github`: Published on GitHub Releases; includes a manual **Check for Updates** button.
- `fdroid`: Built for F-Droid; excludes all update-checking code and `REQUEST_INSTALL_PACKAGES` so F-Droid handles updates and the app makes zero external internet requests.

## Running Over a VPN

If your phones are not on the same local Wi-Fi network, you can connect over a private VPN (such as WireGuard or Tailscale). Expand **Manual IP / VPN** on the parent screen and enter the child device's VPN IP address and port (default `10000`).

## License

Child Monitor Plus is licensed under the **GNU General Public License v3.0 (GPLv3)**. See [LICENSE](LICENSE).

`G711UCodec.kt` is derived from the Android Open Source Project under the Apache License 2.0.
