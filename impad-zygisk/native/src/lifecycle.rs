// lifecycle — Zygisk module lifecycle callbacks
//
// Implements the three specialization hooks called by the Zygisk framework:
// `preAppSpecialize` (user-app pre-filter + scope.conf + QQ multi-brand COW / DEX & native preload),
// `postAppSpecialize` (InMemoryDexClassLoader + RegisterNatives + ZygiskEntry), and
// `preServerSpecialize` (dlclose — module does not inject into system_server).

use crate::payload::AlignedDexBuffer;
use crate::zygisk::{ApiTable, AppSpecializeArgs, DLCLOSE_MODULE_LIBRARY, ServerSpecializeArgs};
use crate::{loge, logi, logw};
use jni::sys::{JNI_FALSE, JNIEnv as RawJNIEnv, jobject, jstring};
use std::{
    ffi::{CStr, c_char, c_void},
    os::unix::io::RawFd,
};

pub struct ImpPadModule {
    pub api: *mut ApiTable,
    pub env: *mut RawJNIEnv,
    // filled in preAppSpecialize
    pub data_dir: String,
    pub process_name: String,
    pub enabled: bool,
    pub diag_log: bool,
    // preloaded in preAppSpecialize & kept alive for InMemoryDexClassLoader
    pub dex_buffers: Vec<AlignedDexBuffer>,
    pub dexkit_handle: *mut c_void,
    pub module_classloader: Option<jobject>,
}

impl ImpPadModule {
    pub fn new(api: *mut ApiTable, env: *mut RawJNIEnv) -> Self {
        Self {
            api,
            env,
            data_dir: String::new(),
            process_name: String::new(),
            enabled: false,
            diag_log: false,
            dex_buffers: Vec::new(),
            dexkit_handle: std::ptr::null_mut(),
            module_classloader: None,
        }
    }
}

unsafe fn read_jstring_ref(env: *mut RawJNIEnv, jstr: jstring) -> Option<String> {
    if jstr.is_null() {
        return None;
    }
    let fns = *env;
    let chars = ((*fns).v1_6.GetStringUTFChars)(env, jstr, std::ptr::null_mut());
    if chars.is_null() {
        return None;
    }
    let s = CStr::from_ptr(chars as *const c_char)
        .to_string_lossy()
        .into_owned();
    ((*fns).v1_6.ReleaseStringUTFChars)(env, jstr, chars);
    Some(s)
}

unsafe fn read_jstring(env: *mut RawJNIEnv, field_ptr: *mut jstring) -> Option<String> {
    if field_ptr.is_null() {
        return None;
    }
    read_jstring_ref(env, *field_ptr)
}

/// Read dex.list and validate sequential ordering (classes.dex, classes2.dex, ...).
fn read_dex_list(mod_fd: RawFd, rel_path: &str) -> Vec<String> {
    let path_c = match std::ffi::CString::new(rel_path) {
        Ok(s) => s,
        Err(_) => return Vec::new(),
    };
    let fd = unsafe {
        libc::openat(
            mod_fd,
            path_c.as_ptr(),
            libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
        )
    };
    if fd < 0 {
        return Vec::new();
    }
    let mut bytes = Vec::new();
    let mut buf = [0u8; 4096];
    loop {
        let n = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), buf.len()) };
        if n == 0 {
            break;
        }
        if n < 0 {
            if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            break;
        }
        bytes.extend_from_slice(&buf[..n as usize]);
    }
    unsafe { libc::close(fd) };
    let names: Vec<String> = String::from_utf8_lossy(&bytes)
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty())
        .map(str::to_owned)
        .collect();
    if !validate_dex_list_names(&names) {
        return Vec::new();
    }
    names
}

fn validate_dex_list_names(names: &[String]) -> bool {
    let classes_slice = match names.first().map(String::as_str) {
        Some("xposed_api.dex") => &names[1..],
        _ => names,
    };
    if classes_slice.is_empty() {
        loge!("Zygisk: dex.list contains no classes*.dex entries");
        return false;
    }
    for (i, name) in classes_slice.iter().enumerate() {
        let expected = (i + 1) as u32;
        if dex_name_order(name) != Some(expected) {
            loge!(
                "Zygisk: dex.list entry '{}' is out of order (expected {})",
                name,
                expected
            );
            return false;
        }
    }
    true
}

fn dex_name_order(name: &str) -> Option<u32> {
    if name == "classes.dex" {
        return Some(1);
    }
    let middle = name.strip_prefix("classes")?.strip_suffix(".dex")?;
    if middle.is_empty() {
        return None;
    }
    middle.parse::<u32>().ok().filter(|&n| n >= 2)
}

// ── Target pre-filter & scope resolution (before payload load / JVM init) ──

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum HostKind {
    QqCow,
    WeChat,
    Pdd,
    NoDexKit,
    Generic,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum UserScope {
    All,
    Single(i32),
}

impl UserScope {
    fn matches(self, user_id: i32) -> bool {
        match self {
            UserScope::All => true,
            UserScope::Single(id) => id == user_id,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct ScopeEntry<'a> {
    pkg: &'a str,
    user_scope: UserScope,
    adapter: Option<&'a str>,
}

fn is_user_app_process(nice_name: &str, uid: i32) -> bool {
    if uid < 0 {
        return false;
    }
    let app_id = uid.rem_euclid(100_000);
    if !(10_000..=19_999).contains(&app_id) {
        return false;
    }
    let root = nice_name.split(':').next().unwrap_or("");
    !root.is_empty() && root.contains('.')
}

fn matches_package_family(pkg: &str, base: &str) -> bool {
    let bytes = pkg.as_bytes();
    let blen = base.len();
    let mut offset = 0usize;
    while let Some(pos) = pkg[offset..].find(base) {
        let idx = offset + pos;
        let prev_ok = idx == 0 || !bytes[idx - 1].is_ascii_alphanumeric();
        let next_idx = idx + blen;
        let next_ok = next_idx >= bytes.len() || !bytes[next_idx].is_ascii_alphabetic();
        if prev_ok && next_ok {
            return true;
        }
        offset = idx + 1;
    }
    false
}

fn infer_host_kind(root: &str, adapter: Option<&str>) -> HostKind {
    if let Some(hint) = adapter {
        if hint.eq_ignore_ascii_case("qq") {
            return HostKind::QqCow;
        }
        if hint.eq_ignore_ascii_case("wechat") {
            return HostKind::WeChat;
        }
        if hint.eq_ignore_ascii_case("pdd") {
            return HostKind::Pdd;
        }
        if hint.eq_ignore_ascii_case("nodexkit") {
            return HostKind::NoDexKit;
        }
        if hint.eq_ignore_ascii_case("auto") {
            return HostKind::Generic;
        }
    }
    if matches_package_family(root, "com.tencent.mobileqq")
        || matches_package_family(root, "com.tencent.tim")
    {
        HostKind::QqCow
    } else if matches_package_family(root, "com.tencent.mm") {
        HostKind::WeChat
    } else if matches_package_family(root, "com.xunmeng.pinduoduo") {
        HostKind::Pdd
    } else if matches_package_family(root, "com.tencent.wework")
        || matches_package_family(root, "com.xingin.xhs")
    {
        HostKind::NoDexKit
    } else {
        HostKind::Generic
    }
}

fn uses_pad_prop_cow(kind: HostKind) -> bool {
    kind == HostKind::QqCow
}

fn should_skip_subprocess(kind: HostKind, root: &str, nice_name: &str) -> bool {
    if nice_name == root {
        return false;
    }
    match kind {
        HostKind::WeChat => nice_name.strip_prefix(root) != Some(":push"),
        HostKind::Pdd => true,
        _ => false,
    }
}

fn host_uses_dexkit(kind: HostKind) -> bool {
    matches!(kind, HostKind::WeChat | HostKind::Pdd | HostKind::Generic)
}

#[cfg(target_pointer_width = "64")]
const DEXKIT_REL_PATH: &str = "payload/libdexkit64.so";
#[cfg(target_pointer_width = "32")]
const DEXKIT_REL_PATH: &str = "payload/libdexkit32.so";

const DEFAULT_ENABLED_ROOTS: &[&str] = &["com.tencent.mobileqq"];
const SCOPE_CONF_REL_PATH: &CStr = c"scope.conf";
const DIAG_LOG_DIRECTIVE: &str = "# @diag_log=1";

fn parse_diag_log_flag(conf_text: Option<&str>) -> bool {
    conf_text.is_some_and(|text| text.lines().any(|line| line.trim() == DIAG_LOG_DIRECTIVE))
}

fn parse_pkg_and_user(spec: &str) -> Option<(&str, UserScope)> {
    match spec.split_once('@') {
        Some((pkg, user_part)) => {
            let pkg = pkg.trim();
            let user_part = user_part.trim();
            if pkg.is_empty() || user_part.is_empty() {
                return None;
            }
            if user_part.eq_ignore_ascii_case("all") {
                Some((pkg, UserScope::All))
            } else {
                let uid = user_part.parse::<i32>().ok().filter(|&u| u >= 0)?;
                Some((pkg, UserScope::Single(uid)))
            }
        }
        None => {
            let pkg = spec.trim();
            (!pkg.is_empty()).then_some((pkg, UserScope::All))
        }
    }
}

fn parse_scope_conf(text: &str) -> Vec<ScopeEntry<'_>> {
    text.lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .filter_map(|line| {
            let (target, adapter) = match line.split_once('=') {
                Some((lhs, rhs)) => {
                    let rhs = rhs.trim();
                    (lhs.trim(), (!rhs.is_empty()).then_some(rhs))
                }
                None => (line, None),
            };
            let (pkg, user_scope) = parse_pkg_and_user(target)?;
            Some(ScopeEntry {
                pkg,
                user_scope,
                adapter,
            })
        })
        .collect()
}

fn resolve_enabled_host(root: &str, user_id: i32, conf_text: Option<&str>) -> Option<HostKind> {
    match conf_text {
        Some(text) => {
            let entries = parse_scope_conf(text);
            let matched = entries
                .iter()
                .find(|entry| entry.pkg == root && entry.user_scope == UserScope::Single(user_id))
                .or_else(|| {
                    entries
                        .iter()
                        .find(|entry| entry.pkg == root && entry.user_scope.matches(user_id))
                });
            matched.map(|entry| infer_host_kind(root, entry.adapter))
        }
        None => DEFAULT_ENABLED_ROOTS
            .contains(&root)
            .then(|| infer_host_kind(root, None)),
    }
}

fn read_scope_conf(mod_fd: RawFd) -> Option<String> {
    let fd = unsafe {
        libc::openat(
            mod_fd,
            SCOPE_CONF_REL_PATH.as_ptr(),
            libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
        )
    };
    if fd < 0 {
        let err = std::io::Error::last_os_error();
        if err.raw_os_error() != Some(libc::ENOENT) {
            logw!("Zygisk: openat scope.conf failed: {err}");
        }
        return None;
    }
    let mut bytes = Vec::with_capacity(1024);
    let mut buf = [0u8; 1024];
    while bytes.len() < 64 * 1024 {
        let n = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), buf.len()) };
        if n == 0 {
            break;
        }
        if n < 0 {
            let err = std::io::Error::last_os_error();
            if err.raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            logw!("Zygisk: read scope.conf failed: {err}");
            unsafe { libc::close(fd) };
            return None;
        }
        bytes.extend_from_slice(&buf[..n as usize]);
    }
    unsafe { libc::close(fd) };
    Some(String::from_utf8_lossy(&bytes).into_owned())
}

fn qq_needs_hook_fallback(
    brand: &str,
    manufacturer: &str,
    char_ok: bool,
    zui_ok: bool,
    vivo_ok: bool,
    fold_failed: bool,
) -> bool {
    if fold_failed {
        return true;
    }
    let b = brand.trim().to_ascii_lowercase();
    let m = manufacturer.trim().to_ascii_lowercase();
    if matches!(b.as_str(), "oppo" | "oneplus" | "realme" | "eebbk")
        || matches!(m.as_str(), "oppo" | "oneplus" | "realme" | "eebbk")
    {
        return true;
    }
    if matches!(b.as_str(), "vivo" | "iqoo") || matches!(m.as_str(), "vivo" | "iqoo") {
        return !vivo_ok;
    }
    if b == "lenovo" || m == "lenovo" {
        return !zui_ok;
    }
    !char_ok
}

#[cfg(target_os = "android")]
unsafe fn probe_vivo_ft_device_type(env: *mut RawJNIEnv) -> Option<String> {
    if env.is_null() {
        return None;
    }
    let fns = *env;
    let ft_cls = ((*fns).v1_6.FindClass)(env, c"android/util/FtDeviceInfo".as_ptr());
    if ft_cls.is_null() || ((*fns).v1_6.ExceptionCheck)(env) != JNI_FALSE {
        ((*fns).v1_6.ExceptionClear)(env);
        if !ft_cls.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(env, ft_cls);
        }
        return None;
    }
    let mid = ((*fns).v1_6.GetStaticMethodID)(
        env,
        ft_cls,
        c"getDeviceType".as_ptr(),
        c"()Ljava/lang/String;".as_ptr(),
    );
    if mid.is_null() || ((*fns).v1_6.ExceptionCheck)(env) != JNI_FALSE {
        ((*fns).v1_6.ExceptionClear)(env);
        ((*fns).v1_6.DeleteLocalRef)(env, ft_cls);
        return None;
    }
    let obj = ((*fns).v1_6.CallStaticObjectMethod)(env, ft_cls, mid);
    let has_exc = ((*fns).v1_6.ExceptionCheck)(env) != JNI_FALSE;
    if has_exc || obj.is_null() {
        if has_exc {
            ((*fns).v1_6.ExceptionClear)(env);
        }
        if !obj.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(env, obj);
        }
        ((*fns).v1_6.DeleteLocalRef)(env, ft_cls);
        return None;
    }
    let val = read_jstring_ref(env, obj as jstring);
    ((*fns).v1_6.DeleteLocalRef)(env, obj);
    ((*fns).v1_6.DeleteLocalRef)(env, ft_cls);
    val
}

#[cfg(target_os = "android")]
unsafe fn read_system_prop(name: &CStr) -> String {
    let mut buf = [0u8; crate::prop_cow::PROP_VALUE_MAX];
    let len = libc::__system_property_get(name.as_ptr(), buf.as_mut_ptr().cast::<libc::c_char>());
    if len <= 0 {
        return String::new();
    }
    let n = (len as usize).min(buf.len());
    String::from_utf8_lossy(&buf[..n]).into_owned()
}

struct OwnedFd(RawFd);

impl Drop for OwnedFd {
    fn drop(&mut self) {
        if self.0 >= 0 {
            unsafe { libc::close(self.0) };
        }
    }
}

// ── Lifecycle callbacks ───────────────────────────────────────────────────────

pub unsafe fn do_pre_app_specialize(module: &mut ImpPadModule, args: *mut AppSpecializeArgs) {
    if !(*args).is_child_zygote.is_null() && *(*args).is_child_zygote {
        (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
        return;
    }
    let nice_name = match read_jstring(module.env, (*args).nice_name) {
        Some(s) if !s.is_empty() && s.len() <= 255 => s,
        _ => {
            (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
            return;
        }
    };
    let uid = *(*args).uid;
    if !is_user_app_process(&nice_name, uid) {
        (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
        return;
    }

    let user_id = uid / 100_000;
    let root = nice_name.split(':').next().unwrap_or("");

    // Owned directory fd received via Zygisk IPC; close on all exit paths so
    // /data/adb/modules/impad_ultra_zygisk never leaks into /proc/self/fd.
    let mod_dir = OwnedFd((*module.api).get_module_dir());
    let raw_mod_fd = mod_dir.0;
    if raw_mod_fd < 0 {
        (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
        return;
    }
    let scope_conf = read_scope_conf(raw_mod_fd);
    let Some(host_kind) = resolve_enabled_host(root, user_id, scope_conf.as_deref()) else {
        (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
        return;
    };

    if should_skip_subprocess(host_kind, root, &nice_name) {
        (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
        return;
    }

    if uses_pad_prop_cow(host_kind) {
        #[cfg(target_os = "android")]
        {
            use crate::prop_cow::CowOverrideResult;
            let brand = read_system_prop(c"ro.product.brand");
            let manufacturer = read_system_prop(c"ro.product.manufacturer");

            let char_res = crate::prop_cow::override_property_cow(
                c"ro.build.characteristics",
                "tablet",
                |v| v.contains("tablet"),
            );
            let fold_res = crate::prop_cow::override_property_cow(
                c"persist.sys.muiltdisplay_type",
                "0",
                |v| v != "2",
            );
            let zui_res = crate::prop_cow::override_property_cow(
                c"ro.config.zui.devicetype",
                "PAD",
                |v| v.eq_ignore_ascii_case("PAD") || v.eq_ignore_ascii_case("PAD_WITH_SIM"),
            );
            let vivo_res = crate::prop_cow::override_property_cow(
                c"ro.vivo.device.type",
                "tablet",
                |v| v.eq_ignore_ascii_case("tablet"),
            );

            let is_ok = |r: CowOverrideResult| {
                matches!(
                    r,
                    CowOverrideResult::Updated | CowOverrideResult::AlreadySatisfied
                )
            };
            let vivo_is_vendor = brand.trim().eq_ignore_ascii_case("vivo")
                || brand.trim().eq_ignore_ascii_case("iqoo")
                || manufacturer.trim().eq_ignore_ascii_case("vivo")
                || manufacturer.trim().eq_ignore_ascii_case("iqoo");
            let ft_device_type = if is_ok(vivo_res) && vivo_is_vendor {
                probe_vivo_ft_device_type(module.env)
            } else {
                None
            };
            let vivo_runtime_ok = is_ok(vivo_res)
                && ft_device_type
                    .as_deref()
                    .is_none_or(|v| v.eq_ignore_ascii_case("tablet"));

            if !qq_needs_hook_fallback(
                &brand,
                &manufacturer,
                is_ok(char_res),
                is_ok(zui_res),
                vivo_runtime_ok,
                fold_res == CowOverrideResult::Failed,
            ) {
                logi!(
                    "Zygisk: {root} zero-hook COW ({nice_name}, brand={brand}, mfg={manufacturer}) \
                     char={char_res:?} muiltdisplay={fold_res:?} zui={zui_res:?} vivo={vivo_res:?} vivo_rt={vivo_runtime_ok}"
                );
                (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
                return;
            }
            logi!(
                "Zygisk: {root} ({nice_name}, brand={brand}, mfg={manufacturer}, vivo_rt={vivo_runtime_ok}) enabling system-API hook fallback"
            );
        }
        #[cfg(not(target_os = "android"))]
        {
            (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
            return;
        }
    }

    let app_data_dir = match read_jstring(module.env, (*args).app_data_dir) {
        Some(s) if !s.is_empty() => s,
        _ => {
            (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
            return;
        }
    };

    let dex_names = read_dex_list(raw_mod_fd, "payload/dex.list");
    if dex_names.is_empty() || !dex_names.iter().any(|n| n == "xposed_api.dex") {
        loge!("Zygisk: invalid or incomplete payload/dex.list (missing xposed_api.dex)");
        (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
        return;
    }

    let mut dex_bufs: Vec<AlignedDexBuffer> = Vec::with_capacity(dex_names.len());
    for name in &dex_names {
        match crate::payload::read_module_file_aligned(
            raw_mod_fd,
            &format!("payload/{name}"),
            64 * 1024 * 1024,
        ) {
            Some(buf) => dex_bufs.push(buf),
            None => {
                loge!("Zygisk: failed to load DEX payload {name}");
                (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
                return;
            }
        }
    }

    if host_uses_dexkit(host_kind) {
        module.dexkit_handle =
            crate::payload::dlopen_module_library(raw_mod_fd, DEXKIT_REL_PATH, 32 * 1024 * 1024);
    }

    if !crate::art::init(module.env) {
        logw!("Zygisk: pre-specialize art::init deferred to postAppSpecialize");
    }

    module.dex_buffers = dex_bufs;
    module.data_dir = app_data_dir;
    module.process_name = nice_name;
    module.diag_log = parse_diag_log_flag(scope_conf.as_deref());
    module.enabled = true;
}

unsafe fn cleanup_failed_injection(module: &mut ImpPadModule) {
    module.dex_buffers.clear();
    if !module.dexkit_handle.is_null() {
        libc::dlclose(module.dexkit_handle);
        module.dexkit_handle = std::ptr::null_mut();
    }
}

pub unsafe fn do_post_app_specialize(module: &mut ImpPadModule, _args: *const AppSpecializeArgs) {
    if !module.enabled || module.dex_buffers.is_empty() {
        cleanup_failed_injection(module);
        return;
    }

    crate::payload::cleanup_legacy_code_cache(&module.data_dir);
    if !module.diag_log {
        crate::payload::cleanup_diag_log(&module.data_dir);
    }

    let fns = *module.env;
    let sys_cl_class = ((*fns).v1_6.FindClass)(module.env, c"java/lang/ClassLoader".as_ptr());
    if sys_cl_class.is_null() {
        ((*fns).v1_6.ExceptionClear)(module.env);
        cleanup_failed_injection(module);
        return;
    }
    let get_sys_id = ((*fns).v1_6.GetStaticMethodID)(
        module.env,
        sys_cl_class,
        c"getSystemClassLoader".as_ptr(),
        c"()Ljava/lang/ClassLoader;".as_ptr(),
    );
    if get_sys_id.is_null() {
        ((*fns).v1_6.ExceptionClear)(module.env);
        ((*fns).v1_6.DeleteLocalRef)(module.env, sys_cl_class);
        cleanup_failed_injection(module);
        return;
    }
    let parent = ((*fns).v1_6.CallStaticObjectMethod)(module.env, sys_cl_class, get_sys_id);
    ((*fns).v1_6.DeleteLocalRef)(module.env, sys_cl_class);
    if parent.is_null() || ((*fns).v1_6.ExceptionCheck)(module.env) != JNI_FALSE {
        ((*fns).v1_6.ExceptionClear)(module.env);
        if !parent.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(module.env, parent);
        }
        cleanup_failed_injection(module);
        return;
    }

    let cl = crate::payload::build_dex_classloader(module.env, &module.dex_buffers, parent);
    ((*fns).v1_6.DeleteLocalRef)(module.env, parent);
    if cl.is_null() {
        loge!("Zygisk: failed to build InMemoryDexClassLoader");
        cleanup_failed_injection(module);
        return;
    }

    let entry_cls = crate::natives::load_class_from_loader(
        module.env,
        cl,
        "io.github.ezta23x.impadultra.zygisk.ZygiskEntry",
    );
    if entry_cls.is_null() {
        loge!("Zygisk: ZygiskEntry class not found");
        ((*fns).v1_6.DeleteGlobalRef)(module.env, cl);
        cleanup_failed_injection(module);
        return;
    }

    if !crate::natives::register_entry_natives(module.env, cl) {
        loge!("Zygisk: failed to register ZygiskEntry bootstrap JNI");
        ((*fns).v1_6.DeleteLocalRef)(module.env, entry_cls);
        ((*fns).v1_6.DeleteGlobalRef)(module.env, cl);
        cleanup_failed_injection(module);
        return;
    }

    let dexkit_registered = if !module.dexkit_handle.is_null() {
        crate::natives::register_dexkit_natives(module.env, cl, module.dexkit_handle)
    } else {
        false
    };

    let init_mid = ((*fns).v1_6.GetStaticMethodID)(
        module.env,
        entry_cls,
        c"init".as_ptr(),
        c"(Ljava/lang/String;ZZ)V".as_ptr(),
    );
    if init_mid.is_null() {
        loge!("Zygisk: ZygiskEntry.init method not found");
        ((*fns).v1_6.ExceptionClear)(module.env);
        ((*fns).v1_6.DeleteLocalRef)(module.env, entry_cls);
        ((*fns).v1_6.DeleteGlobalRef)(module.env, cl);
        cleanup_failed_injection(module);
        return;
    }

    let process_name_c = std::ffi::CString::new(module.process_name.as_str()).unwrap_or_default();
    let j_process = ((*fns).v1_6.NewStringUTF)(module.env, process_name_c.as_ptr());
    if j_process.is_null() || ((*fns).v1_6.ExceptionCheck)(module.env) != JNI_FALSE {
        ((*fns).v1_6.ExceptionClear)(module.env);
        if !j_process.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(module.env, j_process);
        }
        ((*fns).v1_6.DeleteLocalRef)(module.env, entry_cls);
        ((*fns).v1_6.DeleteGlobalRef)(module.env, cl);
        cleanup_failed_injection(module);
        return;
    }

    let j_dexkit_ok: libc::c_int = if dexkit_registered { 1 } else { 0 };
    let j_diag_log: libc::c_int = if module.diag_log { 1 } else { 0 };
    ((*fns).v1_6.CallStaticVoidMethod)(
        module.env,
        entry_cls,
        init_mid,
        j_process,
        j_dexkit_ok,
        j_diag_log,
    );
    let failed = ((*fns).v1_6.ExceptionCheck)(module.env) != JNI_FALSE;
    if failed {
        ((*fns).v1_6.ExceptionDescribe)(module.env);
        ((*fns).v1_6.ExceptionClear)(module.env);
        loge!("Zygisk: ZygiskEntry.init failed");
    } else {
        logi!(
            "Zygisk: ZygiskEntry.init completed for {} (uid={}, user={}, dexkit={}, diag_log={})",
            module.process_name,
            libc::getuid(),
            libc::getuid() / 100_000,
            dexkit_registered,
            module.diag_log
        );
    }

    ((*fns).v1_6.DeleteLocalRef)(module.env, j_process);
    ((*fns).v1_6.DeleteLocalRef)(module.env, entry_cls);
    if failed {
        ((*fns).v1_6.DeleteGlobalRef)(module.env, cl);
        cleanup_failed_injection(module);
        return;
    }

    module.module_classloader = Some(cl);
}

pub unsafe fn do_pre_server_specialize(module: &mut ImpPadModule, _args: *mut ServerSpecializeArgs) {
    (*module.api).set_option(DLCLOSE_MODULE_LIBRARY);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn user_app_filter_allows_regular_and_dual_users_rejects_system_and_isolated() {
        assert!(is_user_app_process("com.tencent.mobileqq", 10_123));
        assert!(is_user_app_process("com.clone.qq:MSF", 999_10_123));
        assert!(!is_user_app_process("android", 1_000));
        assert!(!is_user_app_process("com.android.phone", 1_001));
        assert!(!is_user_app_process("com.tencent.mm:isolated", 90_005));
        assert!(!is_user_app_process("invalid_name", 10_123));
        assert!(!is_user_app_process("com.example.app", -1));
    }

    #[test]
    fn default_scope_enables_only_qq() {
        assert_eq!(
            resolve_enabled_host("com.tencent.mobileqq", 0, None),
            Some(HostKind::QqCow)
        );
        assert_eq!(resolve_enabled_host("com.tencent.mm", 0, None), None);
        assert_eq!(resolve_enabled_host("com.xingin.xhs", 0, None), None);
    }

    #[test]
    fn explicit_empty_or_comment_scope_disables_all() {
        let empty = "";
        let comments = "# I'm Pad Ultra scope\n   # disabled all\n\n";
        assert_eq!(
            resolve_enabled_host("com.tencent.mobileqq", 0, Some(empty)),
            None
        );
        assert_eq!(
            resolve_enabled_host("com.tencent.mobileqq", 0, Some(comments)),
            None
        );
        assert_eq!(resolve_enabled_host("com.tencent.mm", 0, Some(comments)), None);
    }

    #[test]
    fn custom_scope_parses_adapters_and_arbitrary_clones() {
        let conf = concat!(
            "  # enabled targets\n",
            " com.tencent.mobileqq \n\n",
            "com.xingin.xhs\n",
            "com.tencent.mm2\n",
            "com.custom.qq=qq\n",
            "com.custom.wx=wechat\n",
            "com.custom.other\n",
            "# com.tencent.mm\n",
        );
        assert_eq!(
            resolve_enabled_host("com.tencent.mobileqq", 0, Some(conf)),
            Some(HostKind::QqCow)
        );
        assert_eq!(
            resolve_enabled_host("com.tencent.mobileqq", 999, Some(conf)),
            Some(HostKind::QqCow)
        );
        assert_eq!(
            resolve_enabled_host("com.xingin.xhs", 0, Some(conf)),
            Some(HostKind::NoDexKit)
        );
        assert_eq!(
            resolve_enabled_host("com.tencent.mm2", 0, Some(conf)),
            Some(HostKind::WeChat)
        );
        assert_eq!(
            resolve_enabled_host("com.custom.qq", 0, Some(conf)),
            Some(HostKind::QqCow)
        );
        assert_eq!(
            resolve_enabled_host("com.custom.wx", 0, Some(conf)),
            Some(HostKind::WeChat)
        );
        assert_eq!(
            resolve_enabled_host("com.custom.other", 0, Some(conf)),
            Some(HostKind::Generic)
        );
        assert_eq!(resolve_enabled_host("com.tencent.mm", 0, Some(conf)), None);
        assert_eq!(resolve_enabled_host("com.tencent.tim", 0, Some(conf)), None);
    }

    #[test]
    fn per_user_scope_isolates_main_and_dual_app_instances() {
        let conf = concat!(
            "com.tencent.mm@0\n",
            "com.tencent.mobileqq@0\n",
            "com.tencent.mobileqq@999\n",
            "com.custom.wx@999=wechat\n",
            "com.xingin.xhs@all\n",
        );
        assert_eq!(
            resolve_enabled_host("com.tencent.mm", 0, Some(conf)),
            Some(HostKind::WeChat)
        );
        assert_eq!(resolve_enabled_host("com.tencent.mm", 999, Some(conf)), None);
        assert_eq!(
            resolve_enabled_host("com.tencent.mobileqq", 0, Some(conf)),
            Some(HostKind::QqCow)
        );
        assert_eq!(
            resolve_enabled_host("com.tencent.mobileqq", 999, Some(conf)),
            Some(HostKind::QqCow)
        );
        assert_eq!(resolve_enabled_host("com.tencent.mobileqq", 10, Some(conf)), None);
        assert_eq!(resolve_enabled_host("com.custom.wx", 0, Some(conf)), None);
        assert_eq!(
            resolve_enabled_host("com.custom.wx", 999, Some(conf)),
            Some(HostKind::WeChat)
        );
        assert_eq!(
            resolve_enabled_host("com.xingin.xhs", 0, Some(conf)),
            Some(HostKind::NoDexKit)
        );
        assert_eq!(
            resolve_enabled_host("com.xingin.xhs", 999, Some(conf)),
            Some(HostKind::NoDexKit)
        );
    }

    #[test]
    fn validate_dex_list_allows_xposed_api_plus_ordered_classes() {
        let with_api = vec!["xposed_api.dex".to_string(), "classes.dex".to_string()];
        assert!(validate_dex_list_names(&with_api));

        let multi = vec![
            "xposed_api.dex".to_string(),
            "classes.dex".to_string(),
            "classes2.dex".to_string(),
        ];
        assert!(validate_dex_list_names(&multi));

        let legacy = vec!["classes.dex".to_string(), "classes2.dex".to_string()];
        assert!(validate_dex_list_names(&legacy));

        let api_only = vec!["xposed_api.dex".to_string()];
        assert!(!validate_dex_list_names(&api_only));

        let bad_order = vec!["xposed_api.dex".to_string(), "classes2.dex".to_string()];
        assert!(!validate_dex_list_names(&bad_order));
    }

    #[test]
    fn qq_hook_fallback_triggers_only_when_brand_or_cow_requires_it() {
        assert!(!qq_needs_hook_fallback("Xiaomi", "Xiaomi", true, false, false, false));
        assert!(!qq_needs_hook_fallback("HUAWEI", "HUAWEI", true, false, false, false));
        assert!(!qq_needs_hook_fallback("HONOR", "HONOR", true, false, false, false));
        assert!(!qq_needs_hook_fallback("samsung", "samsung", true, false, false, false));
        assert!(!qq_needs_hook_fallback("google", "Google", true, false, false, false));
        assert!(!qq_needs_hook_fallback("Lenovo", "motorola", true, true, false, false));
        assert!(qq_needs_hook_fallback("Lenovo", "motorola", true, false, false, false));
        assert!(!qq_needs_hook_fallback("vivo", "vivo", true, false, true, false));
        assert!(qq_needs_hook_fallback("vivo", "vivo", true, false, false, false));
        assert!(qq_needs_hook_fallback("OPPO", "OPPO", true, false, false, false));
        assert!(qq_needs_hook_fallback("OnePlus", "OnePlus", true, false, false, false));
        assert!(qq_needs_hook_fallback("realme", "realme", true, false, false, false));
        assert!(qq_needs_hook_fallback("iQOO", "vivo", true, false, false, false));
        assert!(!qq_needs_hook_fallback("iQOO", "vivo", true, false, true, false));
        assert!(qq_needs_hook_fallback("BBK", "EEBBK", true, false, false, false));
        assert!(qq_needs_hook_fallback("motorola", "Lenovo", true, false, false, false));
        assert!(!qq_needs_hook_fallback("motorola", "Lenovo", true, true, false, false));
        assert!(qq_needs_hook_fallback("Xiaomi", "Xiaomi", false, false, false, false));
        assert!(qq_needs_hook_fallback("Xiaomi", "Xiaomi", true, false, false, true));
    }

    #[test]
    fn package_family_matcher_respects_boundaries() {
        assert!(matches_package_family("com.tencent.mm", "com.tencent.mm"));
        assert!(matches_package_family("com.tencent.mm2", "com.tencent.mm"));
        assert!(matches_package_family("com.tencent.mm.clone", "com.tencent.mm"));
        assert!(matches_package_family("clone.com.tencent.mobileqq", "com.tencent.mobileqq"));
        assert!(!matches_package_family("com.tencent.mms", "com.tencent.mm"));
        assert!(!matches_package_family("com.tencent.mmkv", "com.tencent.mm"));
        assert!(!matches_package_family("com.tencent.timer", "com.tencent.tim"));
        assert!(!matches_package_family("com.tencent.weworklocal", "com.tencent.wework"));
        assert!(!matches_package_family("mycom.tencent.mm", "com.tencent.mm"));
    }

    #[test]
    fn pad_prop_cow_targets_qq_tim_and_qq_clones() {
        assert!(uses_pad_prop_cow(infer_host_kind("com.tencent.mobileqq", None)));
        assert!(uses_pad_prop_cow(infer_host_kind("com.tencent.tim", None)));
        assert!(uses_pad_prop_cow(infer_host_kind("com.tencent.mobileqq2", None)));
        assert!(uses_pad_prop_cow(infer_host_kind("com.arbitrary.app", Some("qq"))));
        assert!(!uses_pad_prop_cow(infer_host_kind("com.tencent.mm", None)));
        assert!(!uses_pad_prop_cow(infer_host_kind("com.tencent.wework", None)));
        assert!(!host_uses_dexkit(infer_host_kind("com.tencent.wework", None)));
        assert!(host_uses_dexkit(infer_host_kind("com.tencent.weworklocal", None)));
    }

    #[test]
    fn subprocess_filter_keeps_wechat_push_and_skips_other_subprocesses() {
        assert!(!should_skip_subprocess(
            HostKind::WeChat,
            "com.tencent.mm",
            "com.tencent.mm"
        ));
        assert!(!should_skip_subprocess(
            HostKind::WeChat,
            "com.tencent.mm",
            "com.tencent.mm:push"
        ));
        assert!(!should_skip_subprocess(
            HostKind::WeChat,
            "com.clone.wx",
            "com.clone.wx:push"
        ));
        assert!(should_skip_subprocess(
            HostKind::WeChat,
            "com.tencent.mm",
            "com.tencent.mm:appbrand0"
        ));
        assert!(should_skip_subprocess(
            HostKind::WeChat,
            "com.clone.wx",
            "com.clone.wx:tools"
        ));
        assert!(!should_skip_subprocess(
            HostKind::Pdd,
            "com.xunmeng.pinduoduo",
            "com.xunmeng.pinduoduo"
        ));
        assert!(should_skip_subprocess(
            HostKind::Pdd,
            "com.xunmeng.pinduoduo",
            "com.xunmeng.pinduoduo:titan"
        ));
        assert!(!should_skip_subprocess(
            HostKind::QqCow,
            "com.tencent.mobileqq",
            "com.tencent.mobileqq:MSF"
        ));
        assert!(host_uses_dexkit(HostKind::WeChat));
        assert!(host_uses_dexkit(HostKind::Generic));
        assert!(!host_uses_dexkit(HostKind::NoDexKit));
        assert!(!host_uses_dexkit(HostKind::QqCow));
    }

    #[test]
    fn diag_log_directive_defaults_off_and_is_ignored_by_scope_parser() {
        assert!(!parse_diag_log_flag(None));
        assert!(!parse_diag_log_flag(Some("# I'm Pad Ultra\ncom.tencent.mm@0\n")));
        assert!(!parse_diag_log_flag(Some("# @diag_log=0\ncom.tencent.mm@0\n")));
        let enabled_conf = "# I'm Pad Ultra\r\n  # @diag_log=1  \r\ncom.tencent.mm@0\r\n";
        assert!(parse_diag_log_flag(Some(enabled_conf)));
        let entries = parse_scope_conf(enabled_conf);
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].pkg, "com.tencent.mm");
        assert_eq!(entries[0].user_scope, UserScope::Single(0));
    }
}
