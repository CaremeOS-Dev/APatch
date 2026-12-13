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

/* finit_module(2) takes flags, and the kernel honours two of them:
 * MODULE_INIT_IGNORE_MODVERSIONS and MODULE_INIT_IGNORE_VERMAGIC. They exist for
 * exactly this case -- a module built outside the kernel's own kbuild, so it has no
 * __versions section and no way to know the right vermagic.
 *
 * This matters because the XTC kernels are CONFIG_MODVERSIONS=y with
 * CONFIG_MODULE_FORCE_LOAD=n: without those flags, check_version() falls through to
 * try_to_force_load(), which returns -ENOEXEC when FORCE_LOAD is off. That is the
 * "Exec format error (os error 8)" apd reports on a module whose ELF is perfectly
 * valid. */
const MODULE_INIT_IGNORE_MODVERSIONS: c_long = 1;
const MODULE_INIT_IGNORE_VERMAGIC: c_long = 2;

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

/// Load an already-relocated module buffer through finit_module() with both
/// ignore flags, so neither MODVERSIONS nor vermagic has to match.
///
/// The buffer is handed over through a memfd: no file has to be written anywhere,
/// which keeps this working under SELinux policies that would deny the write, and
/// finit_module() reads it back with kernel_read().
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

    let flags = MODULE_INIT_IGNORE_MODVERSIONS | MODULE_INIT_IGNORE_VERMAGIC;
    let ret = unsafe { libc::syscall(SYS_FINIT_MODULE, fd, params.as_ptr(), flags) };
    let err = std::io::Error::last_os_error();
    unsafe { libc::close(fd) };

    if ret != 0 {
        return Err(err).context("finit_module failed");
    }
    Ok(())
}

/// `apd insmod <module> [params...]` - load a kernel module without version check.
pub fn insmod(module: &Path, params: &[String]) -> Result<()> {
    let module = module
        .canonicalize()
        .with_context(|| format!("resolve module path failed: {}", module.display()))?;
    let module_data =
        fs::read(&module).with_context(|| format!("read module failed: {}", module.display()))?;
    let cparams = CString::new(params.join(" ")).context("invalid module parameters")?;

    // Preferred: finit_module with the ignore flags. Fall back to the classic
    // init_module path only when the kernel does not know those flags (ENOSYS /
    // EINVAL from an older kernel), and report both errors if both fail -- on a
    // device where `dmesg` is locked down, the errno is the only diagnostic the
    // caller gets.
    match load_module_fd(&module_data, &cparams) {
        Ok(()) => {
            println!("Loaded kernel module: {} (finit_module, ignoring vermagic/modversions)", module.display());
            return Ok(());
        }
        Err(e) => {
            let unsupported = e
                .downcast_ref::<std::io::Error>()
                .map(|io| matches!(io.raw_os_error(), Some(libc::ENOSYS) | Some(libc::EINVAL)))
                .unwrap_or(false);
            if !unsupported {
                return Err(e).with_context(|| format!("load module failed: {}", module.display()));
            }
            log::warn!("finit_module flags unsupported ({e:#}), falling back to init_module");
        }
    }

    load_module(&module_data, &cparams)
        .with_context(|| format!("load module failed: {}", module.display()))?;
    println!("Loaded kernel module: {}", module.display());
    Ok(())
}
