> **Zygisk 模式**：下载 `impad.ultra-zygisk-1.6.6-pre.1.zip`，刷入后重启即可，支持在线检查更新与 WebUI 管理作用域。  
> **LSPosed 模式**：下载 `impad.ultra-1.6.6-pre.1-release.apk`，勾选目标应用后强行停止目标应用重开。  
> **注意**：请勿在 Zygisk 与 LSPosed 中同时对同一应用生效。

### 更新说明

- **彻底移除 QQ / TIM 在 LSPosed 模式下的启动期 LSPlant Hook**：此前为捕获 RFix / Tinker 热补丁切换 `ClassLoader` 而临时挂上的 3 个启动 Hook，由于 LSPosed 底层 `unhookMethod` 不会调用 `lsplant::UnHook`，实际上会在 QQ 进程中永久留下 `ArtMethod` 入口跳板与 `LSPHooker` 痕迹。本版改为通过纯 Java 的 `ShareTinkerLog` / `RFixLog` 内联日志围栏观察热补丁切换，生效后立即还原原围栏对象，实现真正意义上的 **0 次 `module.hook()` 调用、0 个 `.so` 加载、0 残留引用**（仅在极端不兼容宿主上保留原启动 Hook 兜底）。

### 测试说明

- 本版本为预发布测试版，重点验证 **LSPosed 模式下 QQ（含 Tinker/RFix 热补丁）在真正零 LSPlant Hook 后能否解决数小时延迟掉线 / 身份验证失败问题**；覆盖安装 APK 后强行停止 QQ 重开即可测试。
