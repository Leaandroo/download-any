use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum DownloadMode {
    VideoAndAudio,
    AudioOnly,
    VideoOnly,
}

impl DownloadMode {
    pub const ALL: &'static [Self] = &[Self::VideoAndAudio, Self::AudioOnly, Self::VideoOnly];

    pub fn label(self) -> &'static str {
        match self {
            Self::VideoAndAudio => "Video + Audio",
            Self::AudioOnly => "Solo Audio",
            Self::VideoOnly => "Solo Video",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum VideoQuality {
    Best,
    P2160,
    P1440,
    P1080,
    P720,
    P480,
}

impl VideoQuality {
    pub const ALL: &'static [Self] = &[
        Self::Best,
        Self::P2160,
        Self::P1440,
        Self::P1080,
        Self::P720,
        Self::P480,
    ];

    pub fn label(self) -> &'static str {
        match self {
            Self::Best => "Máxima",
            Self::P2160 => "4K (2160p)",
            Self::P1440 => "2K (1440p)",
            Self::P1080 => "1080p",
            Self::P720 => "720p",
            Self::P480 => "480p",
        }
    }

    pub fn max_height(self) -> Option<u32> {
        match self {
            Self::Best => None,
            Self::P2160 => Some(2160),
            Self::P1440 => Some(1440),
            Self::P1080 => Some(1080),
            Self::P720 => Some(720),
            Self::P480 => Some(480),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum VideoContainer {
    Auto,
    Mp4,
    Mkv,
    Webm,
}

impl VideoContainer {
    pub const ALL: &'static [Self] = &[Self::Auto, Self::Mp4, Self::Mkv, Self::Webm];

    pub fn label(self) -> &'static str {
        match self {
            Self::Auto => "Auto",
            Self::Mp4 => "MP4",
            Self::Mkv => "MKV",
            Self::Webm => "WebM",
        }
    }

    pub fn ext(self) -> Option<&'static str> {
        match self {
            Self::Auto => None,
            Self::Mp4 => Some("mp4"),
            Self::Mkv => Some("mkv"),
            Self::Webm => Some("webm"),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum AudioFormat {
    Mp3,
    M4a,
    Opus,
    Flac,
    Wav,
}

impl AudioFormat {
    pub const ALL: &'static [Self] = &[
        Self::Mp3,
        Self::M4a,
        Self::Opus,
        Self::Flac,
        Self::Wav,
    ];

    pub fn label(self) -> &'static str {
        match self {
            Self::Mp3 => "MP3",
            Self::M4a => "M4A",
            Self::Opus => "Opus",
            Self::Flac => "FLAC",
            Self::Wav => "WAV",
        }
    }

    pub fn ytdlp_value(self) -> &'static str {
        match self {
            Self::Mp3 => "mp3",
            Self::M4a => "m4a",
            Self::Opus => "opus",
            Self::Flac => "flac",
            Self::Wav => "wav",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum CookiesBrowser {
    None,
    Firefox,
    Chrome,
    Chromium,
    Brave,
    Edge,
}

impl CookiesBrowser {
    pub const ALL: &'static [Self] = &[
        Self::None,
        Self::Firefox,
        Self::Chrome,
        Self::Chromium,
        Self::Brave,
        Self::Edge,
    ];

    pub fn label(self) -> &'static str {
        match self {
            Self::None => "Ninguno",
            Self::Firefox => "Firefox",
            Self::Chrome => "Chrome",
            Self::Chromium => "Chromium",
            Self::Brave => "Brave",
            Self::Edge => "Edge",
        }
    }

    pub fn ytdlp_value(self) -> Option<&'static str> {
        match self {
            Self::None => None,
            Self::Firefox => Some("firefox"),
            Self::Chrome => Some("chrome"),
            Self::Chromium => Some("chromium"),
            Self::Brave => Some("brave"),
            Self::Edge => Some("edge"),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DownloadConfig {
    pub mode: DownloadMode,
    pub quality: VideoQuality,
    pub video_container: VideoContainer,
    pub audio_format: AudioFormat,
    pub output_dir: String,
    pub output_template: String,
    pub download_subtitles: bool,
    pub embed_subtitles: bool,
    pub subtitle_langs: String,
    pub embed_thumbnail: bool,
    pub embed_metadata: bool,
    pub no_playlist: bool,
    pub sponsorblock_remove: bool,
    pub cookies_browser: CookiesBrowser,
    pub rate_limit: String,
    pub extra_args: String,
}

impl Default for DownloadConfig {
    fn default() -> Self {
        let default_dir = Self::default_download_dir()
            .to_string_lossy()
            .to_string();

        Self {
            mode: DownloadMode::VideoAndAudio,
            quality: VideoQuality::P1080,
            video_container: VideoContainer::Mp4,
            audio_format: AudioFormat::Mp3,
            output_dir: default_dir,
            output_template: "%(title)s [%(id)s].%(ext)s".to_string(),
            download_subtitles: false,
            embed_subtitles: false,
            subtitle_langs: "es,en".to_string(),
            embed_thumbnail: true,
            embed_metadata: true,
            no_playlist: true,
            sponsorblock_remove: false,
            cookies_browser: CookiesBrowser::None,
            rate_limit: String::new(),
            extra_args: String::new(),
        }
    }
}

impl DownloadConfig {
    /// Resolves the user's Downloads directory reliably across locales (e.g. Descargas / Downloads).
    pub fn default_download_dir() -> PathBuf {
        let home = dirs::home_dir();

        if let Some(dir) = dirs::download_dir()
            && home.as_ref() != Some(&dir)
        {
            return dir;
        }

        if let Some(home_dir) = home {
            let descargas = home_dir.join("Descargas");
            if descargas.is_dir() {
                return descargas;
            }
            return home_dir.join("Downloads");
        }

        PathBuf::from("Downloads")
    }

    pub fn config_file_path() -> Option<PathBuf> {
        dirs::config_dir().map(|d| d.join("download-any").join("config.json"))
    }

    pub fn load() -> Self {
        let Some(path) = Self::config_file_path() else {
            return Self::default();
        };
        let mut cfg: Self = match fs::read_to_string(&path) {
            Ok(content) => serde_json::from_str(&content).unwrap_or_default(),
            Err(_) => Self::default(),
        };
        if cfg.output_dir.trim().is_empty() {
            cfg.output_dir = Self::default_download_dir().to_string_lossy().to_string();
        }
        cfg
    }

    pub fn save(&self) {
        let Some(path) = Self::config_file_path() else {
            return;
        };
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        if let Ok(json) = serde_json::to_string_pretty(self) {
            let _ = fs::write(path, json);
        }
    }
}
