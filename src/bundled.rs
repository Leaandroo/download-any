use crate::utils::remove_stale_old_for;
use anyhow::{Context, Result, bail};
use flate2::read::GzDecoder;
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

// `set_readonly(false)` is only used inside the `#[cfg(windows)]` block below, where it merely
// clears the read-only attribute. On Unix it would make the file world-writable, so it is
// never compiled there.
#[allow(clippy::permissions_set_readonly_false)]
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

fn write_atomic_with(target: &Path, write_fn: impl FnOnce(&mut File) -> io::Result<()>) -> Result<()> {
    let tmp = unique_temp_path(target);
    let write_res = (|| -> io::Result<()> {
        let mut f = File::create(&tmp)?;
        write_fn(&mut f)?;
        f.sync_all()?;
        Ok(())
    })();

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

    #[test]
    fn write_raw_and_gzip_atomic_create_and_replace_targets() {
        let dir = make_temp_dir("atomic-write");
        let raw_target = dir.join("tool.bin");

        write_raw_atomic(&raw_target, b"first-version").unwrap();
        assert_eq!(fs::read(&raw_target).unwrap(), b"first-version");

        write_raw_atomic(&raw_target, b"second-version-longer").unwrap();
        assert_eq!(fs::read(&raw_target).unwrap(), b"second-version-longer");
        assert!(!unique_temp_path(&raw_target).exists());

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
        assert!(!unique_temp_path(&bad_target).exists());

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
}
