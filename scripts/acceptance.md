# v1 acceptance — manual walkthrough

Maps 1:1 to the acceptance list in `README.md`. Prereqs: phone with the VPN (e.g. VPN
by Google) connected, Stoa installed and started (notification says "Serving"), USB
debugging on.

On the PC:

```
adb forward tcp:1080 tcp:1080
```

## 1. Google VPN stays the only key icon

Look at the status bar: exactly one VPN key icon, present before and after starting
Stoa. Stoa must never appear in Settings → Network → VPN.

## 2. curl shows the VPN egress IP

```
curl https://ifconfig.me                                   # home WAN IP (baseline)
curl --socks5-hostname 127.0.0.1:1080 https://ifconfig.me  # must differ: VPN egress IP
```

The two IPs must differ, and the second must match what the phone itself sees (open
ifconfig.me in the phone browser to compare).

## 3. VPN off ⇒ fail closed

Turn the VPN off on the phone. Stoa's notification flips to "Paused — waiting for VPN
network". Then:

```
curl --socks5-hostname 127.0.0.1:1080 https://ifconfig.me
```

Must fail fast with a SOCKS error (curl: "connection refused"/"general SOCKS server
failure" family — we reply 0x03, network unreachable). It must never print the home
WAN or cellular IP. Turning the VPN back on resumes service without restarting Stoa.

## 4. USB unplug ⇒ port refuses

Unplug the cable:

```
curl --socks5-hostname 127.0.0.1:1080 https://ifconfig.me
```

Fails with connection refused (the adb forward is gone), so a PC-side failover can
detect it. Replug + `adb forward` again restores service.

## 5. Excluding Stoa from the VPN changes the egress

If the VPN app supports per-app exclusion, exclude Stoa (dev.stoa) and repeat the curl.
The result must change: either a fail-closed SOCKS error (bind to the VPN network is no
longer permitted) or — depending on the VPN's exclusion semantics — anything but a
silent success showing the same VPN IP. This proves outbound sockets ride the bound VPN
`Network`, not the default route. Re-include Stoa afterwards.

## Known limitation (documented, not a defect)

LAN mode (opt-in) on an unplugged, idle phone is subject to Doze; the USB workflow is
immune because a USB-attached phone is charging and Doze does not engage. No wakelocks
are held by design (battery-first).
