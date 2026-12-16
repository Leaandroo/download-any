use crate::bundled::BundledRuntime;
use crate::config::{AudioFormat, DownloadConfig, DownloadMode, VideoContainer};
use anyhow::{Context, Result, bail};
use std::io::{BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::Sender;
use std::sync::{Arc, Mutex};
use url::Url;

#[cfg(windows)]
fn hidden_command(program: &Path) -> Command {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let mut cmd = Command::new(program);
    cmd.creation_flags(CREATE_NO_WINDOW);
    force_utf8_output(&mut cmd);
    cmd
}

#[cfg(not(windows))]
fn hidden_command(program: &Path) -> Command {
    let mut cmd = Command::new(program);
    force_utf8_output(&mut cmd);
    cmd
}

/// yt-dlp is a Python program: when its stdout is a pipe on Windows it writes in the
/// ANSI code page (cp1252), not UTF-8. Force UTF-8 so titles with accents/emoji survive.
fn force_utf8_output(cmd: &mut Command) {
    cmd.env("PYTHONIOENCODING", "utf-8:replace")
        .env("PYTHONUTF8", "1");
}

/// Reads a child pipe line by line until EOF, never stopping on invalid UTF-8.
/// Stopping early would close the pipe and make yt-dlp fail with
/// `[Errno 22] Invalid argument` (Windows) / broken pipe on its next write.
fn for_each_line_lossy<R: std::io::Read>(source: R, mut f: impl FnMut(&str)) {
    let mut reader = BufReader::new(source);
    let mut buf = Vec::new();
    loop {
        buf.clear();
        match reader.read_until(b'\n', &mut buf) {
            Ok(0) => break,
            Ok(_) => {
                while matches!(buf.last(), Some(b'\n' | b'\r')) {
                    buf.pop();
                }
                let decoded = String::from_utf8_lossy(&buf);
                f(&decoded);
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        }
    }
}

/// Passive platform badge inferred purely from the URL host.
/// The user is NEVER asked to select a site — yt-dlp resolves the URL directly.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DetectedPlatform {
    YouTube,
    Twitter,
    Instagram,
    Other,
    Invalid,
}

impl DetectedPlatform {
    pub fn detect(raw_url: &str) -> Self {
        let trimmed = raw_url.trim();
        if trimmed.is_empty() {
            return Self::Invalid;
        }

        let normalized = if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
            trimmed.to_string()
        } else {
            format!("https://{trimmed}")
        };

        let Ok(parsed) = Url::parse(&normalized) else {
            return Self::Invalid;
        };

        let Some(host) = parsed.host_str() else {
            return Self::Invalid;
        };
        let host = host.to_ascii_lowercase();

        if host == "youtu.be"
            || host == "youtube.com"
            || host.ends_with(".youtube.com")
            || host == "youtube-nocookie.com"
            || host.ends_with(".youtube-nocookie.com")
        {
            Self::YouTube
        } else if host == "x.com"
            || host.ends_with(".x.com")
            || host == "twitter.com"
            || host.ends_with(".twitter.com")
            || host == "fxtwitter.com"
            || host == "vxtwitter.com"
            || host == "twimg.com"
            || host.ends_with(".twimg.com")
        {
            Self::Twitter
        } else if host == "instagram.com"
            || host.ends_with(".instagram.com")
            || host == "instagr.am"
        {
            Self::Instagram
        } else if host.contains('.') {
            Self::Other
        } else {
            Self::Invalid
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Self::YouTube => "YouTube",
            Self::Twitter => "Twitter",
            Self::Instagram => "Instagram",
            Self::Other => "Enlace válido",
            Self::Invalid => "Enlace inválido",
        }
    }
}

/// Normalizes user-pasted URLs without asking for platform selection.
pub fn normalize_url(raw_url: &str) -> Result<String> {
    let trimmed = raw_url.trim();
    if trimmed.is_empty() {
        bail!("Pegá un enlace de YouTube, Twitter o Instagram para descargar.");
    }

    let with_scheme = if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        trimmed.to_string()
    } else {
        format!("https://{trimmed}")
    };

    let mut parsed = Url::parse(&with_scheme)
        .with_context(|| format!("La URL no es válida: {trimmed}"))?;

    // Normalize common Twitter embed proxies and trailing `/video/1` (which Twitter's
    // "Copy GIF address" appends, causing yt-dlp to fail with `Media #1 is not a video` on GIFs).
    if let Some(host) = parsed.host_str() {
        let lower = host.to_ascii_lowercase();
        let is_twitter = lower == "x.com"
            || lower.ends_with(".x.com")
            || lower == "twitter.com"
            || lower.ends_with(".twitter.com")
            || lower == "fxtwitter.com"
            || lower == "vxtwitter.com";
        if lower == "fxtwitter.com" || lower == "vxtwitter.com" {
            let _ = parsed.set_host(Some("x.com"));
        }
        if is_twitter {
            let path = parsed.path().trim_end_matches('/').to_string();
            if let Some(stripped) = path
                .strip_suffix("/video/1")
                .or_else(|| path.strip_suffix("/photo/1"))
                && stripped.contains("/status/")
            {
                parsed.set_path(stripped);
            }
        }
    }

    Ok(parsed.to_string())
}

/// Returns true if yt-dlp can embed a cover thumbnail into the selected output format.
pub fn supports_thumbnail_embedding(config: &DownloadConfig) -> bool {
    match config.mode {
        DownloadMode::AudioOnly => config.audio_format != AudioFormat::Wav,
        DownloadMode::VideoAndAudio | DownloadMode::VideoOnly => {
            !matches!(
                config.video_container,
                VideoContainer::Webm | VideoContainer::Gif
            )
        }
    }
}

/// Preferred yt-dlp format sort order for video downloads:
/// keep the requested resolution/framerate, prioritize AV1 (`av01`), and fall back to
/// other codecs preferring the smallest file size / lowest bitrate.
const VIDEO_CODEC_SORT_ORDER: &str = "res,fps,vcodec:av01,+size,+br";

/// Builds the exact yt-dlp CLI arguments using the bundled ffmpeg/ffprobe and QuickJS locations.
pub fn build_ytdlp_args(
    url: &str,
    config: &DownloadConfig,
    ffmpeg_dir: &Path,
    qjs_path: Option<&Path>,
) -> Vec<String> {
    let mut args = vec![
        "--newline".to_string(),
        "--no-quiet".to_string(),
        "--progress".to_string(),
        "--progress-template".to_string(),
        "download:PROG|%(progress._percent_str)s|%(progress._speed_str)s|%(progress._eta_str)s|%(progress._total_bytes_estimate_str)s".to_string(),
        "--no-simulate".to_string(),
        "--print".to_string(),
        "after_move:SAVED_FILE|%(filepath)s".to_string(),
        "--ffmpeg-location".to_string(),
        ffmpeg_dir.to_string_lossy().to_string(),
    ];

    if DetectedPlatform::detect(url) == DetectedPlatform::Twitter
        && config.mode != DownloadMode::AudioOnly
        && config.video_container != VideoContainer::Gif
    {
        args.push("--print".to_string());
        args.push("before_dl:MEDIA_URL|%(url)s|%(requested_formats.0.url)s".to_string());
    }

    if let Some(qjs) = qjs_path {
        args.push("--no-js-runtimes".to_string());
        args.push("--js-runtimes".to_string());
        args.push(format!("quickjs:{}", qjs.to_string_lossy()));
    }

    // Output path & template (always defaults to the user's Downloads directory)
    let out_dir = if config.output_dir.trim().is_empty() {
        DownloadConfig::default_download_dir()
            .to_string_lossy()
            .to_string()
    } else {
        config.output_dir.trim().to_string()
    };
    args.push("-P".to_string());
    args.push(out_dir);
    let template = config.output_template.trim();
    if !template.is_empty() {
        args.push("-o".to_string());
        args.push(template.to_string());
    }

    let extra_args = split_shell_args(&config.extra_args);
    let has_custom_format_sort = extra_args.iter().any(|a| {
        a == "-S"
            || a.starts_with("-S=")
            || a == "--format-sort"
            || a.starts_with("--format-sort=")
    });

    // Format selection based on mode + quality + container
    match config.mode {
        DownloadMode::VideoAndAudio => {
            if config.video_container == VideoContainer::Gif {
                let format_expr = match config.quality.max_height() {
                    Some(h) => format!("bestvideo[height<={h}]/best[height<={h}]/best"),
                    None => "bestvideo/best".to_string(),
                };
                args.push("-f".to_string());
                args.push(format_expr);
                args.push("--recode-video".to_string());
                args.push("gif".to_string());
            } else {
                let format_expr = match (config.quality.max_height(), config.video_container) {
                    (Some(h), VideoContainer::Mp4) => format!(
                        "bestvideo[height<={h}]+bestaudio[ext=m4a]/bestvideo[height<={h}]+bestaudio/best[height<={h}]/best"
                    ),
                    (Some(h), _) => {
                        format!("bestvideo[height<={h}]+bestaudio/best[height<={h}]/best")
                    }
                    (None, VideoContainer::Mp4) => {
                        "bestvideo+bestaudio[ext=m4a]/bestvideo+bestaudio/best".to_string()
                    }
                    (None, _) => "bestvideo+bestaudio/best".to_string(),
                };
                args.push("-f".to_string());
                args.push(format_expr);

                if !has_custom_format_sort {
                    args.push("-S".to_string());
                    args.push(VIDEO_CODEC_SORT_ORDER.to_string());
                }

                if let Some(ext) = config.video_container.ext() {
                    args.push("--merge-output-format".to_string());
                    args.push(ext.to_string());
                }
            }
        }
        DownloadMode::AudioOnly => {
            args.push("-f".to_string());
            args.push("bestaudio/best".to_string());
            args.push("-x".to_string());
            args.push("--audio-format".to_string());
            args.push(config.audio_format.ytdlp_value().to_string());
            args.push("--audio-quality".to_string());
            args.push("0".to_string());
        }
        DownloadMode::VideoOnly => {
            let format_expr = match config.quality.max_height() {
                Some(h) => format!("bestvideo[height<={h}]/bestvideo"),
                None => "bestvideo".to_string(),
            };
            args.push("-f".to_string());
            args.push(format_expr);
            if config.video_container == VideoContainer::Gif {
                args.push("--recode-video".to_string());
                args.push("gif".to_string());
            } else {
                if !has_custom_format_sort {
                    args.push("-S".to_string());
                    args.push(VIDEO_CODEC_SORT_ORDER.to_string());
                }
                if let Some(ext) = config.video_container.ext() {
                    args.push("--remux-video".to_string());
                    args.push(ext.to_string());
                }
            }
        }
    }

    // Download only 1 video by default (prevents Twitter quote-tweets / multi-video posts
    // and Instagram carousels from downloading extra items). Full playlists are only
    // enabled when the user explicitly toggles YouTube playlist downloads.
    let allow_youtube_playlist =
        !config.no_playlist && DetectedPlatform::detect(url) == DetectedPlatform::YouTube;
    if !allow_youtube_playlist {
        args.push("--no-playlist".to_string());
        args.push("--playlist-items".to_string());
        args.push("1".to_string());
    } else {
        args.push("--print".to_string());
        args.push("before_dl:ITEM_TITLE|%(title)s".to_string());
    }

    if config.download_subtitles {
        args.push("--write-subs".to_string());
        args.push("--write-auto-subs".to_string());
        let langs = config.subtitle_langs.trim();
        if !langs.is_empty() {
            args.push("--sub-langs".to_string());
            args.push(langs.to_string());
        }
    }

    if config.embed_subtitles
        && config.mode != DownloadMode::AudioOnly
        && config.video_container != VideoContainer::Gif
    {
        args.push("--embed-subs".to_string());
    }

    if config.embed_thumbnail && supports_thumbnail_embedding(config) {
        args.push("--embed-thumbnail".to_string());
    }

    if config.embed_metadata {
        args.push("--embed-metadata".to_string());
    }

    if config.sponsorblock_remove {
        args.push("--sponsorblock-remove".to_string());
        args.push("sponsor".to_string());
    }

    let has_custom_cookies = extra_args.iter().any(|a| {
        a == "--cookies"
            || a.starts_with("--cookies=")
            || a == "--cookies-from-browser"
            || a.starts_with("--cookies-from-browser=")
    });

    if !has_custom_cookies {
        let cookies_file = config.cookies_file.trim();
        if !cookies_file.is_empty() {
            args.push("--cookies".to_string());
            args.push(cookies_file.to_string());
        } else if let Some(browser_arg) =
            crate::cookies::resolve_cookies_browser_arg(config.cookies_browser)
        {
            args.push("--cookies-from-browser".to_string());
            args.push(browser_arg);
        }
    }

    let rate = config.rate_limit.trim();
    if !rate.is_empty() {
        args.push("--limit-rate".to_string());
        args.push(rate.to_string());
    }

    let has_custom_trim = extra_args
        .iter()
        .any(|a| a == "--trim-filenames" || a.starts_with("--trim-filenames="));
    if !has_custom_trim {
        args.push("--trim-filenames".to_string());
        args.push("180".to_string());
    }

    for extra in extra_args {
        args.push(extra);
    }

    args.push(url.to_string());
    args
}

/// Simple quote-aware splitter for extra yt-dlp flags.
pub fn split_shell_args(input: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut current = String::new();
    let mut in_single = false;
    let mut in_double = false;

    for ch in input.chars() {
        match ch {
            '\'' if !in_double => in_single = !in_single,
            '"' if !in_single => in_double = !in_double,
            c if c.is_whitespace() && !in_single && !in_double => {
                if !current.is_empty() {
                    out.push(std::mem::take(&mut current));
                }
            }
            c => current.push(c),
        }
    }
    if !current.is_empty() {
        out.push(current);
    }
    out
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DownloadStage {
    pub title: String,
    pub detail: String,
    pub is_determinate: bool,
}

impl DownloadStage {
    pub fn new(
        title: impl Into<String>,
        detail: impl Into<String>,
        is_determinate: bool,
    ) -> Self {
        Self {
            title: title.into(),
            detail: detail.into(),
            is_determinate,
        }
    }

    pub fn preparing() -> Self {
        Self::new("Preparando descarga", "Iniciando el proceso...", false)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlaylistProgress {
    pub current: usize,
    pub total: Option<usize>,
    pub current_title: Option<String>,
}

impl PlaylistProgress {
    pub fn new(current: usize, total: Option<usize>) -> Self {
        Self {
            current,
            total,
            current_title: None,
        }
    }

    pub fn badge_label(&self) -> String {
        match self.total {
            Some(total) => format!("Playlist · {} de {}", self.current, total),
            None => format!("Playlist · #{}", self.current),
        }
    }
}

#[derive(Debug, Clone)]
pub enum DownloadEvent {
    Started {
        command_preview: String,
    },
    Stage(DownloadStage),
    PlaylistProgress {
        current: usize,
        total: Option<usize>,
    },
    PlaylistItemTitle(String),
    Progress {
        percent: f32,
        speed: String,
        eta: String,
        total: String,
    },
    Log(String),
    FileSaved(PathBuf),
    Finished {
        success: bool,
        message: String,
    },
}

/// Maps raw yt-dlp stdout/stderr status lines into clear Rioplatense Spanish download stages.
pub fn parse_download_stage(line: &str, is_audio_only: bool) -> Option<DownloadStage> {
    let trimmed = line.trim();
    if trimmed.is_empty() {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();

    if trimmed.starts_with("[Merger]") {
        return Some(DownloadStage::new(
            "Uniendo archivos",
            "Uniendo video y audio...",
            false,
        ));
    }

    if trimmed.starts_with("[VideoRemuxer]") {
        return Some(DownloadStage::new(
            "Empaquetando video",
            "Ajustando el formato del video...",
            false,
        ));
    }

    if trimmed.starts_with("[VideoConvertor]") {
        if lower.contains("gif") {
            return Some(DownloadStage::new(
                "Convirtiendo a GIF",
                "Generando animación GIF...",
                false,
            ));
        }
        return Some(DownloadStage::new(
            "Convirtiendo video",
            "Convirtiendo formato de video...",
            false,
        ));
    }

    if trimmed.starts_with("[ExtractAudio]") {
        return Some(DownloadStage::new(
            "Convirtiendo audio",
            "Extrayendo y convirtiendo el audio...",
            false,
        ));
    }

    if trimmed.starts_with("[SponsorBlock]") || trimmed.starts_with("[ModifyChapters]") {
        return Some(DownloadStage::new(
            "Quitando segmentos",
            "Eliminando segmentos patrocinados...",
            false,
        ));
    }

    if trimmed.starts_with("[EmbedSubtitle]") {
        return Some(DownloadStage::new(
            "Incrustando subtítulos",
            "Agregando subtítulos al video...",
            false,
        ));
    }

    if trimmed.starts_with("[ThumbnailsConvertor]") || trimmed.starts_with("[EmbedThumbnail]") {
        return Some(DownloadStage::new(
            "Incrustando portada",
            "Agregando imagen de portada...",
            false,
        ));
    }

    if trimmed.starts_with("[Metadata]") {
        return Some(DownloadStage::new(
            "Guardando metadatos",
            "Agregando información del archivo...",
            false,
        ));
    }

    if trimmed.starts_with("[Fixup") {
        return Some(DownloadStage::new(
            "Ajustando archivo",
            "Corrigiendo el contenedor final...",
            false,
        ));
    }

    if trimmed.starts_with("[MoveFiles]") {
        return Some(DownloadStage::new(
            "Guardando archivo",
            "Guardando en la carpeta de descargas...",
            false,
        ));
    }

    if let Some(rest) = trimmed.strip_prefix("[download]") {
        let rest = rest.trim();
        if let Some(dest) = rest.strip_prefix("Destination:") {
            let dest_path = dest.trim();
            let dest_lower = dest_path.to_ascii_lowercase();
            let ext = Path::new(dest_path)
                .extension()
                .and_then(|e| e.to_str())
                .map(|e| e.to_ascii_lowercase());
            if matches!(ext.as_deref(), Some("vtt" | "srt" | "ass" | "lrc")) {
                return Some(DownloadStage::new(
                    "Descargando subtítulos",
                    "Descargando subtítulos...",
                    false,
                ));
            }
            if matches!(ext.as_deref(), Some("jpg" | "jpeg" | "png" | "webp")) {
                return Some(DownloadStage::new(
                    "Descargando portada",
                    "Descargando miniatura...",
                    false,
                ));
            }
            let is_audio_ext = matches!(
                ext.as_deref(),
                Some("m4a" | "mp3" | "opus" | "ogg" | "wav" | "flac" | "aac" | "weba")
            );
            let is_known_yt_audio_fmt = [
                ".f233.mp4",
                ".f234.mp4",
                ".f249.webm",
                ".f250.webm",
                ".f251.webm",
                ".f139.m4a",
                ".f140.m4a",
                ".f141.m4a",
                ".f256.m4a",
                ".f258.m4a",
                ".f599.m4a",
                ".f600.webm",
            ]
            .iter()
            .any(|suffix| dest_lower.ends_with(suffix));

            if is_audio_only || is_audio_ext || is_known_yt_audio_fmt {
                return Some(DownloadStage::new(
                    "Descargando audio",
                    "Descargando pista de audio...",
                    true,
                ));
            }
            return Some(DownloadStage::new(
                "Descargando video",
                "Descargando video...",
                true,
            ));
        }

        if let Some(item_rest) = rest.strip_prefix("Downloading item ") {
            let parts: Vec<&str> = item_rest.split_whitespace().collect();
            if parts.len() >= 3 && parts[1].eq_ignore_ascii_case("of") {
                return Some(DownloadStage::new(
                    "Descargando playlist",
                    format!("Elemento {} de {}", parts[0], parts[2]),
                    false,
                ));
            }
        }

        if lower.contains("has already been downloaded") {
            return Some(DownloadStage::new(
                "Verificando archivo",
                "El archivo ya estaba descargado",
                false,
            ));
        }

        return None;
    }

    if trimmed.starts_with("[info]") {
        if lower.contains("thumbnail") {
            return Some(DownloadStage::new(
                "Descargando portada",
                "Descargando miniatura...",
                false,
            ));
        }
        if lower.contains("subtitle") {
            return Some(DownloadStage::new(
                "Descargando subtítulos",
                "Descargando subtítulos...",
                false,
            ));
        }
        if lower.contains("testing format") {
            return Some(DownloadStage::new(
                "Preparando descarga",
                "Verificando formatos disponibles...",
                false,
            ));
        }
        if lower.contains("downloading") {
            return Some(DownloadStage::new(
                "Preparando descarga",
                "Seleccionando la mejor calidad...",
                false,
            ));
        }
        return None;
    }

    if trimmed.starts_with("[hlsnative]") {
        return Some(DownloadStage::new(
            "Preparando transmisión",
            "Obteniendo segmentos del video...",
            false,
        ));
    }

    if lower.contains("solving js challenges") {
        return Some(DownloadStage::new(
            "Procesando contenido",
            "Resolviendo verificación de YouTube...",
            false,
        ));
    }

    if let Some(after_open) = trimmed.strip_prefix('[')
        && let Some(close_idx) = after_open.find(']')
    {
        let tag = after_open[..close_idx].to_ascii_lowercase();
        let body = after_open[close_idx + 1..].to_ascii_lowercase();
        let is_known_extractor = [
            "youtube",
            "twitter",
            "instagram",
            "generic",
            "tiktok",
            "facebook",
            "reddit",
            "twitch",
            "vimeo",
            "soundcloud",
            "threads",
            "bluesky",
        ]
        .iter()
        .any(|name| tag == *name || tag.starts_with(&format!("{name}:")));

        let is_generic_analysis = !tag.is_empty()
            && !matches!(tag.as_str(), "download" | "info" | "debug")
            && [
                "extracting url",
                "downloading webpage",
                "downloading api",
                "downloading player",
                "downloading tv client",
                "downloading m3u8",
                "downloading json",
            ]
            .iter()
            .any(|needle| body.contains(needle));

        if is_known_extractor || is_generic_analysis {
            if tag == "twitter" && body.contains("playlist") {
                return None;
            }
            return Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false,
            ));
        }
    }

    None
}

/// Parses `[download] Downloading item N of M` (or `Downloading video N of M` / `Downloading item N`).
/// Returns `Some((current, total))` only for valid multi-item playlist progress (`total > 1`,
/// unknown total, or `current > 1`), ignoring single-item `1 of 1` runs.
pub fn parse_playlist_item_line(line: &str) -> Option<(usize, Option<usize>)> {
    let rest = line.trim().strip_prefix("[download]")?.trim();
    let item_rest = rest
        .strip_prefix("Downloading item ")
        .or_else(|| rest.strip_prefix("Downloading video "))?;
    let parts: Vec<&str> = item_rest.split_whitespace().collect();
    let current = parts.first()?.parse::<usize>().ok()?;
    if current == 0 {
        return None;
    }

    let total = if parts.len() >= 3 && parts[1].eq_ignore_ascii_case("of") {
        let t = parts[2].parse::<usize>().ok()?;
        if t == 0 {
            return None;
        }
        Some(t)
    } else if parts.len() == 1 {
        None
    } else {
        return None;
    };

    if total == Some(1) && current == 1 {
        return None;
    }

    Some((current, total))
}

/// Parses an `ITEM_TITLE|<title>` line emitted by `--print before_dl:...` for playlists.
pub fn parse_item_title_line(line: &str) -> Option<String> {
    let rest = line.trim().strip_prefix("ITEM_TITLE|")?.trim();
    if rest.is_empty() || rest.eq_ignore_ascii_case("na") {
        return None;
    }
    Some(rest.to_string())
}

/// Parses a `PROG|percent|speed|eta|total` line emitted by our `--progress-template`.
pub fn parse_progress_line(line: &str) -> Option<(f32, String, String, String)> {
    let rest = line.trim().strip_prefix("PROG|")?;
    let mut parts = rest.split('|');
    let pct_raw = parts.next()?.trim().trim_end_matches('%').trim();
    let percent = pct_raw.parse::<f32>().ok()?.clamp(0.0, 100.0);
    let speed = parts.next().unwrap_or("").trim().to_string();
    let eta = parts.next().unwrap_or("").trim().to_string();
    let total = parts.next().unwrap_or("").trim().to_string();
    Some((percent, speed, eta, total))
}

/// Parses a `SAVED_FILE|<filepath>` line emitted by `--print after_move:...`.
pub fn parse_saved_file_line(line: &str) -> Option<PathBuf> {
    let rest = line.trim().strip_prefix("SAVED_FILE|")?.trim();
    if rest.is_empty() {
        return None;
    }
    Some(PathBuf::from(rest))
}

/// Returns true if a URL directly points to Twitter's dedicated animated GIF endpoint.
pub fn is_twitter_gif_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    lower.contains("twimg.com/tweet_video/") || lower.contains("/tweet_video/")
}

/// Parses a `MEDIA_URL|...` line emitted by `--print before_dl:...`.
/// Returns `Some(true)` if the resolved media URL is a Twitter animated GIF (`tweet_video`).
pub fn parse_media_url_is_twitter_gif(line: &str) -> Option<bool> {
    let rest = line.trim().strip_prefix("MEDIA_URL|")?;
    Some(is_twitter_gif_url(rest))
}

fn convert_video_to_gif(ffmpeg_dir: &Path, input_path: &Path) -> Result<PathBuf> {
    #[cfg(windows)]
    let ffmpeg_bin = ffmpeg_dir.join("ffmpeg.exe");
    #[cfg(not(windows))]
    let ffmpeg_bin = ffmpeg_dir.join("ffmpeg");

    let parent = input_path.parent().unwrap_or_else(|| Path::new("."));
    let stem = input_path
        .file_stem()
        .and_then(|s| s.to_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("animacion");

    let mut gif_path = parent.join(format!("{stem}.gif"));
    if gif_path.exists() && gif_path != input_path {
        let mut counter = 1u32;
        loop {
            let candidate = parent.join(format!("{stem} ({counter}).gif"));
            if !candidate.exists() {
                gif_path = candidate;
                break;
            }
            counter += 1;
        }
    }

    let output = hidden_command(&ffmpeg_bin)
        .args(["-y", "-i"])
        .arg(input_path)
        .args([
            "-vf",
            "split[s0][s1];[s0]palettegen[p];[s1][p]paletteuse",
            "-loop",
            "0",
        ])
        .arg(&gif_path)
        .stdin(Stdio::null())
        .output()
        .with_context(|| format!("No se pudo ejecutar ffmpeg en {}", ffmpeg_bin.display()))?;

    if !output.status.success() || !gif_path.is_file() {
        let _ = std::fs::remove_file(&gif_path);
        let stderr = String::from_utf8_lossy(&output.stderr);
        bail!("ffmpeg falló al convertir a GIF: {}", stderr.trim());
    }

    if gif_path != input_path {
        let _ = std::fs::remove_file(input_path);
    }

    Ok(gif_path)
}

#[derive(Clone)]
pub struct CancelHandle {
    child: Arc<Mutex<Option<Child>>>,
    cancelled: Arc<AtomicBool>,
}

impl CancelHandle {
    pub fn new() -> Self {
        Self {
            child: Arc::new(Mutex::new(None)),
            cancelled: Arc::new(AtomicBool::new(false)),
        }
    }

    pub fn cancel(&self) {
        self.cancelled.store(true, Ordering::SeqCst);
        if let Ok(mut guard) = self.child.lock()
            && let Some(child) = guard.as_mut()
        {
            #[cfg(windows)]
            {
                let pid = child.id().to_string();
                let _ = hidden_command(Path::new("taskkill"))
                    .args(["/PID", &pid, "/T", "/F"])
                    .stdin(Stdio::null())
                    .stdout(Stdio::null())
                    .stderr(Stdio::null())
                    .status();
            }
            let _ = child.kill();
        }
    }
}

/// Extracts `(base_status_url, media_index)` from a Twitter URL pointing to `/status/<id>/video/<N>`
/// or `/status/<id>/photo/<N>` (Twitter mobile copies GIF links with `/photo/<N>`).
pub fn extract_twitter_media_index(url: &str) -> Option<(String, u32)> {
    if DetectedPlatform::detect(url) != DetectedPlatform::Twitter {
        return None;
    }
    let parsed = Url::parse(url).ok()?;
    let segments: Vec<&str> = parsed.path_segments()?.filter(|s| !s.is_empty()).collect();
    if segments.len() < 4 {
        return None;
    }
    let status_pos = segments
        .iter()
        .position(|s| s.eq_ignore_ascii_case("status") || s.eq_ignore_ascii_case("statuses"))?;
    if status_pos + 3 >= segments.len() {
        return None;
    }
    let status_id = segments[status_pos + 1];
    if !status_id.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let media_kind = segments[status_pos + 2];
    if !media_kind.eq_ignore_ascii_case("video") && !media_kind.eq_ignore_ascii_case("photo") {
        return None;
    }
    let idx: u32 = segments[status_pos + 3].parse().ok()?;
    if idx == 0 {
        return None;
    }
    let mut base = parsed.clone();
    base.set_query(None);
    base.set_fragment(None);
    let new_path = format!("/{}", segments[..=status_pos + 1].join("/"));
    base.set_path(&new_path);
    Some((base.to_string(), idx))
}

/// Returns `Some((stripped_url, media_index))` when yt-dlp's `--no-playlist` + `/video/<N>` path
/// falsely rejects a multi-GIF/multi-media Twitter post with `"Media #<N> is not a video"`.
pub fn should_retry_twitter_media_index(
    platform: DetectedPlatform,
    url: &str,
    logs: &[String],
) -> Option<(String, u32)> {
    if platform != DetectedPlatform::Twitter {
        return None;
    }
    let combined = logs.join("\n").to_ascii_lowercase();
    if !combined.contains("is not a video") {
        return None;
    }
    extract_twitter_media_index(url)
}

/// Returns true when a YouTube download failed with a transient HTTP 403 Forbidden
/// (and not an auth/age/private error) and should be automatically retried once with fresh extraction.
pub fn should_retry_youtube_403(platform: DetectedPlatform, logs: &[String]) -> bool {
    if platform != DetectedPlatform::YouTube {
        return false;
    }
    let combined = logs.join("\n").to_ascii_lowercase();
    if !combined.contains("http error 403") {
        return false;
    }
    let is_auth_or_restricted = combined.contains("sign in")
        || combined.contains("age-restricted")
        || combined.contains("private video")
        || combined.contains("members-only")
        || combined.contains("login required");
    !is_auth_or_restricted
}

/// Translates raw yt-dlp error logs into clear, human-friendly Rioplatense Spanish messages.
pub fn classify_download_error(logs: &[String]) -> String {
    let combined = logs.join("\n").to_ascii_lowercase();

    // 1. Browser cookie lock / Windows DPAPI / ABE / keyring errors
    if combined.contains("could not copy chrome cookie")
        || combined.contains("failed to decrypt with dpapi")
        || combined.contains("cookie database")
        || combined.contains("cannot find cookies")
        || combined.contains("keyring")
    {
        return "Tu navegador bloqueó el acceso a las cookies. Cerralo un momento, probá con Firefox o usá 'Iniciar sesión' en Ajustes → Sesión y red.".to_string();
    }

    // 2. Auth / age-restricted / private / sensitive / bot check
    if combined.contains("sign in to confirm your age")
        || combined.contains("age-restricted")
        || combined.contains("sign in to confirm you're not a bot")
        || combined.contains("login required")
        || combined.contains("nsfw")
        || combined.contains("sensitive")
        || combined.contains("private video")
        || combined.contains("members-only")
        || combined.contains("confirm your age")
        || combined.contains("inappropriate for some users")
        || combined.contains("must be logged in")
        || combined.contains("cookies")
    {
        return "Este contenido requiere iniciar sesión (es privado, +18 o delicado). Activá 'Automático' o usá 'Iniciar sesión' en Ajustes → Sesión y red.".to_string();
    }

    // 3. Network / DNS / timeout
    if combined.contains("getaddrinfo failed")
        || combined.contains("failed to resolve")
        || combined.contains("connection refused")
        || combined.contains("timed out")
        || combined.contains("network is unreachable")
        || combined.contains("unable to download webpage")
        || combined.contains("temporary failure in name resolution")
    {
        return "Sin conexión a internet o el servidor no respondió. Revisá tu red e intentá de nuevo.".to_string();
    }

    // 4. Unavailable / deleted
    if combined.contains("video unavailable")
        || combined.contains("has been removed")
        || combined.contains("does not exist")
        || combined.contains("http error 404")
        || combined.contains("this video is unavailable")
        || combined.contains("status not found")
    {
        return "El video no está disponible o fue eliminado.".to_string();
    }

    // 5. Geo-blocked
    if combined.contains("not available in your country")
        || combined.contains("geo-restricted")
        || combined.contains("not made this video available in your country")
    {
        return "Este video no está disponible en tu país.".to_string();
    }

    // 6. No video / unsupported URL
    if combined.contains("unsupported url")
        || combined.contains("no video formats found")
        || combined.contains("there is no video in this tweet")
        || combined.contains("is not a video")
    {
        return "No se encontró ningún video descargable en ese enlace.".to_string();
    }

    // 7. Disk space / permissions
    if combined.contains("no space left on device") {
        return "No hay suficiente espacio libre en el disco.".to_string();
    }
    if combined.contains("permission denied") || combined.contains("access is denied") {
        return "No hay permisos para guardar en la carpeta elegida. Probá cambiar la carpeta de destino.".to_string();
    }

    // 8. Extractor outdated / 403 / nsig
    if combined.contains("http error 403")
        || combined.contains("signature extraction failed")
        || combined.contains("unable to extract")
        || combined.contains("nsig")
    {
        return "La plataforma bloqueó la descarga o cambió su formato. Probá actualizar desde la pestaña Actualizar.".to_string();
    }

    // 9. Default fallback
    "No se pudo completar la descarga. Abrí el registro para ver el detalle.".to_string()
}

/// Returns true if the URL points directly to a `.gif` file (e.g. Giphy, Tenor, Imgur, Discord CDN).
pub fn is_direct_gif_url(url: &str) -> bool {
    Url::parse(url)
        .ok()
        .map(|u| u.path().to_ascii_lowercase().ends_with(".gif"))
        .unwrap_or(false)
}

/// Returns true if the URL is a Tenor or Giphy HTML page whose embedded `.gif` should be resolved.
pub fn is_gif_page_host(url: &str) -> bool {
    let Ok(parsed) = Url::parse(url) else {
        return false;
    };
    let Some(host) = parsed.host_str() else {
        return false;
    };
    let lower = host.to_ascii_lowercase();
    lower == "tenor.com"
        || lower.ends_with(".tenor.com")
        || lower == "giphy.com"
        || lower.ends_with(".giphy.com")
}

/// Extracts a direct `.gif` URL from HTML metadata (`og:image` / `contentUrl` / direct media link).
pub fn extract_gif_url_from_html(html: &str) -> Option<String> {
    let lower = html.to_ascii_lowercase();
    let mut search_from = 0usize;
    while let Some(rel) = lower[search_from..].find("https://") {
        let start = search_from + rel;
        let rest = &html[start..];
        let end = rest
            .find(|c: char| matches!(c, '"' | '\'' | '<' | '>' | ' ' | '\n' | '\r' | '\\'))
            .unwrap_or(rest.len());
        let candidate = &rest[..end];
        if is_direct_gif_url(candidate) {
            return Some(candidate.to_string());
        }
        search_from = start + 8;
    }
    None
}

/// Builds a safe `.gif` filename from a direct GIF URL, avoiding collisions in `target_dir`.
fn build_unique_gif_path(target_dir: &Path, gif_url: &str) -> std::path::PathBuf {
    let raw_name = Url::parse(gif_url)
        .ok()
        .and_then(|u| {
            u.path_segments()
                .and_then(|mut s| s.rfind(|seg| !seg.is_empty()).map(str::to_string))
        })
        .unwrap_or_else(|| "animacion.gif".to_string());

    let sanitized: String = raw_name
        .chars()
        .map(|c| match c {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => '_',
            other => other,
        })
        .collect();
    let trimmed = sanitized.trim().trim_matches('.');
    let base_name = if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("giphy.gif") {
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        format!("gif_{ts}.gif")
    } else if trimmed.to_ascii_lowercase().ends_with(".gif") {
        trimmed.to_string()
    } else {
        format!("{trimmed}.gif")
    };

    let mut candidate = target_dir.join(&base_name);
    if !candidate.exists() {
        return candidate;
    }

    let stem = base_name.strip_suffix(".gif").unwrap_or(&base_name);
    let mut counter = 1u32;
    loop {
        candidate = target_dir.join(format!("{stem} ({counter}).gif"));
        if !candidate.exists() {
            return candidate;
        }
        counter += 1;
    }
}

fn resolve_direct_gif_url(url: &str) -> Option<String> {
    if is_direct_gif_url(url) {
        return Some(url.to_string());
    }
    if !is_gif_page_host(url) {
        return None;
    }

    let output = hidden_command(Path::new("curl"))
        .args([
            "-fsSL",
            "--connect-timeout",
            "15",
            "--max-time",
            "30",
            "-A",
            "Mozilla/5.0",
            url,
        ])
        .stdin(Stdio::null())
        .output()
        .ok()?;
    if !output.status.success() {
        return None;
    }
    let html = String::from_utf8_lossy(&output.stdout);
    extract_gif_url_from_html(&html)
}

/// Spawns yt-dlp in a background thread and streams progress + log events to `tx`.
pub fn start_download(
    runtime: BundledRuntime,
    raw_url: String,
    config: DownloadConfig,
    tx: Sender<DownloadEvent>,
) -> CancelHandle {
    let cancel_handle = CancelHandle::new();
    let child_slot = cancel_handle.child.clone();
    let cancelled = cancel_handle.cancelled.clone();

    std::thread::spawn(move || {
        let _ = tx.send(DownloadEvent::Stage(DownloadStage::preparing()));

        let url = match normalize_url(&raw_url) {
            Ok(u) => u,
            Err(err) => {
                let _ = tx.send(DownloadEvent::Finished {
                    success: false,
                    message: err.to_string(),
                });
                return;
            }
        };

        let target_dir = if config.output_dir.trim().is_empty() {
            DownloadConfig::default_download_dir()
        } else {
            std::path::PathBuf::from(config.output_dir.trim())
        };
        if let Err(err) = std::fs::create_dir_all(&target_dir) {
            let _ = tx.send(DownloadEvent::Finished {
                success: false,
                message: format!(
                    "No se pudo crear la carpeta de descargas ({}): {err}",
                    target_dir.display()
                ),
            });
            return;
        }

        // Handle direct `.gif` URLs and Tenor/Giphy pages directly (yt-dlp rejects `image/gif`).
        if is_direct_gif_url(&url) || is_gif_page_host(&url) {
            let _ = tx.send(DownloadEvent::Stage(DownloadStage::new(
                "Analizando enlace",
                "Buscando animación GIF...",
                false,
            )));
        }
        if let Some(direct_gif_url) = resolve_direct_gif_url(&url) {
            let preview = format!("curl -fsSL {direct_gif_url}");
            let _ = tx.send(DownloadEvent::Started {
                command_preview: preview.clone(),
            });

            if cancelled.load(Ordering::SeqCst) {
                let _ = tx.send(DownloadEvent::Finished {
                    success: false,
                    message: "Descarga cancelada.".to_string(),
                });
                return;
            }

            let dest_path = build_unique_gif_path(&target_dir, &direct_gif_url);
            let _ = tx.send(DownloadEvent::Stage(DownloadStage::new(
                "Descargando GIF",
                "Descargando animación...",
                false,
            )));
            let _ = tx.send(DownloadEvent::Log(format!(
                "Descargando GIF directo en {}...",
                dest_path.display()
            )));

            let output = hidden_command(Path::new("curl"))
                .args([
                    "-fsSL",
                    "--connect-timeout",
                    "15",
                    "--max-time",
                    "120",
                    "-A",
                    "Mozilla/5.0",
                    "-o",
                ])
                .arg(&dest_path)
                .arg(&direct_gif_url)
                .stdin(Stdio::null())
                .output();

            match output {
                Ok(out) if out.status.success() && dest_path.is_file() => {
                    let _ = tx.send(DownloadEvent::Progress {
                        percent: 100.0,
                        speed: String::new(),
                        eta: String::new(),
                        total: String::new(),
                    });
                    let _ = tx.send(DownloadEvent::FileSaved(dest_path));
                    let _ = tx.send(DownloadEvent::Finished {
                        success: true,
                        message: "¡Descarga completada!".to_string(),
                    });
                }
                Ok(out) => {
                    let _ = std::fs::remove_file(&dest_path);
                    let err_text = String::from_utf8_lossy(&out.stderr).trim().to_string();
                    let logs = if err_text.is_empty() {
                        vec!["Error al descargar el archivo GIF directo.".to_string()]
                    } else {
                        vec![err_text]
                    };
                    let log_body = format!(
                        "Download Any - Registro de error\nURL: {url}\nComando: $ {preview}\n----------------------------------------\n{}\n",
                        logs.join("\n")
                    );
                    let _ = std::fs::write(target_dir.join("error-log.txt"), log_body);
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: classify_download_error(&logs),
                    });
                }
                Err(err) => {
                    let _ = std::fs::remove_file(&dest_path);
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: format!("No se pudo descargar el GIF: {err}"),
                    });
                }
            }
            return;
        }

        let mut effective_config = config;
        if is_twitter_gif_url(&url) && effective_config.mode != DownloadMode::AudioOnly {
            effective_config.video_container = VideoContainer::Gif;
        }

        let args = build_ytdlp_args(
            &url,
            &effective_config,
            &runtime.ffmpeg_dir,
            runtime.qjs_path.as_deref(),
        );
        let preview = format!("yt-dlp {}", args.join(" "));
        let _ = tx.send(DownloadEvent::Started {
            command_preview: preview.clone(),
        });

        let platform = DetectedPlatform::detect(&url);
        let is_audio_only = effective_config.mode == DownloadMode::AudioOnly;
        let mut current_args = args;

        for attempt in 0..2u8 {
            if cancelled.load(Ordering::SeqCst) {
                let _ = tx.send(DownloadEvent::Finished {
                    success: false,
                    message: "Descarga cancelada.".to_string(),
                });
                return;
            }

            let mut cmd = hidden_command(&runtime.ytdlp_path);
            cmd.args(&current_args)
                .env("PYTHONUNBUFFERED", "1")
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::piped());

            let mut child = match cmd.spawn() {
                Ok(c) => c,
                Err(err) => {
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: format!("No se pudo ejecutar yt-dlp empaquetado: {err}"),
                    });
                    return;
                }
            };

            let stdout = child.stdout.take();
            let stderr = child.stderr.take();

            {
                if let Ok(mut guard) = child_slot.lock() {
                    if cancelled.load(Ordering::SeqCst) {
                        #[cfg(windows)]
                        {
                            let pid = child.id().to_string();
                            let _ = hidden_command(Path::new("taskkill"))
                                .args(["/PID", &pid, "/T", "/F"])
                                .stdin(Stdio::null())
                                .stdout(Stdio::null())
                                .stderr(Stdio::null())
                                .status();
                        }
                        let _ = child.kill();
                        let _ = child.wait();
                        let _ = tx.send(DownloadEvent::Finished {
                            success: false,
                            message: "Descarga cancelada.".to_string(),
                        });
                        return;
                    }
                    *guard = Some(child);
                }
            }

            // Read stderr in a helper thread so pipes never deadlock
            let tx_err = tx.clone();
            let err_thread = std::thread::spawn(move || -> Vec<String> {
                let mut lines = Vec::new();
                if let Some(stderr) = stderr {
                    for_each_line_lossy(stderr, |line| {
                        let trimmed = line.trim();
                        if !trimmed.is_empty() {
                            if let Some((current, total)) = parse_playlist_item_line(trimmed) {
                                let _ = tx_err.send(DownloadEvent::PlaylistProgress {
                                    current,
                                    total,
                                });
                            }
                            if let Some(stage) = parse_download_stage(trimmed, is_audio_only) {
                                let _ = tx_err.send(DownloadEvent::Stage(stage));
                            }
                            let s = trimmed.to_string();
                            let _ = tx_err.send(DownloadEvent::Log(s.clone()));
                            lines.push(s);
                        }
                    });
                }
                lines
            });

            let mut collected_logs = Vec::new();
            let mut detected_twitter_gif = false;
            let mut deferred_gif_files: Vec<PathBuf> = Vec::new();
            if let Some(stdout) = stdout {
                for_each_line_lossy(stdout, |line| {
                    if let Some(is_gif) = parse_media_url_is_twitter_gif(line) {
                        if is_gif {
                            detected_twitter_gif = true;
                        }
                    } else if let Some(title) = parse_item_title_line(line) {
                        let _ = tx.send(DownloadEvent::PlaylistItemTitle(title));
                    } else if let Some(saved_path) = parse_saved_file_line(line) {
                        if detected_twitter_gif {
                            deferred_gif_files.push(saved_path);
                        } else {
                            let _ = tx.send(DownloadEvent::FileSaved(saved_path));
                        }
                    } else if let Some((percent, speed, eta, total)) = parse_progress_line(line) {
                        let _ = tx.send(DownloadEvent::Progress {
                            percent,
                            speed,
                            eta,
                            total,
                        });
                    } else {
                        let trimmed = line.trim();
                        if !trimmed.is_empty() {
                            if let Some((current, total)) = parse_playlist_item_line(trimmed) {
                                let _ = tx.send(DownloadEvent::PlaylistProgress {
                                    current,
                                    total,
                                });
                            }
                            if let Some(stage) = parse_download_stage(trimmed, is_audio_only) {
                                let _ = tx.send(DownloadEvent::Stage(stage));
                            }
                            let s = trimmed.to_string();
                            let _ = tx.send(DownloadEvent::Log(s.clone()));
                            collected_logs.push(s);
                        }
                    }
                });
            }

            if let Ok(err_lines) = err_thread.join() {
                collected_logs.extend(err_lines);
            }

            let exit_status = child_slot
                .lock()
                .ok()
                .and_then(|mut guard| guard.take())
                .and_then(|mut c| c.wait().ok());

            if cancelled.load(Ordering::SeqCst) {
                let _ = tx.send(DownloadEvent::Finished {
                    success: false,
                    message: "Descarga cancelada.".to_string(),
                });
                return;
            }

            match exit_status {
                Some(status) if status.success() => {
                    for saved_path in deferred_gif_files {
                        let already_gif = saved_path
                            .extension()
                            .and_then(|e| e.to_str())
                            .map(|e| e.eq_ignore_ascii_case("gif"))
                            .unwrap_or(false);
                        let final_path = if already_gif {
                            saved_path
                        } else {
                            let _ = tx.send(DownloadEvent::Stage(DownloadStage::new(
                                "Convirtiendo a GIF",
                                "Generando animación GIF...",
                                false,
                            )));
                            let _ = tx.send(DownloadEvent::Log(
                                "GIF de Twitter detectado: convirtiendo automáticamente a .gif..."
                                    .to_string(),
                            ));
                            match convert_video_to_gif(&runtime.ffmpeg_dir, &saved_path) {
                                Ok(gif_path) => gif_path,
                                Err(err) => {
                                    let _ = tx.send(DownloadEvent::Log(format!(
                                        "Aviso: no se pudo convertir a GIF ({err}), se conserva el archivo original."
                                    )));
                                    saved_path
                                }
                            }
                        };
                        let _ = tx.send(DownloadEvent::FileSaved(final_path));
                    }
                    let _ = tx.send(DownloadEvent::Finished {
                        success: true,
                        message: "¡Descarga completada!".to_string(),
                    });
                    return;
                }
                Some(status) => {
                    if attempt == 0 && should_retry_youtube_403(platform, &collected_logs) {
                        let _ = tx.send(DownloadEvent::Stage(DownloadStage::new(
                            "Reintentando descarga",
                            "YouTube rechazó la conexión, reintentando automáticamente...",
                            false,
                        )));
                        let _ = tx.send(DownloadEvent::Log(
                            "YouTube devolvió HTTP 403; reintentando automáticamente con una extracción nueva..."
                                .to_string(),
                        ));
                        for _ in 0..15 {
                            if cancelled.load(Ordering::SeqCst) {
                                let _ = tx.send(DownloadEvent::Finished {
                                    success: false,
                                    message: "Descarga cancelada.".to_string(),
                                });
                                return;
                            }
                            std::thread::sleep(std::time::Duration::from_millis(100));
                        }
                        let insert_pos = current_args.len().saturating_sub(1);
                        current_args.insert(insert_pos, "--no-cache-dir".to_string());
                        continue;
                    }
                    if attempt == 0
                        && let Some((stripped_url, media_index)) =
                            should_retry_twitter_media_index(platform, &url, &collected_logs)
                    {
                        let _ = tx.send(DownloadEvent::Stage(DownloadStage::new(
                            "Reintentando descarga",
                            format!("Obteniendo el archivo #{media_index} de la publicación..."),
                            false,
                        )));
                        let _ = tx.send(DownloadEvent::Log(format!(
                            "Reintentando publicación múltiple de Twitter seleccionando el elemento #{media_index}..."
                        )));
                        let mut retry_cfg = effective_config.clone();
                        retry_cfg.no_playlist = false;
                        let mut retry_args = build_ytdlp_args(
                            &stripped_url,
                            &retry_cfg,
                            &runtime.ffmpeg_dir,
                            runtime.qjs_path.as_deref(),
                        );
                        let insert_pos = retry_args.len().saturating_sub(1);
                        retry_args.insert(insert_pos, "--playlist-items".to_string());
                        retry_args.insert(insert_pos + 1, media_index.to_string());
                        current_args = retry_args;
                        continue;
                    }
                    let msg = if status.code().is_some() {
                        let attempt_preview = format!("yt-dlp {}", current_args.join(" "));
                        let log_body = format!(
                            "Download Any - Registro de error\nURL: {url}\nComando: $ {attempt_preview}\n----------------------------------------\n{}\n",
                            collected_logs.join("\n")
                        );
                        let _ = std::fs::write(target_dir.join("error-log.txt"), log_body);
                        classify_download_error(&collected_logs)
                    } else {
                        "Descarga cancelada.".to_string()
                    };
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: msg,
                    });
                    return;
                }
                None => {
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: "Descarga cancelada.".to_string(),
                    });
                    return;
                }
            }
        }
    });

    cancel_handle
}

const YTDLP_LATEST_RELEASE_API: &str =
    "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest";

/// Parses a dot-separated numeric yt-dlp version string (e.g. `2026.03.13` or `2026.03.13.1`).
pub fn parse_ytdlp_version(raw: &str) -> Option<Vec<u32>> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let without_v = trimmed
        .strip_prefix('v')
        .or_else(|| trimmed.strip_prefix('V'))
        .unwrap_or(trimmed);

    let mut segments = Vec::new();
    for part in without_v.split('.') {
        if part.is_empty() || !part.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        segments.push(part.parse::<u32>().ok()?);
    }

    if segments.len() < 2 {
        return None;
    }
    Some(segments)
}

/// Returns true when `remote` yt-dlp version is strictly newer than `current`.
pub fn is_newer_ytdlp_version(current: &str, remote: &str) -> bool {
    let (Some(cur), Some(rem)) = (parse_ytdlp_version(current), parse_ytdlp_version(remote)) else {
        return false;
    };
    let len = cur.len().max(rem.len());
    for i in 0..len {
        let c = cur.get(i).copied().unwrap_or(0);
        let r = rem.get(i).copied().unwrap_or(0);
        if r != c {
            return r > c;
        }
    }
    false
}

/// Queries the bundled yt-dlp version string (runs completely locally).
pub fn query_bundled_version(runtime: &BundledRuntime) -> String {
    hidden_command(&runtime.ytdlp_path)
        .arg("--version")
        .stdin(Stdio::null())
        .output()
        .ok()
        .and_then(|o| {
            let s = String::from_utf8_lossy(&o.stdout).trim().to_string();
            (!s.is_empty()).then_some(s)
        })
        .unwrap_or_else(|| "desconocida".to_string())
}

/// Lightweight, read-only startup check for whether a newer yt-dlp release exists on GitHub.
/// Never modifies any binary, and silently returns `None` on any error.
pub fn check_ytdlp_update_available(runtime: &BundledRuntime) -> Option<String> {
    let current = query_bundled_version(runtime);
    let latest = crate::updater::fetch_latest_github_tag(YTDLP_LATEST_RELEASE_API)?;
    if is_newer_ytdlp_version(&current, &latest) {
        Some(latest)
    } else {
        None
    }
}

#[derive(Debug, Clone)]
pub enum UpdateEvent {
    Started,
    Log(String),
    Finished {
        success: bool,
        message: String,
        app_restart_required: bool,
        manual_release_url: Option<String>,
    },
}

enum YtdlpUpdateOutcome {
    UpToDate,
    Updated(Option<String>),
    Failed(String),
}

fn run_ytdlp_self_update(runtime: &BundledRuntime, tx: &Sender<UpdateEvent>) -> YtdlpUpdateOutcome {
    runtime.cleanup_stale_old_binary();

    let mut cmd = hidden_command(&runtime.ytdlp_path);
    cmd.arg("-U")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(err) => {
            let _ = tx.send(UpdateEvent::Log(format!("Error al ejecutar yt-dlp -U: {err}")));
            return YtdlpUpdateOutcome::Failed(format!(
                "No se pudo ejecutar yt-dlp para actualizar: {err}"
            ));
        }
    };

    let stdout = child.stdout.take();
    let stderr = child.stderr.take();

    let tx_err = tx.clone();
    let err_thread = std::thread::spawn(move || -> Vec<String> {
        let mut lines = Vec::new();
        if let Some(stderr) = stderr {
            for_each_line_lossy(stderr, |line| {
                let trimmed = line.trim();
                if !trimmed.is_empty() {
                    let s = trimmed.to_string();
                    let _ = tx_err.send(UpdateEvent::Log(s.clone()));
                    lines.push(s);
                }
            });
        }
        lines
    });

    let mut collected = Vec::new();
    if let Some(stdout) = stdout {
        for_each_line_lossy(stdout, |line| {
            let trimmed = line.trim();
            if !trimmed.is_empty() {
                let s = trimmed.to_string();
                let _ = tx.send(UpdateEvent::Log(s.clone()));
                collected.push(s);
            }
        });
    }

    if let Ok(err_lines) = err_thread.join() {
        collected.extend(err_lines);
    }

    let exit_status = child.wait().ok();
    let combined_lower = collected.join("\n").to_ascii_lowercase();

    if let Some(status) = exit_status
        && status.success()
    {
        runtime.cleanup_stale_old_binary();
        runtime.mark_ytdlp_self_updated();
        let ver = query_bundled_version(runtime);
        if combined_lower.contains("is up to date") {
            YtdlpUpdateOutcome::UpToDate
        } else if ver != "desconocida" {
            YtdlpUpdateOutcome::Updated(Some(ver))
        } else {
            YtdlpUpdateOutcome::Updated(None)
        }
    } else if combined_lower.contains("permission denied")
        || combined_lower.contains("access is denied")
        || combined_lower.contains("acceso denegado")
        || combined_lower.contains("errno 13")
        || combined_lower.contains("winerror 5")
    {
        YtdlpUpdateOutcome::Failed(
            "No se pudo actualizar por falta de permisos en la carpeta del ejecutable. \
             Verificá los permisos de escritura o ejecutá la app desde una carpeta de usuario."
                .to_string(),
        )
    } else {
        YtdlpUpdateOutcome::Failed(
            "No se pudo actualizar el motor. Abrí el registro para ver el detalle.".to_string(),
        )
    }
}

/// Runs `yt-dlp -U` and checks GitHub Releases for app updates in a background thread,
/// streaming progress logs and the combined final status to `tx`.
pub fn start_update(runtime: BundledRuntime, tx: Sender<UpdateEvent>) {
    std::thread::spawn(move || {
        let _ = tx.send(UpdateEvent::Started);

        let ytdlp_outcome = run_ytdlp_self_update(&runtime, &tx);

        let app_outcome = crate::updater::check_and_apply_app_update(&mut |line| {
            let _ = tx.send(UpdateEvent::Log(line));
        });

        let (success, message, app_restart_required, manual_release_url) = match app_outcome {
            Ok(crate::updater::AppUpdateOutcome::Updated { version }) => {
                let msg = match ytdlp_outcome {
                    YtdlpUpdateOutcome::Updated(Some(ver)) => format!(
                        "App actualizada a {version} y motor actualizado ({ver}). Reiniciá para aplicar los cambios."
                    ),
                    YtdlpUpdateOutcome::Updated(None) => format!(
                        "App actualizada a {version} y motor actualizado. Reiniciá para aplicar los cambios."
                    ),
                    YtdlpUpdateOutcome::UpToDate => format!(
                        "App actualizada a {version}. Reiniciá para aplicar los cambios."
                    ),
                    YtdlpUpdateOutcome::Failed(_) => format!(
                        "App actualizada a {version}, pero el motor no se pudo actualizar. Reiniciá para aplicar los cambios."
                    ),
                };
                (true, msg, true, None)
            }
            Ok(crate::updater::AppUpdateOutcome::ManualDownloadNeeded { url, reason, .. }) => {
                let (ok, msg) = match ytdlp_outcome {
                    YtdlpUpdateOutcome::Updated(Some(ver)) => {
                        (true, format!("Motor actualizado ({ver}). {reason}"))
                    }
                    YtdlpUpdateOutcome::Updated(None) => {
                        (true, format!("Motor actualizado. {reason}"))
                    }
                    YtdlpUpdateOutcome::UpToDate => (true, reason),
                    YtdlpUpdateOutcome::Failed(_) => {
                        (false, format!("No se pudo actualizar el motor. {reason}"))
                    }
                };
                (ok, msg, false, Some(url))
            }
            Ok(crate::updater::AppUpdateOutcome::UpToDate { .. }) => match ytdlp_outcome {
                YtdlpUpdateOutcome::UpToDate => (
                    true,
                    "Ya tenés la última versión de la app y del motor.".to_string(),
                    false,
                    None,
                ),
                YtdlpUpdateOutcome::Updated(Some(ver)) => (
                    true,
                    format!("Motor actualizado ({ver}) y app al día."),
                    false,
                    None,
                ),
                YtdlpUpdateOutcome::Updated(None) => (
                    true,
                    "Motor actualizado y app al día.".to_string(),
                    false,
                    None,
                ),
                YtdlpUpdateOutcome::Failed(err_msg) => (false, err_msg, false, None),
            },
            Err(app_err) => {
                let _ = tx.send(UpdateEvent::Log(format!(
                    "Error al buscar actualización de la app: {app_err:#}"
                )));
                let msg = match ytdlp_outcome {
                    YtdlpUpdateOutcome::Updated(Some(ver)) => format!(
                        "Motor actualizado ({ver}), pero no se pudo comprobar la versión de la app. Abrí el registro para ver el detalle."
                    ),
                    YtdlpUpdateOutcome::Updated(None) => {
                        "Motor actualizado, pero no se pudo comprobar la versión de la app. Abrí el registro para ver el detalle."
                            .to_string()
                    }
                    YtdlpUpdateOutcome::UpToDate => {
                        "El motor está al día, pero no se pudo comprobar la versión de la app. Abrí el registro para ver el detalle."
                            .to_string()
                    }
                    YtdlpUpdateOutcome::Failed(err_msg) => err_msg,
                };
                (false, msg, false, None)
            }
        };

        let _ = tx.send(UpdateEvent::Finished {
            success,
            message,
            app_restart_required,
            manual_release_url,
        });
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    #[test]
    fn detects_supported_platforms_automatically() {
        assert_eq!(
            DetectedPlatform::detect("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
            DetectedPlatform::YouTube
        );
        assert_eq!(
            DetectedPlatform::detect("https://youtu.be/dQw4w9WgXcQ"),
            DetectedPlatform::YouTube
        );
        assert_eq!(
            DetectedPlatform::detect("https://x.com/user/status/1234567890"),
            DetectedPlatform::Twitter
        );
        assert_eq!(
            DetectedPlatform::detect("https://twitter.com/user/status/1234567890"),
            DetectedPlatform::Twitter
        );
        assert_eq!(DetectedPlatform::Twitter.label(), "Twitter");
        assert_eq!(
            DetectedPlatform::detect("https://www.instagram.com/reel/Cxyz12345/"),
            DetectedPlatform::Instagram
        );
        assert_eq!(
            DetectedPlatform::detect("https://vimeo.com/123456"),
            DetectedPlatform::Other
        );
        assert_eq!(DetectedPlatform::detect(""), DetectedPlatform::Invalid);
    }

    #[test]
    fn builds_args_with_bundled_ffmpeg_location() {
        let cfg = DownloadConfig::default();
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");
        let qjs = PathBuf::from("/tmp/bundled-runtime/qjs");
        let args = build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, Some(&qjs));
        assert!(args.contains(&"--no-quiet".to_string()));
        assert!(args.contains(&"--ffmpeg-location".to_string()));
        assert!(args.contains(&"/tmp/bundled-runtime/bin".to_string()));
        assert!(args.contains(&"--no-js-runtimes".to_string()));
        assert!(args.contains(&"--js-runtimes".to_string()));
        assert!(args.contains(&"quickjs:/tmp/bundled-runtime/qjs".to_string()));
        assert!(args.contains(&"--no-playlist".to_string()));
        assert!(args.contains(&"--playlist-items".to_string()));
        assert!(args.contains(&"--embed-thumbnail".to_string()));
        assert_eq!(args.last().map(String::as_str), Some("https://youtu.be/abc"));
    }

    #[test]
    fn prioritizes_av1_and_smaller_fallback_for_video_modes() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        let mut cfg = DownloadConfig::default();
        cfg.video_container = VideoContainer::Mp4;
        let args = build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None);
        let sort_pos = args.iter().position(|a| a == "-S").expect("missing -S");
        assert_eq!(args.get(sort_pos + 1).map(String::as_str), Some(VIDEO_CODEC_SORT_ORDER));
        let f_pos = args.iter().position(|a| a == "-f").expect("missing -f");
        assert!(
            !args[f_pos + 1].contains("[ext=mp4]"),
            "video stream should not lock out non-mp4 fallback codecs"
        );

        let mut video_only = DownloadConfig::default();
        video_only.mode = DownloadMode::VideoOnly;
        let vo_args = build_ytdlp_args("https://youtu.be/abc", &video_only, &ffmpeg_dir, None);
        assert!(vo_args.contains(&VIDEO_CODEC_SORT_ORDER.to_string()));

        let mut audio_only = DownloadConfig::default();
        audio_only.mode = DownloadMode::AudioOnly;
        let ao_args = build_ytdlp_args("https://youtu.be/abc", &audio_only, &ffmpeg_dir, None);
        assert!(!ao_args.contains(&"-S".to_string()));

        let mut gif_cfg = DownloadConfig::default();
        gif_cfg.video_container = VideoContainer::Gif;
        let gif_args = build_ytdlp_args("https://youtu.be/abc", &gif_cfg, &ffmpeg_dir, None);
        assert!(!gif_args.contains(&"-S".to_string()));

        let mut custom_sort = DownloadConfig::default();
        custom_sort.extra_args = "-S vcodec:h264".to_string();
        let custom_args = build_ytdlp_args("https://youtu.be/abc", &custom_sort, &ffmpeg_dir, None);
        assert!(!custom_args.contains(&VIDEO_CODEC_SORT_ORDER.to_string()));
        assert!(custom_args.contains(&"vcodec:h264".to_string()));
    }

    #[test]
    fn skips_embed_thumbnail_for_webm_and_wav() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        let mut webm_cfg = DownloadConfig::default();
        webm_cfg.embed_thumbnail = true;
        webm_cfg.video_container = VideoContainer::Webm;
        let webm_args = build_ytdlp_args("https://youtu.be/abc", &webm_cfg, &ffmpeg_dir, None);
        assert!(!webm_args.contains(&"--embed-thumbnail".to_string()));

        let mut mkv_cfg = DownloadConfig::default();
        mkv_cfg.embed_thumbnail = true;
        mkv_cfg.video_container = VideoContainer::Mkv;
        let mkv_args = build_ytdlp_args("https://youtu.be/abc", &mkv_cfg, &ffmpeg_dir, None);
        assert!(mkv_args.contains(&"--embed-thumbnail".to_string()));

        let mut wav_cfg = DownloadConfig::default();
        wav_cfg.embed_thumbnail = true;
        wav_cfg.mode = DownloadMode::AudioOnly;
        wav_cfg.audio_format = AudioFormat::Wav;
        let wav_args = build_ytdlp_args("https://youtu.be/abc", &wav_cfg, &ffmpeg_dir, None);
        assert!(!wav_args.contains(&"--embed-thumbnail".to_string()));
    }

    #[test]
    fn youtube_playlist_toggle_allows_playlist_only_for_youtube() {
        let mut cfg = DownloadConfig::default();
        cfg.no_playlist = false;
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime");

        let yt_args = build_ytdlp_args(
            "https://www.youtube.com/watch?v=abc&list=PL123",
            &cfg,
            &ffmpeg_dir,
            None,
        );
        assert!(!yt_args.contains(&"--no-playlist".to_string()));
        assert!(!yt_args.contains(&"--playlist-items".to_string()));

        let tw_args = build_ytdlp_args(
            "https://twitter.com/user/status/1234567890",
            &cfg,
            &ffmpeg_dir,
            None,
        );
        assert!(tw_args.contains(&"--no-playlist".to_string()));
        assert!(tw_args.contains(&"--playlist-items".to_string()));
    }

    #[test]
    fn parses_progress_template_lines() {
        let parsed = parse_progress_line("PROG| 42.5%| 3.20MiB/s|00:12| 50.00MiB").unwrap();
        assert!((parsed.0 - 42.5).abs() < 0.01);
        assert_eq!(parsed.1, "3.20MiB/s");
        assert_eq!(parsed.2, "00:12");
        assert_eq!(parsed.3, "50.00MiB");
    }

    #[test]
    fn parses_saved_file_lines() {
        assert_eq!(
            parse_saved_file_line("SAVED_FILE|/home/user/Downloads/video.mp4"),
            Some(PathBuf::from("/home/user/Downloads/video.mp4"))
        );
        assert_eq!(
            parse_saved_file_line("  SAVED_FILE| C:\\Users\\test\\clip.mp3  "),
            Some(PathBuf::from(r"C:\Users\test\clip.mp3"))
        );
        assert_eq!(parse_saved_file_line("SAVED_FILE|   "), None);
        assert_eq!(parse_saved_file_line("[download] 100% of 10MiB"), None);
    }

    #[test]
    fn splits_quoted_extra_args() {
        let args = split_shell_args(r#"--retries 5 --user-agent "Mozilla/5.0 Test""#);
        assert_eq!(args, vec!["--retries", "5", "--user-agent", "Mozilla/5.0 Test"]);
    }

    #[test]
    fn reads_non_utf8_pipe_lines_without_stopping_early() {
        // Simulates Windows cp1252 output on a tweet title containing accents (0xe1 = 'á', 0xf1 = 'ñ')
        // followed by a progress line and final log line.
        let mut payload = Vec::new();
        payload.extend_from_slice(b"[info] Downloading video thumbnail small ...\r\n");
        payload.extend_from_slice(b"[info] Writing video thumbnail small to: Espa\xf1a caf\xe9 [123].jpg\r\n");
        payload.extend_from_slice(b"PROG| 50.0%| 2.00MiB/s|00:05| 10.00MiB\r\n");
        payload.extend_from_slice(b"[Merger] Merging formats into \"out.mkv\"\n");

        let mut lines = Vec::new();
        for_each_line_lossy(std::io::Cursor::new(payload), |line| {
            lines.push(line.to_string());
        });

        assert_eq!(lines.len(), 4);
        assert_eq!(lines[0], "[info] Downloading video thumbnail small ...");
        assert!(lines[1].starts_with("[info] Writing video thumbnail small to: Espa"));
        assert!(parse_progress_line(&lines[2]).is_some());
        assert_eq!(lines[3], "[Merger] Merging formats into \"out.mkv\"");
    }

    #[test]
    fn adds_default_trim_filenames_unless_overridden() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        let cfg = DownloadConfig::default();
        let args = build_ytdlp_args("https://x.com/user/status/123", &cfg, &ffmpeg_dir, None);
        assert!(args.contains(&"--trim-filenames".to_string()));
        assert!(args.contains(&"180".to_string()));

        let mut custom = DownloadConfig::default();
        custom.extra_args = "--trim-filenames 80".to_string();
        let custom_args =
            build_ytdlp_args("https://x.com/user/status/123", &custom, &ffmpeg_dir, None);
        assert_eq!(
            custom_args.iter().filter(|a| a.as_str() == "--trim-filenames").count(),
            1
        );
        assert!(custom_args.contains(&"80".to_string()));
    }

    #[test]
    fn cookies_file_takes_precedence_over_browser() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");
        let mut cfg = DownloadConfig::default();
        cfg.cookies_browser = crate::config::CookiesBrowser::Firefox;
        cfg.cookies_file = "/tmp/my-cookies.txt".to_string();

        let args = build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None);
        assert!(args.contains(&"--cookies".to_string()));
        assert!(args.contains(&"/tmp/my-cookies.txt".to_string()));
        assert!(!args.contains(&"--cookies-from-browser".to_string()));
    }

    #[test]
    fn classifies_download_errors_in_friendly_spanish() {
        // Windows DPAPI / ABE cookie lock
        let dpapi = classify_download_error(&[
            "ERROR: Failed to decrypt with DPAPI".to_string(),
        ]);
        assert!(dpapi.contains("Tu navegador bloqueó el acceso a las cookies"));

        let locked = classify_download_error(&[
            "ERROR: Could not copy Chrome cookie database".to_string(),
        ]);
        assert!(locked.contains("Tu navegador bloqueó el acceso a las cookies"));

        // Age-restricted / login / bot check
        let age = classify_download_error(&[
            "ERROR: [youtube] abc: Sign in to confirm your age. This video may be inappropriate for some users.".to_string(),
        ]);
        assert!(age.contains("Este contenido requiere iniciar sesión"));

        // Network / DNS
        let net = classify_download_error(&[
            "ERROR: Unable to download webpage: <urlopen error [Errno 11001] getaddrinfo failed>".to_string(),
        ]);
        assert!(net.contains("Sin conexión a internet"));

        // Unavailable
        let unavail = classify_download_error(&[
            "ERROR: [youtube] abc: Video unavailable".to_string(),
        ]);
        assert_eq!(unavail, "El video no está disponible o fue eliminado.");

        // Fallback
        let unknown = classify_download_error(&[
            "ERROR: Something completely unexpected happened".to_string(),
        ]);
        assert_eq!(
            unknown,
            "No se pudo completar la descarga. Abrí el registro para ver el detalle."
        );
    }

    #[test]
    fn detects_direct_gif_and_extracts_from_html() {
        assert!(is_direct_gif_url("https://media.giphy.com/media/abc/giphy.gif?cid=123"));
        assert!(is_direct_gif_url("https://media1.tenor.com/m/xyz/cat.GIF"));
        assert!(!is_direct_gif_url("https://x.com/user/status/123"));
        assert!(is_gif_page_host("https://tenor.com/view/funny-cat-123"));
        assert!(is_gif_page_host("https://giphy.com/gifs/abc-123"));

        let html = r#"<meta property="og:image" content="https://media1.tenor.com/m/abc/cat.gif">"#;
        assert_eq!(
            extract_gif_url_from_html(html).as_deref(),
            Some("https://media1.tenor.com/m/abc/cat.gif")
        );

        assert_eq!(
            normalize_url("https://x.com/miensha00/status/2119869530327732250/video/1").unwrap(),
            "https://x.com/miensha00/status/2119869530327732250"
        );
        assert_eq!(
            normalize_url("https://x.com/miensha00/status/2119869530327732250/video/2").unwrap(),
            "https://x.com/miensha00/status/2119869530327732250/video/2"
        );
    }

    #[test]
    fn detects_twitter_gif_urls_and_media_print_lines() {
        assert!(is_twitter_gif_url("https://video.twimg.com/tweet_video/AbCdEf123.mp4"));
        assert!(!is_twitter_gif_url("https://video.twimg.com/ext_tw_video/123/pu/vid/720x720/a.mp4"));
        assert_eq!(
            DetectedPlatform::detect("https://video.twimg.com/tweet_video/AbCdEf123.mp4"),
            DetectedPlatform::Twitter
        );
        assert_eq!(
            parse_media_url_is_twitter_gif(
                "MEDIA_URL|https://video.twimg.com/tweet_video/AbCdEf123.mp4|NA"
            ),
            Some(true)
        );
        assert_eq!(
            parse_media_url_is_twitter_gif(
                "MEDIA_URL|https://video.twimg.com/ext_tw_video/123/a.mp4|NA"
            ),
            Some(false)
        );
        assert_eq!(parse_media_url_is_twitter_gif("[download] 100%"), None);

        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");
        let cfg = DownloadConfig::default();
        let tw_args = build_ytdlp_args("https://x.com/user/status/123", &cfg, &ffmpeg_dir, None);
        assert!(tw_args.iter().any(|a| a.starts_with("before_dl:MEDIA_URL|")));

        let yt_args = build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None);
        assert!(!yt_args.iter().any(|a| a.starts_with("before_dl:MEDIA_URL|")));
    }

    #[test]
    fn compares_ytdlp_versions_correctly() {
        assert!(is_newer_ytdlp_version("2026.02.04", "2026.03.13"));
        assert!(is_newer_ytdlp_version("2026.03.13", "2026.03.13.1"));
        assert!(is_newer_ytdlp_version("2025.12.08", "2026.01.01"));
        assert!(is_newer_ytdlp_version("2026.02.04", "2026.2.10"));

        assert!(!is_newer_ytdlp_version("2026.03.13", "2026.03.13"));
        assert!(!is_newer_ytdlp_version("2026.03.13", "2026.3.13"));
        assert!(!is_newer_ytdlp_version("2026.03.13", "2026.03.13.0"));
        assert!(!is_newer_ytdlp_version("2026.03.13", "2026.02.04"));
        assert!(!is_newer_ytdlp_version("desconocida", "2026.03.13"));
        assert!(!is_newer_ytdlp_version("2026.03.13", ""));
        assert!(!is_newer_ytdlp_version("2026.03.13", "invalid"));
    }

    #[test]
    fn parses_download_stages_in_friendly_spanish() {
        assert_eq!(
            parse_download_stage("[youtube] dQw4w9WgXcQ: Downloading webpage", false),
            Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[Instagram] Cxyz12345: Downloading webpage", false),
            Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[twitter] 12345: Downloading GraphQL JSON", false),
            Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[reddit] abc123: Downloading JSON metadata", false),
            Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[dailymotion] x9abc: Downloading webpage", false),
            Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[info] Downloading video thumbnail 41 ...", false),
            Some(DownloadStage::new(
                "Descargando portada",
                "Descargando miniatura...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[info] Writing video subtitles to: clip.es.vtt", false),
            Some(DownloadStage::new(
                "Descargando subtítulos",
                "Descargando subtítulos...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[info] dQw4w9WgXcQ: Downloading 1 format(s): 248+251", false),
            Some(DownloadStage::new(
                "Preparando descarga",
                "Seleccionando la mejor calidad...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[download] Downloading item 2 of 8", false),
            Some(DownloadStage::new(
                "Descargando playlist",
                "Elemento 2 de 8",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/video.f137.mp4", false),
            Some(DownloadStage::new(
                "Descargando video",
                "Descargando video...",
                true
            ))
        );
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/audio.f140.m4a", false),
            Some(DownloadStage::new(
                "Descargando audio",
                "Descargando pista de audio...",
                true
            ))
        );
        // YouTube opus audio stream in .webm container should be classified as audio even in video+audio mode
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/video.f251.webm", false),
            Some(DownloadStage::new(
                "Descargando audio",
                "Descargando pista de audio...",
                true
            ))
        );
        // Audio-only mode classifies generic container downloads as audio while preserving subtitles/thumbnails
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/track.webm", true),
            Some(DownloadStage::new(
                "Descargando audio",
                "Descargando pista de audio...",
                true
            ))
        );
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/subs.es.vtt", true),
            Some(DownloadStage::new(
                "Descargando subtítulos",
                "Descargando subtítulos...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/thumb.webp", true),
            Some(DownloadStage::new(
                "Descargando portada",
                "Descargando miniatura...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[download] clip.mp4 has already been downloaded", false),
            Some(DownloadStage::new(
                "Verificando archivo",
                "El archivo ya estaba descargado",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[Merger] Merging formats into \"video.mp4\"", false),
            Some(DownloadStage::new(
                "Uniendo archivos",
                "Uniendo video y audio...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[VideoRemuxer] Remuxing video from webm to mp4", false),
            Some(DownloadStage::new(
                "Empaquetando video",
                "Ajustando el formato del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[VideoConvertor] Converting video from mp4 to gif", false),
            Some(DownloadStage::new(
                "Convirtiendo a GIF",
                "Generando animación GIF...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[VideoConvertor] Converting video from webm to mkv", false),
            Some(DownloadStage::new(
                "Convirtiendo video",
                "Convirtiendo formato de video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[ExtractAudio] Destination: song.mp3", true),
            Some(DownloadStage::new(
                "Convirtiendo audio",
                "Extrayendo y convirtiendo el audio...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[SponsorBlock] Fetching SponsorBlock segments", false),
            Some(DownloadStage::new(
                "Quitando segmentos",
                "Eliminando segmentos patrocinados...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[EmbedSubtitle] Embedding subtitles in \"video.mkv\"", false),
            Some(DownloadStage::new(
                "Incrustando subtítulos",
                "Agregando subtítulos al video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[EmbedThumbnail] ffmpeg: Adding thumbnail to \"song.mp3\"", true),
            Some(DownloadStage::new(
                "Incrustando portada",
                "Agregando imagen de portada...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[Metadata] Adding metadata to \"video.mp4\"", false),
            Some(DownloadStage::new(
                "Guardando metadatos",
                "Agregando información del archivo...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[FixupM4a] Correcting container of \"audio.m4a\"", false),
            Some(DownloadStage::new(
                "Ajustando archivo",
                "Corrigiendo el contenedor final...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[MoveFiles] Moving file \"a.mp4\" to \"b.mp4\"", false),
            Some(DownloadStage::new(
                "Guardando archivo",
                "Guardando en la carpeta de descargas...",
                false
            ))
        );
        // Errors / warnings should not trigger stage changes
        assert_eq!(parse_download_stage("ERROR: [youtube] abc: Video unavailable", false), None);
        assert_eq!(parse_download_stage("WARNING: [youtube] Some warning", false), None);
        assert_eq!(parse_download_stage("", false), None);
    }

    #[test]
    fn retries_only_transient_youtube_http_403() {
        assert!(should_retry_youtube_403(
            DetectedPlatform::YouTube,
            &["ERROR: unable to download video data: HTTP Error 403: Forbidden".to_string()]
        ));
        assert!(!should_retry_youtube_403(
            DetectedPlatform::Twitter,
            &["ERROR: HTTP Error 403: Forbidden".to_string()]
        ));
        assert!(!should_retry_youtube_403(
            DetectedPlatform::YouTube,
            &[
                "ERROR: Sign in to confirm your age".to_string(),
                "HTTP Error 403".to_string()
            ]
        ));
        assert!(!should_retry_youtube_403(
            DetectedPlatform::YouTube,
            &["ERROR: Video unavailable".to_string()]
        ));
    }

    #[test]
    fn extracts_and_retries_twitter_video_index_urls() {
        let url = "https://x.com/vishalvinjapuri/status/2132360215660220769/video/2";
        assert_eq!(
            extract_twitter_media_index(url),
            Some((
                "https://x.com/vishalvinjapuri/status/2132360215660220769".to_string(),
                2
            ))
        );
        assert_eq!(
            should_retry_twitter_media_index(
                DetectedPlatform::Twitter,
                url,
                &["ERROR: [twitter] 2132360215660220769: Media #2 is not a video".to_string()]
            ),
            Some((
                "https://x.com/vishalvinjapuri/status/2132360215660220769".to_string(),
                2
            ))
        );
        assert_eq!(
            extract_twitter_media_index("https://x.com/user/status/12345"),
            None
        );

        let photo_url = "https://x.com/vishalvinjapuri/status/2132360215660220769/photo/2";
        assert_eq!(
            extract_twitter_media_index(photo_url),
            Some((
                "https://x.com/vishalvinjapuri/status/2132360215660220769".to_string(),
                2
            ))
        );
        assert_eq!(
            should_retry_twitter_media_index(
                DetectedPlatform::Twitter,
                photo_url,
                &["ERROR: [twitter] 2132360215660220769: Media #2 is not a video".to_string()]
            ),
            Some((
                "https://x.com/vishalvinjapuri/status/2132360215660220769".to_string(),
                2
            ))
        );
        assert_eq!(
            normalize_url("https://x.com/miensha00/status/2119869530327732250/photo/1").unwrap(),
            "https://x.com/miensha00/status/2119869530327732250"
        );
        assert_eq!(
            normalize_url(photo_url).unwrap(),
            photo_url
        );
        assert_eq!(
            parse_download_stage("[youtube] [jsc:quickjs] Solving JS challenges using quickjs", false),
            Some(DownloadStage::new(
                "Procesando contenido",
                "Resolviendo verificación de YouTube...",
                false
            ))
        );
    }

    #[test]
    fn parses_playlist_progress_and_item_titles() {
        assert_eq!(
            parse_playlist_item_line("[download] Downloading item 1 of 12"),
            Some((1, Some(12)))
        );
        assert_eq!(
            parse_playlist_item_line("[download] Downloading item 3 of 12"),
            Some((3, Some(12)))
        );
        assert_eq!(
            parse_playlist_item_line("[download] Downloading video 2 of 5"),
            Some((2, Some(5)))
        );
        assert_eq!(
            parse_playlist_item_line("[download] Downloading item 4"),
            Some((4, None))
        );
        // Single-item runs should not show a playlist counter
        assert_eq!(
            parse_playlist_item_line("[download] Downloading item 1 of 1"),
            None
        );
        assert_eq!(
            parse_playlist_item_line("[download] Downloading item 0 of 5"),
            None
        );
        assert_eq!(
            parse_playlist_item_line("[download] Downloading playlist: My List"),
            None
        );

        assert_eq!(
            PlaylistProgress::new(3, Some(12)).badge_label(),
            "Playlist · 3 de 12"
        );
        assert_eq!(
            PlaylistProgress::new(4, None).badge_label(),
            "Playlist · #4"
        );

        assert_eq!(
            parse_item_title_line("ITEM_TITLE|Mi canción favorita"),
            Some("Mi canción favorita".to_string())
        );
        assert_eq!(parse_item_title_line("ITEM_TITLE|NA"), None);
        assert_eq!(parse_item_title_line("ITEM_TITLE|   "), None);
        assert_eq!(parse_item_title_line("[download] 100%"), None);

        let mut cfg = DownloadConfig::default();
        cfg.no_playlist = false;
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime");
        let yt_args = build_ytdlp_args(
            "https://www.youtube.com/playlist?list=PL123",
            &cfg,
            &ffmpeg_dir,
            None,
        );
        assert!(yt_args.contains(&"before_dl:ITEM_TITLE|%(title)s".to_string()));
    }
}
