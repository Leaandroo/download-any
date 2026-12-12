use anyhow::{Context, Result, bail};
use flate2::read::GzDecoder;
use std::ffi::OsString;
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};

mod assets {
    include!(concat!(env!("OUT_DIR"), "/bundled_assets.rs"));
}

const BUNDLE_MAGIC: &[u8; 8] = b"DABN0001";
const KIND_FILE: u8 = 0;
const KIND_EXEC: u8 = 1;
const KIND_SYMLINK: u8 = 2;

const YTDLP_BUNDLED_HASH_FILE: &str = "bundled.hash";
const YTDLP_SELF_UPDATED_MARKER: &str = ".self-updated";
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

        let runtime_root = dirs::data_local_dir()
            .unwrap_or_else(std::env::temp_dir)
            .join("download-any")
            .join("runtime");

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
        let self_updated_marker = ytdlp_dir.join(YTDLP_SELF_UPDATED_MARKER);

        // Clean up any leftover yt-dlp.exe.old from a previous Windows self-update
        remove_stale_old_for(&ytdlp_path);

        let recorded_hash = fs::read_to_string(&bundled_hash_path)
            .ok()
            .map(|s| s.trim().to_string());
        let needs_ytdlp_extract = !is_valid_binary(&ytdlp_path)
            || (recorded_hash.as_deref() != Some(assets::YTDLP_HASH)
                && !self_updated_marker.exists());

        if needs_ytdlp_extract {
            write_raw_atomic(&ytdlp_path, assets::YTDLP_BYTES)
                .context("Error al extraer yt-dlp empaquetado")?;
            make_executable(&ytdlp_path)?;
            let _ = fs::write(&bundled_hash_path, assets::YTDLP_HASH);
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

        let qjs_path = if assets::HAS_BUNDLED_QJS {
            let qjs_dir = runtime_root.join(format!("qjs-{}", assets::QJS_HASH));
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
            Some(path)
        } else {
            None
        };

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

    /// Marks `yt-dlp` as user-updated so future app upgrades do not overwrite it with an older bundled copy.
    pub fn mark_ytdlp_self_updated(&self) {
        if self.source != RuntimeSource::EmbeddedExtracted {
            return;
        }
        if let Some(parent) = self.ytdlp_path.parent() {
            let _ = fs::write(parent.join(YTDLP_SELF_UPDATED_MARKER), "1");
        }
    }
}

fn remove_stale_old_for(ytdlp_path: &Path) {
    let mut old_os: OsString = ytdlp_path.as_os_str().to_os_string();
    old_os.push(".old");
    let _ = fs::remove_file(PathBuf::from(old_os));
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

fn unique_temp_path(target: &Path) -> PathBuf {
    let pid = std::process::id();
    let file_name = target
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("binary");
    let tmp_name = format!("{file_name}.{pid}.tmp");
    match target.parent() {
        Some(parent) => parent.join(tmp_name),
        None => PathBuf::from(tmp_name),
    }
}

fn finish_atomic_replace(tmp: &Path, target: &Path) -> Result<()> {
    #[cfg(windows)]
    {
        if let Ok(meta) = fs::metadata(target) {
            let mut perms = meta.permissions();
            if perms.readonly() {
                perms.set_readonly(false);
                let _ = fs::set_permissions(target, perms);
            }
        }
        if let Err(err) = fs::remove_file(target)
            && err.kind() != io::ErrorKind::NotFound
        {
            let _ = fs::remove_file(tmp);
            return Err(err.into());
        }
    }

    if let Err(err) = fs::rename(tmp, target) {
        let _ = fs::remove_file(tmp);
        return Err(err.into());
    }
    Ok(())
}

fn write_raw_atomic(target: &Path, bytes: &[u8]) -> Result<()> {
    let tmp = unique_temp_path(target);
    let write_res = (|| -> io::Result<()> {
        let mut f = File::create(&tmp)?;
        f.write_all(bytes)?;
        f.sync_all()?;
        Ok(())
    })();

    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp);
        return Err(err.into());
    }

    finish_atomic_replace(&tmp, target)
}

fn write_gzip_atomic(target: &Path, gz_bytes: &[u8]) -> Result<()> {
    let tmp = unique_temp_path(target);
    let write_res = (|| -> io::Result<()> {
        let mut decoder = GzDecoder::new(gz_bytes);
        let mut f = File::create(&tmp)?;
        io::copy(&mut decoder, &mut f)?;
        f.sync_all()?;
        Ok(())
    })();

    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp);
        return Err(err.into());
    }

    finish_atomic_replace(&tmp, target)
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
