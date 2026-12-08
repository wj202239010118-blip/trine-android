# Trine Android

Signed Trine Android APK releases.

## 0.0.7

- Added an optional no-Wi-Fi power mode. Once the phone has connected through Wireless debugging, Trine can switch its own adbd to a random local TCP port and reconnect through 127.0.0.1, keeping the phone helper available after Wi-Fi disconnects.
- The local port is scoped to the current phone boot and is restored automatically on later helper reconnects. After a phone restart, reconnect to any Wi-Fi or hotspot once to arm it again.
- Classic ADB authentication uses the existing paired RSA identity, with a one-time public-key authorization fallback when the system requires it.
- Accessibility remains the default phone-operation path, so ordinary phone tasks still do not require ADB.

The local TCP port remains protected by ADB key authentication and is disabled by default.

## 0.0.8

- Added an opt-in temporary local-hotspot bootstrap for re-arming the local ADB port when no external Wi-Fi is available.
- Background boot recovery can now use that hotspot only long enough to reconnect the paired helper, then closes it.
- Added a manual recovery action in Phone operations and a runtime Nearby devices permission request for Android 13+.

## 0.0.9

- Fixed repeated classic-ADB authorization prompts: the helper now authorizes its own key through the shell identity and disables ADB key expiry.
- If adbd still has a stale authorization cache, Trine reissues tcpip once so the daemon reloads the key list before reconnecting.
- Local-port failures now show their actual reason, and chat failures show the underlying model/network error instead of only a generic retry hint.
- When a loopback proxy app is no longer running, model requests fall back to the phone's normal network for that attempt. Remote and LAN proxies are still used strictly.

## 0.0.10

- DeepSeek now prefers deepseek-flash and migrates existing deepseek-v4-pro selections to deepseek-flash while keeping provider keys and role routing intact.
- The Mac device-sync agent no longer hard-codes a local proxy, so closing the proxy app cannot remove the Mac from the cloud device library.
- Missing ADB or phone-helper permissions now present as limited phone control rather than making the whole app appear unavailable.

The app keeps the `com.wangzan101.mika.dev` package id so existing Trine data and credentials survive in-place updates. Android release checks validate package id, signer, version, APK integrity, and SHA-256 before installation.

This project is based on the open-source Mika project and retains its applicable license notices.
