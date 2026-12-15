use anyhow::{Context, Result, bail};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};

#[cfg(windows)]
fn hidden_command(program: &Path) -> Command {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let mut cmd = Command::new(program);
    cmd.creation_flags(CREATE_NO_WINDOW);
    cmd
}

#[cfg(not(windows))]
fn hidden_command(program: &Path) -> Command {
    Command::new(program)
}

pub fn ffprobe_path_from_ffmpeg_dir(ffmpeg_dir: &Path) -> PathBuf {
    #[cfg(windows)]
    let name = "ffprobe.exe";
    #[cfg(not(windows))]
    let name = "ffprobe";
    ffmpeg_dir.join(name)
}

pub fn format_mm_ss(seconds: f64) -> String {
    let total = seconds.max(0.0).round() as u64;
    let mins = total / 60;
    let secs = total % 60;
    format!("{mins:02}:{secs:02}")
}

/// Probes total media duration in seconds using the bundled `ffprobe`.
pub fn probe_duration_secs(ffmpeg_dir: &Path, input_path: &Path) -> Result<f64> {
    let ffprobe = ffprobe_path_from_ffmpeg_dir(ffmpeg_dir);
    let output = hidden_command(&ffprobe)
        .args([
            "-v",
            "error",
            "-show_entries",
            "format=duration",
            "-of",
            "default=noprint_wrappers=1:nokey=1",
        ])
        .arg(input_path)
        .stdin(Stdio::null())
        .output()
        .with_context(|| format!("No se pudo ejecutar ffprobe en {}", ffprobe.display()))?;

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        bail!("No se pudo leer la duración del archivo: {}", stderr.trim());
    }

    let raw = String::from_utf8_lossy(&output.stdout).trim().to_string();
    let duration = raw
        .parse::<f64>()
        .ok()
        .filter(|v| v.is_finite() && *v > 0.0)
        .context("No se pudo determinar la duración del video.")?;

    Ok(duration)
}

/// Extracts a single PNG preview frame at `timestamp_secs` using bundled `ffmpeg`.
pub fn extract_preview_frame_png(
    ffmpeg_path: &Path,
    input_path: &Path,
    timestamp_secs: f64,
) -> Option<Vec<u8>> {
    let ts = format!("{:.2}", timestamp_secs.max(0.0));
    let output = hidden_command(ffmpeg_path)
        .args(["-y", "-loglevel", "error", "-ss", &ts, "-i"])
        .arg(input_path)
        .args([
            "-frames:v",
            "1",
            "-vf",
            "scale=460:220:force_original_aspect_ratio=decrease",
            "-f",
            "image2pipe",
            "-vcodec",
            "png",
            "pipe:1",
        ])
        .stdin(Stdio::null())
        .output()
        .ok()?;

    if output.status.success() && output.stdout.len() > 100 {
        Some(output.stdout)
    } else {
        None
    }
}

pub fn build_unique_trimmed_path(input_path: &Path, is_gif: bool) -> PathBuf {
    let parent = input_path.parent().unwrap_or_else(|| Path::new("."));
    let stem = input_path
        .file_stem()
        .and_then(|s| s.to_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("video");
    let ext = if is_gif { "gif" } else { "mp4" };

    let mut candidate = parent.join(format!("{stem}_recorte.{ext}"));
    if !candidate.exists() {
        return candidate;
    }

    let mut counter = 1u32;
    loop {
        candidate = parent.join(format!("{stem}_recorte ({counter}).{ext}"));
        if !candidate.exists() {
            return candidate;
        }
        counter += 1;
    }
}

/// Trims a video or GIF to `[start_secs, start_secs + duration_secs]` using bundled `ffmpeg`.
pub fn trim_video(
    ffmpeg_path: &Path,
    input_path: &Path,
    start_secs: f64,
    duration_secs: f64,
) -> Result<PathBuf> {
    if !input_path.is_file() {
        bail!("El archivo de origen ya no existe.");
    }

    let is_gif = input_path
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case("gif"));

    let out_path = build_unique_trimmed_path(input_path, is_gif);
    let start_arg = format!("{:.2}", start_secs.max(0.0));
    let dur_arg = format!("{:.2}", duration_secs.max(0.5));

    if is_gif {
        let output = hidden_command(ffmpeg_path)
            .args(["-y", "-ss", &start_arg, "-i"])
            .arg(input_path)
            .args([
                "-t",
                &dur_arg,
                "-vf",
                "split[s0][s1];[s0]palettegen[p];[s1][p]paletteuse",
                "-loop",
                "0",
            ])
            .arg(&out_path)
            .stdin(Stdio::null())
            .output()
            .with_context(|| format!("No se pudo ejecutar ffmpeg en {}", ffmpeg_path.display()))?;

        if output.status.success() && out_path.is_file() && out_path.metadata().is_ok_and(|m| m.len() > 0) {
            return Ok(out_path);
        }
        let _ = std::fs::remove_file(&out_path);
        let stderr = String::from_utf8_lossy(&output.stderr);
        bail!("No se pudo recortar el GIF: {}", stderr.trim());
    }

    // Frame-accurate H.264/AAC MP4 trim
    let encode_out = hidden_command(ffmpeg_path)
        .args(["-y", "-ss", &start_arg, "-i"])
        .arg(input_path)
        .args([
            "-t",
            &dur_arg,
            "-c:v",
            "libx264",
            "-preset",
            "veryfast",
            "-crf",
            "20",
            "-pix_fmt",
            "yuv420p",
            "-c:a",
            "aac",
            "-b:a",
            "128k",
            "-movflags",
            "+faststart",
        ])
        .arg(&out_path)
        .stdin(Stdio::null())
        .output()
        .with_context(|| format!("No se pudo ejecutar ffmpeg en {}", ffmpeg_path.display()))?;

    if encode_out.status.success()
        && out_path.is_file()
        && out_path.metadata().is_ok_and(|m| m.len() > 0)
    {
        return Ok(out_path);
    }

    // Stream-copy fallback
    let copy_out = hidden_command(ffmpeg_path)
        .args(["-y", "-ss", &start_arg, "-i"])
        .arg(input_path)
        .args(["-t", &dur_arg, "-c", "copy", "-movflags", "+faststart"])
        .arg(&out_path)
        .stdin(Stdio::null())
        .output();

    if let Ok(res) = copy_out
        && res.status.success()
        && out_path.is_file()
        && out_path.metadata().is_ok_and(|m| m.len() > 0)
    {
        return Ok(out_path);
    }

    let _ = std::fs::remove_file(&out_path);
    let stderr = String::from_utf8_lossy(&encode_out.stderr);
    bail!("No se pudo recortar el video: {}", stderr.trim());
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_mm_ss_cleanly() {
        assert_eq!(format_mm_ss(0.0), "00:00");
        assert_eq!(format_mm_ss(9.4), "00:09");
        assert_eq!(format_mm_ss(65.0), "01:05");
        assert_eq!(format_mm_ss(155.2), "02:35");
    }

    #[test]
    fn builds_unique_trimmed_filenames() {
        let p = Path::new("/tmp/nonexistent-dir-da/mi_video.mkv");
        assert_eq!(
            build_unique_trimmed_path(p, false),
            PathBuf::from("/tmp/nonexistent-dir-da/mi_video_recorte.mp4")
        );
        let g = Path::new("/tmp/nonexistent-dir-da/meme.gif");
        assert_eq!(
            build_unique_trimmed_path(g, true),
            PathBuf::from("/tmp/nonexistent-dir-da/meme_recorte.gif")
        );
    }
}
