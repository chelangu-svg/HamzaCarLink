//! ConfigFS gadget snapshot/unbind/restore & DWC3 role-switch helpers.
//!
//! HamzaCarLink: the controller is looked up instead of being fixed to Qualcomm's `a600000`. The
//! node patterns, "never write the Type-C roles" and "never become the power source" come from
//! mCarPlay (MIT, (c) 2026 lizhihua).

use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

pub const DEFAULT_UDC: &str = "a600000.dwc3";
pub const GADGET_ROOT: &str = "/config/usb_gadget";
pub const GADGET_G1_UDC: &str = "/config/usb_gadget/g1/UDC";
pub const TYPEC_DATA_ROLE_PATH: &str = "/sys/class/typec/port0/data_role";
pub const TYPEC_POWER_ROLE_PATH: &str = "/sys/class/typec/port0/power_role";

/// The USB controller of this phone.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UsbNodes {
    pub udc: String,
    /// Writing `host` here makes the phone the USB host.
    pub role: PathBuf,
}

fn entries(dir: PathBuf) -> Vec<String> {
    let mut names: Vec<String> = fs::read_dir(dir)
        .map(|d| d.flatten().map(|e| e.file_name().to_string_lossy().to_string()).collect())
        .unwrap_or_default();
    names.sort();
    names
}

/// Finds the controller below `root` (`/` on a phone). `None` when there is none or when several
/// ports can't be told apart: guessing could switch the wrong one.
pub fn find_nodes(root: &Path) -> Option<UsbNodes> {
    let udcs = entries(root.join("sys/class/udc"));
    // Qualcomm's UDC is gone while the phone is the host, e.g. after an unclean end.
    let hosting = udcs.is_empty()
        && (root.join("sys/class/usb_role/a600000.ssusb-role-switch/role").exists()
            || root.join("sys/devices/platform/soc/a600000.ssusb/mode").exists());
    let udc = if hosting || udcs.iter().any(|u| u == DEFAULT_UDC) {
        DEFAULT_UDC.to_string()
    } else {
        // The gadget Android has bound tells which port is in use.
        let used = entries(root.join("config/usb_gadget")).into_iter().find_map(|g| {
            read_trimmed(root.join("config/usb_gadget").join(g).join("UDC")).ok().filter(|u| udcs.contains(u))
        });
        used.or_else(|| (udcs.len() == 1).then(|| udcs[0].clone()))
            .or_else(|| {
                let mut dwc: Vec<_> = udcs.iter().filter(|u| u.contains("dwc3")).cloned().collect();
                (dwc.len() == 1).then(|| dwc.remove(0))
            })?
    };
    let address = udc.split('.').next().unwrap_or_default();
    let candidates = [
        ("sys/class/usb_role", "", "role"),
        ("sys/devices/platform/soc", ".ssusb", "mode"),
        ("sys/kernel/debug/usb", ".dwc3", "mode"),
    ];
    for (dir, suffix, leaf) in candidates {
        let names: Vec<String> = entries(root.join(dir))
            .into_iter()
            .filter(|n| n.ends_with(suffix) && root.join(dir).join(n).join(leaf).exists())
            .collect();
        let own = names.iter().find(|n| n.starts_with(address));
        if let Some(name) = own.or_else(|| names.first().filter(|_| names.len() == 1)) {
            return Some(UsbNodes { udc, role: root.join(dir).join(name).join(leaf) });
        }
    }
    None
}

/// Looked up once: the UDC can vanish while the phone is the host.
pub fn nodes() -> Option<&'static UsbNodes> {
    static NODES: OnceLock<Option<UsbNodes>> = OnceLock::new();
    NODES
        .get_or_init(|| match (std::env::var("UDC"), std::env::var("ROLE_NODE")) {
            (Ok(udc), Ok(role)) if !udc.is_empty() && !role.is_empty() => Some(UsbNodes { udc, role: role.into() }),
            _ => find_nodes(Path::new("/")),
        })
        .as_ref()
}

/// `source [sink]` means the phone is being charged; `[source] sink` that it powers the port,
/// which must not happen against a car that supplies 5 V itself.
pub fn is_power_source() -> bool {
    read_trimmed(TYPEC_POWER_ROLE_PATH).is_ok_and(|v| v.contains("[source]"))
}

/// Takes the phone back out of host role.
pub fn release_role() {
    if let Some(n) = nodes() {
        let _ = write_node(&n.role, "none");
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UsbSnapshot {
    pub sys_usb_config: String,
    pub g1_udc: String,
    pub role: String,
    pub data_role: String,
    pub power_role: String,
}

impl UsbSnapshot {
    pub fn capture() -> Self {
        Self {
            sys_usb_config: getprop("sys.usb.config").unwrap_or_default(),
            g1_udc: read_trimmed(GADGET_G1_UDC).unwrap_or_default(),
            role: current_role(),
            data_role: read_trimmed(TYPEC_DATA_ROLE_PATH).unwrap_or_default(),
            power_role: read_trimmed(TYPEC_POWER_ROLE_PATH).unwrap_or_default(),
        }
    }
}

pub fn read_trimmed(path: impl AsRef<Path>) -> io::Result<String> {
    Ok(fs::read_to_string(path)?.trim().to_string())
}

pub fn write_node(path: impl AsRef<Path>, value: &str) -> io::Result<()> {
    fs::write(path, value)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn getprop(key: &str) -> Option<String> {
    let out = std::process::Command::new("getprop").arg(key).output().ok()?;
    if !out.status.success() {
        return None;
    }
    Some(String::from_utf8_lossy(&out.stdout).trim().to_string())
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn getprop(_key: &str) -> Option<String> {
    None
}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub fn setprop(key: &str, val: &str) -> io::Result<()> {
    let status = std::process::Command::new("setprop").args([key, val]).status()?;
    if !status.success() {
        return Err(io::Error::new(
            io::ErrorKind::Other,
            format!("setprop {key} {val} exited with {status}"),
        ));
    }
    Ok(())
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub fn setprop(key: &str, val: &str) -> io::Result<()> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        format!("setprop {key}={val} only supported on Android"),
    ))
}

/// Detaches whatever gadget Android has bound, so that ours can take the controller.
pub fn unbind_other_gadgets(ours: &str) {
    for g in entries(PathBuf::from(GADGET_ROOT)) {
        let node = Path::new(GADGET_ROOT).join(&g).join("UDC");
        if g != ours && read_trimmed(&node).is_ok_and(|u| !u.is_empty() && u != "none") {
            // Some vendor kernels only accept "none", the others only an empty line.
            let _ = write_node(&node, "\n").or_else(|_| write_node(&node, "none"));
        }
    }
}

/// Switches the data role WITHOUT touching `power_role` (the car supplies 5 V).
pub fn switch_role_host() -> io::Result<String> {
    let node = nodes().ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "no USB role node found"))?;
    write_node(&node.role, "host")?;
    Ok(node.role.display().to_string())
}

/// Current role as reported by the controller, e.g. `host`, `device` or `none`.
pub fn current_role() -> String {
    nodes().and_then(|n| read_trimmed(&n.role).ok()).unwrap_or_default()
}

/// One-line view of the USB controller, for the diagnostic log.
pub fn usb_status() -> String {
    let get = |p: &str| read_trimmed(p).unwrap_or_else(|_| "?".into());
    let mut devices = Vec::new();
    if let Ok(dir) = fs::read_dir("/sys/bus/usb/devices") {
        for e in dir.flatten() {
            let p = e.path();
            let name = e.file_name().to_string_lossy().to_string();
            let hex = |f: &str| read_trimmed(p.join(f)).unwrap_or_default();
            if p.join("idVendor").exists() {
                devices.push(format!("{name}={}:{}/cfg{}", hex("idVendor"), hex("idProduct"), hex("bConfigurationValue")));
            } else if p.join("bInterfaceClass").exists() {
                devices.push(format!("{name}={}/{}/{}", hex("bInterfaceClass"), hex("bInterfaceSubClass"), hex("bInterfaceProtocol")));
            }
        }
    }
    devices.sort();
    format!(
        "role={} data={} power={} devices=[{}]",
        current_role(), get(TYPEC_DATA_ROLE_PATH), get(TYPEC_POWER_ROLE_PATH),
        devices.join(" ")
    )
}

/// Recent kernel lines about USB, newest last. Serial numbers are left out.
pub fn usb_kernel_log(max: usize) -> Vec<String> {
    let Ok(out) = std::process::Command::new("dmesg").output() else { return Vec::new() };
    let text = String::from_utf8_lossy(&out.stdout);
    let lines: Vec<String> = text.lines().filter(|l| is_usb_line(l)).map(|l| l.chars().take(220).collect()).collect();
    lines[lines.len().saturating_sub(max)..].to_vec()
}

fn is_usb_line(line: &str) -> bool {
    let l = line.to_ascii_lowercase();
    !l.contains("serialnumber") && ["dwc3", "usb", "xhci", "typec", "ucsi", "cdc_ncm", "carplay"].iter().any(|k| l.contains(k))
}

/// Unloads `carplay_gadget.ko` if present so `dwc3_msm`'s `entry_dwc3_gadget_pullup`
/// kretprobe cannot dereference a stale state pointer during `HOST -> NONE` transitions.
/// Returns `true` when `/sys/module/carplay_gadget` is absent after cleanup.
pub fn unload_gadget_module() -> bool {
    if !Path::new("/sys/module/carplay_gadget").exists() {
        return true;
    }
    for _ in 0..15 {
        let _ = std::process::Command::new("rmmod")
            .arg("carplay_gadget")
            .status();
        if !Path::new("/sys/module/carplay_gadget").exists() {
            return true;
        }
        std::thread::sleep(std::time::Duration::from_millis(100));
    }
    !Path::new("/sys/module/carplay_gadget").exists()
}

/// Restores USB role and Android's default USB config (e.g. `adb`).
/// Refuses to write `role=none` if `carplay_gadget` is still loaded, preventing a
/// `dwc3_msm_notify_event+0x7dc` NULL dereference panic.
pub fn restore_default_usb(prev_config: &str, udc: &str) -> io::Result<()> {
    if !unload_gadget_module() {
        return Err(io::Error::new(
            io::ErrorKind::WouldBlock,
            "refusing role=none while carplay_gadget is still loaded",
        ));
    }
    release_role();
    std::thread::sleep(std::time::Duration::from_millis(1000));
    if Path::new(GADGET_G1_UDC).exists() && !udc.is_empty() {
        let _ = write_node(GADGET_G1_UDC, udc);
    }
    // HamzaCarLink: go back to what the phone used before instead of turning USB debugging on.
    let usable = |v: &String| !v.is_empty() && v != "none";
    let cfg = Some(prev_config.to_string())
        .filter(usable)
        .or_else(|| read_trimmed("/data/local/tmp/m4_saved_usb").ok().filter(usable))
        .or_else(|| getprop("persist.sys.usb.config").filter(usable))
        .unwrap_or_else(|| "mtp".to_string());
    setprop("sys.usb.config", &cfg)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn phone(name: &str, files: &[(&str, &str)]) -> PathBuf {
        let root = std::env::temp_dir().join(format!("usbd-{}-{name}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        for (path, text) in files {
            let p = root.join(path);
            fs::create_dir_all(p.parent().unwrap()).unwrap();
            fs::write(p, text).unwrap();
        }
        root
    }

    #[test]
    fn supported_phones_keep_their_known_nodes() {
        let root = phone("qcom", &[
            ("sys/class/udc/a600000.dwc3/state", ""),
            ("sys/class/usb_role/a600000.ssusb-role-switch/role", "device"),
            ("sys/class/usb_role/a800000.ssusb-role-switch/role", "none"),
            ("sys/devices/platform/soc/a600000.ssusb/mode", "peripheral"),
        ]);
        let n = find_nodes(&root).unwrap();
        assert_eq!(n.udc, "a600000.dwc3");
        assert_eq!(n.role, root.join("sys/class/usb_role/a600000.ssusb-role-switch/role"));
        fs::remove_dir_all(root.join("sys/class/udc/a600000.dwc3")).unwrap();
        assert_eq!(find_nodes(&root).unwrap(), n, "still found while the phone is the host");
        fs::remove_file(&n.role).unwrap();
        fs::remove_file(root.join("sys/class/usb_role/a800000.ssusb-role-switch/role")).unwrap();
        assert_eq!(find_nodes(&root).unwrap().role, root.join("sys/devices/platform/soc/a600000.ssusb/mode"));
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn other_controllers_are_found_but_never_guessed() {
        let root = phone("mtk", &[
            ("sys/class/udc/11201000.usb0/state", ""),
            ("sys/class/usb_role/11201000.usb0-role-switch/role", "device"),
            ("sys/class/typec/port0/data_role", "[device]"),
        ]);
        assert_eq!(find_nodes(&root).unwrap().udc, "11201000.usb0");
        fs::create_dir_all(root.join("sys/class/udc/11211000.usb1")).unwrap();
        assert_eq!(find_nodes(&root), None, "two ports and nothing that tells them apart");
        fs::create_dir_all(root.join("config/usb_gadget/g1")).unwrap();
        fs::write(root.join("config/usb_gadget/g1/UDC"), "11201000.usb0\n").unwrap();
        assert_eq!(find_nodes(&root).unwrap().udc, "11201000.usb0");
        fs::remove_file(root.join("sys/class/usb_role/11201000.usb0-role-switch/role")).unwrap();
        assert_eq!(find_nodes(&root), None, "the Type-C role is not a way in");
        fs::remove_dir_all(root).unwrap();
        assert_eq!(find_nodes(&phone("none", &[("x", "")])), None);
    }

    #[test]
    fn kernel_filter_keeps_usb_and_drops_serials() {
        assert!(is_usb_line("[1.0] msm-dwc3 a600000.ssusb: host"));
        assert!(!is_usb_line("[1.0] usb 1-1: SerialNumber: ABC"));
        assert!(!is_usb_line("[1.0] wlan: scan"));
    }
}
