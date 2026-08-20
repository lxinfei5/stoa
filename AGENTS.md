# AGENTS.md

Stoa is a SOCKS5 **server** on Android. It must never be a VPN client.

Write only what you cannot infer from the tree. Keep this file short. If a rule here and the code disagree, fix the code or this file in the same change — stale rules teach agents to ignore the rest.

## What this repo produces

An app that listens on **loopback SOCKS5** and sends outbound sockets through the **already-running** Android VPN (`Network.bindSocket` on the VPN `Network`). USB `adb forward tcp:1080 tcp:1080` is the PC path.

## Invariants (break any → reject the change)

- Do **not** add `VpnService`, `BIND_VPN_SERVICE`, tun2socks, or a second tunnel.
- Do **not** call `VpnService.protect()` to skip the VPN. That is the opposite of the product.
- Do **not** pin outbound to `TRANSPORT_CELLULAR` (DataProxy’s trick). Cellular pin **bypasses** Google VPN.
- Default listen: `127.0.0.1:1080`. LAN / `0.0.0.0` is opt-in and off by default.
- `socks/` has **no** `android.*` imports. Inject `resolve` and `connect`.
- When the VPN `Network` is gone: **pause / fail closed**. Do not silently use Wi‑Fi or cell.
- No accessibility, SMS, contacts, camera, or `QUERY_ALL_PACKAGES` unless a later spec says so.

## Do / don’t

| Do | Don’t |
|----|--------|
| Bind outbound to the VPN `Network` | Follow “default net” if that net is not the VPN |
| Foreground service + short notification | Rely on a background socket with no notification |
| SOCKS5 `CONNECT` (+ optional RFC1929) | SOCKS4, BIND, MITM, packet inspection |
| Fail if VPN is down | Return home-WAN IPs and call it success |
| Smallest diff for the asked task | Scaffold Play listing, IAP, analytics, “also a VPN mode” |

## Stack (when code exists)

Kotlin, Jetpack Compose, foreground `Service`. JDK sockets on the data path — no OkHttp/Netty on the SOCKS hop.

Commands (Windows: `gradlew.bat`, JDK 17 required):

- `./gradlew :socks:test :net:test :app:testDebugUnitTest` — all JVM unit tests (protocol, egress ledger, engine)
- `./gradlew :app:assembleDebug` — debug APK at `app/build/outputs/apk/debug/app-debug.apk`
- `./gradlew :app:assembleRelease` — R8-optimized APK at `app/build/outputs/apk/release/app-release.apk`; signs with `stoa.storeFile`/`stoa.storePassword`/`stoa.keyAlias`/`stoa.keyPassword` from `local.properties`, falls back to debug keys
- `powershell -File scripts/setup-windows-build-env.ps1` — bare Windows box: fetches JDK 17 + Gradle + Android SDK, writes `local.properties`

## Before you finish a change

1. Confirm the diff does not introduce `VpnService` / `protect()` / cellular pin.
2. If behaviour of egress or listen address changed, update `README.md` acceptance in the same PR.
3. Do not commit secrets, keystores, or captured traffic.

## Pointers (read on demand)

- Product and acceptance: `README.md`
- DataProxy (cellular pin — **wrong egress for us**): https://github.com/Sir-MmD/dataproxy
- Pivot SOCKS core (copy protocol, not their `underlying`/`protect` wiring): https://github.com/dmatscheko/pivot-proxy-android
