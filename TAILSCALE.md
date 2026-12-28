# Built-in Tailscale for KDE Connect Android

本 fork 在 KDE Connect Android 内增加了应用内的 Tailscale 节点，不占用系统 VPN 槽位，也不依赖官方 Tailscale App。

## 使用

1. 打开 **设置 → Tailscale**。
2. 填写 **Tailscale 中的设备名**（1–63 个字母、数字或连字符）。
3. 首次连接填写一个 `tskey-auth-…` auth key，点击 **保存并连接**。
   - auth key 只用于本次登录：不会写入 SharedPreferences、不会进日志，出错信息会自动脱敏。
   - 登录成功后，Tailscale 的节点身份保存在应用私有目录 `files/tailnet`；之后只改设备名可以留空 key 直接保存。
4. 状态卡会显示：正在连接 / 已连接到 tailnet（附 100.x tailnet IP）/ 需要登录 / 设备需批准 / 连接失败。
5. 连接后，照常打开 **通过 IP 添加设备**（原版入口），填入 tailnet 中另一台 KDE Connect 设备的 tailnet IP。KDE Connect 的 UDP 身份交换、TLS 握手与 `kdeconnect.pair` 配对协议保持原样。
6. 也支持对端从 tailnet 主动连接本机：节点在 `:1716` 接收身份包并转回 KDE Connect 的 LAN 提供者。

应用内节点只承载 KDE Connect 自身的 LAN transport；其它 App 的系统流量不经过 tailnet，也不会建立 `VpnService`。

## 实现位置

- `tailscale-bridge/`：Go 编写的 `tsnet` 桥接和构建脚本说明；生成的 `libs/tailscale-bridge.aar` 已随项目提供（arm64-v8a + x86_64，minSdk 26）。
- `src/main/java/org/kde/kdeconnect/tailscale/TailscaleManager.kt`：状态、持久化、轮询、本地 TCP 代理和 UDP 桥接。
- `src/main/java/org/kde/kdeconnect/ui/TailscaleSettingsActivity.kt` 与 `.../ui/compose/screen/tailscale/`：设置页。
- `LanLinkProvider.kt`：将 KDE Connect 的原有按 IP 连接流程接到 tailnet（不修改 KDE Connect 配对协议）。
- `DeviceHost.kt`：tailnet 设备的 Ping 可达性显示。

## 本地构建

```powershell
# 重新生成 embeds 的 AAR（需要 Go + Android NDK）
cd tailscale-bridge
go tool gomobile bind '-target=android/arm64,android/amd64' -androidapi=26 -o ..\libs\tailscale-bridge.aar .

# 构建 APK（本机已缓存 Gradle 9.9.3，也可用 gradlew）
gradle :assembleDebug
```

本 fork 以 Android app 1.37.8（versionCode 13708）为基线。已在 MuMu（Android 15, x86_64）验证：设置保存后成功加入 tailnet、显示 IP、仅改设备名可重连；用第二个 `tsnet` 节点验证了 tailnet 上的 UDP 身份交换、TLS 1.2 握手、设备发现和 `kdeconnect.pair` 接受后的 `Pairing done`。

## GitHub Actions 自动同步上游并发布

`.github/workflows/sync-upstream-release.yml` 每小时检查
`KDE/kdeconnect-android` 的最新稳定 `v*` git tag（例如 `v1.37.8`）：

1. 若 fork 还没有 `v1.37.8-tailscale` 这个 GitHub Release，就把该 tag merge 到 `master`（产生 `Merge upstream KDE Connect ...` 提交并推送）再进入构建。若合并冲突，会创建 `Upstream sync conflict: ...` issue 并失败退出，不会发布坏包。
2. 构建 `-PsplitAbis=true` 的 release 变体并校验 ABI 内容，发布三个 APK：
   - `kdeconnect-tailscale-<version>-arm64-v8a.apk`（ARMv8-A / armv8a）
   - `kdeconnect-tailscale-<version>-x86_64.apk`
   - `kdeconnect-tailscale-<version>-universal.apk`
   同时附带 `SHA256SUMS` 和 GitHub Actions artifact。
3. 已存在对应 Release 时自动跳过。也可以在 Actions 页面手动 `workflow_dispatch`。

签名：可选设置 repository secrets `KDE_CONNECT_KEYSTORE_BASE64`、
`KDE_CONNECT_KEYSTORE_PASSWORD`、`KDE_CONNECT_KEY_ALIAS`、
`KDE_CONNECT_KEY_PASSWORD` 使用自己的 release keystore；未设置时 CI 明确使用仓库里的
`debug.keystore` 签名（三个包可相互升级）。所有构建都在 GitHub 托管的 Ubuntu runner 上执行。
