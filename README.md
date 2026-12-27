<div align="center">

<img src="https://raw.githubusercontent.com/yocolus/I-Am-Pad-Ultra/master/assets/logo.png" width="88" height="88" alt="I'm Pad Ultra" />

# I'm Pad Ultra

简体中文 | [English](https://github.com/yocolus/I-Am-Pad-Ultra/blob/master/README_EN.md)

![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)
![Android API](https://img.shields.io/badge/API-27%2B-brightgreen.svg)
![Mode](https://img.shields.io/badge/Mode-Zygisk%20%7C%20LSPosed-orange.svg)
[![Release](https://img.shields.io/github/v/release/yocolus/I-Am-Pad-Ultra?label=Release)](https://github.com/yocolus/I-Am-Pad-Ultra/releases/latest)

面向 Android 的 Zygisk 与 LSPosed 双模式平板协同登录模块，在手机上启用多应用平板端同时在线，同时保留手机原生界面排版与真实硬件标识。

</div>

---

## 概览

多数移动应用限制同一账号仅能在一台手机登录，但允许与一台平板同时在线。**I'm Pad Ultra** 让当前手机以平板协同端身份接入目标应用，实现多设备消息同步：

- **保留真机环境**：全部支持应用均不修改 `Build.MODEL` 等机型参数，保留原生手机排版、屏幕密度与设备硬件标识。
- **Zygisk / LSPosed 双模式**：一套代码同时提供免框架 Zygisk 模块与 LSPosed 模块，Zygisk 版纯内存加载、未启用应用即刻卸载放行。
- **多应用与多开分身**：原生适配 13 款主流及政企应用与多开分身，支持按特征自动识别其余企微私有化与专属钉钉定制端，并按用户空间独立开关主空间与双开分身。
- **低侵入与自动缓存**：主流机型 QQ / TIM 与拼多多走零 Hook 路径；需要解析混淆方法的宿主仅在首次冷启动或更新后扫描并缓存。

---

## 下载与安装

可在 [GitHub Releases](https://github.com/yocolus/I-Am-Pad-Ultra/releases) 或 [LSPosed 模块仓库](https://github.com/Xposed-Modules-Repo/io.github.ezta23x.impadultra/releases) 下载对应构建产物：

| 模式 | 下载产物 | 运行环境 | 适用说明 |
| :--- | :--- | :--- | :--- |
| **Zygisk 模式** | `impad.ultra-zygisk-*.zip` | KernelSU / Magisk Zygisk | 独立运行，无需 Xposed 框架，支持在线检查更新与 WebUI |
| **LSPosed 模式** | `impad.ultra-*-release.apk` | Root + LSPosed / LSPatch | 适合已部署 LSPosed 的设备，按应用勾选作用域 |

> **切勿双开**：两种模式均可独立运行全部支持应用，**请勿在 Zygisk 与 LSPosed 中同时对同一应用生效**，切换模式前请先在原模式取消勾选。

### Zygisk 模式
1. 在 KernelSU（搭配 ZygiskNext / ReZygisk）或已开启 Zygisk 的 Magisk 中刷入 `impad.ultra-zygisk-*.zip` 并重启。
2. 首次刷入自动识别并启用本机已安装的兼容应用与多开分身，升级刷入保留既有配置。在 KernelSU 模块列表打开 **WebUI** 可搜索、按用户空间独立开关应用与分身，点击 **「保存」** 即生效。
3. 无 WebUI 环境可直接编辑 `/data/adb/modules/impad_ultra_zygisk/scope.conf`，每行填写一个包名，或使用 `包名@用户ID` 区分主空间与双开分身（如 `com.tencent.mm@0`、`com.tencent.mm@999`），保存后强行停止目标应用重开。

### LSPosed 模式
1. 安装 `impad.ultra-*-release.apk` 并在 LSPosed 管理器中启用模块。
2. 在作用域中勾选目标应用，强行停止对应应用后重新打开。

---

## 支持应用

| 应用 | 包名 | 验证版本 | 备注 |
| :--- | :--- | :--- | :--- |
| **QQ** | `com.tencent.mobileqq` | `9.3.90` | 主流机型零 Hook 路径，全品牌适配 |
| **TIM** | `com.tencent.tim` | `4.1.0` | 复用 QQ 平板协同登录适配 |
| **微信** | `com.tencent.mm` | `8.0.80` | 优先按调用栈白名单限定登录与认证链路，同步保活 `:push` |
| **企业微信** | `com.tencent.wework` | `5.0.13` | 平板协同登录 |
| **钉钉** | `com.alibaba.android.rimet` / `com.alibaba.dingtalk.global` | `9.0.10` / `9.0.110` | 国内版与国际版（DingTalk）均支持 |
| **小红书** | `com.xingin.xhs` | `9.54.1` | 平板协同登录 |
| **拼多多** | `com.xunmeng.pinduoduo` | `8.35.0` | 零 Hook 路径，覆盖主进程与 `:titan` 等子进程，免 DexKit |
| **政企定制端** | `com.airchina.wecompro` / `com.zwfw.YueZhengYi` / `com.cscec.portal` / `cn.powerchina.pact` / `com.tencent.weworklocal` 等 | — | 国航之翼、粤政易、中建门户、中电建、交建通；其余企微私有化及专属钉钉定制端自动特征适配（Zygisk WebUI 自动归入兼容列表，LSPosed 勾选作用域即可生效） |

---

## 注意事项与反馈

- **框架痕迹说明**：LSPosed 模式下主流机型 QQ / TIM 与拼多多同样走免常驻 Hook 路径，但 Xposed 框架本身的注入痕迹无法由模块消除。实测新版 QQ 在 LSPosed 模式下仍可能因框架注入触发延迟风控掉线，建议 QQ 优先使用 Zygisk 模式（并在 LSPosed 中取消勾选 QQ，其余应用可正常共存）。
- **品牌兼容性**：当前主要基于小米真机实测；OPPO / 一加 / 真我等需适配厂商系统接口的机型无法做到零驻留。其他品牌或第三方 ROM 如遇异常欢迎附日志反馈。
- **环境隐藏**：若目标应用检测 Root、挂载或管理器包名，请配合 Shamiko、Zygisk Assistant、HMA 等常规隐藏方案使用。
- **问题反馈**：前往 [GitHub Issues](https://github.com/yocolus/I-Am-Pad-Ultra/issues) 提交机型、ROM、运行模式、应用版本与日志信息。Zygisk 用户常规反馈可直接点击 WebUI 的 **「复制诊断信息」**；如需排查冷启动或复杂问题，可先开启 **「详细日志」** 并保存，复现后按钮会自动切换为 **「下载诊断日志」**，一键导出脱敏诊断包至手机 `Download` 目录（排障完成后建议关闭详细日志）。

---

## 实现原理

- **QQ / TIM / 拼多多**：Zygisk 主流机型通过 `preAppSpecialize` 进程内 `/dev/__properties__` 写时复制（COW）覆盖平板判定属性后立即 `dlclose` 撤离，实现零方法 Hook、零 `.so` 驻留且免 DexKit；QQ / TIM 在 LSPosed 模式及 Zygisk 少数需兜底品牌上优先采用纯反射预置平板状态（含热补丁环境重预热并即时卸载临时启动钩子），仅在结构不匹配时自动回退 COW 或厂商系统接口 Hook；拼多多在 LSPosed 模式走进程内 COW，并在异常 ROM 上自动回退 Java 属性 Hook。
- **微信**：在 Tinker 热补丁类加载完成后安装 Hook，正常按调用栈白名单限定登录与认证链路（若未来版本缺失可选调用栈锚点则自动回退兜底），适配 `:push` 重连并跳过无关子进程。
- **企微 / 钉钉 / 小红书**：分别按目标类或 `DexKit` 签名定位判定点，过滤渲染、沙盒与崩溃上报等无关辅助进程。
- **签名缓存**：需要解析混淆方法的宿主通过 `DexKit` 定位并持久化到应用 `code_cache`，优先使用跨进程文件锁并始终通过临时文件原子替换落盘（锁不可用时降级为无锁原子替换），宿主更新或热补丁变化时自动失效重建。

---

## 构建

```bash
# 运行单元测试并构建 Debug / Release APK
./gradlew testDebugUnitTest assembleDebug assembleRelease

# 使用签名配置构建 Release APK
./gradlew assembleRelease \
  -PreleaseStoreFile=/path/to/keystore.jks \
  -PreleaseStorePassword=<store-password> \
  -PreleaseKeyAlias=<key-alias> \
  -PreleaseKeyPassword=<key-password>
```

Zygisk 原生模块架构与编译打包步骤见 [impad-zygisk/README.md](https://github.com/yocolus/I-Am-Pad-Ultra/blob/master/impad-zygisk/README.md)。

---

## 致谢与许可

参考与致谢：[Houvven/I-Am-Pad](https://github.com/Houvven/I-Am-Pad)、[SymonChu/I-Am-Pad](https://github.com/SymonChu/I-Am-Pad)、[roro2239/TabletHook](https://github.com/roro2239/TabletHook)。

本项目的重构、逆向分析与适配优化借助了 Vibe Coding 辅助开发。

本项目基于 [GPL-3.0](https://github.com/yocolus/I-Am-Pad-Ultra/blob/master/LICENSE) 协议开源。
