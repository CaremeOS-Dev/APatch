//! Load a kernel module (.ko) without the kernel's strict version/symbol check.
//!
//! Undefined symbols of the module are resolved against `/proc/kallsyms` and the
//! module is then loaded via the `init_module(2)` syscall. This is a direct port
//! of KernelSU's `ksuinit::load_module`, letting a prebuilt `kernelpatch.ko` be
//! loaded on a stock kernel for jailbreak mode. The manual relocation bypasses
//! both the per-symbol modversions (CRC) check and the vermagic check (the kernel
//! skips the vermagic comparison when the module carries a `__versions` section).

use anyhow::{Context, Result};
use goblin::elf::{Elf, section_header, sym::Sym};
use libc::c_long;
use scroll::{Pwrite, ctx::SizeWith};
use std::collections::HashMap;
use std::ffi::{CStr, CString};
use std::fs;
use std::io::{BufRead, BufReader};
use std::path::Path;

/// Temporarily set `kptr_restrict` to 1 so `/proc/kallsyms` exposes addresses.
struct KptrRestrict(String);

impl KptrRestrict {
    fn new() -> Result<Self> {
        let path = "/proc/sys/kernel/kptr_restrict";
        let value = fs::read_to_string(path).context("read kptr_restrict failed")?;
        fs::write(path, "1").context("write kptr_restrict failed")?;
        Ok(KptrRestrict(value))
    }
}

impl Drop for KptrRestrict {
    fn drop(&mut self) {
        let _ = fs::write("/proc/sys/kernel/kptr_restrict", self.0.as_bytes());
    }
}

fn kernel_symbols() -> Result<Vec<(String, u64)>> {
    let _kptr = KptrRestrict::new()?;
    let file =
        BufReader::new(fs::File::open("/proc/kallsyms").context("open /proc/kallsyms failed")?);

    let mut symbols = Vec::new();
    for line in file.lines() {
        let line = line?;
        let mut splits = line.split_whitespace();
        let Some(addr) = splits.next().and_then(|a| u64::from_str_radix(a, 16).ok()) else {
            continue;
        };
        let _ty = splits.next();
        let Some(symbol) = splits.next() else {
            continue;
        };
        // Stop reading as soon as we hit module symbols.
        if splits.next().is_some() {
            break;
        }
        let symbol = symbol
            .find('$')
            .or_else(|| symbol.find(".llvm."))
            .map(|pos| &symbol[..pos])
            .unwrap_or(symbol);
        symbols.push((symbol.to_owned(), addr));
    }
    Ok(symbols)
}

/// Relocate undefined symbols in an ELF module buffer with `/proc/kallsyms`, then
/// load it via the `init_module` syscall. Ported from KernelSU's `ksuinit`.
pub fn load_module(data: &[u8], params: &CStr) -> Result<()> {
    let mut buffer = data.to_vec();
    let elf = Elf::parse(&buffer).context("parse ELF failed")?;
    let ctx = *elf.syms.ctx();

    let mut unresolved: HashMap<String, (Sym, usize)> = HashMap::new();
    for (index, sym) in elf.syms.iter().enumerate() {
        if index == 0 {
            continue;
        }
        if sym.st_shndx != section_header::SHN_UNDEF as usize {
            continue;
        }
        let Some(name) = elf.strtab.get_at(sym.st_name) else {
            continue;
        };
        let offset = elf.syms.offset() + index * Sym::size_with(elf.syms.ctx());
        unresolved.insert(name.to_owned(), (sym, offset));
    }

    if !unresolved.is_empty() {
        for (symbol, addr) in kernel_symbols()? {
            if let Some((mut sym, offset)) = unresolved.remove(&symbol) {
                sym.st_shndx = section_header::SHN_ABS as usize;
                sym.st_value = addr;
                buffer.pwrite_with(sym, offset, ctx)?;
            }
            if unresolved.is_empty() {
                break;
            }
        }
    }

    for name in unresolved.keys() {
        log::warn!("cannot find kernel symbol: {name}");
    }

    let ret = unsafe {
        libc::syscall(
            libc::SYS_init_module,
            buffer.as_ptr(),
            buffer.len(),
            params.as_ptr(),
        )
    };
    if ret != 0 {
        return Err(std::io::Error::last_os_error()).context("init_module failed");
    }
    Ok(())
}

/* finit_module(2) takes flags, but neither of the two "ignore" flags can help on
 * these kernels and both actively break loading -- that is worth spelling out
 * because it cost a debug cycle:
 *
 *   MODULE_INIT_IGNORE_VERMAGIC    -> check_modinfo() treats the module as having
 *                                     no vermagic and calls try_to_force_load().
 *   MODULE_INIT_IGNORE_MODVERSIONS -> pretends there is no __versions section, so
 *                                     check_version() takes its versindex == 0 path,
 *                                     which is also try_to_force_load().
 *
 * try_to_force_load() is compiled to `return -ENOEXEC;` when CONFIG_MODULE_FORCE_LOAD
 * is off, and it is off on both Z11 and Z12 (their images do not even contain the
 * "force loading module" string). So passing either flag guarantees "Exec format
 * error"; the module must instead carry a real __versions section (see
 * z11-lkm/kp_arm32_mod.c) and match vermagic exactly, with flags == 0. */
const MODULE_INIT_FLAGS: c_long = 0;

#[cfg(target_arch = "arm")]
const SYS_FINIT_MODULE: c_long = 379;
#[cfg(target_arch = "aarch64")]
const SYS_FINIT_MODULE: c_long = 273;
#[cfg(target_arch = "x86_64")]
const SYS_FINIT_MODULE: c_long = 313;

#[cfg(target_arch = "arm")]
const SYS_MEMFD_CREATE: c_long = 385;
#[cfg(target_arch = "aarch64")]
const SYS_MEMFD_CREATE: c_long = 279;
#[cfg(target_arch = "x86_64")]
const SYS_MEMFD_CREATE: c_long = 319;

/// Load an already-relocated module buffer through finit_module().
///
/// The buffer is handed over through a memfd: no file has to be written anywhere,
/// which keeps this working under SELinux policies that would deny writing a .ko,
/// and finit_module() reads it back with kernel_read().
fn load_module_fd(data: &[u8], params: &CStr) -> Result<()> {
    let name = CString::new("kpinsmod").unwrap();
    let fd = unsafe { libc::syscall(SYS_MEMFD_CREATE, name.as_ptr(), 0 as c_long) } as i32;
    if fd < 0 {
        return Err(std::io::Error::last_os_error()).context("memfd_create failed");
    }

    let mut written = 0usize;
    while written < data.len() {
        let n = unsafe {
            libc::write(
                fd,
                data[written..].as_ptr() as *const libc::c_void,
                data.len() - written,
            )
        };
        if n <= 0 {
            let e = std::io::Error::last_os_error();
            unsafe { libc::close(fd) };
            return Err(e).context("write to memfd failed");
        }
        written += n as usize;
    }

    let ret = unsafe { libc::syscall(SYS_FINIT_MODULE, fd, params.as_ptr(), MODULE_INIT_FLAGS) };
    let err = std::io::Error::last_os_error();
    unsafe { libc::close(fd) };

    if ret != 0 {
        return Err(err).context("finit_module failed");
    }
    Ok(())
}

/// Reads what the kernel logged while an operation ran, by opening /dev/kmsg and
/// seeking to the end first.
///
/// This exists because the XTC firmware ships a /system/bin/dmesg stub that refuses
/// to run ("not allow directly. Pls ask 'XTC-Company'"), which leaves module load
/// failures with nothing but an errno. /dev/kmsg itself is still readable by root,
/// so apd can show the kernel's own words -- for a rejected module that is the
/// difference between "Exec format error" and "version magic ... should be ...".
struct KmsgTail {
    fd: i32,
}

impl KmsgTail {
    fn open() -> Option<Self> {
        let path = CString::new("/dev/kmsg").ok()?;
        let fd = unsafe {
            libc::open(
                path.as_ptr(),
                libc::O_RDONLY | libc::O_NONBLOCK | libc::O_CLOEXEC,
            )
        };
        if fd < 0 {
            return None;
        }
        // Skip everything that is already in the ring buffer: only the messages the
        // upcoming call produces are interesting.
        unsafe { libc::lseek(fd, 0, libc::SEEK_END) };
        Some(Self { fd })
    }

    /// Drain the records written since open(). Each read returns one record whose
    /// text follows the "prio,seq,usec,flags;" prefix.
    fn drain(&self) -> Vec<String> {
        let mut out = Vec::new();
        let mut buf = [0u8; 4096];
        loop {
            let n = unsafe { libc::read(self.fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len() - 1) };
            if n <= 0 {
                break;
            }
            let raw = &buf[..n as usize];
            let text = match raw.iter().position(|&b| b == b';') {
                Some(pos) => &raw[pos + 1..],
                None => raw,
            };
            let line = String::from_utf8_lossy(text).trim_end().to_string();
            if !line.is_empty() {
                out.push(line);
            }
        }
        out
    }
}

impl Drop for KmsgTail {
    fn drop(&mut self) {
        unsafe { libc::close(self.fd) };
    }
}

/// Print kernel messages produced by `f`, prefixed so they are distinguishable from
/// apd's own output.
fn with_kmsg<F, T>(label: &str, f: F) -> T
where
    F: FnOnce() -> T,
{
    let tail = KmsgTail::open();
    let result = f();
    if let Some(tail) = tail {
        let lines = tail.drain();
        if lines.is_empty() {
            println!("[kmsg] (nothing logged by the kernel)");
        } else {
            println!("[kmsg] kernel messages during {label}:");
            for line in lines.iter().take(40) {
                println!("[kmsg] {line}");
            }
        }
    } else {
        println!("[kmsg] /dev/kmsg not readable, no kernel log available");
    }
    result
}

/// `apd ksym-check <module>` - report which of a module's undefined symbols this
/// kernel actually has, without loading anything.
///
/// Why this exists: a module with an unresolvable symbol fails init_module with
/// "Unknown symbol <name>", and that name only appears in the kernel log -- which on
/// this device is a stub. Checking the symbol names against /proc/kallsyms first turns
/// a failed load into a list of exactly what is missing, and it is read-only, so it is
/// safe to run before anything is installed.
pub fn ksym_check(module: &Path) -> Result<()> {
    let module = module
        .canonicalize()
        .with_context(|| format!("resolve module path failed: {}", module.display()))?;
    let data = fs::read(&module).with_context(|| format!("read module failed: {}", module.display()))?;
    let elf = Elf::parse(&data).context("parse ELF failed")?;

    let mut wanted: Vec<String> = Vec::new();
    for (index, sym) in elf.syms.iter().enumerate() {
        if index == 0 || sym.st_shndx != section_header::SHN_UNDEF as usize {
            continue;
        }
        if let Some(name) = elf.strtab.get_at(sym.st_name) {
            wanted.push(name.to_owned());
        }
    }
    wanted.sort();
    wanted.dedup();

    println!(
        "{}: {} undefined symbols",
        module.display(),
        wanted.len()
    );
    if wanted.is_empty() {
        return Ok(());
    }

    let kernel = kernel_symbols().context("read /proc/kallsyms failed")?;
    let have: std::collections::HashSet<&str> = kernel.iter().map(|(n, _)| n.as_str()).collect();
    println!("kernel exposes {} symbols", have.len());

    let mut missing = Vec::new();
    for name in &wanted {
        if !have.contains(name.as_str()) {
            missing.push(name.clone());
        }
    }

    if missing.is_empty() {
        println!("all {} symbols present: the module can be relocated and loaded", wanted.len());
        return Ok(());
    }

    println!(
        "MISSING {} / {} symbols -- init_module would fail with \"Unknown symbol\":",
        missing.len(),
        wanted.len()
    );
    for name in &missing {
        println!("  {name}");
    }
    anyhow::bail!("{} unresolvable symbol(s)", missing.len())
}

/// `apd insmod <module> [params...]` - load a kernel module without version check.
pub fn insmod(module: &Path, params: &[String]) -> Result<()> {
    let module = module
        .canonicalize()
        .with_context(|| format!("resolve module path failed: {}", module.display()))?;
    let module_data =
        fs::read(&module).with_context(|| format!("read module failed: {}", module.display()))?;
    let cparams = CString::new(params.join(" ")).context("invalid module parameters")?;

    // finit_module through a memfd, flags 0. Fall back to init_module when the
    // kernel does not implement finit_module at all (ENOSYS); anything else is
    // reported with its errno, because on a device where dmesg is locked down the
    // errno is the only diagnostic the caller gets.
    //
    // The kernel's own message for the failed load is captured either way.
    let attempt = with_kmsg("finit_module", || load_module_fd(&module_data, &cparams));
    match attempt {
        Ok(()) => {
            println!("Loaded kernel module: {} (finit_module)", module.display());
            return Ok(());
        }
        Err(e) => {
            let unsupported = e
                .downcast_ref::<std::io::Error>()
                .map(|io| matches!(io.raw_os_error(), Some(libc::ENOSYS)))
                .unwrap_or(false);
            if !unsupported {
                return Err(e).with_context(|| format!("load module failed: {}", module.display()));
            }
            log::warn!("finit_module unavailable ({e:#}), falling back to init_module");
        }
    }

    load_module(&module_data, &cparams)
        .with_context(|| format!("load module failed: {}", module.display()))?;
    println!("Loaded kernel module: {}", module.display());
    Ok(())
}
