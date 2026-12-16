use anyhow::{Context, Result, bail};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

pub const PREVIEW_WIDTH: u32 = 460;
pub const PREVIEW_HEIGHT: u32 = 190;
pub const PREVIEW_FPS: u32 = 24;
const PREVIEW_FRAME_BYTES: usize = (PREVIEW_WIDTH as usize) * (PREVIEW_HEIGHT as usize) * 4;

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
            "scale=460:190:force_original_aspect_ratio=decrease",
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

pub struct TrimPreviewFrame {
    pub image: Arc<gpui::RenderImage>,
    pub position_secs: f64,
}

pub struct TrimPreviewHandle {
    cancel: Arc<AtomicBool>,
    finished: Arc<AtomicBool>,
    latest_frame: Arc<Mutex<Option<TrimPreviewFrame>>>,
    video_child: Arc<Mutex<Option<Child>>>,
    audio_child: Arc<Mutex<Option<Child>>>,
}

impl TrimPreviewHandle {
    pub fn take_latest_frame(&self) -> Option<TrimPreviewFrame> {
        self.latest_frame.lock().ok()?.take()
    }

    pub fn is_finished(&self) -> bool {
        self.finished.load(Ordering::Acquire)
    }

    pub fn stop(&self) {
        self.cancel.store(true, Ordering::SeqCst);
        kill_child_slot(&self.video_child);
        kill_child_slot(&self.audio_child);
    }
}

impl Drop for TrimPreviewHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

fn kill_child_slot(slot: &Arc<Mutex<Option<Child>>>) {
    if let Ok(mut guard) = slot.lock()
        && let Some(child) = guard.as_mut()
    {
        let _ = child.kill();
    }
}

fn wait_child_slot(slot: &Arc<Mutex<Option<Child>>>) {
    let taken = slot.lock().ok().and_then(|mut g| g.take());
    if let Some(mut child) = taken {
        let _ = child.wait();
    }
}

fn read_exact_or_eof(reader: &mut impl Read, buf: &mut [u8], cancel: &AtomicBool) -> bool {
    let mut filled = 0usize;
    while filled < buf.len() {
        if cancel.load(Ordering::Acquire) {
            return false;
        }
        match reader.read(&mut buf[filled..]) {
            Ok(0) => return false,
            Ok(n) => filled += n,
            Err(err) if err.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => return false,
        }
    }
    true
}

fn build_preview_video_filter() -> String {
    format!(
        "fps={PREVIEW_FPS},scale={PREVIEW_WIDTH}:{PREVIEW_HEIGHT}:force_original_aspect_ratio=decrease,pad={PREVIEW_WIDTH}:{PREVIEW_HEIGHT}:(ow-iw)/2:(oh-ih)/2:color=0x070707"
    )
}

#[cfg(target_os = "linux")]
fn spawn_preview_audio(
    ffmpeg_path: PathBuf,
    input_path: PathBuf,
    start_arg: String,
    dur_arg: String,
    cancel: Arc<AtomicBool>,
    audio_child_slot: Arc<Mutex<Option<Child>>>,
) {
    std::thread::spawn(move || {
        if cancel.load(Ordering::Acquire) {
            return;
        }
        let Ok(child) = hidden_command(&ffmpeg_path)
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-ss",
                &start_arg,
                "-i",
            ])
            .arg(&input_path)
            .args(["-t", &dur_arg, "-vn", "-f", "pulse", "Download Any"])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
        else {
            return;
        };

        if let Ok(mut guard) = audio_child_slot.lock() {
            *guard = Some(child);
        }
        if cancel.load(Ordering::Acquire) {
            kill_child_slot(&audio_child_slot);
        }

        loop {
            if cancel.load(Ordering::Acquire) {
                kill_child_slot(&audio_child_slot);
                break;
            }
            let exited = audio_child_slot
                .lock()
                .ok()
                .and_then(|mut g| g.as_mut().and_then(|c| c.try_wait().ok().flatten()))
                .is_some();
            if exited {
                break;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        wait_child_slot(&audio_child_slot);
    });
}

#[cfg(windows)]
fn spawn_preview_audio(
    ffmpeg_path: PathBuf,
    input_path: PathBuf,
    start_arg: String,
    dur_arg: String,
    cancel: Arc<AtomicBool>,
    audio_child_slot: Arc<Mutex<Option<Child>>>,
) {
    use std::ffi::c_void;

    type HWaveOut = *mut c_void;
    const WAVE_MAPPER: u32 = u32::MAX;
    const WAVE_FORMAT_PCM: u16 = 1;
    const WHDR_DONE: u32 = 0x0000_0001;

    #[repr(C, packed(1))]
    #[derive(Clone, Copy)]
    struct WaveFormatEx {
        w_format_tag: u16,
        n_channels: u16,
        n_samples_per_sec: u32,
        n_avg_bytes_per_sec: u32,
        n_block_align: u16,
        w_bits_per_sample: u16,
        cb_size: u16,
    }

    #[repr(C, packed(1))]
    #[derive(Clone, Copy)]
    struct WaveHdr {
        lp_data: *mut u8,
        dw_buffer_length: u32,
        dw_bytes_recorded: u32,
        dw_user: usize,
        dw_flags: u32,
        dw_loops: u32,
        lp_next: *mut WaveHdr,
        reserved: usize,
    }

    #[link(name = "winmm")]
    unsafe extern "system" {
        fn waveOutOpen(
            phwo: *mut HWaveOut,
            u_device_id: u32,
            pwfx: *const WaveFormatEx,
            dw_callback: usize,
            dw_instance: usize,
            fdw_open: u32,
        ) -> u32;
        fn waveOutPrepareHeader(hwo: HWaveOut, pwh: *mut WaveHdr, cbwh: u32) -> u32;
        fn waveOutWrite(hwo: HWaveOut, pwh: *mut WaveHdr, cbwh: u32) -> u32;
        fn waveOutUnprepareHeader(hwo: HWaveOut, pwh: *mut WaveHdr, cbwh: u32) -> u32;
        fn waveOutReset(hwo: HWaveOut) -> u32;
        fn waveOutClose(hwo: HWaveOut) -> u32;
    }

    std::thread::spawn(move || {
        if cancel.load(Ordering::Acquire) {
            return;
        }
        let Ok(mut child) = hidden_command(&ffmpeg_path)
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-ss",
                &start_arg,
                "-i",
            ])
            .arg(&input_path)
            .args([
                "-t", &dur_arg, "-vn", "-f", "s16le", "-ac", "2", "-ar", "44100", "pipe:1",
            ])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
        else {
            return;
        };

        let Some(mut stdout) = child.stdout.take() else {
            let _ = child.kill();
            let _ = child.wait();
            return;
        };

        if let Ok(mut guard) = audio_child_slot.lock() {
            *guard = Some(child);
        }
        if cancel.load(Ordering::Acquire) {
            kill_child_slot(&audio_child_slot);
            wait_child_slot(&audio_child_slot);
            return;
        }

        let wfx = WaveFormatEx {
            w_format_tag: WAVE_FORMAT_PCM,
            n_channels: 2,
            n_samples_per_sec: 44_100,
            n_avg_bytes_per_sec: 44_100 * 4,
            n_block_align: 4,
            w_bits_per_sample: 16,
            cb_size: 0,
        };
        let mut hwo: HWaveOut = std::ptr::null_mut();
        let open_res = unsafe { waveOutOpen(&mut hwo, WAVE_MAPPER, &wfx, 0, 0, 0) };
        if open_res != 0 || hwo.is_null() {
            kill_child_slot(&audio_child_slot);
            wait_child_slot(&audio_child_slot);
            return;
        }

        const NUM_BUFS: usize = 4;
        const CHUNK_BYTES: usize = 44_100 * 4 / 20; // 50ms of stereo 16-bit PCM
        let hdr_size = std::mem::size_of::<WaveHdr>() as u32;
        let mut buffers: Vec<Vec<u8>> = (0..NUM_BUFS).map(|_| vec![0u8; CHUNK_BYTES]).collect();
        let mut headers: Vec<Box<WaveHdr>> = (0..NUM_BUFS)
            .map(|_| {
                Box::new(WaveHdr {
                    lp_data: std::ptr::null_mut(),
                    dw_buffer_length: 0,
                    dw_bytes_recorded: 0,
                    dw_user: 0,
                    dw_flags: WHDR_DONE,
                    dw_loops: 0,
                    lp_next: std::ptr::null_mut(),
                    reserved: 0,
                })
            })
            .collect();
        let mut prepared = [false; NUM_BUFS];
        let mut idx = 0usize;

        loop {
            if cancel.load(Ordering::Acquire) {
                break;
            }
            if prepared[idx] {
                while !cancel.load(Ordering::Acquire) {
                    let flags = unsafe { std::ptr::read_unaligned(std::ptr::addr_of!(headers[idx].dw_flags)) };
                    if (flags & WHDR_DONE) != 0 {
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(5));
                }
                if cancel.load(Ordering::Acquire) {
                    break;
                }
                unsafe {
                    let _ = waveOutUnprepareHeader(hwo, headers[idx].as_mut(), hdr_size);
                }
                prepared[idx] = false;
            }

            let mut read_total = 0usize;
            while read_total < CHUNK_BYTES {
                if cancel.load(Ordering::Acquire) {
                    break;
                }
                match stdout.read(&mut buffers[idx][read_total..]) {
                    Ok(0) => break,
                    Ok(n) => read_total += n,
                    Err(err) if err.kind() == std::io::ErrorKind::Interrupted => continue,
                    Err(_) => break,
                }
            }
            // Align to 4-byte stereo 16-bit frame boundary
            read_total &= !3;
            if read_total == 0 || cancel.load(Ordering::Acquire) {
                break;
            }

            *headers[idx] = WaveHdr {
                lp_data: buffers[idx].as_mut_ptr(),
                dw_buffer_length: read_total as u32,
                dw_bytes_recorded: 0,
                dw_user: 0,
                dw_flags: 0,
                dw_loops: 0,
                lp_next: std::ptr::null_mut(),
                reserved: 0,
            };
            let prep = unsafe { waveOutPrepareHeader(hwo, headers[idx].as_mut(), hdr_size) };
            if prep != 0 {
                break;
            }
            prepared[idx] = true;
            let wr = unsafe { waveOutWrite(hwo, headers[idx].as_mut(), hdr_size) };
            if wr != 0 {
                break;
            }
            idx = (idx + 1) % NUM_BUFS;
        }

        if cancel.load(Ordering::Acquire) {
            unsafe {
                let _ = waveOutReset(hwo);
            }
        } else {
            let drain_deadline = Instant::now() + Duration::from_millis(300);
            while !cancel.load(Ordering::Acquire) && Instant::now() < drain_deadline {
                let all_done = (0..NUM_BUFS).all(|i| {
                    !prepared[i]
                        || (unsafe {
                            std::ptr::read_unaligned(std::ptr::addr_of!(headers[i].dw_flags))
                        } & WHDR_DONE)
                            != 0
                });
                if all_done {
                    break;
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            if cancel.load(Ordering::Acquire) {
                unsafe {
                    let _ = waveOutReset(hwo);
                }
            }
        }

        for i in 0..NUM_BUFS {
            if prepared[i] {
                unsafe {
                    let _ = waveOutUnprepareHeader(hwo, headers[i].as_mut(), hdr_size);
                }
            }
        }
        unsafe {
            let _ = waveOutClose(hwo);
        }
        kill_child_slot(&audio_child_slot);
        wait_child_slot(&audio_child_slot);
    });
}

#[cfg(not(any(target_os = "linux", windows)))]
fn spawn_preview_audio(
    _ffmpeg_path: PathBuf,
    _input_path: PathBuf,
    _start_arg: String,
    _dur_arg: String,
    _cancel: Arc<AtomicBool>,
    _audio_child_slot: Arc<Mutex<Option<Child>>>,
) {
}

/// Starts live video + audio preview playback of `[start_secs, start_secs + duration_secs]`
/// using the bundled `ffmpeg`. Dropping or calling `.stop()` on the returned handle halts
/// playback immediately.
pub fn start_trim_preview(
    ffmpeg_path: &Path,
    input_path: &Path,
    start_secs: f64,
    duration_secs: f64,
) -> Result<TrimPreviewHandle> {
    if !input_path.is_file() {
        bail!("El archivo de origen ya no existe.");
    }

    let safe_start = start_secs.max(0.0);
    let safe_dur = duration_secs.max(0.5);
    let start_arg = format!("{safe_start:.3}");
    let dur_arg = format!("{safe_dur:.3}");
    let is_gif = input_path
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case("gif"));

    let cancel = Arc::new(AtomicBool::new(false));
    let finished = Arc::new(AtomicBool::new(false));
    let latest_frame: Arc<Mutex<Option<TrimPreviewFrame>>> = Arc::new(Mutex::new(None));
    let video_child_slot: Arc<Mutex<Option<Child>>> = Arc::new(Mutex::new(None));
    let audio_child_slot: Arc<Mutex<Option<Child>>> = Arc::new(Mutex::new(None));

    let vf = build_preview_video_filter();
    let mut video_child = hidden_command(ffmpeg_path)
        .args(["-nostdin", "-loglevel", "error", "-ss", &start_arg, "-i"])
        .arg(input_path)
        .args([
            "-t",
            &dur_arg,
            "-an",
            "-vf",
            &vf,
            "-f",
            "rawvideo",
            "-pix_fmt",
            "bgra",
            "pipe:1",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .with_context(|| format!("No se pudo iniciar vista previa con {}", ffmpeg_path.display()))?;

    let mut stdout = video_child
        .stdout
        .take()
        .context("No se pudo abrir el flujo de video para la vista previa.")?;

    if let Ok(mut guard) = video_child_slot.lock() {
        *guard = Some(video_child);
    }

    if !is_gif {
        spawn_preview_audio(
            ffmpeg_path.to_path_buf(),
            input_path.to_path_buf(),
            start_arg,
            dur_arg,
            cancel.clone(),
            audio_child_slot.clone(),
        );
    }

    let thread_cancel = cancel.clone();
    let thread_finished = finished.clone();
    let thread_latest = latest_frame.clone();
    let thread_video_slot = video_child_slot.clone();
    let thread_audio_slot = audio_child_slot.clone();

    std::thread::spawn(move || {
        let mut frame_buf = vec![0u8; PREVIEW_FRAME_BYTES];
        let mut playback_origin: Option<Instant> = None;
        let mut frame_index: u64 = 0;

        while read_exact_or_eof(&mut stdout, &mut frame_buf, &thread_cancel) {
            let origin = *playback_origin.get_or_insert_with(Instant::now);
            let rel_secs = frame_index as f64 / PREVIEW_FPS as f64;
            let target = origin + Duration::from_secs_f64(rel_secs);
            let now = Instant::now();

            if target > now {
                let mut remaining = target - now;
                while remaining > Duration::ZERO {
                    if thread_cancel.load(Ordering::Acquire) {
                        break;
                    }
                    let slice = remaining.min(Duration::from_millis(12));
                    std::thread::sleep(slice);
                    let current = Instant::now();
                    if current >= target {
                        break;
                    }
                    remaining = target - current;
                }
                if thread_cancel.load(Ordering::Acquire) {
                    break;
                }
            } else if frame_index > 0
                && now.duration_since(target) > Duration::from_millis(80)
            {
                frame_index += 1;
                continue;
            }

            if let Some(rgba) =
                image::RgbaImage::from_raw(PREVIEW_WIDTH, PREVIEW_HEIGHT, frame_buf.clone())
            {
                let render_img = Arc::new(gpui::RenderImage::new(vec![image::Frame::new(rgba)]));
                let position_secs = (safe_start + rel_secs).min(safe_start + safe_dur);
                if let Ok(mut guard) = thread_latest.lock() {
                    *guard = Some(TrimPreviewFrame {
                        image: render_img,
                        position_secs,
                    });
                }
            }

            frame_index += 1;
        }

        // Wait cleanly for video child; terminate audio if cancelled or once clip finishes.
        if thread_cancel.load(Ordering::Acquire) {
            kill_child_slot(&thread_video_slot);
            kill_child_slot(&thread_audio_slot);
        }
        wait_child_slot(&thread_video_slot);
        // Stop any remaining audio tail cleanly once video segment finishes.
        thread_cancel.store(true, Ordering::SeqCst);
        kill_child_slot(&thread_audio_slot);
        thread_finished.store(true, Ordering::Release);
    });

    Ok(TrimPreviewHandle {
        cancel,
        finished,
        latest_frame,
        video_child: video_child_slot,
        audio_child: audio_child_slot,
    })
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

    #[test]
    fn builds_preview_video_filter_with_expected_dimensions() {
        let vf = build_preview_video_filter();
        assert!(vf.contains(&format!("fps={PREVIEW_FPS}")));
        assert!(vf.contains(&format!("scale={PREVIEW_WIDTH}:{PREVIEW_HEIGHT}")));
        assert!(vf.contains(&format!("pad={PREVIEW_WIDTH}:{PREVIEW_HEIGHT}")));
    }
}
