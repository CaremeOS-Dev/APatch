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

/// Parse /proc/kallsyms into (name, address) pairs, temporarily relaxing
/// `kptr_restrict` so addresses are visible.
fn kernel_symbols() -> Result<Vec<(String, u64)>> {
    let _kptr = KptrRestrict::new()?;
    parse_kallsyms(true)
}

/// Just the symbol names, without touching `kptr_restrict`.
///
/// ksym-check only needs names, and it advertises itself as read-only; writing a
/// sysctl would make that a lie and would add a failure mode (the write can be denied
/// by SELinux) to a check that is supposed to be safe and always available. With
/// kptr_restrict set the addresses in the file read as zeros, which does not matter
/// when the question is "does this name exist".
fn kernel_symbol_names() -> Result<Vec<String>> {
    Ok(parse_kallsyms(false)?.into_iter().map(|(n, _)| n).collect())
}

fn parse_kallsyms(want_addresses: bool) -> Result<Vec<(String, u64)>> {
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
        symbols.push((symbol.to_owned(), if want_addresses { addr } else { 0 }));
    }
    Ok(symbols)
}

/// Rewrite every undefined symbol in the module buffer to an absolute address taken from
/// `/proc/kallsyms`, returning the names that could not be resolved.
///
/// This is what makes a module with non-exported kernel symbols loadable at all: the
/// kernel only resolves undefined symbols against its export table (__ksymtab), so
/// anything not exported would be rejected with "Unknown symbol <name>". After the rewrite
/// there are no undefined symbols left for the kernel to resolve.
///
/// It lives in its own function because *both* loader paths need it. They did not, once:
/// the finit_module path wrote the raw file to the memfd, so a module whose only
/// unresolvable symbols were non-exported failed with "Unknown symbol" while the
/// init_module path (which had the rewrite inline) would have worked. The bootstrap
/// module, which references only printk, loaded fine and hid the bug.
fn relocate_undefined_symbols(buffer: &mut [u8]) -> Result<Vec<String>> {
    let elf = Elf::parse(buffer).context("parse ELF failed")?;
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

    if unresolved.is_empty() {
        return Ok(Vec::new());
    }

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

    let left: Vec<String> = unresolved.keys().cloned().collect();
    for name in &left {
        log::warn!("cannot find kernel symbol: {name}");
    }
    Ok(left)
}

/// Relocate undefined symbols in an ELF module buffer with `/proc/kallsyms`, then
/// load it via the `init_module` syscall. Ported from KernelSU's `ksuinit`.
pub fn load_module(data: &[u8], params: &CStr) -> Result<()> {
    let mut buffer = data.to_vec();
    let _unresolved = relocate_undefined_symbols(&mut buffer)?;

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

/// Load a module through finit_module(), relocating its undefined symbols first.
///
/// The buffer is handed over through a memfd: no file has to be written anywhere,
/// which keeps this working under SELinux policies that would deny writing a .ko,
/// and finit_module() reads it back with kernel_read().
fn load_module_fd(data: &[u8], params: &CStr) -> Result<()> {
    // RELOCATE BEFORE WRITING. The kernel resolves undefined symbols only against its
    // export table, so a module that references a non-exported symbol (kallsyms_lookup_name,
    // find_get_task_by_vpid, ...) is rejected with "Unknown symbol" unless those symbols
    // have been rewritten to absolute addresses here. This path originally wrote the raw
    // file, and the error it produced on the device was exactly that message -- for two
    // symbols /proc/kallsyms did have.
    let mut buffer = data.to_vec();
    let unresolved = relocate_undefined_symbols(&mut buffer)?;
    if !unresolved.is_empty() {
        // Not fatal on its own: the kernel will reject the load and name them, which is a
        // clearer error than anything produced here. Logging the count keeps the two cases
        // apart in the output ("all rewritten" vs "some left").
        log::warn!(
            "{} symbol(s) not found in /proc/kallsyms; the kernel will report them",
            unresolved.len()
        );
    }

    let name = CString::new("kpinsmod").unwrap();
    let fd = unsafe { libc::syscall(SYS_MEMFD_CREATE, name.as_ptr(), 0 as c_long) } as i32;
    if fd < 0 {
        return Err(std::io::Error::last_os_error()).context("memfd_create failed");
    }

    let mut written = 0usize;
    while written < buffer.len() {
        let n = unsafe {
            libc::write(
                fd,
                buffer[written..].as_ptr() as *const libc::c_void,
                buffer.len() - written,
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

/// Fallback list, used only when the .ko does not carry a `.kp_symnames` section.
///
/// The authoritative list lives in the KernelPatch repo
/// (port/z12-lkm/kp_symnames.c) and is emitted into the module, because the names are
/// facts about that code: a new kp_resolve_symbol("X") call has to be accompanied by an
/// entry there, and keeping the table in this repository would guarantee it drifts.
/// This copy exists for older modules built before the section was added.
const LKM_RUNTIME_SYMBOLS_FALLBACK: &[(&str, SymKind)] = &[
    ("sys_call_table", SymKind::Required),
    ("set_memory_rw", SymKind::Required),
    ("module_alloc", SymKind::Required),
    ("set_memory_ro", SymKind::Optional),
    ("set_memory_x", SymKind::Optional),
    ("set_memory_nx", SymKind::Optional),
    ("patch_text", SymKind::Optional),
    ("module_memfree", SymKind::Optional),
    ("flush_icache_all", SymKind::Optional),
    ("_stext", SymKind::Optional),
    ("_etext", SymKind::Optional),
    ("init_mm", SymKind::Optional),
    ("kallsyms_on_each_symbol", SymKind::Optional),
    ("getname_flags", SymKind::Optional),
    ("__original_getname_flags", SymKind::Optional),
    ("getname_kernel", SymKind::Optional),
    ("putname", SymKind::Optional),
    ("dentry_path_raw", SymKind::Optional),
    ("security_path_rename", SymKind::Optional),
    ("security_inode_rename", SymKind::Optional),
    ("__arm64_sys_openat", SymKind::Arm64Only),
    ("__cfi_slowpath", SymKind::Arm64Only),
    ("__cfi_slowpath_diag", SymKind::Arm64Only),
    ("report_cfi_failure", SymKind::Arm64Only),
    ("find_check_fn", SymKind::Arm64Only),
    ("execmem_alloc", SymKind::Arm64Only),
    ("execmem_free", SymKind::Arm64Only),
    ("selinux_blob_sizes", SymKind::Arm64Only),
];

#[derive(Clone, Copy, PartialEq)]
enum SymKind {
    Required,
    Optional,
    Arm64Only,
}

/// Read the `.kp_symnames` section out of a module: NUL-separated "<kind>:<name>" entries.
/// Returns None when the section is absent (older build).
fn read_symnames_section(elf: &Elf, data: &[u8]) -> Option<Vec<(String, SymKind)>> {
    for (index, sh) in elf.section_headers.iter().enumerate() {
        let name = elf.shdr_strtab.get_at(sh.sh_name)?;
        if name != ".kp_symnames" {
            continue;
        }
        let start = sh.sh_offset as usize;
        let end = start.checked_add(sh.sh_size as usize)?;
        if end > data.len() {
            return None;
        }
        let mut out = Vec::new();
        for entry in data[start..end].split(|&b| b == 0) {
            if entry.is_empty() {
                continue;
            }
            let text = String::from_utf8_lossy(entry);
            let (kind, name) = text.split_once(':')?;
            let kind = match kind {
                "R" => SymKind::Required,
                "O" => SymKind::Optional,
                "A" => SymKind::Arm64Only,
                _ => SymKind::Optional,
            };
            out.push((name.to_owned(), kind));
        }
        let _ = index;
        return if out.is_empty() { None } else { Some(out) };
    }
    None
}


/// `apd ksym-check <module>` - report which of a module's undefined symbols this
/// kernel actually has, without loading anything.
///
/// Why this exists: a module with an unresolvable symbol fails init_module with
/// "Unknown symbol <name>", and that name only appears in the kernel log -- which on
/// this device is a stub. Checking the symbol names against /proc/kallsyms first turns
/// a failed load into a list of exactly what is missing, and it is read-only, so it is
/// safe to run before anything is installed.
///
/// It also checks the symbols the LKM looks up *at runtime*, which are invisible to an
/// ELF-level check but decide whether init gets past its first steps.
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

    let names = kernel_symbol_names().context("read /proc/kallsyms failed")?;
    let have: std::collections::HashSet<&str> = names.iter().map(|n| n.as_str()).collect();
    println!(
        "{}: {} undefined symbols in the ELF, {} symbols in this kernel's kallsyms",
        module.display(),
        wanted.len(),
        have.len()
    );

    let mut missing = Vec::new();
    for name in &wanted {
        if !have.contains(name.as_str()) {
            missing.push(name.clone());
        }
    }

    if missing.is_empty() {
        println!("  load-time symbols : all {} present", wanted.len());
    } else {
        println!(
            "  load-time MISSING : {} of {} -- init_module would fail with \"Unknown symbol\"",
            missing.len(),
            wanted.len()
        );
        for name in &missing {
            println!("      {name}");
        }
    }

    let runtime_list: Vec<(String, SymKind)> = match read_symnames_section(&elf, &data) {
        Some(list) => {
            println!();
            println!("runtime-resolved symbols (from the module's .kp_symnames section):");
            list
        }
        None => {
            println!();
            println!("runtime-resolved symbols (built-in list; module has no .kp_symnames):");
            LKM_RUNTIME_SYMBOLS_FALLBACK
                .iter()
                .map(|(n, k)| ((*n).to_owned(), *k))
                .collect()
        }
    };
    let mut required_missing = 0usize;
    for (name, kind) in &runtime_list {
        let present = have.contains(name.as_str());
        let mark = match (*kind, present) {
            (SymKind::Required, true) => "ok      ",
            (SymKind::Required, false) => {
                required_missing += 1;
                "MISSING "
            }
            (SymKind::Optional, true) => "ok      ",
            (SymKind::Optional, false) => "absent  ",
            (SymKind::Arm64Only, true) => "present ",
            (SymKind::Arm64Only, false) => "n/a     ",
        };
        let tag = match *kind {
            SymKind::Required => "required",
            SymKind::Optional => "optional",
            SymKind::Arm64Only => "arm64",
        };
        println!("    {mark} {name:<28} {tag}");
    }

    println!();
    if !missing.is_empty() {
        anyhow::bail!(
            "{} symbol(s) would block the load; fix those before running any insmod",
            missing.len()
        );
    }
    if required_missing > 0 {
        anyhow::bail!(
            "{required_missing} required runtime symbol(s) missing: init would fail, but the \
             module would still LOAD (the failure is in kernelpatch_init, not in the loader)"
        );
    }
    println!("everything needed is present: the module can load and init has its symbols");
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
