# Built-in Tailscale bridge

This directory contains the Go library embedded in KDE Connect's Android app.
It runs a Tailscale [`tsnet`](https://pkg.go.dev/tailscale.com/tsnet) node in
the app process. It intentionally does not create an Android `VpnService`: only
KDE Connect's own LAN transport is carried over the tailnet. The system VPN
slot and other apps stay untouched.

## What it does

- Authenticates with a `tskey-auth-…` auth key, stores the resulting node
  identity in the app-private `files/tailnet` directory, and exposes a small
  JSON status snapshot.
- Exposes the node's tailnet IP on KDE Connect's TCP port and forwards accepted
  connections to KDE Connect's normal loopback LAN listener. The forwarding
  uses source address `127.77.0.1`, which lets `LanLinkProvider` recognise a
  tailnet-relayed connection as a trusted transport.
- Sends KDE Connect UDP identity packets over the tailnet and returns inbound
  UDP identity packets to `LanLinkProvider`, where the normal pairing protocol
  (TLS 1.2, certificate exchange and `kdeconnect.pair`) continues unchanged.
- Provides a loopback TCP proxy for outbound connections, so the original
  "Add devices by IP" entry can connect to a device's `100.x` address.
- Provides a TCP probe so the custom-device UI's ping indicator works over the
  tailnet.

The auth key is passed to `Bridge.start` for one login attempt only. It is not
stored in SharedPreferences, not logged, and redacted from errors. Node state is
saved by Tailscale under `files/tailnet`, allowing later app starts to reconnect
with an empty key.

## Build

Prerequisites: Go 1.27.3+, Android NDK, Android SDK, and `golang.org/x/mobile`.

```powershell
$env:ANDROID_NDK_HOME = "$env:ANDROID_HOME\ndk\27.2.12479018"
$env:CGO_ENABLED = "1"
go tool gomobile bind '-target=android/arm64,android/amd64' -androidapi=26 `
  -o ..\libs\tailscale-bridge.aar .
```

The resulting `libs/tailscale-bridge.aar` is checked in so an ordinary Gradle
build of the Android project does not need the Go toolchain. The app's
`build.gradle.kts` consumes it with `implementation(files(...))`. The AAR
declares minSdk 26; the app keeps minSdk 23 and overrides the AAR manifest
limit with `tools:overrideLibrary`, while `TailscaleManager` fails gracefully
on Android 8.0 or older and on unsupported ABIs.

## Notes

- Android app UIDs cannot enumerate interfaces through netlink. The Android
  build registers a synthetic `netmon` interface getter from `outboundIP`,
  equivalent to Tailscale's own `androidbin` fallback.
- Tailscale's `logpolicy` requires a usable log directory. `Start` points
  `TS_LOGS_DIR`, `XDG_CACHE_HOME`, `XDG_CONFIG_HOME` and `HOME` to private
  directories under `files/tailnet`; without this, saving would trigger a Go
  panic (`no safe place found to store log state`) and kill the app.
- `tsnet.ListenPacket` requires a concrete tailnet IP, unlike `Listen`. The
  UDP listener is opened only after `TailscaleIPs` is populated; it is
  re-armed on the next status tick if binding fails transiently.
- Tailscale is distributed under the BSD-3-Clause license. This bridge's own
  code is licensed under the same GPL terms as the KDE Connect Android app.
