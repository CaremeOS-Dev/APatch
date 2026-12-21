//! Paths and setup for the executables apd needs (`busybox`, `resetprop`, `magiskpolicy`).
//!
//! busybox is what runs module installers and every module/boot script (ash standalone
//! mode), so it must exist before any of that can run. It is normally placed at
//! `/data/adb/ap/bin/busybox` by the manager's install step. On the XTC Z11/Z12 ROMs the
//! vendor restricts toybox and its `cp` refuses some destination paths, so that copy can
//! silently fail and `apd module install` used to die with
//!
//!     Error: binary missing
//!     Caused by: No such file or directory (os error 2)
//!
//! To be independent of both toybox and the app having run its install step, the binary is
//! now also looked up in the APK itself: the manager ships busybox as
//! `jniLibs/libbusybox.so`, which Android extracts to the app's `nativeLibraryDir`, and apd
//! can seed `/data/adb/ap/bin/busybox` from there with a plain file copy (no `cp` process).

use anyhow::{Context, Result};
use const_format::concatcp;
use log::{info, warn};
use std::path::PathBuf;

use crate::defs::{self, BINARY_DIR};
use crate::utils;

pub const RESETPROP_PATH: &str = concatcp!(BINARY_DIR, "resetprop");
pub const BUSYBOX_PATH: &str = concatcp!(BINARY_DIR, "busybox");
pub const MAGISKPOLICY_PATH: &str = concatcp!(BINARY_DIR, "magiskpolicy");

/// File names the manager APK uses for its bundled executables (jniLibs are shipped as
/// `lib*.so` so the installer extracts them with the executable bit set).
const BUNDLED_BUSYBOX: &str = "libbusybox.so";
const BUNDLED_APD: &str = "libapd.so";

/// Directories that hold one installed package each, in the layouts Android has used:
///   Android 11+: /data/app/~~<random>/<pkg>-<random>/lib/<abi>/
///   Android 10-: /data/app/<pkg>-<random>/lib/<abi>/
fn package_dirs() -> Vec<PathBuf> {
    let mut pkgs = Vec::new();
    let mut roots = vec![PathBuf::from("/data/app")];
    if let Ok(expand) = std::fs::read_dir("/mnt/expand") {
        for entry in expand.flatten() {
            roots.push(entry.path().join("app"));
        }
    }
    for root in roots {
        let Ok(entries) = std::fs::read_dir(&root) else {
            continue;
        };
        for entry in entries.flatten() {
            let top = entry.path();
            if !top.is_dir() {
                continue;
            }
            if top.join("lib").is_dir() {
                pkgs.push(top);
                continue;
            }
            if let Ok(children) = std::fs::read_dir(&top) {
                for child in children.flatten() {
                    let pkg = child.path();
                    if pkg.join("lib").is_dir() {
                        pkgs.push(pkg);
                    }
                }
            }
        }
    }
    pkgs
}

/// The manager APK's bundled busybox as extracted by the package installer.
fn find_bundled_busybox() -> Option<PathBuf> {
    let abis: [&str; 2] = if cfg!(target_pointer_width = "64") {
        ["arm64", "arm"]
    } else {
        ["arm", "arm64"]
    };
    for pkg in package_dirs() {
        for abi in abis {
            let libdir = pkg.join("lib").join(abi);
            // Only trust a directory that ships libapd.so next to libbusybox.so: that is
            // an APatch manager, not some other app that happens to bundle busybox.
            if !libdir.join(BUNDLED_APD).is_file() {
                continue;
            }
            let bb = libdir.join(BUNDLED_BUSYBOX);
            if bb.is_file() {
                info!("found bundled busybox at {}", bb.display());
                return Some(bb);
            }
        }
    }
    None
}

/// Locate a usable busybox without modifying the filesystem.
pub fn find_busybox() -> Option<PathBuf> {
    let primary = PathBuf::from(BUSYBOX_PATH);
    if primary.is_file() {
        return Some(primary);
    }
    for var in ["APD_BUSYBOX", "APATCH_BUSYBOX"] {
        if let Ok(value) = std::env::var(var) {
            let path = PathBuf::from(value);
            if path.is_file() {
                return Some(path);
            }
        }
    }
    find_bundled_busybox()
}

/// Make sure an executable busybox is available and return the path to run.
///
/// When `/data/adb/ap/bin/busybox` is missing this seeds it from the manager APK's
/// `libbusybox.so` with `std::fs::copy`, so it works even where the vendor's `cp` is
/// restricted or the app's own install step never ran.
pub fn ensure_busybox() -> Result<PathBuf> {
    utils::ensure_dir_exists(BINARY_DIR)
        .with_context(|| format!("Failed to create {BINARY_DIR}"))?;

    let found = find_busybox().with_context(|| {
        format!(
            "busybox not found: {BUSYBOX_PATH} is missing and no bundled {BUNDLED_BUSYBOX} \
             was found under /data/app (install the manager APK, or set APD_BUSYBOX=<path>)"
        )
    })?;

    let primary = PathBuf::from(BUSYBOX_PATH);
    let path = if found == primary {
        primary
    } else {
        // Remove any stale file or dangling symlink first so the copy cannot follow an
        // old target.
        let _ = std::fs::remove_file(&primary);
        match std::fs::copy(&found, &primary) {
            Ok(_) => {
                info!("seeded {BUSYBOX_PATH} from bundled {}", found.display());
                primary
            }
            Err(e) => {
                warn!(
                    "could not copy {} to {BUSYBOX_PATH}: {e}; running it in place",
                    found.display()
                );
                found
            }
        }
    };

    utils::ensure_binary(&path).with_context(|| format!("cannot chmod +x {}", path.display()))?;
    Ok(path)
}

/// Resolved busybox for running module scripts and commands.
pub fn busybox() -> Result<PathBuf> {
    ensure_busybox()
}

pub fn ensure_binaries() -> Result<()> {
    ensure_busybox()?;

    // The resetprop/magiskpolicy multicall entries are symlinks back to this binary. Use
    // the real exe path instead of assuming /data/adb/apd, so the same setup also works
    // when apd was started from another location (e.g. /data/local/tmp while bringing a
    // device up).
    let exe = std::env::current_exe()
        .ok()
        .and_then(|p| p.canonicalize().ok())
        .unwrap_or_else(|| PathBuf::from(defs::DAEMON_PATH));

    for link in [RESETPROP_PATH, MAGISKPOLICY_PATH] {
        let _ = std::fs::remove_file(link);
        std::os::unix::fs::symlink(&exe, link)
            .with_context(|| format!("symlink {link} -> {}", exe.display()))?;
    }

    Ok(())
}
