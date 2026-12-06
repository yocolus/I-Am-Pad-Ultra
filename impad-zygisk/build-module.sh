#!/usr/bin/env bash
# I'm Pad Ultra — Zygisk 模块打包脚本
#
# 输入：
#   - native 已编译产物: impad-zygisk/native/target/<abi>/release/libimpad_zygisk.so
#   - payload APK:        <apk-release>（assemble 出的 app.apk，含 Zygisk 嵌入 Kotlin 代码）
#   - template/          模块模板（customize.sh 等占位符）
#
# 输出：
#   impad-zygisk/release/<name>-<version>.zip （可直接安装到 Magisk/KernelSU）

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ZDIR="$ROOT/impad-zygisk"
TEMPLATE="$ZDIR/template"

SONAME=impad_zygisk
MODULE_ID=impad_ultra_zygisk
MODULE_NAME="I'm Pad Ultra (Zygisk)"
VERSION_CODE="${VERSION_CODE:-$(grep -E 'versionCode\s*=' "$ROOT/app/build.gradle.kts" | head -1 | sed -E 's/[^0-9]//g')}"
VERSION_CODE="${VERSION_CODE:-$(git -C "$ROOT" rev-list --count HEAD 2>/dev/null || echo 1)}"
DEFAULT_VER=$(grep -E 'versionName\s*=' "$ROOT/app/build.gradle.kts" | head -1 | sed -E 's/.*"([^"]+)".*/\1/')
VERSION_NAME="${VERSION_NAME:-${DEFAULT_VER:-1.5.5}}"

SO_ARM64="$ZDIR/native/target/aarch64-linux-android/release/libimpad_zygisk.so"
SO_ARM="$ZDIR/native/target/armv7-linux-androideabi/release/libimpad_zygisk.so"

if [ -n "${1:-}" ]; then
  PAYLOAD_APK="$1"
else
  REL_APK=$(ls "$ROOT"/app/build/outputs/apk/release/*.apk 2>/dev/null | head -n 1 || true)
  if [ -n "$REL_APK" ]; then
    PAYLOAD_APK="$REL_APK"
  else
    PAYLOAD_APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
  fi
fi

SUPPORTED_ABIS="arm64"
if [ -f "$SO_ARM" ]; then
  SUPPORTED_ABIS="arm arm64"
fi

sha256_hex() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

work="$ZDIR/output/module"
rm -rf "$work"
mkdir -p "$work"

echo "[1/7] 拷贝 template -> $work"
cp -r "$TEMPLATE"/. "$work"/

echo "[2/7] 解析 module.prop 占位符"
MODULE_ID="$MODULE_ID" MODULE_NAME="$MODULE_NAME" VERSION_NAME="$VERSION_NAME" VERSION_CODE="$VERSION_CODE" \
  perl -pi -e 's/\$\{moduleId\}/$ENV{MODULE_ID}/g; s/\$\{moduleName\}/$ENV{MODULE_NAME}/g; s/\$\{versionName\}/$ENV{VERSION_NAME}/g; s/\$\{versionCode\}/$ENV{VERSION_CODE}/g;' \
  "$work/module.prop"

echo "[3/7] 替换脚本占位符 (@DEBUG@/@SONAME@/@SUPPORTED_ABIS@)"
SONAME="$SONAME" SUPPORTED_ABIS="$SUPPORTED_ABIS" perl -pi -e 's/\@DEBUG\@/false/g; s/\@SONAME\@/$ENV{SONAME}/g; s/\@SUPPORTED_ABIS\@/$ENV{SUPPORTED_ABIS}/g;' \
  "$work/customize.sh"

echo "[4/7] 复制 native .so"
mkdir -p "$work/lib/arm64-v8a" "$work/lib/armeabi-v7a"
cp "$SO_ARM64" "$work/lib/arm64-v8a/lib$SONAME.so"
if [ -f "$SO_ARM" ]; then
  cp "$SO_ARM" "$work/lib/armeabi-v7a/lib$SONAME.so"
fi

echo "[5/7] 复制 payload APK"
mkdir -p "$work/payload"
cp "$PAYLOAD_APK" "$work/payload/impad.apk"

echo "[6/7] 生成 SHA-256 校验文件"
while IFS= read -r -d '' file; do
  sha256_hex "$file" > "$file.sha256"
done < <(find "$work" -type f ! -name '*.sha256' -print0)

echo "[7/7] 打包 ZIP"
REL="$ZDIR/release"
mkdir -p "$REL"
ZIP="$REL/ImPad-Ultra-v${VERSION_NAME}-zygisk.zip"
rm -f "$ZIP"
(
  cd "$work"
  zip -rq9 "$ZIP" .
)
echo "产出: $ZIP"
