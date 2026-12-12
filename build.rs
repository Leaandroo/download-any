use flate2::Compression;
use flate2::write::GzEncoder;
use sha2::{Digest, Sha256};
use std::env;
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::process::Command;

const BUNDLE_MAGIC: &[u8; 8] = b"DABN0001";
const KIND_FILE: u8 = 0;
const KIND_EXEC: u8 = 1;
const KIND_SYMLINK: u8 = 2;

fn target_subdir() -> (&'static str, &'static str) {
    let os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_else(|_| "linux".to_string());
    let arch = env::var("CARGO_CFG_TARGET_ARCH").unwrap_or_else(|_| "x86_64".to_string());
    match (os.as_str(), arch.as_str()) {
        ("linux", "x86_64") => ("linux-x86_64", ""),
        ("linux", "aarch64") => ("linux-aarch64", ""),
        ("macos", _) => ("macos-universal", ""),
        ("windows", _) => ("windows-x86_64", ".exe"),
        _ => ("linux-x86_64", ""),
    }
}

fn sha256_file(path: &Path) -> io::Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(format!("{:x}", hasher.finalize()))
}

struct BundleEntry {
    rel_path: String,
    abs_path: PathBuf,
    kind: u8,
    symlink_target: Option<String>,
}

fn collect_bundle_entries(root: &Path, dir: &Path, out: &mut Vec<BundleEntry>) -> io::Result<()> {
    let mut children: Vec<PathBuf> = fs::read_dir(dir)?
        .filter_map(|e| e.ok().map(|de| de.path()))
        .collect();
    children.sort();

    for path in children {
        let meta = fs::symlink_metadata(&path)?;
        let rel = path
            .strip_prefix(root)
            .expect("entry inside root")
            .to_string_lossy()
            .replace('\\', "/");

        if meta.file_type().is_symlink() {
            let target = fs::read_link(&path)?.to_string_lossy().to_string();
            out.push(BundleEntry {
                rel_path: rel,
                abs_path: path,
                kind: KIND_SYMLINK,
                symlink_target: Some(target),
            });
        } else if meta.is_dir() {
            collect_bundle_entries(root, &path, out)?;
        } else if meta.is_file() {
            let is_exec = is_executable_meta(&meta, &rel);
            out.push(BundleEntry {
                rel_path: rel,
                abs_path: path,
                kind: if is_exec { KIND_EXEC } else { KIND_FILE },
                symlink_target: None,
            });
        }
    }
    Ok(())
}

#[cfg(unix)]
fn is_executable_meta(meta: &fs::Metadata, rel_path: &str) -> bool {
    use std::os::unix::fs::PermissionsExt;
    (meta.permissions().mode() & 0o111) != 0 || rel_path.starts_with("bin/")
}

#[cfg(not(unix))]
fn is_executable_meta(_meta: &fs::Metadata, rel_path: &str) -> bool {
    rel_path.starts_with("bin/")
}

fn hash_bundle_entries(entries: &[BundleEntry]) -> io::Result<String> {
    let mut hasher = Sha256::new();
    for entry in entries {
        hasher.update(entry.rel_path.as_bytes());
        hasher.update([entry.kind]);
        if let Some(ref target) = entry.symlink_target {
            hasher.update(target.as_bytes());
        } else {
            let file_hash = sha256_file(&entry.abs_path)?;
            hasher.update(file_hash.as_bytes());
        }
    }
    Ok(format!("{:x}", hasher.finalize()))
}

fn pack_bundle_if_needed(
    entries: &[BundleEntry],
    dst: &Path,
    hash_file: &Path,
    bundle_hash: &str,
) -> io::Result<()> {
    if dst.exists()
        && let Ok(existing_hash) = fs::read_to_string(hash_file)
        && existing_hash.trim() == bundle_hash
    {
        return Ok(());
    }

    let output = File::create(dst)?;
    let mut enc = GzEncoder::new(output, Compression::fast());
    enc.write_all(BUNDLE_MAGIC)?;
    enc.write_all(&(entries.len() as u32).to_le_bytes())?;

    for entry in entries {
        let rel_bytes = entry.rel_path.as_bytes();
        enc.write_all(&(rel_bytes.len() as u32).to_le_bytes())?;
        enc.write_all(rel_bytes)?;
        enc.write_all(&[entry.kind])?;

        if let Some(ref target) = entry.symlink_target {
            let tbytes = target.as_bytes();
            enc.write_all(&(tbytes.len() as u64).to_le_bytes())?;
            enc.write_all(tbytes)?;
        } else {
            let len = fs::metadata(&entry.abs_path)?.len();
            enc.write_all(&len.to_le_bytes())?;
            let mut input = File::open(&entry.abs_path)?;
            io::copy(&mut input, &mut enc)?;
        }
    }

    enc.finish()?;
    fs::write(hash_file, bundle_hash)?;
    Ok(())
}

fn compress_single_if_needed(
    src: &Path,
    dst: &Path,
    hash_file: &Path,
    src_hash: &str,
) -> io::Result<()> {
    if dst.exists()
        && let Ok(existing_hash) = fs::read_to_string(hash_file)
        && existing_hash.trim() == src_hash
    {
        return Ok(());
    }

    let mut input = File::open(src)?;
    let output = File::create(dst)?;
    let mut encoder = GzEncoder::new(output, Compression::fast());
    io::copy(&mut input, &mut encoder)?;
    encoder.finish()?;
    fs::write(hash_file, src_hash)?;
    Ok(())
}

fn main() {
    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());
    let out_dir = PathBuf::from(env::var("OUT_DIR").unwrap());
    let (subdir, ext) = target_subdir();

    let vendor_dir = manifest_dir.join("vendor").join("bin").join(subdir);
    let ytdlp_src = vendor_dir.join(format!("yt-dlp{ext}"));
    let qjs_src = vendor_dir.join(format!("qjs{ext}"));
    let ffmpeg_bundle_dir = vendor_dir.join("ffmpeg-bundle");
    let ffmpeg_bin = ffmpeg_bundle_dir.join("bin").join(format!("ffmpeg{ext}"));
    let ffprobe_bin = ffmpeg_bundle_dir.join("bin").join(format!("ffprobe{ext}"));

    println!("cargo:rerun-if-changed={}", ytdlp_src.display());
    println!("cargo:rerun-if-changed={}", qjs_src.display());
    println!("cargo:rerun-if-changed={}", ffmpeg_bundle_dir.display());
    println!("cargo:rerun-if-changed=assets/icon.ico");
    println!("cargo:rerun-if-changed=build.rs");

    embed_windows_icon(&manifest_dir, &out_dir);

    let generated_path = out_dir.join("bundled_assets.rs");

    if ytdlp_src.exists() && ffmpeg_bin.exists() && ffprobe_bin.exists() {
        let mut entries = Vec::new();
        collect_bundle_entries(&ffmpeg_bundle_dir, &ffmpeg_bundle_dir, &mut entries)
            .expect("failed to scan ffmpeg-bundle");
        for entry in &entries {
            println!("cargo:rerun-if-changed={}", entry.abs_path.display());
        }

        let ytdlp_hash_full = sha256_file(&ytdlp_src).expect("failed to hash yt-dlp");
        let ffmpeg_hash_full =
            hash_bundle_entries(&entries).expect("failed to hash ffmpeg-bundle");

        let ytdlp_short_hash = &ytdlp_hash_full[..16];
        let ffmpeg_short_hash = &ffmpeg_hash_full[..16];

        let ffmpeg_bundle_gz_path = out_dir.join("ffmpeg-bundle.bin.gz");
        let ffmpeg_hash_marker = out_dir.join("ffmpeg-bundle.sha256");
        pack_bundle_if_needed(
            &entries,
            &ffmpeg_bundle_gz_path,
            &ffmpeg_hash_marker,
            &ffmpeg_hash_full,
        )
        .expect("failed to pack ffmpeg-bundle");

        let (has_qjs, qjs_short_hash, qjs_include_expr) = if qjs_src.exists() {
            let qjs_hash_full = sha256_file(&qjs_src).expect("failed to hash qjs");
            let qjs_gz_path = out_dir.join("qjs.gz");
            let qjs_hash_marker = out_dir.join("qjs.gz.sha256");
            compress_single_if_needed(&qjs_src, &qjs_gz_path, &qjs_hash_marker, &qjs_hash_full)
                .expect("failed to compress qjs");
            (
                true,
                qjs_hash_full[..16].to_string(),
                format!("include_bytes!({:?})", qjs_gz_path.to_string_lossy()),
            )
        } else {
            (false, "none".to_string(), "&[]".to_string())
        };

        let mut combined_hasher = Sha256::new();
        combined_hasher.update(ytdlp_hash_full.as_bytes());
        combined_hasher.update(ffmpeg_hash_full.as_bytes());
        combined_hasher.update(qjs_short_hash.as_bytes());
        let bundle_hash = format!("{:x}", combined_hasher.finalize());
        let short_hash = &bundle_hash[..16];

        let ytdlp_lit = format!("{:?}", ytdlp_src.to_string_lossy());
        let ffmpeg_gz_lit = format!("{:?}", ffmpeg_bundle_gz_path.to_string_lossy());

        let code = format!(
            r#"pub const HAS_BUNDLED_DEPS: bool = true;
pub const HAS_BUNDLED_QJS: bool = {has_qjs};
pub const BUNDLE_HASH: &str = "{short_hash}";
pub const YTDLP_HASH: &str = "{ytdlp_short_hash}";
pub const FFMPEG_HASH: &str = "{ffmpeg_short_hash}";
pub const QJS_HASH: &str = "{qjs_short_hash}";
pub const BIN_EXT: &str = "{ext}";
pub static YTDLP_BYTES: &[u8] = include_bytes!({ytdlp_lit});
pub static FFMPEG_BUNDLE_GZ_BYTES: &[u8] = include_bytes!({ffmpeg_gz_lit});
pub static QJS_GZ_BYTES: &[u8] = {qjs_include_expr};
"#,
        );

        let mut f = File::create(&generated_path).expect("failed to write bundled_assets.rs");
        f.write_all(code.as_bytes()).unwrap();
    } else {
        println!(
            "cargo:warning=Bundled binaries not found in {}. Run ./scripts/fetch-binaries.sh (Linux/macOS) or scripts/fetch-binaries.ps1 (Windows) to embed yt-dlp, ffmpeg, ffprobe and qjs.",
            vendor_dir.display()
        );
        let code = format!(
            r#"pub const HAS_BUNDLED_DEPS: bool = false;
pub const HAS_BUNDLED_QJS: bool = false;
pub const BUNDLE_HASH: &str = "none";
pub const YTDLP_HASH: &str = "none";
pub const FFMPEG_HASH: &str = "none";
pub const QJS_HASH: &str = "none";
pub const BIN_EXT: &str = "{ext}";
pub static YTDLP_BYTES: &[u8] = &[];
pub static FFMPEG_BUNDLE_GZ_BYTES: &[u8] = &[];
pub static QJS_GZ_BYTES: &[u8] = &[];
"#,
        );
        let mut f = File::create(&generated_path).expect("failed to write bundled_assets.rs");
        f.write_all(code.as_bytes()).unwrap();
    }
}

/// Embeds `assets/icon.ico` as Win32 resource ID `1` so both Windows Explorer (.exe icon)
/// and GPUI (`LoadImageW(..., PCWSTR(1), IMAGE_ICON, ...)`) display the app icon automatically.
fn embed_windows_icon(manifest_dir: &Path, out_dir: &Path) {
    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if target_os != "windows" {
        return;
    }

    let icon_path = manifest_dir.join("assets").join("icon.ico");
    if !icon_path.is_file() {
        println!(
            "cargo:warning=Windows icon not found at {}",
            icon_path.display()
        );
        return;
    }

    let rc_path = out_dir.join("app_icon.rc");
    let res_path = out_dir.join("app_icon.res");
    let escaped = icon_path.to_string_lossy().replace('\\', "/");
    let rc_content = format!("1 ICON \"{escaped}\"\n");
    fs::write(&rc_path, rc_content).expect("failed to write app_icon.rc");

    let rc_bin = find_windows_rc().unwrap_or_else(|| PathBuf::from("rc.exe"));
    let status = Command::new(&rc_bin)
        .args(["/nologo", "/fo"])
        .arg(&res_path)
        .arg(&rc_path)
        .status();

    match status {
        Ok(s) if s.success() && res_path.is_file() => {
            println!("cargo:rustc-link-arg-bins={}", res_path.display());
        }
        Ok(s) => {
            println!(
                "cargo:warning=rc.exe ({}) exited with status {s}; Windows .exe icon was not embedded.",
                rc_bin.display()
            );
        }
        Err(err) => {
            println!(
                "cargo:warning=Could not run rc.exe ({}): {err}; Windows .exe icon was not embedded.",
                rc_bin.display()
            );
        }
    }
}

fn find_windows_rc() -> Option<PathBuf> {
    if let Ok(explicit) = env::var("RC_PATH") {
        let p = PathBuf::from(explicit);
        if p.is_file() {
            return Some(p);
        }
    }

    // Check PATH first
    if Command::new("rc.exe").arg("/?").output().is_ok() {
        return Some(PathBuf::from("rc.exe"));
    }

    // Search standard Windows 10/11 SDK locations (same layout as fxc.exe on windows-latest)
    let kits_root = env::var_os("ProgramFiles(x86)")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(r"C:\Program Files (x86)"))
        .join("Windows Kits")
        .join("10")
        .join("bin");

    let Ok(entries) = fs::read_dir(&kits_root) else {
        return None;
    };

    let mut versions: Vec<PathBuf> = entries
        .filter_map(|e| e.ok().map(|de| de.path()))
        .filter(|p| p.is_dir())
        .collect();
    versions.sort();
    versions.reverse();

    for ver_dir in versions {
        let candidate = ver_dir.join("x64").join("rc.exe");
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}
