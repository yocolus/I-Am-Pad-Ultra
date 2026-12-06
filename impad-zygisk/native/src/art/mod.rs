// art/mod.rs — ART method hook engine
//
// Initialization:
//   1. Locate libart.so via dl_iterate_phdr
//   2. Probe ArtMethod size and field offsets via JNI reflection
//   3. Resolve ScopedSuspendAll, DexFile_setTrusted, etc. from ELF
//   4. Initialize dual-mapped trampoline pool
//
// hook_method atomically installs a trampoline under ScopedSuspendAll;
// unhook_method restores the original bytes and access_flags from backup.

pub mod elf;
pub mod layout;
pub mod trampoline;

use crate::art::trampoline::TrampolinePool;
use crate::{loge, logi, logw};
use jni::sys::{JNI_FALSE, JNIEnv as RawJNIEnv, jboolean, jclass, jfieldID, jmethodID, jobject};
use libc::c_int;
use std::collections::HashMap;
use std::ffi::{CStr, c_void};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicUsize, Ordering};
use std::sync::{Mutex, OnceLock};

// ── acc_flags constants (matching ART source) ────────────────────────────────────────

pub const ACC_PUBLIC: u32 = 0x0001;
pub const ACC_PRIVATE: u32 = 0x0002;
pub const ACC_PROTECTED: u32 = 0x0004;
pub const ACC_STATIC: u32 = 0x0008;
pub const ACC_NATIVE: u32 = 0x0100;
pub const ACC_ABSTRACT: u32 = 0x0400;
pub const ACC_CONSTRUCTOR: u32 = 0x0001_0000;
pub const ACC_NTERP_ENTRY_FAST_PATH: u32 = 0x0010_0000; // kAccNterpEntryPointFastPathFlag (API 31+)
pub const ACC_NTERP_INVOKE_FAST_PATH: u32 = 0x0020_0000; // kAccNterpInvokeFastPathFlag (API 31+)
pub const ACC_COMPILE_DONT_BOTHER: u32 = 0x02000000;
pub const ACC_FAST_INTERPRETER: u32 = 0x40000000; // kAccFastInterpreterToInterpreterInvoke
pub const ACC_INTRINSIC: u32 = 0x80000000;

// ── Global state ─────────────────────────────────────────────────────────────────

static G_INITIALIZED: AtomicBool = AtomicBool::new(false);

// ArtMethod layout (determined by JNI probing)
static G_ART_METHOD_SIZE: AtomicUsize = AtomicUsize::new(0);
static G_ENTRY_POINT_OFFSET: AtomicUsize = AtomicUsize::new(0);
static G_ACCESS_FLAGS_OFFSET: AtomicUsize = AtomicUsize::new(0);

// acc_precompiled varies by API level: <30 → 0, 30 → 0x00200000, ≥31 → 0x00800000
static G_ACC_PRECOMPILED: AtomicUsize = AtomicUsize::new(0);
// kAccFastInterpreterToInterpreterInvoke: API<29 → 0, else 0x40000000
static G_ACC_FAST_INTERPRETER: AtomicUsize = AtomicUsize::new(0);
// kAccNterpEntryPointFastPathFlag | kAccNterpInvokeFastPathFlag: API<31 → 0, else 0x00300000
static G_ACC_NTERP_FAST_PATH: AtomicUsize = AtomicUsize::new(0);

// JNI field IDs stored as usize (jfieldID is a raw pointer)
static G_ART_METHOD_FIELD: AtomicUsize = AtomicUsize::new(0); // Executable.artMethod J
static G_ACCESS_FLAGS_FIELD: AtomicUsize = AtomicUsize::new(0); // Executable.accessFlags I

// Function pointer globals
static G_SUSPEND_CTOR: AtomicUsize = AtomicUsize::new(0);
static G_SUSPEND_DTOR: AtomicUsize = AtomicUsize::new(0);
static G_SET_NOT_INTRINSIC: AtomicUsize = AtomicUsize::new(0);
static G_SET_DEX_FILE_TRUSTED: AtomicUsize = AtomicUsize::new(0);
static G_SET_DEX_FILE_TRUSTED_METHOD: AtomicUsize = AtomicUsize::new(0);
static G_RUNTIME_INSTANCE: AtomicUsize = AtomicUsize::new(0); // Runtime::instance_ (void**)
static G_SET_RUNTIME_DEBUG_STATE: AtomicUsize = AtomicUsize::new(0); // SetRuntimeDebugState
static G_SET_JAVA_DEBUGGABLE: AtomicUsize = AtomicUsize::new(0); // SetJavaDebuggable
static G_IS_JAVA_DEBUGGABLE: AtomicUsize = AtomicUsize::new(0); // Runtime::IsJavaDebuggable (if exported)
static G_VMRUNTIME_IS_JAVA_DEBUGGABLE: AtomicUsize = AtomicUsize::new(0); // VMRuntime_isJavaDebuggable
static G_VMRUNTIME_GET_RUNTIME_METHOD: AtomicUsize = AtomicUsize::new(0); // VMRuntime.getRuntime()
static G_VMRUNTIME_IS_DEBUGGABLE_METHOD: AtomicUsize = AtomicUsize::new(0); // VMRuntime.isJavaDebuggable()
static G_API_LEVEL: AtomicU32 = AtomicU32::new(0);
static G_QUICK_TO_INTERP_BRIDGE: AtomicUsize = AtomicUsize::new(0); // art_quick_to_interpreter_bridge
static G_DEOPT_FAIL_LOGGED: AtomicBool = AtomicBool::new(false);
static G_INIT_LOCK: Mutex<()> = Mutex::new(());

// Hook record table
struct HookRecord {
    backup_art: usize,
    original_access_flags: u32,
}
static G_HOOK_RECORDS: Mutex<Option<HashMap<usize, HookRecord>>> = Mutex::new(None);

// ── ScopedArtSuspend RAII wrapper ──────────────────────────────────────────────

#[repr(C, align(16))]
struct ScopedArtSuspend {
    storage: [u8; 256],
}

impl ScopedArtSuspend {
    unsafe fn new(reason: &'static CStr) -> Self {
        let mut s = Self {
            storage: [0u8; 256],
        };
        let ctor_fn = G_SUSPEND_CTOR.load(Ordering::Acquire);
        if ctor_fn != 0 {
            let ctor: unsafe extern "C" fn(*mut u8, *const u8, bool) = std::mem::transmute(ctor_fn);
            ctor(s.storage.as_mut_ptr(), reason.as_ptr() as *const u8, false);
        }
        s
    }
    fn active(&self) -> bool {
        G_SUSPEND_CTOR.load(Ordering::Relaxed) != 0 && G_SUSPEND_DTOR.load(Ordering::Relaxed) != 0
    }
}

impl Drop for ScopedArtSuspend {
    fn drop(&mut self) {
        let dtor_fn = G_SUSPEND_DTOR.load(Ordering::Acquire);
        if dtor_fn != 0 {
            unsafe {
                let dtor: unsafe extern "C" fn(*mut u8) = std::mem::transmute(dtor_fn);
                dtor(self.storage.as_mut_ptr());
            }
        }
    }
}

// ── WritableArtMethod RAII wrapper ────────────────────────────────────────────
// Page-by-page tracking and restoration of memory protections.

const MAX_PAGES: usize = 256 + 1; // kMaxArtMethodSize/page_size + 1

struct PageState {
    address: usize,
    length: usize,
    original_protection: c_int,
    changed: bool,
}

struct WritableArtMethod {
    pages: [PageState; MAX_PAGES],
    page_count: usize,
}

impl WritableArtMethod {
    fn new() -> Self {
        Self {
            pages: std::array::from_fn(|_| PageState {
                address: 0,
                length: 0,
                original_protection: 0,
                changed: false,
            }),
            page_count: 0,
        }
    }

    unsafe fn acquire(&mut self, address: usize, length: usize) -> bool {
        if address == 0 || length == 0 {
            return false;
        }
        let page_size = libc::sysconf(libc::_SC_PAGESIZE) as usize;
        if page_size == 0 {
            return false;
        }
        let first_page = address - address % page_size;
        let last_address = address + length - 1;
        let last_page = last_address - last_address % page_size;
        let page_count = (last_page - first_page) / page_size + 1;
        if page_count > MAX_PAGES {
            loge!(
                "Zygisk: ArtMethod page span unexpectedly large: {}",
                page_count
            );
            return false;
        }
        self.page_count = 0;
        let mut page = first_page;
        loop {
            let orig_prot = match get_prot_for_addr(page) {
                Some(p) => p,
                None => {
                    loge!("Zygisk: could not read mapping protection for {:#x}", page);
                    self.restore();
                    return false;
                }
            };
            let idx = self.page_count;
            self.pages[idx] = PageState {
                address: page,
                length: page_size,
                original_protection: orig_prot,
                changed: false,
            };
            self.page_count += 1;
            if orig_prot & libc::PROT_WRITE == 0 {
                if libc::mprotect(page as *mut _, page_size, orig_prot | libc::PROT_WRITE) != 0 {
                    loge!(
                        "Zygisk: mprotect writable failed at {:#x}: {}",
                        page,
                        std::io::Error::last_os_error()
                    );
                    self.restore();
                    return false;
                }
                self.pages[idx].changed = true;
            }
            if page == last_page {
                break;
            }
            page += page_size;
        }
        true
    }

    unsafe fn restore(&mut self) {
        for i in (0..self.page_count).rev() {
            let p = &mut self.pages[i];
            if p.changed {
                if libc::mprotect(p.address as *mut _, p.length, p.original_protection) != 0 {
                    loge!(
                        "Zygisk: mprotect restore failed at {:#x}: {}",
                        p.address,
                        std::io::Error::last_os_error()
                    );
                }
                p.changed = false;
            }
        }
    }
}

impl Drop for WritableArtMethod {
    fn drop(&mut self) {
        unsafe {
            self.restore();
        }
    }
}

fn get_prot_for_addr(addr: usize) -> Option<c_int> {
    let bytes = crate::so_hider::read_self_maps()?;
    for line in bytes.split(|&b| b == b'\n') {
        let s = std::str::from_utf8(line).unwrap_or("");
        let mut p = s.splitn(6, ' ');
        let range = p.next().unwrap_or("");
        let perms = p.next().unwrap_or("");
        if let Some((ss, es)) = range.split_once('-') {
            let start = usize::from_str_radix(ss, 16).unwrap_or(0);
            let end = usize::from_str_radix(es, 16).unwrap_or(0);
            if addr >= start && addr < end {
                let mut prot = 0i32;
                if perms.contains('r') {
                    prot |= libc::PROT_READ;
                }
                if perms.contains('w') {
                    prot |= libc::PROT_WRITE;
                }
                if perms.contains('x') {
                    prot |= libc::PROT_EXEC;
                }
                return Some(prot);
            }
        }
    }
    None
}

fn strip_addr_tag(addr: usize) -> usize {
    #[cfg(target_arch = "aarch64")]
    {
        addr & 0x0000_FFFF_FFFF_FFFF
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        addr
    }
}

/// Validate a sampled ArtMethod entry point pointer across Android ART layout changes.
/// Returns `Ok(true)` when verified inside an executable mapping, `Ok(false)` when unmapped
/// (warn-only on exotic pointer tagging), and `Err(reason)` when clearly bogus/non-exec.
fn validate_entry_point_candidate(
    entry_val: usize,
    mapped_prot: Option<c_int>,
    is_aarch64: bool,
) -> Result<bool, &'static str> {
    if entry_val == 0 {
        return Err("null entry_point");
    }
    if is_aarch64 && (entry_val & 3) != 0 {
        return Err("misaligned aarch64 entry_point");
    }
    match mapped_prot {
        Some(prot) if (prot & libc::PROT_EXEC) == 0 => Err("entry_point mapped non-executable"),
        Some(_) => Ok(true),
        None => Ok(false),
    }
}

// ── JNI initialization helpers ─────────────────────────────────────────────────────────────

/// Find Executable.artMethod (J) and Executable.accessFlags (I) field IDs.
unsafe fn init_reflection_fields(env: *mut RawJNIEnv) -> bool {
    let fns = *env;
    let exec_cls = ((*fns).v1_6.FindClass)(env, c"java/lang/reflect/Executable".as_ptr());
    if exec_cls.is_null() {
        ((*fns).v1_6.ExceptionClear)(env);
        loge!("Zygisk: Executable class not found");
        return false;
    }
    let art_method_fid =
        ((*fns).v1_6.GetFieldID)(env, exec_cls, c"artMethod".as_ptr(), c"J".as_ptr());
    if art_method_fid.is_null() {
        ((*fns).v1_6.ExceptionClear)(env);
        ((*fns).v1_6.DeleteLocalRef)(env, exec_cls);
        loge!("Zygisk: Executable.artMethod field not found");
        return false;
    }
    let access_flags_fid =
        ((*fns).v1_6.GetFieldID)(env, exec_cls, c"accessFlags".as_ptr(), c"I".as_ptr());
    if access_flags_fid.is_null() {
        ((*fns).v1_6.ExceptionClear)(env);
        ((*fns).v1_6.DeleteLocalRef)(env, exec_cls);
        loge!("Zygisk: Executable.accessFlags field not found");
        return false;
    }
    ((*fns).v1_6.DeleteLocalRef)(env, exec_cls);
    G_ART_METHOD_FIELD.store(art_method_fid as usize, Ordering::Release);
    G_ACCESS_FLAGS_FIELD.store(access_flags_fid as usize, Ordering::Release);
    true
}

/// Measure ArtMethod size by computing the difference between two adjacent
/// ArtMethod pointers obtained via Throwable.getDeclaredConstructors.
unsafe fn probe_art_method_layout(env: *mut RawJNIEnv) -> Option<(usize, usize, u32)> // (first_art_method, method_size, access_flags)
{
    let fns = *env;
    let throwable = ((*fns).v1_6.FindClass)(env, c"java/lang/Throwable".as_ptr());
    let clazz = ((*fns).v1_6.FindClass)(env, c"java/lang/Class".as_ptr());
    if throwable.is_null() || clazz.is_null() {
        ((*fns).v1_6.ExceptionClear)(env);
        if !throwable.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(env, throwable);
        }
        if !clazz.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(env, clazz);
        }
        return None;
    }
    let get_ctors = ((*fns).v1_6.GetMethodID)(
        env,
        clazz,
        c"getDeclaredConstructors".as_ptr(),
        c"()[Ljava/lang/reflect/Constructor;".as_ptr(),
    );
    ((*fns).v1_6.DeleteLocalRef)(env, clazz);
    if get_ctors.is_null() {
        ((*fns).v1_6.ExceptionClear)(env);
        ((*fns).v1_6.DeleteLocalRef)(env, throwable);
        return None;
    }
    let ctors = ((*fns).v1_6.CallObjectMethod)(env, throwable, get_ctors);
    ((*fns).v1_6.DeleteLocalRef)(env, throwable);
    if ctors.is_null() || ((*fns).v1_6.ExceptionCheck)(env) != JNI_FALSE {
        ((*fns).v1_6.ExceptionClear)(env);
        if !ctors.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(env, ctors);
        }
        return None;
    }
    let ctors_arr = ctors as jni::sys::jobjectArray;
    if ((*fns).v1_6.GetArrayLength)(env, ctors_arr) < 2 {
        ((*fns).v1_6.DeleteLocalRef)(env, ctors);
        return None;
    }
    let c0 = ((*fns).v1_6.GetObjectArrayElement)(env, ctors_arr, 0);
    let c1 = ((*fns).v1_6.GetObjectArrayElement)(env, ctors_arr, 1);
    let art_fid = G_ART_METHOD_FIELD.load(Ordering::Relaxed) as jfieldID;
    let af_fid = G_ACCESS_FLAGS_FIELD.load(Ordering::Relaxed) as jfieldID;
    let first = if !c0.is_null() && !art_fid.is_null() {
        ((*fns).v1_6.GetLongField)(env, c0, art_fid) as usize
    } else {
        0
    };
    let second = if !c1.is_null() && !art_fid.is_null() {
        ((*fns).v1_6.GetLongField)(env, c1, art_fid) as usize
    } else {
        0
    };
    let flags = if !c0.is_null() && !af_fid.is_null() {
        ((*fns).v1_6.GetIntField)(env, c0, af_fid) as u32
    } else {
        0
    };
    if !c0.is_null() {
        ((*fns).v1_6.DeleteLocalRef)(env, c0);
    }
    if !c1.is_null() {
        ((*fns).v1_6.DeleteLocalRef)(env, c1);
    }
    ((*fns).v1_6.DeleteLocalRef)(env, ctors);
    ((*fns).v1_6.ExceptionClear)(env);
    if first == 0 || second == 0 {
        return None;
    }
    let size = first.abs_diff(second);
    // Sanity check: size must fit within expected bounds
    if size < std::mem::size_of::<usize>() * 3
        || size > 256
        || size % std::mem::size_of::<usize>() != 0
    {
        loge!("Zygisk: ArtMethod probe: invalid size {}", size);
        return None;
    }
    Some((first, size, flags))
}

/// Scan ArtMethod memory for the access_flags value to determine its offset.
unsafe fn find_access_flags_offset(
    art_method: usize,
    method_size: usize,
    reflected_flags: u32,
) -> Option<usize> {
    let mut found: Option<usize> = None;
    let mut candidate = 0usize;
    while candidate + 4 <= method_size {
        let value = ((art_method + candidate) as *const u32).read_unaligned();
        if value == reflected_flags {
            if candidate == 4 {
                // preferred position (after declaring_class GC root)
                return Some(candidate);
            }
            if found.is_none() {
                found = Some(candidate);
            }
        }
        candidate += 4;
    }
    found
}

/// Resolve DexFile.setTrusted jmethodID as fallback for missing native symbol.
unsafe fn resolve_dex_file_set_trusted_method(env: *mut RawJNIEnv) -> jmethodID {
    let fns = *env;
    let cls = ((*fns).v1_6.FindClass)(env, c"dalvik/system/DexFile".as_ptr());
    if cls.is_null() {
        ((*fns).v1_6.ExceptionClear)(env);
        return std::ptr::null_mut();
    }
    // setTrusted(Object cookie) is package-private static
    let mid = ((*fns).v1_6.GetStaticMethodID)(
        env,
        cls,
        c"setTrusted".as_ptr(),
        c"(Ljava/lang/Object;)V".as_ptr(),
    );
    if mid.is_null() {
        ((*fns).v1_6.ExceptionClear)(env);
    }
    ((*fns).v1_6.DeleteLocalRef)(env, cls);
    mid
}

/// Resolve VMRuntime.getRuntime() and VMRuntime.isJavaDebuggable() jmethodIDs as fallback
/// when native VMRuntime_isJavaDebuggable / Runtime::IsJavaDebuggable symbols are unavailable.
unsafe fn resolve_vmruntime_debuggable_methods(env: *mut RawJNIEnv) -> (jmethodID, jmethodID) {
    let fns = *env;
    let cls = ((*fns).v1_6.FindClass)(env, c"dalvik/system/VMRuntime".as_ptr());
    if cls.is_null() {
        ((*fns).v1_6.ExceptionClear)(env);
        return (std::ptr::null_mut(), std::ptr::null_mut());
    }
    let get_rt = ((*fns).v1_6.GetStaticMethodID)(
        env,
        cls,
        c"getRuntime".as_ptr(),
        c"()Ldalvik/system/VMRuntime;".as_ptr(),
    );
    if get_rt.is_null() {
        ((*fns).v1_6.ExceptionClear)(env);
        ((*fns).v1_6.DeleteLocalRef)(env, cls);
        return (std::ptr::null_mut(), std::ptr::null_mut());
    }
    let is_dbg = ((*fns).v1_6.GetMethodID)(
        env,
        cls,
        c"isJavaDebuggable".as_ptr(),
        c"()Z".as_ptr(),
    );
    if is_dbg.is_null() {
        ((*fns).v1_6.ExceptionClear)(env);
        ((*fns).v1_6.DeleteLocalRef)(env, cls);
        return (std::ptr::null_mut(), std::ptr::null_mut());
    }
    ((*fns).v1_6.DeleteLocalRef)(env, cls);
    (get_rt, is_dbg)
}

fn cached_api_level() -> u32 {
    let cached = G_API_LEVEL.load(Ordering::Acquire);
    if cached > 0 {
        cached
    } else {
        layout::android_api_level()
    }
}

fn has_dex_file_trust_backend() -> bool {
    G_SET_DEX_FILE_TRUSTED.load(Ordering::Relaxed) != 0
        || G_SET_DEX_FILE_TRUSTED_METHOD.load(Ordering::Relaxed) != 0
}

fn nterp_fast_path_mask_for_api(api: u32) -> u32 {
    if api >= 31 {
        ACC_NTERP_ENTRY_FAST_PATH | ACC_NTERP_INVOKE_FAST_PATH
    } else {
        0
    }
}

// ── Public API ──────────────────────────────────────────────────────────────────

/// Initialize the ART hook engine: probe layout, resolve symbols, allocate trampoline pool.
pub fn init(env: *mut RawJNIEnv) -> bool {
    if G_INITIALIZED.load(Ordering::Acquire) {
        return true;
    }
    let _init_guard = G_INIT_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    if G_INITIALIZED.load(Ordering::Acquire) {
        return true;
    }

    // 1. Locate libart.so
    let art = match elf::find_art_library() {
        Some(a) => a,
        None => {
            loge!("Zygisk: libart.so not found");
            return false;
        }
    };

    // 2. Probe reflection field IDs
    if !unsafe { init_reflection_fields(env) } {
        loge!("Zygisk: failed to probe ART reflection fields");
        return false;
    }

    // 3. Probe ArtMethod layout via JNI
    let (first_art_method, method_size, sample_flags) =
        match unsafe { probe_art_method_layout(env) } {
            Some(v) => v,
            None => {
                loge!("Zygisk: failed to probe ART method layout");
                return false;
            }
        };

    // 4. Scan for access_flags offset
    let access_flags_offset =
        match unsafe { find_access_flags_offset(first_art_method, method_size, sample_flags) } {
            Some(o) => o,
            None => {
                loge!("Zygisk: failed to find access_flags offset");
                return false;
            }
        };

    // 5. Entry point offset is at the end of ArtMethod
    let entry_point_offset = method_size - std::mem::size_of::<usize>();
    if access_flags_offset + 4 > entry_point_offset {
        loge!(
            "Zygisk: invalid layout: flags={} entry={} size={}",
            access_flags_offset,
            entry_point_offset,
            method_size
        );
        return false;
    }
    let sample_entry =
        unsafe { ((first_art_method + entry_point_offset) as *const usize).read_unaligned() };
    let sample_prot = get_prot_for_addr(strip_addr_tag(sample_entry));
    match validate_entry_point_candidate(sample_entry, sample_prot, cfg!(target_arch = "aarch64")) {
        Ok(true) => {}
        Ok(false) => {
            logw!(
                "Zygisk: ArtMethod entry_point {:#x} not found in /proc/self/maps; proceeding cautiously",
                sample_entry
            );
        }
        Err(reason) => {
            loge!(
                "Zygisk: invalid ArtMethod entry_point ({reason}): addr={:#x} offset={} size={}",
                sample_entry,
                entry_point_offset,
                method_size
            );
            return false;
        }
    }

    // 6. Resolve required symbols (ScopedSuspendAll ctor/dtor)
    let mut debugdata: Option<Option<Vec<u8>>> = None;
    let mut resolve = |sym: &str, prefix: bool| -> usize {
        let addr = elf::resolve_art_symbol(art.base, &art.path, sym, prefix);
        if addr != 0 {
            return addr;
        }
        let Some(buf) = debugdata
            .get_or_insert_with(|| elf::load_debugdata(&art.path))
            .as_deref()
        else {
            return 0;
        };
        let Some(mini) = elf::ElfFile::from_slice(buf) else {
            return 0;
        };
        if let Some(off) = mini.find_symbol_with_prefix(sym, prefix) {
            logi!("Zygisk: {sym} resolved from .gnu_debugdata");
            art.base + off
        } else {
            0
        }
    };
    let suspend_ctor = {
        let v = resolve("_ZN3art16ScopedSuspendAllC2EPKcb", false);
        if v != 0 {
            v
        } else {
            resolve("_ZN3art16ScopedSuspendAllC1EPKcb", false)
        }
    };
    let suspend_dtor = {
        let v = resolve("_ZN3art16ScopedSuspendAllD2Ev", false);
        if v != 0 {
            v
        } else {
            resolve("_ZN3art16ScopedSuspendAllD1Ev", false)
        }
    };

    // SetNotIntrinsic (optional)
    let set_not_intrinsic = resolve("_ZN3art9ArtMethod15SetNotIntrinsicEv", false);

    // 7. Access flag masks & hidden-api trust check by API level
    let api = layout::android_api_level();

    // DexFile_setTrusted symbol (required on API 28+, optional on API 27)
    let set_trusted = resolve(
        "_ZN3artL18DexFile_setTrustedEP7_JNIEnvP7_jclassP8_jobject",
        true,
    );
    let set_trusted_method = if set_trusted == 0 && api >= 28 {
        unsafe { resolve_dex_file_set_trusted_method(env) as usize }
    } else {
        0
    };

    if suspend_ctor == 0 || suspend_dtor == 0 || (api >= 28 && set_trusted == 0 && set_trusted_method == 0) {
        loge!(
            "Zygisk: required ART entry missing: api={api} ctor={:#x} dtor={:#x} trusted_sym={:#x} trusted_mid={:#x}",
            suspend_ctor,
            suspend_dtor,
            set_trusted,
            set_trusted_method
        );
        return false;
    }

    let acc_precompiled: u32 = if api < 30 {
        0
    } else if api >= 31 {
        0x00800000
    } else {
        0x00200000
    };
    let acc_fast_interpreter: u32 = if api < 29 { 0 } else { ACC_FAST_INTERPRETER };
    let acc_nterp_fast_path = nterp_fast_path_mask_for_api(api);

    // 8. trampoline pool
    let pool = match TrampolinePool::new() {
        Some(p) => p,
        None => {
            loge!("Zygisk: TrampolinePool init failed");
            return false;
        }
    };

    // Commit global state
    G_API_LEVEL.store(api, Ordering::Release);
    G_ART_METHOD_SIZE.store(method_size, Ordering::Release);
    G_ENTRY_POINT_OFFSET.store(entry_point_offset, Ordering::Release);
    G_ACCESS_FLAGS_OFFSET.store(access_flags_offset, Ordering::Release);
    G_ACC_PRECOMPILED.store(acc_precompiled as usize, Ordering::Release);
    G_ACC_FAST_INTERPRETER.store(acc_fast_interpreter as usize, Ordering::Release);
    G_ACC_NTERP_FAST_PATH.store(acc_nterp_fast_path as usize, Ordering::Release);
    G_SUSPEND_CTOR.store(suspend_ctor, Ordering::Release);
    G_SUSPEND_DTOR.store(suspend_dtor, Ordering::Release);
    if set_not_intrinsic != 0 {
        G_SET_NOT_INTRINSIC.store(set_not_intrinsic, Ordering::Release);
    } else {
        logw!("Zygisk: ArtMethod::SetNotIntrinsic unavailable; using access-flag fallback");
    }
    if set_trusted != 0 {
        G_SET_DEX_FILE_TRUSTED.store(set_trusted, Ordering::Release);
    } else if api >= 28 {
        G_SET_DEX_FILE_TRUSTED_METHOD.store(set_trusted_method, Ordering::Release);
        logw!("Zygisk: DexFile_setTrusted symbol unavailable; using registered JNI method");
    }
    // OEM compat: resolve Runtime symbols (optional, logs warning on failure)
    let runtime_instance = resolve("_ZN3art7Runtime9instance_E", false);
    let set_runtime_debug_state = resolve(
        "_ZN3art7Runtime20SetRuntimeDebugStateENS0_17RuntimeDebugStateE",
        false,
    );
    let set_java_debuggable = resolve("_ZN3art7Runtime17SetJavaDebuggableEb", false);
    let vmruntime_is_java_debuggable = resolve(
        "_ZN3artL26VMRuntime_isJavaDebuggableEP7_JNIEnvP8_jobject",
        true,
    );
    let is_java_debuggable = resolve("_ZNK3art7Runtime16IsJavaDebuggableEv", false);
    if runtime_instance != 0 {
        G_RUNTIME_INSTANCE.store(runtime_instance, Ordering::Release);
    }
    if set_runtime_debug_state != 0 {
        G_SET_RUNTIME_DEBUG_STATE.store(set_runtime_debug_state, Ordering::Release);
    }
    if set_java_debuggable != 0 {
        G_SET_JAVA_DEBUGGABLE.store(set_java_debuggable, Ordering::Release);
    }
    if vmruntime_is_java_debuggable != 0 {
        G_VMRUNTIME_IS_JAVA_DEBUGGABLE.store(vmruntime_is_java_debuggable, Ordering::Release);
    }
    if is_java_debuggable != 0 {
        G_IS_JAVA_DEBUGGABLE.store(is_java_debuggable, Ordering::Release);
    }
    if api >= 28 && vmruntime_is_java_debuggable == 0 && is_java_debuggable == 0 {
        let (get_rt_mid, is_dbg_mid) = unsafe { resolve_vmruntime_debuggable_methods(env) };
        if !get_rt_mid.is_null() && !is_dbg_mid.is_null() {
            G_VMRUNTIME_GET_RUNTIME_METHOD.store(get_rt_mid as usize, Ordering::Release);
            G_VMRUNTIME_IS_DEBUGGABLE_METHOD.store(is_dbg_mid as usize, Ordering::Release);
        }
    }
    if runtime_instance == 0 || (set_runtime_debug_state == 0 && set_java_debuggable == 0) {
        logw!("Zygisk: Runtime::instance_ or SetRuntimeDebugState unavailable");
    }

    let quick_to_interp = resolve("art_quick_to_interpreter_bridge", false);
    if quick_to_interp != 0 {
        G_QUICK_TO_INTERP_BRIDGE.store(quick_to_interp, Ordering::Release);
    } else {
        logw!("Zygisk: art_quick_to_interpreter_bridge unavailable; caller deoptimization disabled");
    }

    G_HOOK_RECORDS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .get_or_insert_with(HashMap::new);
    G_POOL_STORAGE.get_or_init(|| pool);
    G_INITIALIZED.store(true, Ordering::Release);

    logi!(
        "Zygisk: ART layout: method_size={} entry_offset={} access_flags_offset={} api={} quick_to_interp={:#x}",
        method_size,
        entry_point_offset,
        access_flags_offset,
        api,
        quick_to_interp
    );
    true
}

static G_POOL_STORAGE: OnceLock<TrampolinePool> = OnceLock::new();

pub fn is_initialized() -> bool {
    G_INITIALIZED.load(Ordering::Acquire)
}

/// Get the ArtMethod pointer from a java.lang.reflect.Executable.
/// Prefers JNI GetLongField(artMethod), falls back to FromReflectedMethod.
pub fn get_art_method(env: *mut RawJNIEnv, executable: jobject) -> usize {
    if executable.is_null() {
        return 0;
    }
    unsafe {
        let fns = *env;
        let art_fid = G_ART_METHOD_FIELD.load(Ordering::Relaxed) as jfieldID;
        if !art_fid.is_null() {
            let val = ((*fns).v1_6.GetLongField)(env, executable, art_fid) as usize;
            if ((*fns).v1_6.ExceptionCheck)(env) == JNI_FALSE && val != 0 {
                return val;
            }
            ((*fns).v1_6.ExceptionClear)(env);
        }
        // Fallback: FromReflectedMethod
        ((*fns).v1_6.FromReflectedMethod)(env, executable) as usize
    }
}

/// Install a method hook. Caller must ensure target/backup/bridge are valid ArtMethod pointers.
pub fn hook_method(
    _env: *mut RawJNIEnv,
    target_art: usize,
    backup_art: usize,
    bridge_art: usize,
) -> i32 {
    if !is_initialized() || target_art == 0 || backup_art == 0 || bridge_art == 0 {
        return -1;
    }

    let suspend = unsafe { ScopedArtSuspend::new(c"ArtHooker Hooking") };
    if !suspend.active() {
        loge!("Zygisk: ART mutation suspend guard unavailable");
        return -2;
    }

    let method_size = G_ART_METHOD_SIZE.load(Ordering::Relaxed);
    let af_off = G_ACCESS_FLAGS_OFFSET.load(Ordering::Relaxed);
    let ep_off = G_ENTRY_POINT_OFFSET.load(Ordering::Relaxed);
    let precomp = G_ACC_PRECOMPILED.load(Ordering::Relaxed) as u32;
    let fast_interp = G_ACC_FAST_INTERPRETER.load(Ordering::Relaxed) as u32;
    let nterp_fast_path = G_ACC_NTERP_FAST_PATH.load(Ordering::Relaxed) as u32;

    unsafe {
        // Prevent double-hooking
        if G_HOOK_RECORDS
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .is_some_and(|m| m.contains_key(&target_art))
        {
            loge!(
                "Zygisk: target={:#x} already has an active hook",
                target_art
            );
            return -3;
        }

        let mut tw = WritableArtMethod::new();
        let mut bw = WritableArtMethod::new();
        let mut brw = WritableArtMethod::new();
        if !tw.acquire(target_art, method_size) {
            return -4;
        }
        if !bw.acquire(backup_art, method_size) {
            return -5;
        }
        if !brw.acquire(bridge_art, method_size) {
            return -6;
        }

        // Reserve and populate trampoline before mutating target/bridge/backup ArtMethod state.
        let pool = match G_POOL_STORAGE.get() {
            Some(p) => p,
            None => return -7,
        };
        let trampoline = pool.allocate(bridge_art, ep_off);
        if trampoline.is_null() {
            return -8;
        }

        // Pristine copy of original access_flags
        let original_access_flags = ((target_art + af_off) as *const u32).read_volatile();

        // Set bridge: add ACC_COMPILE_DONT_BOTHER, clear precompiled
        let bridge_af = (bridge_art + af_off) as *mut u32;
        bridge_af.write_volatile((bridge_af.read_volatile() | ACC_COMPILE_DONT_BOTHER) & !precomp);

        // Target: clear intrinsic, re-read flags (set_not_intrinsic may have changed them)
        call_set_not_intrinsic(target_art);
        let target_af = (target_art + af_off) as *mut u32;
        let mut target_flags = target_af.read_volatile(); // re-read, don't use snapshot
        target_flags = (target_flags | ACC_COMPILE_DONT_BOTHER) & !precomp;
        target_af.write_volatile(target_flags);

        // Snapshot target into backup
        std::ptr::copy_nonoverlapping(target_art as *const u8, backup_art as *mut u8, method_size);

        // Clear target's fast_interpreter and Nterp fast-path bits
        target_af.write_volatile(target_af.read_volatile() & !fast_interp & !nterp_fast_path);

        // Non-static backup methods become private
        let baf = (backup_art + af_off) as *mut u32;
        if baf.read_volatile() & ACC_STATIC == 0 {
            baf.write_volatile((baf.read_volatile() | ACC_PRIVATE) & !(ACC_PUBLIC | ACC_PROTECTED));
        }

        let ep_ptr = (target_art + ep_off) as *mut *const u8;
        ep_ptr.write_volatile(trampoline);

        G_HOOK_RECORDS
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get_or_insert_with(HashMap::new)
            .insert(
                target_art,
                HookRecord {
                    backup_art,
                    original_access_flags,
                },
            );
    }
    logi!(
        "Zygisk: hooked target={:#x} bridge={:#x}",
        target_art,
        bridge_art
    );
    0
}

unsafe fn call_set_not_intrinsic(art_method: usize) {
    let fn_ptr = G_SET_NOT_INTRINSIC.load(Ordering::Relaxed);
    if fn_ptr != 0 {
        let f: unsafe extern "C" fn(*mut c_void) = std::mem::transmute(fn_ptr);
        f(art_method as *mut c_void);
    } else {
        // Fallback: manually clear ACC_INTRINSIC
        let af_off = G_ACCESS_FLAGS_OFFSET.load(Ordering::Relaxed);
        let af = (art_method + af_off) as *mut u32;
        af.write_volatile(af.read_volatile() & !ACC_INTRINSIC);
    }
}

/// Uninstall a method hook by restoring from backup.
pub fn unhook_method(_env: *mut RawJNIEnv, target_art: usize, backup_art: usize) -> i32 {
    if !is_initialized() || target_art == 0 || backup_art == 0 {
        return -1;
    }

    let method_size = G_ART_METHOD_SIZE.load(Ordering::Relaxed);
    let af_off = G_ACCESS_FLAGS_OFFSET.load(Ordering::Relaxed);

    let original_access_flags = {
        let records = G_HOOK_RECORDS.lock().unwrap_or_else(|e| e.into_inner());
        match records.as_ref().and_then(|m| m.get(&target_art)) {
            Some(r) if r.backup_art == backup_art => r.original_access_flags,
            _ => {
                loge!(
                    "Zygisk: unhook: target={:#x} has no matching active hook",
                    target_art
                );
                return -2;
            }
        }
    };

    let suspend = unsafe { ScopedArtSuspend::new(c"ArtHooker Unhooking") };
    if !suspend.active() {
        return -3;
    }

    unsafe {
        let mut tw = WritableArtMethod::new();
        if !tw.acquire(target_art, method_size) {
            return -4;
        }
        std::ptr::copy_nonoverlapping(backup_art as *const u8, target_art as *mut u8, method_size);
        ((target_art + af_off) as *mut u32).write_volatile(original_access_flags);
    }
    if let Some(records) = G_HOOK_RECORDS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_mut()
    {
        records.remove(&target_art);
    }
    logi!("Zygisk: unhooked target={:#x}", target_art);
    0
}

fn log_deopt_failure_once(reason: &str, target_art: usize) {
    if !G_DEOPT_FAIL_LOGGED.swap(true, Ordering::AcqRel) {
        logw!("Zygisk: deoptimize_method failed ({reason}) target={target_art:#x}");
    }
}

/// Deoptimize a caller ArtMethod by clearing precompiled/fast-interpreter flags
/// and routing its quick code entry point to `art_quick_to_interpreter_bridge`.
pub fn deoptimize_method(_env: *mut RawJNIEnv, target_art: usize) -> bool {
    if !is_initialized() || target_art == 0 {
        log_deopt_failure_once("not_initialized_or_null", target_art);
        return false;
    }
    let interp_bridge = G_QUICK_TO_INTERP_BRIDGE.load(Ordering::Acquire);
    if interp_bridge == 0 {
        log_deopt_failure_once("interp_bridge_unavailable", target_art);
        return false;
    }

    let method_size = G_ART_METHOD_SIZE.load(Ordering::Relaxed);
    let af_off = G_ACCESS_FLAGS_OFFSET.load(Ordering::Relaxed);
    let ep_off = G_ENTRY_POINT_OFFSET.load(Ordering::Relaxed);
    let precomp = G_ACC_PRECOMPILED.load(Ordering::Relaxed) as u32;
    let fast_interp = G_ACC_FAST_INTERPRETER.load(Ordering::Relaxed) as u32;
    let nterp_fast_path = G_ACC_NTERP_FAST_PATH.load(Ordering::Relaxed) as u32;

    let suspend = unsafe { ScopedArtSuspend::new(c"ArtHooker Deoptimizing") };
    if !suspend.active() {
        log_deopt_failure_once("suspend_inactive", target_art);
        return false;
    }

    unsafe {
        if G_HOOK_RECORDS
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .is_some_and(|m| m.contains_key(&target_art))
        {
            return false;
        }
        let orig_flags = ((target_art + af_off) as *const u32).read_volatile();
        if (orig_flags & (ACC_NATIVE | ACC_ABSTRACT)) != 0
            || ((orig_flags & ACC_STATIC) != 0 && (orig_flags & ACC_CONSTRUCTOR) != 0)
        {
            return false;
        }
        let ep_ptr = (target_art + ep_off) as *mut usize;
        if ep_ptr.read_volatile() == interp_bridge {
            return true;
        }
        let mut tw = WritableArtMethod::new();
        if !tw.acquire(target_art, method_size) {
            log_deopt_failure_once("mprotect_failed", target_art);
            return false;
        }
        call_set_not_intrinsic(target_art);
        let af_ptr = (target_art + af_off) as *mut u32;
        let updated = (af_ptr.read_volatile() | ACC_COMPILE_DONT_BOTHER)
            & !precomp
            & !fast_interp
            & !nterp_fast_path;
        af_ptr.write_volatile(updated);
        ep_ptr.write_volatile(interp_bridge);
    }
    true
}

/// Temporarily enable Runtime debug state around DexFile_setTrusted and restore the previous state.
static G_DEBUG_STATE_OFFSET: AtomicUsize = AtomicUsize::new(usize::MAX);
static G_DEBUG_STATE_WIDTH: AtomicUsize = AtomicUsize::new(0);
static G_TRUST_DEBUG_LOCK: Mutex<()> = Mutex::new(());

enum TrustDebugGuard {
    None,
    DirectWrite {
        offset: usize,
        width: usize,
        prev: u32,
    },
    SetJavaDebuggable,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(not(any(target_arch = "aarch64", test)), allow(dead_code))]
enum DebugStateDecode {
    Found(usize, usize),
    Complex,
}

#[cfg_attr(not(any(target_arch = "aarch64", test)), allow(dead_code))]
fn decode_arm64_debug_state_setter(insns: &[u32]) -> DebugStateDecode {
    // Accept only pure leaf setters:
    // [BTI/PACIASP/PACIBSP/NOP]* [ADD Xd, X0, #imm{, LSL #12}]?
    // (STR|STRB|STLR|STLRB) W1, [X0|Xd{, #imm}]
    // [AUTIASP/AUTIBSP/NOP]* (RET|RETAA|RETAB)
    let mut base_reg: u32 = 0; // X0
    let mut base_offset: usize = 0;
    let mut saw_add = false;
    let mut found: Option<(usize, usize)> = None;

    for &insn in insns {
        // NOP
        if insn == 0xD503_201F {
            continue;
        }
        if found.is_none() {
            // BTI [c|j|jc]
            if (insn & 0xFFFF_FF3F) == 0xD503_241F {
                continue;
            }
            // PACIASP / PACIBSP
            if insn == 0xD503_233F || insn == 0xD503_237F {
                continue;
            }
            // ADD Xd, X0, #imm12{, LSL #12} (rd != 31)
            if !saw_add && (insn & 0xFF80_03E0) == 0x9100_0000 {
                let rd = insn & 0x1F;
                if rd != 31 {
                    let mut imm = ((insn >> 10) & 0xFFF) as usize;
                    if (insn & 0x0040_0000) != 0 {
                        imm <<= 12;
                    }
                    base_reg = rd;
                    base_offset = imm;
                    saw_add = true;
                    continue;
                }
            }
            // STR W1, [base_reg, #imm12*4]
            if (insn & 0xFFC0_001F) == 0xB900_0001 && ((insn >> 5) & 0x1F) == base_reg {
                let imm = (((insn >> 10) & 0xFFF) as usize) * 4;
                let off = base_offset + imm;
                if off > 0 && off < 65536 {
                    found = Some((off, 4));
                    continue;
                }
                return DebugStateDecode::Complex;
            }
            // STRB W1, [base_reg, #imm12]
            if (insn & 0xFFC0_001F) == 0x3900_0001 && ((insn >> 5) & 0x1F) == base_reg {
                let imm = ((insn >> 10) & 0xFFF) as usize;
                let off = base_offset + imm;
                if off > 0 && off < 65536 {
                    found = Some((off, 1));
                    continue;
                }
                return DebugStateDecode::Complex;
            }
            // STLR W1, [base_reg]
            if (insn & 0xFFFF_FC1F) == 0x889F_FC01 && ((insn >> 5) & 0x1F) == base_reg {
                if base_offset > 0 && base_offset < 65536 {
                    found = Some((base_offset, 4));
                    continue;
                }
                return DebugStateDecode::Complex;
            }
            // STLRB W1, [base_reg]
            if (insn & 0xFFFF_FC1F) == 0x089F_FC01 && ((insn >> 5) & 0x1F) == base_reg {
                if base_offset > 0 && base_offset < 65536 {
                    found = Some((base_offset, 1));
                    continue;
                }
                return DebugStateDecode::Complex;
            }
            return DebugStateDecode::Complex;
        } else {
            // AUTIASP / AUTIBSP
            if insn == 0xD503_23BF || insn == 0xD503_23FF {
                continue;
            }
            // RET / RETAA / RETAB
            if insn == 0xD65F_03C0 || insn == 0xD65F_0BFF || insn == 0xD65F_0FFF {
                return match found {
                    Some((off, width)) => DebugStateDecode::Found(off, width),
                    None => DebugStateDecode::Complex,
                };
            }
            return DebugStateDecode::Complex;
        }
    }
    DebugStateDecode::Complex
}

unsafe fn resolve_debug_state_layout() -> (usize, usize) {
    let offset = G_DEBUG_STATE_OFFSET.load(Ordering::Acquire);
    if offset != usize::MAX {
        return (offset, G_DEBUG_STATE_WIDTH.load(Ordering::Acquire));
    }
    let set_dbg = G_SET_RUNTIME_DEBUG_STATE.load(Ordering::Relaxed);
    let (new_offset, new_width) = if set_dbg != 0 {
        #[cfg(target_arch = "aarch64")]
        let decoded = {
            let read_base = strip_addr_tag(set_dbg);
            let readable = (read_base & 3) == 0
                && get_prot_for_addr(read_base).is_some_and(|p| (p & libc::PROT_READ) != 0);
            if readable {
                let mut insns = [0u32; 8];
                let mut len = 0usize;
                let start_page = read_base & !0xFFF;
                for i in 0..8 {
                    let addr = read_base + i * 4;
                    if (addr & !0xFFF) != start_page
                        && !get_prot_for_addr(addr).is_some_and(|p| (p & libc::PROT_READ) != 0)
                    {
                        break;
                    }
                    let insn = (addr as *const u32).read_unaligned();
                    insns[len] = insn;
                    len += 1;
                    if insn == 0xD65F_03C0 || insn == 0xD65F_0BFF || insn == 0xD65F_0FFF {
                        break;
                    }
                }
                Some(decode_arm64_debug_state_setter(&insns[..len]))
            } else {
                None
            }
        };
        #[cfg(not(target_arch = "aarch64"))]
        let decoded: Option<DebugStateDecode> = {
            let _ = set_dbg;
            None
        };

        match decoded {
            Some(DebugStateDecode::Found(off, width)) => (off, width),
            Some(DebugStateDecode::Complex) => {
                logw!("Zygisk: SetRuntimeDebugState is non-leaf; skipping debug_state_ layout");
                (0, 0)
            }
            None => {
                logw!("Zygisk: SetRuntimeDebugState static decode unavailable; skipping unsafe fake-Runtime probe");
                (0, 0)
            }
        }
    } else {
        (0, 0)
    };
    G_DEBUG_STATE_WIDTH.store(new_width, Ordering::Release);
    G_DEBUG_STATE_OFFSET.store(new_offset, Ordering::Release);
    if new_offset != 0 {
        logi!("Zygisk: debug_state_ layout offset={new_offset} width={new_width}");
    }
    (new_offset, new_width)
}

unsafe fn is_runtime_java_debuggable(env: *mut RawJNIEnv, runtime: *const std::ffi::c_void) -> bool {
    let vmrt_sym = G_VMRUNTIME_IS_JAVA_DEBUGGABLE.load(Ordering::Relaxed);
    if vmrt_sym != 0 {
        let f: unsafe extern "C" fn(*mut RawJNIEnv, jobject) -> jboolean =
            std::mem::transmute(vmrt_sym);
        return f(env, std::ptr::null_mut()) != JNI_FALSE;
    }

    let is_dbgbl = G_IS_JAVA_DEBUGGABLE.load(Ordering::Relaxed);
    if is_dbgbl != 0 {
        let f: unsafe extern "C" fn(*const std::ffi::c_void) -> bool =
            std::mem::transmute(is_dbgbl);
        return f(runtime);
    }

    let get_rt_mid = G_VMRUNTIME_GET_RUNTIME_METHOD.load(Ordering::Relaxed) as jmethodID;
    let is_dbg_mid = G_VMRUNTIME_IS_DEBUGGABLE_METHOD.load(Ordering::Relaxed) as jmethodID;
    if !env.is_null() && !get_rt_mid.is_null() && !is_dbg_mid.is_null() {
        let fns = *env;
        let cls = ((*fns).v1_6.FindClass)(env, c"dalvik/system/VMRuntime".as_ptr());
        if cls.is_null() {
            ((*fns).v1_6.ExceptionClear)(env);
            return false;
        }
        let rt_obj = ((*fns).v1_6.CallStaticObjectMethod)(env, cls, get_rt_mid);
        if ((*fns).v1_6.ExceptionCheck)(env) != JNI_FALSE || rt_obj.is_null() {
            ((*fns).v1_6.ExceptionClear)(env);
            if !rt_obj.is_null() {
                ((*fns).v1_6.DeleteLocalRef)(env, rt_obj);
            }
            ((*fns).v1_6.DeleteLocalRef)(env, cls);
            return false;
        }
        let res = ((*fns).v1_6.CallBooleanMethod)(env, rt_obj, is_dbg_mid);
        let ok = ((*fns).v1_6.ExceptionCheck)(env) == JNI_FALSE;
        if !ok {
            ((*fns).v1_6.ExceptionClear)(env);
        }
        ((*fns).v1_6.DeleteLocalRef)(env, rt_obj);
        ((*fns).v1_6.DeleteLocalRef)(env, cls);
        return ok && res != JNI_FALSE;
    }

    false
}

unsafe fn enter_trust_debug_state(env: *mut RawJNIEnv) -> TrustDebugGuard {
    let instance_ptr = G_RUNTIME_INSTANCE.load(Ordering::Relaxed);
    if instance_ptr == 0 {
        return TrustDebugGuard::None;
    }
    let runtime = *(instance_ptr as *const *mut std::ffi::c_void);
    if runtime.is_null() {
        return TrustDebugGuard::None;
    }

    let (offset, width) = resolve_debug_state_layout();
    if offset != 0 {
        let ptr = (runtime as *mut u8).add(offset);
        match width {
            1 => {
                let prev = ptr.read_volatile();
                if prev <= 2 {
                    if prev < 2 {
                        ptr.write_volatile(2u8);
                    }
                    return TrustDebugGuard::DirectWrite {
                        offset,
                        width,
                        prev: prev as u32,
                    };
                }
                logw!(
                    "Zygisk: unexpected debug_state_ value {prev} at offset {offset}; skipping direct write"
                );
            }
            4 => {
                let ptr32 = ptr as *mut u32;
                let prev = ptr32.read_volatile();
                if prev <= 2 {
                    if prev < 2 {
                        ptr32.write_volatile(2u32);
                    }
                    return TrustDebugGuard::DirectWrite {
                        offset,
                        width,
                        prev,
                    };
                }
                logw!(
                    "Zygisk: unexpected debug_state_ value {prev} at offset {offset}; skipping direct write"
                );
            }
            _ => {}
        }
    }

    if is_runtime_java_debuggable(env, runtime) {
        return TrustDebugGuard::None;
    }

    let set_dbgbl = G_SET_JAVA_DEBUGGABLE.load(Ordering::Relaxed);
    if set_dbgbl != 0 {
        let f: unsafe extern "C" fn(*mut std::ffi::c_void, bool) = std::mem::transmute(set_dbgbl);
        f(runtime, true);
        return TrustDebugGuard::SetJavaDebuggable;
    }
    TrustDebugGuard::None
}

unsafe fn exit_trust_debug_state(guard: TrustDebugGuard) {
    let instance_ptr = G_RUNTIME_INSTANCE.load(Ordering::Relaxed);
    if instance_ptr == 0 {
        return;
    }
    let runtime = *(instance_ptr as *const *mut std::ffi::c_void);
    if runtime.is_null() {
        return;
    }

    match guard {
        TrustDebugGuard::DirectWrite { offset, width, prev } => {
            if prev < 2 {
                let ptr = (runtime as *mut u8).add(offset);
                match width {
                    1 => ptr.write_volatile(prev as u8),
                    4 => (ptr as *mut u32).write_volatile(prev),
                    _ => {}
                }
            }
        }
        TrustDebugGuard::SetJavaDebuggable => {
            let set_dbgbl = G_SET_JAVA_DEBUGGABLE.load(Ordering::Relaxed);
            if set_dbgbl != 0 {
                let f: unsafe extern "C" fn(*mut std::ffi::c_void, bool) =
                    std::mem::transmute(set_dbgbl);
                f(runtime, false);
            }
        }
        TrustDebugGuard::None => {}
    }
}

/// Trust a DexFile via mCookie + DexFile_setTrusted (or JNI fallback).
/// Wraps the call in enter_trust_debug_state/exit_trust_debug_state for OEM compatibility.
pub fn trust_dex_file(env: *mut RawJNIEnv, dex_file: jobject) -> bool {
    if !is_initialized() || env.is_null() || dex_file.is_null() {
        return false;
    }
    if cached_api_level() < 28 {
        return true;
    }
    if !has_dex_file_trust_backend() {
        return false;
    }
    unsafe {
        let fns = *env;
        // Find dalvik.system.DexFile class
        let dex_cls = ((*fns).v1_6.FindClass)(env, c"dalvik/system/DexFile".as_ptr());
        if dex_cls.is_null() {
            ((*fns).v1_6.ExceptionClear)(env);
            loge!("Zygisk: DexFile class not found");
            return false;
        }
        // Get mCookie field
        let cookie_fid = ((*fns).v1_6.GetFieldID)(
            env,
            dex_cls,
            c"mCookie".as_ptr(),
            c"Ljava/lang/Object;".as_ptr(),
        );
        if cookie_fid.is_null() {
            ((*fns).v1_6.ExceptionClear)(env);
            ((*fns).v1_6.DeleteLocalRef)(env, dex_cls);
            loge!("Zygisk: DexFile.mCookie not found");
            return false;
        }
        let cookie = ((*fns).v1_6.GetObjectField)(env, dex_file, cookie_fid);
        if ((*fns).v1_6.ExceptionCheck)(env) != JNI_FALSE || cookie.is_null() {
            ((*fns).v1_6.ExceptionClear)(env);
            if !cookie.is_null() {
                ((*fns).v1_6.DeleteLocalRef)(env, cookie);
            }
            ((*fns).v1_6.DeleteLocalRef)(env, dex_cls);
            loge!("Zygisk: DexFile.mCookie is null");
            return false;
        }
        // Call DexFile_setTrusted with debug state toggle serialized across threads
        let _debug_guard = G_TRUST_DEBUG_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let prev_debug_state = enter_trust_debug_state(env);
        let sym_fn = G_SET_DEX_FILE_TRUSTED.load(Ordering::Relaxed);
        if sym_fn != 0 {
            type SetTrustedFn = unsafe extern "C" fn(*mut RawJNIEnv, jclass, jobject);
            let f: SetTrustedFn = std::mem::transmute(sym_fn);
            f(env, dex_cls, cookie);
        } else {
            let mid = G_SET_DEX_FILE_TRUSTED_METHOD.load(Ordering::Relaxed) as jmethodID;
            ((*fns).v1_6.CallStaticVoidMethod)(env, dex_cls, mid, cookie);
        }
        exit_trust_debug_state(prev_debug_state);
        drop(_debug_guard);
        let ok = ((*fns).v1_6.ExceptionCheck)(env) == JNI_FALSE;
        if !ok {
            loge!("Zygisk: DexFile.setTrusted exception");
            ((*fns).v1_6.ExceptionClear)(env);
        }
        ((*fns).v1_6.DeleteLocalRef)(env, cookie);
        ((*fns).v1_6.DeleteLocalRef)(env, dex_cls);
        ok
    }
}

/// Iterate BaseDexClassLoader.pathList.dexElements[].dexFile and trust each one.
pub fn trust_class_loader(env: *mut RawJNIEnv, class_loader: jobject) -> bool {
    if !is_initialized() || env.is_null() || class_loader.is_null() {
        return false;
    }
    if cached_api_level() < 28 {
        return true;
    }
    if !has_dex_file_trust_backend() {
        return false;
    }
    unsafe {
        let fns = *env;
        let base_cls = ((*fns).v1_6.FindClass)(env, c"dalvik/system/BaseDexClassLoader".as_ptr());
        let plist_cls = ((*fns).v1_6.FindClass)(env, c"dalvik/system/DexPathList".as_ptr());
        let elem_cls = ((*fns).v1_6.FindClass)(env, c"dalvik/system/DexPathList$Element".as_ptr());
        if base_cls.is_null() || plist_cls.is_null() || elem_cls.is_null() {
            ((*fns).v1_6.ExceptionClear)(env);
            for p in [base_cls, plist_cls, elem_cls]
                .iter()
                .filter(|&&p| !p.is_null())
            {
                ((*fns).v1_6.DeleteLocalRef)(env, *p);
            }
            return false;
        }
        let plist_fid = ((*fns).v1_6.GetFieldID)(
            env,
            base_cls,
            c"pathList".as_ptr(),
            c"Ldalvik/system/DexPathList;".as_ptr(),
        );
        let elems_fid = ((*fns).v1_6.GetFieldID)(
            env,
            plist_cls,
            c"dexElements".as_ptr(),
            c"[Ldalvik/system/DexPathList$Element;".as_ptr(),
        );
        let dexfile_fid = ((*fns).v1_6.GetFieldID)(
            env,
            elem_cls,
            c"dexFile".as_ptr(),
            c"Ldalvik/system/DexFile;".as_ptr(),
        );
        if plist_fid.is_null() || elems_fid.is_null() || dexfile_fid.is_null() {
            ((*fns).v1_6.ExceptionClear)(env);
            ((*fns).v1_6.DeleteLocalRef)(env, base_cls);
            ((*fns).v1_6.DeleteLocalRef)(env, plist_cls);
            ((*fns).v1_6.DeleteLocalRef)(env, elem_cls);
            loge!("Zygisk: could not resolve BaseDexClassLoader DexFile fields");
            return false;
        }
        let path_list = ((*fns).v1_6.GetObjectField)(env, class_loader, plist_fid);
        let elements = if !path_list.is_null() {
            ((*fns).v1_6.GetObjectField)(env, path_list, elems_fid) as jni::sys::jobjectArray
        } else {
            std::ptr::null_mut()
        };
        if ((*fns).v1_6.ExceptionCheck)(env) != JNI_FALSE || elements.is_null() {
            ((*fns).v1_6.ExceptionClear)(env);
            if !path_list.is_null() {
                ((*fns).v1_6.DeleteLocalRef)(env, path_list);
            }
            if !elements.is_null() {
                ((*fns).v1_6.DeleteLocalRef)(env, elements as jobject);
            }
            for p in [base_cls, plist_cls, elem_cls] {
                ((*fns).v1_6.DeleteLocalRef)(env, p);
            }
            return false;
        }
        let count = ((*fns).v1_6.GetArrayLength)(env, elements);
        let mut success = true;
        let mut trusted_count = 0i32;
        for i in 0..count {
            let elem = ((*fns).v1_6.GetObjectArrayElement)(env, elements, i);
            let dex_file = if !elem.is_null() {
                ((*fns).v1_6.GetObjectField)(env, elem, dexfile_fid)
            } else {
                std::ptr::null_mut()
            };
            if ((*fns).v1_6.ExceptionCheck)(env) != JNI_FALSE {
                ((*fns).v1_6.ExceptionClear)(env);
                success = false;
            } else if !dex_file.is_null() {
                if trust_dex_file(env, dex_file) {
                    trusted_count += 1;
                } else {
                    success = false;
                }
            }
            if !dex_file.is_null() {
                ((*fns).v1_6.DeleteLocalRef)(env, dex_file);
            }
            if !elem.is_null() {
                ((*fns).v1_6.DeleteLocalRef)(env, elem);
            }
        }
        ((*fns).v1_6.DeleteLocalRef)(env, elements as jobject);
        if !path_list.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(env, path_list);
        }
        for p in [base_cls, plist_cls, elem_cls] {
            ((*fns).v1_6.DeleteLocalRef)(env, p);
        }
        if !success || trusted_count == 0 {
            loge!(
                "Zygisk: failed to trust every DexFile in class loader (trusted={})",
                trusted_count
            );
            return false;
        }
        logi!(
            "Zygisk: trusted {} DexFile(s) for class loader {:p}",
            trusted_count,
            class_loader
        );
        true
    }
}

pub fn allocate_instance(env: *mut RawJNIEnv, cls: jclass) -> jobject {
    if cls.is_null() {
        return std::ptr::null_mut();
    }
    unsafe { ((*(*env)).v1_6.AllocObject)(env, cls) }
}

#[cfg(test)]
mod tests {
    use super::{
        DebugStateDecode, decode_arm64_debug_state_setter, nterp_fast_path_mask_for_api,
        validate_entry_point_candidate,
    };
    use libc::{PROT_EXEC, PROT_READ, PROT_WRITE};

    #[test]
    fn nterp_fast_path_mask_gates_by_api_level() {
        assert_eq!(nterp_fast_path_mask_for_api(27), 0);
        assert_eq!(nterp_fast_path_mask_for_api(29), 0);
        assert_eq!(nterp_fast_path_mask_for_api(30), 0);
        assert_eq!(nterp_fast_path_mask_for_api(31), 0x0030_0000);
        assert_eq!(nterp_fast_path_mask_for_api(36), 0x0030_0000);
    }

    #[test]
    fn decodes_arm64_leaf_debug_state_setters() {
        // bti c; str w1, [x0, #0x120]; ret
        assert_eq!(
            decode_arm64_debug_state_setter(&[0xD503_245F, 0xB901_2001, 0xD65F_03C0]),
            DebugStateDecode::Found(0x120, 4)
        );
        // paciasp; strb w1, [x0, #0x45]; autiasp; ret
        assert_eq!(
            decode_arm64_debug_state_setter(&[0xD503_233F, 0x3901_1401, 0xD503_23BF, 0xD65F_03C0]),
            DebugStateDecode::Found(0x45, 1)
        );
        // add x8, x0, #0x200; stlr w1, [x8]; ret
        assert_eq!(
            decode_arm64_debug_state_setter(&[0x9108_0008, 0x889F_FD01, 0xD65F_03C0]),
            DebugStateDecode::Found(0x200, 4)
        );
        // add x8, x0, #0x301; stlrb w1, [x8]; ret
        assert_eq!(
            decode_arm64_debug_state_setter(&[0x910C_0408, 0x089F_FD01, 0xD65F_03C0]),
            DebugStateDecode::Found(0x301, 1)
        );
        // bl #0 (non-leaf / complex)
        assert_eq!(
            decode_arm64_debug_state_setter(&[0x9400_0000, 0xD65F_03C0]),
            DebugStateDecode::Complex
        );
        // missing RET within window
        assert_eq!(
            decode_arm64_debug_state_setter(&[0xB901_2001]),
            DebugStateDecode::Complex
        );
    }

    #[test]
    fn validates_art_method_entry_point_candidates() {
        assert_eq!(
            validate_entry_point_candidate(0, Some(PROT_READ | PROT_EXEC), true),
            Err("null entry_point")
        );
        assert_eq!(
            validate_entry_point_candidate(0x7000_0002, Some(PROT_READ | PROT_EXEC), true),
            Err("misaligned aarch64 entry_point")
        );
        assert_eq!(
            validate_entry_point_candidate(0x7000_0004, Some(PROT_READ | PROT_WRITE), true),
            Err("entry_point mapped non-executable")
        );
        assert_eq!(
            validate_entry_point_candidate(0x7000_0004, Some(PROT_READ | PROT_EXEC), true),
            Ok(true)
        );
        assert_eq!(validate_entry_point_candidate(0x7000_0004, None, true), Ok(false));
        assert_eq!(
            validate_entry_point_candidate(0x7000_0001, Some(PROT_READ | PROT_EXEC), false),
            Ok(true)
        );
    }
}
