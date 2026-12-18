<p align="center"><img src="docs/assets/wave.svg" width="100%" alt="Volna — a local proxy for Telegram on Android"></p>
<p align="center"><img src="docs/assets/version.svg" alt="2.7.13"> <img src="docs/assets/platform.svg" alt="Android 8+"> <img src="docs/assets/license.svg" alt="MIT"> <img src="docs/assets/build.svg" alt="Gradle"></p>

If you are using 2.7.7, install this APK manually once. The new Volna app installs alongside the old one and receives future releases through Check for updates.
<p align="center"><a href="../../releases/latest">Download APK</a> · <a href="README.md">Русский</a> · <a href="https://t.me/TgUnlock2026">Project channel</a></p>

Volna runs a proxy on your phone. Choose a route, tap **Connect**, then **Open Telegram** and accept the proxy in Telegram. Standard and imported profiles share an authenticated SOCKS5 address. Confirm it once if Telegram still uses the previous MTProto entry, or if you change the local port. Android 8 or later, ARM64, ARMv7, or x86_64.

| Route | Transport |
| --- | --- |
| Standard | Local SOCKS5 → MTProto over WebSocket through Cloudflare on port 80. Telegram's MTProto encryption remains active. This hop has no additional TLS layer. |
| Profiles | Authenticated local SOCKS5 → Xray. VLESS Reality supports TCP, XHTTP and gRPC. VLESS over WebSocket uses TLS. Hysteria 2 uses QUIC. |
| Direct over VPN | When enabled, new connections use the VPN assigned to Volna. The local listener keeps its address. Existing streams keep their original route while it is reachable. |

### Subscriptions and updates

Paste one profile URI per line or an HTTPS subscription URL under **Profile → Add profile**. Plain text and Base64 lists are supported. Refresh or delete a subscription from profile management. Private imports are encrypted with an Android Keystore key.

Import errors stay on screen. Tap **OK** to return to the original input. For partially accepted lists, use **Edit** to fix the first rejected line. Keep subscription URLs and passwords private.

The official APK includes an offline starter catalog. Foreground checks fetch signed revisions from the project website. Invalid or stale revisions leave the last accepted catalog in place. You can refresh manually or change the website address in Settings.

App updates use a patch if one matches the installed APK. Otherwise, the app downloads the full APK from the same website. Before opening the Android installer, the app verifies the manifest signature, hashes, package identity, and signing certificate. When notifications are enabled, Android also checks for updates in the background. Tap the notification to open the update screen.

### Home screen widget and fallback

The fallback picker lists every profile. Lists with more than 16 rows include a search field. The primary profile is labelled and disabled. If you make the fallback your primary, choose a new fallback.

The fallback stays online while Volna tests the primary route. The first check is scheduled after five minutes, with later checks spaced up to twenty minutes apart. Volna switches back after Telegram replies on the primary route. Enable **Cycle through profiles** to try other saved profiles if the configured fallback fails. A manual port change is available in **Settings → Proxy port**.

Add the Volna widget from the Android launcher. Tap the wave to start or stop the proxy. Widen the widget to see the active profile and open Telegram. The traffic status appears after the proxy receives data.


Restore the previous catalog in Updates or restore a subscription from its profile management menu. After an app crash, Settings offers a local report that you can copy manually.

### On screen

| Home · light | Settings · dark |
| :---: | :---: |
| <img src="docs/assets/screen-light.png" width="220" alt="Home screen in light mode"> | <img src="docs/assets/settings-dark.png" width="220" alt="Settings in dark mode"> |

<details><summary>Connect, switch routes, change themes and open the wave scene</summary>

Five quick taps on the project name open the wave animation. The home screen includes a step-by-step guide. Project support is available in settings. Animations respect the device motion setting.

</details>

### VPN routing

Android assigns a default network per application. Include Volna in your VPN's per-app list if you use split tunneling. A Telegram-only VPN does not cover the local proxy's outgoing sockets. Standard forwards new DC connections through the selected VPN network. In profile mode, Volna selects a route for each new connection. Xray uses temporary local identifiers to distinguish a profile connection from a direct connection. When Android removes the old network, TCP streams using it may need to reconnect.

### Build from source

On Linux, install JDK 17, Go 1.27.3, and Rust stable. Set `ANDROID_HOME` to your Android SDK, then run:

```sh
sdkmanager "platforms;android-34" "build-tools;35.0.0" "ndk;27.2.12479018"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
bash native-core/build-android.sh
bash scripts/build-xray-armv7.sh
./gradlew assembleDebug
```

Find the APK in `app/build/outputs/apk/debug/`. Both Xray downloads are pinned by SHA-256. Manual imports work in a self-signed build. This repository includes the route file for Standard and three public German VLESS profiles. Its update feed and online catalog must use its own signing identity. [Release packaging](docs/RELEASE.md)

```text
Kotlin views → Java foreground service ← Android default network
                  ├─ Standard → Rust / JNI → WebSocket or direct TCP
                  └─ SOCKS5  → Xray       → profile or direct TCP
```

The UI lives in `app/src/main/kotlin`, service and transports in `app/src/main/java`, Rust crypto in `native-core`, and release tooling in `scripts`.

### Credits and contributing

Volna and the inherited TG Proxy 2026 code by Genuys use MIT. Xray-core is MPL 2.0. Kotlin and the Gradle Wrapper use Apache 2.0. Dependency and icon notices ship in the APK. The Cloudflare routing reference is tg-ws-proxy-android 1.13.0 (GPLv3). Subscription behavior was compared with exitFy 4.5.1. [License](LICENSE) · [Notices](app/src/main/assets) · [Xray](https://github.com/XTLS/Xray-core/tree/v26.10.31) · [tg-ws-proxy-android](https://github.com/malordin/tg-ws-proxy-android/tree/v1.13.0)

For bug reports, include Android version, route, network type and steps to reproduce. For VPN issues, include whether the VPN covers Volna. [Project chat](https://t.me/TgUnlock2026CHAT) · [Changelog](CHANGELOG.md)
