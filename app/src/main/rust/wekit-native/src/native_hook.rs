#![allow(non_upper_case_globals)]
#![allow(non_camel_case_types)]
#![allow(non_snake_case)]
#![allow(unused)]

//! Native anti-detection hooks.
//!
//! WeChat ships heavy native anti-tamper logic that bypasses every ART/Java
//! hook: it reads `/proc/self/maps`, walks the dynamic link-map via
//! `dl_iterate_phdr`, checks `TracerPid`, and increasingly issues these through
//! raw `syscall(2)` to dodge the libc wrappers entirely.
//!
//! These hooks close that gap. They are installed once, early, from
//! [`native_init`] (gated by an on-disk flag the Java feature writes), using
//! ShadowHook (statically linked; see build.rs), not LSPosed's
//! `NativeAPIEntries.hook_func` — that one is lsplant-backed and only accepts
//! ArtMethod pointers.
//!
//! Strategy per vector — content-sanitizing by default; module-owned paths are
//! blocked only for libwechatnormsg callers:
//! - `openat`/`open`/`open64` + `syscall(SYS_openat)`: for sensitive procfs
//!   files (`maps`/`smaps`/`status`) we serve a sanitized copy from an
//!   anonymous `memfd` — lines naming injected libraries dropped, `TracerPid`
//!   zeroed — so all downstream `read`/`pread`/`mmap`/`fgets`/`lseek`
//!   transparently see clean content. Every other path falls through
//!   untouched.
//! - `dl_iterate_phdr`: the caller's callback is wrapped so injected libraries
//!   are skipped from link-map enumeration.
//! - `__system_property_get`: spoof `ro.debuggable`/`ro.secure`, blank magisk
//!   props.
//! - `ptrace` + `syscall(SYS_ptrace)`: `PTRACE_TRACEME` returns success without
//!   attaching, defeating simple self-anti-debug.
//! - `libwechatnormsg`'s private direct-`svc` wrappers (`openat`, `syscall`,
//!   `readlinkat`, `fstat`, `newfstatat`, `faccessat`): hooked by address once
//!   the library is mapped, so the same sanitizers cover calls that bypass
//!   libc entirely.
//!
//! Module-owned paths are hidden only from `libwechatnormsg` callers: the
//! return address inside that library identifies them (see [`normsg_hides`]).
//! Blinding every caller would break the module's own APK and library access
//! (e.g. `libmmkv.so`); hiding the loaded libraries from the memory maps and
//! denying normsg's probes is the meaningful, non-destructive defense.

use crate::{loge, logi, logw};
include!(concat!(env!("OUT_DIR"), "/bindings.rs"));

use core::ffi::{CStr, c_char, c_int, c_long, c_void};
use std::{
    mem::transmute,
    ptr,
    sync::{
        Mutex,
        atomic::{AtomicBool, AtomicI32, AtomicUsize, Ordering},
    },
};

use libc::{c_ulong, size_t, ssize_t};

// ShadowHook is compiled into this library (see build.rs). Unlike the LSPosed
// `hook_func` callback — which is lsplant-backed and only works for ART
// methods — it rewrites the entry of arbitrary native functions, so it can hook
// libc/libdl symbols such as `openat`, `ptrace` and `syscall`.
type ShadowHookHookedFn = unsafe extern "C" fn(
    error_number: c_int,
    lib_name: *const c_char,
    sym_name: *const c_char,
    sym_addr: *mut c_void,
    new_addr: *mut c_void,
    orig_addr: *mut c_void,
    arg: *mut c_void,
);

unsafe extern "C" {
    fn shadowhook_init(mode: c_int, debuggable: bool) -> c_int;
    fn shadowhook_hook_sym_addr(
        sym_addr: *mut c_void,
        new_addr: *mut c_void,
        orig_addr: *mut *mut c_void,
    ) -> *mut c_void;
    fn shadowhook_hook_func_addr(
        func_addr: *mut c_void,
        new_addr: *mut c_void,
        orig_addr: *mut *mut c_void,
    ) -> *mut c_void;
    fn shadowhook_hook_sym_name_callback(
        lib_name: *const c_char,
        sym_name: *const c_char,
        new_addr: *mut c_void,
        orig_addr: *mut *mut c_void,
        hooked: Option<ShadowHookHookedFn>,
        hooked_arg: *mut c_void,
    ) -> *mut c_void;
    fn shadowhook_unhook(stub: *mut c_void) -> c_int;
    fn shadowhook_get_errno() -> c_int;
}

/// One hook per address, trampolines kept inside this library.
const SHADOWHOOK_MODE_UNIQUE: c_int = 1;

/// The address is already hooked (UNIQUE mode allows exactly one).
const SHADOWHOOK_ERRNO_HOOK_UNIQUE_DUP: c_int = 16;

// libwechatnormsg arm64 offsets. The library is stripped, so these wrappers
// have no symbols. Every build (8.0.80/3220, 8.0.81/3240, ...) has its own
// layout, so keep a table and pick the entry at runtime by checking the first
// instruction of the openat wrapper (`movz x8, #0x38`). A wrong entry is
// never hooked — the check fails and we log + skip.
#[cfg(target_arch = "aarch64")]
struct NormsLayout {
    /// 构建标识，只用于日志
    name: &'static str,
    /// GetWCProbeAPI 导出偏移（没有 phdr 边界时反推 base 用的兜底）
    probe_api: usize,
    openat: usize,
    syscall: usize,
    readlinkat: usize,
    fstat: usize,
    newfstatat: usize,
    faccessat: usize,
}

#[cfg(target_arch = "aarch64")]
const NORMS_LAYOUTS: &[NormsLayout] = &[
    // 8.0.80 国内 3220 arm64
    NormsLayout {
        name: "8.0.80/3220",
        probe_api: 0x376b4,
        openat: 0xba86c0,
        syscall: 0xba8618,
        readlinkat: 0xba8708,
        fstat: 0xba6b08,
        newfstatat: 0xba86f0,
        faccessat: 0xba8660,
    },
    // 8.0.81 国内 3240 arm64
    NormsLayout {
        name: "8.0.81/3240",
        probe_api: 0x430a8,
        openat: 0xaf3b4c,
        syscall: 0xaf3aa4,
        readlinkat: 0xaf3b94,
        fstat: 0xaf1f68,
        newfstatat: 0xaf3b7c,
        faccessat: 0xaf3aec,
    },
];

// Syscall numbers used by the fd-level self-check. Android's 32-bit ARM ABI
// numbers these differently from asm-generic (arm64), and `libc` only exposes
// the 64-bit stat variants there, so pick per target instead of hard-coding.
#[cfg(not(target_arch = "arm"))]
const SYS_NEWFSTATAT: c_long = 79;
#[cfg(target_arch = "arm")]
const SYS_NEWFSTATAT: c_long = libc::SYS_fstatat64;
#[cfg(not(target_arch = "arm"))]
const SYS_FSTAT: c_long = 80;
#[cfg(target_arch = "arm")]
const SYS_FSTAT: c_long = libc::SYS_fstat64;
const SYS_FSTATFS: c_long = 44;
const SYS_READLINKAT: c_long = libc::SYS_readlinkat;
#[cfg(not(target_arch = "arm"))]
const SYS_GETDENTS64: c_long = 61;
#[cfg(target_arch = "arm")]
const SYS_GETDENTS64: c_long = 217;
const AT_EMPTY_PATH: c_int = 0x1000;

static NORMS_BASE: AtomicUsize = AtomicUsize::new(0);
static NORMS_LIMIT: AtomicUsize = AtomicUsize::new(0);

static NORMS_OPENAT_HOOKED: AtomicBool = AtomicBool::new(false);

/// Set when the loaded libwechatnormsg matches none of the known arm64 layouts.
/// Stops the 200 ms poll from retrying (and logging) the same mismatch forever.
static NORMS_VERSION_MISMATCH: AtomicBool = AtomicBool::new(false);
static SANITIZE_LOGGED: AtomicBool = AtomicBool::new(false);
static mut ORIG_NORMS_OPENAT_RAW: *mut c_void = ptr::null_mut();
static mut ORIG_NORMS_SYSCALL_RAW: *mut c_void = ptr::null_mut();
static mut ORIG_NORMS_READLINKAT_RAW: *mut c_void = ptr::null_mut();
static mut ORIG_NORMS_FSTAT_RAW: *mut c_void = ptr::null_mut();
static mut ORIG_NORMS_NEWFSTATAT_RAW: *mut c_void = ptr::null_mut();
static mut ORIG_NORMS_FACCESSAT_RAW: *mut c_void = ptr::null_mut();

// bionic does not export `__clear_cache`, and rustc does not link the
// compiler-rt builtins that provide it, but Clang lowers ShadowHook's
// `__builtin___clear_cache` into a call to that symbol. Without a definition
// here the library keeps it as UND and `dlopen` fails outright with
// `cannot locate symbol "__clear_cache"`. Flush the range ourselves.
#[cfg(target_arch = "aarch64")]
#[unsafe(no_mangle)]
unsafe extern "C" fn __clear_cache(start: *mut c_void, end: *mut c_void) {
    unsafe {
        // 64 B covers every possible D/I cache line (ARMv8 lines are 16–64 B); the
        // loop only needs to touch each line once, so a coarser step is harmless.
        let first = (start as usize) & !63usize;
        let finish = ((end as usize) + 63) & !63usize;
        let mut line = first;
        while line < finish {
            core::arch::asm!("dc cvau, {addr}", addr = in(reg) line, options(nostack));
            line += 64;
        }
        core::arch::asm!("dsb ish", options(nostack));
        let mut line = first;
        while line < finish {
            core::arch::asm!("ic ivau, {addr}", addr = in(reg) line, options(nostack));
            line += 64;
        }
        core::arch::asm!("dsb ish", "isb", options(nostack));
    }
}

#[cfg(target_arch = "arm")]
#[unsafe(no_mangle)]
unsafe extern "C" fn __clear_cache(start: *mut c_void, end: *mut c_void) {
    unsafe {
        // __ARM_NR_cacheflush: the kernel flushes D then I for the whole range.
        libc::syscall(0x0f0002, start as usize, end as usize, 0usize);
    }
}

// `dlsym` default-search pseudo-handle. bionic differs by ABI width.
#[cfg(target_pointer_width = "64")]
const RTLD_DEFAULT: *mut c_void = ptr::null_mut();
#[cfg(target_pointer_width = "32")]
const RTLD_DEFAULT: *mut c_void = 0xffff_ffff_usize as *mut c_void;

// ─────────────────────────────────────────────────────────────────────────────
// Global state
// ─────────────────────────────────────────────────────────────────────────────


/// Master gate. Even while trampolines are installed, every replacement
/// tail-calls the original when this is false.
static ENABLED: AtomicBool = AtomicBool::new(false);

/// Set by the crash handler while it unwinds. `_Unwind_Backtrace` resolves FDEs
/// through `dl_iterate_phdr`; filtering this library out of that enumeration
/// makes the unwinder unable to step through its own frames, which produced an
/// empty "Stack Trace" section in crash reports. While a report is being
/// written the process is already dying, so expose the real link map.
pub(crate) static DL_ITERATE_UNFILTERED: AtomicBool = AtomicBool::new(false);

struct HookState {
    installed: bool,
    /// Stubs returned by ShadowHook, for `shadowhook_unhook` on disable.
    stubs: Vec<usize>,
}

static STATE: Mutex<HookState> = Mutex::new(HookState {
    installed: false,
    stubs: Vec::new(),
});

/// Dynamic tokens to hide (module package name, data dir, …), fed from Java.
static MODULE_TOKENS: Mutex<Vec<Vec<u8>>> = Mutex::new(Vec::new());

/// Static substrings that must never surface in anything WeChat reads back.
static KEYWORDS: &[&[u8]] = &[
    b"wekit",
    b"dexkit",
    b"xposed",
    b"lsposed",
    b"lspd",
    b"riru",
    b"zygisk",
    b"magisk",
    b"apatch",
    b"kernelsu",
    b"sukisu",
    b"data/adb",
    b"edxp",
    b"substrate",
    b"frida",
    b"dobby",
    b"sandhook",
    b"shadowhook",
    b"whale",
    b"taichi",
    b"zhiyou",
    b"AARCNoa",
    b"silk_codec",
    b"hchat",
    // 模块自己的目录/文件特征。只用于对 normsg 隐藏路径和 maps 行，
    // 不影响模块自身通过 libc 读写这些文件。
    b"wxastore",
    b"n.flag",
    b"mm_prefs",
    b"dex_cache",
];

// Backups of the original function entry points (stored as usize; 0 = unset).
static ORIG_OPENAT: AtomicUsize = AtomicUsize::new(0);
static ORIG_OPEN: AtomicUsize = AtomicUsize::new(0);
static ORIG_OPEN64: AtomicUsize = AtomicUsize::new(0);
static ORIG_FACCESSAT: AtomicUsize = AtomicUsize::new(0);
static ORIG_ACCESS: AtomicUsize = AtomicUsize::new(0);
static ORIG_PROP_GET: AtomicUsize = AtomicUsize::new(0);
static ORIG_PROP_FIND: AtomicUsize = AtomicUsize::new(0);
static ORIG_DL_ITER: AtomicUsize = AtomicUsize::new(0);
static ORIG_PTRACE: AtomicUsize = AtomicUsize::new(0);
static ORIG_READLINKAT: AtomicUsize = AtomicUsize::new(0);
static ORIG_SYSCALL: AtomicUsize = AtomicUsize::new(0);
static ORIG_STAT: AtomicUsize = AtomicUsize::new(0);
static ORIG_LSTAT: AtomicUsize = AtomicUsize::new(0);
static ORIG_OPEN2: AtomicUsize = AtomicUsize::new(0);
static ORIG_OPENAT2: AtomicUsize = AtomicUsize::new(0);
static ORIG_FSTAT: AtomicUsize = AtomicUsize::new(0);
static ORIG_FSTATAT: AtomicUsize = AtomicUsize::new(0);
static ORIG_FSTATFS: AtomicUsize = AtomicUsize::new(0);
static ORIG_READLINK: AtomicUsize = AtomicUsize::new(0);

// Original-function typedefs.
type OpenatFn = unsafe extern "C" fn(c_int, *const c_char, c_int, c_int) -> c_int;
type OpenFn = unsafe extern "C" fn(*const c_char, c_int, c_int) -> c_int;
type Open2Fn = unsafe extern "C" fn(*const c_char, c_int) -> c_int;
type Openat2Fn = unsafe extern "C" fn(c_int, *const c_char, c_int) -> c_int;
type FaccessatFn = unsafe extern "C" fn(c_int, *const c_char, c_int, c_int) -> c_int;
type AccessFn = unsafe extern "C" fn(*const c_char, c_int) -> c_int;
type PropGetFn = unsafe extern "C" fn(*const c_char, *mut c_char) -> c_int;
type PropFindFn = unsafe extern "C" fn(*const c_char) -> *const c_void;
type PtraceFn = unsafe extern "C" fn(c_int, c_ulong, c_ulong, c_ulong) -> c_long;
type ReadlinkatFn = unsafe extern "C" fn(c_int, *const c_char, *mut c_char, size_t) -> ssize_t;
type ReadlinkFn = unsafe extern "C" fn(*const c_char, *mut c_char, size_t) -> ssize_t;
type FstatFn = unsafe extern "C" fn(c_int, *mut libc::stat) -> c_int;
type FstatatFn = unsafe extern "C" fn(c_int, *const c_char, *mut libc::stat, c_int) -> c_int;
type FstatfsFn = unsafe extern "C" fn(c_int, *mut libc::statfs) -> c_int;
type SyscallFn =
    unsafe extern "C" fn(c_long, c_ulong, c_ulong, c_ulong, c_ulong, c_ulong, c_ulong) -> c_long;
type StatFn = unsafe extern "C" fn(*const c_char, *mut c_void) -> c_int;
type DlCbRaw = unsafe extern "C" fn(*mut libc::dl_phdr_info, size_t, *mut c_void) -> c_int;
type DlIterFn = unsafe extern "C" fn(Option<DlCbRaw>, *mut c_void) -> c_int;

// ─────────────────────────────────────────────────────────────────────────────
// Matching helpers
// ─────────────────────────────────────────────────────────────────────────────

fn contains(hay: &[u8], needle: &[u8]) -> bool {
    if needle.is_empty() || needle.len() > hay.len() {
        return false;
    }
    hay.windows(needle.len()).any(|w| w == needle)
}

/// Does this path/line/name reference something we must hide?
pub(crate) fn blob_is_hidden(blob: &[u8]) -> bool {
    for kw in KEYWORDS {
        if contains(blob, kw) {
            return true;
        }
    }
    if let Ok(tokens) = MODULE_TOKENS.lock() {
        for tok in tokens.iter() {
            if !tok.is_empty() && contains(blob, tok) {
                return true;
            }
        }
    }
    false
}

/// Set ENOENT on Android; host builds (if any) only need it to compile.
#[cfg(target_os = "android")]
fn set_enoent() {
    unsafe {
        *libc::__errno() = libc::ENOENT;
    }
}

#[cfg(not(target_os = "android"))]
fn set_enoent() {}

/// Set ENOENT and return -1, so hidden paths look like truly missing files.
fn deny_hidden() -> c_int {
    set_enoent();
    -1
}

/// Root/Magisk probe paths that libwechatnormsg checks directly.
/// Only applied to normsg callers, so the module's own access is unaffected.
fn is_root_probe_path(path: &[u8]) -> bool {
    // `ab` 会把共享目录逐个拼上 `/su` 再 faccessat；覆盖这类动态路径。
    if path.ends_with(b"/su") {
        return true;
    }
    const ROOT_PATHS: &[&[u8]] = &[
        b"/system/bin/su",
        b"/system/xbin/su",
        b"/sbin/su",
        b"/su/bin/su",
        b"/system/sbin/su",
        b"/vendor/bin/su",
        b"/odm/bin/su",
        b"/apex/com.android.art/bin/su",
        b"/magisk",
        b"/sbin/.magisk",
        b"/debug_ramdisk/.magisk",
        b"/data/adb/magisk",
    ];
    ROOT_PATHS.iter().any(|p| {
        path == *p
            || (path.len() > p.len() && path.starts_with(p) && path[p.len()] == b'/')
    })
}

/// `/proc/<other-pid>/cmdline` is used by normsg's multi-open check.
/// Hide other processes' cmdline from normsg; keep our own readable.
fn is_foreign_cmdline(path: &[u8]) -> bool {
    let Some(rest) = path.strip_prefix(b"/proc/") else {
        return false;
    };
    let Some(slash) = rest.iter().position(|&b| b == b'/') else {
        return false;
    };
    let pid = &rest[..slash];
    if pid.is_empty() || !pid.iter().all(|b| b.is_ascii_digit()) {
        return false;
    }
    if !rest[slash..].starts_with(b"/cmdline") {
        return false;
    }
    let mut value: i32 = 0;
    for &b in pid {
        value = value.saturating_mul(10).saturating_add((b - b'0') as i32);
    }
    value != std::process::id() as i32
}

/// procfs files whose *content* leaks hooks/tracing and must be sanitized.
///
/// `smaps_rollup` and `numa_maps` also contain mapping paths, so they are
/// sanitized by the same line filter as `maps`. `mounts`/`mountinfo` are
/// included so Magisk mount lines are dropped by [`blob_is_hidden`].
fn proc_sensitive(path: &[u8]) -> bool {
    path.starts_with(b"/proc/")
        && (path.ends_with(b"/maps")
            || path.ends_with(b"/smaps")
            || path.ends_with(b"/smaps_rollup")
            || path.ends_with(b"/numa_maps")
            || path.ends_with(b"/status")
            || path.ends_with(b"/mounts")
            || path.ends_with(b"/mountinfo"))
}

/// Capture the link register (caller's return address) at the hook entry.
///
/// Must be the first statement of a replacement function: any nested call
/// overwrites x30, and ShadowHook's entry jump preserves the original caller's
/// x30.
#[cfg(target_arch = "aarch64")]
macro_rules! return_address {
    () => {{
        let pc: usize;
        unsafe {
            core::arch::asm!(
                "mov {}, x30",
                out(reg) pc,
                options(nomem, nostack, preserves_flags)
            );
        }
        pc
    }};
}

#[cfg(not(target_arch = "aarch64"))]
macro_rules! return_address {
    () => {{
        0usize
    }};
}

fn pc_is_normsg(pc: usize) -> bool {
    let base = NORMS_BASE.load(Ordering::Acquire);
    let limit = NORMS_LIMIT.load(Ordering::Acquire);
    base != 0 && pc >= base && pc < limit
}

/// Hide module-owned paths only from libwechatnormsg callers, so the module's
/// own resource/APK access keeps working. Root/Magisk probe paths and foreign
/// cmdlines are hidden from the same caller, keeping the native root/multi-open
/// probes consistent with the Java `Info.q/a/p` hooks.
fn normsg_hides(lr: usize, path: &[u8]) -> bool {
    if !pc_is_normsg(lr) {
        return false;
    }
    let hide = blob_is_hidden(path) || is_root_probe_path(path) || is_foreign_cmdline(path);
    if hide {
        set_enoent();
    }
    hide
}

// ─────────────────────────────────────────────────────────────────────────────
// memfd bookkeeping
//
// A sanitized fd is an anonymous memfd, but the caller asked for
// `/proc/self/maps`. If it checks `readlinkat("/proc/self/fd/<n>")` or
// `fstat(fd)` it would otherwise see a memfd — a much louder signal than the
// module lines we removed. Remember the original path and stat so both look
// exactly like the procfs file.
// ─────────────────────────────────────────────────────────────────────────────

struct MemfdEntry {
    fd: c_int,
    ino: u64,
    path: Vec<u8>,
    stat: libc::stat,
    statfs: libc::statfs,
}

struct MemfdInfo {
    path: Vec<u8>,
    stat: libc::stat,
    statfs: libc::statfs,
}

const MEMFDS_MAX: usize = 16;
static MEMFDS: Mutex<Vec<MemfdEntry>> = Mutex::new(Vec::new());
static MEMFD_FDS: [AtomicI32; MEMFDS_MAX] = [const { AtomicI32::new(-1) }; MEMFDS_MAX];

fn fd_tracked(fd: c_int) -> bool {
    MEMFD_FDS.iter().any(|s| s.load(Ordering::Relaxed) == fd)
}

fn fd_track(fd: c_int) {
    for slot in MEMFD_FDS.iter() {
        if slot
            .compare_exchange(-1, fd, Ordering::AcqRel, Ordering::Relaxed)
            .is_ok()
        {
            return;
        }
    }
}

fn fd_untrack(fd: c_int) {
    for slot in MEMFD_FDS.iter() {
        let _ = slot.compare_exchange(fd, -1, Ordering::AcqRel, Ordering::Relaxed);
    }
}

unsafe fn fstat_orig(fd: c_int, st: *mut libc::stat) -> c_int {
    unsafe {
        let addr = ORIG_FSTAT.load(Ordering::Acquire);
        if addr == 0 {
            return libc::fstat(fd, st);
        }
        let orig: FstatFn = transmute(addr);
        orig(fd, st)
    }
}

unsafe fn fstatfs_orig(fd: c_int, st: *mut libc::statfs) -> c_int {
    unsafe {
        let addr = ORIG_FSTATFS.load(Ordering::Acquire);
        if addr == 0 {
            return libc::fstatfs(fd, st);
        }
        let orig: FstatfsFn = transmute(addr);
        orig(fd, st)
    }
}

fn remember_memfd(fd: c_int, ino: u64, path: &[u8], st: libc::stat, sfs: libc::statfs) {
    if let Ok(mut guard) = MEMFDS.lock() {
        if guard.len() >= MEMFDS_MAX {
            let old = guard.remove(0);
            fd_untrack(old.fd);
        }
        fd_track(fd);
        guard.push(MemfdEntry {
            fd,
            ino,
            path: path.to_vec(),
            stat: st,
            statfs: sfs,
        });
    }
}

/// Return the original path/stat if `fd` is one of our sanitized memfds.
unsafe fn memfd_info(fd: c_int) -> Option<MemfdInfo> {
    unsafe {
        if !fd_tracked(fd) {
            return None;
        }
        let mut st: libc::stat = core::mem::zeroed();
        if fstat_orig(fd, &mut st) != 0 {
            return None;
        }
        let ino = st.st_ino as u64;
        let guard = MEMFDS.lock().ok()?;
        let e = guard.iter().find(|e| e.fd == fd && e.ino == ino)?;
        Some(MemfdInfo {
            path: e.path.clone(),
            stat: ptr::read(&e.stat),
            statfs: ptr::read(&e.statfs),
        })
    }
}

/// Parse `/proc/self/fd/<n>` and return the fd number.
fn proc_self_fd(path: &[u8]) -> Option<c_int> {
    const PREFIX: &[u8] = b"/proc/self/fd/";
    if !path.starts_with(PREFIX) {
        return None;
    }
    let digits = &path[PREFIX.len()..];
    if digits.is_empty() || digits.len() > 6 {
        return None;
    }
    let mut n: c_int = 0;
    for &b in digits {
        if !b.is_ascii_digit() {
            return None;
        }
        n = n * 10 + (b - b'0') as c_int;
    }
    Some(n)
}

/// Spoof `readlinkat("/proc/self/fd/<memfd>")` with the original procfs path.
unsafe fn spoof_readlink(path: &[u8], buf: *mut c_char, size: size_t) -> Option<ssize_t> {
    unsafe {
        let fd = proc_self_fd(path)?;
        if buf.is_null() || size == 0 {
            return None;
        }
        let info = memfd_info(fd)?;
        let n = info.path.len().min(size);
        ptr::copy_nonoverlapping(info.path.as_ptr(), buf as *mut u8, n);
        Some(n as ssize_t)
    }
}

/// Spoof `fstat`/`fstatat` on a sanitized memfd with the original procfs stat.
unsafe fn spoof_fstat(fd: c_int, buf: *mut libc::stat) -> bool {
    unsafe {
        if buf.is_null() {
            return false;
        }
        let Some(info) = memfd_info(fd) else {
            return false;
        };
        ptr::copy_nonoverlapping(&info.stat, buf, 1);
        true
    }
}

/// Spoof `fstatfs` on a sanitized memfd with the original procfs statfs.
unsafe fn spoof_fstatfs(fd: c_int, buf: *mut libc::statfs) -> bool {
    unsafe {
        if buf.is_null() {
            return false;
        }
        let Some(info) = memfd_info(fd) else {
            return false;
        };
        ptr::copy_nonoverlapping(&info.statfs, buf, 1);
        true
    }
}

// Streaming sanitizer buffers. Keep peak memory independent of the procfs file
// size: 64 KiB read chunk + bounded carry + 32 KiB write batch.
const SANITIZE_IO_CHUNK: usize = 64 * 1024;
const SANITIZE_FLUSH_AT: usize = 32 * 1024;
const SANITIZE_LINE_CAP: usize = 1 << 20;

/// Append one source line to the sanitized output, applying the same filters as
/// the old full-file `split_inclusive` pass.
fn append_sanitized_line(line: &[u8], out: &mut Vec<u8>) {
    if blob_is_hidden(line) {
        return;
    }
    if line.starts_with(b"TracerPid:") {
        out.extend_from_slice(b"TracerPid:\t0\n");
        return;
    }
    out.extend_from_slice(line);
}

unsafe fn flush_sanitized(fd: c_int, out: &mut Vec<u8>) -> bool {
    unsafe {
        let mut off = 0usize;
        while off < out.len() {
            let n = libc::write(fd, out.as_ptr().add(off) as *const c_void, out.len() - off);
            if n <= 0 {
                return false;
            }
            off += n as usize;
        }
        out.clear();
        true
    }
}

/// Consume a real fd for a procfs file, produce a sanitized `memfd` fd.
///
/// On success `real` is closed and the sanitized `memfd` is returned, positioned
/// at offset 0. On any failure `real` is left open and rewound, so the caller
/// can transparently fall back to the unsanitized file instead of handing the
/// app a closed descriptor.
unsafe fn build_sanitized(real: c_int, orig_path: &[u8]) -> c_int {
    unsafe {
        // Capture the real file's stat/statfs before closing it; `fstat` and
        // `fstatfs` on the sanitized fd must keep returning procfs attributes.
        let mut orig_st: libc::stat = core::mem::zeroed();
        let have_st = fstat_orig(real, &mut orig_st) == 0;
        let mut orig_sfs: libc::statfs = core::mem::zeroed();
        let have_sfs = fstatfs_orig(real, &mut orig_sfs) == 0;

        let fd = libc::syscall(
            libc::SYS_memfd_create,
            c"wk".as_ptr(),
            libc::MFD_CLOEXEC as c_ulong,
        ) as c_int;
        if fd < 0 {
            return real;
        }

        // Stream the source file through a fixed-size buffer instead of materialising
        // it twice. `/proc/self/smaps` on a large process is tens of MB; the old
        // `buf` + `out` pair allocated >2× the file per open, and WeChat's own
        // ProcessElf reads smaps periodically to police native memory. That spike
        // could push the process over its 1 GB native budget and get it killed.
        let mut out: Vec<u8> = Vec::with_capacity(SANITIZE_FLUSH_AT * 2);
        let mut carry: Vec<u8> = Vec::new();
        let mut chunk = [0u8; SANITIZE_IO_CHUNK];
        let mut ok = true;
        loop {
            let n = libc::read(real, chunk.as_mut_ptr() as *mut c_void, chunk.len());
            if n < 0 {
                if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                ok = false;
                break;
            }
            if n == 0 {
                break;
            }
            let data = &chunk[..n as usize];
            let mut start = 0usize;
            for i in 0..data.len() {
                if data[i] != b'\n' {
                    continue;
                }
                if carry.is_empty() {
                    append_sanitized_line(&data[start..=i], &mut out);
                } else {
                    carry.extend_from_slice(&data[start..=i]);
                    append_sanitized_line(&carry, &mut out);
                    carry.clear();
                }
                start = i + 1;
                if out.len() >= SANITIZE_FLUSH_AT && !flush_sanitized(fd, &mut out) {
                    ok = false;
                    break;
                }
            }
            if !ok {
                break;
            }
            if start < data.len() {
                carry.extend_from_slice(&data[start..]);
            }
            // Bound pathological single lines (a maps line is normally < 4 KiB).
            if carry.len() >= SANITIZE_LINE_CAP {
                append_sanitized_line(&carry, &mut out);
                carry.clear();
            }
            if out.len() >= SANITIZE_FLUSH_AT && !flush_sanitized(fd, &mut out) {
                ok = false;
                break;
            }
        }
        drop(carry);
        if ok && !out.is_empty() {
            ok = flush_sanitized(fd, &mut out);
        }
        drop(out);
        if !ok {
            // Partial write: discard the memfd and reuse the original file.
            libc::close(fd);
            libc::lseek(real, 0, libc::SEEK_SET);
            return real;
        }

        let mut mst: libc::stat = core::mem::zeroed();
        if have_st && fstat_orig(fd, &mut mst) == 0 {
            remember_memfd(fd, mst.st_ino as u64, orig_path, orig_st, orig_sfs);
        }

        libc::close(real);
        libc::lseek(fd, 0, libc::SEEK_SET);
        fd
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Replacement functions
// ─────────────────────────────────────────────────────────────────────────────

unsafe extern "C" fn my_openat(
    dirfd: c_int,
    path: *const c_char,
    flags: c_int,
    mode: c_int,
) -> c_int {
    unsafe {
        let lr = return_address!();
        let orig: OpenatFn = transmute(ORIG_OPENAT.load(Ordering::Acquire));
        let bytes = if path.is_null() {
            &[][..]
        } else {
            CStr::from_ptr(path).to_bytes()
        };
        if ENABLED.load(Ordering::Acquire) && !bytes.is_empty() && normsg_hides(lr, bytes) {
            return -1;
        }
        if ENABLED.load(Ordering::Acquire) && !bytes.is_empty() && proc_sensitive(bytes) {
            if !SANITIZE_LOGGED.swap(true, Ordering::Relaxed) {
                logi!(
                    "anti-detect: sanitize openat {:?}",
                    CStr::from_ptr(path)
                );
            }
            let real = orig(dirfd, path, flags, mode);
            return if real >= 0 {
                build_sanitized(real, bytes)
            } else {
                real
            };
        }
        orig(dirfd, path, flags, mode)
    }
}

unsafe extern "C" fn my_open(path: *const c_char, flags: c_int, mode: c_int) -> c_int {
    unsafe {
        let lr = return_address!();
        let orig: OpenFn = transmute(ORIG_OPEN.load(Ordering::Acquire));
        let bytes = if path.is_null() {
            &[][..]
        } else {
            CStr::from_ptr(path).to_bytes()
        };
        if ENABLED.load(Ordering::Acquire) && !bytes.is_empty() && normsg_hides(lr, bytes) {
            return -1;
        }
        if ENABLED.load(Ordering::Acquire) && !bytes.is_empty() && proc_sensitive(bytes) {
            let real = orig(path, flags, mode);
            return if real >= 0 {
                build_sanitized(real, bytes)
            } else {
                real
            };
        }
        orig(path, flags, mode)
    }
}

unsafe extern "C" fn my_open64(path: *const c_char, flags: c_int, mode: c_int) -> c_int {
    unsafe {
        let lr = return_address!();
        let orig: OpenFn = transmute(ORIG_OPEN64.load(Ordering::Acquire));
        if ENABLED.load(Ordering::Acquire) && !path.is_null() {
            let bytes = CStr::from_ptr(path).to_bytes();
            if normsg_hides(lr, bytes) {
                return -1;
            }
            if proc_sensitive(bytes) {
                let real = orig(path, flags, mode);
                return if real >= 0 {
                    build_sanitized(real, bytes)
                } else {
                    real
                };
            }
        }
        orig(path, flags, mode)
    }
}

// bionic 的 `__open_2` / `__openat_2` 会直接调用 libc 内部 `__openat`，不经过
// 导出的 `open`/`openat` 符号。libmarsquic 正是用 `__open_2` 读
// `/proc/self/status` 检查 `TracerPid`，不补这两个入口就会绕过上面的清洗。
unsafe extern "C" fn my_open2(path: *const c_char, flags: c_int) -> c_int {
    unsafe {
        let lr = return_address!();
        let orig: Open2Fn = transmute(ORIG_OPEN2.load(Ordering::Acquire));
        let bytes = if path.is_null() {
            &[][..]
        } else {
            CStr::from_ptr(path).to_bytes()
        };
        if ENABLED.load(Ordering::Acquire) && !bytes.is_empty() && normsg_hides(lr, bytes) {
            return -1;
        }
        if ENABLED.load(Ordering::Acquire) && !bytes.is_empty() && proc_sensitive(bytes) {
            let real = orig(path, flags);
            return if real >= 0 {
                build_sanitized(real, bytes)
            } else {
                real
            };
        }
        orig(path, flags)
    }
}

unsafe extern "C" fn my_openat2(dirfd: c_int, path: *const c_char, flags: c_int) -> c_int {
    unsafe {
        let lr = return_address!();
        let orig: Openat2Fn = transmute(ORIG_OPENAT2.load(Ordering::Acquire));
        let bytes = if path.is_null() {
            &[][..]
        } else {
            CStr::from_ptr(path).to_bytes()
        };
        if ENABLED.load(Ordering::Acquire) && !bytes.is_empty() && normsg_hides(lr, bytes) {
            return -1;
        }
        if ENABLED.load(Ordering::Acquire) && !bytes.is_empty() && proc_sensitive(bytes) {
            let real = orig(dirfd, path, flags);
            return if real >= 0 {
                build_sanitized(real, bytes)
            } else {
                real
            };
        }
        orig(dirfd, path, flags)
    }
}

unsafe extern "C" fn my_prop_get(name: *const c_char, value: *mut c_char) -> c_int {
    unsafe {
        let orig: PropGetFn = transmute(ORIG_PROP_GET.load(Ordering::Acquire));
        if ENABLED.load(Ordering::Acquire) && !name.is_null() && !value.is_null() {
            let n = CStr::from_ptr(name).to_bytes();
            let spoof: Option<&[u8]> = if n == b"ro.debuggable" {
                Some(b"0")
            } else if n == b"ro.secure" {
                Some(b"1")
            } else if n == b"persist.sys.root_access" {
                // libwechatnormsg 的 ab() 在目录集合里找不到 su 时回退读这个属性，
                // stoi > 0 即判 Root。这里必须一起 spoof，否则 faccessat 被绕过时仍会命中。
                Some(b"0")
            } else if contains(n, b"magisk") || contains(n, b"supolicy") {
                Some(b"")
            } else if n == b"ro.boot.verifiedbootstate" {
                // Unlocked bootloaders are a stronger root signal than su paths.
                // Keep the whole set consistent with ro.secure=1 / ro.debuggable=0.
                Some(b"green")
            } else if n == b"ro.boot.veritymode" {
                Some(b"enforcing")
            } else if n == b"ro.boot.vbmeta.device_state" {
                Some(b"locked")
            } else if n == b"ro.boot.flash.locked" {
                Some(b"1")
            } else if n == b"sys.oem_unlock_allowed" {
                Some(b"0")
            } else {
                None
            };
            if let Some(v) = spoof {
                let mut i = 0usize;
                while i < v.len() {
                    *value.add(i) = v[i] as c_char;
                    i += 1;
                }
                *value.add(i) = 0;
                return v.len() as c_int;
            }
        }
        orig(name, value)
    }
}

/// Hide magisk-related property *names* from `__system_property_find`.
///
/// `ab/al` use find+get; get alone was spoofed, but find could still reveal
/// the property exists. Only names containing magisk/supolicy are hidden;
/// normal properties keep their original prop_info.
unsafe extern "C" fn my_prop_find(name: *const c_char) -> *const c_void {
    unsafe {
        let addr = ORIG_PROP_FIND.load(Ordering::Acquire);
        if addr == 0 {
            return ptr::null();
        }
        let orig: PropFindFn = transmute(addr);
        if ENABLED.load(Ordering::Acquire) && !name.is_null() {
            let n = CStr::from_ptr(name).to_bytes();
            if contains(n, b"magisk") || contains(n, b"supolicy") {
                return ptr::null();
            }
        }
        orig(name)
    }
}

unsafe extern "C" fn my_ptrace(
    request: c_int,
    pid: c_ulong,
    addr: c_ulong,
    data: c_ulong,
) -> c_long {
    unsafe {
        let orig: PtraceFn = transmute(ORIG_PTRACE.load(Ordering::Acquire));
        if ENABLED.load(Ordering::Acquire) && request as i64 == libc::PTRACE_TRACEME as i64 {
            return 0;
        }
        orig(request, pid, addr, data)
    }
}

// dl_iterate_phdr proxy: skips injected libraries during link-map enumeration.
struct DlProxy {
    cb: Option<DlCbRaw>,
    data: *mut c_void,
}

unsafe extern "C" fn dl_proxy_cb(
    info: *mut libc::dl_phdr_info,
    size: size_t,
    data: *mut c_void,
) -> c_int {
    unsafe {
        let proxy = &*(data as *const DlProxy);
        if ENABLED.load(Ordering::Acquire) && !(*info).dlpi_name.is_null() {
            let name = CStr::from_ptr((*info).dlpi_name).to_bytes();
            if blob_is_hidden(name) {
                return 0; // skip; keep iterating
            }
        }
        match proxy.cb {
            Some(cb) => cb(info, size, proxy.data),
            None => 0,
        }
    }
}

unsafe extern "C" fn my_dl_iterate_phdr(cb: Option<DlCbRaw>, data: *mut c_void) -> c_int {
    unsafe {
        let orig: DlIterFn = transmute(ORIG_DL_ITER.load(Ordering::Acquire));
        if !ENABLED.load(Ordering::Acquire) || DL_ITERATE_UNFILTERED.load(Ordering::Acquire) {
            return orig(cb, data);
        }
        let mut proxy = DlProxy { cb, data };
        orig(Some(dl_proxy_cb), &mut proxy as *mut _ as *mut c_void)
    }
}

// Raw syscall dispatcher — the bypass path around the libc wrappers above.
unsafe extern "C" fn my_syscall(
    num: c_long,
    a: c_ulong,
    b: c_ulong,
    c: c_ulong,
    d: c_ulong,
    e: c_ulong,
    f: c_ulong,
) -> c_long {
    unsafe {
        let lr = return_address!();
        let orig: SyscallFn = transmute(ORIG_SYSCALL.load(Ordering::Acquire));
        if ENABLED.load(Ordering::Acquire) {
            if num == libc::SYS_openat || num == SYS_NEWFSTATAT || num == libc::SYS_faccessat {
                let path = b as *const c_char;
                if !path.is_null() {
                    let bytes = CStr::from_ptr(path).to_bytes();
                    if normsg_hides(lr, bytes) {
                        return -1;
                    }
                }
            }
            if num == libc::SYS_openat {
                let path = b as *const c_char;
                if !path.is_null() {
                    let bytes = CStr::from_ptr(path).to_bytes();
                    if proc_sensitive(bytes) {
                        let real = orig(num, a, b, c, d, e, f) as c_int;
                        return if real >= 0 {
                            build_sanitized(real, bytes) as c_long
                        } else {
                            real as c_long
                        };
                    }
                }
            } else if num == SYS_READLINKAT {
                let path = b as *const c_char;
                if !path.is_null() {
                    let p = CStr::from_ptr(path).to_bytes();
                    if normsg_hides(lr, p) {
                        return -1;
                    }
                    if let Some(n) = spoof_readlink(p, c as *mut c_char, d as size_t) {
                        return n as c_long;
                    }
                }
            } else if num == SYS_FSTAT {
                if spoof_fstat(a as c_int, b as *mut libc::stat) {
                    return 0;
                }
            } else if num == SYS_FSTATFS {
                if spoof_fstatfs(a as c_int, b as *mut libc::statfs) {
                    return 0;
                }
            } else if num == SYS_NEWFSTATAT {
                let path = b as *const c_char;
                if !path.is_null() {
                    let p = CStr::from_ptr(path).to_bytes();
                    if p.is_empty()
                        && (d as c_int & AT_EMPTY_PATH) != 0
                        && spoof_fstat(a as c_int, c as *mut libc::stat)
                    {
                        return 0;
                    }
                    if let Some(fd) = proc_self_fd(p) {
                        if spoof_fstat(fd, c as *mut libc::stat) {
                            return 0;
                        }
                    }
                }
            } else if num == libc::SYS_ptrace && a as i64 == libc::PTRACE_TRACEME as i64 {
                return 0;
            } else if num == SYS_GETDENTS64 {
                let ret = orig(num, a, b, c, d, e, f);
                if ret > 0 && pc_is_normsg(lr) {
                    return filter_dirents64(b as *mut c_void, ret as usize) as c_long;
                }
                return ret;
            }
        }
        orig(num, a, b, c, d, e, f)
    }
}

// fd-level self-consistency: `readlinkat()` / `fstat()` / `fstatat()` on a
// sanitized memfd must look like the procfs file the caller opened, otherwise
// the memfd itself becomes the detection signal.

unsafe extern "C" fn my_readlinkat(
    dirfd: c_int,
    path: *const c_char,
    buf: *mut c_char,
    size: size_t,
) -> ssize_t {
    unsafe {
        let lr = return_address!();
        if ENABLED.load(Ordering::Acquire) && dirfd == libc::AT_FDCWD && !path.is_null() {
            let p = CStr::from_ptr(path).to_bytes();
            if normsg_hides(lr, p) {
                return -1;
            }
            if let Some(n) = spoof_readlink(p, buf, size) {
                return n;
            }
        }
        let addr = ORIG_READLINKAT.load(Ordering::Acquire);
        if addr == 0 {
            return -1;
        }
        let orig: ReadlinkatFn = transmute(addr);
        orig(dirfd, path, buf, size)
    }
}

unsafe extern "C" fn my_readlink(
    path: *const c_char,
    buf: *mut c_char,
    size: size_t,
) -> ssize_t {
    unsafe {
        let lr = return_address!();
        if ENABLED.load(Ordering::Acquire) && !path.is_null() {
            let p = CStr::from_ptr(path).to_bytes();
            if normsg_hides(lr, p) {
                return -1;
            }
            if let Some(n) = spoof_readlink(p, buf, size) {
                return n;
            }
        }
        let addr = ORIG_READLINK.load(Ordering::Acquire);
        if addr == 0 {
            return -1;
        }
        let orig: ReadlinkFn = transmute(addr);
        orig(path, buf, size)
    }
}

unsafe extern "C" fn my_fstat(fd: c_int, buf: *mut libc::stat) -> c_int {
    unsafe {
        if ENABLED.load(Ordering::Acquire) && spoof_fstat(fd, buf) {
            return 0;
        }
        let addr = ORIG_FSTAT.load(Ordering::Acquire);
        if addr == 0 {
            return -1;
        }
        let orig: FstatFn = transmute(addr);
        orig(fd, buf)
    }
}

unsafe extern "C" fn my_fstatfs(fd: c_int, buf: *mut libc::statfs) -> c_int {
    unsafe {
        if ENABLED.load(Ordering::Acquire) && spoof_fstatfs(fd, buf) {
            return 0;
        }
        let addr = ORIG_FSTATFS.load(Ordering::Acquire);
        if addr == 0 {
            return -1;
        }
        let orig: FstatfsFn = transmute(addr);
        orig(fd, buf)
    }
}

unsafe extern "C" fn my_fstatat(
    dirfd: c_int,
    path: *const c_char,
    buf: *mut libc::stat,
    flags: c_int,
) -> c_int {
    unsafe {
        let lr = return_address!();
        if ENABLED.load(Ordering::Acquire) && !path.is_null() {
            let p = CStr::from_ptr(path).to_bytes();
            if normsg_hides(lr, p) {
                return -1;
            }
            if p.is_empty() && (flags & AT_EMPTY_PATH) != 0 && spoof_fstat(dirfd, buf) {
                return 0;
            }
            if dirfd == libc::AT_FDCWD {
                if let Some(fd) = proc_self_fd(p) {
                    if spoof_fstat(fd, buf) {
                        return 0;
                    }
                }
            }
        }
        let addr = ORIG_FSTATAT.load(Ordering::Acquire);
        if addr == 0 {
            return -1;
        }
        let orig: FstatatFn = transmute(addr);
        orig(dirfd, path, buf, flags)
    }
}

// Path-existence probes from libwechatnormsg: report ENOENT for module-owned
// paths, but only when the caller is normsg (see `normsg_hides`).

unsafe extern "C" fn my_access(path: *const c_char, mode: c_int) -> c_int {
    unsafe {
        let lr = return_address!();
        if ENABLED.load(Ordering::Acquire)
            && !path.is_null()
            && normsg_hides(lr, CStr::from_ptr(path).to_bytes())
        {
            return -1;
        }
        let addr = ORIG_ACCESS.load(Ordering::Acquire);
        if addr == 0 {
            return -1;
        }
        let orig: AccessFn = transmute(addr);
        orig(path, mode)
    }
}

unsafe extern "C" fn my_faccessat(
    dirfd: c_int,
    path: *const c_char,
    mode: c_int,
    flags: c_int,
) -> c_int {
    unsafe {
        let lr = return_address!();
        if ENABLED.load(Ordering::Acquire)
            && !path.is_null()
            && normsg_hides(lr, CStr::from_ptr(path).to_bytes())
        {
            return -1;
        }
        let addr = ORIG_FACCESSAT.load(Ordering::Acquire);
        if addr == 0 {
            return -1;
        }
        let orig: FaccessatFn = transmute(addr);
        orig(dirfd, path, mode, flags)
    }
}

unsafe extern "C" fn my_stat(path: *const c_char, buf: *mut libc::stat) -> c_int {
    unsafe {
        let lr = return_address!();
        if ENABLED.load(Ordering::Acquire) && !path.is_null() {
            let p = CStr::from_ptr(path).to_bytes();
            if normsg_hides(lr, p) {
                return -1;
            }
            if let Some(fd) = proc_self_fd(p) {
                if spoof_fstat(fd, buf) {
                    return 0;
                }
            }
        }
        let addr = ORIG_STAT.load(Ordering::Acquire);
        if addr == 0 {
            return -1;
        }
        let orig: StatFn = transmute(addr);
        orig(path, buf as *mut c_void)
    }
}

unsafe extern "C" fn my_lstat(path: *const c_char, buf: *mut libc::stat) -> c_int {
    unsafe {
        let lr = return_address!();
        if ENABLED.load(Ordering::Acquire) && !path.is_null() {
            let p = CStr::from_ptr(path).to_bytes();
            if normsg_hides(lr, p) {
                return -1;
            }
            if let Some(fd) = proc_self_fd(p) {
                if spoof_fstat(fd, buf) {
                    return 0;
                }
            }
        }
        let addr = ORIG_LSTAT.load(Ordering::Acquire);
        if addr == 0 {
            return -1;
        }
        let orig: StatFn = transmute(addr);
        orig(path, buf as *mut c_void)
    }
}

/// `linux_dirent64` is: ino(8) off(8) reclen(2) type(1) name(NUL). Keep every
/// record except names that reference the module, and compact in place.
unsafe fn filter_dirents64(buf: *mut c_void, len: usize) -> usize {
    unsafe {
        let bytes = std::slice::from_raw_parts(buf as *const u8, len);
        let mut out: Vec<u8> = Vec::with_capacity(len);
        let mut pos = 0usize;
        while pos + 19 <= len {
            let reclen = u16::from_le_bytes([bytes[pos + 16], bytes[pos + 17]]) as usize;
            if reclen < 19 || pos + reclen > len {
                break;
            }
            let raw_name = &bytes[pos + 19..pos + reclen];
            let name_len = raw_name
                .iter()
                .position(|&b| b == 0)
                .unwrap_or(raw_name.len());
            if !blob_is_hidden(&raw_name[..name_len]) {
                out.extend_from_slice(&bytes[pos..pos + reclen]);
            }
            pos += reclen;
        }
        if out.len() == len {
            return len;
        }
        if out.is_empty() {
            return 0;
        }
        std::ptr::copy_nonoverlapping(out.as_ptr(), buf as *mut u8, out.len());
        out.len()
    }
}

/// `/proc/<pid>/fd/<n>` style links. Only these get target sanitization so
/// ordinary symlink reads (e.g. `/proc/self/exe`) keep their real result.
fn is_proc_fd_link(path: &[u8]) -> bool {
    path.starts_with(b"/proc/") && path.windows(4).any(|w| w == b"/fd/")
}

/// Hide module/framework paths that a `/proc/self/fd/<n>` symlink resolves to.
///
/// `aa` enumerates all fds via lstat + readlinkat (8.0.81: `/proc/self/fd`), and
/// while it currently only compares targets against a fixed needle, future
/// versions may collect them. Rewriting the returned target to `/dev/null`
/// keeps the fd usable while removing module paths from the text WeChat sees.
/// The sanitized procfs memfd paths are already handled by `spoof_readlink`
/// before the original wrapper is called and never reach here.
unsafe fn mask_hidden_readlink_target(buf: *mut c_char, n: ssize_t) -> ssize_t {
    unsafe {
        if n <= 0 || buf.is_null() {
            return n;
        }
        let target = core::slice::from_raw_parts(buf as *const u8, n as usize);
        if blob_is_hidden(target) || is_root_probe_path(target) {
            let repl = b"/dev/null";
            let len = repl.len().min(n as usize);
            core::ptr::copy_nonoverlapping(repl.as_ptr(), buf as *mut u8, len);
            return len as ssize_t;
        }
        n
    }
}

/// libwechatnormsg's direct-svc `readlinkat` wrapper (`+0xba8708`).
unsafe extern "C" fn my_normsg_readlinkat(
    dirfd: c_int,
    path: *const c_char,
    buf: *mut c_char,
    size: size_t,
) -> ssize_t {
    unsafe {
        let mut check_fd_target = false;
        if ENABLED.load(Ordering::Acquire) && dirfd == libc::AT_FDCWD && !path.is_null() {
            let p = CStr::from_ptr(path).to_bytes();
            if blob_is_hidden(p) || is_root_probe_path(p) {
                return deny_hidden() as ssize_t;
            }
            check_fd_target = is_proc_fd_link(p);
            if let Some(n) = spoof_readlink(p, buf, size) {
                return n;
            }
        }
        let addr = ORIG_NORMS_READLINKAT_RAW as usize;
        if addr == 0 {
            return -1;
        }
        let orig: ReadlinkatFn = transmute(addr);
        let ret = orig(dirfd, path, buf, size);
        if check_fd_target && ret > 0 {
            return mask_hidden_readlink_target(buf, ret);
        }
        ret
    }
}

/// libwechatnormsg's direct-svc `fstat` wrapper (`+0xba6b08`).
unsafe extern "C" fn my_normsg_fstat(fd: c_int, buf: *mut libc::stat) -> c_int {
    unsafe {
        if ENABLED.load(Ordering::Acquire) && spoof_fstat(fd, buf) {
            return 0;
        }
        let addr = ORIG_NORMS_FSTAT_RAW as usize;
        if addr == 0 {
            return -1;
        }
        let orig: FstatFn = transmute(addr);
        orig(fd, buf)
    }
}

/// libwechatnormsg's direct-svc `newfstatat` wrapper (`+0xba86f0`).
unsafe extern "C" fn my_normsg_newfstatat(
    dirfd: c_int,
    path: *const c_char,
    buf: *mut libc::stat,
    flags: c_int,
) -> c_int {
    unsafe {
        if ENABLED.load(Ordering::Acquire) && !path.is_null() {
            let p = CStr::from_ptr(path).to_bytes();
            if blob_is_hidden(p) || is_root_probe_path(p) {
                return deny_hidden();
            }
            if p.is_empty() && (flags & AT_EMPTY_PATH) != 0 && spoof_fstat(dirfd, buf) {
                return 0;
            }
            if dirfd == libc::AT_FDCWD {
                if let Some(fd) = proc_self_fd(p) {
                    if spoof_fstat(fd, buf) {
                        return 0;
                    }
                }
            }
        }
        let addr = ORIG_NORMS_NEWFSTATAT_RAW as usize;
        if addr == 0 {
            return -1;
        }
        let orig: FstatatFn = transmute(addr);
        orig(dirfd, path, buf, flags)
    }
}

/// libwechatnormsg's direct-svc `openat` wrapper (`+0xba86c0`).
///
/// The blob check below is this entry point's normsg gate: only the library
/// itself reaches it. Delegating to [`my_openat`] then applies the procfs
/// sanitizer; `my_openat`'s own caller check sees our library as the caller, so
/// it never double-blocks, while hidden paths have already returned here.
unsafe extern "C" fn my_normsg_openat(
    dirfd: c_int,
    path: *const c_char,
    flags: c_int,
    mode: c_int,
) -> c_int {
    unsafe {
        if ENABLED.load(Ordering::Acquire) && !path.is_null() {
            let p = CStr::from_ptr(path).to_bytes();
            if blob_is_hidden(p) || is_root_probe_path(p) || is_foreign_cmdline(p) {
                return deny_hidden();
            }
        }
        my_openat(dirfd, path, flags, mode)
    }
}

/// libwechatnormsg's direct-svc `faccessat` wrapper (`+0xba8660`).
unsafe extern "C" fn my_normsg_faccessat(
    dirfd: c_int,
    path: *const c_char,
    mode: c_int,
    flags: c_int,
) -> c_int {
    unsafe {
        if ENABLED.load(Ordering::Acquire) && !path.is_null() {
            let p = CStr::from_ptr(path).to_bytes();
            if blob_is_hidden(p) || is_root_probe_path(p) {
                return deny_hidden();
            }
        }
        let addr = ORIG_NORMS_FACCESSAT_RAW as usize;
        if addr == 0 {
            return -1;
        }
        let orig: FaccessatFn = transmute(addr);
        orig(dirfd, path, mode, flags)
    }
}

/// Replacement for libwechatnormsg's generic `syscall(number, ...)` wrapper.
/// Only the openat/ptrace cases need sanitizing; everything else passes
/// through to the original wrapper.
unsafe extern "C" fn my_normsg_syscall(
    num: c_long,
    a: c_ulong,
    b: c_ulong,
    c: c_ulong,
    d: c_ulong,
    e: c_ulong,
    f: c_ulong,
) -> c_long {
    unsafe {
        let orig_addr = ORIG_NORMS_SYSCALL_RAW as usize;
        if orig_addr == 0 {
            return -1;
        }
        let orig: SyscallFn = transmute(orig_addr);
        if ENABLED.load(Ordering::Acquire) {
            if num == libc::SYS_openat
                || num == SYS_NEWFSTATAT
                || num == SYS_READLINKAT
                || num == libc::SYS_faccessat
            {
                let path = b as *const c_char;
                if !path.is_null() {
                    let p = CStr::from_ptr(path).to_bytes();
                    if blob_is_hidden(p) || is_root_probe_path(p) || is_foreign_cmdline(p) {
                        return deny_hidden() as c_long;
                    }
                }
            }
            if num == libc::SYS_openat {
                return my_openat(a as c_int, b as *const c_char, c as c_int, d as c_int) as c_long;
            }
            if num == SYS_READLINKAT {
                let path = b as *const c_char;
                if !path.is_null() {
                    let p = CStr::from_ptr(path).to_bytes();
                    if let Some(n) = spoof_readlink(p, c as *mut c_char, d as size_t) {
                        return n as c_long;
                    }
                }
            }
            if num == SYS_FSTAT {
                if spoof_fstat(a as c_int, b as *mut libc::stat) {
                    return 0;
                }
            }
            if num == SYS_FSTATFS {
                if spoof_fstatfs(a as c_int, b as *mut libc::statfs) {
                    return 0;
                }
            }
            if num == SYS_NEWFSTATAT {
                let path = b as *const c_char;
                if !path.is_null() {
                    let p = CStr::from_ptr(path).to_bytes();
                    if p.is_empty()
                        && (d as c_int & AT_EMPTY_PATH) != 0
                        && spoof_fstat(a as c_int, c as *mut libc::stat)
                    {
                        return 0;
                    }
                    if let Some(fd) = proc_self_fd(p) {
                        if spoof_fstat(fd, c as *mut libc::stat) {
                            return 0;
                        }
                    }
                }
            }
            if num == libc::SYS_ptrace && a as i64 == libc::PTRACE_TRACEME as i64 {
                return 0;
            }
            if num == SYS_GETDENTS64 {
                let ret = orig(num, a, b, c, d, e, f);
                if ret > 0 {
                    return filter_dirents64(b as *mut c_void, ret as usize) as c_long;
                }
                return ret;
            }
        }
        orig(num, a, b, c, d, e, f)
    }
}

// `dlopen` / `android_dlopen_ext` are intentionally NOT hooked: bionic derives
// the caller's linker namespace from the return address, so calling the
// original from this library makes every `dlopen` in the process look like a
// `classloader-namespace` call. That broke vendor libs (`libmigl.so`,
// `libmiuiprocessmanager.so`, `libforcedarkimpl.so`) and destabilised EGL.
// Lazy loads are picked up by polling the link map instead.

static NORMS_POLL_STARTED: AtomicBool = AtomicBool::new(false);

/// Poll the link map until `libwechatnormsg.so` appears, then hook its
/// wrappers. Covers loads that happen after `native_init` without touching
/// `dlopen` (see the namespace note above).
#[cfg(target_arch = "aarch64")]
fn start_normsg_poll() {
    if NORMS_OPENAT_HOOKED.load(Ordering::Acquire) {
        return;
    }
    if NORMS_POLL_STARTED.swap(true, Ordering::AcqRel) {
        return;
    }
    std::thread::spawn(|| unsafe {
        // 300 × 200 ms = 60 s; normsg normally shows up within a few seconds.
        for _ in 0..300 {
            if NORMS_OPENAT_HOOKED.load(Ordering::Acquire)
                || NORMS_VERSION_MISMATCH.load(Ordering::Acquire)
            {
                break;
            }
            let base = find_normsg_base();
            if base != 0 {
                logi!("anti-detect: normsg appeared, base={:#x}", base);
                install_normsg_wrapper_hooks(base);
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(200));
        }
        NORMS_POLL_STARTED.store(false, Ordering::Release);
    });
}

// ─────────────────────────────────────────────────────────────────────────────
// Install / uninstall
// ─────────────────────────────────────────────────────────────────────────────

unsafe fn hook_one(
    sym: &CStr,
    replace: *mut c_void,
    backup: &AtomicUsize,
    stubs: &mut Vec<usize>,
) {
    unsafe {
        let target = libc::dlsym(RTLD_DEFAULT, sym.as_ptr());
        if target.is_null() {
            logw!("anti-detect: symbol not found: {:?}", sym);
            return;
        }
        // Hand ShadowHook our static slot directly: it stores the trampoline
        // before switching the entry over, so a thread that lands in the
        // replacement mid-install never reads a null `orig`.
        let stub = shadowhook_hook_sym_addr(
            target,
            replace,
            backup.as_ptr() as *mut *mut c_void,
        );
        if stub.is_null() {
            let errno = shadowhook_get_errno();
            // bionic implements `open` and `open64` (and similar pairs) as the
            // same function, so the second hook lands on an address that is
            // already redirected; the first replacement covers both names.
            if errno == SHADOWHOOK_ERRNO_HOOK_UNIQUE_DUP {
                logi!("anti-detect: {:?} already hooked at the same address", sym);
                return;
            }
            logw!("anti-detect: shadowhook failed for {:?} (errno {})", sym, errno);
            return;
        }
        stubs.push(stub as usize);
    }
}

/// Store the module tokens (package name, data dir, …) to hide.
fn set_module_tokens(tokens: Vec<Vec<u8>>) {
    if let Ok(mut guard) = MODULE_TOKENS.lock() {
        *guard = tokens;
    }
}

/// 由 Java 层直接调用：写入要隐藏的 token 并立刻安装钩子。
///
/// 存在的意义是「一次生效」：flag 文件只在 `native_init`（早于任何 Java 代码）
/// 被读取，用户首次安装/升级模块的那次启动读不到 flag。Java 侧在功能启动时
/// 调这里，就能在当次启动补齐安装，不必等下次重启微信。
pub fn enable_from_java(tokens: Vec<Vec<u8>>) -> bool {
    set_module_tokens(tokens);
    install_hooks()
}

/// 由 Java 层直接调用：运行期关闭。
///
/// 不卸载 ShadowHook 的 trampoline（卸载有并发风险），只关总开关 —— 所有替换
/// 函数在 `ENABLED == false` 时都会原样尾调原始实现，效果等同未安装。
pub fn disable_from_java() {
    ENABLED.store(false, Ordering::Release);
    logi!("anti-detect: disabled at runtime");
}

// ─────────────────────────────────────────────────────────────────────────────
// GetWCProbeAPI: replace the returned vtable
//
// libwechatnormsg exports GetWCProbeAPI(ctx), which returns a pointer to a
// three-slot table, or NULL when its own env probe (sub_1C63C) reports a hit:
//
//   vtable[0] = 0x37840  -> returns 0x13270001
//   vtable[1] = 0x3784C  -> command dispatcher (cmd in w1, 32-byte out buffer)
//   vtable[2] = 0x590DA4 -> third handler
//
// The native consumers (libwechatmm / libMMProtocalJni / libwechatpaynetwork)
// call vtable[1]. Returning NULL is the "detected" branch, so do not use it as
// a block. When the original table is available it is returned untouched:
// runtime tracing showed genuine 32-byte hex payloads (cmd=10072/25188/4687,
// ret=0, len=32) on this device, so zeroing them would be an abnormal value and
// break consumers. The synthetic table is only a fallback for the NULL branch.
// ─────────────────────────────────────────────────────────────────────────────

static ORIG_GET_WC_PROBE_API: AtomicUsize = AtomicUsize::new(0);
static mut ORIG_GET_WC_PROBE_API_RAW: *mut c_void = ptr::null_mut();
static mut PROBE_VTABLE: [usize; 3] = [0; 3];

type GetWCProbeApiFn = unsafe extern "C" fn(ctx: *mut c_void) -> *mut c_void;

unsafe extern "C" fn probe_version_stub() -> u32 {
    0x1327_0001
}

/// Fallback dispatcher, used only when the library itself returned NULL (its
/// environment probe took the "detected" branch). Hand the caller a table that
/// still answers, with empty payloads, instead of NULL.
unsafe extern "C" fn probe_dispatch_stub(
    _env: *mut c_void,
    _cmd: i32,
    _a3: i32,
    _a4: i32,
    buf: *mut u8,
    len: usize,
    _a7: *mut c_void,
) -> i32 {
    unsafe {
        if !buf.is_null() && len > 0 && len <= 4096 {
            core::ptr::write_bytes(buf, 0, len);
        }
        0
    }
}

unsafe extern "C" fn probe_other_stub(
    _env: *mut c_void,
    _cmd: i32,
    _a3: i32,
    _a4: i32,
    _buf: *mut u8,
    _len: usize,
    _a7: *mut c_void,
) -> i32 {
    0
}

unsafe extern "C" fn my_get_wc_probe_api(ctx: *mut c_void) -> *mut c_void {
    unsafe {
        let orig_addr = ORIG_GET_WC_PROBE_API.load(Ordering::Acquire);
        if orig_addr == 0 {
            return ptr::null_mut();
        }
        let orig: GetWCProbeApiFn = transmute(orig_addr);

        if !ENABLED.load(Ordering::Acquire) {
            return orig(ctx);
        }

        let orig_vtable = orig(ctx) as *const usize;
        if !orig_vtable.is_null() {
            // Normal path: the probe accepted the environment. Return its own
            // table untouched — payloads are genuine clean-environment values.
            return orig_vtable as *mut c_void;
        }

        // Original took the detection-hit path. Still hand out a valid table:
        // version stays compatible, dispatcher returns empty payloads.
        let vtable = &raw mut PROBE_VTABLE;
        (*vtable)[0] = probe_version_stub as *const () as usize;
        (*vtable)[1] = probe_dispatch_stub as *const () as usize;
        (*vtable)[2] = probe_other_stub as *const () as usize;
        vtable as *mut c_void
    }
}

/// Find `GetWCProbeAPI` if `libwechatnormsg.so` is already loaded. The
/// `shadowhook_hook_sym_name_callback` path covers lazy loads; this covers the
/// case where the library was mapped before `native_init` ran.
#[cfg(target_arch = "aarch64")]
unsafe fn find_normsg_probe_addr() -> usize {
    unsafe {
        const RTLD_NOLOAD: c_int = 0x00004;
        let handle = libc::dlopen(
            c"libwechatnormsg.so".as_ptr(),
            libc::RTLD_NOW | RTLD_NOLOAD,
        );
        if !handle.is_null() {
            let sym = libc::dlsym(handle, c"GetWCProbeAPI".as_ptr());
            libc::dlclose(handle);
            if !sym.is_null() {
                return sym as usize;
            }
        }
        libc::dlsym(RTLD_DEFAULT, c"GetWCProbeAPI".as_ptr()) as usize
    }
}

/// `libwechatnormsg.so` 的实际映射信息，来自 `dl_iterate_phdr`。
///
/// 不同微信版本的 normsg 体积不同（8.0.79 的 PT_LOAD 只到 `+0xb3b058`，而
/// 8.0.80/3220 到 `+0xc74208`）。硬编码 wrapper 偏移前必须先确认目标地址仍在
/// 可执行 PT_LOAD 内，否则在 8.0.79 上读取 `base + 0xba86c0` 会直接落入未映射区。
#[cfg(target_arch = "aarch64")]
#[derive(Clone, Copy)]
struct NormsgImage {
    base: usize,
    /// 所有 PT_LOAD 的最高地址，用作 `NORMS_LIMIT` / `pc_is_normsg` 的边界。
    end: usize,
    /// 可执行 PT_LOAD 的起止地址。
    exec_start: usize,
    exec_end: usize,
}

/// 扫描 link map，返回 `libwechatnormsg.so` 的 base 与映射边界。
#[cfg(target_arch = "aarch64")]
unsafe fn find_normsg_image() -> Option<NormsgImage> {
    unsafe extern "C" fn cb(
        info: *mut libc::dl_phdr_info,
        _size: size_t,
        data: *mut c_void,
    ) -> c_int {
        unsafe {
            if info.is_null() || (*info).dlpi_name.is_null() || data.is_null() {
                return 0;
            }
            let name = CStr::from_ptr((*info).dlpi_name).to_bytes();
            if !name.ends_with(b"libwechatnormsg.so") {
                return 0;
            }
            let base = (*info).dlpi_addr as usize;
            let mut end = base;
            let mut exec_start = 0usize;
            let mut exec_end = 0usize;
            let phdr = (*info).dlpi_phdr;
            for i in 0..(*info).dlpi_phnum as usize {
                let ph = &*phdr.add(i);
                // PT_LOAD = 1, PF_X = 1 (ELF64).
                if ph.p_type != 1 {
                    continue;
                }
                let seg_start = base.wrapping_add(ph.p_vaddr as usize);
                let seg_end = seg_start.wrapping_add(ph.p_memsz as usize);
                if seg_end > end {
                    end = seg_end;
                }
                if (ph.p_flags & 1) != 0 {
                    if exec_start == 0 || seg_start < exec_start {
                        exec_start = seg_start;
                    }
                    if seg_end > exec_end {
                        exec_end = seg_end;
                    }
                }
            }
            if exec_start != 0 && exec_end > exec_start {
                *(data as *mut Option<NormsgImage>) = Some(NormsgImage {
                    base,
                    end,
                    exec_start,
                    exec_end,
                });
                return 1;
            }
            0
        }
    }

    unsafe {
        let orig: DlIterFn = transmute(ORIG_DL_ITER.load(Ordering::Acquire));
        if (orig as usize) == 0 {
            return None;
        }
        let mut image: Option<NormsgImage> = None;
        orig(
            Some(cb),
            &mut image as *mut Option<NormsgImage> as *mut c_void,
        );
        image
    }
}

/// Scan the link map for `libwechatnormsg.so` and return its load base.
///
/// `dlopen(..., RTLD_NOLOAD)` by short name can miss the library when WeChat
/// loaded it from a full APK path (or into another linker namespace), and
/// `dlsym(RTLD_DEFAULT, ...)` misses it because `System.loadLibrary` uses
/// `RTLD_LOCAL`. Walking the phdr list sees every mapped object regardless.
#[cfg(target_arch = "aarch64")]
unsafe fn find_normsg_base() -> usize {
    unsafe { find_normsg_image().map(|image| image.base).unwrap_or(0) }
}

/// Hook `libwechatnormsg`'s private `openat` wrapper (the one that executes
/// `svc #0` directly) and route it through [`my_openat`]. This is what makes
/// the procfs sanitizer cover the direct-syscall path; the libc `openat` hook
/// alone never sees it.
#[cfg(target_arch = "aarch64")]
unsafe fn install_normsg_openat_hook(probe_sym_addr: usize) {
    unsafe {
        if probe_sym_addr == 0 {
            return;
        }
        // Prefer the phdr base. Only when that is unavailable fall back to
        // subtracting a known GetWCProbeAPI offset — try every layout and keep
        // the one that lands on an ELF header, otherwise a wrong offset would
        // point into random memory on another build.
        let base = match find_normsg_base() {
            0 => {
                let mut resolved = 0usize;
                for layout in NORMS_LAYOUTS {
                    let candidate = probe_sym_addr.wrapping_sub(layout.probe_api);
                    if is_elf_base(candidate) {
                        resolved = candidate;
                        break;
                    }
                }
                if resolved == 0 {
                    logw!("anti-detect: normsg base unresolved from GetWCProbeAPI symbol, skip wrapper hooks");
                    return;
                }
                resolved
            }
            value => value,
        };
        install_normsg_wrapper_hooks(base);
    }
}

/// Hook one of libwechatnormsg's private wrappers at `base + off`.
#[cfg(target_arch = "aarch64")]
unsafe fn hook_normsg_wrapper(
    base: usize,
    off: usize,
    name: &str,
    replace: *mut c_void,
    backup: *mut *mut c_void,
) -> bool {
    unsafe {
        let target = (base + off) as *mut c_void;
        let stub = shadowhook_hook_func_addr(target, replace, backup);
        if stub.is_null() {
            logw!(
                "anti-detect: normsg {} wrapper hook failed (errno {})",
                name,
                shadowhook_get_errno()
            );
            false
        } else {
            logi!(
                "anti-detect: normsg {} wrapper hooked at {:#x}",
                name,
                target as usize
            );
            true
        }
    }
}

/// `movz x8, #imm` encoding, used to verify a wrapper's first instruction
/// before hooking `base + off` on a possibly different WeChat build.
#[cfg(target_arch = "aarch64")]
const fn movz_x8(imm: u16) -> u32 {
    0xD280_0008 | ((imm as u32) << 5)
}

/// `mov x8, x0` encoding used by the generic syscall wrapper.
#[cfg(target_arch = "aarch64")]
const MOV_X8_X0: u32 = 0xAA00_03E8;

/// Read the first instruction of a hard-coded wrapper offset only when it is
/// inside normsg's executable PT_LOAD. Missing mapping means a different
/// WeChat/normsg build, not an address to dereference.
#[cfg(target_arch = "aarch64")]
unsafe fn wrapper_first_word(image: NormsgImage, off: usize) -> Option<u32> {
    unsafe {
        let addr = image.base.checked_add(off)?;
        let end = addr.checked_add(4)?;
        if addr < image.exec_start || end > image.exec_end {
            return None;
        }
        Some((addr as *const u32).read_unaligned())
    }
}

/// `\x7fELF` little-endian; guards against a bad base derived from a
/// mismatched symbol offset before reading wrapper bytes.
#[cfg(target_arch = "aarch64")]
unsafe fn is_elf_base(base: usize) -> bool {
    base != 0 && unsafe { (base as *const u32).read_unaligned() } == 0x464C_457F
}

/// Install every wrapper hook from the library base (used when the symbol is
/// not resolvable, e.g. a `RTLD_LOCAL` load from a full APK path).
///
/// 8.0.80 国内 3220 arm64 的偏移不能盲挂：先用每个 wrapper 的首条指令
/// 校验版本，不匹配就跳过并记 W，避免在其它 8.0.80 构建上改写错误的函数入口。
#[cfg(target_arch = "aarch64")]
unsafe fn install_normsg_wrapper_hooks(base_hint: usize) {
    unsafe {
        let image = match find_normsg_image() {
            Some(image) => image,
            None => {
                NORMS_VERSION_MISMATCH.store(true, Ordering::Release);
                logw!("anti-detect: normsg image bounds unavailable, skip wrapper hooks");
                return;
            }
        };
        let base = image.base;
        if base_hint != 0 && base_hint != base {
            logi!(
                "anti-detect: normsg base corrected {:#x} -> {:#x}",
                base_hint,
                base
            );
        }
        if !is_elf_base(base) {
            NORMS_VERSION_MISMATCH.store(true, Ordering::Release);
            logw!(
                "anti-detect: normsg base {:#x} is not ELF, skip wrapper hooks",
                base
            );
            return;
        }
        NORMS_BASE.store(base, Ordering::Release);
        NORMS_LIMIT.store(image.end, Ordering::Release);

        // `openat` is the primary read path. Pick the layout whose openat
        // wrapper starts with `movz x8, #0x38`; unknown builds (other WeChat
        // versions) degrade cleanly instead of touching unmapped memory or
        // hooking a wrong function entry.
        let Some(layout) = NORMS_LAYOUTS
            .iter()
            .find(|l| wrapper_first_word(image, l.openat) == Some(movz_x8(0x38)))
        else {
            NORMS_VERSION_MISMATCH.store(true, Ordering::Release);
            logw!(
                "anti-detect: normsg layout unknown at base {:#x} (image end {:#x}), skip wrapper hooks",
                base,
                image.end
            );
            return;
        };
        logi!("anti-detect: normsg layout {} picked", layout.name);
        if NORMS_OPENAT_HOOKED.swap(true, Ordering::AcqRel) {
            return;
        }

        if !hook_normsg_wrapper(
            base,
            layout.openat,
            "openat",
            my_normsg_openat as *mut c_void,
            &raw mut ORIG_NORMS_OPENAT_RAW,
        ) {
            NORMS_OPENAT_HOOKED.store(false, Ordering::Release);
        }

        // Generic `syscall(number, ...)` wrapper: covers call sites that don't use
        // the dedicated openat wrapper.
        match wrapper_first_word(image, layout.syscall) {
            Some(word) if word == MOV_X8_X0 => {
                hook_normsg_wrapper(
                    base,
                    layout.syscall,
                    "syscall",
                    my_normsg_syscall as *mut c_void,
                    &raw mut ORIG_NORMS_SYSCALL_RAW,
                );
            }
            Some(_) => logw!("anti-detect: normsg syscall wrapper mismatch, skip"),
            None => logw!("anti-detect: normsg syscall offset outside image, skip"),
        }
        // `readlinkat("/proc/self/fd/<n>")` on a sanitized memfd: report the
        // original procfs path instead of `/memfd:wk`.
        match wrapper_first_word(image, layout.readlinkat) {
            Some(word) if word == movz_x8(0x4e) => {
                hook_normsg_wrapper(
                    base,
                    layout.readlinkat,
                    "readlinkat",
                    my_normsg_readlinkat as *mut c_void,
                    &raw mut ORIG_NORMS_READLINKAT_RAW,
                );
            }
            Some(_) => logw!("anti-detect: normsg readlinkat wrapper mismatch, skip"),
            None => logw!("anti-detect: normsg readlinkat offset outside image, skip"),
        }
        // `fstat(fd)` on a sanitized memfd: return the original procfs stat.
        match wrapper_first_word(image, layout.fstat) {
            Some(word) if word == movz_x8(0x50) => {
                hook_normsg_wrapper(
                    base,
                    layout.fstat,
                    "fstat",
                    my_normsg_fstat as *mut c_void,
                    &raw mut ORIG_NORMS_FSTAT_RAW,
                );
            }
            Some(_) => logw!("anti-detect: normsg fstat wrapper mismatch, skip"),
            None => logw!("anti-detect: normsg fstat offset outside image, skip"),
        }
        // `newfstatat("/proc/self/fd/<n>")` on a sanitized memfd.
        match wrapper_first_word(image, layout.newfstatat) {
            Some(word) if word == movz_x8(0x4f) => {
                hook_normsg_wrapper(
                    base,
                    layout.newfstatat,
                    "newfstatat",
                    my_normsg_newfstatat as *mut c_void,
                    &raw mut ORIG_NORMS_NEWFSTATAT_RAW,
                );
            }
            Some(_) => logw!("anti-detect: normsg newfstatat wrapper mismatch, skip"),
            None => logw!("anti-detect: normsg newfstatat offset outside image, skip"),
        }
        // Module-path existence probes from normsg: return ENOENT.
        match wrapper_first_word(image, layout.faccessat) {
            Some(word) if word == movz_x8(0x30) => {
                hook_normsg_wrapper(
                    base,
                    layout.faccessat,
                    "faccessat",
                    my_normsg_faccessat as *mut c_void,
                    &raw mut ORIG_NORMS_FACCESSAT_RAW,
                );
            }
            Some(_) => logw!("anti-detect: normsg faccessat wrapper mismatch, skip"),
            None => logw!("anti-detect: normsg faccessat offset outside image, skip"),
        }
    }
}

unsafe extern "C" fn probe_hooked_callback(
    error_number: c_int,
    _lib_name: *const c_char,
    _sym_name: *const c_char,
    sym_addr: *mut c_void,
    _new_addr: *mut c_void,
    orig_addr: *mut c_void,
    _arg: *mut c_void,
) {
    unsafe {
        if error_number == 0 {
            ORIG_GET_WC_PROBE_API.store(orig_addr as usize, Ordering::Release);
            logi!("anti-detect: GetWCProbeAPI hooked");
            // Do not install the wrapper hook from inside ShadowHook's callback
            // (it may hold its own lock). A short-lived thread keeps the callback
            // return path clean and still runs before the Java-triggered probes.
            #[cfg(target_arch = "aarch64")]
            {
                let probe = sym_addr as usize;
                std::thread::spawn(move || unsafe {
                    install_normsg_openat_hook(probe);
                });
            }
        } else {
            logw!("anti-detect: GetWCProbeAPI hook failed (errno {error_number})");
        }
    }
}

/// Register the GetWCProbeAPI hook. Uses the callback form so it also works
/// when libwechatnormsg has not been loaded yet (it is loaded lazily by
/// WeChat's own consumers, not at process start).
unsafe fn install_probe_hook() -> bool {
    unsafe {
        let stub = shadowhook_hook_sym_name_callback(
            c"libwechatnormsg.so".as_ptr(),
            c"GetWCProbeAPI".as_ptr(),
            my_get_wc_probe_api as *mut c_void,
            &raw mut ORIG_GET_WC_PROBE_API_RAW,
            Some(probe_hooked_callback),
            ptr::null_mut(),
        );
        if stub.is_null() {
            let errno = shadowhook_get_errno();
            logw!("anti-detect: GetWCProbeAPI schedule failed (errno {errno})");
            return false;
        }
        logi!("anti-detect: GetWCProbeAPI hook scheduled");
        true
    }
}

/// Install the anti-detection hooks (idempotent). Returns false if the native
/// hook primitive was never handed to us by the framework.
fn install_hooks() -> bool {
    let mut st = match STATE.lock() {
        Ok(s) => s,
        Err(_) => return false,
    };

    if st.installed {
        ENABLED.store(true, Ordering::Release);
        #[cfg(target_arch = "aarch64")]
        start_normsg_poll();
        return true;
    }

    unsafe {
        let init_errno = shadowhook_init(SHADOWHOOK_MODE_UNIQUE, false);
        if init_errno != 0 {
            loge!("anti-detect: shadowhook init failed (errno {init_errno})");
            return false;
        }

        hook_one(
            c"openat",
            my_openat as *mut c_void,
            &ORIG_OPENAT,
            &mut st.stubs,
        );
        hook_one(c"open", my_open as *mut c_void, &ORIG_OPEN, &mut st.stubs);
        hook_one(
            c"open64",
            my_open64 as *mut c_void,
            &ORIG_OPEN64,
            &mut st.stubs,
        );
        hook_one(
            c"__open_2",
            my_open2 as *mut c_void,
            &ORIG_OPEN2,
            &mut st.stubs,
        );
        hook_one(
            c"__openat_2",
            my_openat2 as *mut c_void,
            &ORIG_OPENAT2,
            &mut st.stubs,
        );
        hook_one(
            c"__system_property_get",
            my_prop_get as *mut c_void,
            &ORIG_PROP_GET,
            &mut st.stubs,
        );
        hook_one(
            c"__system_property_find",
            my_prop_find as *mut c_void,
            &ORIG_PROP_FIND,
            &mut st.stubs,
        );
        hook_one(
            c"dl_iterate_phdr",
            my_dl_iterate_phdr as *mut c_void,
            &ORIG_DL_ITER,
            &mut st.stubs,
        );
        hook_one(
            c"ptrace",
            my_ptrace as *mut c_void,
            &ORIG_PTRACE,
            &mut st.stubs,
        );
        hook_one(
            c"syscall",
            my_syscall as *mut c_void,
            &ORIG_SYSCALL,
            &mut st.stubs,
        );
        hook_one(
            c"readlinkat",
            my_readlinkat as *mut c_void,
            &ORIG_READLINKAT,
            &mut st.stubs,
        );
        hook_one(
            c"readlink",
            my_readlink as *mut c_void,
            &ORIG_READLINK,
            &mut st.stubs,
        );
        hook_one(
            c"fstat",
            my_fstat as *mut c_void,
            &ORIG_FSTAT,
            &mut st.stubs,
        );
        hook_one(
            c"fstatfs",
            my_fstatfs as *mut c_void,
            &ORIG_FSTATFS,
            &mut st.stubs,
        );
        hook_one(
            c"fstatat",
            my_fstatat as *mut c_void,
            &ORIG_FSTATAT,
            &mut st.stubs,
        );
        hook_one(
            c"access",
            my_access as *mut c_void,
            &ORIG_ACCESS,
            &mut st.stubs,
        );
        hook_one(
            c"faccessat",
            my_faccessat as *mut c_void,
            &ORIG_FACCESSAT,
            &mut st.stubs,
        );
        hook_one(
            c"stat",
            my_stat as *mut c_void,
            &ORIG_STAT,
            &mut st.stubs,
        );
        hook_one(
            c"lstat",
            my_lstat as *mut c_void,
            &ORIG_LSTAT,
            &mut st.stubs,
        );
        // Enable before scheduling the GetWCProbeAPI hook: its callback spawns
        // the wrapper installer, and my_openat requires ORIG_OPENAT (set above)
        // plus ENABLED.
        ENABLED.store(true, Ordering::Release);
        install_probe_hook();

        // If the library was already mapped before native_init ran, the
        // symbol-callback path may never fire. Hook it directly now.
        #[cfg(target_arch = "aarch64")]
        {
            let probe = find_normsg_probe_addr();
            if probe != 0 {
                logi!("anti-detect: normsg already loaded, probe={:#x}", probe);
                install_normsg_openat_hook(probe);
            } else {
                // Symbol lookup fails when WeChat loaded the library from its
                // full APK path with RTLD_LOCAL. Fall back to the phdr base.
                let base = find_normsg_base();
                if base != 0 {
                    logi!("anti-detect: normsg already loaded, base={:#x}", base);
                    install_normsg_wrapper_hooks(base);
                }
            }
            // Covers a lazy load that happens after this point.
            start_normsg_poll();
        }
    }

    st.installed = true;
    ENABLED.store(true, Ordering::Release);
    logi!("anti-detect: hooks installed ({} symbols)", st.stubs.len());
    true
}

// ─────────────────────────────────────────────────────────────────────────────
// Flag file
// ─────────────────────────────────────────────────────────────────────────────

/// Path of the on-disk flag that the Java feature writes to request the hooks.
///
/// `KnownPaths.moduleData` moved from `cache/wxastore` to `files/wxastore`;
/// data-layout v2 moved the flag into `files/wxastore/state/n.flag`.
///
/// Try the new location first, then the legacy files/root and cache
/// locations, so an old `n.flag` still works after an in-place upgrade.
fn flag_file_path() -> Option<std::path::PathBuf> {
    let pkg = current_package_name()?;
    let base = std::path::Path::new("/storage/emulated/0/Android/data").join(&pkg);
    let state = base
        .join("files")
        .join("wxastore")
        .join("state")
        .join("n.flag");
    if state.exists() {
        return Some(state);
    }
    let files = base.join("files").join("wxastore").join("n.flag");
    if files.exists() {
        return Some(files);
    }
    Some(base.join("cache").join("wxastore").join("n.flag"))
}

/// Best-effort recovery of the host package name from `/proc/self/cmdline`
/// (Android sets argv[0] to the process/package name).
fn current_package_name() -> Option<String> {
    let raw = std::fs::read("/proc/self/cmdline").ok()?;
    let end = raw.iter().position(|&b| b == 0).unwrap_or(raw.len());
    let name = std::str::from_utf8(&raw[..end]).ok()?;
    // Strip any `:process` suffix so we key off the base package.
    let base = name.split(':').next().unwrap_or(name);
    if base.is_empty() {
        None
    } else {
        Some(base.to_string())
    }
}

/// Read the flag file. Returns `Some(tokens)` when present. Each non-empty
/// line is one token the native layer must hide (module pkg, data dir, …).
fn read_flag_tokens() -> Option<Vec<Vec<u8>>> {
    let path = flag_file_path()?;
    let data = std::fs::read(&path).ok()?;
    let tokens: Vec<Vec<u8>> = data
        .split(|&b| b == b'\n')
        .map(|line| {
            let s = line.strip_suffix(b"\r").unwrap_or(line);
            s.to_vec()
        })
        .filter(|t| !t.is_empty())
        .collect();
    Some(tokens)
}

// ─────────────────────────────────────────────────────────────────────────────
// LSPosed native-API entry point
// ─────────────────────────────────────────────────────────────────────────────

/// 所有 hook 的安装入口之一：模块原生库被框架加载时自动调用。
///
/// 统一防检测是内置常驻功能，所以这里不再等 flag：库一加载就安装，
/// 由 Kotlin 侧在 `ModuleLoader.init`（早于 Application）触发。
/// flag 只作为兼容路径提供动态 token；为空/不存在时使用静态 KEYWORDS。
/// Java 层 `NativeAntiDetection.nativeEnable` 仍可在运行期刷新 token。
///
/// The `entries` argument is no longer used: hooking goes through ShadowHook,
/// which is compiled into this library, instead of the framework's lsplant
/// based `hook_func` (which cannot hook non-ART symbols).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn native_init(_entries: *const NativeAPIEntries) -> NativeOnModuleLoaded {
    // 统一防检测是内置常驻功能，不再依赖磁盘 flag 才安装：
    // native 库在 ModuleLoader 早期加载时就把钩子装好，避免等到
    // Application.onCreate 之后才覆盖 WeChat 的第一次扫描。
    //
    // flag 仍可提供动态 token（旧版本/兼容路径）；为空或不存在时，
    // 静态 KEYWORDS 已覆盖模块包名、APK/data/lib 路径等主要特征。
    let tokens = read_flag_tokens().unwrap_or_default();
    logi!(
        "anti-detect: native_init installing hooks ({} token(s))",
        tokens.len()
    );
    set_module_tokens(tokens);
    install_hooks();

    logi!("native hook initialized");
    None
}
