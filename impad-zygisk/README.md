<img src="../assets/logo.png" width="56" height="56" alt="I'm Pad Ultra" />

# I'm Pad Ultra — Zygisk 模块

`io.github.ezta23x.impadultra` 的 Zygisk 原生注入实现，无需安装 LSPosed 框架即可运行全部 13 款已收录应用、自动识别的企微私有化/专属钉钉定制端及对应多开分身的平板协同登录逻辑。

## 运行流程

1. **`preAppSpecialize` · `zygote` 上下文**
   - 校验用户应用 UID 范围与包名格式，排除系统服务及隔离沙盒进程后读取 `/data/adb/modules/impad_ultra_zygisk/scope.conf`（支持 `包名` 与 `包名@用户ID` 语法）；未启用应用以及拼多多非主进程、微信除主进程与 `:push` 外的其余子进程直接调用 `DLCLOSE_MODULE_LIBRARY` 卸载。支持任意自定义包名与多开分身包名。
   - 对 QQ / TIM 及对应分身：优先在当前进程内对 `/dev/__properties__` 执行写时复制覆盖 `ro.build.characteristics`、`persist.sys.muiltdisplay_type`、`ro.config.zui.devicetype`、`ro.vivo.device.type` 后立即 `dlclose`；OPPO / 一加 / 真我或缺少对应属性槽位的系统自动进入 Java 层系统接口适配路径。
   - 对需进入 Java 层 Hook 的宿主：读取页对齐内存缓冲中的 `xposed_api.dex` 与 `classes*.dex`，按需通过 `memfd` 加载 `libdexkit*.so` 并初始化 ART 跳板池。
2. **`postAppSpecialize` · 应用进程上下文**
   - 通过 `InMemoryDexClassLoader` 直接从内存加载模块 DEX，不在宿主数据目录落盘 `.dex` 或 `.so`，注册 `ZygiskEntry` 与 `DexKit` JNI 方法后启动 `HookEntrance`。
3. **首次自动初始化与 WebUI**
   - 首次刷入自动探测并启用本机已安装的兼容应用及分身，升级刷入保留既有配置；内置离线 `webroot/index.html`，通过 KernelSU WebUI 搜索或勾选任意应用与分身读写 `scope.conf` 与持久化备份 `/data/adb/impad_ultra_scope.conf`，支持运行/缓存状态指示、按需开启持久化启动日志（`# @diag_log=1`），并在保存时自动停止状态变更的目标应用。

## 构建

```bash
# 1. 编译双架构原生库，需配置 Rust 工具链与 Android NDK
cd impad-zygisk/native
cargo build --release --target aarch64-linux-android
cargo build --release --target armv7-linux-androideabi

# 2. 传入已签名的 Release APK 打包模块 ZIP
cd ../..
./impad-zygisk/build-module.sh /path/to/app-release.apk
```

## 许可

[GPL-3.0](../LICENSE)
