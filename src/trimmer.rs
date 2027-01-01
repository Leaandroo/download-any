use crate::utils::{hidden_command, is_gif_path, unique_numbered_path};
use anyhow::{Context, Result, bail};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Child, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

pub const PREVIEW_WIDTH: u32 = 460;
pub const PREVIEW_HEIGHT: u32 = 190;
pub const PREVIEW_AUDIO_SUPPORTED: bool = cfg!(any(target_os = "linux", windows));
const PREVIEW_FPS: u32 = 24;
const PREVIEW_FRAME_BYTES: usize = (PREVIEW_WIDTH as usize) * (PREVIEW_HEIGHT as usize) * 4;

pub fn format_mm_ss(seconds: f64) -> String {
    let total = seconds.max(0.0).round() as u64;
    let mins = total / 60;
    let secs = total % 60;
    format!("{mins:02}:{secs:02}")
}

/// Probes total media duration in seconds using the bundled `ffprobe`.
pub fn probe_duration_secs(ffprobe_path: &Path, input_path: &Path) -> Result<f64> {
    let output = hidden_command(ffprobe_path)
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
        .with_context(|| format!("No se pudo ejecutar ffprobe en {}", ffprobe_path.display()))?;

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
    let scale_filter =
        format!("scale={PREVIEW_WIDTH}:{PREVIEW_HEIGHT}:force_original_aspect_ratio=decrease");
    let output = hidden_command(ffmpeg_path)
        .args(["-y", "-loglevel", "error", "-ss", &ts, "-i"])
        .arg(input_path)
        .args([
            "-frames:v",
            "1",
            "-vf",
            &scale_filter,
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

#[cfg(any(windows, test))]
mod winmm_audio {
    use std::io::Read;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::time::{Duration, Instant};

    #[cfg(windows)]
    use std::ffi::c_void;

    #[cfg(windows)]
    type HWaveOut = *mut c_void;
    #[cfg(windows)]
    const WAVE_MAPPER: u32 = u32::MAX;

    pub(super) const WAVE_FORMAT_PCM: u16 = 1;
    pub(super) const WHDR_DONE: u32 = 0x0000_0001;
    pub(super) const WAVERR_STILLPLAYING: u32 = 33;
    pub(super) const WAVEOUT_NUM_BUFS: usize = 4;
    pub(super) const WAVEOUT_CHUNK_BYTES: usize = 44_100 * 4 / 20; // 50ms of stereo 16-bit PCM

    // Win32 `WAVEFORMATEX` is packed to 18 bytes under `pshpack1.h`.
    #[allow(dead_code)]
    #[repr(C, packed(1))]
    #[derive(Clone, Copy)]
    pub(super) struct WaveFormatEx {
        pub(super) w_format_tag: u16,
        pub(super) n_channels: u16,
        pub(super) n_samples_per_sec: u32,
        pub(super) n_avg_bytes_per_sec: u32,
        pub(super) n_block_align: u16,
        pub(super) w_bits_per_sample: u16,
        pub(super) cb_size: u16,
    }

    // All fields of Win32 `WAVEHDR` are naturally aligned with zero padding on both
    // 32-bit (32 bytes, `dw_flags` at offset 16) and 64-bit (48 bytes, `dw_flags` at
    // offset 24). Using `#[repr(C)]` preserves the exact Win32 ABI layout while
    // guaranteeing `align_of::<WaveHdr>() >= align_of::<u32>()` for `read_volatile`.
    #[allow(dead_code)]
    #[repr(C)]
    #[derive(Clone, Copy)]
    pub(super) struct WaveHdr {
        pub(super) lp_data: *mut u8,
        pub(super) dw_buffer_length: u32,
        pub(super) dw_bytes_recorded: u32,
        pub(super) dw_user: usize,
        pub(super) dw_flags: u32,
        pub(super) dw_loops: u32,
        pub(super) lp_next: *mut WaveHdr,
        pub(super) reserved: usize,
    }

    pub(super) trait WaveOutApi {
        type Handle: Copy;

        fn open(&mut self, wfx: &WaveFormatEx) -> Option<Self::Handle>;
        unsafe fn prepare_header(
            &mut self,
            hwo: Self::Handle,
            pwh: *mut WaveHdr,
            cbwh: u32,
        ) -> u32;
        unsafe fn write(&mut self, hwo: Self::Handle, pwh: *mut WaveHdr, cbwh: u32) -> u32;
        unsafe fn unprepare_header(
            &mut self,
            hwo: Self::Handle,
            pwh: *mut WaveHdr,
            cbwh: u32,
        ) -> u32;
        unsafe fn reset(&mut self, hwo: Self::Handle) -> u32;
        unsafe fn close(&mut self, hwo: Self::Handle) -> u32;
        unsafe fn read_header_flags(&self, pwh: *const WaveHdr) -> u32;
    }

    #[cfg(windows)]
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

    #[cfg(windows)]
    pub(super) struct RealWinmmApi;

    #[cfg(windows)]
    impl WaveOutApi for RealWinmmApi {
        type Handle = HWaveOut;

        fn open(&mut self, wfx: &WaveFormatEx) -> Option<Self::Handle> {
            let mut hwo: HWaveOut = std::ptr::null_mut();
            let open_res = unsafe { waveOutOpen(&mut hwo, WAVE_MAPPER, wfx, 0, 0, 0) };
            if open_res == 0 && !hwo.is_null() {
                Some(hwo)
            } else {
                None
            }
        }

        unsafe fn prepare_header(
            &mut self,
            hwo: Self::Handle,
            pwh: *mut WaveHdr,
            cbwh: u32,
        ) -> u32 {
            unsafe { waveOutPrepareHeader(hwo, pwh, cbwh) }
        }

        unsafe fn write(&mut self, hwo: Self::Handle, pwh: *mut WaveHdr, cbwh: u32) -> u32 {
            unsafe { waveOutWrite(hwo, pwh, cbwh) }
        }

        unsafe fn unprepare_header(
            &mut self,
            hwo: Self::Handle,
            pwh: *mut WaveHdr,
            cbwh: u32,
        ) -> u32 {
            unsafe { waveOutUnprepareHeader(hwo, pwh, cbwh) }
        }

        unsafe fn reset(&mut self, hwo: Self::Handle) -> u32 {
            unsafe { waveOutReset(hwo) }
        }

        unsafe fn close(&mut self, hwo: Self::Handle) -> u32 {
            unsafe { waveOutClose(hwo) }
        }

        unsafe fn read_header_flags(&self, pwh: *const WaveHdr) -> u32 {
            unsafe { std::ptr::read_volatile(std::ptr::addr_of!((*pwh).dw_flags)) }
        }
    }

    /// Owns stable, properly aligned heap allocations for `WaveHdr` slots without
    /// creating Rust references (`&WaveHdr` / `&mut WaveHdr`) while the audio driver
    /// holds and asynchronously updates `dw_flags`.
    struct HeaderPool([*mut WaveHdr; WAVEOUT_NUM_BUFS]);

    impl HeaderPool {
        fn new() -> Self {
            Self(std::array::from_fn(|_| {
                Box::into_raw(Box::new(WaveHdr {
                    lp_data: std::ptr::null_mut(),
                    dw_buffer_length: 0,
                    dw_bytes_recorded: 0,
                    dw_user: 0,
                    dw_flags: WHDR_DONE,
                    dw_loops: 0,
                    lp_next: std::ptr::null_mut(),
                    reserved: 0,
                }))
            }))
        }

        fn as_mut_ptr(&self, idx: usize) -> *mut WaveHdr {
            self.0[idx]
        }

        fn as_const_ptr(&self, idx: usize) -> *const WaveHdr {
            self.0[idx] as *const WaveHdr
        }
    }

    impl Drop for HeaderPool {
        fn drop(&mut self) {
            for ptr in self.0 {
                unsafe {
                    drop(Box::from_raw(ptr));
                }
            }
        }
    }

    pub(super) fn stream_pcm_to_waveout<A: WaveOutApi, R: Read>(
        api: &mut A,
        reader: &mut R,
        cancel: &AtomicBool,
        drain_timeout: Duration,
        poll_interval: Duration,
    ) {
        let wfx = WaveFormatEx {
            w_format_tag: WAVE_FORMAT_PCM,
            n_channels: 2,
            n_samples_per_sec: 44_100,
            n_avg_bytes_per_sec: 44_100 * 4,
            n_block_align: 4,
            w_bits_per_sample: 16,
            cb_size: 0,
        };
        let Some(hwo) = api.open(&wfx) else {
            return;
        };

        let hdr_size = std::mem::size_of::<WaveHdr>() as u32;
        let mut buffers: Vec<Vec<u8>> = (0..WAVEOUT_NUM_BUFS)
            .map(|_| vec![0u8; WAVEOUT_CHUNK_BYTES])
            .collect();
        let headers = HeaderPool::new();
        let mut prepared = [false; WAVEOUT_NUM_BUFS];
        let mut in_flight = [false; WAVEOUT_NUM_BUFS];
        let mut idx = 0usize;
        let mut abort_playback = false;

        loop {
            if cancel.load(Ordering::Acquire) {
                break;
            }
            if prepared[idx] {
                while !cancel.load(Ordering::Acquire) {
                    let flags = unsafe { api.read_header_flags(headers.as_const_ptr(idx)) };
                    if (flags & WHDR_DONE) != 0 {
                        break;
                    }
                    std::thread::sleep(poll_interval);
                }
                if cancel.load(Ordering::Acquire) {
                    break;
                }
                let unprep =
                    unsafe { api.unprepare_header(hwo, headers.as_mut_ptr(idx), hdr_size) };
                if unprep != 0 {
                    abort_playback = true;
                    break;
                }
                prepared[idx] = false;
                in_flight[idx] = false;
            }

            let mut read_total = 0usize;
            while read_total < WAVEOUT_CHUNK_BYTES {
                if cancel.load(Ordering::Acquire) {
                    break;
                }
                match reader.read(&mut buffers[idx][read_total..]) {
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

            unsafe {
                headers.as_mut_ptr(idx).write(WaveHdr {
                    lp_data: buffers[idx].as_mut_ptr(),
                    dw_buffer_length: read_total as u32,
                    dw_bytes_recorded: 0,
                    dw_user: 0,
                    dw_flags: 0,
                    dw_loops: 0,
                    lp_next: std::ptr::null_mut(),
                    reserved: 0,
                });
            }
            let prep = unsafe { api.prepare_header(hwo, headers.as_mut_ptr(idx), hdr_size) };
            if prep != 0 {
                abort_playback = true;
                break;
            }
            prepared[idx] = true;
            let wr = unsafe { api.write(hwo, headers.as_mut_ptr(idx), hdr_size) };
            if wr != 0 {
                abort_playback = true;
                break;
            }
            in_flight[idx] = true;
            idx = (idx + 1) % WAVEOUT_NUM_BUFS;
        }

        let all_in_flight_done = |api: &A, in_flight: &[bool; WAVEOUT_NUM_BUFS]| {
            (0..WAVEOUT_NUM_BUFS).all(|i| {
                !in_flight[i]
                    || (unsafe { api.read_header_flags(headers.as_const_ptr(i)) } & WHDR_DONE) != 0
            })
        };

        if !cancel.load(Ordering::Acquire)
            && !abort_playback
            && !all_in_flight_done(api, &in_flight)
        {
            let drain_deadline = Instant::now() + drain_timeout;
            while !cancel.load(Ordering::Acquire)
                && Instant::now() < drain_deadline
                && !all_in_flight_done(api, &in_flight)
            {
                std::thread::sleep(poll_interval);
            }
        }

        if cancel.load(Ordering::Acquire) || !all_in_flight_done(api, &in_flight) {
            unsafe {
                let _ = api.reset(hwo);
            }
        }

        for i in 0..WAVEOUT_NUM_BUFS {
            if prepared[i] {
                let unprep = unsafe { api.unprepare_header(hwo, headers.as_mut_ptr(i), hdr_size) };
                if unprep == WAVERR_STILLPLAYING {
                    unsafe {
                        let _ = api.reset(hwo);
                        let _ = api.unprepare_header(hwo, headers.as_mut_ptr(i), hdr_size);
                    }
                }
                prepared[i] = false;
                in_flight[i] = false;
            }
        }

        let close_res = unsafe { api.close(hwo) };
        if close_res == WAVERR_STILLPLAYING {
            unsafe {
                let _ = api.reset(hwo);
                let _ = api.close(hwo);
            }
        }
    }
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

        let mut api = winmm_audio::RealWinmmApi;
        winmm_audio::stream_pcm_to_waveout(
            &mut api,
            &mut stdout,
            &cancel,
            Duration::from_millis(500),
            Duration::from_millis(5),
        );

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
    let is_gif = is_gif_path(input_path);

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
    unique_numbered_path(parent, &format!("{stem}_recorte"), ext, None)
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

    let is_gif = is_gif_path(input_path);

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
    use super::winmm_audio::{
        WAVEOUT_CHUNK_BYTES, WAVE_FORMAT_PCM, WAVERR_STILLPLAYING, WHDR_DONE, WaveFormatEx,
        WaveHdr, WaveOutApi, stream_pcm_to_waveout,
    };
    use super::*;
    use std::cell::RefCell;
    use std::collections::HashMap;

    const WHDR_PREPARED: u32 = 0x0000_0002;
    const WHDR_INQUEUE: u32 = 0x0000_0010;

    #[derive(Clone, Copy, Debug, PartialEq, Eq)]
    enum MockBufferState {
        Prepared,
        InQueue,
        Done,
    }

    struct MockBufferEntry {
        ptr: *mut WaveHdr,
        state: MockBufferState,
        flag_reads: usize,
    }

    #[derive(Default)]
    struct MockWaveOutState {
        open_calls: usize,
        open_succeeded: bool,
        prepare_calls: usize,
        write_attempts: usize,
        write_successes: usize,
        unprepare_calls: usize,
        unprepare_successes: usize,
        reset_calls: usize,
        close_calls: usize,
        still_playing_errors: usize,
        leaked_prepared_on_close: usize,
        closed: bool,
        buffers: HashMap<usize, MockBufferEntry>,
        fail_open: bool,
        fail_write_on_attempt: Option<usize>,
        complete_after_flag_reads: Option<usize>,
    }

    struct MockWaveOutApi {
        state: RefCell<MockWaveOutState>,
    }

    impl MockWaveOutApi {
        fn new() -> Self {
            Self {
                state: RefCell::new(MockWaveOutState::default()),
            }
        }

        fn with_fail_open(self) -> Self {
            self.state.borrow_mut().fail_open = true;
            self
        }

        fn with_fail_write_on_attempt(self, attempt: usize) -> Self {
            self.state.borrow_mut().fail_write_on_attempt = Some(attempt);
            self
        }

        fn with_complete_after_flag_reads(self, reads: usize) -> Self {
            self.state.borrow_mut().complete_after_flag_reads = Some(reads);
            self
        }

        fn state(&self) -> std::cell::Ref<'_, MockWaveOutState> {
            self.state.borrow()
        }
    }

    impl WaveOutApi for MockWaveOutApi {
        type Handle = u32;

        fn open(&mut self, wfx: &WaveFormatEx) -> Option<Self::Handle> {
            let mut st = self.state.borrow_mut();
            st.open_calls += 1;
            let format_tag = wfx.w_format_tag;
            let channels = wfx.n_channels;
            let sample_rate = wfx.n_samples_per_sec;
            let avg_bytes = wfx.n_avg_bytes_per_sec;
            let block_align = wfx.n_block_align;
            let bits = wfx.w_bits_per_sample;
            let cb_size = wfx.cb_size;
            assert_eq!(format_tag, WAVE_FORMAT_PCM);
            assert_eq!(channels, 2);
            assert_eq!(sample_rate, 44_100);
            assert_eq!(avg_bytes, 44_100 * 4);
            assert_eq!(block_align, 4);
            assert_eq!(bits, 16);
            assert_eq!(cb_size, 0);

            if st.fail_open {
                None
            } else {
                st.open_succeeded = true;
                Some(1)
            }
        }

        unsafe fn prepare_header(
            &mut self,
            hwo: Self::Handle,
            pwh: *mut WaveHdr,
            cbwh: u32,
        ) -> u32 {
            let mut st = self.state.borrow_mut();
            assert_eq!(hwo, 1);
            assert!(!st.closed, "prepare_header called after close");
            assert_eq!(cbwh, std::mem::size_of::<WaveHdr>() as u32);
            assert!(!pwh.is_null());
            assert_eq!((pwh as usize) % std::mem::align_of::<WaveHdr>(), 0);

            let (lp_data, buf_len) = unsafe { ((*pwh).lp_data, (*pwh).dw_buffer_length) };
            assert!(!lp_data.is_null());
            assert!(buf_len > 0 && buf_len % 4 == 0);

            st.prepare_calls += 1;
            let key = pwh as usize;
            assert!(
                !st.buffers.contains_key(&key),
                "header prepared twice without unprepare"
            );
            unsafe {
                let flags_ptr = std::ptr::addr_of_mut!((*pwh).dw_flags);
                let cur = std::ptr::read_volatile(flags_ptr);
                std::ptr::write_volatile(flags_ptr, cur | WHDR_PREPARED);
            }
            st.buffers.insert(
                key,
                MockBufferEntry {
                    ptr: pwh,
                    state: MockBufferState::Prepared,
                    flag_reads: 0,
                },
            );
            0
        }

        unsafe fn write(&mut self, hwo: Self::Handle, pwh: *mut WaveHdr, cbwh: u32) -> u32 {
            let mut st = self.state.borrow_mut();
            assert_eq!(hwo, 1);
            assert!(!st.closed, "write called after close");
            assert_eq!(cbwh, std::mem::size_of::<WaveHdr>() as u32);

            st.write_attempts += 1;
            let key = pwh as usize;
            assert_eq!(
                st.buffers.get(&key).map(|entry| entry.state),
                Some(MockBufferState::Prepared),
                "write called for header not in Prepared state"
            );

            if st.fail_write_on_attempt == Some(st.write_attempts) {
                return 1;
            }

            st.write_successes += 1;
            let entry = st
                .buffers
                .get_mut(&key)
                .expect("header must be registered as prepared");
            entry.state = MockBufferState::InQueue;
            entry.flag_reads = 0;
            unsafe {
                let flags_ptr = std::ptr::addr_of_mut!((*pwh).dw_flags);
                let cur = std::ptr::read_volatile(flags_ptr);
                std::ptr::write_volatile(flags_ptr, (cur & !WHDR_DONE) | WHDR_INQUEUE);
            }
            0
        }

        unsafe fn unprepare_header(
            &mut self,
            hwo: Self::Handle,
            pwh: *mut WaveHdr,
            cbwh: u32,
        ) -> u32 {
            let mut st = self.state.borrow_mut();
            assert_eq!(hwo, 1);
            assert!(!st.closed, "unprepare_header called after close");
            assert_eq!(cbwh, std::mem::size_of::<WaveHdr>() as u32);

            st.unprepare_calls += 1;
            let key = pwh as usize;
            let state = st
                .buffers
                .get(&key)
                .expect("unprepare_header called for unknown or unprepared header")
                .state;
            if state == MockBufferState::InQueue {
                st.still_playing_errors += 1;
                return WAVERR_STILLPLAYING;
            }

            st.buffers.remove(&key);
            unsafe {
                let flags_ptr = std::ptr::addr_of_mut!((*pwh).dw_flags);
                let cur = std::ptr::read_volatile(flags_ptr);
                std::ptr::write_volatile(flags_ptr, cur & !WHDR_PREPARED);
            }
            st.unprepare_successes += 1;
            0
        }

        unsafe fn reset(&mut self, hwo: Self::Handle) -> u32 {
            let mut st = self.state.borrow_mut();
            assert_eq!(hwo, 1);
            assert!(!st.closed, "reset called after close");
            st.reset_calls += 1;

            for entry in st.buffers.values_mut() {
                if entry.state == MockBufferState::InQueue {
                    entry.state = MockBufferState::Done;
                    unsafe {
                        let flags_ptr = std::ptr::addr_of_mut!((*entry.ptr).dw_flags);
                        let cur = std::ptr::read_volatile(flags_ptr);
                        std::ptr::write_volatile(flags_ptr, (cur & !WHDR_INQUEUE) | WHDR_DONE);
                    }
                }
            }
            0
        }

        unsafe fn close(&mut self, hwo: Self::Handle) -> u32 {
            let mut st = self.state.borrow_mut();
            assert_eq!(hwo, 1);
            assert!(!st.closed, "close called twice");
            st.close_calls += 1;

            if st
                .buffers
                .values()
                .any(|entry| entry.state == MockBufferState::InQueue)
            {
                st.still_playing_errors += 1;
                return WAVERR_STILLPLAYING;
            }

            st.leaked_prepared_on_close = st.buffers.len();
            st.closed = true;
            0
        }

        unsafe fn read_header_flags(&self, pwh: *const WaveHdr) -> u32 {
            assert!(!pwh.is_null());
            assert_eq!((pwh as usize) % std::mem::align_of::<WaveHdr>(), 0);
            let flags_addr = unsafe { std::ptr::addr_of!((*pwh).dw_flags) } as usize;
            assert_eq!(flags_addr % std::mem::align_of::<u32>(), 0);

            let mut st = self.state.borrow_mut();
            let complete_after = st.complete_after_flag_reads;
            if let Some(entry) = st.buffers.get_mut(&(pwh as usize))
                && entry.state == MockBufferState::InQueue
            {
                entry.flag_reads += 1;
                if let Some(threshold) = complete_after
                    && entry.flag_reads >= threshold
                {
                    entry.state = MockBufferState::Done;
                    unsafe {
                        let flags_ptr = std::ptr::addr_of_mut!((*entry.ptr).dw_flags);
                        let cur = std::ptr::read_volatile(flags_ptr);
                        std::ptr::write_volatile(flags_ptr, (cur & !WHDR_INQUEUE) | WHDR_DONE);
                    }
                }
            }
            unsafe { std::ptr::read_volatile(std::ptr::addr_of!((*pwh).dw_flags)) }
        }
    }

    struct CancelAfterBytesReader<'a> {
        remaining: usize,
        cancel_after: usize,
        delivered: usize,
        cancel: &'a AtomicBool,
    }

    impl Read for CancelAfterBytesReader<'_> {
        fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
            if self.remaining == 0 {
                return Ok(0);
            }
            let n = buf.len().min(self.remaining);
            buf[..n].fill(0x2A);
            self.remaining -= n;
            self.delivered += n;
            if self.delivered >= self.cancel_after {
                self.cancel.store(true, Ordering::Release);
            }
            Ok(n)
        }
    }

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

    #[test]
    fn winmm_structs_match_abi_layout_and_alignment() {
        assert_eq!(std::mem::size_of::<WaveFormatEx>(), 18);
        let expected_hdr_size = if cfg!(target_pointer_width = "64") {
            48
        } else {
            32
        };
        let expected_flags_offset = if cfg!(target_pointer_width = "64") {
            24
        } else {
            16
        };
        assert_eq!(std::mem::size_of::<WaveHdr>(), expected_hdr_size);
        assert_eq!(
            std::mem::offset_of!(WaveHdr, dw_flags),
            expected_flags_offset
        );
        assert!(std::mem::align_of::<WaveHdr>() >= std::mem::align_of::<u32>());
    }

    #[test]
    fn winmm_resets_before_unprepare_and_close_when_drain_times_out() {
        let mut api = MockWaveOutApi::new();
        let pcm = vec![0x55u8; WAVEOUT_CHUNK_BYTES * 2];
        let mut reader = std::io::Cursor::new(pcm);
        let cancel = AtomicBool::new(false);

        stream_pcm_to_waveout(
            &mut api,
            &mut reader,
            &cancel,
            Duration::from_millis(15),
            Duration::from_millis(2),
        );

        let st = api.state();
        assert_eq!(st.open_calls, 1);
        assert!(st.open_succeeded);
        assert_eq!(st.prepare_calls, 2);
        assert_eq!(st.write_successes, 2);
        assert_eq!(st.reset_calls, 1);
        assert_eq!(st.unprepare_calls, 2);
        assert_eq!(st.unprepare_successes, 2);
        assert_eq!(st.still_playing_errors, 0);
        assert_eq!(st.close_calls, 1);
        assert!(st.closed);
        assert_eq!(st.leaked_prepared_on_close, 0);
        assert!(st.buffers.is_empty());
    }

    #[test]
    fn winmm_resets_and_cleans_up_on_cancellation() {
        let mut api = MockWaveOutApi::new();
        let cancel = AtomicBool::new(false);
        let mut reader = CancelAfterBytesReader {
            remaining: WAVEOUT_CHUNK_BYTES * 6,
            cancel_after: WAVEOUT_CHUNK_BYTES * 3,
            delivered: 0,
            cancel: &cancel,
        };

        stream_pcm_to_waveout(
            &mut api,
            &mut reader,
            &cancel,
            Duration::from_secs(10),
            Duration::from_millis(2),
        );

        let st = api.state();
        assert_eq!(st.open_calls, 1);
        assert_eq!(st.prepare_calls, 2);
        assert_eq!(st.write_successes, 2);
        assert_eq!(st.reset_calls, 1);
        assert_eq!(st.unprepare_calls, 2);
        assert_eq!(st.unprepare_successes, 2);
        assert_eq!(st.still_playing_errors, 0);
        assert_eq!(st.close_calls, 1);
        assert!(st.closed);
        assert_eq!(st.leaked_prepared_on_close, 0);
        assert!(st.buffers.is_empty());
    }

    #[test]
    fn winmm_cleans_up_after_write_failure() {
        let mut api = MockWaveOutApi::new().with_fail_write_on_attempt(2);
        let pcm = vec![0x11u8; WAVEOUT_CHUNK_BYTES * 3];
        let mut reader = std::io::Cursor::new(pcm);
        let cancel = AtomicBool::new(false);

        stream_pcm_to_waveout(
            &mut api,
            &mut reader,
            &cancel,
            Duration::from_millis(15),
            Duration::from_millis(2),
        );

        let st = api.state();
        assert_eq!(st.open_calls, 1);
        assert_eq!(st.prepare_calls, 2);
        assert_eq!(st.write_attempts, 2);
        assert_eq!(st.write_successes, 1);
        assert_eq!(st.reset_calls, 1);
        assert_eq!(st.unprepare_calls, 2);
        assert_eq!(st.unprepare_successes, 2);
        assert_eq!(st.still_playing_errors, 0);
        assert_eq!(st.close_calls, 1);
        assert!(st.closed);
        assert_eq!(st.leaked_prepared_on_close, 0);
        assert!(st.buffers.is_empty());
    }

    #[test]
    fn winmm_drains_cleanly_without_reset_when_buffers_finish() {
        let mut api = MockWaveOutApi::new().with_complete_after_flag_reads(2);
        let pcm = vec![0x33u8; WAVEOUT_CHUNK_BYTES * 6];
        let mut reader = std::io::Cursor::new(pcm);
        let cancel = AtomicBool::new(false);

        stream_pcm_to_waveout(
            &mut api,
            &mut reader,
            &cancel,
            Duration::from_millis(500),
            Duration::from_millis(1),
        );

        let st = api.state();
        assert_eq!(st.open_calls, 1);
        assert_eq!(st.prepare_calls, 6);
        assert_eq!(st.write_successes, 6);
        assert_eq!(st.reset_calls, 0);
        assert_eq!(st.unprepare_calls, 6);
        assert_eq!(st.unprepare_successes, 6);
        assert_eq!(st.still_playing_errors, 0);
        assert_eq!(st.close_calls, 1);
        assert!(st.closed);
        assert_eq!(st.leaked_prepared_on_close, 0);
        assert!(st.buffers.is_empty());
    }

    #[test]
    fn winmm_handles_open_failure_cleanly() {
        let mut api = MockWaveOutApi::new().with_fail_open();
        let pcm = vec![0x44u8; WAVEOUT_CHUNK_BYTES];
        let mut reader = std::io::Cursor::new(pcm);
        let cancel = AtomicBool::new(false);

        stream_pcm_to_waveout(
            &mut api,
            &mut reader,
            &cancel,
            Duration::from_millis(50),
            Duration::from_millis(1),
        );

        let st = api.state();
        assert_eq!(st.open_calls, 1);
        assert!(!st.open_succeeded);
        assert_eq!(st.prepare_calls, 0);
        assert_eq!(st.write_attempts, 0);
        assert_eq!(st.reset_calls, 0);
        assert_eq!(st.unprepare_calls, 0);
        assert_eq!(st.close_calls, 0);
        assert!(!st.closed);
        assert!(st.buffers.is_empty());
    }
}
