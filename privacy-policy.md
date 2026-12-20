# Privacy Policy for Child Monitor Plus

Child Monitor Plus is a local-network baby monitor for Android.

## Data Collection and Network Traffic

- Child Monitor Plus does not require an account, does not contain analytics or advertising SDKs, and does not connect to any developer-operated or third-party servers.
- All discovery packets, authentication handshakes, baby monitor audio streams, and parent-to-parent intercom audio travel directly over your local Wi-Fi network (or your own VPN, if configured manually).
- Device names, optional 4-digit PIN settings, trusted parent tokens, and your recent child device address are stored locally on your device using Android `SharedPreferences`.

## Permissions

- **Microphone (`RECORD_AUDIO`):** Used on the child device to stream room audio to paired parent devices, and optionally on parent devices when you press Hold to Talk or accept a parent-to-parent call.
- **Camera (`CAMERA`):** Optional on the child device only when you explicitly enable Remote Camera, allowing paired parents to view live video and switch between back and front cameras on demand.
- **Wi-Fi / Network & Multicast (`INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`):** Used to discover devices and stream audio/video on your local network.
- **Notifications, Vibration & Foreground Service (`POST_NOTIFICATIONS`, `VIBRATE`, `FOREGROUND_SERVICE*`, `WAKE_LOCK`):** Used to keep monitoring reliable in the background when the screen is off and to alert you if the connection drops.

## Security Note

PIN authentication uses HMAC-SHA256 challenge-response and per-device tokens to restrict which devices can connect. The audio stream itself is sent over raw TCP on your local network; use a trusted WPA2/WPA3 home Wi-Fi network or an encrypted VPN when connecting remotely.

## Contact

Questions or issues can be reported on the project repository:
https://github.com/haseebicious-apps/child-monitor-plus/issues
