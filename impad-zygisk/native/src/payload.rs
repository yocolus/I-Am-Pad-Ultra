// payload — Direct module-dir DEX buffer loading, FD-based libdexkit dlopen,
// and InMemoryDexClassLoader construction (zero files written to host code_cache).

use crate::{loge, logi, logw};
use jni::sys::{JNIEnv as RawJNIEnv, jobject};
use std::{
    ffi::{CStr, CString, c_void},
    os::unix::io::RawFd,
};

/// 8-byte aligned immutable DEX buffer owned by `ImpPadModule` for the lifetime
/// of the injected `InMemoryDexClassLoader`'s direct `ByteBuffer` views.
pub struct AlignedDexBuffer {
    words: Box<[u64]>,
    byte_len: usize,
}

impl AlignedDexBuffer {
    #[cfg(test)]
    pub fn from_bytes(bytes: &[u8]) -> Option<Self> {
        if bytes.is_empty() {
            return None;
        }
        let mut words = vec![0u64; bytes.len().div_ceil(8)].into_boxed_slice();
        // SAFETY: `words` covers at least `bytes.len()` writable bytes.
        unsafe {
            std::ptr::copy_nonoverlapping(bytes.as_ptr(), words.as_mut_ptr().cast::<u8>(), bytes.len());
        }
        Some(Self {
            words,
            byte_len: bytes.len(),
        })
    }

    pub fn as_ptr(&self) -> *const u8 {
        self.words.as_ptr().cast::<u8>()
    }

    pub fn len(&self) -> usize {
        self.byte_len
    }
}

/// Read an entire regular file relative to `module_dir_fd` into an 8-byte aligned buffer.
pub fn read_module_file_aligned(
    module_dir_fd: RawFd,
    src_rel: &str,
    max_bytes: usize,
) -> Option<AlignedDexBuffer> {
    let src_cstr = CString::new(src_rel).ok()?;
    let fd = unsafe {
        libc::openat(
            module_dir_fd,
            src_cstr.as_ptr(),
            libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
        )
    };
    if fd < 0 {
        loge!(
            "Zygisk: openat {src_rel}: {}",
            std::io::Error::last_os_error()
        );
        return None;
    }

    let mut st: libc::stat = unsafe { std::mem::zeroed() };
    if unsafe { libc::fstat(fd, &mut st) } != 0
        || (st.st_mode & libc::S_IFMT as u32) != libc::S_IFREG as u32
        || st.st_size <= 0
        || (st.st_size as u64) > (max_bytes as u64)
    {
        loge!("Zygisk: invalid module payload {src_rel}");
        unsafe { libc::close(fd) };
        return None;
    }

    let size = st.st_size as usize;
    let mut words = vec![0u64; size.div_ceil(8)].into_boxed_slice();
    let dst = unsafe { std::slice::from_raw_parts_mut(words.as_mut_ptr().cast::<u8>(), size) };
    let mut got = 0usize;
    while got < size {
        let n = unsafe { libc::read(fd, dst[got..].as_mut_ptr().cast(), size - got) };
        if n == 0 {
            break;
        }
        if n < 0 {
            if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            loge!(
                "Zygisk: read {src_rel}: {}",
                std::io::Error::last_os_error()
            );
            unsafe { libc::close(fd) };
            return None;
        }
        got += n as usize;
    }
    unsafe { libc::close(fd) };

    if got != size {
        loge!("Zygisk: truncated read for {src_rel} ({got}/{size})");
        return None;
    }

    Some(AlignedDexBuffer {
        words,
        byte_len: size,
    })
}

/// Remove obsolete `.oat_rt_*` cache artifacts left by 1.4.x releases.
pub fn cleanup_legacy_code_cache(data_dir: &str) {
    if data_dir.is_empty() {
        return;
    }
    for name in [
        ".oat_rt_base.apk",
        ".oat_rt_jni.so",
        ".oat_rt_prop.so",
        ".oat_rt_classes.dex",
        ".oat_rt_classes2.dex",
    ] {
        let path = format!("{data_dir}/code_cache/{name}");
        if let Ok(cpath) = CString::new(path) {
            unsafe {
                libc::unlink(cpath.as_ptr());
            }
        }
    }
}

/// Remove stale `.oat_profile_log` and its lock file when persistent diagnostic logging is disabled.
pub fn cleanup_diag_log(data_dir: &str) {
    if data_dir.is_empty() {
        return;
    }
    for name in [".oat_profile_log", ".oat_profile_log.lock"] {
        let path = format!("{data_dir}/code_cache/{name}");
        if let Ok(cpath) = CString::new(path) {
            unsafe {
                libc::unlink(cpath.as_ptr());
            }
        }
    }
}

/// Load a native library directly from `module_dir_fd` using `memfd`
/// (with `android_dlopen_ext(LIBRARY_FD)` fallback) without writing executable files into host `code_cache`.
#[cfg(target_os = "android")]
pub unsafe fn dlopen_module_library(
    module_dir_fd: RawFd,
    src_rel: &str,
    max_bytes: usize,
) -> *mut c_void {
    const ANDROID_DLEXT_USE_LIBRARY_FD: u64 = 0x10;

    #[repr(C)]
    struct AndroidDlextinfo {
        flags: u64,
        reserved_addr: *mut c_void,
        reserved_size: usize,
        relro_fd: libc::c_int,
        library_fd: libc::c_int,
        library_fd_offset: i64,
        library_namespace: *mut c_void,
    }

    unsafe fn last_dlerror() -> String {
        let err = libc::dlerror();
        if err.is_null() {
            "unknown".to_owned()
        } else {
            CStr::from_ptr(err).to_string_lossy().into_owned()
        }
    }

    unsafe fn try_dlopen_fd(fd: RawFd) -> *mut c_void {
        let info = AndroidDlextinfo {
            flags: ANDROID_DLEXT_USE_LIBRARY_FD,
            reserved_addr: std::ptr::null_mut(),
            reserved_size: 0,
            relro_fd: -1,
            library_fd: fd,
            library_fd_offset: 0,
            library_namespace: std::ptr::null_mut(),
        };
        let dl_flags = libc::RTLD_NOW | libc::RTLD_LOCAL;

        let ext_sym = libc::dlsym(libc::RTLD_DEFAULT, c"android_dlopen_ext".as_ptr());
        if !ext_sym.is_null() {
            type AndroidDlopenExtFn = unsafe extern "C" fn(
                *const libc::c_char,
                libc::c_int,
                *const AndroidDlextinfo,
            ) -> *mut c_void;
            let f: AndroidDlopenExtFn = std::mem::transmute(ext_sym);
            let h = f(c"libdexkit.so".as_ptr(), dl_flags, &info);
            if !h.is_null() {
                return h;
            }
            logw!("Zygisk: android_dlopen_ext(fd={fd}) failed: {}", last_dlerror());
        }

        let loader_sym = libc::dlsym(libc::RTLD_DEFAULT, c"__loader_android_dlopen_ext".as_ptr());
        if !loader_sym.is_null() {
            type LoaderAndroidDlopenExtFn = unsafe extern "C" fn(
                *const libc::c_char,
                libc::c_int,
                *const AndroidDlextinfo,
                *const c_void,
            ) -> *mut c_void;
            let f: LoaderAndroidDlopenExtFn = std::mem::transmute(loader_sym);
            let caller = libc::dlsym(libc::RTLD_DEFAULT, c"dlopen".as_ptr());
            let caller_addr = if caller.is_null() {
                libc::dlopen as *const c_void
            } else {
                caller as *const c_void
            };
            let h = f(c"libdexkit.so".as_ptr(), dl_flags, &info, caller_addr);
            if !h.is_null() {
                return h;
            }
            logw!(
                "Zygisk: __loader_android_dlopen_ext(fd={fd}) failed: {}",
                last_dlerror()
            );
        }

        std::ptr::null_mut()
    }

    let Ok(src_cstr) = CString::new(src_rel) else {
        return std::ptr::null_mut();
    };
    let fd = libc::openat(
        module_dir_fd,
        src_cstr.as_ptr(),
        libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
    );
    if fd < 0 {
        loge!(
            "Zygisk: openat {src_rel}: {}",
            std::io::Error::last_os_error()
        );
        return std::ptr::null_mut();
    }

    let mut st: libc::stat = std::mem::zeroed();
    if libc::fstat(fd, &mut st) != 0
        || (st.st_mode & libc::S_IFMT as u32) != libc::S_IFREG as u32
        || st.st_size <= 0
        || (st.st_size as u64) > (max_bytes as u64)
    {
        loge!("Zygisk: invalid native payload {src_rel}");
        libc::close(fd);
        return std::ptr::null_mut();
    }

    let mfd = libc::syscall(
        libc::SYS_memfd_create,
        c"jit-cache".as_ptr(),
        libc::MFD_CLOEXEC as libc::c_ulong,
    ) as libc::c_int;
    if mfd >= 0 {
        let size = st.st_size as usize;
        let trunc_ok = libc::ftruncate(mfd, st.st_size as libc::off_t) == 0;
        let mut buf = [0u8; 65536];
        let mut remaining = size;
        let mut copy_ok = trunc_ok;
        while copy_ok && remaining > 0 {
            let to_read = remaining.min(buf.len());
            let n = libc::read(fd, buf.as_mut_ptr().cast(), to_read);
            if n == 0 {
                copy_ok = false;
                break;
            }
            if n < 0 {
                if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                copy_ok = false;
                break;
            }
            let mut written = 0usize;
            while written < n as usize {
                let w = libc::write(mfd, buf[written..].as_ptr().cast(), n as usize - written);
                if w < 0 {
                    if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                        continue;
                    }
                    copy_ok = false;
                    break;
                }
                if w == 0 {
                    copy_ok = false;
                    break;
                }
                written += w as usize;
            }
            remaining -= n as usize;
        }
        if copy_ok && libc::lseek(mfd, 0, libc::SEEK_SET) == 0 {
            let memfd_handle = try_dlopen_fd(mfd);
            libc::close(mfd);
            if !memfd_handle.is_null() {
                libc::close(fd);
                logi!("Zygisk: loaded {src_rel} via memfd");
                return memfd_handle;
            }
        } else {
            libc::close(mfd);
        }
    } else {
        logw!(
            "Zygisk: memfd_create for {src_rel} failed: {}",
            std::io::Error::last_os_error()
        );
    }

    // Fallback: dlopen directly from module directory fd and hide mapped path.
    libc::lseek(fd, 0, libc::SEEK_SET);
    let handle = try_dlopen_fd(fd);
    libc::close(fd);
    if !handle.is_null() {
        crate::so_hider::hide_path("libdexkit");
        logi!("Zygisk: loaded {src_rel} directly via library fd");
    } else {
        loge!("Zygisk: failed to load {src_rel} via both memfd and library fd");
    }
    handle
}

#[cfg(not(target_os = "android"))]
pub unsafe fn dlopen_module_library(
    _module_dir_fd: RawFd,
    _src_rel: &str,
    _max_bytes: usize,
) -> *mut c_void {
    std::ptr::null_mut()
}

// ── InMemoryDexClassLoader ────────────────────────────────────────────────────

unsafe fn clear_pending_exception(env: *mut RawJNIEnv) -> bool {
    let fns = *env;
    if ((*fns).v1_6.ExceptionCheck)(env) != jni::sys::JNI_FALSE {
        ((*fns).v1_6.ExceptionDescribe)(env);
        ((*fns).v1_6.ExceptionClear)(env);
        true
    } else {
        false
    }
}

/// Build an InMemoryDexClassLoader over `AlignedDexBuffer` slices owned by `ImpPadModule`.
pub unsafe fn build_dex_classloader(
    env: *mut RawJNIEnv,
    dex_buffers: &[AlignedDexBuffer],
    parent_loader: jobject,
) -> jobject {
    if dex_buffers.is_empty() {
        loge!("Zygisk: empty DEX buffer list");
        return std::ptr::null_mut();
    }
    let fns = *env;
    let bb_class = ((*fns).v1_6.FindClass)(env, c"java/nio/ByteBuffer".as_ptr());
    if clear_pending_exception(env) || bb_class.is_null() {
        if !bb_class.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(env, bb_class);
        }
        loge!("Zygisk: FindClass ByteBuffer failed");
        return std::ptr::null_mut();
    }
    let arr = ((*fns).v1_6.NewObjectArray)(
        env,
        dex_buffers.len() as i32,
        bb_class,
        std::ptr::null_mut(),
    );
    if clear_pending_exception(env) || arr.is_null() {
        if !arr.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(env, arr);
        }
        ((*fns).v1_6.DeleteLocalRef)(env, bb_class);
        return std::ptr::null_mut();
    }
    for (i, buf) in dex_buffers.iter().enumerate() {
        let bb = ((*fns).v1_6.NewDirectByteBuffer)(env, buf.as_ptr() as *mut _, buf.len() as i64);
        if clear_pending_exception(env) || bb.is_null() {
            loge!("Zygisk: NewDirectByteBuffer failed for DEX index {i}");
            if !bb.is_null() {
                ((*fns).v1_6.DeleteLocalRef)(env, bb);
            }
            ((*fns).v1_6.DeleteLocalRef)(env, arr);
            ((*fns).v1_6.DeleteLocalRef)(env, bb_class);
            return std::ptr::null_mut();
        }
        ((*fns).v1_6.SetObjectArrayElement)(env, arr, i as i32, bb);
        ((*fns).v1_6.DeleteLocalRef)(env, bb);
        if clear_pending_exception(env) {
            loge!("Zygisk: SetObjectArrayElement failed for DEX index {i}");
            ((*fns).v1_6.DeleteLocalRef)(env, arr);
            ((*fns).v1_6.DeleteLocalRef)(env, bb_class);
            return std::ptr::null_mut();
        }
    }
    let cl_class = ((*fns).v1_6.FindClass)(env, c"dalvik/system/InMemoryDexClassLoader".as_ptr());
    if clear_pending_exception(env) || cl_class.is_null() {
        loge!("Zygisk: FindClass InMemoryDexClassLoader failed");
        if !cl_class.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(env, cl_class);
        }
        ((*fns).v1_6.DeleteLocalRef)(env, arr);
        ((*fns).v1_6.DeleteLocalRef)(env, bb_class);
        return std::ptr::null_mut();
    }
    let ctor = ((*fns).v1_6.GetMethodID)(
        env,
        cl_class,
        c"<init>".as_ptr(),
        c"([Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V".as_ptr(),
    );
    if clear_pending_exception(env) || ctor.is_null() {
        loge!("Zygisk: GetMethodID InMemoryDexClassLoader.<init> failed");
        ((*fns).v1_6.DeleteLocalRef)(env, cl_class);
        ((*fns).v1_6.DeleteLocalRef)(env, arr);
        ((*fns).v1_6.DeleteLocalRef)(env, bb_class);
        return std::ptr::null_mut();
    }
    let loader = ((*fns).v1_6.NewObject)(env, cl_class, ctor, arr, parent_loader);
    let loader_threw = clear_pending_exception(env);
    ((*fns).v1_6.DeleteLocalRef)(env, cl_class);
    ((*fns).v1_6.DeleteLocalRef)(env, arr);
    ((*fns).v1_6.DeleteLocalRef)(env, bb_class);
    if loader_threw || loader.is_null() {
        if !loader.is_null() {
            ((*fns).v1_6.DeleteLocalRef)(env, loader);
        }
        loge!("Zygisk: InMemoryDexClassLoader construction failed");
        return std::ptr::null_mut();
    }
    let global = ((*fns).v1_6.NewGlobalRef)(env, loader);
    let ref_threw = clear_pending_exception(env);
    ((*fns).v1_6.DeleteLocalRef)(env, loader);
    if ref_threw || global.is_null() {
        if !global.is_null() {
            ((*fns).v1_6.DeleteGlobalRef)(env, global);
        }
        loge!("Zygisk: NewGlobalRef InMemoryDexClassLoader failed");
        return std::ptr::null_mut();
    }
    global
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn aligned_dex_buffer_preserves_alignment_and_bytes() {
        let sample = vec![0x64u8, 0x65, 0x78, 0x0a, 0x30, 0x33, 0x35, 0x00, 0xaa, 0xbb, 0xcc];
        let buf = AlignedDexBuffer::from_bytes(&sample).expect("non-empty buffer");
        assert_eq!(buf.len(), sample.len());
        assert_eq!(buf.as_ptr() as usize % std::mem::align_of::<u64>(), 0);
        let roundtrip = unsafe { std::slice::from_raw_parts(buf.as_ptr(), buf.len()) };
        assert_eq!(roundtrip, sample.as_slice());
        assert!(AlignedDexBuffer::from_bytes(&[]).is_none());
    }
}
