// art/elf.rs — ELF32/64 symbol scanner and .gnu_debugdata decompressor
//
// Locates `libart.so` in the process address space via `dl_iterate_phdr`, then
// scans its section headers for symbols.  When the on-disk `.dynsym`/`.symtab`
// do not contain the target name, the `.gnu_debugdata` section (an XZ-compressed
// mini ELF) is decompressed in-process using pure-Rust `lzma-rust2` (avoiding
// app linker namespace restrictions on `liblzma.so`).

use crate::loge;
use libc::c_int;
use std::ffi::{CStr, c_void};
use std::io::{Cursor, Read};

// ── ELF types (32/64 bit via cfg) ────────────────────────────────────────────

#[cfg(target_pointer_width = "64")]
mod elf_types {
    pub type Half = u16;
    pub type Word = u32;
    pub type Xword = u64;
    pub type Addr = u64;
    pub type Off = u64;
    pub const ELFCLASS_EXPECTED: u8 = 2; // ELFCLASS64
    pub const SHT_SYMTAB: Word = 2;
    pub const SHT_DYNSYM: Word = 11;
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Ehdr {
        pub e_ident: [u8; 16],
        pub e_type: Half,
        pub e_machine: Half,
        pub e_version: Word,
        pub e_entry: Addr,
        pub e_phoff: Off,
        pub e_shoff: Off,
        pub e_flags: Word,
        pub e_ehsize: Half,
        pub e_phentsize: Half,
        pub e_phnum: Half,
        pub e_shentsize: Half,
        pub e_shnum: Half,
        pub e_shstrndx: Half,
    }
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Shdr {
        pub sh_name: Word,
        pub sh_type: Word,
        pub sh_flags: Xword,
        pub sh_addr: Addr,
        pub sh_offset: Off,
        pub sh_size: Xword,
        pub sh_link: Word,
        pub sh_info: Word,
        pub sh_addralign: Xword,
        pub sh_entsize: Xword,
    }
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Sym {
        pub st_name: Word,
        pub st_info: u8,
        pub st_other: u8,
        pub st_shndx: Half,
        pub st_value: Addr,
        pub st_size: Xword,
    }
}

#[cfg(target_pointer_width = "32")]
mod elf_types {
    pub type Half = u16;
    pub type Word = u32;
    pub type Xword = u32;
    pub type Addr = u32;
    pub type Off = u32;
    pub const ELFCLASS_EXPECTED: u8 = 1; // ELFCLASS32
    pub const SHT_SYMTAB: Word = 2;
    pub const SHT_DYNSYM: Word = 11;
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Ehdr {
        pub e_ident: [u8; 16],
        pub e_type: Half,
        pub e_machine: Half,
        pub e_version: Word,
        pub e_entry: Addr,
        pub e_phoff: Off,
        pub e_shoff: Off,
        pub e_flags: Word,
        pub e_ehsize: Half,
        pub e_phentsize: Half,
        pub e_phnum: Half,
        pub e_shentsize: Half,
        pub e_shnum: Half,
        pub e_shstrndx: Half,
    }
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Shdr {
        pub sh_name: Word,
        pub sh_type: Word,
        pub sh_flags: Xword,
        pub sh_addr: Addr,
        pub sh_offset: Off,
        pub sh_size: Xword,
        pub sh_link: Word,
        pub sh_info: Word,
        pub sh_addralign: Xword,
        pub sh_entsize: Xword,
    }
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Sym {
        pub st_name: Word,
        pub st_info: u8,
        pub st_other: u8,
        pub st_shndx: Half,
        pub st_value: Addr,
        pub st_size: Xword,
    }
}

use elf_types::{ELFCLASS_EXPECTED, Ehdr, SHT_DYNSYM, SHT_SYMTAB, Shdr, Sym};

// ── ElfFile ───────────────────────────────────────────────────────────────────

pub struct ElfFile {
    base: *const u8,
    size: usize,
    owned: bool, // true = munmap on drop; false = borrowed (e.g. from Vec)
}

unsafe impl Send for ElfFile {}
unsafe impl Sync for ElfFile {}

impl Drop for ElfFile {
    fn drop(&mut self) {
        if self.owned && !self.base.is_null() {
            unsafe { libc::munmap(self.base as *mut c_void, self.size) };
        }
    }
}

impl ElfFile {
    pub fn open(path: &str) -> Option<Self> {
        let cpath = std::ffi::CString::new(path).ok()?;
        let fd = unsafe { libc::open(cpath.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC) };
        if fd < 0 {
            return None;
        }
        let mut st: libc::stat = unsafe { std::mem::zeroed() };
        if unsafe { libc::fstat(fd, &mut st) } != 0 || st.st_size < 0 {
            unsafe { libc::close(fd) };
            return None;
        }
        let size = st.st_size as usize;
        if size < std::mem::size_of::<Ehdr>() {
            unsafe { libc::close(fd) };
            return None;
        }
        let base = unsafe {
            libc::mmap(
                std::ptr::null_mut(),
                size,
                libc::PROT_READ,
                libc::MAP_PRIVATE,
                fd,
                0,
            )
        };
        unsafe { libc::close(fd) };
        if base == libc::MAP_FAILED {
            return None;
        }
        let elf = ElfFile {
            base: base as *const u8,
            size,
            owned: true,
        };
        if !elf.validate_elf_header() {
            return None;
        }
        Some(elf)
    }

    /// Create an ElfFile view over a borrowed byte slice (no munmap on drop).
    pub fn from_slice(data: &[u8]) -> Option<Self> {
        if data.len() < std::mem::size_of::<Ehdr>() {
            return None;
        }
        let elf = ElfFile {
            base: data.as_ptr(),
            size: data.len(),
            owned: false,
        };
        elf.validate_elf_header().then_some(elf)
    }

    fn as_bytes(&self) -> &[u8] {
        // SAFETY: `base` covers `size` readable bytes for the lifetime of `self`.
        unsafe { std::slice::from_raw_parts(self.base, self.size) }
    }

    fn ehdr(&self) -> Ehdr {
        unsafe { (self.base as *const Ehdr).read_unaligned() }
    }

    fn validate_elf_header(&self) -> bool {
        if self.size < std::mem::size_of::<Ehdr>() {
            return false;
        }
        let e = self.ehdr();
        &e.e_ident[0..4] == b"\x7fELF" && e.e_ident[4] == ELFCLASS_EXPECTED
    }

    fn shdr(&self, idx: u16) -> Option<Shdr> {
        let e = self.ehdr();
        let entry_size = e.e_shentsize as usize;
        if entry_size < std::mem::size_of::<Shdr>() {
            return None;
        }
        let off = (e.e_shoff as usize).checked_add((idx as usize).checked_mul(entry_size)?)?;
        let end = off.checked_add(std::mem::size_of::<Shdr>())?;
        if end > self.size {
            return None;
        }
        Some(unsafe { (self.base.add(off) as *const Shdr).read_unaligned() })
    }

    fn section_bytes(&self, sh: &Shdr) -> Option<&[u8]> {
        let off = usize::try_from(sh.sh_offset).ok()?;
        let sz = usize::try_from(sh.sh_size).ok()?;
        let end = off.checked_add(sz)?;
        self.as_bytes().get(off..end)
    }

    fn read_cstr_from_section<'a>(&'a self, strtab: &Shdr, offset: usize) -> Option<&'a str> {
        let bytes = self.section_bytes(strtab)?.get(offset..)?;
        let nul = bytes.iter().position(|&b| b == 0)?;
        std::str::from_utf8(&bytes[..nul]).ok()
    }

    pub fn find_section(&self, name: &str) -> Option<(*const u8, usize)> {
        let e = self.ehdr();
        let strtab = self.shdr(e.e_shstrndx)?;
        for i in 0..e.e_shnum {
            let sh = self.shdr(i)?;
            let sh_name = self
                .read_cstr_from_section(&strtab, sh.sh_name as usize)
                .unwrap_or("");
            if sh_name == name {
                let sec = self.section_bytes(&sh)?;
                return Some((sec.as_ptr(), sec.len()));
            }
        }
        None
    }

    fn scan_symtab(&self, sym_sh: &Shdr, str_sh: &Shdr, target: &str, prefix: bool) -> Option<usize> {
        let sym_bytes = self.section_bytes(sym_sh)?;
        let sym_size = std::mem::size_of::<Sym>();
        let count = sym_bytes.len() / sym_size;
        let mut fallback: Option<usize> = None;
        for i in 0..count {
            let sym_ptr = unsafe { sym_bytes.as_ptr().add(i * sym_size) as *const Sym };
            let sym = unsafe { sym_ptr.read_unaligned() };
            if sym.st_value == 0 {
                continue;
            }
            let name = self
                .read_cstr_from_section(str_sh, sym.st_name as usize)
                .unwrap_or("");
            if name == target {
                return Some(sym.st_value as usize);
            }
            if fallback.is_none() && symbol_name_matches(name, target, prefix) {
                fallback = Some(sym.st_value as usize);
            }
        }
        fallback
    }

    /// Scan `.dynsym` then `.symtab` for exact `sym_name`. Returns value (offset from base) if found.
    pub fn find_symbol(&self, sym_name: &str) -> Option<usize> {
        self.find_symbol_with_prefix(sym_name, false)
    }

    /// Scan `.dynsym` then `.symtab` for `sym_name` (exact or prefix match).
    pub fn find_symbol_with_prefix(&self, sym_name: &str, prefix: bool) -> Option<usize> {
        let e = self.ehdr();
        let mut dynsym_sh: Option<Shdr> = None;
        let mut symtab_sh: Option<Shdr> = None;
        let mut dynsym_str: Option<Shdr> = None;
        let mut symtab_str: Option<Shdr> = None;
        for i in 0..e.e_shnum {
            let sh = self.shdr(i)?;
            match sh.sh_type {
                t if t == SHT_DYNSYM => {
                    dynsym_sh = Some(sh);
                    dynsym_str = self.shdr(sh.sh_link as u16);
                }
                t if t == SHT_SYMTAB => {
                    symtab_sh = Some(sh);
                    symtab_str = self.shdr(sh.sh_link as u16);
                }
                _ => {}
            }
        }
        if let (Some(ds), Some(dss)) = (dynsym_sh, dynsym_str)
            && let Some(off) = self.scan_symtab(&ds, &dss, sym_name, prefix)
        {
            return Some(off);
        }
        if let (Some(ss), Some(sss)) = (symtab_sh, symtab_str)
            && let Some(off) = self.scan_symtab(&ss, &sss, sym_name, prefix)
        {
            return Some(off);
        }
        None
    }
}

// ── dl_iterate_phdr ART library finder ───────────────────────────────────────

pub struct ArtLibrary {
    pub base: usize,
    pub path: String,
}

extern "C" fn phdr_callback(
    info: *mut libc::dl_phdr_info,
    _size: libc::size_t,
    data: *mut c_void,
) -> c_int {
    let result = unsafe { &mut *(data as *mut Option<ArtLibrary>) };
    let name = unsafe {
        if (*info).dlpi_name.is_null() {
            return 0;
        }
        CStr::from_ptr((*info).dlpi_name).to_str().unwrap_or("")
    };
    let base = name.rfind('/').map(|i| &name[i + 1..]).unwrap_or(name);
    if base == "libart.so" || base == "libartd.so" {
        *result = Some(ArtLibrary {
            base: unsafe { (*info).dlpi_addr as usize },
            path: name.to_owned(),
        });
        return 1; // stop
    }
    0
}

pub fn find_art_library() -> Option<ArtLibrary> {
    let mut result: Option<ArtLibrary> = None;
    unsafe { libc::dl_iterate_phdr(Some(phdr_callback), &mut result as *mut _ as *mut c_void) };
    result
}

// ── XZ decompression (pure Rust) ─────────────────────────────────────────────

const MAX_DECOMPRESSED_DEBUGDATA_SIZE: usize = 64 * 1024 * 1024;
const XZ_MEM_LIMIT_KB: u32 = 64 * 1024;

pub fn decompress_xz(input: &[u8]) -> Option<Vec<u8>> {
    let reader = lzma_rust2::XzReader::new_mem_limit(Cursor::new(input), true, XZ_MEM_LIMIT_KB);
    let mut bounded = reader.take((MAX_DECOMPRESSED_DEBUGDATA_SIZE + 1) as u64);
    let mut out = Vec::with_capacity((input.len().saturating_mul(4)).clamp(65536, 4 * 1024 * 1024));
    if let Err(err) = bounded.read_to_end(&mut out) {
        loge!("Zygisk: XZ decompress error: {err}");
        return None;
    }
    if out.len() > MAX_DECOMPRESSED_DEBUGDATA_SIZE {
        loge!("Zygisk: XZ decompressed .gnu_debugdata exceeded max size");
        return None;
    }
    Some(out)
}

/// Open an ELF file and decompress its `.gnu_debugdata` mini-ELF once.
pub fn load_debugdata(path: &str) -> Option<Vec<u8>> {
    let elf = ElfFile::open(path)?;
    let (cptr, csz) = elf.find_section(".gnu_debugdata")?;
    let compressed = unsafe { std::slice::from_raw_parts(cptr, csz) };
    decompress_xz(compressed)
}

/// Resolve an ART symbol: try dlsym(RTLD_DEFAULT), scan ELF file, then try fallback paths.
/// prefix=true enables prefix matching.
/// Returns the runtime address (loaded_base + symbol_value).
pub fn resolve_art_symbol(art_base: usize, art_path: &str, name: &str, prefix: bool) -> usize {
    // 1. Non-prefix searches try dlsym first
    if !prefix && let Ok(c) = std::ffi::CString::new(name) {
        let ptr = unsafe { libc::dlsym(libc::RTLD_DEFAULT, c.as_ptr()) };
        if !ptr.is_null() {
            return ptr as usize;
        }
    }
    // 2. Scan loaded file
    if art_base != 0
        && !art_path.is_empty()
        && let Some(elf) = ElfFile::open(art_path)
        && let Some(off) = elf.find_symbol_with_prefix(name, prefix)
    {
        return art_base + off;
    }
    // 3. Fallback paths (APEX / Android 10 runtime APEX / system)
    #[cfg(target_pointer_width = "64")]
    let fallback: &[&str] = &[
        "/apex/com.android.art/lib64/libart.so",
        "/apex/com.android.runtime/lib64/libart.so",
        "/system/lib64/libart.so",
    ];
    #[cfg(target_pointer_width = "32")]
    let fallback: &[&str] = &[
        "/apex/com.android.art/lib/libart.so",
        "/apex/com.android.runtime/lib/libart.so",
        "/system/lib/libart.so",
    ];
    for &path in fallback {
        if path == art_path {
            continue;
        }
        let base = find_loaded_library_base(path);
        if base == 0 {
            continue;
        }
        if let Some(elf) = ElfFile::open(path)
            && let Some(off) = elf.find_symbol_with_prefix(name, prefix)
        {
            return base + off;
        }
    }
    0
}

/// Find a loaded library's base address via dl_iterate_phdr.
fn find_loaded_library_base(target: &str) -> usize {
    struct Query {
        path: *const libc::c_char,
        base: usize,
    }
    extern "C" fn cb(
        info: *mut libc::dl_phdr_info,
        _: libc::size_t,
        data: *mut libc::c_void,
    ) -> libc::c_int {
        let q = unsafe { &mut *(data as *mut Query) };
        if unsafe { (*info).dlpi_name.is_null() } {
            return 0;
        }
        if unsafe { libc::strcmp((*info).dlpi_name, q.path) } == 0 {
            unsafe {
                q.base = (*info).dlpi_addr as usize;
            }
            return 1;
        }
        0
    }
    if let Ok(c) = std::ffi::CString::new(target) {
        let mut q = Query {
            path: c.as_ptr(),
            base: 0,
        };
        unsafe {
            libc::dl_iterate_phdr(Some(cb), &mut q as *mut _ as *mut libc::c_void);
        }
        q.base
    } else {
        0
    }
}

fn has_abi_altering_suffix(suffix: &str) -> bool {
    suffix.contains(".isra.")
        || suffix.contains(".part.")
        || suffix.contains(".cold")
        || suffix.contains(".constprop.")
}

fn symbol_name_matches(name: &str, target: &str, prefix: bool) -> bool {
    if name == target {
        return true;
    }
    let Some(suffix) = name.strip_prefix(target) else {
        return false;
    };
    if has_abi_altering_suffix(suffix) {
        return false;
    }
    if prefix {
        return true;
    }
    suffix.starts_with('.')
}

#[cfg(test)]
mod tests {
    use super::{decompress_xz, symbol_name_matches};

    #[test]
    fn matches_exact_and_compiler_dot_suffix_without_loose_prefix() {
        let sym = "_ZN3art7Runtime17SetJavaDebuggableEb";
        assert!(symbol_name_matches(sym, sym, false));
        assert!(symbol_name_matches("_ZN3art7Runtime17SetJavaDebuggableEb.llvm.1234", sym, false));
        assert!(symbol_name_matches("_ZN3art7Runtime17SetJavaDebuggableEb.__uniq.99", sym, false));
        assert!(!symbol_name_matches("_ZN3art7Runtime17SetJavaDebuggableEb.isra.0", sym, false));
        assert!(!symbol_name_matches("_ZN3art7Runtime17SetJavaDebuggableEb.part.0", sym, false));
        assert!(!symbol_name_matches("_ZN3art7Runtime17SetJavaDebuggableEb.cold", sym, false));
        assert!(!symbol_name_matches("_ZN3art7Runtime17SetJavaDebuggableEb.constprop.0", sym, false));
        assert!(!symbol_name_matches("_ZN3art7Runtime17SetJavaDebuggableEb.isra.0", sym, true));
        assert!(!symbol_name_matches("_ZN3art7Runtime17SetJavaDebuggableEbExtra", sym, false));
        assert!(symbol_name_matches("_ZN3art7Runtime17SetJavaDebuggableEbExtra", sym, true));
    }

    #[test]
    fn decompresses_valid_xz_stream() {
        let xz: [u8; 88] = [
            253, 55, 122, 88, 90, 0, 0, 4, 230, 214, 180, 70, 2, 0, 33, 1, 22, 0, 0, 0, 116, 47,
            229, 163, 1, 0, 30, 97, 114, 116, 95, 113, 117, 105, 99, 107, 95, 116, 111, 95, 105,
            110, 116, 101, 114, 112, 114, 101, 116, 101, 114, 95, 98, 114, 105, 100, 103, 101, 0,
            0, 40, 119, 168, 98, 153, 231, 90, 60, 0, 1, 55, 31, 234, 24, 137, 61, 31, 182, 243,
            125, 1, 0, 0, 0, 0, 4, 89, 90,
        ];
        assert_eq!(
            decompress_xz(&xz).as_deref(),
            Some(b"art_quick_to_interpreter_bridge".as_slice())
        );
    }

    #[test]
    fn rejects_corrupt_xz_stream() {
        assert!(decompress_xz(b"not an xz stream").is_none());
    }
}
