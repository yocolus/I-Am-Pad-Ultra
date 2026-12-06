# shellcheck disable=SC2034
SKIPUNZIP=1

# Ask root managers that implement the hot-install protocol to activate this
# update immediately. Managers that do not recognize it ignore the request.
export MODULE_HOT_INSTALL_REQUEST=true

DEBUG=@DEBUG@
SONAME=@SONAME@
SUPPORTED_ABIS="@SUPPORTED_ABIS@"

if [ "$BOOTMODE" ] && [ "$KSU" ]; then
  ui_print "- Installing from KernelSU app"
  ui_print "- KernelSU version: $KSU_KERNEL_VER_CODE (kernel) + $KSU_VER_CODE (ksud)"
elif [ "$BOOTMODE" ] && [ "$MAGISK_VER_CODE" ]; then
  ui_print "- Installing from Magisk app"
else
  ui_print "*********************************************************"
  ui_print "! Install from recovery is not supported"
  ui_print "! Please install from KernelSU or Magisk app"
  abort    "*********************************************************"
fi

VERSION=$(grep_prop version "${TMPDIR}/module.prop")
ui_print "- Installing $SONAME $VERSION"

# check architecture
support=false
for abi in $SUPPORTED_ABIS
do
  if [ "$ARCH" = "$abi" ]; then
    support=true
  fi
done
if [ "$support" = "false" ]; then
  abort "! Unsupported platform: $ARCH"
else
  ui_print "- Device platform: $ARCH"
fi

ui_print "- Extracting verify.sh"
unzip -o "$ZIPFILE" 'verify.sh' -d "$TMPDIR" >&2
if [ ! -f "$TMPDIR/verify.sh" ]; then
  ui_print "*********************************************************"
  ui_print "! Unable to extract verify.sh!"
  ui_print "! This zip may be corrupted, please try downloading again"
  abort    "*********************************************************"
fi
. "$TMPDIR/verify.sh"
extract "$ZIPFILE" 'customize.sh' "$TMPDIR/.vunzip"
extract "$ZIPFILE" 'verify.sh'    "$TMPDIR/.vunzip"

ui_print "- Extracting module files"
extract "$ZIPFILE" 'module.prop'  "$MODPATH"
extract "$ZIPFILE" 'uninstall.sh' "$MODPATH"
rm -f "$MODPATH/post-fs-data.sh" "$MODPATH/service.sh" "$MODPATH/sepolicy.rule" "$MODPATH/action.sh"

HAS32BIT=false
if [ -n "$(getprop ro.product.cpu.abilist32)" ] || [ -n "$(getprop ro.system.product.cpu.abilist32)" ]; then
  HAS32BIT=true
fi

PACKAGE_HAS_ARM=false
case " $SUPPORTED_ABIS " in
  *" arm "*) PACKAGE_HAS_ARM=true ;;
esac

mkdir "$MODPATH/zygisk"

if [ "$ARCH" = "arm64" ]; then
  if [ "$HAS32BIT" = true ] && [ "$PACKAGE_HAS_ARM" = true ]; then
    extract "$ZIPFILE" "lib/armeabi-v7a/lib$SONAME.so" "$MODPATH/zygisk" true
    mv "$MODPATH/zygisk/lib$SONAME.so" "$MODPATH/zygisk/armeabi-v7a.so"
  fi

  ui_print "- Extracting arm64 libraries"
  extract "$ZIPFILE" "lib/arm64-v8a/lib$SONAME.so" "$MODPATH/zygisk" true
  mv "$MODPATH/zygisk/lib$SONAME.so" "$MODPATH/zygisk/arm64-v8a.so"
elif [ "$ARCH" = "arm" ]; then
  ui_print "- Extracting arm libraries"
  extract "$ZIPFILE" "lib/armeabi-v7a/lib$SONAME.so" "$MODPATH/zygisk" true
  mv "$MODPATH/zygisk/lib$SONAME.so" "$MODPATH/zygisk/armeabi-v7a.so"
else
  abort "! Unsupported platform: $ARCH"
fi

# Extract DEX + native DexKit payload once during module install so Zygisk loads
# directly via opened module-dir FDs without writing .so/.dex files into app code_cache.
extract_payload_assets() {
  payload_apk=$1
  installed_payload_dir=$2

  rm -f "$installed_payload_dir"/classes*.dex "$installed_payload_dir/xposed_api.dex" \
    "$installed_payload_dir/dex.list" "$installed_payload_dir"/libdexkit*.so
  unzip -oj "$payload_apk" 'assets/xposed_api.dex' -d "$installed_payload_dir" >&2 ||
    abort "! Unable to extract xposed_api.dex from $payload_apk"
  [ -f "$installed_payload_dir/xposed_api.dex" ] ||
    abort "! Missing xposed_api.dex after extracting $payload_apk"
  unzip -o "$payload_apk" 'classes*.dex' -d "$installed_payload_dir" >&2 ||
    abort "! Unable to extract DEX payload from $payload_apk"

  dex_max=0
  for dex_path in "$installed_payload_dir"/classes*.dex
  do
    [ -f "$dex_path" ] || continue
    dex_name=${dex_path##*/}
    case "$dex_name" in
      classes.dex)
        dex_number=1
        ;;
      classes[0-9]*.dex)
        dex_number=${dex_name#classes}
        dex_number=${dex_number%.dex}
        case "$dex_number" in
          ''|*[!0-9]*|0*|1) abort "! Invalid DEX payload entry: $dex_name" ;;
        esac
        ;;
      *)
        abort "! Invalid DEX payload entry: $dex_name"
        ;;
    esac
    if [ "$dex_number" -gt "$dex_max" ]; then
      dex_max=$dex_number
    fi
  done

  [ "$dex_max" -ge 1 ] || abort "! APK does not contain classes.dex: $payload_apk"
  printf '%s\n' "xposed_api.dex" > "$installed_payload_dir/dex.list" ||
    abort "! Unable to create DEX list for $payload_apk"
  dex_number=1
  while [ "$dex_number" -le "$dex_max" ]
  do
    if [ "$dex_number" -eq 1 ]; then
      dex_name=classes.dex
    else
      dex_name="classes$dex_number.dex"
    fi
    [ -f "$installed_payload_dir/$dex_name" ] ||
      abort "! APK has a non-contiguous classes*.dex sequence: $payload_apk"
    printf '%s\n' "$dex_name" >> "$installed_payload_dir/dex.list" ||
      abort "! Unable to write DEX list for $payload_apk"
    dex_number=$((dex_number + 1))
  done

  if [ "$ARCH" = "arm64" ]; then
    unzip -oj "$payload_apk" 'lib/arm64-v8a/libdexkit.so' -d "$installed_payload_dir" >&2 ||
      abort "! Unable to extract arm64 libdexkit.so"
    mv "$installed_payload_dir/libdexkit.so" "$installed_payload_dir/libdexkit64.so"
    if [ "$HAS32BIT" = true ] && [ "$PACKAGE_HAS_ARM" = true ] && unzip -l "$payload_apk" 'lib/armeabi-v7a/libdexkit.so' >/dev/null 2>&1; then
      unzip -oj "$payload_apk" 'lib/armeabi-v7a/libdexkit.so' -d "$installed_payload_dir" >&2 ||
        abort "! Unable to extract arm32 libdexkit.so"
      mv "$installed_payload_dir/libdexkit.so" "$installed_payload_dir/libdexkit32.so"
    fi
  elif [ "$ARCH" = "arm" ]; then
    unzip -oj "$payload_apk" 'lib/armeabi-v7a/libdexkit.so' -d "$installed_payload_dir" >&2 ||
      abort "! Unable to extract arm32 libdexkit.so"
    mv "$installed_payload_dir/libdexkit.so" "$installed_payload_dir/libdexkit32.so"
  fi
}

ui_print "- Extracting impad payload"
mkdir -p "$MODPATH/payload"
extract "$ZIPFILE" "payload/impad.apk" "$MODPATH"
extract_payload_assets "$MODPATH/payload/impad.apk" "$MODPATH/payload"
rm -f "$MODPATH/payload/impad.apk"
ui_print "  impad payload installed to $MODPATH/payload"

ui_print "- Extracting WebUI"
mkdir -p "$MODPATH/webroot"
extract "$ZIPFILE" "webroot/index.html" "$MODPATH"

init_default_scope() {
  out_conf=$1
  printf '%s\n' '# I'\''m Pad Ultra Zygisk scope' > "$out_conf"

  user_ids=$(
    { pm list users 2>/dev/null || cmd user list 2>/dev/null || true; } |
      sed -n 's/.*UserInfo{\([0-9][0-9]*\):.*/\1/p' | sort -nu
  )
  if [ -z "$user_ids" ]; then
    user_ids=$(
      for udir in /data/user/*; do
        [ -d "$udir" ] || continue
        uid=${udir##*/}
        printf '%s\n' "$uid" | grep -Eq '^[0-9]+$' && printf '%s\n' "$uid"
      done | sort -nu
    )
  fi
  [ -n "$user_ids" ] || user_ids="0"

  sig_file="${TMPDIR:-/data/local/tmp}/impad_sig_pkgs.$$.list"
  rm -f "$sig_file"
  {
    # Fast path for installs with extracted native libs; modern extractNativeLibs="false"
    # APKs are covered by the dumpsys package resolver probe below.
    for so in /data/app/*/*/lib/*/libweworklocal_framework.so /data/app/*/*/lib/*/libwework_framework.so /data/app/*/lib/*/libweworklocal_framework.so /data/app/*/lib/*/libwework_framework.so; do
      [ -f "$so" ] || continue
      dir="${so%/lib/*}"
      base="${dir##*/}"
      printf '%s\n' "${base%%-*}"
    done
    dumpsys package r 2>/dev/null |
      grep -Eo '[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+/(com\.tencent\.wework(local)?\.(launch\.(WwMainActivity|WwSplashActivity|LaunchSplashActivity|AppSchemeLaunchActivity)|login\.controller\.LoginWxAuthActivity)|com\.alibaba\.android\.(rimet\.biz\.(LaunchHomeActivity|SplashActivity|home\.activity\.HomeActivity)|user\.login\.SignUpWithPwdActivity))' |
      sed 's|/.*||'
  } | grep -E '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$' | sort -u > "$sig_file" || true

  count=0
  for uid in $user_ids; do
    pkg_candidates=$(
      { pm list packages --user "$uid" 2>/dev/null || cmd package list packages --user "$uid" 2>/dev/null || true; } |
        sed 's/^package://; s/\r$//'
    )
    if [ -z "$pkg_candidates" ] && [ -d "/data/user/$uid" ]; then
      pkg_candidates=$(
        for d in "/data/user/$uid"/*; do
          [ -d "$d" ] && printf '%s\n' "${d##*/}"
        done
      )
    fi

    valid_pkgs=$(printf '%s\n' "$pkg_candidates" | grep -E '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$' | sort -u)
    matched=$(
      {
        printf '%s\n' "$valid_pkgs" |
          grep -E '(^|[._])(com\.tencent\.mobileqq|com\.tencent\.tim|com\.tencent\.mm|com\.tencent\.wework|com\.tencent\.weworklocal|com\.alibaba\.android\.rimet|com\.alibaba\.dingtalk\.global|com\.xingin\.xhs|com\.xunmeng\.pinduoduo|com\.airchina\.wecompro|com\.zwfw\.YueZhengYi|com\.cscec\.portal|cn\.powerchina\.pact)($|[^A-Za-z])'
        if [ -s "$sig_file" ]; then
          printf '%s\n' "$valid_pkgs" | grep -Fxf "$sig_file" || true
        fi
      } | sort -u
    )
    for pkg in $matched; do
      [ "$pkg" = "io.github.ezta23x.impadultra" ] && continue
      printf '%s@%s\n' "$pkg" "$uid" >> "$out_conf"
      count=$((count + 1))
    done
  done
  rm -f "$sig_file"

  if [ "$count" -eq 0 ]; then
    printf '%s\n' 'com.tencent.mobileqq@0' >> "$out_conf"
    ui_print "  Initialized default scope (fallback: QQ)"
  else
    ui_print "  Initialized default scope ($count installed compatible instance(s))"
  fi
  ui_print "  Manage enabled apps & clones anytime in KernelSU WebUI"
}

ui_print "- Configuring app scope"
PERSIST_SCOPE="/data/adb/impad_ultra_scope.conf"
OLD_SCOPE="/data/adb/modules/impad_ultra_zygisk/scope.conf"
if [ -f "$OLD_SCOPE" ]; then
  cp -f "$OLD_SCOPE" "$MODPATH/scope.conf"
  cp -f "$OLD_SCOPE" "$PERSIST_SCOPE"
  ui_print "  Preserved existing scope from installed module"
elif [ -f "$PERSIST_SCOPE" ]; then
  cp -f "$PERSIST_SCOPE" "$MODPATH/scope.conf"
  ui_print "  Restored scope from $PERSIST_SCOPE"
else
  init_default_scope "$MODPATH/scope.conf"
  cp -f "$MODPATH/scope.conf" "$PERSIST_SCOPE"
fi
chmod 0644 "$PERSIST_SCOPE" 2>/dev/null || true

DIAG_ON=false
tr -d "\r" < "$MODPATH/scope.conf" 2>/dev/null | sed 's/^[[:space:]]*//;s/[[:space:]]*$//' | grep -qx '# @diag_log=1' 2>/dev/null && DIAG_ON=true

clean_code_cache_dir() {
  cdir="$1"
  [ -d "$cdir" ] || return 0
  if [ "$DIAG_ON" = true ]; then
    rm -f "$cdir"/.oat_rt_*
  else
    rm -f "$cdir"/.oat_rt_* "$cdir"/.oat_profile_log "$cdir"/.oat_profile_log.lock
  fi
}

if [ -f "$MODPATH/scope.conf" ]; then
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
        clean_code_cache_dir "$cdir"
      done
    else
      case "$uid_spec" in
        ""|*[!0-9]*) continue ;;
      esac
      clean_code_cache_dir "/data/user/${uid_spec}/${pkg}/code_cache"
    fi
  done < "$MODPATH/scope.conf"
fi

ui_print "- Setting permissions"
set_perm_recursive "$MODPATH/zygisk" 0 0 0755 0644
set_perm_recursive "$MODPATH/payload" 0 0 0755 0644
chcon -R u:object_r:system_file:s0 "$MODPATH/payload" 2>/dev/null || true
set_perm "$MODPATH/scope.conf" 0 0 0644
chcon u:object_r:system_file:s0 "$MODPATH/scope.conf" 2>/dev/null || true
set_perm "$MODPATH/module.prop" 0 0 0644
set_perm "$MODPATH/uninstall.sh" 0 0 0755

# KernelSU assigns the WebUI directory's mode and SELinux context itself.
# Do not include $MODPATH/webroot in a recursive set_perm call.
