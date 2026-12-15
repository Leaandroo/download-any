use anyhow::{Context, Result, bail};
use sha2::{Digest, Sha256};
use std::fmt::Write as _;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{SystemTime, UNIX_EPOCH};

const MAX_ITEMS: usize = 500;

#[derive(Debug, Clone)]
pub struct DownloadItem {
    pub path: PathBuf,
    pub file_name: String,
    pub size_bytes: u64,
    pub platform: String,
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
    let mut cmd = Command::new(ffmpeg_path);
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

    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }

    let _ = cmd.status();
}

pub fn ensure_thumbnail(file_path: &Path, ffmpeg_path: &Path) -> Option<PathBuf> {
    if !file_path.is_file() {
        return None;
    }

    let thumb_path = thumbnail_cache_path(file_path)?;
    if is_valid_thumbnail(&thumb_path) {
        return Some(thumb_path);
    }

    if let Some(parent) = thumb_path.parent() {
        let _ = fs::create_dir_all(parent);
    }

    run_ffmpeg_thumbnail(ffmpeg_path, file_path, &thumb_path, true);
    if is_valid_thumbnail(&thumb_path) {
        return Some(thumb_path);
    }

    run_ffmpeg_thumbnail(ffmpeg_path, file_path, &thumb_path, false);
    if is_valid_thumbnail(&thumb_path) {
        Some(thumb_path)
    } else {
        let _ = fs::remove_file(&thumb_path);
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

/// Scans the downloads directory directly for supported media files (matching Android behavior),
/// ordered by last modified time descending, capped at `MAX_ITEMS`.
pub fn list_downloads_in_dir(dir: &Path) -> Vec<DownloadItem> {
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };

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
            platform: String::new(),
            downloaded_at_unix,
        });
    }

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
    old_path: &Path,
    new_name_raw: &str,
) -> Result<PathBuf> {
    let trimmed = new_name_raw.trim();
    if trimmed.is_empty() {
        bail!("El nombre del archivo no puede estar vacío.");
    }
    if trimmed == "."
        || trimmed.contains('/')
        || trimmed.contains('\\')
        || trimmed.contains("..")
        || trimmed.contains('\0')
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

    let new_path = parent.join(&final_name);
    if new_path == old_path {
        return Ok(new_path);
    }
    if new_path.exists() {
        bail!("Ya existe un archivo con ese nombre.");
    }

    fs::rename(old_path, &new_path).context("No se pudo renombrar el archivo.")?;

    if let Some(td) = thumbs_dir {
        let old_thumb = thumbnail_cache_path_in(td, old_path);
        if old_thumb.is_file() {
            let new_thumb = thumbnail_cache_path_in(td, &new_path);
            let _ = fs::rename(&old_thumb, &new_thumb);
        }
    }

    Ok(new_path)
}

pub fn rename_download(old_path: &Path, new_name_raw: &str) -> Result<PathBuf> {
    let thumbs_dir = thumbnail_cache_dir();
    rename_download_in(thumbs_dir.as_deref(), old_path, new_name_raw)
}

fn delete_download_in(thumbs_dir: Option<&Path>, path: &Path) -> Result<()> {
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

pub fn delete_download(path: &Path) -> Result<()> {
    let thumbs_dir = thumbnail_cache_dir();
    delete_download_in(thumbs_dir.as_deref(), path)
}

fn cleanup_expired_downloads_with_thumbs(
    dir: &Path,
    thumbs_dir: Option<&Path>,
    max_age_secs: u64,
    now_unix: u64,
) -> usize {
    if max_age_secs == 0 {
        return 0;
    }
    let items = list_downloads_in_dir(dir);
    let mut deleted_count = 0usize;

    for item in items {
        if item.downloaded_at_unix > 0
            && now_unix.saturating_sub(item.downloaded_at_unix) >= max_age_secs
            && delete_download_in(thumbs_dir, &item.path).is_ok()
        {
            deleted_count += 1;
        }
    }

    deleted_count
}

/// Removes supported media files in `dir` whose modified timestamp is older than `max_age_secs`.
pub fn cleanup_expired_downloads_in_dir(dir: &Path, max_age_secs: u64) -> usize {
    let now_unix = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let thumbs_dir = thumbnail_cache_dir();
    cleanup_expired_downloads_with_thumbs(dir, thumbs_dir.as_deref(), max_age_secs, now_unix)
}

pub fn open_downloaded_file(path: &Path) {
    #[cfg(target_os = "linux")]
    {
        let _ = Command::new("xdg-open")
            .arg(path)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
    }
    #[cfg(target_os = "macos")]
    {
        let _ = Command::new("open")
            .arg(path)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
    }
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        let _ = Command::new("cmd")
            .args(["/C", "start", ""])
            .arg(path)
            .creation_flags(CREATE_NO_WINDOW)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};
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

        let renamed = rename_download_in(None, &file, "nuevo_nombre").unwrap();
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

        assert!(rename_download_in(None, &file_a, "   ").is_err());
        assert!(rename_download_in(None, &file_a, "sub/name").is_err());
        assert!(rename_download_in(None, &file_a, r"sub\name").is_err());
        assert!(rename_download_in(None, &file_a, "../escape").is_err());

        let err = rename_download_in(None, &file_a, "b").unwrap_err();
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

        delete_download_in(None, &file).unwrap();
        assert!(!file.exists());
        assert!(list_downloads_in_dir(&dir).is_empty());

        // Deleting an already-missing file still succeeds cleanly.
        delete_download_in(None, &file).unwrap();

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

        let renamed = rename_download_in(Some(&thumbs_dir), &file, "renamed").unwrap();
        let new_thumb = thumbnail_cache_path_in(&thumbs_dir, &renamed);
        assert!(!old_thumb.exists());
        assert!(new_thumb.is_file());

        delete_download_in(Some(&thumbs_dir), &renamed).unwrap();
        assert!(!new_thumb.exists());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn cleanup_expired_removes_only_old_downloads_and_thumbs() {
        let dir = make_temp_dir("auto-delete");
        let thumbs_dir = dir.join("thumbs");
        fs::create_dir_all(&thumbs_dir).unwrap();

        let old_file = dir.join("old.mp4");
        let fresh_file = dir.join("fresh.mp4");
        fs::write(&old_file, b"old-data").unwrap();
        fs::write(&fresh_file, b"fresh-data").unwrap();

        // Make old_file's mtime 2 days older than fresh_file
        let now_sys = SystemTime::now();
        let old_time = now_sys - Duration::from_secs(90_000);
        let fresh_time = now_sys - Duration::from_secs(3_600);
        fs::File::options()
            .write(true)
            .open(&old_file)
            .unwrap()
            .set_modified(old_time)
            .unwrap();
        fs::File::options()
            .write(true)
            .open(&fresh_file)
            .unwrap()
            .set_modified(fresh_time)
            .unwrap();

        let old_thumb = thumbnail_cache_path_in(&thumbs_dir, &old_file);
        let fresh_thumb = thumbnail_cache_path_in(&thumbs_dir, &fresh_file);
        fs::write(&old_thumb, vec![1u8; 256]).unwrap();
        fs::write(&fresh_thumb, vec![2u8; 256]).unwrap();

        let now_unix = now_sys
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs();
        let removed =
            cleanup_expired_downloads_with_thumbs(&dir, Some(&thumbs_dir), 86_400, now_unix);
        assert_eq!(removed, 1);
        assert!(!old_file.exists());
        assert!(!old_thumb.exists());
        assert!(fresh_file.is_file());
        assert!(fresh_thumb.is_file());

        let remaining = list_downloads_in_dir(&dir);
        assert_eq!(remaining.len(), 1);
        assert_eq!(remaining[0].path, fresh_file);

        let _ = fs::remove_dir_all(&dir);
    }
}
