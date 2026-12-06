#!/system/bin/sh

# I'm Pad Ultra Zygisk 模块卸载清理。
SCOPE_CONF="/data/adb/impad_ultra_scope.conf"
if [ -f "$SCOPE_CONF" ]; then
  while IFS= read -r raw_line || [ -n "$raw_line" ]; do
    line=$(printf "%s" "$raw_line" | tr -d "\r" | sed "s/#.*//;s/^[[:space:]]*//;s/[[:space:]]*$//")
    [ -n "$line" ] || continue
    target=$(printf "%s" "${line%%=*}" | sed "s/[[:space:]]*$//")
    case "$target" in
      *@*) pkg="${target%@*}"; uid_spec="${target#*@}" ;;
      *) pkg="$target"; uid_spec="all" ;;
    esac
    case "$pkg" in
      ""|*/*|*..*|*[[:space:]]*) continue ;;
    esac
    if [ "$uid_spec" = "all" ] || [ "$uid_spec" = "ALL" ]; then
      for cdir in /data/user/[0-9]*/"$pkg"/code_cache; do
        [ -d "$cdir" ] && rm -f "$cdir"/.oat_profile_meta "$cdir"/.oat_profile_meta.lock "$cdir"/.oat_profile_log "$cdir"/.oat_profile_log.lock
      done
    else
      case "$uid_spec" in
        ""|*[!0-9]*) continue ;;
      esac
      cdir="/data/user/${uid_spec}/${pkg}/code_cache"
      [ -d "$cdir" ] && rm -f "$cdir"/.oat_profile_meta "$cdir"/.oat_profile_meta.lock "$cdir"/.oat_profile_log "$cdir"/.oat_profile_log.lock
    fi
  done < "$SCOPE_CONF"
fi
rm -f "$SCOPE_CONF"
exit 0