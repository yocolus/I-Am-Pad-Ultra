#!/system/bin/sh

# I'm Pad Ultra Zygisk 操作入口：查看生效作用域并清理已配置应用的缓存后重置实例。
MODDIR=${0%/*}
CONF=""
for p in /data/adb/modules_update/impad_ultra_zygisk/scope.conf "$MODDIR/scope.conf" /data/adb/modules/impad_ultra_zygisk/scope.conf /data/adb/impad_ultra_scope.conf; do
  if [ -f "$p" ]; then
    CONF="$p"
    break
  fi
done

PROP="$MODDIR/module.prop"
VER="unknown"
[ -f "$PROP" ] && VER=$(grep "^version=" "$PROP" 2>/dev/null | head -1 | cut -d= -f2-)
echo "=== I'm Pad Ultra ($VER) ==="

if [ -z "$CONF" ]; then
  echo "未找到 scope.conf，暂未配置作用域。"
  echo "请在 KernelSU WebUI 中勾选应用，或手动创建 /data/adb/modules/impad_ultra_zygisk/scope.conf。"
  exit 0
fi

DIAG_LOG="off"
tr -d "\r" < "$CONF" 2>/dev/null | sed 's/^[[:space:]]*//;s/[[:space:]]*$//' | grep -qx "# @diag_log=1" 2>/dev/null && DIAG_LOG="on"
echo "配置: $CONF (详细日志: $DIAG_LOG)"

cleaned=0
while IFS= read -r raw_line; do
  line=$(printf "%s" "$raw_line" | tr -d "\r" | sed 's/#.*//;s/^[[:space:]]*//;s/[[:space:]]*$//')
  [ -n "$line" ] || continue
  target="${line%%=*}"
  case "$target" in
    *@*) pkg="${target%@*}"; uid_spec="${target#*@}" ;;
    *) pkg="$target"; uid_spec="all" ;;
  esac
  case "$pkg" in
    ""|*/*|*..*) continue ;;
  esac

  UID_LIST=""
  if [ "$uid_spec" = "all" ]; then
    for ud in /data/user/[0-9]*/"$pkg"; do
      [ -d "$ud" ] || continue
      up=${ud%/"$pkg"}; u=${up##*/}
      UID_LIST="$UID_LIST $u"
    done
    [ -n "$UID_LIST" ] || UID_LIST="0"
  else
    UID_LIST="$uid_spec"
  fi

  PIDS=$(pidof "$pkg" 2>/dev/null || true)
  for uid in $UID_LIST; do
    case "$uid" in
      ""|*[!0-9]*) continue ;;
    esac
    running="no"
    for p in $PIDS; do
      fuid=$(stat -c %u "/proc/$p" 2>/dev/null || true)
      if [ -n "$fuid" ] && [ $((fuid / 100000)) -eq "$uid" ]; then
        running="yes"
        break
      fi
    done

    cdir="/data/user/${uid}/${pkg}/code_cache"
    cached="no"
    meta="${cdir}/.oat_profile_meta"
    if [ -f "$meta" ] && grep -v "^#" "$meta" 2>/dev/null | grep -v "^_fp=" | grep -q "="; then
      cached="yes"
    fi

    echo "  - ${pkg}@${uid}: running=${running} cached=${cached}"
    if [ -d "$cdir" ]; then
      rm -f "$cdir"/.oat_profile_meta "$cdir"/.oat_profile_meta.lock "$cdir"/.oat_rt_*
      if [ "$DIAG_LOG" = "off" ]; then
        rm -f "$cdir"/.oat_profile_log
      fi
    fi
    am force-stop --user "$uid" "$pkg" >/dev/null 2>&1 || true
    cleaned=$((cleaned + 1))
  done
done < "$CONF"

echo "完成：已清理缓存并停止 ${cleaned} 个目标实例（作用域管理请使用 KernelSU WebUI）。"
exit 0
