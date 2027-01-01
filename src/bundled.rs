use crate::utils::remove_stale_old_for;
use anyhow::{Context, Result, bail};
use flate2::read::GzDecoder;
#[cfg(not(unix))]
use sha2::{Digest, Sha256};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

static ATOMIC_TMP_COUNTER: AtomicU64 = AtomicU64::new(0);

mod assets {
    include!(concat!(env!("OUT_DIR"), "/bundled_assets.rs"));
}

const BUNDLE_MAGIC: &[u8; 8] = b"DABN0001";
const KIND_FILE: u8 = 0;
const KIND_EXEC: u8 = 1;
const KIND_SYMLINK: u8 = 2;

const YTDLP_BUNDLED_HASH_FILE: &str = "bundled.hash";
const YTDLP_LEGACY_SELF_UPDATED_MARKER: &str = ".self-updated";
const BUNDLE_COMPLETE_MARKER: &str = ".complete";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RuntimeSource {
    EmbeddedExtracted,
    PortableAdjacent,
}

#[derive(Debug, Clone)]
pub struct BundledRuntime {
    pub ytdlp_path: PathBuf,
    pub ffmpeg_dir: PathBuf,
    pub ffmpeg_path: PathBuf,
    pub ffprobe_path: PathBuf,
    pub qjs_path: Option<PathBuf>,
    pub source: RuntimeSource,
    pub bundle_hash: String,
}

impl BundledRuntime {
    /// Prepares the self-contained local runtime (yt-dlp + ffmpeg + ffprobe + QuickJS)
    /// without relying on system PATH.
    pub fn prepare() -> Result<Self> {
        let ext = assets::BIN_EXT;
        let ytdlp_name = format!("yt-dlp{ext}");
        let ffmpeg_name = format!("ffmpeg{ext}");
        let ffprobe_name = format!("ffprobe{ext}");
        let qjs_name = format!("qjs{ext}");

        // 1. Check portable directory next to the executable (<exe_dir>/bin/)
        if let Ok(exe_path) = std::env::current_exe()
            && let Some(exe_dir) = exe_path.parent()
        {
            let bin_dir = exe_dir.join("bin");
            let ytdlp = bin_dir.join(&ytdlp_name);
            let ffmpeg = bin_dir.join(&ffmpeg_name);
            let ffprobe = bin_dir.join(&ffprobe_name);
            if ytdlp.is_file() && ffmpeg.is_file() && ffprobe.is_file() {
                let qjs_candidate = bin_dir.join(&qjs_name);
                let qjs_path = qjs_candidate.is_file().then_some(qjs_candidate);
                let rt = Self {
                    ytdlp_path: ytdlp,
                    ffmpeg_dir: bin_dir,
                    ffmpeg_path: ffmpeg,
                    ffprobe_path: ffprobe,
                    qjs_path,
                    source: RuntimeSource::PortableAdjacent,
                    bundle_hash: "portable".to_string(),
                };
                rt.cleanup_stale_old_binary();
                return Ok(rt);
            }
        }

        // 2. Extract binaries embedded directly inside this Rust executable
        if !assets::HAS_BUNDLED_DEPS {
            bail!(
                "Este ejecutable se compiló sin los binarios empaquetados (yt-dlp, ffmpeg y ffprobe). \
                 Ejecutá `./scripts/fetch-binaries.sh` (Linux/macOS) o `scripts/fetch-binaries.ps1` (Windows) \
                 y volvé a compilar con `cargo build --release`."
            );
        }

        let runtime_root = runtime_dir()?;

        let ytdlp_dir = runtime_root.join("ytdlp");
        let ffmpeg_root_dir = runtime_root.join(format!("ffmpeg-{}", assets::FFMPEG_HASH));
        let ffmpeg_bin_dir = ffmpeg_root_dir.join("bin");

        fs::create_dir_all(&ytdlp_dir).with_context(|| {
            format!(
                "No se pudo crear el directorio runtime de yt-dlp: {}",
                ytdlp_dir.display()
            )
        })?;

        let ytdlp_path = ytdlp_dir.join(&ytdlp_name);
        let bundled_hash_path = ytdlp_dir.join(YTDLP_BUNDLED_HASH_FILE);
        let legacy_self_updated_marker = ytdlp_dir.join(YTDLP_LEGACY_SELF_UPDATED_MARKER);

        // Clean up any leftover yt-dlp.exe.old from a previous Windows self-update
        remove_stale_old_for(&ytdlp_path);

        let recorded_hash = fs::read_to_string(&bundled_hash_path)
            .ok()
            .map(|s| s.trim().to_string());

        if !is_valid_binary(&ytdlp_path) {
            write_raw_atomic(&ytdlp_path, assets::YTDLP_BYTES)
                .context("Error al extraer yt-dlp empaquetado")?;
            make_executable(&ytdlp_path)?;
            let _ = write_raw_atomic(&bundled_hash_path, assets::YTDLP_HASH.as_bytes());
            let _ = fs::remove_file(&legacy_self_updated_marker);
        } else if recorded_hash.as_deref() != Some(assets::YTDLP_HASH) {
            // A different bundled yt-dlp was shipped with an app upgrade. Compare actual
            // versions so a newer bundled yt-dlp upgrades an older binary while preserving
            // a newer binary obtained via `yt-dlp -U`.
            let candidate_tmp = unique_sibling_path(&ytdlp_path, "bundled.tmp");
            let write_res = (|| -> Result<()> {
                let mut f = OpenOptions::new()
                    .write(true)
                    .create_new(true)
                    .open(&candidate_tmp)?;
                f.write_all(assets::YTDLP_BYTES)?;
                f.sync_all()?;
                Ok(())
            })();
            if let Err(err) = write_res {
                let _ = fs::remove_file(&candidate_tmp);
                return Err(err).context("Error al preparar yt-dlp empaquetado");
            }
            if let Err(err) = make_executable(&candidate_tmp) {
                let _ = fs::remove_file(&candidate_tmp);
                return Err(err);
            }

            let installed_ver = crate::ytdlp::query_ytdlp_version_at(&ytdlp_path);
            let bundled_ver = crate::ytdlp::query_ytdlp_version_at(&candidate_tmp);
            if should_replace_ytdlp_with_bundled(
                installed_ver.as_deref(),
                bundled_ver.as_deref(),
            ) {
                finish_atomic_replace(&candidate_tmp, &ytdlp_path)
                    .context("Error al actualizar yt-dlp empaquetado")?;
            } else {
                let _ = fs::remove_file(&candidate_tmp);
            }
            let _ = write_raw_atomic(&bundled_hash_path, assets::YTDLP_HASH.as_bytes());
            let _ = fs::remove_file(&legacy_self_updated_marker);
        }

        let ffmpeg_path = ffmpeg_bin_dir.join(&ffmpeg_name);
        let ffprobe_path = ffmpeg_bin_dir.join(&ffprobe_name);
        let complete_marker = ffmpeg_root_dir.join(BUNDLE_COMPLETE_MARKER);

        if !complete_marker.is_file()
            || !is_valid_binary(&ffmpeg_path)
            || !is_valid_binary(&ffprobe_path)
        {
            extract_bundle_atomic(
                &runtime_root,
                &ffmpeg_root_dir,
                assets::FFMPEG_BUNDLE_GZ_BYTES,
            )
            .context("Error al extraer ffmpeg y ffprobe empaquetados")?;
        }

        let current_ffmpeg_dir_name = format!("ffmpeg-{}", assets::FFMPEG_HASH);
        let mut current_qjs_dir_name: Option<String> = None;

        let qjs_path = if assets::HAS_BUNDLED_QJS {
            let dir_name = format!("qjs-{}", assets::QJS_HASH);
            let qjs_dir = runtime_root.join(&dir_name);
            fs::create_dir_all(&qjs_dir).with_context(|| {
                format!(
                    "No se pudo crear el directorio runtime de QuickJS: {}",
                    qjs_dir.display()
                )
            })?;
            let path = qjs_dir.join(&qjs_name);
            if !is_valid_binary(&path) {
                write_gzip_atomic(&path, assets::QJS_GZ_BYTES)
                    .context("Error al extraer QuickJS empaquetado")?;
                make_executable(&path)?;
            }
            current_qjs_dir_name = Some(dir_name);
            Some(path)
        } else {
            None
        };

        cleanup_obsolete_runtime_dirs(
            &runtime_root,
            &current_ffmpeg_dir_name,
            current_qjs_dir_name.as_deref(),
        );

        Ok(Self {
            ytdlp_path,
            ffmpeg_dir: ffmpeg_bin_dir,
            ffmpeg_path,
            ffprobe_path,
            qjs_path,
            source: RuntimeSource::EmbeddedExtracted,
            bundle_hash: assets::BUNDLE_HASH.to_string(),
        })
    }

    /// Best-effort removal of `<ytdlp_path>.old` (e.g. `yt-dlp.exe.old`) left behind by Windows `yt-dlp -U`.
    pub fn cleanup_stale_old_binary(&self) {
        remove_stale_old_for(&self.ytdlp_path);
    }
}

/// Decides whether an existing `yt-dlp` binary should be replaced by a newly bundled copy
/// during an app upgrade by comparing real version strings.
///
/// - Preserves the existing binary when its version is equal to or newer than the bundled one.
/// - Replaces when the bundled version is strictly newer, or when the existing binary's version
///   cannot be queried/parsed.
fn should_replace_ytdlp_with_bundled(
    installed_version: Option<&str>,
    bundled_version: Option<&str>,
) -> bool {
    let (Some(inst), Some(bund)) = (installed_version, bundled_version) else {
        return installed_version.is_none();
    };
    let (Some(inst_parsed), Some(bund_parsed)) = (
        crate::ytdlp::parse_ytdlp_version(inst),
        crate::ytdlp::parse_ytdlp_version(bund),
    ) else {
        return crate::ytdlp::parse_ytdlp_version(inst).is_none();
    };
    let len = inst_parsed.len().max(bund_parsed.len());
    for i in 0..len {
        let a = inst_parsed.get(i).copied().unwrap_or(0);
        let b = bund_parsed.get(i).copied().unwrap_or(0);
        if b != a {
            return b > a;
        }
    }
    false
}

/// Removes obsolete `ffmpeg-<old_hash>` and `qjs-<old_hash>` directories from `runtime_root`
/// while preserving the active directories, `ytdlp`, files, and symlinks.
fn cleanup_obsolete_runtime_dirs(
    runtime_root: &Path,
    keep_ffmpeg_dir: &str,
    keep_qjs_dir: Option<&str>,
) -> usize {
    let Ok(entries) = fs::read_dir(runtime_root) else {
        return 0;
    };
    let mut removed = 0usize;
    for entry in entries.flatten() {
        let file_name = entry.file_name();
        let Some(name) = file_name.to_str() else {
            continue;
        };
        let is_obsolete_ffmpeg = name.starts_with("ffmpeg-") && name != keep_ffmpeg_dir;
        let is_obsolete_qjs = name.starts_with("qjs-") && keep_qjs_dir != Some(name);
        if !is_obsolete_ffmpeg && !is_obsolete_qjs {
            continue;
        }
        let path = entry.path();
        let Ok(meta) = fs::symlink_metadata(&path) else {
            continue;
        };
        if meta.file_type().is_symlink() || !meta.file_type().is_dir() {
            continue;
        }
        if fs::remove_dir_all(&path).is_ok() {
            removed += 1;
        }
    }
    removed
}

fn resolve_runtime_dir_with_fallback(
    data_local_dir: Option<PathBuf>,
    cache_dir: Option<PathBuf>,
    home_dir: Option<PathBuf>,
    private_temp_fallback: impl FnOnce() -> Result<PathBuf>,
) -> Result<PathBuf> {
    if let Some(dir) = data_local_dir {
        return Ok(dir.join("download-any").join("runtime"));
    }
    if let Some(dir) = cache_dir {
        return Ok(dir.join("download-any").join("runtime"));
    }
    if let Some(home) = home_dir {
        return Ok(home
            .join(".local")
            .join("share")
            .join("download-any")
            .join("runtime"));
    }
    private_temp_fallback()
}

#[cfg(unix)]
unsafe extern "C" {
    fn geteuid() -> u32;
}

#[cfg(unix)]
fn current_unix_uid() -> u32 {
    // SAFETY: `geteuid` is a standard POSIX syscall with no preconditions and cannot fail.
    unsafe { geteuid() }
}

#[cfg(unix)]
fn prepare_private_temp_runtime_dir(temp_dir: &Path, uid: u32) -> Result<PathBuf> {
    use std::os::unix::fs::{DirBuilderExt, MetadataExt, PermissionsExt};

    let user_base = temp_dir.join(format!("download-any-uid-{uid}"));
    match fs::symlink_metadata(&user_base) {
        Ok(_) => {}
        Err(err) if err.kind() == io::ErrorKind::NotFound => {
            fs::create_dir_all(temp_dir).with_context(|| {
                format!(
                    "No se pudo preparar el directorio temporal base: {}",
                    temp_dir.display()
                )
            })?;
            let mut builder = fs::DirBuilder::new();
            builder.mode(0o700);
            if let Err(create_err) = builder.create(&user_base)
                && create_err.kind() != io::ErrorKind::AlreadyExists
            {
                return Err(create_err).with_context(|| {
                    format!(
                        "No se pudo crear el directorio runtime privado: {}",
                        user_base.display()
                    )
                });
            }
        }
        Err(err) => {
            return Err(err).with_context(|| {
                format!(
                    "No se pudo inspeccionar el directorio runtime privado: {}",
                    user_base.display()
                )
            });
        }
    }

    let meta = fs::symlink_metadata(&user_base).with_context(|| {
        format!(
            "No se pudo verificar el directorio runtime privado: {}",
            user_base.display()
        )
    })?;
    if meta.file_type().is_symlink() || !meta.is_dir() {
        bail!(
            "El directorio runtime privado no es un directorio seguro: {}",
            user_base.display()
        );
    }
    if meta.uid() != uid {
        bail!(
            "El directorio runtime privado no pertenece al usuario actual: {}",
            user_base.display()
        );
    }
    if (meta.mode() & 0o077) != 0 {
        fs::set_permissions(&user_base, fs::Permissions::from_mode(0o700)).with_context(|| {
            format!(
                "No se pudieron restringir permisos del directorio runtime privado: {}",
                user_base.display()
            )
        })?;
        let refreshed = fs::symlink_metadata(&user_base)?;
        if refreshed.file_type().is_symlink()
            || !refreshed.is_dir()
            || refreshed.uid() != uid
            || (refreshed.mode() & 0o077) != 0
        {
            bail!(
                "No se pudo garantizar aislamiento 0700 en el directorio runtime privado: {}",
                user_base.display()
            );
        }
    }

    Ok(user_base.join("runtime"))
}

#[cfg(not(unix))]
fn private_user_temp_dir_name(user_scope: Option<&str>) -> String {
    if let Some(raw) = user_scope.map(str::trim).filter(|s| !s.is_empty()) {
        let cleaned: String = raw
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_'))
            .take(24)
            .collect();
        let digest = Sha256::digest(raw.as_bytes());
        let mut suffix = String::with_capacity(8);
        for byte in &digest[..4] {
            use std::fmt::Write as _;
            let _ = write!(&mut suffix, "{byte:02x}");
        }
        if cleaned.is_empty() {
            return format!("download-any-user-{suffix}");
        }
        return format!("download-any-user-{cleaned}-{suffix}");
    }
    format!("download-any-user-pid-{}", std::process::id())
}

#[cfg(windows)]
fn is_unsafe_link_or_reparse(meta: &fs::Metadata) -> bool {
    use std::os::windows::fs::MetadataExt;
    const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x0400;
    meta.file_type().is_symlink() || (meta.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT) != 0
}

#[cfg(all(not(unix), not(windows)))]
fn is_unsafe_link_or_reparse(meta: &fs::Metadata) -> bool {
    meta.file_type().is_symlink()
}

#[cfg(not(unix))]
fn prepare_private_temp_runtime_dir(
    temp_dir: &Path,
    user_scope: Option<&str>,
) -> Result<PathBuf> {
    let user_base = temp_dir.join(private_user_temp_dir_name(user_scope));
    match fs::symlink_metadata(&user_base) {
        Ok(_) => {}
        Err(err) if err.kind() == io::ErrorKind::NotFound => {
            fs::create_dir_all(&user_base).with_context(|| {
                format!(
                    "No se pudo crear el directorio runtime privado: {}",
                    user_base.display()
                )
            })?;
        }
        Err(err) => {
            return Err(err).with_context(|| {
                format!(
                    "No se pudo inspeccionar el directorio runtime privado: {}",
                    user_base.display()
                )
            });
        }
    }

    let meta = fs::symlink_metadata(&user_base).with_context(|| {
        format!(
            "No se pudo verificar el directorio runtime privado: {}",
            user_base.display()
        )
    })?;
    if is_unsafe_link_or_reparse(&meta) || !meta.is_dir() {
        bail!(
            "El directorio runtime privado no es un directorio seguro: {}",
            user_base.display()
        );
    }

    Ok(user_base.join("runtime"))
}

fn runtime_dir() -> Result<PathBuf> {
    #[cfg(unix)]
    {
        let uid = current_unix_uid();
        resolve_runtime_dir_with_fallback(
            dirs::data_local_dir(),
            dirs::cache_dir(),
            dirs::home_dir(),
            || prepare_private_temp_runtime_dir(&std::env::temp_dir(), uid),
        )
    }
    #[cfg(not(unix))]
    {
        let user_scope = std::env::var("USERNAME")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .or_else(|| {
                std::env::var("USERPROFILE")
                    .ok()
                    .filter(|s| !s.trim().is_empty())
            });
        resolve_runtime_dir_with_fallback(
            dirs::data_local_dir(),
            dirs::cache_dir(),
            dirs::home_dir(),
            || prepare_private_temp_runtime_dir(&std::env::temp_dir(), user_scope.as_deref()),
        )
    }
}

fn is_valid_binary(path: &Path) -> bool {
    fs::metadata(path)
        .map(|m| m.is_file() && m.len() > 1024)
        .unwrap_or(false)
}

fn extract_bundle_atomic(
    runtime_root: &Path,
    final_dir: &Path,
    gz_bytes: &[u8],
) -> Result<()> {
    let dir_name = final_dir
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("ffmpeg");
    let tmp_dir = runtime_root.join(format!(".{dir_name}.{}.tmp", std::process::id()));

    if tmp_dir.exists() {
        let _ = fs::remove_dir_all(&tmp_dir);
    }
    fs::create_dir_all(&tmp_dir)?;

    let extract_res = unpack_bundle_into(&tmp_dir, gz_bytes);
    if let Err(err) = extract_res {
        let _ = fs::remove_dir_all(&tmp_dir);
        return Err(err);
    }

    fs::write(tmp_dir.join(BUNDLE_COMPLETE_MARKER), "1")?;

    if final_dir.exists() {
        let _ = fs::remove_dir_all(final_dir);
    }
    if let Err(err) = fs::rename(&tmp_dir, final_dir) {
        let _ = fs::remove_dir_all(&tmp_dir);
        if final_dir.join(BUNDLE_COMPLETE_MARKER).is_file() {
            return Ok(());
        }
        return Err(err.into());
    }

    Ok(())
}

fn unpack_bundle_into(dest_root: &Path, gz_bytes: &[u8]) -> Result<()> {
    let mut dec = GzDecoder::new(gz_bytes);

    let mut magic = [0u8; 8];
    dec.read_exact(&mut magic)?;
    if &magic != BUNDLE_MAGIC {
        bail!("Formato de paquete ffmpeg inválido");
    }

    let count = read_u32_le(&mut dec)?;
    for _ in 0..count {
        let rel_len = read_u32_le(&mut dec)? as usize;
        let mut rel_buf = vec![0u8; rel_len];
        dec.read_exact(&mut rel_buf)?;
        let rel_path = String::from_utf8(rel_buf)?;

        let mut kind = [0u8; 1];
        dec.read_exact(&mut kind)?;
        let data_len = read_u64_le(&mut dec)?;

        let out_path = dest_root.join(&rel_path);
        if let Some(parent) = out_path.parent() {
            fs::create_dir_all(parent)?;
        }

        match kind[0] {
            KIND_FILE | KIND_EXEC => {
                let mut f = File::create(&out_path)?;
                let mut limited = (&mut dec).take(data_len);
                io::copy(&mut limited, &mut f)?;
                f.sync_all()?;
                if kind[0] == KIND_EXEC {
                    make_executable(&out_path)?;
                }
            }
            KIND_SYMLINK => {
                let mut target_buf = vec![0u8; data_len as usize];
                dec.read_exact(&mut target_buf)?;
                let target = String::from_utf8(target_buf)?;
                create_symlink(&target, &out_path)?;
            }
            other => bail!("Tipo de entrada desconocido en paquete ffmpeg: {other}"),
        }
    }

    Ok(())
}

fn read_u32_le<R: Read>(r: &mut R) -> io::Result<u32> {
    let mut buf = [0u8; 4];
    r.read_exact(&mut buf)?;
    Ok(u32::from_le_bytes(buf))
}

fn read_u64_le<R: Read>(r: &mut R) -> io::Result<u64> {
    let mut buf = [0u8; 8];
    r.read_exact(&mut buf)?;
    Ok(u64::from_le_bytes(buf))
}

#[cfg(unix)]
fn create_symlink(target: &str, link: &Path) -> Result<()> {
    let _ = fs::remove_file(link);
    std::os::unix::fs::symlink(target, link)?;
    Ok(())
}

#[cfg(not(unix))]
fn create_symlink(_target: &str, _link: &Path) -> Result<()> {
    Ok(())
}

fn unique_sibling_path(target: &Path, suffix: &str) -> PathBuf {
    let pid = std::process::id();
    let seq = ATOMIC_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let file_name = target
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("binary");
    let tmp_name = format!(".{file_name}.{pid}.{seq}.{suffix}");
    match target.parent() {
        Some(parent) if !parent.as_os_str().is_empty() => parent.join(tmp_name),
        _ => PathBuf::from(tmp_name),
    }
}

#[cfg(windows)]
#[link(name = "kernel32")]
unsafe extern "system" {
    fn MoveFileExW(
        lp_existing_file_name: *const u16,
        lp_new_file_name: *const u16,
        dw_flags: u32,
    ) -> i32;
}

#[cfg(windows)]
const MOVEFILE_REPLACE_EXISTING: u32 = 0x0000_0001;
#[cfg(windows)]
const MOVEFILE_WRITE_THROUGH: u32 = 0x0000_0008;

#[cfg(windows)]
fn encode_wide_null(path: &Path) -> io::Result<Vec<u16>> {
    use std::os::windows::ffi::OsStrExt;

    let os = path.as_os_str();
    if os.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "empty path for atomic replace",
        ));
    }
    let mut wide = Vec::with_capacity(os.len().saturating_add(1));
    for unit in os.encode_wide() {
        if unit == 0 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "path contains interior NUL",
            ));
        }
        wide.push(unit);
    }
    wide.push(0);
    Ok(wide)
}

#[cfg(windows)]
fn move_file_ex(src: &Path, dst: &Path, flags: u32) -> io::Result<()> {
    let src_w = encode_wide_null(src)?;
    let dst_w = encode_wide_null(dst)?;
    // SAFETY: `src_w` and `dst_w` are valid, NUL-terminated UTF-16 buffers
    // that remain alive for the duration of the `MoveFileExW` call.
    let ok = unsafe { MoveFileExW(src_w.as_ptr(), dst_w.as_ptr(), flags) };
    if ok != 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

// `set_readonly(false)` is only used inside the `#[cfg(windows)]` block below, where it merely
// clears the read-only attribute. On Unix it would make the file world-writable, so it is
// never compiled there.
#[allow(clippy::permissions_set_readonly_false)]
#[cfg(windows)]
fn replace_file_atomically_inner(tmp: &Path, target: &Path) -> io::Result<()> {
    const ERROR_ACCESS_DENIED: i32 = 5;
    const ERROR_SHARING_VIOLATION: i32 = 32;
    const REPLACE_FLAGS: u32 = MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH;

    match move_file_ex(tmp, target, REPLACE_FLAGS) {
        Ok(()) => Ok(()),
        Err(mut first_err) => {
            // Never touch `target` if the temporary source file is absent.
            if !tmp.is_file() {
                return Err(first_err);
            }

            let target_meta = match fs::symlink_metadata(target) {
                Ok(meta) if meta.is_file() => meta,
                _ => return Err(first_err),
            };

            let mut cleared_readonly = false;
            if first_err.raw_os_error() == Some(ERROR_ACCESS_DENIED)
                && target_meta.permissions().readonly()
            {
                let mut perms = target_meta.permissions();
                perms.set_readonly(false);
                if fs::set_permissions(target, perms).is_ok() {
                    cleared_readonly = true;
                    match move_file_ex(tmp, target, REPLACE_FLAGS) {
                        Ok(()) => return Ok(()),
                        Err(retry_err) => first_err = retry_err,
                    }
                }
            }

            // Fallback for in-use binaries on Windows: move `target` to a unique `.bak` sibling
            // first, move `tmp` into place, and roll back `backup -> target` if moving `tmp` fails.
            if matches!(
                first_err.raw_os_error(),
                Some(ERROR_ACCESS_DENIED | ERROR_SHARING_VIOLATION)
            ) {
                let backup = unique_sibling_path(target, "bak");
                if move_file_ex(target, &backup, MOVEFILE_WRITE_THROUGH).is_ok() {
                    match move_file_ex(tmp, target, REPLACE_FLAGS) {
                        Ok(()) => {
                            let _ = fs::remove_file(&backup);
                            return Ok(());
                        }
                        Err(replace_err) => {
                            let _ = move_file_ex(&backup, target, REPLACE_FLAGS);
                            if cleared_readonly
                                && let Ok(meta) = fs::symlink_metadata(target)
                            {
                                let mut perms = meta.permissions();
                                perms.set_readonly(true);
                                let _ = fs::set_permissions(target, perms);
                            }
                            return Err(replace_err);
                        }
                    }
                }
            }

            if cleared_readonly
                && let Ok(meta) = fs::symlink_metadata(target)
            {
                let mut perms = meta.permissions();
                perms.set_readonly(true);
                let _ = fs::set_permissions(target, perms);
            }

            Err(first_err)
        }
    }
}

#[cfg(not(windows))]
fn replace_file_atomically_inner(tmp: &Path, target: &Path) -> io::Result<()> {
    fs::rename(tmp, target)?;
    if let Some(parent) = target.parent()
        && !parent.as_os_str().is_empty()
        && let Ok(dir) = File::open(parent)
    {
        let _ = dir.sync_all();
    }
    Ok(())
}

/// Atomically replaces `target` with `tmp` without removing `target` beforehand.
/// Always cleans up `tmp` on failure while leaving `target` intact.
pub(crate) fn replace_file_atomically(tmp: &Path, target: &Path) -> io::Result<()> {
    let res = replace_file_atomically_inner(tmp, target);
    if res.is_err() {
        let _ = fs::remove_file(tmp);
    }
    res
}

fn finish_atomic_replace(tmp: &Path, target: &Path) -> Result<()> {
    replace_file_atomically(tmp, target)?;
    Ok(())
}

fn write_atomic_with(
    target: &Path,
    write_fn: impl FnOnce(&mut File) -> io::Result<()>,
) -> Result<()> {
    let (tmp, mut f) = {
        let mut attempt = 0usize;
        loop {
            let candidate = unique_sibling_path(target, "tmp");
            match OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&candidate)
            {
                Ok(file) => break (candidate, file),
                Err(err) if err.kind() == io::ErrorKind::AlreadyExists && attempt < 32 => {
                    attempt += 1;
                }
                Err(err) => return Err(err.into()),
            }
        }
    };

    let write_res = (|| -> io::Result<()> {
        write_fn(&mut f)?;
        f.sync_all()?;
        Ok(())
    })();
    drop(f);

    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp);
        return Err(err.into());
    }

    finish_atomic_replace(&tmp, target)
}

fn write_raw_atomic(target: &Path, bytes: &[u8]) -> Result<()> {
    write_atomic_with(target, |f| f.write_all(bytes))
}

fn write_gzip_atomic(target: &Path, gz_bytes: &[u8]) -> Result<()> {
    write_atomic_with(target, |f| {
        let mut decoder = GzDecoder::new(gz_bytes);
        io::copy(&mut decoder, f)?;
        Ok(())
    })
}

#[cfg(unix)]
fn make_executable(path: &Path) -> Result<()> {
    use std::os::unix::fs::PermissionsExt;
    let mut perms = fs::metadata(path)?.permissions();
    perms.set_mode(0o755);
    fs::set_permissions(path, perms)?;
    Ok(())
}

#[cfg(not(unix))]
fn make_executable(_path: &Path) -> Result<()> {
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::Compression;
    use flate2::write::GzEncoder;
    use std::sync::atomic::{AtomicU64, Ordering};

    static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

    fn make_temp_dir(prefix: &str) -> PathBuf {
        let id = TEST_COUNTER.fetch_add(1, Ordering::SeqCst);
        let dir = std::env::temp_dir().join(format!(
            "download-any-bundled-test-{prefix}-{}-{id}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn build_test_bundle_gz(entries: &[(&str, u8, &[u8])]) -> Vec<u8> {
        let mut enc = GzEncoder::new(Vec::new(), Compression::fast());
        enc.write_all(BUNDLE_MAGIC).unwrap();
        enc.write_all(&(entries.len() as u32).to_le_bytes()).unwrap();
        for (rel, kind, data) in entries {
            let rel_bytes = rel.as_bytes();
            enc.write_all(&(rel_bytes.len() as u32).to_le_bytes()).unwrap();
            enc.write_all(rel_bytes).unwrap();
            enc.write_all(&[*kind]).unwrap();
            enc.write_all(&(data.len() as u64).to_le_bytes()).unwrap();
            enc.write_all(data).unwrap();
        }
        enc.finish().unwrap()
    }

    #[test]
    fn is_valid_binary_checks_file_existence_and_minimum_size() {
        let dir = make_temp_dir("valid-bin");
        let missing = dir.join("missing.exe");
        let tiny = dir.join("tiny.exe");
        let valid = dir.join("valid.exe");
        let subdir = dir.join("subdir");

        fs::write(&tiny, vec![0u8; 512]).unwrap();
        fs::write(&valid, vec![0x7fu8; 2048]).unwrap();
        fs::create_dir_all(&subdir).unwrap();

        assert!(!is_valid_binary(&missing));
        assert!(!is_valid_binary(&tiny));
        assert!(!is_valid_binary(&subdir));
        assert!(is_valid_binary(&valid));

        let _ = fs::remove_dir_all(&dir);
    }

    fn list_dir_file_names(dir: &Path) -> Vec<String> {
        let mut names: Vec<String> = fs::read_dir(dir)
            .unwrap()
            .flatten()
            .map(|e| e.file_name().to_string_lossy().to_string())
            .collect();
        names.sort();
        names
    }

    #[test]
    fn write_raw_and_gzip_atomic_create_and_replace_targets() {
        let dir = make_temp_dir("atomic-write");
        let raw_target = dir.join("tool.bin");

        write_raw_atomic(&raw_target, b"first-version").unwrap();
        assert_eq!(fs::read(&raw_target).unwrap(), b"first-version");

        write_raw_atomic(&raw_target, b"second-version-longer").unwrap();
        assert_eq!(fs::read(&raw_target).unwrap(), b"second-version-longer");
        assert_eq!(list_dir_file_names(&dir), vec!["tool.bin"]);

        let gz_target = dir.join("decompressed.bin");
        let mut enc = GzEncoder::new(Vec::new(), Compression::fast());
        enc.write_all(b"hello compressed payload").unwrap();
        let compressed = enc.finish().unwrap();

        write_gzip_atomic(&gz_target, &compressed).unwrap();
        assert_eq!(fs::read(&gz_target).unwrap(), b"hello compressed payload");

        // Corrupted gzip must fail and clean up its temp file
        let bad_target = dir.join("bad.bin");
        assert!(write_gzip_atomic(&bad_target, b"not-gzip-data").is_err());
        assert!(!bad_target.exists());
        assert_eq!(
            list_dir_file_names(&dir),
            vec!["decompressed.bin", "tool.bin"]
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn finish_atomic_replace_preserves_existing_target_on_error() {
        let dir = make_temp_dir("replace-preserve");
        let target = dir.join("yt-dlp.bin");
        fs::write(&target, b"original-working-binary").unwrap();

        // Missing temp source must fail WITHOUT deleting the existing destination.
        let missing_tmp = dir.join(".yt-dlp.bin.missing.tmp");
        assert!(finish_atomic_replace(&missing_tmp, &target).is_err());
        assert!(target.is_file());
        assert_eq!(fs::read(&target).unwrap(), b"original-working-binary");

        // Replacing an existing directory must fail, preserve the directory, and delete `tmp`.
        let dir_target = dir.join("occupied-dir");
        fs::create_dir_all(&dir_target).unwrap();
        let valid_tmp = dir.join(".occupied-dir.valid.tmp");
        fs::write(&valid_tmp, b"new-content").unwrap();
        assert!(finish_atomic_replace(&valid_tmp, &dir_target).is_err());
        assert!(dir_target.is_dir());
        assert!(!valid_tmp.exists());

        #[cfg(windows)]
        {
            use std::os::windows::fs::OpenOptionsExt;

            // Read-only target must still be replaced cleanly without residual temp/bak files.
            let ro_target = dir.join("readonly.bin");
            fs::write(&ro_target, b"old-readonly").unwrap();
            let mut perms = fs::metadata(&ro_target).unwrap().permissions();
            perms.set_readonly(true);
            fs::set_permissions(&ro_target, perms).unwrap();

            write_raw_atomic(&ro_target, b"new-after-readonly").unwrap();
            assert_eq!(fs::read(&ro_target).unwrap(), b"new-after-readonly");

            // Exclusively locked target (share_mode = 0) must fail without deleting or corrupting it.
            let locked_target = dir.join("locked.bin");
            fs::write(&locked_target, b"locked-original-bytes").unwrap();
            let lock_handle = OpenOptions::new()
                .read(true)
                .share_mode(0)
                .open(&locked_target)
                .unwrap();

            let err = write_raw_atomic(&locked_target, b"attempted-overwrite");
            assert!(err.is_err(), "overwrite of exclusively locked file must fail");
            drop(lock_handle);

            assert_eq!(fs::read(&locked_target).unwrap(), b"locked-original-bytes");
            let remaining = list_dir_file_names(&dir);
            assert!(
                !remaining.iter().any(|n| n.ends_with(".tmp") || n.ends_with(".bak")),
                "no residual temp or backup files should remain: {remaining:?}"
            );
        }

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn runtime_dir_resolution_never_falls_back_to_generic_shared_temp_dir() {
        let dir = make_temp_dir("runtime-dir");
        let fake_data = dir.join("local-data");
        let fake_cache = dir.join("cache");
        let fake_home = dir.join("home");
        let fake_temp = dir.join("temp");
        fs::create_dir_all(&fake_temp).unwrap();

        // 1. Primary: data_local_dir
        let r1 = resolve_runtime_dir_with_fallback(
            Some(fake_data.clone()),
            Some(fake_cache.clone()),
            Some(fake_home.clone()),
            || unreachable!("should not use temp fallback"),
        )
        .unwrap();
        assert_eq!(r1, fake_data.join("download-any").join("runtime"));

        // 2. Fallback 1: cache_dir
        let r2 = resolve_runtime_dir_with_fallback(
            None,
            Some(fake_cache.clone()),
            Some(fake_home.clone()),
            || unreachable!("should not use temp fallback"),
        )
        .unwrap();
        assert_eq!(r2, fake_cache.join("download-any").join("runtime"));

        // 3. Fallback 2: home_dir/.local/share/download-any/runtime
        let r3 = resolve_runtime_dir_with_fallback(
            None,
            None,
            Some(fake_home.clone()),
            || unreachable!("should not use temp fallback"),
        )
        .unwrap();
        assert_eq!(
            r3,
            fake_home
                .join(".local")
                .join("share")
                .join("download-any")
                .join("runtime")
        );

        // 4. Last-resort fallback: per-user isolated dir inside temp_dir, NEVER `<temp>/download-any/runtime`
        let generic_shared = fake_temp.join("download-any").join("runtime");
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;

            let uid = current_unix_uid();
            let r4 = resolve_runtime_dir_with_fallback(None, None, None, || {
                prepare_private_temp_runtime_dir(&fake_temp, uid)
            })
            .unwrap();
            assert_ne!(r4, generic_shared);
            let parent = r4.parent().unwrap();
            assert!(parent.is_dir());
            assert_eq!(parent.file_name().unwrap(), format!("download-any-uid-{uid}").as_str());
            let meta = fs::symlink_metadata(parent).unwrap();
            assert!(!meta.file_type().is_symlink());
            assert_eq!(meta.mode() & 0o777, 0o700);

            // Reject a symlink placed at the private user base path.
            let symlink_temp = dir.join("temp-symlink");
            fs::create_dir_all(&symlink_temp).unwrap();
            let target_dir = dir.join("decoy");
            fs::create_dir_all(&target_dir).unwrap();
            let link_path = symlink_temp.join(format!("download-any-uid-{uid}"));
            std::os::unix::fs::symlink(&target_dir, &link_path).unwrap();
            assert!(prepare_private_temp_runtime_dir(&symlink_temp, uid).is_err());
        }
        #[cfg(not(unix))]
        {
            let r4_alice = resolve_runtime_dir_with_fallback(None, None, None, || {
                prepare_private_temp_runtime_dir(&fake_temp, Some("Alice"))
            })
            .unwrap();
            let r4_bob = resolve_runtime_dir_with_fallback(None, None, None, || {
                prepare_private_temp_runtime_dir(&fake_temp, Some("Bob"))
            })
            .unwrap();
            let r4_blank = resolve_runtime_dir_with_fallback(None, None, None, || {
                prepare_private_temp_runtime_dir(&fake_temp, Some("   "))
            })
            .unwrap();

            assert_ne!(r4_alice, generic_shared);
            assert_ne!(r4_bob, generic_shared);
            assert_ne!(r4_blank, generic_shared);
            assert_ne!(r4_alice, r4_bob);
            assert!(r4_alice.starts_with(&fake_temp));
            assert!(r4_alice.parent().unwrap().is_dir());
            assert!(r4_bob.parent().unwrap().is_dir());
            assert!(r4_blank.parent().unwrap().is_dir());

            // Non-directory file occupying the user-scoped base path must be rejected.
            let poisoned_temp = dir.join("temp-poisoned");
            fs::create_dir_all(&poisoned_temp).unwrap();
            let poisoned_base = poisoned_temp.join(private_user_temp_dir_name(Some("Mallory")));
            fs::write(&poisoned_base, b"not-a-directory").unwrap();
            assert!(prepare_private_temp_runtime_dir(&poisoned_temp, Some("Mallory")).is_err());
        }

        // Actual `runtime_dir()` must never resolve to `<temp_dir>/download-any/runtime`.
        let actual = runtime_dir().unwrap();
        assert_ne!(actual, std::env::temp_dir().join("download-any").join("runtime"));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn extract_bundle_atomic_unpacks_files_and_rejects_corrupt_archives() {
        let dir = make_temp_dir("bundle");
        let final_dir = dir.join("ffmpeg-test");
        let payload_bin = vec![0xABu8; 2048];
        let payload_dll = b"shared-library-bytes".as_slice();
        let gz = build_test_bundle_gz(&[
            ("bin/ffmpeg.exe", KIND_EXEC, &payload_bin),
            ("bin/avutil.dll", KIND_FILE, payload_dll),
        ]);

        extract_bundle_atomic(&dir, &final_dir, &gz).unwrap();
        assert!(final_dir.join(BUNDLE_COMPLETE_MARKER).is_file());
        assert_eq!(fs::read(final_dir.join("bin/ffmpeg.exe")).unwrap(), payload_bin);
        assert_eq!(fs::read(final_dir.join("bin/avutil.dll")).unwrap(), payload_dll);

        // Invalid magic header must fail cleanly without creating target
        let mut bad_enc = GzEncoder::new(Vec::new(), Compression::fast());
        bad_enc.write_all(b"BADMAGIC").unwrap();
        let bad_gz = bad_enc.finish().unwrap();
        let bad_final = dir.join("ffmpeg-bad");
        assert!(extract_bundle_atomic(&dir, &bad_final, &bad_gz).is_err());
        assert!(!bad_final.exists());

        // Unknown entry kind must fail cleanly
        let unknown_kind_gz = build_test_bundle_gz(&[("bin/weird", 99, b"data")]);
        let bad_kind_dir = dir.join("ffmpeg-bad-kind");
        assert!(extract_bundle_atomic(&dir, &bad_kind_dir, &unknown_kind_gz).is_err());
        assert!(!bad_kind_dir.exists());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn should_replace_ytdlp_compares_actual_versions() {
        // Newer bundled version upgrades older installed version (even if previously self-updated)
        assert!(should_replace_ytdlp_with_bundled(
            Some("2025.12.01"),
            Some("2026.03.13")
        ));
        assert!(should_replace_ytdlp_with_bundled(
            Some("2026.03.13"),
            Some("2026.03.13.1")
        ));
        // Equal or newer installed version is preserved
        assert!(!should_replace_ytdlp_with_bundled(
            Some("2026.03.13"),
            Some("2026.03.13")
        ));
        assert!(!should_replace_ytdlp_with_bundled(
            Some("2026.04.01"),
            Some("2026.03.13")
        ));
        // Unparseable or missing installed version is replaced
        assert!(should_replace_ytdlp_with_bundled(None, Some("2026.03.13")));
        assert!(should_replace_ytdlp_with_bundled(
            Some("desconocida"),
            Some("2026.03.13")
        ));
        // Valid installed version is preserved if bundled probe failed
        assert!(!should_replace_ytdlp_with_bundled(
            Some("2026.03.13"),
            None
        ));
    }

    #[test]
    fn cleanup_obsolete_runtime_dirs_removes_only_stale_hash_directories() {
        let dir = make_temp_dir("obsolete-runtime");
        let old_ffmpeg = dir.join("ffmpeg-aaaa1111");
        let cur_ffmpeg = dir.join("ffmpeg-bbbb2222");
        let old_qjs = dir.join("qjs-cccc3333");
        let cur_qjs = dir.join("qjs-dddd4444");
        let ytdlp_dir = dir.join("ytdlp");
        let stray_file = dir.join("ffmpeg-not-a-dir");

        for d in [&old_ffmpeg, &cur_ffmpeg, &old_qjs, &cur_qjs, &ytdlp_dir] {
            fs::create_dir_all(d).unwrap();
            fs::write(d.join("marker.txt"), b"x").unwrap();
        }
        fs::write(&stray_file, b"file").unwrap();

        let removed = cleanup_obsolete_runtime_dirs(&dir, "ffmpeg-bbbb2222", Some("qjs-dddd4444"));
        assert_eq!(removed, 2);
        assert!(!old_ffmpeg.exists());
        assert!(!old_qjs.exists());
        assert!(cur_ffmpeg.is_dir());
        assert!(cur_qjs.is_dir());
        assert!(ytdlp_dir.is_dir());
        assert!(stray_file.is_file());

        // When no qjs is bundled, all qjs-* dirs are pruned
        let removed_qjs = cleanup_obsolete_runtime_dirs(&dir, "ffmpeg-bbbb2222", None);
        assert_eq!(removed_qjs, 1);
        assert!(!cur_qjs.exists());
        assert!(cur_ffmpeg.is_dir());

        let _ = fs::remove_dir_all(&dir);
    }
}
