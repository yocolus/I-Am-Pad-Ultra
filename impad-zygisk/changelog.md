> **Zygisk 模式**：下载 `impad.ultra-zygisk-1.6.5.zip`，刷入后重启即可，支持在线检查更新与 WebUI 管理作用域。  
> **LSPosed 模式**：下载 `impad.ultra-1.6.5-release.apk`，勾选目标应用后强行停止目标应用重开。  
> **注意**：请勿在 Zygisk 与 LSPosed 中同时对同一应用生效。

### 更新说明

- **新增 WebUI 诊断日志打包导出**：开启「详细日志」后，「复制诊断信息」按钮自动切换为「下载诊断日志」，一键生成脱敏结构化 `.zip` 诊断包并保存至手机 `Download` 目录，方便问题反馈与排障。
- **优化 QQ / TIM 适配**：LSPosed 模式及 Zygisk 部分需兜底品牌升级为免常驻 Hook、不加载原生 `.so` 的反射预置方案，并兼容热补丁环境；如新版 QQ 在 LSPosed 下因框架注入触发延迟掉线，建议改用 Zygisk 模式（同时在 LSPosed 中取消勾选 QQ）。

### 升级建议

- Zygisk 用户覆盖刷入并重启即可，原有配置自动保留；
- LSPosed 用户覆盖安装后强行停止目标应用重开。
