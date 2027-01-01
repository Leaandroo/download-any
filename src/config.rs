use serde::{Deserialize, Serialize};
use std::fs::{self, OpenOptions};
use std::io::{self, Write as _};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

static CONFIG_TMP_COUNTER: AtomicU64 = AtomicU64::new(0);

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
            Self::VideoAndAudio => "Auto",
            Self::AudioOnly => "Audio",
            Self::VideoOnly => "Sin audio",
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
    Gif,
}

impl VideoContainer {
    pub const ALL: &'static [Self] = &[Self::Auto, Self::Mp4, Self::Mkv, Self::Webm, Self::Gif];

    pub fn label(self) -> &'static str {
        match self {
            Self::Auto => "Auto",
            Self::Mp4 => "MP4",
            Self::Mkv => "MKV",
            Self::Webm => "WebM",
            Self::Gif => "GIF",
        }
    }

    pub fn ext(self) -> Option<&'static str> {
        match self {
            Self::Auto => None,
            Self::Mp4 => Some("mp4"),
            Self::Mkv => Some("mkv"),
            Self::Webm => Some("webm"),
            Self::Gif => Some("gif"),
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
    Auto,
    Helium,
    Firefox,
    Chrome,
    Chromium,
    Brave,
    Edge,
}

impl CookiesBrowser {
    pub const ALL: &'static [Self] = &[
        Self::None,
        Self::Auto,
        Self::Helium,
        Self::Firefox,
        Self::Chrome,
        Self::Chromium,
        Self::Brave,
        Self::Edge,
    ];

    pub fn label(self) -> &'static str {
        match self {
            Self::None => "Ninguno",
            Self::Auto => "Automático",
            Self::Helium => "Helium",
            Self::Firefox => "Firefox",
            Self::Chrome => "Chrome",
            Self::Chromium => "Chromium",
            Self::Brave => "Brave",
            Self::Edge => "Edge",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
pub enum AutoDeleteAfter {
    #[default]
    Never,
    OneDay,
    OneWeek,
    OneMonth,
}

impl AutoDeleteAfter {
    pub const ALL: &'static [Self] = &[Self::Never, Self::OneDay, Self::OneWeek, Self::OneMonth];

    pub fn label(self) -> &'static str {
        match self {
            Self::Never => "Nunca",
            Self::OneDay => "1 día",
            Self::OneWeek => "1 semana",
            Self::OneMonth => "1 mes",
        }
    }

    pub fn max_age_secs(self) -> Option<u64> {
        match self {
            Self::Never => None,
            Self::OneDay => Some(86_400),
            Self::OneWeek => Some(7 * 86_400),
            Self::OneMonth => Some(30 * 86_400),
        }
    }
}

fn default_true() -> bool {
    true
}

pub const MIN_CONCURRENT_DOWNLOADS: u8 = 1;
pub const DEFAULT_MAX_CONCURRENT_DOWNLOADS: u8 = 2;
pub const MAX_CONCURRENT_DOWNLOADS: u8 = 4;

fn default_max_concurrent_downloads() -> u8 {
    DEFAULT_MAX_CONCURRENT_DOWNLOADS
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
    #[serde(skip, default = "default_true")]
    pub no_playlist: bool,
    pub sponsorblock_remove: bool,
    pub cookies_browser: CookiesBrowser,
    #[serde(default)]
    pub cookies_file: String,
    pub rate_limit: String,
    pub extra_args: String,
    #[serde(default)]
    pub auto_delete_after: AutoDeleteAfter,
    #[serde(default)]
    pub auto_detect_clipboard: bool,
    #[serde(default = "default_max_concurrent_downloads")]
    pub max_concurrent_downloads: u8,
    #[serde(default)]
    pub last_seen_changelog_version: String,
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
            cookies_file: String::new(),
            rate_limit: String::new(),
            extra_args: String::new(),
            auto_delete_after: AutoDeleteAfter::Never,
            auto_detect_clipboard: false,
            max_concurrent_downloads: DEFAULT_MAX_CONCURRENT_DOWNLOADS,
            last_seen_changelog_version: String::new(),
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

    pub fn effective_output_dir(&self) -> PathBuf {
        let trimmed = self.output_dir.trim();
        if trimmed.is_empty() {
            Self::default_download_dir()
        } else {
            PathBuf::from(trimmed)
        }
    }

    pub fn effective_max_concurrent_downloads(&self) -> usize {
        self.max_concurrent_downloads
            .clamp(MIN_CONCURRENT_DOWNLOADS, MAX_CONCURRENT_DOWNLOADS) as usize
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
        cfg.max_concurrent_downloads = cfg
            .max_concurrent_downloads
            .clamp(MIN_CONCURRENT_DOWNLOADS, MAX_CONCURRENT_DOWNLOADS);
        cfg
    }

    pub fn save(&self) {
        let Some(path) = Self::config_file_path() else {
            return;
        };
        let _ = self.save_to_path(&path);
    }

    pub fn save_to_path(&self, path: &Path) -> io::Result<()> {
        let payload = serde_json::to_vec_pretty(self)
            .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err))?;

        let parent = match path.parent() {
            Some(p) if !p.as_os_str().is_empty() => p,
            _ => Path::new("."),
        };
        fs::create_dir_all(parent)?;

        let base_name = path
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("config.json");
        let pid = std::process::id();
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);

        let (tmp_path, mut file) = {
            let mut attempt = 0usize;
            loop {
                let seq = CONFIG_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
                let candidate = parent.join(format!(".{base_name}.tmp.{pid}.{nanos}.{seq}"));
                match OpenOptions::new()
                    .write(true)
                    .create_new(true)
                    .open(&candidate)
                {
                    Ok(file) => break (candidate, file),
                    Err(err) if err.kind() == io::ErrorKind::AlreadyExists && attempt < 32 => {
                        attempt += 1;
                    }
                    Err(err) => return Err(err),
                }
            }
        };

        let write_res = (|| -> io::Result<()> {
            file.write_all(&payload)?;
            file.sync_all()?;
            Ok(())
        })();
        drop(file);

        if let Err(err) = write_res {
            let _ = fs::remove_file(&tmp_path);
            return Err(err);
        }

        crate::bundled::replace_file_atomically(&tmp_path, path)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn default_config_uses_expected_safe_defaults() {
        let cfg = DownloadConfig::default();
        assert_eq!(cfg.mode, DownloadMode::VideoAndAudio);
        assert_eq!(cfg.quality, VideoQuality::P1080);
        assert_eq!(cfg.video_container, VideoContainer::Mp4);
        assert_eq!(cfg.audio_format, AudioFormat::Mp3);
        assert_eq!(cfg.output_template, "%(title)s [%(id)s].%(ext)s");
        assert!(cfg.embed_thumbnail);
        assert!(cfg.embed_metadata);
        assert!(cfg.no_playlist);
        assert!(!cfg.download_subtitles);
        assert!(!cfg.embed_subtitles);
        assert!(!cfg.sponsorblock_remove);
        assert_eq!(cfg.cookies_browser, CookiesBrowser::None);
        assert!(cfg.cookies_file.is_empty());
        assert_eq!(cfg.auto_delete_after, AutoDeleteAfter::Never);
        assert!(!cfg.output_dir.trim().is_empty());
        assert_eq!(
            cfg.max_concurrent_downloads,
            DEFAULT_MAX_CONCURRENT_DOWNLOADS
        );
        assert_eq!(cfg.effective_max_concurrent_downloads(), 2);
    }

    #[test]
    fn enum_metadata_and_mappings_are_consistent() {
        assert_eq!(DownloadMode::ALL.len(), 3);
        assert_eq!(DownloadMode::VideoAndAudio.label(), "Auto");
        assert_eq!(DownloadMode::AudioOnly.label(), "Audio");
        assert_eq!(DownloadMode::VideoOnly.label(), "Sin audio");

        assert_eq!(VideoQuality::Best.max_height(), None);
        assert_eq!(VideoQuality::P2160.max_height(), Some(2160));
        assert_eq!(VideoQuality::P1440.max_height(), Some(1440));
        assert_eq!(VideoQuality::P1080.max_height(), Some(1080));
        assert_eq!(VideoQuality::P720.max_height(), Some(720));
        assert_eq!(VideoQuality::P480.max_height(), Some(480));

        assert_eq!(VideoContainer::Auto.ext(), None);
        assert_eq!(VideoContainer::Mp4.ext(), Some("mp4"));
        assert_eq!(VideoContainer::Mkv.ext(), Some("mkv"));
        assert_eq!(VideoContainer::Webm.ext(), Some("webm"));
        assert_eq!(VideoContainer::Gif.ext(), Some("gif"));

        assert_eq!(AudioFormat::Mp3.ytdlp_value(), "mp3");
        assert_eq!(AudioFormat::M4a.ytdlp_value(), "m4a");
        assert_eq!(AudioFormat::Opus.ytdlp_value(), "opus");
        assert_eq!(AudioFormat::Flac.ytdlp_value(), "flac");
        assert_eq!(AudioFormat::Wav.ytdlp_value(), "wav");

        assert_eq!(AutoDeleteAfter::Never.max_age_secs(), None);
        assert_eq!(AutoDeleteAfter::OneDay.max_age_secs(), Some(86_400));
        assert_eq!(AutoDeleteAfter::OneWeek.max_age_secs(), Some(7 * 86_400));
        assert_eq!(AutoDeleteAfter::OneMonth.max_age_secs(), Some(30 * 86_400));

        assert_eq!(CookiesBrowser::ALL.len(), 8);
        assert!(CookiesBrowser::ALL.iter().all(|b| !b.label().is_empty()));
    }

    #[test]
    fn config_json_roundtrip_skips_no_playlist_and_accepts_legacy_json() {
        let cfg = DownloadConfig {
            mode: DownloadMode::AudioOnly,
            quality: VideoQuality::P720,
            video_container: VideoContainer::Mkv,
            audio_format: AudioFormat::Flac,
            output_dir: "/tmp/custom-downloads".to_string(),
            no_playlist: false,
            sponsorblock_remove: true,
            auto_delete_after: AutoDeleteAfter::OneWeek,
            last_seen_changelog_version: "0.5.3".to_string(),
            ..Default::default()
        };

        let json = serde_json::to_string(&cfg).expect("serialize config");
        assert!(
            !json.contains("no_playlist"),
            "no_playlist must be skipped on serialization so playlist mode resets per session"
        );

        let restored: DownloadConfig = serde_json::from_str(&json).expect("deserialize config");
        assert_eq!(restored.mode, DownloadMode::AudioOnly);
        assert_eq!(restored.audio_format, AudioFormat::Flac);
        assert_eq!(restored.output_dir, "/tmp/custom-downloads");
        assert!(restored.no_playlist, "no_playlist must default to true");
        assert_eq!(restored.auto_delete_after, AutoDeleteAfter::OneWeek);
        assert_eq!(restored.last_seen_changelog_version, "0.5.3");

        // Legacy config JSON missing newer fields (`cookies_file`, `auto_delete_after`, `last_seen_changelog_version`)
        let legacy_json = r#"{
            "mode": "VideoAndAudio",
            "quality": "P1080",
            "video_container": "Mp4",
            "audio_format": "Mp3",
            "output_dir": "/tmp/legacy",
            "output_template": "%(title)s.%(ext)s",
            "download_subtitles": false,
            "embed_subtitles": false,
            "subtitle_langs": "es",
            "embed_thumbnail": true,
            "embed_metadata": true,
            "sponsorblock_remove": false,
            "cookies_browser": "None",
            "rate_limit": "",
            "extra_args": ""
        }"#;
        let legacy: DownloadConfig =
            serde_json::from_str(legacy_json).expect("deserialize legacy config");
        assert_eq!(legacy.output_dir, "/tmp/legacy");
        assert!(legacy.cookies_file.is_empty());
        assert_eq!(legacy.auto_delete_after, AutoDeleteAfter::Never);
        assert!(legacy.last_seen_changelog_version.is_empty());
        assert!(legacy.no_playlist);
    }

    #[test]
    fn effective_output_dir_falls_back_when_blank() {
        let mut cfg = DownloadConfig {
            output_dir: "   ".to_string(),
            ..Default::default()
        };
        assert_eq!(cfg.effective_output_dir(), DownloadConfig::default_download_dir());

        cfg.output_dir = "  /tmp/my-folder  ".to_string();
        assert_eq!(cfg.effective_output_dir(), PathBuf::from("/tmp/my-folder"));
    }

    fn make_temp_config_dir(prefix: &str) -> PathBuf {
        let id = CONFIG_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "download-any-config-test-{prefix}-{}-{id}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn list_entries(dir: &Path) -> Vec<String> {
        let mut names: Vec<String> = fs::read_dir(dir)
            .unwrap()
            .flatten()
            .map(|e| e.file_name().to_string_lossy().to_string())
            .collect();
        names.sort();
        names
    }

    #[test]
    fn save_to_path_creates_and_overwrites_atomically_without_residual_temps() {
        let root = make_temp_config_dir("atomic-save");
        let nested_dir = root.join("nested").join("download-any");
        let config_path = nested_dir.join("config.json");

        let first = DownloadConfig {
            mode: DownloadMode::VideoAndAudio,
            quality: VideoQuality::P1080,
            output_dir: "/tmp/first-downloads".to_string(),
            last_seen_changelog_version: "0.5.2".to_string(),
            ..Default::default()
        };
        first.save_to_path(&config_path).expect("initial atomic save");
        assert!(config_path.is_file());
        let parsed_first: DownloadConfig =
            serde_json::from_str(&fs::read_to_string(&config_path).unwrap()).unwrap();
        assert_eq!(parsed_first.output_dir, "/tmp/first-downloads");
        assert_eq!(parsed_first.last_seen_changelog_version, "0.5.2");
        assert_eq!(list_entries(&nested_dir), vec!["config.json"]);

        let second = DownloadConfig {
            mode: DownloadMode::AudioOnly,
            quality: VideoQuality::P2160,
            audio_format: AudioFormat::Flac,
            output_dir: "/tmp/second-downloads".to_string(),
            auto_delete_after: AutoDeleteAfter::OneWeek,
            last_seen_changelog_version: "0.5.3".to_string(),
            ..Default::default()
        };
        second
            .save_to_path(&config_path)
            .expect("overwrite atomic save");
        let parsed_second: DownloadConfig =
            serde_json::from_str(&fs::read_to_string(&config_path).unwrap()).unwrap();
        assert_eq!(parsed_second.mode, DownloadMode::AudioOnly);
        assert_eq!(parsed_second.quality, VideoQuality::P2160);
        assert_eq!(parsed_second.audio_format, AudioFormat::Flac);
        assert_eq!(parsed_second.output_dir, "/tmp/second-downloads");
        assert_eq!(parsed_second.auto_delete_after, AutoDeleteAfter::OneWeek);
        assert_eq!(parsed_second.last_seen_changelog_version, "0.5.3");
        assert_eq!(list_entries(&nested_dir), vec!["config.json"]);

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn save_to_path_preserves_existing_config_and_cleans_temp_on_failure() {
        let root = make_temp_config_dir("atomic-fail");

        // Attempting to overwrite a directory must fail cleanly without leaving temp files.
        let dir_target = root.join("config.json");
        fs::create_dir_all(&dir_target).unwrap();
        let cfg = DownloadConfig::default();
        assert!(cfg.save_to_path(&dir_target).is_err());
        assert!(dir_target.is_dir());
        assert_eq!(list_entries(&root), vec!["config.json"]);

        #[cfg(windows)]
        {
            use std::os::windows::fs::OpenOptionsExt;

            let file_dir = root.join("locked-case");
            let file_target = file_dir.join("config.json");
            let original = DownloadConfig {
                output_dir: "/tmp/original-safe".to_string(),
                ..Default::default()
            };
            original.save_to_path(&file_target).unwrap();
            let original_raw = fs::read_to_string(&file_target).unwrap();

            let lock_handle = OpenOptions::new()
                .read(true)
                .share_mode(0)
                .open(&file_target)
                .unwrap();

            let replacement = DownloadConfig {
                output_dir: "/tmp/should-not-overwrite".to_string(),
                ..Default::default()
            };
            assert!(replacement.save_to_path(&file_target).is_err());
            drop(lock_handle);

            assert_eq!(fs::read_to_string(&file_target).unwrap(), original_raw);
            assert_eq!(list_entries(&file_dir), vec!["config.json"]);
        }

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn auto_detect_clipboard_is_opt_in_by_default_and_roundtrips() {
        let cfg = DownloadConfig::default();
        assert!(!cfg.auto_detect_clipboard);

        // Missing `auto_detect_clipboard` in legacy JSON defaults to false
        let mut legacy_val = serde_json::to_value(&cfg).unwrap();
        legacy_val
            .as_object_mut()
            .unwrap()
            .remove("auto_detect_clipboard");
        let legacy: DownloadConfig = serde_json::from_value(legacy_val).unwrap();
        assert!(!legacy.auto_detect_clipboard);

        // Enabled value roundtrips cleanly
        let enabled = DownloadConfig {
            auto_detect_clipboard: true,
            ..Default::default()
        };
        let json = serde_json::to_string(&enabled).unwrap();
        let parsed: DownloadConfig = serde_json::from_str(&json).unwrap();
        assert!(parsed.auto_detect_clipboard);
    }

    #[test]
    fn max_concurrent_downloads_defaults_clamps_and_roundtrips() {
        let cfg = DownloadConfig::default();
        assert_eq!(cfg.max_concurrent_downloads, 2);
        assert_eq!(cfg.effective_max_concurrent_downloads(), 2);

        // Missing field in legacy JSON defaults to DEFAULT_MAX_CONCURRENT_DOWNLOADS (2)
        let mut legacy_val = serde_json::to_value(&cfg).unwrap();
        legacy_val
            .as_object_mut()
            .unwrap()
            .remove("max_concurrent_downloads");
        let legacy: DownloadConfig = serde_json::from_value(legacy_val).unwrap();
        assert_eq!(
            legacy.max_concurrent_downloads,
            DEFAULT_MAX_CONCURRENT_DOWNLOADS
        );

        // Out-of-bounds values clamp safely to 1..=4
        let zero = DownloadConfig {
            max_concurrent_downloads: 0,
            ..Default::default()
        };
        assert_eq!(zero.effective_max_concurrent_downloads(), 1);

        let huge = DownloadConfig {
            max_concurrent_downloads: 99,
            ..Default::default()
        };
        assert_eq!(huge.effective_max_concurrent_downloads(), 4);

        let custom = DownloadConfig {
            max_concurrent_downloads: 3,
            ..Default::default()
        };
        let json = serde_json::to_string(&custom).unwrap();
        let parsed: DownloadConfig = serde_json::from_str(&json).unwrap();
        assert_eq!(parsed.max_concurrent_downloads, 3);
    }
}
