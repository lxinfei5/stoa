# Stoa

A side colonnade: the VPN is already the building. Stoa is the porch.

Android SOCKS5 **server** that does **not** register a `VpnService`. Outbound sockets ride the VPN that is already up (for example VPN by Google on Pixel). Inbound is loopback, reached from a PC with `adb forward`.

## Goal

Expose an existing Android VPN as `127.0.0.1:1080` on a USB-connected computer, without stealing the single `VpnService` slot.

```
PC  →  adb forward tcp:1080 tcp:1080
    →  Stoa SOCKS5 on 127.0.0.1:1080
    →  Socket bound to the VPN Network (or the default net when that *is* the VPN)
    →  public internet via the phone VPN
```

## This is not

- A VPN client (no tun2socks, no second tunnel)
- A “pin to cellular” bypass (that is DataProxy; it would skip Google VPN)
- A hotspot / ICS / Windows TUN product (later, out of tree)

## v1 acceptance

1. Google VPN stays the only key icon. Stoa never adds a second `VpnService`.
2. `curl --socks5-hostname 127.0.0.1:1080 https://ifconfig.me` shows the VPN egress IP, not the home WAN.
3. Turning Google VPN off makes that curl fail (or must not silently use Wi‑Fi/cellular).
4. Unplugging USB makes port 1080 refuse, so the PC can fail over.
5. Excluding Stoa from the VPN must change the egress — proof we bound the right `Network`.

## Shape

| Module | Job |
|--------|-----|
| `socks/` | SOCKS5 with no `android.*` (protocol only) |
| `net/` | Pick the VPN `Network`, `bindSocket`, pause when it drops |
| `app/` | Foreground service, listen `127.0.0.1:1080`, notifications, no extra permissions |

## Build & verify

JDK 17. `./gradlew :app:assembleDebug` for the APK; `./gradlew :socks:test :net:test :app:testDebugUnitTest` for the JVM test suite (protocol vectors, egress epochs, engine end-to-end over loopback). On a bare Windows machine run `powershell -File scripts/setup-windows-build-env.ps1` once. Manual acceptance walkthrough: [`scripts/acceptance.md`](./scripts/acceptance.md).

## Credit (ideas, not code dumps)

- [dataproxy](https://github.com/Sir-MmD/dataproxy) — `Network.bindSocket` + foreground SOCKS, **but** it pins **cellular**, which we must not copy
- [pivot-proxy-android](https://github.com/dmatscheko/pivot-proxy-android) — injectable SOCKS `resolve`/`connect`; we must **not** `protect()` onto a non-VPN net
- Every Proxy (closed) — product behaviour to match, not a dependency

## Agents

Implementation constraints: [`AGENTS.md`](./AGENTS.md) (portable name). [`Agent.markdown`](./Agent.markdown) only points there.

## License

[MIT](./LICENSE). Bundled font: JetBrains Mono, under the [SIL OFL 1.1](./third_party/fonts/JetBrainsMono-OFL.txt).
