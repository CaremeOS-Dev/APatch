use crate::{defs, event, insmod, late_load, lua, magica, module, module_config, su_prompt, supercall, utils};
#[cfg(target_os = "android")]
use android_logger::Config;
use anyhow::{Context, Result};
use clap::Parser;
#[cfg(target_os = "android")]
use log::LevelFilter;
use std::path::PathBuf;

/// APatch cli
#[derive(Parser, Debug)]
#[command(author, version = defs::VERSION_CODE, about, long_about = None)]
struct Args {
    #[arg(
        short,
        long,
        value_name = "KEY",
        help = "Super key for authentication root"
    )]
    superkey: Option<String>,
    #[command(subcommand)]
    command: Commands,
}

#[derive(clap::Subcommand, Debug)]
enum Commands {
    /// Manage APatch modules
    Module {
        #[command(subcommand)]
        command: Module,
    },

    /// Trigger `post-fs-data` event
    PostFsData,

    /// Trigger `service` event
    Services,

    /// Trigger `boot-complete` event
    BootCompleted,

    /// Start uid listener for synchronizing root list
    UidListener,

    /// Load a kernel module (.ko) without version check (jailbreak mode)
    Insmod {
        /// kernel module path
        module: PathBuf,
        /// module load parameters (e.g. key=val key2=val2)
        #[arg(trailing_var_arg = true, allow_hyphen_values = true, num_args = 0..)]
        params: Vec<String>,
    },

    /// Take root through the supercall channel and report the uid before/after
    /// (jailbreak bring-up: proves the module can grant root on its own, with no
    /// reliance on the su binary or on any inline hook)
    SuTest {
        /// superkey the kernel was built with (the LKM authorises by uid, but the
        /// protocol still carries a key)
        #[arg(long, default_value = "x")]
        key: String,
        /// command to run once root is held; defaults to printing the uid
        #[arg(long)]
        exec: Option<String>,
    },

    /// Check that the KernelPatch supercall channel answers (jailbreak bring-up)
    KpHello {
        /// superkey the kernel was built with
        #[arg(long)]
        key: String,
        /// uid to issue the call as: the kernel authorises by uid, so this has to be
        /// the manager app's uid, not root
        #[arg(long)]
        uid: Option<u32>,
        /// manager package; its uid is looked up in /data/system/packages.list when
        /// --uid is omitted
        #[arg(long)]
        package: Option<String>,
    },

    /// Report which of a module's undefined symbols this kernel lacks (read-only)
    KsymCheck {
        /// kernel module path
        module: PathBuf,
    },

    /// Emulate system reboot (keep runtime-loaded modules active)
    SoftReboot,

    /// Jailbreak mode: load the KernelPatch module for this kernel and apply Magisk policy
    LateLoad {
        /// kernel module path (auto-detects KMI if omitted)
        #[arg(long)]
        module: Option<PathBuf>,
        /// kernel KMI (e.g. android14-5.15), auto-detected if omitted
        #[arg(long)]
        kmi: Option<String>,
        /// enable adb-root escalation on this tcp port, then run late-load via adb shell
        #[arg(long)]
        magica: Option<u16>,
        /// restore adb properties after a magica jailbreak (used by the adb shell step)
        #[arg(long)]
        post_magica: bool,
        /// manager package name to restart after a successful jailbreak
        #[arg(long)]
        package_name: Option<String>,
    },

    /// Resetprop - Magisk-compatible system property tool
    #[command(disable_help_flag = true)]
    Resetprop {
        /// Arguments passed to resetprop
        #[arg(trailing_var_arg = true, allow_hyphen_values = true, num_args = 0..)]
        args: Vec<String>,
    },

    /// MagiskPolicy - SELinux Policy Patch Tool
    Sepolicy(crate::sepolicy::Args),

    /// Watch kernel su prompt requests and start the manager's confirmation activity
    ///
    /// Kept in the daemon rather than the app: this process is root, so `am start`
    /// is not subject to the background-activity restrictions that make a
    /// foreground-service launch unreliable (and it is what Magisk's magiskd does).
    SuPrompt {
        /// manager package name; <package>.su.SuPromptActivity is started
        #[arg(long)]
        package: String,
        /// uid of the manager app.
        ///
        /// `am start` must run as that uid: the activity is not exported, so a
        /// launch from this daemon's own uid (0) is refused by ActivityManager
        /// with "Permission Denial ... not exported". Running as the app's uid
        /// makes it a same-uid start, which is allowed, and keeps the activity
        /// unexported so no other app can pop a confirmation for a pid of its
        /// choosing.
        #[arg(long)]
        uid: Option<u32>,
        /// polling interval in milliseconds
        #[arg(long, default_value_t = 300)]
        interval: u64,
    },
}

#[derive(clap::Subcommand, Debug)]
enum Module {
    /// Install module <ZIP>
    Install {
        /// module zip file path
        zip: String,
    },

    /// Uninstall module <id>
    Uninstall {
        /// module id
        id: String,
    },

    /// UudoUninstall module <id>
    UndoUninstall {
        /// module id
        id: String,
    },

    /// enable module <id>
    Enable {
        /// module id
        id: String,
    },

    /// disable module <id>
    Disable {
        // module id
        id: String,
    },

    /// run action for module <id>
    Action {
        // module id
        id: String,
    },
    /// module lua runner
    Lua {
        // module id
        id: String,
        // lua function
        function: String,
    },
    /// list all modules
    List,

    /// manage module configuration
    Config {
        /// target internal module name (resolved as internal.<name>)
        #[arg(long)]
        internal: Option<String>,
        #[command(subcommand)]
        command: ModuleConfigCmd,
    },
}

#[derive(clap::Subcommand, Debug)]
enum ModuleConfigCmd {
    /// Get a config value
    Get {
        /// config key
        key: String,
    },

    /// Set a config value
    Set {
        /// config key
        key: String,
        /// config value (omit to read from stdin)
        value: Option<String>,
        /// read value from stdin (default if value not provided)
        #[arg(long)]
        stdin: bool,
        /// use temporary config (cleared on reboot)
        #[arg(short, long)]
        temp: bool,
    },

    /// List all config entries
    List,

    /// Delete a config entry
    Delete {
        /// config key
        key: String,
        /// delete from temporary config
        #[arg(short, long)]
        temp: bool,
    },

    /// Clear all config entries
    Clear {
        /// clear temporary config
        #[arg(short, long)]
        temp: bool,
    },
}

#[derive(clap::Subcommand, Debug)]
enum Sepolicy {
    /// Check if sepolicy statement is supported/valid
    Check {
        /// sepolicy statements
        sepolicy: String,
    },
}

pub fn run() -> Result<()> {
    #[cfg(target_os = "android")]
    android_logger::init_once(
        Config::default()
            .with_max_level(LevelFilter::Trace) // limit log level
            .with_tag("APatchD")
            .with_filter(
                android_logger::FilterBuilder::new()
                    .filter_level(LevelFilter::Trace)
                    .filter_module("notify", LevelFilter::Warn)
                    .build(),
            ),
    );

    #[cfg(not(target_os = "android"))]
    env_logger::init();

    // the kernel executes su with argv[0] = "/system/bin/kp" or "/system/bin/su" or "su" or "kp" and replace it with us
    let arg0 = std::env::args().next().unwrap_or_default();
    if arg0.ends_with("kp") || arg0.ends_with("su") {
        return crate::apd::root_shell();
    }
    if arg0.ends_with("resetprop") {
        let all_args: Vec<String> = std::env::args().collect();
        crate::resetprop::resetprop_main(&all_args)
    }
    if arg0.ends_with("magiskpolicy") {
        let all_args: Vec<String> = std::env::args().collect();
        crate::sepolicy::policy_main(&all_args)
    }

    let cli = Args::parse();

    log::info!("command: {:?}", cli.command);

    if let Some(ref _superkey) = cli.superkey {
        supercall::privilege_apd_profile(&cli.superkey);
    }

    let result = match cli.command {
        Commands::PostFsData => event::on_post_data_fs(cli.superkey),

        Commands::BootCompleted => event::on_boot_completed(cli.superkey),

        Commands::UidListener => event::start_uid_listener(),

        Commands::Insmod { module, params } => insmod::insmod(&module, &params),
    Commands::SuTest { key, exec } => supercall::su_test(&key, exec.as_deref()),
    Commands::KpHello { key, uid, package } => supercall::kp_hello(&key, uid, package.as_deref()),
    Commands::KsymCheck { module } => insmod::ksym_check(&module),

        Commands::SoftReboot => event::soft_reboot(cli.superkey),

        Commands::SuPrompt { package, uid, interval } => {
            su_prompt::run(cli.superkey, &package, uid, interval)
        }

        Commands::LateLoad {
            module,
            kmi,
            magica,
            post_magica,
            package_name,
        } => {
            if let Some(port) = magica {
                return magica::run(port, &module, &kmi, &package_name);
            }
            let result = late_load::run(module, kmi, package_name);
            if post_magica && let Err(e) = magica::disable_adb_root() {
                log::error!("disable adb root failed: {e:#}");
            }
            result
        }

        Commands::Module { command } => {
            #[cfg(any(target_os = "linux", target_os = "android"))]
            {
                utils::switch_mnt_ns(1)?;
            }
            match command {
                Module::Install { zip } => module::install_module(&zip),
                Module::Uninstall { id } => module::uninstall_module(&id),
                Module::UndoUninstall { id } => module::undo_uninstall_module(&id),
                Module::Action { id } => module::run_action(&id),
                Module::Lua { id, function } => {
                    lua::run_lua(&id, &function, false, true).map_err(|e| anyhow::anyhow!("{}", e))
                }
                Module::Enable { id } => module::enable_module(&id),
                Module::Disable { id } => module::disable_module(&id),
                Module::List => module::list_modules(),
                Module::Config { internal, command } => {
                    let module_id = match internal {
                        Some(internal_name) => format!("internal.{internal_name}"),
                        None => std::env::var("AP_MODULE").map_err(|_| {
                            anyhow::anyhow!(
                                "This command must be run in the context of a module or passed --internal <name>"
                            )
                        })?,
                    };

                    match command {
                        ModuleConfigCmd::Get { key } => {
                            // Use merge_configs to respect priority (temp overrides persist)
                            let config = module_config::merge_configs(&module_id)?;
                            match config.get(&key) {
                                Some(value) => {
                                    println!("{value}");
                                    Ok(())
                                }
                                None => anyhow::bail!("Key '{key}' not found"),
                            }
                        }
                        ModuleConfigCmd::Set {
                            key,
                            value,
                            stdin,
                            temp,
                        } => {
                            // Validate key at CLI layer for better user experience
                            module_config::validate_config_key(&key)?;

                            // Read value from stdin or argument
                            let value_str = match value {
                                Some(v) if !stdin => v,
                                _ => {
                                    // Read from stdin
                                    use std::io::Read;
                                    let mut buffer = String::new();
                                    std::io::stdin()
                                        .read_to_string(&mut buffer)
                                        .context("Failed to read from stdin")?;
                                    buffer
                                }
                            };

                            // Validate value
                            module_config::validate_config_value(&value_str)?;

                            let config_type = if temp {
                                module_config::ConfigType::Temp
                            } else {
                                module_config::ConfigType::Persist
                            };
                            module_config::set_config_value(
                                &module_id,
                                &key,
                                &value_str,
                                config_type,
                            )
                        }
                        ModuleConfigCmd::List => {
                            let config = module_config::merge_configs(&module_id)?;
                            if config.is_empty() {
                                println!("No config entries found");
                            } else {
                                for (key, value) in config {
                                    println!("{key}={value}");
                                }
                            }
                            Ok(())
                        }
                        ModuleConfigCmd::Delete { key, temp } => {
                            let config_type = if temp {
                                module_config::ConfigType::Temp
                            } else {
                                module_config::ConfigType::Persist
                            };
                            module_config::delete_config_value(&module_id, &key, config_type)
                        }
                        ModuleConfigCmd::Clear { temp } => {
                            let config_type = if temp {
                                module_config::ConfigType::Temp
                            } else {
                                module_config::ConfigType::Persist
                            };
                            module_config::clear_config(&module_id, config_type)
                        }
                    }
                }
            }
        }

        Commands::Services => event::on_services(cli.superkey),

        Commands::Resetprop { args } => {
            let mut full_args = vec!["resetprop".to_string()];
            full_args.extend(args);
            crate::resetprop::resetprop_main(&full_args)
        }

        Commands::Sepolicy(sepolicy_args) => crate::sepolicy::execute(&sepolicy_args),
    };

    if let Err(e) = &result {
        log::error!("Error: {:?}", e);
    }
    result
}
