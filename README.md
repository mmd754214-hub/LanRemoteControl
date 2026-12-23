# LAN Remote Control (Offline / Local Android)

A minimal, self-contained native Android remote control app written in Kotlin (Min SDK 26, Compile/Target SDK 35).

- **No cloud servers** — direct peer-to-peer WebSocket connection over local Wi-Fi or Tailscale.
- **No ads, no analytics, no accounts.**
- **Full local control** — 6-digit random PIN auth, brute-force lockout, single-controller limit, and an always-visible **"Stop Sharing"** notification kill-switch on the Host device.

---

## Direct Phone Download (APK)

Download and install the latest pre-built Android APK directly on both phones (Android 8.0 / API 26+):

- **Direct APK Download:** [LanRemoteControl-debug.apk](https://github.com/mmd754214-hub/LanRemoteControl/releases/download/latest-apk/LanRemoteControl-debug.apk)
- **GitHub Releases Page:** [latest-apk](https://github.com/mmd754214-hub/LanRemoteControl/releases/tag/latest-apk)

## PC Browser Controller (Control Phone from PC)

No installation required on PC — download the single offline HTML file and open it in Chrome, Edge, or Firefox:

- **Direct PC Controller Download:** [pc-controller.html](https://github.com/mmd754214-hub/LanRemoteControl/releases/download/latest-apk/pc-controller.html)

1. On your phone, start **Host Mode** and note the **IP**, **Port (`8765`)**, and **6-digit PIN**.
2. On your PC (same Wi-Fi, or Tailscale `100.x.x.x`), double-click `pc-controller.html`, enter IP / Port / PIN, and click **Connect**.
3. Use mouse **click** (tap), **hold** (long press), **drag** (swipe), **scroll wheel**, and **Back (Esc) / Home / Recents** buttons.

---

## Project Structure

```text
LanRemoteControl/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradle/wrapper/gradle-wrapper.properties
└── app/
    ├── build.gradle.kts
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/lanremote/control/
        │   ├── MainActivity.kt               # Mode selector (Host / Controller) & permissions
        │   ├── HostScreenService.kt          # Foreground MediaProjection capture + JPEG streaming
        │   ├── RemoteAccessibilityService.kt # Normalized tap, swipe & Back/Home/Recents injection
        │   ├── WebSocketServerManager.kt     # Embedded WebSocket server + 6-digit PIN auth
        │   ├── ControllerActivity.kt         # Full-screen JPEG viewer + touch coordinate sender
        │   └── NetworkUtils.kt               # LAN / Wi-Fi & Tailscale IPv4 detection
        └── res/
            ├── layout/
            │   ├── activity_main.xml
            │   └── activity_controller.xml
            ├── xml/accessibility_service_config.xml
            ├── drawable/ (ic_cast.xml, ic_stop.xml, ic_launcher_foreground.xml)
            ├── mipmap-anydpi-v26/ (ic_launcher.xml, ic_launcher_round.xml)
            └── values/ (strings.xml, colors.xml, themes.xml, ic_launcher_background.xml)
```

---

## Wire Protocol (Local WebSocket)

Default port: `8765` (`ws://<host-ip>:<port>`)

- **Server → Client (Text JSON)**
  - `{"type":"auth_required"}` — sent immediately on connect (10 s timeout).
  - `{"type":"auth_ok"}` — PIN accepted; binary JPEG frames follow immediately.
  - `{"type":"auth_error","reason":"..."}` — wrong PIN, lockout, or another controller active.
- **Server → Client (Binary)**
  - Raw JPEG screen frame (longest side scaled to ≤ 720 px, quality 55, ~13 FPS max, dropped automatically if socket buffer backs up).
- **Client → Server (Text JSON)**
  - `{"type":"auth","pin":"123456"}`
  - `{"type":"tap","x":0.5,"y":0.5,"duration":60}` (normalized `0.0..1.0`, duration ms)
  - `{"type":"swipe","x1":0.5,"y1":0.8,"x2":0.5,"y2":0.2,"duration":300}`
  - `{"type":"action","action":"back" | "home" | "recents"}`

---

## Build & Run in Android Studio

1. Open **Android Studio** (Ladybug or newer recommended, bundled JDK 17).
2. Choose **Open** and select the `LanRemoteControl` folder.
3. Let Gradle sync (note: `gradle-wrapper.properties` is included; Android Studio will download Gradle 8.9 automatically, or run **Build → Generate Bundles / APKs**).
   - Required SDK components: **Android SDK Platform 35** and **Build Tools**.
   - Minimum device OS: **Android 8.0 (API 26)**.
4. Connect both Android phones via USB (or Wi-Fi debugging) and install the app on **both** devices.

---

## Setup & Testing Over Local Wi-Fi

### 1. On the Host Phone (device being controlled)
1. Open **LAN Remote Control** and keep **Host Mode** selected.
2. Tap **Enable Accessibility Service** → locate **LAN Remote Touch Control** → toggle it **On**.
   > **Android 13–15 sideload note:** If the toggle is greyed out with *"Restricted setting"*, open **Settings → Apps → LAN Remote Control → ⋮ (top right) → Allow restricted settings**, then return to Accessibility Settings and enable it.
3. Confirm both phones are connected to the **same Wi-Fi network** (and AP/Client Isolation is disabled on the router).
4. Note the **Wi-Fi / LAN IP** (e.g., `192.168.1.42`) and port (default `8765`).
5. Tap **Start Host Mode**:
   - Allow notification permission (Android 13+) so the live **"Stop Sharing"** kill-switch notification stays visible.
   - Accept the system **Screen Capture / Start Now** prompt.
6. Read the generated **6-digit Session PIN** displayed on screen (and in the notification).

### 2. On the Controller Phone (device controlling the Host)
1. Open **LAN Remote Control** and switch to **Controller Mode**.
2. Enter the Host's **IP address**, **Port** (`8765`), and **6-digit PIN**.
3. Tap **Connect to Host**.
4. Tap, long-press, or swipe anywhere on the remote image; use the translucent bottom bar for **Back**, **Home**, **Recents**, or **Disconnect**.

---

## Remote Access Over Tailscale (Recommended Over Public Wi-Fi)

Because the app intentionally uses local `ws://` without cloud relays or self-signed cert setup, **do not port-forward port `8765` to the public internet.**

Instead, for encrypted remote access across different networks:
1. Install **Tailscale** on both phones and sign into the same private tailnet.
2. On the Host phone, tap **Refresh IPs** — the `100.x.y.z` **Tailscale IP** appears automatically.
3. On the Controller phone, enter that `100.x.y.z` IP, port `8765`, and the 6-digit PIN.
4. All WebSocket traffic is end-to-end encrypted inside the WireGuard tunnel provided by Tailscale.

---

## Security & Local Kill-Switch Notes

- **Fresh PIN per session:** Generated with `SecureRandom` each time Host Mode starts.
- **Constant-time verification:** Uses `MessageDigest.isEqual` to avoid timing leaks.
- **Brute-force protection:** 5 failed PIN attempts lock authentication for 30 seconds.
- **Single controller:** A second connection is rejected while a controller is already authenticated.
- **Instant PIN rotation:** Tapping **New PIN** immediately disconnects the active controller.
- **Instant kill-switch:** Tapping **Stop Sharing** in the app *or* directly in the ongoing notification immediately stops `MediaProjection`, closes the WebSocket server, and removes the foreground service.
- **Minimal Accessibility scope:** `canRetrieveWindowContent="false"` — the service can only inject gestures and cannot read screen text, passwords, or notifications.
- **Note on secure apps:** Banking apps and DRM video players set `FLAG_SECURE`, which Android intentionally renders as a black frame over `MediaProjection`.
