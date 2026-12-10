use flate2::Compression;
use flate2::write::GzEncoder;
use sha2::{Digest, Sha256};
use std::env;
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};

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

fn compress_if_needed(src: &Path, dst: &Path, hash_file: &Path, src_hash: &str) -> io::Result<()> {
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
    let ffmpeg_src = vendor_dir.join(format!("ffmpeg{ext}"));

    println!("cargo:rerun-if-changed={}", ytdlp_src.display());
    println!("cargo:rerun-if-changed={}", ffmpeg_src.display());
    println!("cargo:rerun-if-changed=build.rs");

    let generated_path = out_dir.join("bundled_assets.rs");

    if ytdlp_src.exists() && ffmpeg_src.exists() {
        let ytdlp_hash = sha256_file(&ytdlp_src).expect("failed to hash yt-dlp");
        let ffmpeg_hash = sha256_file(&ffmpeg_src).expect("failed to hash ffmpeg");
        let ytdlp_short_hash = &ytdlp_hash[..16];
        let ffmpeg_short_hash = &ffmpeg_hash[..16];

        let mut combined_hasher = Sha256::new();
        combined_hasher.update(ytdlp_hash.as_bytes());
        combined_hasher.update(ffmpeg_hash.as_bytes());
        let bundle_hash = format!("{:x}", combined_hasher.finalize());
        let short_hash = &bundle_hash[..16];

        let ffmpeg_gz_path = out_dir.join("ffmpeg.gz");
        let ffmpeg_hash_marker = out_dir.join("ffmpeg.gz.sha256");
        compress_if_needed(&ffmpeg_src, &ffmpeg_gz_path, &ffmpeg_hash_marker, &ffmpeg_hash)
            .expect("failed to compress ffmpeg binary");

        let ytdlp_lit = format!("{:?}", ytdlp_src.to_string_lossy());
        let ffmpeg_gz_lit = format!("{:?}", ffmpeg_gz_path.to_string_lossy());

        let code = format!(
            r#"pub const HAS_BUNDLED_DEPS: bool = true;
pub const BUNDLE_HASH: &str = "{short_hash}";
pub const YTDLP_HASH: &str = "{ytdlp_short_hash}";
pub const FFMPEG_HASH: &str = "{ffmpeg_short_hash}";
pub const BIN_EXT: &str = "{ext}";
pub static YTDLP_BYTES: &[u8] = include_bytes!({ytdlp_lit});
pub static FFMPEG_GZ_BYTES: &[u8] = include_bytes!({ffmpeg_gz_lit});
"#,
            short_hash = short_hash,
            ytdlp_short_hash = ytdlp_short_hash,
            ffmpeg_short_hash = ffmpeg_short_hash,
            ext = ext,
            ytdlp_lit = ytdlp_lit,
            ffmpeg_gz_lit = ffmpeg_gz_lit,
        );

        let mut f = File::create(&generated_path).expect("failed to write bundled_assets.rs");
        f.write_all(code.as_bytes()).unwrap();
    } else {
        println!(
            "cargo:warning=Bundled binaries not found in {}. Run ./scripts/fetch-binaries.sh (Linux/macOS) or scripts/fetch-binaries.ps1 (Windows) to embed yt-dlp and ffmpeg into the executable.",
            vendor_dir.display()
        );
        let code = format!(
            r#"pub const HAS_BUNDLED_DEPS: bool = false;
pub const BUNDLE_HASH: &str = "none";
pub const YTDLP_HASH: &str = "none";
pub const FFMPEG_HASH: &str = "none";
pub const BIN_EXT: &str = "{ext}";
pub static YTDLP_BYTES: &[u8] = &[];
pub static FFMPEG_GZ_BYTES: &[u8] = &[];
"#,
            ext = ext,
        );
        let mut f = File::create(&generated_path).expect("failed to write bundled_assets.rs");
        f.write_all(code.as_bytes()).unwrap();
    }
}
