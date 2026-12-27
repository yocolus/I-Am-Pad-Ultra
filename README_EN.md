<div align="center">

<img src="https://raw.githubusercontent.com/yocolus/I-Am-Pad-Ultra/master/assets/logo.png" width="88" height="88" alt="I'm Pad Ultra" />

# I'm Pad Ultra

[简体中文](README.md) | English

![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)
![Android API](https://img.shields.io/badge/API-27%2B-brightgreen.svg)
![Mode](https://img.shields.io/badge/Mode-Zygisk%20%7C%20LSPosed-orange.svg)
[![Release](https://img.shields.io/github/v/release/yocolus/I-Am-Pad-Ultra?label=Release)](https://github.com/yocolus/I-Am-Pad-Ultra/releases/latest)

Dual-mode Zygisk & LSPosed module for Android that enables tablet co-login across multiple apps while keeping native phone UI layouts and real hardware identifiers intact.

</div>

---

## Overview

Most mobile apps restrict an account to one phone while permitting a simultaneous tablet session. **I'm Pad Ultra** signs your Android phone in as a companion tablet so multiple devices stay online in parallel:

- **Native Device Integrity**: None of the supported apps spoof `Build.MODEL` or device hardware identifiers, preserving native phone UI layouts and display density.
- **Dual-Mode Architecture**: A single codebase powers both a frameworkless Zygisk module and an LSPosed module. Zygisk loads purely from memory and immediately unloads for non-target apps.
- **Broad App & Clone Support**: Supports 13 mainstream and enterprise apps plus app clones, with automatic signature-based detection for other WeCom private-cloud and exclusive DingTalk custom clients, and per-user scope control for main and dual-app spaces.
- **Low Overhead & Cached Lookups**: QQ, TIM, and Pinduoduo use a zero-hook path on mainstream devices; obfuscated targets are resolved via `DexKit` once and cached until app or hot-patch updates.

---

## Download & Installation

Download matching builds from [GitHub Releases](https://github.com/yocolus/I-Am-Pad-Ultra/releases) or the [LSPosed Modules Repo](https://github.com/Xposed-Modules-Repo/io.github.ezta23x.impadultra/releases):

| Mode | Artifact | Environment | Notes |
| :--- | :--- | :--- | :--- |
| **Zygisk Mode** | `impad.ultra-zygisk-*.zip` | KernelSU / Magisk Zygisk | Standalone without Xposed; includes online update check and WebUI |
| **LSPosed Mode** | `impad.ultra-*-release.apk` | Root + LSPosed / LSPatch | Suitable for existing LSPosed setups with per-app scope selection |

> **Do Not Double-Inject**: Either mode runs all supported apps standalone. **Never enable both Zygisk and LSPosed for the same app simultaneously**; uncheck the app in the previous mode before switching.

### Zygisk Mode
1. Flash `impad.ultra-zygisk-*.zip` in KernelSU (with ZygiskNext / ReZygisk) or Magisk with Zygisk enabled, then reboot.
2. First installation auto-enables installed compatible apps and app clones; upgrades preserve your existing scope. Open the **WebUI** in KernelSU to search or toggle apps and clones per user space, then tap **Save**.
3. Without WebUI, edit `/data/adb/modules/impad_ultra_zygisk/scope.conf`, one package name per line, or use `package@userId` to control main and dual-app spaces independently (e.g. `com.tencent.mm@0`, `com.tencent.mm@999`), then force-stop target apps.

### LSPosed Mode
1. Install `impad.ultra-*-release.apk` and enable the module in LSPosed Manager.
2. Select target apps in the module scope, force-stop them, and relaunch.

---

## Supported Apps

| App | Package Name | Tested Version | Notes |
| :--- | :--- | :--- | :--- |
| **QQ** | `com.tencent.mobileqq` | `9.3.90` | Zero-hook path on mainstream devices, cross-brand support |
| **TIM** | `com.tencent.tim` | `4.1.0` | Shares QQ tablet co-login adapter |
| **WeChat** | `com.tencent.mm` | `8.0.80` | Scopes spoofing to login/auth call chains via stack allowlist; keeps `:push` stable |
| **WeCom** | `com.tencent.wework` | `5.0.13` | Tablet co-login |
| **DingTalk** | `com.alibaba.android.rimet` / `com.alibaba.dingtalk.global` | `9.0.10` / `9.0.110` | Supports both Domestic and Global editions |
| **Xiaohongshu** | `com.xingin.xhs` | `9.54.1` | Tablet co-login |
| **Pinduoduo** | `com.xunmeng.pinduoduo` | `8.35.0` | Zero-hook path across main & `:titan` processes, no DexKit |
| **Enterprise Clients** | `com.airchina.wecompro` / `com.zwfw.YueZhengYi` / `com.cscec.portal` / `cn.powerchina.pact` / `com.tencent.weworklocal`, etc. | — | Air China WeCom, YueZhengYi, CSCEC Portal, PowerChina Pact, JiaojianTong (CCCC WeCom); other custom WeCom & exclusive DingTalk clients auto-adapt by signature (auto-discovered in Zygisk WebUI; check in LSPosed scope to enable) |

---

## Notes & Troubleshooting

- **Framework Traces**: In LSPosed mode, QQ, TIM, and Pinduoduo avoid permanent method hooks, though Xposed framework traces themselves cannot be hidden by the module. Recent QQ versions may still trigger delayed session invalidation when injected by LSPosed; prefer Zygisk mode for QQ (uncheck QQ in LSPosed — other apps can coexist cleanly).
- **Device Compatibility**: Primary testing is performed on Xiaomi devices. OPPO / OnePlus / realme devices rely on OEM fallback adapters and cannot achieve zero residency. Please report issues on other brands or custom ROMs with logs.
- **Environment Hiding**: Pair with standard hiding tools such as Shamiko, Zygisk Assistant, or HMA if target apps detect Root, mounts, or manager packages.
- **Reporting Issues**: Submit device model, ROM, mode, app version, and logs via [GitHub Issues](https://github.com/yocolus/I-Am-Pad-Ultra/issues). In Zygisk WebUI, tap **Copy diagnostic info** for quick reports; for cold-start or complex issues, toggle **Detailed log** on, save, reproduce the issue, and tap the switched **Download diagnostic log** button to export a sanitized `.zip` bundle to `Download/` (turn **Detailed log** off afterwards).

---

## How It Works

- **QQ / TIM / Pinduoduo**: On mainstream devices in Zygisk mode, `preAppSpecialize` applies process-local `/dev/__properties__` Copy-On-Write (COW) overrides and immediately unloads via `dlclose` (zero hooks, zero `.so` residency, no DexKit). In LSPosed mode and Zygisk OEM fallback devices, QQ / TIM prime `PadUtil` via reflection (including post-hotpatch re-priming with immediate startup-hook teardown) and fall back to COW or OEM system-feature hooks only if the layout changes; Pinduoduo uses process-local COW in LSPosed mode and falls back to Java property hooks on ROMs lacking the property slot.
- **WeChat**: Installs hooks after Tinker hot-patch class loading completes, restricting foldable spoofing by call-stack allowlist (falling back gracefully if optional stack anchors are missing on an unknown version) while adapting `:push` reconnection and skipping unrelated subprocesses.
- **WeCom / DingTalk / Xiaohongshu**: Resolves decision points via direct class lookup or `DexKit`, skipping auxiliary render, sandbox, and crash-reporting processes.
- **Signature Cache**: Obfuscated method descriptors resolved by `DexKit` are persisted in host `code_cache` using best-effort cross-process file locking with atomic temp-file replacement, automatically invalidating on app or hot-patch updates.

---

## Building from Source

```bash
# Run unit tests and build Debug / Release APKs
./gradlew testDebugUnitTest assembleDebug assembleRelease

# Build signed Release APK
./gradlew assembleRelease \
  -PreleaseStoreFile=/path/to/keystore.jks \
  -PreleaseStorePassword=<store-password> \
  -PreleaseKeyAlias=<key-alias> \
  -PreleaseKeyPassword=<key-password>
```

See [impad-zygisk/README.md](impad-zygisk/README.md) for the native Zygisk module architecture and build steps.

---

## Credits & License

Inspired by and referencing: [Houvven/I-Am-Pad](https://github.com/Houvven/I-Am-Pad), [SymonChu/I-Am-Pad](https://github.com/SymonChu/I-Am-Pad), and [roro2239/TabletHook](https://github.com/roro2239/TabletHook).

Built with Vibe Coding assistance for refactoring, reverse-engineering analysis, and adaptation.

Licensed under [GPL-3.0](LICENSE).
