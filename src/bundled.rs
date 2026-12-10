use anyhow::{Context, Result, bail};
use flate2::read::GzDecoder;
use std::fs::{self, File};
use std::io::{self, Write};
use std::path::{Path, PathBuf};

mod assets {
    include!(concat!(env!("OUT_DIR"), "/bundled_assets.rs"));
}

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
    pub source: RuntimeSource,
    pub bundle_hash: String,
}

impl BundledRuntime {
    /// Prepares the self-contained local runtime (yt-dlp + ffmpeg) without relying on system PATH.
    pub fn prepare() -> Result<Self> {
        let ext = assets::BIN_EXT;
        let ytdlp_name = format!("yt-dlp{ext}");
        let ffmpeg_name = format!("ffmpeg{ext}");

        // 1. Check portable directory next to the executable (<exe_dir>/bin/)
        if let Ok(exe_path) = std::env::current_exe()
            && let Some(exe_dir) = exe_path.parent()
        {
            let bin_dir = exe_dir.join("bin");
            let ytdlp = bin_dir.join(&ytdlp_name);
            let ffmpeg = bin_dir.join(&ffmpeg_name);
            if ytdlp.is_file() && ffmpeg.is_file() {
                let runtime = Self {
                    ytdlp_path: ytdlp,
                    ffmpeg_dir: bin_dir,
                    ffmpeg_path: ffmpeg,
                    source: RuntimeSource::PortableAdjacent,
                    bundle_hash: "portable".to_string(),
                };
                runtime.cleanup_stale_old_binary();
                return Ok(runtime);
            }
        }

        // 2. Extract binaries embedded directly inside this Rust executable
        if !assets::HAS_BUNDLED_DEPS {
            bail!(
                "Este ejecutable se compiló sin los binarios empaquetados (yt-dlp y ffmpeg). \
                 Ejecutá `./scripts/fetch-binaries.sh` (Linux/macOS) o `scripts/fetch-binaries.ps1` (Windows) \
                 y volvé a compilar con `cargo build --release`."
            );
        }

        let runtime_root = dirs::data_local_dir()
            .unwrap_or_else(std::env::temp_dir)
            .join("download-any")
            .join("runtime");

        let ytdlp_dir = runtime_root.join("ytdlp");
        let ffmpeg_dir = runtime_root.join(format!("ffmpeg-{}", assets::FFMPEG_HASH));

        fs::create_dir_all(&ytdlp_dir).with_context(|| {
            format!(
                "No se pudo crear el directorio runtime de yt-dlp: {}",
                ytdlp_dir.display()
            )
        })?;
        fs::create_dir_all(&ffmpeg_dir).with_context(|| {
            format!(
                "No se pudo crear el directorio runtime de ffmpeg: {}",
                ffmpeg_dir.display()
            )
        })?;

        let ytdlp_path = ytdlp_dir.join(&ytdlp_name);
        let ffmpeg_path = ffmpeg_dir.join(&ffmpeg_name);
        let bundled_hash_file = ytdlp_dir.join("bundled.hash");
        let self_updated_marker = ytdlp_dir.join(".self-updated");

        cleanup_stale_old_binary_at(&ytdlp_path);

        let existing_hash = fs::read_to_string(&bundled_hash_file)
            .ok()
            .map(|s| s.trim().to_string());
        let is_self_updated = self_updated_marker.exists();

        let needs_ytdlp_extract = !is_valid_binary(&ytdlp_path)
            || (existing_hash.as_deref() != Some(assets::YTDLP_HASH) && !is_self_updated);

        if needs_ytdlp_extract {
            write_raw_atomic(&ytdlp_path, assets::YTDLP_BYTES)
                .context("Error al extraer yt-dlp empaquetado")?;
            make_executable(&ytdlp_path)?;
            let _ = fs::write(&bundled_hash_file, assets::YTDLP_HASH);
            if is_self_updated {
                let _ = fs::remove_file(&self_updated_marker);
            }
        }

        if !is_valid_binary(&ffmpeg_path) {
            write_gzip_atomic(&ffmpeg_path, assets::FFMPEG_GZ_BYTES)
                .context("Error al extraer ffmpeg empaquetado")?;
            make_executable(&ffmpeg_path)?;
        }

        Ok(Self {
            ytdlp_path,
            ffmpeg_dir,
            ffmpeg_path,
            source: RuntimeSource::EmbeddedExtracted,
            bundle_hash: assets::BUNDLE_HASH.to_string(),
        })
    }

    /// Best-effort removes `<ytdlp_path>.old` (e.g. `yt-dlp.exe.old` left behind by Windows `yt-dlp -U`).
    pub fn cleanup_stale_old_binary(&self) {
        cleanup_stale_old_binary_at(&self.ytdlp_path);
    }

    /// Marks the extracted `yt-dlp` binary as self-updated so future app updates do not overwrite it.
    pub fn mark_ytdlp_self_updated(&self) {
        if self.source != RuntimeSource::EmbeddedExtracted {
            return;
        }
        if let Some(dir) = self.ytdlp_path.parent() {
            let _ = fs::write(dir.join(".self-updated"), "1");
        }
    }
}

fn stale_old_binary_path(ytdlp_path: &Path) -> PathBuf {
    let mut os = ytdlp_path.as_os_str().to_os_string();
    os.push(".old");
    PathBuf::from(os)
}

fn cleanup_stale_old_binary_at(ytdlp_path: &Path) {
    let old_path = stale_old_binary_path(ytdlp_path);
    if old_path.exists() {
        let _ = fs::remove_file(&old_path);
    }
}

fn is_valid_binary(path: &Path) -> bool {
    fs::metadata(path).map(|m| m.is_file() && m.len() > 1024).unwrap_or(false)
}

fn unique_tmp_path(target: &Path) -> PathBuf {
    let mut os = target.as_os_str().to_os_string();
    os.push(format!(".{}.tmp", std::process::id()));
    PathBuf::from(os)
}

fn finalize_atomic_replace(tmp: &Path, target: &Path) -> Result<()> {
    #[cfg(windows)]
    if target.exists() {
        if let Ok(meta) = fs::metadata(target) {
            let mut perms = meta.permissions();
            if perms.readonly() {
                perms.set_readonly(false);
                let _ = fs::set_permissions(target, perms);
            }
        }
        let _ = fs::remove_file(target);
    }

    fs::rename(tmp, target)?;
    Ok(())
}

fn write_raw_atomic(target: &Path, bytes: &[u8]) -> Result<()> {
    let tmp = unique_tmp_path(target);
    let res = (|| -> Result<()> {
        {
            let mut f = File::create(&tmp)?;
            f.write_all(bytes)?;
            f.sync_all()?;
        }
        finalize_atomic_replace(&tmp, target)
    })();
    if res.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    res
}

fn write_gzip_atomic(target: &Path, gz_bytes: &[u8]) -> Result<()> {
    let tmp = unique_tmp_path(target);
    let res = (|| -> Result<()> {
        {
            let mut decoder = GzDecoder::new(gz_bytes);
            let mut f = File::create(&tmp)?;
            io::copy(&mut decoder, &mut f)?;
            f.sync_all()?;
        }
        finalize_atomic_replace(&tmp, target)
    })();
    if res.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    res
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
