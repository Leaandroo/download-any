use crate::bundled::BundledRuntime;
use crate::config::{AudioFormat, DownloadConfig, DownloadMode, VideoContainer};
use crate::utils::{
    configure_process_group, hidden_command, is_gif_path, kill_process_tree,
    terminate_process_tree, unique_numbered_path,
};
use anyhow::{Context, Result, bail};
use std::io::{BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::Sender;
use std::sync::{Arc, Mutex};
use url::Url;

/// yt-dlp is a Python program: when its stdout is a pipe on Windows it writes in the
/// ANSI code page (cp1252), not UTF-8. Force UTF-8 so titles with accents/emoji survive.
fn ytdlp_command(program: &Path) -> Command {
    let mut cmd = hidden_command(program);
    cmd.env("PYTHONIOENCODING", "utf-8:replace")
        .env("PYTHONUTF8", "1");
    cmd
}

fn parse_url_with_default_scheme(raw_url: &str) -> Option<Url> {
    let trimmed = raw_url.trim();
    if trimmed.is_empty() {
        return None;
    }
    let normalized = if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        trimmed.to_string()
    } else {
        format!("https://{trimmed}")
    };
    Url::parse(&normalized).ok()
}

fn is_twitter_host(host_lower: &str) -> bool {
    host_lower == "x.com"
        || host_lower.ends_with(".x.com")
        || host_lower == "twitter.com"
        || host_lower.ends_with(".twitter.com")
        || host_lower == "fxtwitter.com"
        || host_lower == "vxtwitter.com"
        || host_lower == "twimg.com"
        || host_lower.ends_with(".twimg.com")
}

fn write_error_log(target_dir: &Path, url: &str, command_preview: &str, logs: &[String]) {
    let log_body = format!(
        "Download Any - Registro de error\nURL: {url}\nComando: $ {command_preview}\n----------------------------------------\n{}\n",
        logs.join("\n")
    );
    let _ = std::fs::write(target_dir.join("error-log.txt"), log_body);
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
        let Some(parsed) = parse_url_with_default_scheme(raw_url) else {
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
        } else if is_twitter_host(&host) {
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

    let mut parsed = parse_url_with_default_scheme(trimmed)
        .with_context(|| format!("La URL no es válida: {trimmed}"))?;

    // Normalize common Twitter embed proxies and trailing `/video/1` (which Twitter's
    // "Copy GIF address" appends, causing yt-dlp to fail with `Media #1 is not a video` on GIFs).
    if let Some(host) = parsed.host_str() {
        let lower = host.to_ascii_lowercase();
        if lower == "fxtwitter.com" || lower == "vxtwitter.com" {
            let _ = parsed.set_host(Some("x.com"));
        }
        if is_twitter_host(&lower) {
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
/// preserve yt-dlp's video-first and original-language audio priority (`hasvid,ie_pref,lang`)
/// so YouTube auto-dubbed tracks never win over the original audio just for being smaller,
/// then keep the requested resolution/framerate, prioritize AV1 (`av01`), and fall back to
/// other codecs preferring the smallest file size / lowest bitrate.
const VIDEO_CODEC_SORT_ORDER: &str = "hasvid,ie_pref,lang,res,fps,vcodec:av01,+size,+br";

/// Builds the exact yt-dlp CLI arguments using the bundled ffmpeg/ffprobe and QuickJS locations.
#[cfg(test)]
pub fn build_ytdlp_args(
    url: &str,
    config: &DownloadConfig,
    ffmpeg_dir: &Path,
    qjs_path: Option<&Path>,
) -> Vec<String> {
    build_ytdlp_args_inner(url, config, ffmpeg_dir, qjs_path, None, None)
}

fn build_ytdlp_args_inner(
    url: &str,
    config: &DownloadConfig,
    ffmpeg_dir: &Path,
    qjs_path: Option<&Path>,
    temp_dir: Option<&Path>,
    override_playlist_item: Option<u32>,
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

    let extra_args = split_shell_args(&config.extra_args);
    let has_custom_temp_path = extra_args
        .iter()
        .any(|a| a.to_ascii_lowercase().starts_with("temp:"));

    // Output path & template (always defaults to the user's Downloads directory).
    // Route intermediate/partial files into a per-download temp directory so cancelling
    // or aborting leaves zero `.part`/`.ytdl`/unmerged garbage files in the output folder.
    let out_dir = config.effective_output_dir().to_string_lossy().to_string();
    args.push("-P".to_string());
    args.push(out_dir);
    if let Some(temp) = temp_dir
        && !has_custom_temp_path
    {
        args.push("-P".to_string());
        args.push(format!("temp:{}", temp.to_string_lossy()));
    }
    let template = config.output_template.trim();
    if !template.is_empty() {
        args.push("-o".to_string());
        args.push(template.to_string());
    }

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
    if let Some(item_idx) = override_playlist_item {
        args.push("--playlist-items".to_string());
        args.push(item_idx.to_string());
    } else if !allow_youtube_playlist {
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

fn run_cancellable_output(
    mut cmd: Command,
    child_slot: &Arc<Mutex<Option<Child>>>,
    cancelled: &Arc<AtomicBool>,
) -> std::io::Result<Option<std::process::Output>> {
    if cancelled.load(Ordering::SeqCst) {
        return Ok(None);
    }
    configure_process_group(&mut cmd);
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    let mut child = cmd.spawn()?;
    let stdout = child.stdout.take();
    let stderr = child.stderr.take();

    {
        if let Ok(mut guard) = child_slot.lock() {
            if cancelled.load(Ordering::SeqCst) {
                kill_process_tree(&mut child);
                let _ = child.wait();
                return Ok(None);
            }
            *guard = Some(child);
        }
    }

    let stderr_handle = std::thread::spawn(move || -> Vec<u8> {
        let mut buf = Vec::new();
        if let Some(mut s) = stderr {
            let _ = std::io::Read::read_to_end(&mut s, &mut buf);
        }
        buf
    });
    let mut stdout_buf = Vec::new();
    if let Some(mut s) = stdout {
        let _ = std::io::Read::read_to_end(&mut s, &mut stdout_buf);
    }
    let stderr_buf = stderr_handle.join().unwrap_or_default();

    let status = child_slot
        .lock()
        .ok()
        .and_then(|mut guard| guard.take())
        .and_then(|mut c| c.wait().ok());

    if cancelled.load(Ordering::SeqCst) {
        return Ok(None);
    }

    let Some(status) = status else {
        return Ok(None);
    };

    Ok(Some(std::process::Output {
        status,
        stdout: stdout_buf,
        stderr: stderr_buf,
    }))
}

fn convert_video_to_gif(
    ffmpeg_path: &Path,
    input_path: &Path,
    child_slot: &Arc<Mutex<Option<Child>>>,
    cancelled: &Arc<AtomicBool>,
) -> Result<Option<PathBuf>> {
    let parent = input_path.parent().unwrap_or_else(|| Path::new("."));
    let stem = input_path
        .file_stem()
        .and_then(|s| s.to_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("animacion");

    let gif_path = unique_numbered_path(parent, stem, "gif", Some(input_path));

    let mut cmd = hidden_command(ffmpeg_path);
    cmd.args(["-y", "-i"])
        .arg(input_path)
        .args([
            "-vf",
            "split[s0][s1];[s0]palettegen[p];[s1][p]paletteuse",
            "-loop",
            "0",
        ])
        .arg(&gif_path);

    let output = run_cancellable_output(cmd, child_slot, cancelled)
        .with_context(|| format!("No se pudo ejecutar ffmpeg en {}", ffmpeg_path.display()))?;

    let Some(output) = output else {
        if gif_path != input_path {
            let _ = std::fs::remove_file(&gif_path);
        }
        return Ok(None);
    };

    if !output.status.success() || !gif_path.is_file() {
        let _ = std::fs::remove_file(&gif_path);
        let stderr = String::from_utf8_lossy(&output.stderr);
        bail!("ffmpeg falló al convertir a GIF: {}", stderr.trim());
    }

    if gif_path != input_path {
        let _ = std::fs::remove_file(input_path);
    }

    Ok(Some(gif_path))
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
        let has_running_child = if let Ok(mut guard) = self.child.lock() {
            if let Some(child) = guard.as_mut() {
                terminate_process_tree(child);
                true
            } else {
                false
            }
        } else {
            false
        };

        #[cfg(unix)]
        if has_running_child {
            let child_slot = self.child.clone();
            std::thread::spawn(move || {
                for _ in 0..14 {
                    std::thread::sleep(std::time::Duration::from_millis(25));
                    let Ok(mut guard) = child_slot.lock() else {
                        return;
                    };
                    let Some(child) = guard.as_mut() else {
                        return;
                    };
                    if matches!(child.try_wait(), Ok(Some(_))) {
                        return;
                    }
                }
                if let Ok(mut guard) = child_slot.lock()
                    && let Some(child) = guard.as_mut()
                {
                    kill_process_tree(child);
                }
            });
        }
        #[cfg(not(unix))]
        let _ = has_running_child;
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
            .find(['"', '\'', '<', '>', ' ', '\n', '\r', '\\'])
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
    let stem = if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("giphy.gif") {
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        format!("gif_{ts}")
    } else if trimmed.len() >= 4 && trimmed[trimmed.len() - 4..].eq_ignore_ascii_case(".gif") {
        trimmed[..trimmed.len() - 4].to_string()
    } else {
        trimmed.to_string()
    };

    unique_numbered_path(target_dir, &stem, "gif", None)
}

fn resolve_direct_gif_url(
    url: &str,
    child_slot: &Arc<Mutex<Option<Child>>>,
    cancelled: &Arc<AtomicBool>,
) -> Option<String> {
    if is_direct_gif_url(url) {
        return Some(url.to_string());
    }
    if !is_gif_page_host(url) {
        return None;
    }

    let mut cmd = hidden_command(Path::new("curl"));
    cmd.args([
        "-fsSL",
        "--connect-timeout",
        "15",
        "--max-time",
        "30",
        "-A",
        "Mozilla/5.0",
        url,
    ]);
    let output = run_cancellable_output(cmd, child_slot, cancelled).ok()??;
    if !output.status.success() {
        return None;
    }
    let html = String::from_utf8_lossy(&output.stdout);
    extract_gif_url_from_html(&html)
}

/// Per-download temporary staging folder placed inside the output directory so
/// completed files move atomically on the same filesystem while cancelled or failed
/// downloads leave zero partial/intermediate files behind.
struct DownloadTempDir {
    path: PathBuf,
}

impl DownloadTempDir {
    fn create_in(target_dir: &Path) -> Option<Self> {
        let pid = std::process::id();
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let path = target_dir.join(format!(".download-any-tmp-{pid}-{nanos}"));
        std::fs::create_dir_all(&path).ok()?;
        Some(Self { path })
    }

    fn path(&self) -> &Path {
        &self.path
    }

    fn cleanup(&self) {
        for attempt in 0..10 {
            if !self.path.exists() {
                return;
            }
            if std::fs::remove_dir_all(&self.path).is_ok() {
                return;
            }
            if attempt < 9 {
                std::thread::sleep(std::time::Duration::from_millis(50));
            }
        }
    }
}

impl Drop for DownloadTempDir {
    fn drop(&mut self) {
        self.cleanup();
    }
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

        let target_dir = config.effective_output_dir();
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
        if let Some(direct_gif_url) = resolve_direct_gif_url(&url, &child_slot, &cancelled) {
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

            let mut cmd = hidden_command(Path::new("curl"));
            cmd.args([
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
            .arg(&direct_gif_url);
            let output = run_cancellable_output(cmd, &child_slot, &cancelled);

            match output {
                Ok(None) => {
                    let _ = std::fs::remove_file(&dest_path);
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: "Descarga cancelada.".to_string(),
                    });
                }
                Ok(Some(out)) if out.status.success() && dest_path.is_file() => {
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
                Ok(Some(out)) => {
                    let _ = std::fs::remove_file(&dest_path);
                    let err_text = String::from_utf8_lossy(&out.stderr).trim().to_string();
                    let logs = if err_text.is_empty() {
                        vec!["Error al descargar el archivo GIF directo.".to_string()]
                    } else {
                        vec![err_text]
                    };
                    write_error_log(&target_dir, &url, &preview, &logs);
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
        if cancelled.load(Ordering::SeqCst) {
            let _ = tx.send(DownloadEvent::Finished {
                success: false,
                message: "Descarga cancelada.".to_string(),
            });
            return;
        }

        let mut effective_config = config;
        if is_twitter_gif_url(&url) && effective_config.mode != DownloadMode::AudioOnly {
            effective_config.video_container = VideoContainer::Gif;
        }

        let temp_dir_guard = DownloadTempDir::create_in(&target_dir);
        let temp_dir_path = temp_dir_guard.as_ref().map(DownloadTempDir::path);

        let args = build_ytdlp_args_inner(
            &url,
            &effective_config,
            &runtime.ffmpeg_dir,
            runtime.qjs_path.as_deref(),
            temp_dir_path,
            None,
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
                drop(temp_dir_guard);
                let _ = tx.send(DownloadEvent::Finished {
                    success: false,
                    message: "Descarga cancelada.".to_string(),
                });
                return;
            }

            let mut cmd = ytdlp_command(&runtime.ytdlp_path);
            configure_process_group(&mut cmd);
            cmd.args(&current_args)
                .env("PYTHONUNBUFFERED", "1")
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::piped());

            let mut child = match cmd.spawn() {
                Ok(c) => c,
                Err(err) => {
                    drop(temp_dir_guard);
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
                        kill_process_tree(&mut child);
                        let _ = child.wait();
                        drop(temp_dir_guard);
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
                for saved_path in deferred_gif_files {
                    let _ = std::fs::remove_file(&saved_path);
                }
                drop(temp_dir_guard);
                let _ = tx.send(DownloadEvent::Finished {
                    success: false,
                    message: "Descarga cancelada.".to_string(),
                });
                return;
            }

            match exit_status {
                Some(status) if status.success() => {
                    for (idx, saved_path) in deferred_gif_files.iter().enumerate() {
                        if cancelled.load(Ordering::SeqCst) {
                            for leftover in &deferred_gif_files[idx..] {
                                let _ = std::fs::remove_file(leftover);
                            }
                            drop(temp_dir_guard);
                            let _ = tx.send(DownloadEvent::Finished {
                                success: false,
                                message: "Descarga cancelada.".to_string(),
                            });
                            return;
                        }
                        let already_gif = is_gif_path(saved_path);
                        let final_path = if already_gif {
                            saved_path.clone()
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
                            match convert_video_to_gif(
                                &runtime.ffmpeg_path,
                                saved_path,
                                &child_slot,
                                &cancelled,
                            ) {
                                Ok(Some(gif_path)) => gif_path,
                                Ok(None) => {
                                    for leftover in &deferred_gif_files[idx..] {
                                        let _ = std::fs::remove_file(leftover);
                                    }
                                    drop(temp_dir_guard);
                                    let _ = tx.send(DownloadEvent::Finished {
                                        success: false,
                                        message: "Descarga cancelada.".to_string(),
                                    });
                                    return;
                                }
                                Err(err) => {
                                    let _ = tx.send(DownloadEvent::Log(format!(
                                        "Aviso: no se pudo convertir a GIF ({err}), se conserva el archivo original."
                                    )));
                                    saved_path.clone()
                                }
                            }
                        };
                        let _ = tx.send(DownloadEvent::FileSaved(final_path));
                    }
                    drop(temp_dir_guard);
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
                                drop(temp_dir_guard);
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
                        current_args = build_ytdlp_args_inner(
                            &stripped_url,
                            &effective_config,
                            &runtime.ffmpeg_dir,
                            runtime.qjs_path.as_deref(),
                            temp_dir_path,
                            Some(media_index),
                        );
                        continue;
                    }
                    drop(temp_dir_guard);
                    let msg = if status.code().is_some() {
                        let attempt_preview = format!("yt-dlp {}", current_args.join(" "));
                        write_error_log(&target_dir, &url, &attempt_preview, &collected_logs);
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
                    drop(temp_dir_guard);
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
    ytdlp_command(&runtime.ytdlp_path)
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

    let mut cmd = ytdlp_command(&runtime.ytdlp_path);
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
            Ok(crate::updater::AppUpdateOutcome::ManualDownloadNeeded { url, reason }) => {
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
            Ok(crate::updater::AppUpdateOutcome::UpToDate) => match ytdlp_outcome {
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

        let cfg = DownloadConfig {
            video_container: VideoContainer::Mp4,
            ..Default::default()
        };
        let args = build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None);
        let sort_pos = args.iter().position(|a| a == "-S").expect("missing -S");
        assert_eq!(args.get(sort_pos + 1).map(String::as_str), Some(VIDEO_CODEC_SORT_ORDER));
        let sort_val = args[sort_pos + 1].as_str();
        assert!(
            sort_val.find("lang").unwrap() < sort_val.find("+size").unwrap(),
            "original audio language preference must precede +size so auto-dubbed tracks don't win"
        );
        let f_pos = args.iter().position(|a| a == "-f").expect("missing -f");
        assert!(
            !args[f_pos + 1].contains("[ext=mp4]"),
            "video stream should not lock out non-mp4 fallback codecs"
        );

        let video_only = DownloadConfig {
            mode: DownloadMode::VideoOnly,
            ..Default::default()
        };
        let vo_args = build_ytdlp_args("https://youtu.be/abc", &video_only, &ffmpeg_dir, None);
        assert!(vo_args.contains(&VIDEO_CODEC_SORT_ORDER.to_string()));

        let audio_only = DownloadConfig {
            mode: DownloadMode::AudioOnly,
            ..Default::default()
        };
        let ao_args = build_ytdlp_args("https://youtu.be/abc", &audio_only, &ffmpeg_dir, None);
        assert!(!ao_args.contains(&"-S".to_string()));

        let gif_cfg = DownloadConfig {
            video_container: VideoContainer::Gif,
            ..Default::default()
        };
        let gif_args = build_ytdlp_args("https://youtu.be/abc", &gif_cfg, &ffmpeg_dir, None);
        assert!(!gif_args.contains(&"-S".to_string()));

        let custom_sort = DownloadConfig {
            extra_args: "-S vcodec:h264".to_string(),
            ..Default::default()
        };
        let custom_args = build_ytdlp_args("https://youtu.be/abc", &custom_sort, &ffmpeg_dir, None);
        assert!(!custom_args.contains(&VIDEO_CODEC_SORT_ORDER.to_string()));
        assert!(custom_args.contains(&"vcodec:h264".to_string()));
    }

    #[test]
    fn skips_embed_thumbnail_for_webm_and_wav() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        let webm_cfg = DownloadConfig {
            embed_thumbnail: true,
            video_container: VideoContainer::Webm,
            ..Default::default()
        };
        let webm_args = build_ytdlp_args("https://youtu.be/abc", &webm_cfg, &ffmpeg_dir, None);
        assert!(!webm_args.contains(&"--embed-thumbnail".to_string()));

        let mkv_cfg = DownloadConfig {
            embed_thumbnail: true,
            video_container: VideoContainer::Mkv,
            ..Default::default()
        };
        let mkv_args = build_ytdlp_args("https://youtu.be/abc", &mkv_cfg, &ffmpeg_dir, None);
        assert!(mkv_args.contains(&"--embed-thumbnail".to_string()));

        let wav_cfg = DownloadConfig {
            embed_thumbnail: true,
            mode: DownloadMode::AudioOnly,
            audio_format: AudioFormat::Wav,
            ..Default::default()
        };
        let wav_args = build_ytdlp_args("https://youtu.be/abc", &wav_cfg, &ffmpeg_dir, None);
        assert!(!wav_args.contains(&"--embed-thumbnail".to_string()));
    }

    #[test]
    fn youtube_playlist_toggle_allows_playlist_only_for_youtube() {
        let cfg = DownloadConfig {
            no_playlist: false,
            ..Default::default()
        };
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

        let tw_retry_args = build_ytdlp_args_inner(
            "https://x.com/user/status/1234567890",
            &cfg,
            &ffmpeg_dir,
            None,
            Some(Path::new("/tmp/session-tmp")),
            Some(2),
        );
        assert!(tw_retry_args.contains(&"temp:/tmp/session-tmp".to_string()));
        assert!(!tw_retry_args.contains(&"--no-playlist".to_string()));
        assert_eq!(
            tw_retry_args.iter().filter(|a| a.as_str() == "--playlist-items").count(),
            1
        );
        let pos = tw_retry_args
            .iter()
            .position(|a| a == "--playlist-items")
            .unwrap();
        assert_eq!(tw_retry_args.get(pos + 1).map(String::as_str), Some("2"));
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

        let custom = DownloadConfig {
            extra_args: "--trim-filenames 80".to_string(),
            ..Default::default()
        };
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
        let cfg = DownloadConfig {
            cookies_browser: crate::config::CookiesBrowser::Firefox,
            cookies_file: "/tmp/my-cookies.txt".to_string(),
            ..Default::default()
        };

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

        let cfg = DownloadConfig {
            no_playlist: false,
            ..Default::default()
        };
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime");
        let yt_args = build_ytdlp_args(
            "https://www.youtube.com/playlist?list=PL123",
            &cfg,
            &ffmpeg_dir,
            None,
        );
        assert!(yt_args.contains(&"before_dl:ITEM_TITLE|%(title)s".to_string()));
    }

    #[cfg(target_os = "linux")]
    fn find_live_procs_matching(needle: &str) -> Vec<(u32, String)> {
        let mut found = Vec::new();
        let Ok(entries) = std::fs::read_dir("/proc") else {
            return found;
        };
        for entry in entries.flatten() {
            let Ok(pid) = entry.file_name().to_string_lossy().parse::<u32>() else {
                continue;
            };
            if pid == std::process::id() {
                continue;
            }
            if let Ok(stat) = std::fs::read_to_string(format!("/proc/{pid}/stat"))
                && let Some(after) = stat.rfind(')')
                && matches!(
                    stat[after + 1..].trim_start().chars().next(),
                    Some('Z' | 'X' | 'x')
                )
            {
                continue;
            }
            let Ok(cmdline) = std::fs::read(format!("/proc/{pid}/cmdline")) else {
                continue;
            };
            let text = String::from_utf8_lossy(&cmdline).replace('\0', " ");
            if text.contains(needle) {
                found.push((pid, text));
            }
        }
        found
    }

    #[test]
    #[ignore]
    fn e2e_offline_trimmer_gif_and_history() {
        let rt = BundledRuntime::prepare().expect("bundled runtime");
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis();
        let dir = std::env::temp_dir().join(format!("download-any-e2e-offline-{ts}"));
        std::fs::create_dir_all(&dir).unwrap();

        // 1. Generate a 5-second test MP4 with video + audio using bundled ffmpeg
        let mp4 = dir.join("sample_video.mp4");
        let gen_out = hidden_command(&rt.ffmpeg_path)
            .args([
                "-y",
                "-f",
                "lavfi",
                "-i",
                "testsrc=duration=5:size=320x240:rate=24",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:duration=5",
                "-c:v",
                "libx264",
                "-preset",
                "ultrafast",
                "-pix_fmt",
                "yuv420p",
                "-c:a",
                "aac",
                "-shortest",
            ])
            .arg(&mp4)
            .output()
            .expect("run ffmpeg testsrc");
        assert!(
            gen_out.status.success(),
            "ffmpeg generate failed: {}",
            String::from_utf8_lossy(&gen_out.stderr)
        );

        // 2. Probe duration via bundled ffprobe
        let dur = crate::trimmer::probe_duration_secs(&rt.ffprobe_path, &mp4)
            .expect("probe duration");
        assert!(
            (dur - 5.0).abs() < 0.5,
            "expected ~5.0s duration, got {dur}"
        );

        // 3. Extract PNG preview frame
        let png = crate::trimmer::extract_preview_frame_png(&rt.ffmpeg_path, &mp4, 1.5)
            .expect("extract preview PNG");
        assert!(png.starts_with(b"\x89PNG"), "preview frame must be valid PNG");

        // 4. Trim MP4 (1.0s..3.0s) and verify duration + collision numbering
        let trimmed1 =
            crate::trimmer::trim_video(&rt.ffmpeg_path, &mp4, 1.0, 2.0).expect("trim mp4 #1");
        assert!(trimmed1.is_file());
        let trimmed_dur = crate::trimmer::probe_duration_secs(&rt.ffprobe_path, &trimmed1)
            .expect("probe trimmed mp4");
        assert!(
            (trimmed_dur - 2.0).abs() < 0.6,
            "expected ~2.0s trimmed duration, got {trimmed_dur}"
        );
        let trimmed2 =
            crate::trimmer::trim_video(&rt.ffmpeg_path, &mp4, 0.5, 1.5).expect("trim mp4 #2");
        assert!(
            trimmed2
                .file_name()
                .unwrap()
                .to_string_lossy()
                .contains("(1)"),
            "second trim should be numbered: {}",
            trimmed2.display()
        );

        // 5. Convert trimmed2 to GIF and trim the resulting GIF
        let child_slot = Arc::new(Mutex::new(None));
        let cancelled = Arc::new(AtomicBool::new(false));
        let gif = convert_video_to_gif(&rt.ffmpeg_path, &trimmed2, &child_slot, &cancelled)
            .expect("convert to gif")
            .expect("not cancelled");
        assert!(gif.is_file());
        assert!(!trimmed2.exists(), "source mp4 should be removed after gif conversion");
        let gif_bytes = std::fs::read(&gif).unwrap();
        assert!(gif_bytes.starts_with(b"GIF8"), "output must be a real GIF");

        let trimmed_gif =
            crate::trimmer::trim_video(&rt.ffmpeg_path, &gif, 0.0, 0.8).expect("trim gif");
        assert!(trimmed_gif.is_file());
        assert!(std::fs::read(&trimmed_gif).unwrap().starts_with(b"GIF8"));

        // 6. History scan, real ffmpeg thumbnail generation, rename, delete
        let items = crate::history::list_downloads_in_dir(&dir);
        assert_eq!(items.len(), 4, "expected mp4, trimmed1, gif, trimmed_gif");

        let thumb = crate::history::ensure_thumbnail(&mp4, &rt.ffmpeg_path)
            .expect("generate real ffmpeg thumbnail");
        assert!(std::fs::read(&thumb).unwrap().starts_with(b"\x89PNG"));

        let renamed = crate::history::rename_download(&trimmed1, "clip_renombrado")
            .expect("rename download");
        assert_eq!(
            renamed.file_name().unwrap().to_string_lossy(),
            "clip_renombrado.mp4"
        );
        crate::history::delete_download(&renamed).expect("delete download");
        assert!(!renamed.exists());

        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_file(&thumb);
    }

    #[test]
    #[ignore]
    #[cfg(target_os = "linux")]
    fn e2e_offline_cancel_real_ytdlp_process_tree() {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        use std::sync::mpsc;
        use std::time::{Duration, Instant};

        let rt = BundledRuntime::prepare().expect("bundled runtime");
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis();
        let dir = std::env::temp_dir().join(format!("download-any-e2e-cancel-{ts}"));
        std::fs::create_dir_all(&dir).unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").expect("bind local server");
        let port = listener.local_addr().unwrap().port();
        let connected = Arc::new(AtomicBool::new(false));
        let stop_server = Arc::new(AtomicBool::new(false));
        let connected_srv = connected.clone();
        let stop_srv = stop_server.clone();

        let server_thread = std::thread::spawn(move || {
            let _ = listener.set_nonblocking(true);
            let deadline = Instant::now() + Duration::from_secs(15);
            while !stop_srv.load(Ordering::SeqCst) && Instant::now() < deadline {
                if let Ok((mut stream, _)) = listener.accept() {
                    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
                    let mut req = [0u8; 1024];
                    let _ = stream.read(&mut req);
                    connected_srv.store(true, Ordering::SeqCst);
                    let header = "HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nContent-Length: 50000000\r\nConnection: close\r\n\r\n";
                    if stream.write_all(header.as_bytes()).is_err() {
                        continue;
                    }
                    let chunk = vec![0u8; 1024];
                    while !stop_srv.load(Ordering::SeqCst) {
                        if stream.write_all(&chunk).is_err() {
                            break;
                        }
                        std::thread::sleep(Duration::from_millis(80));
                    }
                } else {
                    std::thread::sleep(Duration::from_millis(20));
                }
            }
        });

        let marker = format!("cancel_test_{ts}.mp4");
        let url = format!("http://127.0.0.1:{port}/{marker}");
        let cfg = DownloadConfig {
            output_dir: dir.to_string_lossy().to_string(),
            ..Default::default()
        };
        let (tx, rx) = mpsc::channel();
        let handle = start_download(rt, url, cfg, tx);

        // Wait until PyInstaller yt-dlp has forked Python and started downloading
        let wait_conn = Instant::now() + Duration::from_secs(15);
        while !connected.load(Ordering::SeqCst) && Instant::now() < wait_conn {
            std::thread::sleep(Duration::from_millis(30));
        }
        assert!(
            connected.load(Ordering::SeqCst),
            "yt-dlp never connected to local test server"
        );
        // Let it dribble a few chunks so yt-dlp writes a `.part` file inside its temp dir
        std::thread::sleep(Duration::from_millis(500));
        let pre_cancel_entries: Vec<String> = std::fs::read_dir(&dir)
            .unwrap()
            .filter_map(|e| e.ok())
            .map(|e| e.file_name().to_string_lossy().to_string())
            .collect();
        assert!(
            pre_cancel_entries.iter().all(|name| name.starts_with(".download-any-tmp-")),
            "no partial files should be written directly to target_dir while downloading: {pre_cancel_entries:?}"
        );

        let cancel_started = Instant::now();
        handle.cancel();

        let mut finished_msg = None;
        let finish_deadline = Instant::now() + Duration::from_secs(5);
        while Instant::now() < finish_deadline {
            match rx.recv_timeout(Duration::from_millis(100)) {
                Ok(DownloadEvent::Finished { success, message }) => {
                    assert!(!success, "cancelled download must report success=false");
                    finished_msg = Some(message);
                    break;
                }
                Ok(_) => {}
                Err(mpsc::RecvTimeoutError::Timeout) => {}
                Err(mpsc::RecvTimeoutError::Disconnected) => break,
            }
        }
        let elapsed = cancel_started.elapsed();
        assert_eq!(
            finished_msg.as_deref(),
            Some("Descarga cancelada."),
            "expected cancellation finished event"
        );
        assert!(
            elapsed < Duration::from_secs(2),
            "cancellation took too long: {elapsed:?}"
        );

        // Give OS a brief moment to clean up process entries and check /proc
        std::thread::sleep(Duration::from_millis(200));
        let survivors = find_live_procs_matching(&marker);
        let remaining_entries: Vec<String> = std::fs::read_dir(&dir)
            .unwrap()
            .filter_map(|e| e.ok())
            .map(|e| e.file_name().to_string_lossy().to_string())
            .collect();
        stop_server.store(true, Ordering::SeqCst);
        let _ = server_thread.join();
        let _ = std::fs::remove_dir_all(&dir);

        assert!(
            survivors.is_empty(),
            "yt-dlp child processes survived cancellation: {survivors:?}"
        );
        assert!(
            remaining_entries.is_empty(),
            "partial/garbage files remained in output dir after cancellation: {remaining_entries:?}"
        );
        eprintln!(
            "PASS: real PyInstaller yt-dlp cancelled in {elapsed:?} with 0 surviving processes and 0 leftover files"
        );
    }

    #[test]
    fn builds_args_for_audio_only_video_only_gif_subtitles_and_rate_limit() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        let audio_cfg = DownloadConfig {
            mode: DownloadMode::AudioOnly,
            audio_format: AudioFormat::Opus,
            embed_metadata: true,
            embed_thumbnail: true,
            rate_limit: "2M".to_string(),
            sponsorblock_remove: true,
            ..Default::default()
        };
        let audio_args = build_ytdlp_args("https://youtu.be/abc", &audio_cfg, &ffmpeg_dir, None);
        assert!(audio_args.contains(&"-x".to_string()));
        assert!(audio_args.contains(&"--audio-format".to_string()));
        assert!(audio_args.contains(&"opus".to_string()));
        assert!(audio_args.contains(&"--embed-metadata".to_string()));
        assert!(audio_args.contains(&"--embed-thumbnail".to_string()));
        assert!(audio_args.contains(&"--limit-rate".to_string()));
        assert!(audio_args.contains(&"2M".to_string()));
        assert!(audio_args.contains(&"--sponsorblock-remove".to_string()));

        let subs_cfg = DownloadConfig {
            mode: DownloadMode::VideoAndAudio,
            video_container: VideoContainer::Mkv,
            download_subtitles: true,
            embed_subtitles: true,
            subtitle_langs: "es,en".to_string(),
            ..Default::default()
        };
        let subs_args = build_ytdlp_args("https://youtu.be/abc", &subs_cfg, &ffmpeg_dir, None);
        assert!(subs_args.contains(&"--write-subs".to_string()));
        assert!(subs_args.contains(&"--write-auto-subs".to_string()));
        assert!(subs_args.contains(&"--embed-subs".to_string()));
        assert!(subs_args.contains(&"--sub-langs".to_string()));
        assert!(subs_args.contains(&"es,en".to_string()));

        let gif_cfg = DownloadConfig {
            mode: DownloadMode::VideoAndAudio,
            video_container: VideoContainer::Gif,
            ..Default::default()
        };
        let gif_args = build_ytdlp_args("https://youtu.be/abc", &gif_cfg, &ffmpeg_dir, None);
        assert!(gif_args.contains(&"--recode-video".to_string()));
        assert!(gif_args.contains(&"gif".to_string()));
        assert!(!gif_args.contains(&"--embed-thumbnail".to_string()));
    }

    #[test]
    fn normalizes_urls_and_rewrites_twitter_proxy_domains() {
        assert_eq!(
            normalize_url("  youtu.be/dQw4w9WgXcQ  ").unwrap(),
            "https://youtu.be/dQw4w9WgXcQ"
        );
        assert_eq!(
            normalize_url("https://fxtwitter.com/user/status/12345?s=20").unwrap(),
            "https://x.com/user/status/12345?s=20"
        );
        assert_eq!(
            normalize_url("vxtwitter.com/user/status/12345").unwrap(),
            "https://x.com/user/status/12345"
        );
        assert!(normalize_url("   ").is_err());
    }

    #[test]
    fn builds_unique_gif_paths_avoiding_collisions() {
        let dir = std::env::temp_dir().join(format!(
            "download-any-gif-path-test-{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let p1 = build_unique_gif_path(&dir, "https://media.giphy.com/media/abc/funny_cat.gif");
        assert_eq!(p1, dir.join("funny_cat.gif"));

        std::fs::write(&p1, b"GIF89a").unwrap();
        let p2 = build_unique_gif_path(&dir, "https://media.giphy.com/media/abc/funny_cat.gif");
        assert_eq!(p2, dir.join("funny_cat (1).gif"));

        let fallback = build_unique_gif_path(&dir, "https://tenor.com/");
        assert!(fallback.file_name().unwrap().to_str().unwrap().ends_with(".gif"));

        let _ = std::fs::remove_dir_all(&dir);
    }
}
