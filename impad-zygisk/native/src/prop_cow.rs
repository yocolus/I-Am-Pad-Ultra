// prop_cow.rs — Per-process Copy-On-Write Bionic property override
//
// Remaps the caller process's `/dev/__properties__/*` VMA with
// `MAP_PRIVATE | MAP_FIXED` and updates the target `prop_info` slot strictly
// inside the child process address space, leaving global properties untouched
// and avoiding any Java/ART/PLT hooks.

pub const PROP_VALUE_MAX: usize = 92;
pub const PROP_INFO_NAME_OFFSET: usize = 96;
pub const PROP_LONG_FLAG: u32 = 1 << 16;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PropMapEntry {
    pub start: usize,
    pub end: usize,
    pub offset: u64,
    pub is_shared: bool,
    pub path: String,
}

/// Parse a readable `/dev/__properties__/*` entry from `/proc/self/maps`.
pub fn parse_prop_maps_line(line: &[u8]) -> Option<PropMapEntry> {
    let s = std::str::from_utf8(line).ok()?;
    let mut parts = s.splitn(6, ' ');
    let range = parts.next()?;
    let perms = parts.next()?;
    let offset_s = parts.next()?;
    let _dev = parts.next()?;
    let _inode = parts.next()?;
    let path = parts.next().unwrap_or("").trim();
    if perms.len() != 4 || !perms.starts_with('r') {
        return None;
    }
    let is_shared = match perms.as_bytes()[3] {
        b's' => true,
        b'p' => false,
        _ => return None,
    };
    if !path.starts_with("/dev/__properties__/") || path.contains(" (deleted)") {
        return None;
    }
    let (start_s, end_s) = range.split_once('-')?;
    let start = usize::from_str_radix(start_s, 16).ok()?;
    let end = usize::from_str_radix(end_s, 16).ok()?;
    if start >= end {
        return None;
    }
    let offset = u64::from_str_radix(offset_s, 16).ok()?;
    Some(PropMapEntry {
        start,
        end,
        offset,
        is_shared,
        path: path.to_owned(),
    })
}

/// Find the `/dev/__properties__/*` VMA covering `addr`.
pub fn find_vma_for_addr(maps_bytes: &[u8], addr: usize) -> Option<PropMapEntry> {
    maps_bytes
        .split(|&b| b == b'\n')
        .filter_map(parse_prop_maps_line)
        .find(|e| e.start <= addr && addr < e.end)
}

/// Compute the updated Bionic `prop_info.serial` word for a short property write.
pub fn compute_next_serial(old_serial: u32, new_len: usize) -> Option<u32> {
    if new_len >= PROP_VALUE_MAX || (old_serial & 1) != 0 || (old_serial & PROP_LONG_FLAG) != 0 {
        return None;
    }
    let next_counter = (old_serial & 0x0000_FFFF).wrapping_add(2) & 0x0000_FFFE;
    Some(((new_len as u32) << 24) | next_counter)
}

/// Return the byte slice before the first NUL terminator.
pub fn c_str_prefix(buf: &[u8]) -> &[u8] {
    let end = buf.iter().position(|&b| b == 0).unwrap_or(buf.len());
    &buf[..end]
}

#[cfg(target_os = "android")]
mod android_impl {
    use super::*;
    use crate::{loge, logw};
    use std::ffi::{CStr, CString, c_void};
    use std::sync::atomic::{AtomicU32, Ordering};

    unsafe extern "C" {
        fn __system_property_find(name: *const libc::c_char) -> *const c_void;
    }

    #[derive(Debug, Clone, Copy, PartialEq, Eq)]
    pub enum CowOverrideResult {
        Updated,
        AlreadySatisfied,
        NotFound,
        Failed,
    }

    /// Copy-On-Write remap the property's backing `/dev/__properties__` VMA as
    /// `MAP_PRIVATE | MAP_FIXED` and write `new_value` strictly inside this process.
    pub unsafe fn override_property_cow<F>(
        name: &CStr,
        new_value: &str,
        already_ok: F,
    ) -> CowOverrideResult
    where
        F: Fn(&str) -> bool,
    {
        if new_value.len() >= PROP_VALUE_MAX || new_value.as_bytes().contains(&0) {
            loge!("PropCow: invalid replacement value length/content");
            return CowOverrideResult::Failed;
        }

        let pi = __system_property_find(name.as_ptr());
        if pi.is_null() {
            return CowOverrideResult::NotFound;
        }

        let Some(maps) = crate::so_hider::read_self_maps() else {
            loge!("PropCow: read /proc/self/maps failed");
            return CowOverrideResult::Failed;
        };
        let Some(vma) = find_vma_for_addr(&maps, pi as usize) else {
            loge!("PropCow: no /dev/__properties__ VMA for {:?}", name);
            return CowOverrideResult::Failed;
        };

        let name_with_nul = name.to_bytes_with_nul();
        let offset_in_vma = (pi as usize).saturating_sub(vma.start);
        let vma_len = vma.end.saturating_sub(vma.start);
        let within_bounds = offset_in_vma
            .checked_add(PROP_INFO_NAME_OFFSET)
            .and_then(|x| x.checked_add(name_with_nul.len()))
            .is_some_and(|end| end <= vma_len);
        if !within_bounds {
            loge!("PropCow: prop_info exceeds VMA bounds for {:?}", name);
            return CowOverrideResult::Failed;
        }

        let actual_name = std::slice::from_raw_parts(
            (pi as *const u8).add(PROP_INFO_NAME_OFFSET),
            name_with_nul.len(),
        );
        if actual_name != name_with_nul {
            loge!("PropCow: prop_info name mismatch for {:?}", name);
            return CowOverrideResult::Failed;
        }

        let serial_ptr = pi as *const AtomicU32;
        let s1 = (*serial_ptr).load(Ordering::Acquire);
        if (s1 & 1) != 0 || (s1 & PROP_LONG_FLAG) != 0 {
            loge!("PropCow: unsupported serial state {s1:#x} for {:?}", name);
            return CowOverrideResult::Failed;
        }

        let mut cur_buf = [0u8; PROP_VALUE_MAX];
        std::ptr::copy_nonoverlapping((pi as *const u8).add(4), cur_buf.as_mut_ptr(), PROP_VALUE_MAX);
        std::sync::atomic::fence(Ordering::Acquire);
        let s2 = (*serial_ptr).load(Ordering::Acquire);
        if s1 == s2
            && let Ok(cur_str) = std::str::from_utf8(c_str_prefix(&cur_buf))
            && already_ok(cur_str)
        {
            return CowOverrideResult::AlreadySatisfied;
        }

        if vma.is_shared {
            let Ok(path_c) = CString::new(vma.path.as_str()) else {
                loge!("PropCow: invalid VMA path {}", vma.path);
                return CowOverrideResult::Failed;
            };
            let fd = libc::open(path_c.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC);
            if fd < 0 {
                loge!(
                    "PropCow: failed to open {}: {}",
                    vma.path,
                    std::io::Error::last_os_error()
                );
                return CowOverrideResult::Failed;
            }

            let Ok(map_off) = libc::off_t::try_from(vma.offset) else {
                libc::close(fd);
                loge!("PropCow: VMA offset overflow for {}", vma.path);
                return CowOverrideResult::Failed;
            };
            let mapped = libc::mmap(
                vma.start as *mut c_void,
                vma_len,
                libc::PROT_READ | libc::PROT_WRITE,
                libc::MAP_PRIVATE | libc::MAP_FIXED,
                fd,
                map_off,
            );
            let mmap_err = std::io::Error::last_os_error();
            libc::close(fd);
            if mapped == libc::MAP_FAILED || mapped as usize != vma.start {
                loge!("PropCow: MAP_PRIVATE mmap failed for {}: {mmap_err}", vma.path);
                return CowOverrideResult::Failed;
            }
        } else if libc::mprotect(
            vma.start as *mut c_void,
            vma_len,
            libc::PROT_READ | libc::PROT_WRITE,
        ) != 0
        {
            loge!(
                "PropCow: mprotect(PROT_READ|PROT_WRITE) failed for {}: {}",
                vma.path,
                std::io::Error::last_os_error()
            );
            return CowOverrideResult::Failed;
        }

        // Re-read serial from the now-private writable page before computing new_serial.
        let old_serial = (*serial_ptr).load(Ordering::Acquire);
        if (old_serial & 1) != 0 || (old_serial & PROP_LONG_FLAG) != 0 {
            let _ = libc::mprotect(vma.start as *mut c_void, vma_len, libc::PROT_READ);
            loge!(
                "PropCow: post-remap unsupported serial state {old_serial:#x} for {:?}",
                name
            );
            return CowOverrideResult::Failed;
        }
        let Some(new_serial) = compute_next_serial(old_serial, new_value.len()) else {
            let _ = libc::mprotect(vma.start as *mut c_void, vma_len, libc::PROT_READ);
            loge!(
                "PropCow: failed to compute next serial from {old_serial:#x} for {:?}",
                name
            );
            return CowOverrideResult::Failed;
        };

        (*serial_ptr).store(old_serial | 1, Ordering::Release);
        std::sync::atomic::fence(Ordering::SeqCst);

        let val_slice = std::slice::from_raw_parts_mut((pi as *mut u8).add(4), PROP_VALUE_MAX);
        val_slice[..new_value.len()].copy_from_slice(new_value.as_bytes());
        val_slice[new_value.len()..].fill(0);
        (*serial_ptr).store(new_serial, Ordering::Release);
        libc::syscall(
            libc::SYS_futex,
            serial_ptr,
            libc::FUTEX_WAKE,
            libc::c_int::MAX,
            std::ptr::null::<libc::timespec>(),
            std::ptr::null::<u32>(),
            0,
        );

        if libc::mprotect(vma.start as *mut c_void, vma_len, libc::PROT_READ) != 0 {
            logw!(
                "PropCow: mprotect(PROT_READ) failed for {}: {}",
                vma.path,
                std::io::Error::last_os_error()
            );
        }

        CowOverrideResult::Updated
    }
}

#[cfg(target_os = "android")]
pub use android_impl::{CowOverrideResult, override_property_cow};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_prop_maps_line_parses_shared_and_private_property_vmas() {
        let shared_line =
            b"7b42100000-7b42120000 r--s 00004000 00:10 412   /dev/__properties__/u:object_r:build_prop:s0";
        let shared_entry = parse_prop_maps_line(shared_line).expect("should parse shared property VMA");
        assert_eq!(shared_entry.start, 0x7b42100000);
        assert_eq!(shared_entry.end, 0x7b42120000);
        assert_eq!(shared_entry.offset, 0x4000);
        assert!(shared_entry.is_shared);
        assert_eq!(
            shared_entry.path,
            "/dev/__properties__/u:object_r:build_prop:s0"
        );

        let private_line =
            b"7b42100000-7b42120000 r--p 00004000 00:10 412   /dev/__properties__/u:object_r:build_prop:s0";
        let private_entry =
            parse_prop_maps_line(private_line).expect("should parse private property VMA");
        assert!(!private_entry.is_shared);
    }

    #[test]
    fn parse_prop_maps_line_rejects_invalid_perms_non_property_and_deleted_entries() {
        let normal_so = b"7f4a000000-7f4a001000 r--p 00000000 fd:00 123 /system/lib64/libc.so";
        let deleted_prop =
            b"7b42100000-7b42120000 r--s 00000000 00:10 412 /dev/__properties__/u:object_r:build_prop:s0 (deleted)";
        let anon_prop = b"7b42100000-7b42120000 r--s 00000000 00:10 412";
        let unreadable_prop =
            b"7b42100000-7b42120000 ---s 00000000 00:10 412 /dev/__properties__/u:object_r:build_prop:s0";
        let weird_sharing =
            b"7b42100000-7b42120000 r--x 00000000 00:10 412 /dev/__properties__/u:object_r:build_prop:s0";
        assert!(parse_prop_maps_line(normal_so).is_none());
        assert!(parse_prop_maps_line(deleted_prop).is_none());
        assert!(parse_prop_maps_line(anon_prop).is_none());
        assert!(parse_prop_maps_line(unreadable_prop).is_none());
        assert!(parse_prop_maps_line(weird_sharing).is_none());
    }

    #[test]
    fn find_vma_for_addr_matches_containing_property_vma() {
        let maps = b"7b420e0000-7b42100000 r--s 00000000 00:10 100 /dev/__properties__/u:object_r:default_prop:s0\n\
                     7b42100000-7b42120000 r--s 00001000 00:10 101 /dev/__properties__/u:object_r:build_prop:s0\n";
        let hit = find_vma_for_addr(maps, 0x7b4210_0400).expect("addr inside build_prop");
        assert_eq!(hit.offset, 0x1000);
        assert!(hit.is_shared);
        assert_eq!(hit.path, "/dev/__properties__/u:object_r:build_prop:s0");
        assert!(find_vma_for_addr(maps, 0x7b4212_0000).is_none());
    }

    #[test]
    fn compute_next_serial_sets_length_and_increments_even_counter() {
        let next = compute_next_serial(0x0500_0004, 6).expect("valid serial");
        assert_eq!(next, 0x0600_0006);

        let wrapped = compute_next_serial(0x0500_FFFE, 6).expect("wrap cleanly");
        assert_eq!(wrapped, 0x0600_0000);
    }

    #[test]
    fn compute_next_serial_rejects_dirty_long_and_oversize_values() {
        assert!(compute_next_serial(0x0500_0001, 6).is_none());
        assert!(compute_next_serial(0x0501_0004, 6).is_none());
        assert!(compute_next_serial(0x0500_0004, PROP_VALUE_MAX).is_none());
    }
}
