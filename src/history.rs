use crate::utils::{hidden_command, open_path_in_os};
use anyhow::{Context, Result, bail};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::fmt::Write as _;
use std::fs::{self, OpenOptions};
use std::io::Write as _;
use std::path::{Component, Path, PathBuf};
use std::process::Stdio;
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

const MAX_ITEMS: usize = 500;
const MANIFEST_VERSION: u32 = 1;
const MANIFEST_FILE_NAME: &str = "managed_downloads.json";

static MANIFEST_LOCK: Mutex<()> = Mutex::new(());
static MANIFEST_TMP_COUNTER: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
struct ManagedEntry {
    normalized_key: String,
    path: String,
    recorded_at_unix: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct ManagedDownloadsManifest {
    version: u32,
    entries: Vec<ManagedEntry>,
}

enum ManifestLoadState {
    Loaded(ManagedDownloadsManifest),
    Missing,
    Corrupt,
}

fn current_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn managed_manifest_path() -> Option<PathBuf> {
    dirs::data_local_dir().map(|d| d.join("download-any").join(MANIFEST_FILE_NAME))
}

fn lexically_clean_path(path: &Path) -> PathBuf {
    let abs = if path.is_absolute() {
        path.to_path_buf()
    } else if let Ok(cwd) = std::env::current_dir() {
        cwd.join(path)
    } else {
        path.to_path_buf()
    };

    let mut out = PathBuf::new();
    for comp in abs.components() {
        match comp {
            Component::CurDir => {}
            Component::ParentDir => {
                out.pop();
            }
            other => out.push(other.as_os_str()),
        }
    }
    out
}

fn normalize_path_string(raw: &str, is_windows: bool) -> String {
    if is_windows {
        let mut s = raw.replace('/', "\\");
        let bytes = s.as_bytes();
        if bytes.len() >= 8 && bytes[..8].eq_ignore_ascii_case(br"\\?\unc\") {
            s = format!(r"\\{}", &s[8..]);
        } else if let Some(stripped) = s.strip_prefix(r"\\?\") {
            s = stripped.to_string();
        }

        let is_unc = s.starts_with(r"\\");
        let mut collapsed = String::with_capacity(s.len());
        let rest = if is_unc {
            collapsed.push_str(r"\\");
            s.trim_start_matches('\\')
        } else {
            s.as_str()
        };

        let mut prev_sep = false;
        for ch in rest.chars() {
            if ch == '\\' {
                if !prev_sep {
                    collapsed.push('\\');
                    prev_sep = true;
                }
            } else {
                collapsed.push(ch);
                prev_sep = false;
            }
        }

        while collapsed.ends_with('\\') && collapsed.len() > 1 {
            let bytes = collapsed.as_bytes();
            let is_drive_root = collapsed.len() == 3
                && bytes[0].is_ascii_alphabetic()
                && bytes[1] == b':'
                && bytes[2] == b'\\';
            if is_drive_root || collapsed == r"\\" {
                break;
            }
            collapsed.pop();
        }

        collapsed.to_lowercase()
    } else {
        let mut collapsed = String::with_capacity(raw.len());
        let mut prev_sep = false;
        for ch in raw.chars() {
            if ch == '/' {
                if !prev_sep {
                    collapsed.push('/');
                    prev_sep = true;
                }
            } else {
                collapsed.push(ch);
                prev_sep = false;
            }
        }
        while collapsed.ends_with('/') && collapsed.len() > 1 {
            collapsed.pop();
        }
        collapsed
    }
}

fn normalize_managed_path(path: &Path) -> String {
    let cleaned = lexically_clean_path(path);
    let resolved = if let Ok(canon) = fs::canonicalize(&cleaned) {
        canon
    } else {
        // Walk up ancestors until we find the deepest existing directory so symlinks
        // and Windows 8.3 short paths (e.g. `RUNNER~1` -> `runneradmin`) still resolve
        // consistently even after a file and its parent directory have been removed.
        let mut suffix: Vec<std::ffi::OsString> = Vec::new();
        let mut cursor = cleaned.as_path();
        let mut anchored: Option<PathBuf> = None;
        while let Some(file_name) = cursor.file_name() {
            suffix.push(file_name.to_os_string());
            let Some(parent) = cursor.parent() else {
                break;
            };
            if parent.as_os_str().is_empty() {
                break;
            }
            if let Ok(canon_parent) = fs::canonicalize(parent) {
                let mut rebuilt = canon_parent;
                for part in suffix.iter().rev() {
                    rebuilt.push(part);
                }
                anchored = Some(rebuilt);
                break;
            }
            cursor = parent;
        }
        anchored.unwrap_or(cleaned)
    };

    normalize_path_string(&resolved.to_string_lossy(), cfg!(windows))
}

fn normalized_parent_dir(normalized_key: &str, is_windows: bool) -> Option<String> {
    let sep = if is_windows { '\\' } else { '/' };
    let idx = normalized_key.rfind(sep)?;
    if is_windows {
        if idx == 0 {
            return Some(r"\".to_string());
        }
        let prefix = &normalized_key[..idx];
        if prefix.len() == 2
            && prefix.as_bytes()[0].is_ascii_alphabetic()
            && prefix.as_bytes()[1] == b':'
        {
            return Some(format!(r"{prefix}\"));
        }
        if prefix == r"\" {
            return None;
        }
        Some(prefix.to_string())
    } else if idx == 0 {
        Some("/".to_string())
    } else {
        Some(normalized_key[..idx].to_string())
    }
}

fn load_manifest_locked(manifest_path: &Path) -> ManifestLoadState {
    let raw = match fs::read_to_string(manifest_path) {
        Ok(content) => content,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
            return ManifestLoadState::Missing;
        }
        Err(_) => return ManifestLoadState::Corrupt,
    };

    let Ok(manifest) = serde_json::from_str::<ManagedDownloadsManifest>(&raw) else {
        return ManifestLoadState::Corrupt;
    };

    if manifest.version != MANIFEST_VERSION {
        return ManifestLoadState::Corrupt;
    }

    ManifestLoadState::Loaded(manifest)
}

fn write_manifest_atomic_locked(
    manifest_path: &Path,
    manifest: &ManagedDownloadsManifest,
) -> Result<()> {
    let parent = manifest_path
        .parent()
        .context("No se pudo determinar la carpeta del manifiesto.")?;
    fs::create_dir_all(parent).context("No se pudo crear la carpeta del manifiesto.")?;

    let mut sorted = manifest.clone();
    sorted
        .entries
        .sort_by(|a, b| a.normalized_key.cmp(&b.normalized_key));
    let payload =
        serde_json::to_vec_pretty(&sorted).context("No se pudo serializar el manifiesto.")?;

    let base_name = manifest_path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or(MANIFEST_FILE_NAME);
    let seq = MANIFEST_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let tmp_path = parent.join(format!(".{base_name}.tmp.{}.{seq}", std::process::id()));

    let write_res = (|| -> Result<()> {
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp_path)
            .context("No se pudo crear el archivo temporal del manifiesto.")?;
        file.write_all(&payload)
            .context("No se pudo escribir el manifiesto temporal.")?;
        file.sync_all()
            .context("No se pudo sincronizar el manifiesto temporal.")?;
        Ok(())
    })();

    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }

    if let Err(err) = fs::rename(&tmp_path, manifest_path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(err).context("No se pudo reemplazar el manifiesto de descargas.");
    }

    Ok(())
}

fn register_managed_download_in_at(manifest_path: &Path, path: &Path, now_unix: u64) {
    let key = normalize_managed_path(path);
    if key.is_empty() {
        return;
    }
    let path_str = path.to_string_lossy().to_string();

    let _guard = MANIFEST_LOCK
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    let mut manifest = match load_manifest_locked(manifest_path) {
        ManifestLoadState::Loaded(m) => m,
        ManifestLoadState::Missing => ManagedDownloadsManifest {
            version: MANIFEST_VERSION,
            entries: Vec::new(),
        },
        ManifestLoadState::Corrupt => {
            if let Some(parent) = manifest_path.parent() {
                let base_name = manifest_path
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or(MANIFEST_FILE_NAME);
                let backup = parent.join(format!("{base_name}.corrupt.{now_unix}"));
                let _ = fs::rename(manifest_path, backup);
            }
            ManagedDownloadsManifest {
                version: MANIFEST_VERSION,
                entries: Vec::new(),
            }
        }
    };

    if let Some(existing) = manifest
        .entries
        .iter_mut()
        .find(|entry| entry.normalized_key == key)
    {
        existing.path = path_str;
        existing.recorded_at_unix = now_unix;
    } else {
        manifest.entries.push(ManagedEntry {
            normalized_key: key,
            path: path_str,
            recorded_at_unix: now_unix,
        });
    }

    let _ = write_manifest_atomic_locked(manifest_path, &manifest);
}

pub fn register_managed_download_in(manifest_path: &Path, path: &Path) {
    register_managed_download_in_at(manifest_path, path, current_unix_secs());
}

/// Records a file created by Download Any (download or video trim) in the managed manifest
/// so auto-delete can safely identify app-owned files without touching personal files.
pub fn register_managed_download(path: &Path) {
    if let Some(manifest_path) = managed_manifest_path() {
        register_managed_download_in(&manifest_path, path);
    }
}

fn update_manifest_on_rename(manifest_path: &Path, old_key: &str, new_path: &Path) {
    let new_key = normalize_managed_path(new_path);
    if old_key.is_empty() || new_key.is_empty() {
        return;
    }
    let new_path_str = new_path.to_string_lossy().to_string();

    let _guard = MANIFEST_LOCK
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    let ManifestLoadState::Loaded(mut manifest) = load_manifest_locked(manifest_path) else {
        return;
    };

    let Some(pos) = manifest
        .entries
        .iter()
        .position(|entry| entry.normalized_key == old_key)
    else {
        // Never add previously unmanaged files to the manifest on rename.
        return;
    };

    let recorded_at_unix = manifest.entries[pos].recorded_at_unix;
    manifest.entries.remove(pos);
    manifest
        .entries
        .retain(|entry| entry.normalized_key != new_key);
    manifest.entries.push(ManagedEntry {
        normalized_key: new_key,
        path: new_path_str,
        recorded_at_unix,
    });

    let _ = write_manifest_atomic_locked(manifest_path, &manifest);
}

fn remove_from_manifest(manifest_path: &Path, key: &str) {
    if key.is_empty() {
        return;
    }

    let _guard = MANIFEST_LOCK
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    let ManifestLoadState::Loaded(mut manifest) = load_manifest_locked(manifest_path) else {
        return;
    };

    let before = manifest.entries.len();
    manifest
        .entries
        .retain(|entry| entry.normalized_key != key);
    if manifest.entries.len() != before {
        let _ = write_manifest_atomic_locked(manifest_path, &manifest);
    }
}

#[derive(Debug, Clone)]
pub struct DownloadItem {
    pub path: PathBuf,
    pub file_name: String,
    pub size_bytes: u64,
    pub downloaded_at_unix: u64,
}

fn thumbnail_cache_path_in(thumbs_dir: &Path, file_path: &Path) -> PathBuf {
    let mut hasher = Sha256::new();
    hasher.update(file_path.to_string_lossy().as_bytes());
    let digest = hasher.finalize();

    let mut short_hash = String::with_capacity(16);
    for byte in &digest[..8] {
        let _ = write!(&mut short_hash, "{byte:02x}");
    }

    thumbs_dir.join(format!("{short_hash}.png"))
}

fn thumbnail_cache_dir() -> Option<PathBuf> {
    dirs::data_local_dir().map(|d| d.join("download-any").join("thumbs"))
}

pub fn thumbnail_cache_path(file_path: &Path) -> Option<PathBuf> {
    thumbnail_cache_dir().map(|dir| thumbnail_cache_path_in(&dir, file_path))
}

fn is_valid_thumbnail(path: &Path) -> bool {
    path.is_file() && fs::metadata(path).is_ok_and(|m| m.len() > 100)
}

fn run_ffmpeg_thumbnail(ffmpeg_path: &Path, file_path: &Path, thumb_path: &Path, seek_1s: bool) {
    let mut cmd = hidden_command(ffmpeg_path);
    cmd.args(["-y", "-loglevel", "error"]);
    if seek_1s {
        cmd.args(["-ss", "00:00:01"]);
    }
    cmd.arg("-i")
        .arg(file_path)
        .args([
            "-frames:v",
            "1",
            "-vf",
            "scale=160:96:force_original_aspect_ratio=increase,crop=160:96",
        ])
        .arg(thumb_path)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());

    let _ = cmd.status();
}

fn is_windows_reserved_stem(name: &str) -> bool {
    let base = name.split('.').next().unwrap_or(name).trim_end();
    let upper = base.to_ascii_uppercase();
    matches!(
        upper.as_str(),
        "CON"
            | "PRN"
            | "AUX"
            | "NUL"
            | "COM1"
            | "COM2"
            | "COM3"
            | "COM4"
            | "COM5"
            | "COM6"
            | "COM7"
            | "COM8"
            | "COM9"
            | "LPT1"
            | "LPT2"
            | "LPT3"
            | "LPT4"
            | "LPT5"
            | "LPT6"
            | "LPT7"
            | "LPT8"
            | "LPT9"
    )
}

pub fn ensure_thumbnail(file_path: &Path, ffmpeg_path: &Path) -> Option<PathBuf> {
    if !file_path.is_file() {
        return None;
    }

    let thumb_path = thumbnail_cache_path(file_path)?;
    if is_valid_thumbnail(&thumb_path) {
        return Some(thumb_path);
    }

    let parent = thumb_path.parent()?;
    let _ = fs::create_dir_all(parent);

    let base_name = thumb_path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("thumb.png");
    let seq = MANIFEST_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let tmp_thumb = parent.join(format!(".{base_name}.{}.{seq}.tmp.png", std::process::id()));

    run_ffmpeg_thumbnail(ffmpeg_path, file_path, &tmp_thumb, true);
    if !is_valid_thumbnail(&tmp_thumb) {
        let _ = fs::remove_file(&tmp_thumb);
        run_ffmpeg_thumbnail(ffmpeg_path, file_path, &tmp_thumb, false);
    }

    if is_valid_thumbnail(&tmp_thumb) {
        if crate::bundled::replace_file_atomically(&tmp_thumb, &thumb_path).is_ok()
            || is_valid_thumbnail(&thumb_path)
        {
            Some(thumb_path)
        } else {
            None
        }
    } else {
        let _ = fs::remove_file(&tmp_thumb);
        None
    }
}

pub fn format_file_size(bytes: u64) -> String {
    const KB: f64 = 1024.0;
    const MB: f64 = 1024.0 * 1024.0;
    const GB: f64 = 1024.0 * 1024.0 * 1024.0;

    let b = bytes as f64;
    if bytes < 1024 {
        format!("{bytes} B")
    } else if b < MB {
        format!("{:.1} KB", b / KB)
    } else if b < GB {
        format!("{:.1} MB", b / MB)
    } else {
        format!("{:.2} GB", b / GB)
    }
}

pub fn is_supported_media_file_name(name: &str) -> bool {
    let trimmed = name.trim();
    if trimmed.is_empty() || trimmed.starts_with('.') {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    if lower == "error-log.txt"
        || lower.ends_with(".part")
        || lower.ends_with(".ytdl")
        || lower.ends_with(".temp")
    {
        return false;
    }
    let Some(ext) = lower.rsplit_once('.').map(|(_, ext)| ext) else {
        return false;
    };
    matches!(
        ext,
        "mp4" | "mkv" | "webm" | "mov" | "m4v" | "gif" | "mp3" | "m4a" | "opus" | "flac" | "wav"
    )
}

fn scan_downloads_in_dir_uncapped(dir: &Path) -> Option<Vec<DownloadItem>> {
    let entries = fs::read_dir(dir).ok()?;

    let mut items = Vec::new();
    for entry in entries.flatten() {
        let path = entry.path();
        let Ok(meta) = entry.metadata() else {
            continue;
        };
        if !meta.is_file() {
            continue;
        }
        let Some(file_name) = path
            .file_name()
            .and_then(|n| n.to_str())
            .map(ToString::to_string)
        else {
            continue;
        };
        if !is_supported_media_file_name(&file_name) {
            continue;
        }
        let downloaded_at_unix = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_secs())
            .unwrap_or(0);

        items.push(DownloadItem {
            path,
            file_name,
            size_bytes: meta.len(),
            downloaded_at_unix,
        });
    }

    Some(items)
}

/// Scans the downloads directory directly for supported media files (matching Android behavior),
/// ordered by last modified time descending, capped at `MAX_ITEMS`.
pub fn list_downloads_in_dir(dir: &Path) -> Vec<DownloadItem> {
    let Some(mut items) = scan_downloads_in_dir_uncapped(dir) else {
        return Vec::new();
    };

    items.sort_by(|a, b| {
        b.downloaded_at_unix
            .cmp(&a.downloaded_at_unix)
            .then_with(|| a.file_name.cmp(&b.file_name))
    });
    items.truncate(MAX_ITEMS);
    items
}

fn rename_download_in(
    thumbs_dir: Option<&Path>,
    manifest_path: Option<&Path>,
    old_path: &Path,
    new_name_raw: &str,
) -> Result<PathBuf> {
    let trimmed = new_name_raw.trim();
    if trimmed.is_empty() {
        bail!("El nombre del archivo no puede estar vacío.");
    }
    if trimmed == "."
        || trimmed == ".."
        || trimmed.ends_with('.')
        || trimmed.chars().any(|c| {
            c.is_control()
                || matches!(
                    c,
                    '/' | '\\' | '<' | '>' | ':' | '"' | '|' | '?' | '*' | '\0'
                )
        })
    {
        bail!("El nombre del archivo contiene caracteres no permitidos.");
    }

    let parent = old_path
        .parent()
        .context("No se pudo determinar la carpeta del archivo.")?;

    let new_has_ext = Path::new(trimmed)
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| !e.is_empty());

    let final_name = if !new_has_ext {
        if let Some(ext) = old_path
            .extension()
            .and_then(|e| e.to_str())
            .filter(|e| !e.is_empty())
        {
            format!("{trimmed}.{ext}")
        } else {
            trimmed.to_string()
        }
    } else {
        trimmed.to_string()
    };

    if is_windows_reserved_stem(&final_name) {
        bail!("El nombre del archivo es un nombre reservado del sistema.");
    }

    let new_path = parent.join(&final_name);
    if new_path == old_path {
        return Ok(new_path);
    }
    if new_path.exists() {
        bail!("Ya existe un archivo con ese nombre.");
    }

    let old_key = manifest_path.map(|_| normalize_managed_path(old_path));

    fs::rename(old_path, &new_path).context("No se pudo renombrar el archivo.")?;

    if let Some(td) = thumbs_dir {
        let old_thumb = thumbnail_cache_path_in(td, old_path);
        if old_thumb.is_file() {
            let new_thumb = thumbnail_cache_path_in(td, &new_path);
            let _ = fs::rename(&old_thumb, &new_thumb);
        }
    }

    if let (Some(mp), Some(key)) = (manifest_path, old_key.as_deref()) {
        update_manifest_on_rename(mp, key, &new_path);
    }

    Ok(new_path)
}

pub fn rename_download(old_path: &Path, new_name_raw: &str) -> Result<PathBuf> {
    let thumbs_dir = thumbnail_cache_dir();
    let manifest_path = managed_manifest_path();
    rename_download_in(
        thumbs_dir.as_deref(),
        manifest_path.as_deref(),
        old_path,
        new_name_raw,
    )
}

fn delete_download_file_and_thumb(thumbs_dir: Option<&Path>, path: &Path) -> Result<()> {
    match fs::remove_file(path) {
        Ok(()) => {}
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {}
        Err(err) => return Err(err).context("No se pudo borrar el archivo."),
    }

    if let Some(td) = thumbs_dir {
        let thumb_path = thumbnail_cache_path_in(td, path);
        let _ = fs::remove_file(thumb_path);
    }

    Ok(())
}

fn delete_download_in(
    thumbs_dir: Option<&Path>,
    manifest_path: Option<&Path>,
    path: &Path,
) -> Result<()> {
    let key = manifest_path.map(|_| normalize_managed_path(path));
    delete_download_file_and_thumb(thumbs_dir, path)?;

    if let (Some(mp), Some(k)) = (manifest_path, key.as_deref()) {
        remove_from_manifest(mp, k);
    }

    Ok(())
}

pub fn delete_download(path: &Path) -> Result<()> {
    let thumbs_dir = thumbnail_cache_dir();
    let manifest_path = managed_manifest_path();
    delete_download_in(thumbs_dir.as_deref(), manifest_path.as_deref(), path)
}

fn is_managed_item_expired(
    item: &DownloadItem,
    entry: &ManagedEntry,
    max_age_secs: u64,
    now_unix: u64,
) -> bool {
    let effective_ts = if item.downloaded_at_unix > 0 {
        item.downloaded_at_unix
    } else {
        entry.recorded_at_unix
    };
    effective_ts > 0 && now_unix.saturating_sub(effective_ts) >= max_age_secs
}

fn load_managed_map_snapshot(manifest_path: &Path) -> HashMap<String, ManagedEntry> {
    let _guard = MANIFEST_LOCK
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    match load_manifest_locked(manifest_path) {
        ManifestLoadState::Loaded(manifest) => manifest
            .entries
            .into_iter()
            .filter(|e| !e.normalized_key.is_empty())
            .map(|e| (e.normalized_key.clone(), e))
            .collect(),
        ManifestLoadState::Missing | ManifestLoadState::Corrupt => HashMap::new(),
    }
}

fn count_expired_managed_downloads_with_manifest(
    dir: &Path,
    manifest_path: &Path,
    max_age_secs: u64,
    now_unix: u64,
) -> usize {
    if max_age_secs == 0 || !dir.is_dir() {
        return 0;
    }
    let managed = load_managed_map_snapshot(manifest_path);
    if managed.is_empty() {
        return 0;
    }
    let Some(items) = scan_downloads_in_dir_uncapped(dir) else {
        return 0;
    };

    items
        .iter()
        .filter(|item| {
            let key = normalize_managed_path(&item.path);
            managed
                .get(&key)
                .is_some_and(|entry| is_managed_item_expired(item, entry, max_age_secs, now_unix))
        })
        .count()
}

/// Counts app-managed downloads in `dir` that currently exceed `max_age_secs` (read-only).
pub fn count_expired_managed_downloads_in_dir(dir: &Path, max_age_secs: u64) -> usize {
    let Some(manifest_path) = managed_manifest_path() else {
        return 0;
    };
    count_expired_managed_downloads_with_manifest(dir, &manifest_path, max_age_secs, current_unix_secs())
}

fn cleanup_expired_downloads_with_manifest(
    dir: &Path,
    thumbs_dir: Option<&Path>,
    manifest_path: &Path,
    max_age_secs: u64,
    now_unix: u64,
) -> usize {
    if max_age_secs == 0 || !dir.is_dir() {
        return 0;
    }
    let managed = load_managed_map_snapshot(manifest_path);
    if managed.is_empty() {
        return 0;
    }
    let Some(items) = scan_downloads_in_dir_uncapped(dir) else {
        return 0;
    };

    let mut deleted_count = 0usize;
    let mut deleted_keys = HashSet::new();

    for item in items {
        let key = normalize_managed_path(&item.path);
        let Some(entry) = managed.get(&key) else {
            continue;
        };
        if is_managed_item_expired(&item, entry, max_age_secs, now_unix)
            && delete_download_file_and_thumb(thumbs_dir, &item.path).is_ok()
        {
            deleted_count += 1;
            deleted_keys.insert(key);
        }
    }

    // Update manifest atomically: remove deleted entries and prune stale entries that
    // belong directly to `dir` (only because `dir.is_dir()` and `read_dir` succeeded).
    let dir_key = normalize_managed_path(dir);
    let _guard = MANIFEST_LOCK
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    if let ManifestLoadState::Loaded(mut manifest) = load_manifest_locked(manifest_path) {
        let before = manifest.entries.len();
        manifest.entries.retain(|entry| {
            if deleted_keys.contains(&entry.normalized_key) {
                return false;
            }
            if dir.is_dir()
                && normalized_parent_dir(&entry.normalized_key, cfg!(windows)).as_deref()
                    == Some(dir_key.as_str())
                && !Path::new(&entry.path).exists()
            {
                return false;
            }
            true
        });
        if manifest.entries.len() != before {
            let _ = write_manifest_atomic_locked(manifest_path, &manifest);
        }
    }

    deleted_count
}

/// Removes only app-managed supported media files in `dir` older than `max_age_secs`.
/// Fails closed (deletes 0 files) if the managed manifest is missing or corrupt.
pub fn cleanup_expired_downloads_in_dir(dir: &Path, max_age_secs: u64) -> usize {
    let Some(manifest_path) = managed_manifest_path() else {
        return 0;
    };
    let thumbs_dir = thumbnail_cache_dir();
    cleanup_expired_downloads_with_manifest(
        dir,
        thumbs_dir.as_deref(),
        &manifest_path,
        max_age_secs,
        current_unix_secs(),
    )
}

pub fn open_downloaded_file(path: &Path) {
    open_path_in_os(path, false);
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

    fn make_temp_dir(prefix: &str) -> PathBuf {
        let id = TEST_COUNTER.fetch_add(1, Ordering::SeqCst);
        let dir = std::env::temp_dir().join(format!(
            "download-any-history-test-{prefix}-{}-{id}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn formats_file_sizes_human_readably() {
        assert_eq!(format_file_size(0), "0 B");
        assert_eq!(format_file_size(842), "842 B");
        assert_eq!(format_file_size(12_698), "12.4 KB");
        assert_eq!(format_file_size(14_889_779), "14.2 MB");
        assert_eq!(format_file_size(1_449_551_462), "1.35 GB");
    }

    #[test]
    fn scans_folder_for_supported_media_and_ignores_temp_files() {
        let dir = make_temp_dir("scan");
        fs::write(dir.join("clip.mp4"), b"video").unwrap();
        fs::write(dir.join("anim.gif"), b"gif").unwrap();
        fs::write(dir.join("song.mp3"), b"audio").unwrap();
        fs::write(dir.join("error-log.txt"), b"log").unwrap();
        fs::write(dir.join("partial.mp4.part"), b"part").unwrap();
        fs::write(dir.join(".hidden.mp4"), b"hidden").unwrap();
        fs::write(dir.join("notes.pdf"), b"pdf").unwrap();
        fs::create_dir_all(dir.join("subfolder.mp4")).unwrap();

        let items = list_downloads_in_dir(&dir);
        let names: Vec<&str> = items.iter().map(|i| i.file_name.as_str()).collect();
        assert_eq!(items.len(), 3);
        assert!(names.contains(&"clip.mp4"));
        assert!(names.contains(&"anim.gif"));
        assert!(names.contains(&"song.mp3"));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn rename_preserves_extension_and_updates_folder_scan() {
        let dir = make_temp_dir("rename-ok");
        let file = dir.join("original.mp4");
        fs::write(&file, b"video-data").unwrap();

        let renamed = rename_download_in(None, None, &file, "nuevo_nombre").unwrap();
        assert_eq!(renamed, dir.join("nuevo_nombre.mp4"));
        assert!(!file.exists());
        assert!(renamed.is_file());

        let items = list_downloads_in_dir(&dir);
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].file_name, "nuevo_nombre.mp4");
        assert_eq!(items[0].path, renamed);
        assert_eq!(items[0].size_bytes, 10);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn rename_rejects_invalid_names_and_existing_target() {
        let dir = make_temp_dir("rename-err");
        let file_a = dir.join("a.mp4");
        let file_b = dir.join("b.mp4");
        fs::write(&file_a, b"aaa").unwrap();
        fs::write(&file_b, b"bbb").unwrap();

        assert!(rename_download_in(None, None, &file_a, "   ").is_err());
        assert!(rename_download_in(None, None, &file_a, ".").is_err());
        assert!(rename_download_in(None, None, &file_a, "..").is_err());
        assert!(rename_download_in(None, None, &file_a, "sub/name").is_err());
        assert!(rename_download_in(None, None, &file_a, r"sub\name").is_err());
        assert!(rename_download_in(None, None, &file_a, "../escape").is_err());
        assert!(rename_download_in(None, None, &file_a, "bad:name").is_err());
        assert!(rename_download_in(None, None, &file_a, "bad<name>").is_err());
        assert!(rename_download_in(None, None, &file_a, "bad|name?").is_err());
        assert!(rename_download_in(None, None, &file_a, "bad*name\"").is_err());
        assert!(rename_download_in(None, None, &file_a, "trailingdot.").is_err());
        assert!(rename_download_in(None, None, &file_a, "CON").is_err());
        assert!(rename_download_in(None, None, &file_a, "nul.mp4").is_err());
        assert!(rename_download_in(None, None, &file_a, "COM1").is_err());
        assert!(rename_download_in(None, None, &file_a, "lpt9.mp4").is_err());

        // Internal double dots like `video..v2.mp4` are valid filenames and must be allowed.
        let dotted = rename_download_in(None, None, &file_a, "video..v2.mp4").unwrap();
        assert_eq!(dotted, dir.join("video..v2.mp4"));
        let file_a = rename_download_in(None, None, &dotted, "a").unwrap();

        let err = rename_download_in(None, None, &file_a, "b").unwrap_err();
        assert!(err.to_string().contains("Ya existe un archivo con ese nombre."));
        assert!(file_a.is_file());
        assert!(file_b.is_file());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn delete_removes_file_and_updates_folder_scan() {
        let dir = make_temp_dir("delete");
        let file = dir.join("clip.mp3");
        fs::write(&file, b"audio").unwrap();

        assert_eq!(list_downloads_in_dir(&dir).len(), 1);

        delete_download_in(None, None, &file).unwrap();
        assert!(!file.exists());
        assert!(list_downloads_in_dir(&dir).is_empty());

        // Deleting an already-missing file still succeeds cleanly.
        delete_download_in(None, None, &file).unwrap();

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn thumbnail_cache_path_is_deterministic_and_short_hex() {
        let path_a = Path::new("/tmp/download-any-thumb-test-a.mp4");
        let path_b = Path::new("/tmp/download-any-thumb-test-b.mp4");
        let thumb_a1 = thumbnail_cache_path(path_a).expect("data_local_dir available");
        let thumb_a2 = thumbnail_cache_path(path_a).expect("data_local_dir available");
        let thumb_b = thumbnail_cache_path(path_b).expect("data_local_dir available");

        assert_eq!(thumb_a1, thumb_a2);
        assert_ne!(thumb_a1, thumb_b);
        let name = thumb_a1.file_name().unwrap().to_str().unwrap();
        assert_eq!(name.len(), 20); // 16 hex chars + ".png"
        assert!(name.ends_with(".png"));
    }

    #[test]
    fn rename_and_delete_maintain_cached_thumbnail() {
        let dir = make_temp_dir("thumb-lifecycle");
        let thumbs_dir = dir.join("thumbs");
        fs::create_dir_all(&thumbs_dir).unwrap();
        let file = dir.join("clip.mp4");
        fs::write(&file, b"video").unwrap();

        let old_thumb = thumbnail_cache_path_in(&thumbs_dir, &file);
        fs::write(&old_thumb, vec![0x89u8; 256]).unwrap();
        assert!(old_thumb.is_file());

        let renamed = rename_download_in(Some(&thumbs_dir), None, &file, "renamed").unwrap();
        let new_thumb = thumbnail_cache_path_in(&thumbs_dir, &renamed);
        assert!(!old_thumb.exists());
        assert!(new_thumb.is_file());

        delete_download_in(Some(&thumbs_dir), None, &renamed).unwrap();
        assert!(!new_thumb.exists());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn cleanup_expired_removes_only_old_downloads_and_thumbs() {
        let dir = make_temp_dir("auto-delete");
        let thumbs_dir = dir.join("thumbs");
        let manifest_path = dir.join("state").join(MANIFEST_FILE_NAME);
        fs::create_dir_all(&thumbs_dir).unwrap();

        let old_file = dir.join("old.mp4");
        let fresh_file = dir.join("fresh.mp4");
        let personal_old_file = dir.join("personal_family_video.mp4");
        fs::write(&old_file, b"old-data").unwrap();
        fs::write(&fresh_file, b"fresh-data").unwrap();
        fs::write(&personal_old_file, b"precious-personal-data").unwrap();

        // Register only app-owned downloads; leave personal_old_file unmanaged.
        register_managed_download_in(&manifest_path, &old_file);
        register_managed_download_in(&manifest_path, &fresh_file);

        // Make old_file and personal_old_file 2 days old; fresh_file 1 hour old.
        let now_sys = SystemTime::now();
        let old_time = now_sys - Duration::from_secs(90_000);
        let fresh_time = now_sys - Duration::from_secs(3_600);
        for old_path in [&old_file, &personal_old_file] {
            fs::File::options()
                .write(true)
                .open(old_path)
                .unwrap()
                .set_modified(old_time)
                .unwrap();
        }
        fs::File::options()
            .write(true)
            .open(&fresh_file)
            .unwrap()
            .set_modified(fresh_time)
            .unwrap();

        let old_thumb = thumbnail_cache_path_in(&thumbs_dir, &old_file);
        let fresh_thumb = thumbnail_cache_path_in(&thumbs_dir, &fresh_file);
        let personal_thumb = thumbnail_cache_path_in(&thumbs_dir, &personal_old_file);
        fs::write(&old_thumb, vec![1u8; 256]).unwrap();
        fs::write(&fresh_thumb, vec![2u8; 256]).unwrap();
        fs::write(&personal_thumb, vec![3u8; 256]).unwrap();

        let now_unix = now_sys
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs();
        let removed = cleanup_expired_downloads_with_manifest(
            &dir,
            Some(&thumbs_dir),
            &manifest_path,
            86_400,
            now_unix,
        );
        assert_eq!(removed, 1);
        assert!(!old_file.exists());
        assert!(!old_thumb.exists());
        assert!(fresh_file.is_file());
        assert!(fresh_thumb.is_file());
        assert!(
            personal_old_file.is_file(),
            "unmanaged personal file must never be deleted by auto-delete"
        );
        assert!(personal_thumb.is_file());

        let remaining = list_downloads_in_dir(&dir);
        assert_eq!(remaining.len(), 2);
        let remaining_paths: Vec<&Path> = remaining.iter().map(|i| i.path.as_path()).collect();
        assert!(remaining_paths.contains(&fresh_file.as_path()));
        assert!(remaining_paths.contains(&personal_old_file.as_path()));

        // Deleted entry was removed from the manifest while fresh entry remains.
        let snapshot = load_managed_map_snapshot(&manifest_path);
        assert_eq!(snapshot.len(), 1);
        assert!(snapshot.contains_key(&normalize_managed_path(&fresh_file)));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn cleanup_expired_never_deletes_unmanaged_files_or_with_missing_or_corrupt_manifest() {
        let dir = make_temp_dir("auto-delete-fail-closed");
        let missing_manifest = dir.join("state").join("missing.json");
        let corrupt_manifest = dir.join("state").join("corrupt.json");
        let wrong_version_manifest = dir.join("state").join("wrong_version.json");
        fs::create_dir_all(dir.join("state")).unwrap();

        let old_personal = dir.join("vacation_2020.mp4");
        fs::write(&old_personal, b"family-video").unwrap();

        let now_sys = SystemTime::now();
        let old_time = now_sys - Duration::from_secs(60 * 86_400);
        fs::File::options()
            .write(true)
            .open(&old_personal)
            .unwrap()
            .set_modified(old_time)
            .unwrap();
        let now_unix = now_sys.duration_since(UNIX_EPOCH).unwrap().as_secs();

        // 1. Missing manifest -> fails closed (0 deleted).
        assert_eq!(
            cleanup_expired_downloads_with_manifest(&dir, None, &missing_manifest, 86_400, now_unix),
            0
        );
        assert!(old_personal.is_file());

        // 2. Corrupt JSON manifest -> fails closed (0 deleted) and leaves file intact.
        fs::write(&corrupt_manifest, "{not valid json!!!").unwrap();
        assert_eq!(
            cleanup_expired_downloads_with_manifest(&dir, None, &corrupt_manifest, 86_400, now_unix),
            0
        );
        assert!(old_personal.is_file());

        // 3. Unsupported schema version -> fails closed (0 deleted).
        fs::write(
            &wrong_version_manifest,
            r#"{"version":999,"entries":[]}"#,
        )
        .unwrap();
        assert_eq!(
            cleanup_expired_downloads_with_manifest(
                &dir,
                None,
                &wrong_version_manifest,
                86_400,
                now_unix
            ),
            0
        );
        assert!(old_personal.is_file());

        // 4. Registering a new download when manifest is corrupt recovers cleanly
        //    without ever tracking the pre-existing personal file.
        let new_dl = dir.join("app_download.mp4");
        fs::write(&new_dl, b"app-video").unwrap();
        register_managed_download_in(&corrupt_manifest, &new_dl);
        let snapshot = load_managed_map_snapshot(&corrupt_manifest);
        assert_eq!(snapshot.len(), 1);
        assert!(snapshot.contains_key(&normalize_managed_path(&new_dl)));
        assert!(!snapshot.contains_key(&normalize_managed_path(&old_personal)));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn managed_manifest_updates_on_rename_and_clears_on_delete_without_tracking_unmanaged() {
        let dir = make_temp_dir("manifest-lifecycle");
        let other_dir = make_temp_dir("manifest-other-dir");
        let manifest_path = dir.join("state").join(MANIFEST_FILE_NAME);

        let managed_file = dir.join("downloaded.mp4");
        let unmanaged_file = dir.join("personal.mp4");
        let other_dir_file = other_dir.join("external_drive_clip.mp4");
        fs::write(&managed_file, b"dl").unwrap();
        fs::write(&unmanaged_file, b"personal").unwrap();
        fs::write(&other_dir_file, b"other").unwrap();

        let original_ts = 1_700_000_000u64;
        register_managed_download_in_at(&manifest_path, &managed_file, original_ts);
        register_managed_download_in_at(&manifest_path, &other_dir_file, original_ts);

        // Renaming a managed file updates its manifest key while preserving recorded_at_unix.
        let renamed_managed =
            rename_download_in(None, Some(&manifest_path), &managed_file, "renamed_dl").unwrap();
        let snapshot = load_managed_map_snapshot(&manifest_path);
        assert!(!snapshot.contains_key(&normalize_managed_path(&managed_file)));
        let entry = snapshot
            .get(&normalize_managed_path(&renamed_managed))
            .expect("renamed managed file must remain tracked");
        assert_eq!(entry.recorded_at_unix, original_ts);

        // Renaming an unmanaged file must NOT add it to the manifest.
        let renamed_unmanaged =
            rename_download_in(None, Some(&manifest_path), &unmanaged_file, "renamed_personal")
                .unwrap();
        let snapshot = load_managed_map_snapshot(&manifest_path);
        assert!(!snapshot.contains_key(&normalize_managed_path(&renamed_unmanaged)));
        assert_eq!(snapshot.len(), 2);

        // Deleting a managed file removes it from the manifest.
        delete_download_in(None, Some(&manifest_path), &renamed_managed).unwrap();
        let snapshot = load_managed_map_snapshot(&manifest_path);
        assert!(!snapshot.contains_key(&normalize_managed_path(&renamed_managed)));
        assert!(snapshot.contains_key(&normalize_managed_path(&other_dir_file)));

        // Cleanup in `dir` must NOT prune entries from `other_dir` even if `other_dir` is gone.
        let _ = fs::remove_dir_all(&other_dir);
        let stale_in_dir = dir.join("already_removed.mp4");
        fs::write(&stale_in_dir, b"temp").unwrap();
        register_managed_download_in_at(&manifest_path, &stale_in_dir, original_ts);
        fs::remove_file(&stale_in_dir).unwrap();

        let _ = cleanup_expired_downloads_with_manifest(
            &dir,
            None,
            &manifest_path,
            86_400,
            original_ts + 200_000,
        );
        let snapshot = load_managed_map_snapshot(&manifest_path);
        assert!(
            !snapshot.contains_key(&normalize_managed_path(&stale_in_dir)),
            "stale missing entry inside scanned dir should be pruned"
        );
        assert!(
            snapshot.contains_key(&normalize_managed_path(&other_dir_file)),
            "entry belonging to another directory must never be pruned"
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn count_expired_managed_downloads_matches_cleanup_without_deleting() {
        let dir = make_temp_dir("count-expired");
        let manifest_path = dir.join("state").join(MANIFEST_FILE_NAME);

        let old_managed_1 = dir.join("old1.mp4");
        let old_managed_2 = dir.join("old2.mp3");
        let fresh_managed = dir.join("fresh.mp4");
        let old_unmanaged = dir.join("personal_old.mp4");
        for p in [&old_managed_1, &old_managed_2, &fresh_managed, &old_unmanaged] {
            fs::write(p, b"data").unwrap();
        }
        register_managed_download_in(&manifest_path, &old_managed_1);
        register_managed_download_in(&manifest_path, &old_managed_2);
        register_managed_download_in(&manifest_path, &fresh_managed);

        let now_sys = SystemTime::now();
        let old_time = now_sys - Duration::from_secs(100_000);
        let fresh_time = now_sys - Duration::from_secs(1_000);
        for p in [&old_managed_1, &old_managed_2, &old_unmanaged] {
            fs::File::options()
                .write(true)
                .open(p)
                .unwrap()
                .set_modified(old_time)
                .unwrap();
        }
        fs::File::options()
            .write(true)
            .open(&fresh_managed)
            .unwrap()
            .set_modified(fresh_time)
            .unwrap();

        let now_unix = now_sys.duration_since(UNIX_EPOCH).unwrap().as_secs();
        let preview =
            count_expired_managed_downloads_with_manifest(&dir, &manifest_path, 86_400, now_unix);
        assert_eq!(preview, 2);

        // Preview must be strictly read-only: all 4 files must still exist.
        assert!(old_managed_1.is_file());
        assert!(old_managed_2.is_file());
        assert!(fresh_managed.is_file());
        assert!(old_unmanaged.is_file());

        let deleted =
            cleanup_expired_downloads_with_manifest(&dir, None, &manifest_path, 86_400, now_unix);
        assert_eq!(deleted, preview);
        assert!(!old_managed_1.exists());
        assert!(!old_managed_2.exists());
        assert!(fresh_managed.is_file());
        assert!(old_unmanaged.is_file());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn path_normalization_handles_windows_verbatim_unc_separators_and_case() {
        assert_eq!(
            normalize_path_string(r"\\?\C:\Users\Leandro\Downloads\Video.MP4", true),
            r"c:\users\leandro\downloads\video.mp4"
        );
        assert_eq!(
            normalize_path_string(r"C:/Users/Leandro//Downloads/video.mp4", true),
            r"c:\users\leandro\downloads\video.mp4"
        );
        assert_eq!(
            normalize_path_string(r"\\?\UNC\Server\Share\Videos\Clip.MP4", true),
            r"\\server\share\videos\clip.mp4"
        );
        assert_eq!(
            normalize_path_string(r"\\SERVER\share\videos\clip.mp4", true),
            r"\\server\share\videos\clip.mp4"
        );
        assert_eq!(
            normalize_path_string(r"C:\Users\Leandro\Downloads\", true),
            r"c:\users\leandro\downloads"
        );
        assert_eq!(normalize_path_string(r"C:\", true), r"c:\");

        assert_eq!(
            normalize_path_string("/home/user//Downloads/Clip.mp4", false),
            "/home/user/Downloads/Clip.mp4"
        );
        assert_eq!(
            normalize_path_string("/home/user/Downloads/", false),
            "/home/user/Downloads"
        );
        assert_eq!(normalize_path_string("/", false), "/");

        assert_eq!(
            normalized_parent_dir(r"c:\users\leandro\downloads\clip.mp4", true).as_deref(),
            Some(r"c:\users\leandro\downloads")
        );
        assert_eq!(
            normalized_parent_dir(r"c:\clip.mp4", true).as_deref(),
            Some(r"c:\")
        );
        assert_eq!(
            normalized_parent_dir("/home/user/Downloads/clip.mp4", false).as_deref(),
            Some("/home/user/Downloads")
        );
    }

    #[test]
    fn supported_media_filter_covers_all_known_extensions_and_exclusions() {
        for valid in [
            "a.mp4", "b.MKV", "c.webm", "d.mov", "e.m4v", "f.GIF", "g.mp3", "h.m4a", "i.opus",
            "j.FLAC", "k.wav",
        ] {
            assert!(
                is_supported_media_file_name(valid),
                "expected {valid} to be recognized as supported media"
            );
        }
        for invalid in [
            "", "   ", ".hidden.mp4", "error-log.txt", "clip.mp4.part", "clip.ytdl", "clip.temp",
            "noext", "document.pdf", "image.png",
        ] {
            assert!(
                !is_supported_media_file_name(invalid),
                "expected {invalid} to be ignored"
            );
        }
    }

    #[test]
    fn list_downloads_handles_missing_dir_and_orders_newest_first() {
        let missing = std::env::temp_dir().join("download-any-nonexistent-dir-999999");
        assert!(list_downloads_in_dir(&missing).is_empty());

        let dir = make_temp_dir("sort-order");
        let older = dir.join("older.mp4");
        let newer = dir.join("newer.mp4");
        fs::write(&older, b"1").unwrap();
        fs::write(&newer, b"2").unwrap();

        let now_sys = SystemTime::now();
        fs::File::options()
            .write(true)
            .open(&older)
            .unwrap()
            .set_modified(now_sys - Duration::from_secs(600))
            .unwrap();
        fs::File::options()
            .write(true)
            .open(&newer)
            .unwrap()
            .set_modified(now_sys - Duration::from_secs(60))
            .unwrap();

        let items = list_downloads_in_dir(&dir);
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].file_name, "newer.mp4");
        assert_eq!(items[1].file_name, "older.mp4");

        let _ = fs::remove_dir_all(&dir);
    }
}
