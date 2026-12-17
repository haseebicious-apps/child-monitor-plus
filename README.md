# Child Monitor Plus

An open-source, simple, local Wi-Fi baby monitor for Android — rebuilt for overnight reliability, multiple parents listening simultaneously, parent-to-parent walkie-talkie & live call, and 4-digit PIN privacy.

> **Upstream Attribution:** This project is a modified fork of [Child Monitor](https://github.com/rochefort/child-monitor) by Enguerrand de Rochefort, which was itself forked from [Protect Baby Monitor](https://github.com/brarcher/protect-baby-monitor) by Branden Archer. Modified in 2026 under the GNU General Public License v3 (GPLv3).

## Installing & Staying Updated (Obtainium)

You can install signed APKs from the [GitHub Releases](https://github.com/haseebicious-apps/child-monitor-plus/releases) page, or add this repository URL directly to **Obtainium** for automatic updates on all your family devices:

```text
https://github.com/haseebicious-apps/child-monitor-plus
```

## What's Improved in v2.0

- **Reliable Local Wi-Fi Discovery:** Combines active UDP LAN discovery (broadcast + instant unicast replies) with fixed Android `NsdManager` mDNS (`registerServiceInfoCallback` on Android 14+ and a serialized retry queue on Android 5–13), prefers reachable IPv4 addresses, and remembers your recent child device for 1-tap reconnect.
- **Multiple Parents Listening Simultaneously:** Both parents (up to 8 devices) can listen to the same child device at the same time using isolated per-client audio queues so one phone's Wi-Fi blip never stalls another.
- **See Who Else Is Listening:** Each device can be given a friendly name (e.g., *Dad's Phone*, *Mom's Phone*). When another parent joins, every listening parent sees who else is connected, and the child device shows all active listeners.
- **Parent-to-Parent Walkie-Talkie & Live Call:** Press and hold **Hold to Talk** next to another parent's name to send a quick voice message out of their phone's speaker — or tap **Call** for a full-duplex conversation with echo cancellation — all while the baby monitor audio keeps playing smoothly underneath (and the baby's room stays 100% silent!).
- **4-Digit PIN Privacy + Remembered Devices:** Set an optional 4-digit PIN on the child device. New parent devices authenticate once using HMAC-SHA256 challenge-response (with brute-force lockout protection), receive a per-device token, and reconnect automatically in the future without re-entering the PIN. Individual trusted devices can be revoked anytime from the child screen.
- **Overnight Screen-Off Reliability:** Holds `PARTIAL_WAKE_LOCK`, `WifiLock`, and `MulticastLock`, monitors Wi-Fi changes via `NetworkCallback`, uses fast keepalive heartbeats, automatically reconnects after transient Wi-Fi drops, and lets you safely turn the screen off in your child's room.
- **Flexible Light / Dark / System Themes:** Clean Material 3 UI supporting **System**, **Light**, and **Dark** themes, plus an **"Always dark in Child Mode"** option for dark baby rooms. Supports Android 8.0 (API 26) and newer (including the original Pixel XL on Android 10 through modern Android 14+ devices).

## Building & Signing via GitHub Actions

Every push runs `.github/workflows/build.yml` to run Android Lint and upload a debug APK artifact.

To automatically build **signed release APKs** (and attach them to GitHub Releases on `v*` tags), add these four repository secrets under **Settings → Secrets and variables → Actions**:

| Secret | Description |
| --- | --- |
| `SIGNING_KEY_BASE64` | Base64-encoded `.jks` / `.keystore` file (`base64 -w0 release.jks`) |
| `SIGNING_STORE_PASSWORD` | Keystore password |
| `SIGNING_KEY_ALIAS` | Key alias inside the keystore |
| `SIGNING_KEY_PASSWORD` | Private key password |

## License

This project is licensed under the **GNU General Public License v3.0 (GPLv3)** — see [LICENSE](LICENSE).
The G.711 μ-law codec (`G711UCodec.kt`) is from the Android Open Source Project under the Apache License 2.0.
Audio alert originals are from [freesound](https://freesound.org).
