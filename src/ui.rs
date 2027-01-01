use crate::bundled::BundledRuntime;
use crate::changelog::{ChangelogRelease, latest_embedded_release};
use crate::config::{
    AudioFormat, AutoDeleteAfter, CookiesBrowser, DownloadConfig, DownloadMode,
    MAX_CONCURRENT_DOWNLOADS, MIN_CONCURRENT_DOWNLOADS, VideoContainer, VideoQuality,
};
use crate::history::{
    DownloadItem, cleanup_expired_downloads_in_dir, count_expired_managed_downloads_in_dir,
    delete_download, format_file_size, list_downloads_in_dir, open_downloaded_file,
    register_managed_download, rename_download,
};
use crate::queue::{DownloadQueue, DownloadQueueItem, QueueItemStatus};
use crate::utils::{is_gif_path, open_path_in_os};
use crate::ytdlp::{
    CancelHandle, DetectedPlatform, DownloadEvent, PlaylistExpansionEvent, UpdateEvent,
    is_dedicated_youtube_playlist_url, should_expand_playlist_url, start_download,
    start_playlist_expansion, start_update, supports_thumbnail_embedding,
};
use gpui::prelude::*;
use gpui::*;
use gpui_component::Icon;
use gpui_component::input::{Input, InputEvent, InputState};
use gpui_component::progress::Progress;
use std::path::{Path, PathBuf};
use std::sync::{Arc, mpsc};
use std::time::Duration;

const MONO_FONT: &str = if cfg!(windows) {
    "Consolas"
} else if cfg!(target_os = "macos") {
    "Menlo"
} else {
    "monospace"
};

// Crisp inline SVG icons (Lucide-compatible strokes) so zero external asset setup is required.
const ICON_CHEVRONS_RIGHT: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="m6 17 5-5-5-5"/><path d="m13 17 5-5-5-5"/></svg>"#;
const ICON_DOWNLOAD_TRAY: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 15V3"/><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><path d="m7 10 5 5 5-5"/></svg>"#;
const ICON_DOWNLOADS: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M20 20a2 2 0 0 0 2-2V8a2 2 0 0 0-2-2h-7.9a2 2 0 0 1-1.69-.9L9.6 3.9A2 2 0 0 0 7.93 3H4a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2Z"/><path d="M12 10v6"/><path d="m15 13-3 3-3-3"/></svg>"#;
const ICON_FOLDER: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M20 20a2 2 0 0 0 2-2V8a2 2 0 0 0-2-2h-7.9a2 2 0 0 1-1.69-.9L9.6 3.9A2 2 0 0 0 7.93 3H4a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2Z"/></svg>"#;
const ICON_SETTINGS: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M12.22 2h-.44a2 2 0 0 0-2 2v.18a2 2 0 0 1-1 1.73l-.43.25a2 2 0 0 1-2 0l-.15-.08a2 2 0 0 0-2.73.73l-.22.38a2 2 0 0 0 .73 2.73l.15.1a2 2 0 0 1 1 1.72v.51a2 2 0 0 1-1 1.74l-.15.09a2 2 0 0 0-.73 2.73l.22.38a2 2 0 0 0 2.73.73l.15-.08a2 2 0 0 1 2 0l.43.25a2 2 0 0 1 1 1.73V20a2 2 0 0 0 2 2h.44a2 2 0 0 0 2-2v-.18a2 2 0 0 1 1-1.73l.43-.25a2 2 0 0 1 2 0l.15.08a2 2 0 0 0 2.73-.73l.22-.39a2 2 0 0 0-.73-2.73l-.15-.08a2 2 0 0 1-1-1.74v-.5a2 2 0 0 1 1-1.74l.15-.09a2 2 0 0 0 .73-2.73l-.22-.38a2 2 0 0 0-2.73-.73l-.15.08a2 2 0 0 1-2 0l-.43-.25a2 2 0 0 1-1-1.73V4a2 2 0 0 0-2-2z"/><circle cx="12" cy="12" r="3"/></svg>"#;
const ICON_INFO: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><path d="M12 16v-4"/><path d="M12 8h.01"/></svg>"#;
const ICON_SPARKLES: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M9.937 15.5A2 2 0 0 0 8.5 14.063l-6.135-1.582a.5.5 0 0 1 0-.962L8.5 9.936A2 2 0 0 0 9.937 8.5l1.582-6.135a.5.5 0 0 1 .963 0L14.063 8.5A2 2 0 0 0 15.5 9.937l6.135 1.581a.5.5 0 0 1 0 .964L15.5 14.063a2 2 0 0 0-1.437 1.437l-1.582 6.135a.5.5 0 0 1-.963 0z"/><path d="M20 3v4"/><path d="M22 5h-4"/></svg>"#;
const ICON_MUSIC: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>"#;
const ICON_VOLUME_X: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M11 4.702a.705.705 0 0 0-1.203-.498L6.413 7.587A1.4 1.4 0 0 1 5.416 8H3a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1h2.416a1.4 1.4 0 0 1 .997.413l3.383 3.384A.705.705 0 0 0 11 19.298z"/><line x1="22" x2="16" y1="9" y2="15"/><line x1="16" x2="22" y1="9" y2="15"/></svg>"#;
const ICON_CLIPBOARD: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect width="8" height="4" x="8" y="2" rx="1" ry="1"/><path d="M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2"/></svg>"#;
const ICON_PLUS: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M5 12h14"/><path d="M12 5v14"/></svg>"#;
const ICON_X: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M18 6 6 18"/><path d="m6 6 12 12"/></svg>"#;
const ICON_PLAY: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="currentColor" stroke="none"><polygon points="6 4 20 12 6 20 6 4"/></svg>"#;
const ICON_STOP: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="currentColor" stroke="none"><rect x="5" y="5" width="14" height="14" rx="2"/></svg>"#;

#[derive(Debug, Clone)]
enum RuntimeStatus {
    Preparing,
    Ready(BundledRuntime),
    Failed(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum UpdateStatus {
    Idle,
    Updating,
    Success {
        message: String,
        restart_required: bool,
        manual_url: Option<String>,
    },
    Error {
        message: String,
        manual_url: Option<String>,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct AvailableUpdatesInfo {
    app_latest_version: Option<String>,
    yt_dlp_latest_version: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ActiveView {
    Save,
    Downloads,
    Settings,
    Updates,
    About,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum SettingsTab {
    Format,
    Destination,
    Network,
}

impl SettingsTab {
    const ALL: &'static [Self] = &[Self::Format, Self::Destination, Self::Network];

    fn label(self) -> &'static str {
        match self {
            Self::Format => "Formato y contenido",
            Self::Destination => "Carpeta y nombre",
            Self::Network => "Sesión y red",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum TrimDragMode {
    Start,
    End,
    Window,
}

struct VideoTrimState {
    path: PathBuf,
    file_name: String,
    total_secs: f64,
    start_secs: f64,
    end_secs: f64,
    preview_image: Option<Arc<gpui::Image>>,
    preview_seq: u64,
    preview_handle: Option<crate::trimmer::TrimPreviewHandle>,
    preview_live_frame: Option<Arc<gpui::RenderImage>>,
    preview_playhead_secs: Option<f64>,
    preview_play_seq: u64,
    drag_mode: Option<TrimDragMode>,
    drag_origin_x: f32,
    drag_orig_start: f64,
    drag_orig_end: f64,
    busy: bool,
    error: Option<String>,
}

const TRIM_BAR_WIDTH: f32 = crate::trimmer::PREVIEW_WIDTH as f32;
const TRIM_HANDLE_WIDTH: f32 = 14.0;
const TRIM_USABLE_WIDTH: f32 = TRIM_BAR_WIDTH - TRIM_HANDLE_WIDTH * 2.0;

pub struct DownloadAnyApp {
    runtime: RuntimeStatus,
    config: DownloadConfig,
    app_icon: Arc<gpui::Image>,

    // Navigation & overlays
    active_view: ActiveView,
    settings_tab: SettingsTab,
    show_services: bool,

    // Inputs managed by gpui-component
    url_input: Entity<InputState>,
    output_dir_input: Entity<InputState>,
    output_template_input: Entity<InputState>,
    subtitle_langs_input: Entity<InputState>,
    rate_limit_input: Entity<InputState>,
    extra_args_input: Entity<InputState>,

    // Active download queue & updater state
    download_queue: DownloadQueue,
    input_feedback: Option<String>,
    update_status: UpdateStatus,
    update_run_id: u64,
    update_cancel_handle: Option<CancelHandle>,
    logs: Vec<String>,
    show_logs: bool,
    logs_copied: bool,
    download_youtube_playlist: bool,

    // Startup update availability modal
    update_available_modal: Option<AvailableUpdatesInfo>,
    update_modal_dismissed: bool,

    // Zero-extension browser login assistant state
    login_session: Option<Arc<crate::cookies::LoginSession>>,
    login_capturing: bool,
    login_capture_seq: u64,
    login_status: Option<(bool, String)>,

    // Downloaded files history state
    downloads: Vec<DownloadItem>,
    downloads_reload_seq: u64,
    download_thumbs: std::collections::HashMap<PathBuf, Arc<gpui::Image>>,
    thumb_loading: std::collections::HashSet<PathBuf>,
    renaming_path: Option<PathBuf>,
    rename_input: Entity<InputState>,
    confirm_delete_path: Option<PathBuf>,
    downloads_feedback: Option<(bool, String)>,

    // First-launch changelog modal
    whats_new_modal: Option<ChangelogRelease>,

    // Video trim modal
    trim_modal: Option<VideoTrimState>,
    trim_probe_seq: u64,

    // Auto-delete confirmation modal
    pending_auto_delete_confirm: Option<AutoDeleteAfter>,
    pending_auto_delete_preview_count: usize,

    // Opt-in clipboard link suggestion state
    clipboard_tracker: crate::ytdlp::ClipboardSuggestionTracker,

    // Health & network diagnostics state
    diagnostic_running: bool,
    diagnostic_report: Option<crate::diagnostics::DiagnosticReport>,
    diagnostic_copied: bool,

    // Serialized background config writer so saving config never blocks the GPUI UI thread
    config_save_tx: mpsc::Sender<DownloadConfig>,

    _subscriptions: Vec<Subscription>,
}

impl DownloadAnyApp {
    pub fn new(window: &mut Window, cx: &mut Context<Self>) -> Self {
        let config = DownloadConfig::load();

        let url_input = cx.new(|cx| {
            InputState::new(window, cx).placeholder("Pegá el enlace acá")
        });

        let url_sub = cx.subscribe_in(
            &url_input,
            window,
            |this: &mut Self, _, event: &InputEvent, window, cx| match event {
                InputEvent::PressEnter { .. } => {
                    this.trigger_download(Some(window), cx);
                }
                InputEvent::Change => {
                    if this.input_feedback.is_some() {
                        this.input_feedback = None;
                    }
                    cx.notify();
                }
                _ => {}
            },
        );

        #[cfg(windows)]
        let dir_placeholder = r"C:\Users\usuario\Downloads";
        #[cfg(not(windows))]
        let dir_placeholder = "/home/usuario/Downloads";

        let default_dir = config.output_dir.clone();
        let output_dir_input = cx.new(|cx| {
            InputState::new(window, cx)
                .placeholder(dir_placeholder)
                .default_value(default_dir)
        });

        let default_tpl = config.output_template.clone();
        let output_template_input = cx.new(|cx| {
            InputState::new(window, cx)
                .placeholder("%(title)s [%(id)s].%(ext)s")
                .default_value(default_tpl)
        });
        let tpl_sub = cx.subscribe(
            &output_template_input,
            |_this: &mut Self, _, event: &InputEvent, cx| {
                if matches!(event, InputEvent::Change) {
                    cx.notify();
                }
            },
        );

        let default_subs = config.subtitle_langs.clone();
        let subtitle_langs_input = cx.new(|cx| {
            InputState::new(window, cx)
                .placeholder("es,en")
                .default_value(default_subs)
        });

        let default_rate = config.rate_limit.clone();
        let rate_limit_input = cx.new(|cx| {
            InputState::new(window, cx)
                .placeholder("Ej: 5M (sin límite si está vacío)")
                .default_value(default_rate)
        });

        let default_extra = config.extra_args.clone();
        let extra_args_input = cx.new(|cx| {
            InputState::new(window, cx)
                .placeholder("Opciones adicionales (opcional)")
                .default_value(default_extra)
        });

        let rename_input = cx.new(|cx| {
            InputState::new(window, cx).placeholder("Nuevo nombre del archivo")
        });
        let rename_sub = cx.subscribe(&rename_input, |this: &mut Self, _, event: &InputEvent, cx| {
            if matches!(event, InputEvent::PressEnter { .. }) {
                this.commit_rename(cx);
            }
        });

        let activation_sub = cx.observe_window_activation(window, |this, window, cx| {
            if window.is_window_active() {
                this.check_clipboard_suggestion(cx);
            }
        });

        let (config_save_tx, config_save_rx) = mpsc::channel::<DownloadConfig>();
        std::thread::spawn(move || {
            while let Ok(mut latest) = config_save_rx.recv() {
                // Coalesce bursty config writes into the latest snapshot.
                while let Ok(newer) = config_save_rx.try_recv() {
                    latest = newer;
                }
                latest.save();
            }
        });

        let initial_dir = config.effective_output_dir();
        let startup_auto_delete = config.auto_delete_after.max_age_secs();
        let stale_tmp_dir = initial_dir.clone();
        std::thread::spawn(move || {
            let _ = crate::ytdlp::cleanup_stale_temp_dirs_in(
                &stale_tmp_dir,
                Duration::from_secs(2 * 60 * 60),
            );
            let _ = crate::ytdlp::cleanup_stale_pyinstaller_temp_dirs(Duration::from_secs(
                2 * 60 * 60,
            ));
        });

        let whats_new_modal = latest_embedded_release()
            .filter(|rel| config.last_seen_changelog_version.trim() != rel.version);

        // Prepare bundled runtime and initial downloads scan asynchronously so the window opens immediately.
        let (dl_tx, dl_rx) = mpsc::channel::<Vec<DownloadItem>>();
        let dl_init_dir = initial_dir.clone();
        std::thread::spawn(move || {
            if let Some(max_age) = startup_auto_delete {
                let _ = cleanup_expired_downloads_in_dir(&dl_init_dir, max_age);
            }
            let _ = dl_tx.send(list_downloads_in_dir(&dl_init_dir));
        });

        cx.spawn(async move |this, cx| {
            loop {
                match dl_rx.try_recv() {
                    Ok(items) => {
                        let _ = this.update(cx, |app, cx| {
                            app.apply_reloaded_downloads(items);
                            if matches!(app.runtime, RuntimeStatus::Ready(_)) {
                                app.ensure_download_thumbnails(cx);
                            }
                            cx.notify();
                        });
                        break;
                    }
                    Err(mpsc::TryRecvError::Empty) => {
                        cx.background_executor()
                            .timer(Duration::from_millis(50))
                            .await;
                    }
                    Err(mpsc::TryRecvError::Disconnected) => break,
                }
            }
        })
        .detach();

        let (tx, rx) = mpsc::channel::<Result<BundledRuntime, String>>();
        let (upd_tx, upd_rx) = mpsc::channel::<AvailableUpdatesInfo>();
        std::thread::spawn(move || {
            let res = BundledRuntime::prepare().map_err(|e| format!("{e:#}"));
            let runtime_for_check = res.as_ref().ok().cloned();
            let _ = tx.send(res);

            // Lightweight, read-only startup check for app and engine updates.
            let app_latest_version = crate::updater::check_app_update_available();
            let yt_dlp_latest_version = runtime_for_check
                .as_ref()
                .and_then(crate::ytdlp::check_ytdlp_update_available);
            if app_latest_version.is_some() || yt_dlp_latest_version.is_some() {
                let _ = upd_tx.send(AvailableUpdatesInfo {
                    app_latest_version,
                    yt_dlp_latest_version,
                });
            }
        });

        cx.spawn(async move |this, cx| {
            loop {
                match rx.try_recv() {
                    Ok(res) => {
                        let _ = this.update(cx, |app, cx| {
                            app.runtime = match res {
                                Ok(runtime) => RuntimeStatus::Ready(runtime),
                                Err(err) => RuntimeStatus::Failed(err),
                            };
                            if matches!(app.runtime, RuntimeStatus::Ready(_)) {
                                app.ensure_download_thumbnails(cx);
                            }
                            cx.notify();
                        });
                        break;
                    }
                    Err(mpsc::TryRecvError::Empty) => {
                        cx.background_executor()
                            .timer(Duration::from_millis(60))
                            .await;
                    }
                    Err(mpsc::TryRecvError::Disconnected) => {
                        let _ = this.update(cx, |app, cx| {
                            app.runtime = RuntimeStatus::Failed(
                                "No se pudo inicializar el motor de descargas.".to_string(),
                            );
                            cx.notify();
                        });
                        break;
                    }
                }
            }
        })
        .detach();

        cx.spawn(async move |this, cx| {
            loop {
                match upd_rx.try_recv() {
                    Ok(info) => {
                        let _ = this.update(cx, |app, cx| {
                            if !app.update_modal_dismissed
                                && app.update_status == UpdateStatus::Idle
                            {
                                app.update_available_modal = Some(info);
                                cx.notify();
                            }
                        });
                        break;
                    }
                    Err(mpsc::TryRecvError::Empty) => {
                        cx.background_executor()
                            .timer(Duration::from_millis(120))
                            .await;
                    }
                    Err(mpsc::TryRecvError::Disconnected) => break,
                }
            }
        })
        .detach();

        let app_icon = Arc::new(gpui::Image::from_bytes(
            gpui::ImageFormat::Png,
            crate::APP_ICON_UI_PNG.to_vec(),
        ));

        Self {
            runtime: RuntimeStatus::Preparing,
            config,
            app_icon,
            active_view: ActiveView::Save,
            settings_tab: SettingsTab::Format,
            show_services: false,
            url_input,
            output_dir_input,
            output_template_input,
            subtitle_langs_input,
            rate_limit_input,
            extra_args_input,
            download_queue: DownloadQueue::default(),
            input_feedback: None,
            update_status: UpdateStatus::Idle,
            update_run_id: 0,
            update_cancel_handle: None,
            logs: Vec::new(),
            show_logs: false,
            logs_copied: false,
            download_youtube_playlist: false,
            update_available_modal: None,
            update_modal_dismissed: false,
            login_session: None,
            login_capturing: false,
            login_capture_seq: 0,
            login_status: None,
            downloads: Vec::new(),
            downloads_reload_seq: 0,
            download_thumbs: std::collections::HashMap::new(),
            thumb_loading: std::collections::HashSet::new(),
            renaming_path: None,
            rename_input,
            confirm_delete_path: None,
            downloads_feedback: None,
            whats_new_modal,
            trim_modal: None,
            trim_probe_seq: 0,
            pending_auto_delete_confirm: None,
            pending_auto_delete_preview_count: 0,
            clipboard_tracker: crate::ytdlp::ClipboardSuggestionTracker::default(),
            diagnostic_running: false,
            diagnostic_report: None,
            diagnostic_copied: false,
            config_save_tx,
            _subscriptions: vec![url_sub, tpl_sub, rename_sub, activation_sub],
        }
    }

    fn persist_config(&self) {
        let _ = self.config_save_tx.send(self.config.clone());
    }

    fn dismiss_whats_new(&mut self, cx: &mut Context<Self>) {
        if let Some(release) = self.whats_new_modal.take() {
            self.config.last_seen_changelog_version = release.version;
            self.persist_config();
            cx.notify();
        }
    }

    fn dismiss_update_available_modal(&mut self, cx: &mut Context<Self>) {
        self.update_available_modal = None;
        self.update_modal_dismissed = true;
        cx.notify();
    }

    fn run_health_diagnostics(&mut self, cx: &mut Context<Self>) {
        if self.diagnostic_running {
            return;
        }
        self.diagnostic_running = true;
        self.diagnostic_copied = false;
        cx.notify();

        let runtime = match &self.runtime {
            RuntimeStatus::Ready(rt) => Some(rt.clone()),
            _ => None,
        };
        let config = self.config.clone();

        Self::spawn_oneshot(
            50,
            move || crate::diagnostics::run_diagnostics(runtime.as_ref(), &config),
            |app, report, cx| {
                app.diagnostic_running = false;
                app.diagnostic_report = Some(report);
                cx.notify();
            },
            |app, cx| {
                app.diagnostic_running = false;
                cx.notify();
            },
            cx,
        );
    }

    fn copy_redacted_diagnostic_report(&mut self, cx: &mut Context<Self>) {
        let Some(report) = &self.diagnostic_report else {
            return;
        };
        let mut combined_logs = self.logs.clone();
        combined_logs.extend(self.download_queue.recent_logs(25));
        let formatted = crate::diagnostics::format_redacted_report(report, &combined_logs);
        cx.write_to_clipboard(ClipboardItem::new_string(formatted));
        self.diagnostic_copied = true;
        cx.notify();

        cx.spawn(async move |this, cx| {
            cx.background_executor()
                .timer(Duration::from_secs(2))
                .await;
            let _ = this.update(cx, |app, cx| {
                app.diagnostic_copied = false;
                cx.notify();
            });
        })
        .detach();
    }

    fn set_input_feedback(&mut self, message: impl Into<String>, cx: &mut Context<Self>) {
        self.input_feedback = Some(message.into());
        cx.notify();
    }

    fn dismiss_input_feedback(&mut self, cx: &mut Context<Self>) {
        self.input_feedback = None;
        cx.notify();
    }

    fn spawn_oneshot<T: Send + 'static>(
        poll_ms: u64,
        work: impl FnOnce() -> T + Send + 'static,
        on_result: impl FnOnce(&mut Self, T, &mut Context<Self>) + 'static,
        on_disconnect: impl FnOnce(&mut Self, &mut Context<Self>) + 'static,
        cx: &mut Context<Self>,
    ) {
        let (tx, rx) = mpsc::channel::<T>();
        std::thread::spawn(move || {
            let _ = tx.send(work());
        });

        cx.spawn(async move |this, cx| {
            loop {
                match rx.try_recv() {
                    Ok(value) => {
                        let _ = this.update(cx, |app, cx| {
                            on_result(app, value, cx);
                        });
                        break;
                    }
                    Err(mpsc::TryRecvError::Empty) => {
                        cx.background_executor()
                            .timer(Duration::from_millis(poll_ms))
                            .await;
                    }
                    Err(mpsc::TryRecvError::Disconnected) => {
                        let _ = this.update(cx, |app, cx| {
                            on_disconnect(app, cx);
                        });
                        break;
                    }
                }
            }
        })
        .detach();
    }

    fn apply_reloaded_downloads(&mut self, items: Vec<DownloadItem>) {
        let active_paths: std::collections::HashSet<&PathBuf> =
            items.iter().map(|i| &i.path).collect();
        self.download_thumbs
            .retain(|path, _| active_paths.contains(path));
        self.thumb_loading
            .retain(|path| active_paths.contains(path));
        self.downloads = items;
    }

    fn reload_downloads_async(&mut self, run_auto_delete: bool, cx: &mut Context<Self>) {
        self.downloads_reload_seq = self.downloads_reload_seq.wrapping_add(1);
        let seq = self.downloads_reload_seq;
        let dir = self.config.effective_output_dir();
        let max_age = if run_auto_delete {
            self.config.auto_delete_after.max_age_secs()
        } else {
            None
        };

        Self::spawn_oneshot(
            40,
            move || {
                if let Some(age) = max_age {
                    let _ = cleanup_expired_downloads_in_dir(&dir, age);
                }
                list_downloads_in_dir(&dir)
            },
            move |app, items, cx| {
                if app.downloads_reload_seq != seq {
                    return;
                }
                app.apply_reloaded_downloads(items);
                app.ensure_download_thumbnails(cx);
                cx.notify();
            },
            |_, _| {},
            cx,
        );
    }

    fn begin_trim_video(&mut self, path: PathBuf, file_name: String, cx: &mut Context<Self>) {
        let RuntimeStatus::Ready(rt) = &self.runtime else {
            self.downloads_feedback = Some((
                false,
                "El motor todavía se está preparando. Esperá unos segundos.".to_string(),
            ));
            cx.notify();
            return;
        };

        self.trim_probe_seq = self.trim_probe_seq.wrapping_add(1);
        let probe_seq = self.trim_probe_seq;
        let ffprobe_path = rt.ffprobe_path.clone();
        let ffmpeg_path = rt.ffmpeg_path.clone();
        let probe_path = path.clone();

        Self::spawn_oneshot(
            40,
            move || {
                crate::trimmer::probe_duration_secs(&ffprobe_path, &probe_path)
                    .map_err(|e| format!("{e}"))
                    .and_then(|dur| {
                        if dur < 1.5 {
                            Err("Este archivo es demasiado corto para recortar.".to_string())
                        } else {
                            let frame = crate::trimmer::extract_preview_frame_png(
                                &ffmpeg_path,
                                &probe_path,
                                0.0,
                            );
                            Ok((dur, frame))
                        }
                    })
            },
            move |app, res, cx| {
                if app.trim_probe_seq != probe_seq {
                    return;
                }
                match res {
                    Ok((total_secs, frame_png)) => {
                        let preview_image = frame_png.map(|bytes| {
                            Arc::new(gpui::Image::from_bytes(gpui::ImageFormat::Png, bytes))
                        });
                        app.stop_trim_preview(cx);
                        app.trim_modal = Some(VideoTrimState {
                            path,
                            file_name,
                            total_secs,
                            start_secs: 0.0,
                            end_secs: total_secs,
                            preview_image,
                            preview_seq: 1,
                            preview_handle: None,
                            preview_live_frame: None,
                            preview_playhead_secs: None,
                            preview_play_seq: 0,
                            drag_mode: None,
                            drag_origin_x: 0.0,
                            drag_orig_start: 0.0,
                            drag_orig_end: total_secs,
                            busy: false,
                            error: None,
                        });
                    }
                    Err(err) => {
                        app.downloads_feedback = Some((false, err));
                    }
                }
                cx.notify();
            },
            move |app, cx| {
                if app.trim_probe_seq == probe_seq {
                    app.downloads_feedback = Some((
                        false,
                        "No se pudo abrir el recortador inesperadamente.".to_string(),
                    ));
                    cx.notify();
                }
            },
            cx,
        );
    }

    fn request_trim_preview_frame(&mut self, timestamp_secs: f64, cx: &mut Context<Self>) {
        let RuntimeStatus::Ready(rt) = &self.runtime else {
            return;
        };
        let Some(trim) = self.trim_modal.as_mut() else {
            return;
        };
        trim.preview_seq = trim.preview_seq.wrapping_add(1);
        let seq = trim.preview_seq;
        let ffmpeg_path = rt.ffmpeg_path.clone();
        let path = trim.path.clone();

        Self::spawn_oneshot(
            35,
            move || crate::trimmer::extract_preview_frame_png(&ffmpeg_path, &path, timestamp_secs),
            move |app, maybe_png, cx| {
                if let Some(trim) = app.trim_modal.as_mut()
                    && trim.preview_seq == seq
                    && let Some(bytes) = maybe_png
                {
                    trim.preview_image = Some(Arc::new(gpui::Image::from_bytes(
                        gpui::ImageFormat::Png,
                        bytes,
                    )));
                    cx.notify();
                }
            },
            |_, _| {},
            cx,
        );
    }

    fn stop_trim_preview(&mut self, cx: &mut Context<Self>) {
        if let Some(trim) = self.trim_modal.as_mut() {
            trim.preview_play_seq = trim.preview_play_seq.wrapping_add(1);
            if let Some(handle) = trim.preview_handle.take() {
                handle.stop();
            }
            if let Some(old_frame) = trim.preview_live_frame.take() {
                cx.drop_image(old_frame, None);
            }
            trim.preview_playhead_secs = None;
        }
    }

    fn close_trim_modal(&mut self, cx: &mut Context<Self>) {
        self.trim_probe_seq = self.trim_probe_seq.wrapping_add(1);
        self.stop_trim_preview(cx);
        self.trim_modal = None;
        cx.notify();
    }

    fn toggle_trim_preview(&mut self, cx: &mut Context<Self>) {
        let already_playing = self
            .trim_modal
            .as_ref()
            .is_some_and(|t| t.preview_handle.is_some());
        if already_playing {
            self.stop_trim_preview(cx);
            cx.notify();
            return;
        }

        let RuntimeStatus::Ready(rt) = &self.runtime else {
            return;
        };
        let ffmpeg_path = rt.ffmpeg_path.clone();

        let (path, start_secs, dur_secs, play_seq) = {
            let Some(trim) = self.trim_modal.as_mut() else {
                return;
            };
            if trim.busy {
                return;
            }
            trim.error = None;
            trim.preview_play_seq = trim.preview_play_seq.wrapping_add(1);
            (
                trim.path.clone(),
                trim.start_secs,
                (trim.end_secs - trim.start_secs).max(0.5),
                trim.preview_play_seq,
            )
        };

        match crate::trimmer::start_trim_preview(&ffmpeg_path, &path, start_secs, dur_secs) {
            Ok(handle) => {
                if let Some(trim) = self.trim_modal.as_mut() {
                    if let Some(old_frame) = trim.preview_live_frame.take() {
                        cx.drop_image(old_frame, None);
                    }
                    trim.preview_handle = Some(handle);
                    trim.preview_playhead_secs = Some(start_secs);
                }
                cx.notify();

                cx.spawn(async move |this, cx| {
                    loop {
                        cx.background_executor()
                            .timer(Duration::from_millis(16))
                            .await;

                        let should_continue = this
                            .update(cx, |app, cx| {
                                let Some(trim) = app.trim_modal.as_mut() else {
                                    return false;
                                };
                                if trim.preview_play_seq != play_seq {
                                    return false;
                                }
                                let Some(handle) = trim.preview_handle.as_ref() else {
                                    return false;
                                };

                                let maybe_frame = handle.take_latest_frame();
                                let finished = handle.is_finished();

                                if let Some(frame) = maybe_frame {
                                    if let Some(old_frame) =
                                        trim.preview_live_frame.replace(frame.image)
                                    {
                                        cx.drop_image(old_frame, None);
                                    }
                                    trim.preview_playhead_secs = Some(frame.position_secs);
                                    cx.notify();
                                }

                                if finished {
                                    app.stop_trim_preview(cx);
                                    cx.notify();
                                    return false;
                                }

                                true
                            })
                            .unwrap_or(false);

                        if !should_continue {
                            break;
                        }
                    }
                })
                .detach();
            }
            Err(err) => {
                if let Some(trim) = self.trim_modal.as_mut() {
                    trim.error = Some(format!("{err}"));
                }
                cx.notify();
            }
        }
    }

    fn nudge_trim_start(&mut self, delta: f64, cx: &mut Context<Self>) {
        self.stop_trim_preview(cx);
        let ts = {
            let Some(trim) = self.trim_modal.as_mut() else {
                return;
            };
            if trim.busy {
                return;
            }
            let min_span = 1.0_f64.min(trim.total_secs);
            trim.start_secs = (trim.start_secs + delta).clamp(0.0, (trim.end_secs - min_span).max(0.0));
            trim.start_secs
        };
        cx.notify();
        self.request_trim_preview_frame(ts, cx);
    }

    fn nudge_trim_end(&mut self, delta: f64, cx: &mut Context<Self>) {
        self.stop_trim_preview(cx);
        let ts = {
            let Some(trim) = self.trim_modal.as_mut() else {
                return;
            };
            if trim.busy {
                return;
            }
            let min_span = 1.0_f64.min(trim.total_secs);
            trim.end_secs = (trim.end_secs + delta).clamp((trim.start_secs + min_span).min(trim.total_secs), trim.total_secs);
            trim.end_secs
        };
        cx.notify();
        self.request_trim_preview_frame(ts, cx);
    }

    fn start_trim_drag(&mut self, mode: TrimDragMode, origin_x: f32, cx: &mut Context<Self>) {
        if self.trim_modal.as_ref().is_some_and(|t| !t.busy) {
            self.stop_trim_preview(cx);
            if let Some(trim) = self.trim_modal.as_mut() {
                trim.drag_mode = Some(mode);
                trim.drag_origin_x = origin_x;
                trim.drag_orig_start = trim.start_secs;
                trim.drag_orig_end = trim.end_secs;
            }
            cx.notify();
            cx.stop_propagation();
        }
    }

    fn commit_trim_video(&mut self, cx: &mut Context<Self>) {
        self.stop_trim_preview(cx);
        let RuntimeStatus::Ready(rt) = &self.runtime else {
            return;
        };
        let ffmpeg_path = rt.ffmpeg_path.clone();
        let (path, start_secs, dur_secs) = {
            let Some(trim) = self.trim_modal.as_mut() else {
                return;
            };
            if trim.busy {
                return;
            }
            trim.busy = true;
            trim.error = None;
            (
                trim.path.clone(),
                trim.start_secs,
                (trim.end_secs - trim.start_secs).max(0.5),
            )
        };
        cx.notify();

        Self::spawn_oneshot(
            60,
            move || {
                let res = crate::trimmer::trim_video(&ffmpeg_path, &path, start_secs, dur_secs)
                    .map_err(|e| format!("{e}"));
                if let Ok(ref out_path) = res {
                    register_managed_download(out_path);
                }
                res
            },
            |app, res, cx| {
                match res {
                    Ok(out_path) => {
                        let saved_name = out_path
                            .file_name()
                            .and_then(|n| n.to_str())
                            .unwrap_or("video recortado")
                            .to_string();
                        app.close_trim_modal(cx);
                        app.reload_downloads_async(false, cx);
                        app.downloads_feedback =
                            Some((true, format!("Video recortado guardado: {saved_name}")));
                    }
                    Err(err) => {
                        if let Some(trim) = app.trim_modal.as_mut() {
                            trim.busy = false;
                            trim.error = Some(err);
                        }
                    }
                }
                cx.notify();
            },
            |app, cx| {
                if let Some(trim) = app.trim_modal.as_mut() {
                    trim.busy = false;
                    trim.error = Some("El recorte se interrumpió inesperadamente.".to_string());
                    cx.notify();
                }
            },
            cx,
        );
    }

    fn sync_inputs_to_config_memory(&mut self, cx: &App) {
        self.config.output_dir = self.output_dir_input.read(cx).value().to_string();
        self.config.output_template = self.output_template_input.read(cx).value().to_string();
        self.config.subtitle_langs = self.subtitle_langs_input.read(cx).value().to_string();
        self.config.rate_limit = self.rate_limit_input.read(cx).value().to_string();
        self.config.extra_args = self.extra_args_input.read(cx).value().to_string();
    }

    fn sync_inputs_to_config(&mut self, cx: &App) {
        self.sync_inputs_to_config_memory(cx);
        self.persist_config();
    }

    fn switch_view(&mut self, view: ActiveView, cx: &mut Context<Self>) {
        if self.active_view == ActiveView::Settings && view != ActiveView::Settings {
            self.sync_inputs_to_config(cx);
        }
        if view == ActiveView::Downloads {
            self.renaming_path = None;
            self.confirm_delete_path = None;
            self.downloads_feedback = None;
            self.reload_downloads_async(true, cx);
        } else if self.active_view == ActiveView::Downloads {
            self.renaming_path = None;
            self.confirm_delete_path = None;
        }
        self.show_services = false;
        self.active_view = view;
        cx.notify();
    }

    fn ensure_download_thumbnails(&mut self, cx: &mut Context<Self>) {
        let RuntimeStatus::Ready(rt) = &self.runtime else {
            return;
        };
        let ffmpeg_path = rt.ffmpeg_path.clone();

        let pending: Vec<PathBuf> = self
            .downloads
            .iter()
            .map(|item| item.path.clone())
            .filter(|path| {
                !self.download_thumbs.contains_key(path) && !self.thumb_loading.contains(path)
            })
            .collect();

        if pending.is_empty() {
            return;
        }

        for path in &pending {
            self.thumb_loading.insert(path.clone());
        }

        let (tx, rx) = mpsc::channel::<(PathBuf, Option<Arc<gpui::Image>>)>();
        std::thread::spawn(move || {
            for path in pending {
                let image = crate::history::ensure_thumbnail(&path, &ffmpeg_path)
                    .and_then(|thumb_path| std::fs::read(thumb_path).ok())
                    .filter(|bytes| bytes.len() > 100)
                    .map(|bytes| Arc::new(gpui::Image::from_bytes(gpui::ImageFormat::Png, bytes)));
                if tx.send((path, image)).is_err() {
                    break;
                }
            }
        });

        cx.spawn(async move |this, cx| {
            loop {
                let mut batch = Vec::new();
                let mut disconnected = false;
                loop {
                    match rx.try_recv() {
                        Ok(item) => batch.push(item),
                        Err(mpsc::TryRecvError::Empty) => break,
                        Err(mpsc::TryRecvError::Disconnected) => {
                            disconnected = true;
                            break;
                        }
                    }
                }

                if !batch.is_empty() {
                    let update_res = this.update(cx, |app, cx| {
                        let mut changed = false;
                        for (path, maybe_img) in batch {
                            if let Some(img) = maybe_img {
                                app.thumb_loading.remove(&path);
                                app.download_thumbs.insert(path, img);
                                changed = true;
                            }
                        }
                        if changed {
                            cx.notify();
                        }
                    });
                    if update_res.is_err() {
                        break;
                    }
                }

                if disconnected {
                    break;
                }

                cx.background_executor()
                    .timer(Duration::from_millis(60))
                    .await;
            }
        })
        .detach();
    }

    fn refresh_downloads(&mut self, cx: &mut Context<Self>) {
        self.thumb_loading.clear();
        self.renaming_path = None;
        self.confirm_delete_path = None;
        self.reload_downloads_async(false, cx);
        cx.notify();
    }

    fn begin_rename(
        &mut self,
        path: PathBuf,
        file_name: String,
        window: &mut Window,
        cx: &mut Context<Self>,
    ) {
        self.renaming_path = Some(path);
        self.confirm_delete_path = None;
        self.downloads_feedback = None;
        self.rename_input.update(cx, |input, cx| {
            input.set_value(file_name, window, cx);
        });
        cx.notify();
    }

    fn cancel_rename(&mut self, cx: &mut Context<Self>) {
        self.renaming_path = None;
        cx.notify();
    }

    fn commit_rename(&mut self, cx: &mut Context<Self>) {
        let Some(old_path) = self.renaming_path.clone() else {
            return;
        };
        let new_name = self.rename_input.read(cx).value().to_string();
        match rename_download(&old_path, &new_name) {
            Ok(new_path) => {
                let display_name = new_path
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or("archivo")
                    .to_string();
                self.renaming_path = None;
                self.thumb_loading.remove(&old_path);
                if let Some(thumb) = self.download_thumbs.remove(&old_path) {
                    self.download_thumbs.insert(new_path.clone(), thumb);
                }
                self.reload_downloads_async(false, cx);
                self.downloads_feedback =
                    Some((true, format!("Archivo renombrado a {display_name}.")));
            }
            Err(err) => {
                self.downloads_feedback = Some((false, format!("{err}")));
            }
        }
        cx.notify();
    }

    fn confirm_delete(&mut self, path: PathBuf, cx: &mut Context<Self>) {
        match delete_download(&path) {
            Ok(()) => {
                self.confirm_delete_path = None;
                self.renaming_path = None;
                self.download_thumbs.remove(&path);
                self.thumb_loading.remove(&path);
                self.reload_downloads_async(false, cx);
                self.downloads_feedback = Some((true, "Archivo eliminado.".to_string()));
            }
            Err(err) => {
                self.confirm_delete_path = None;
                self.downloads_feedback = Some((false, format!("{err}")));
            }
        }
        cx.notify();
    }

    fn open_downloads_folder(&mut self, cx: &mut Context<Self>) {
        self.sync_inputs_to_config(cx);
        let dir = self.config.effective_output_dir();
        let _ = std::fs::create_dir_all(&dir);
        open_path_in_os(&dir, true);
    }

    fn trigger_download(&mut self, window: Option<&mut Window>, cx: &mut Context<Self>) {
        self.sync_inputs_to_config(cx);
        let raw_url = self.url_input.read(cx).value().to_string();
        if self.enqueue_url(raw_url, cx)
            && let Some(window) = window
        {
            self.url_input.update(cx, |input, cx| {
                input.set_value("", window, cx);
            });
            cx.notify();
        }
    }

    fn enqueue_url(&mut self, raw_url: String, cx: &mut Context<Self>) -> bool {
        if self.update_status == UpdateStatus::Updating {
            self.set_input_feedback(
                "Esperá a que termine la actualización antes de descargar.",
                cx,
            );
            return false;
        }

        let runtime = match &self.runtime {
            RuntimeStatus::Ready(runtime) => runtime.clone(),
            RuntimeStatus::Preparing => {
                self.set_input_feedback(
                    "Esperá un momento, la aplicación se está iniciando...",
                    cx,
                );
                return false;
            }
            RuntimeStatus::Failed(err) => {
                self.set_input_feedback(err.clone(), cx);
                return false;
            }
        };

        let trimmed = raw_url.trim();
        if trimmed.is_empty() {
            self.set_input_feedback("Pegá un enlace antes de descargar.", cx);
            return false;
        }

        if let Err(err) = crate::ytdlp::normalize_url(trimmed) {
            self.set_input_feedback(err.to_string(), cx);
            return false;
        }

        self.clipboard_tracker.mark_handled_url(trimmed);
        self.input_feedback = None;
        self.show_services = false;

        let mut run_config = self.config.clone();
        if should_expand_playlist_url(trimmed, self.download_youtube_playlist) {
            run_config.no_playlist = false;
            let (placeholder_id, run_id) = self
                .download_queue
                .enqueue_playlist_expansion(trimmed.to_string(), run_config.clone());
            self.spawn_playlist_expansion(
                placeholder_id,
                run_id,
                trimmed.to_string(),
                run_config,
                runtime,
                cx,
            );
        } else {
            run_config.no_playlist = true;
            self.download_queue.enqueue(trimmed.to_string(), run_config);
            self.pump_download_queue(cx);
        }
        cx.notify();
        true
    }

    fn spawn_playlist_expansion(
        &mut self,
        placeholder_id: u64,
        run_id: u64,
        raw_url: String,
        run_config: DownloadConfig,
        runtime: BundledRuntime,
        cx: &mut Context<Self>,
    ) {
        let (tx, rx) = mpsc::channel::<PlaylistExpansionEvent>();
        let handle = start_playlist_expansion(runtime, raw_url, run_config, tx);
        if !self
            .download_queue
            .attach_cancel_handle(placeholder_id, run_id, handle)
        {
            return;
        }

        cx.spawn(async move |this, cx| {
            let mut finished = false;
            while !finished {
                let mut batch = Vec::new();
                let mut disconnected = false;
                loop {
                    match rx.try_recv() {
                        Ok(ev) => batch.push(ev),
                        Err(mpsc::TryRecvError::Empty) => break,
                        Err(mpsc::TryRecvError::Disconnected) => {
                            disconnected = true;
                            break;
                        }
                    }
                }

                if !batch.is_empty() || disconnected {
                    let update_res = this.update(cx, |app, cx| {
                        for ev in batch {
                            match ev {
                                PlaylistExpansionEvent::Progress {
                                    found,
                                    playlist_title,
                                } => {
                                    if !app.download_queue.update_playlist_expansion_progress(
                                        placeholder_id,
                                        run_id,
                                        found,
                                        playlist_title,
                                    ) {
                                        finished = true;
                                        break;
                                    }
                                }
                                PlaylistExpansionEvent::Log(line) => {
                                    if !app.download_queue.push_item_log(
                                        placeholder_id,
                                        run_id,
                                        line,
                                    ) {
                                        finished = true;
                                        break;
                                    }
                                }
                                PlaylistExpansionEvent::Finished(Ok(resolved)) => {
                                    let added = app.download_queue.replace_playlist_expansion(
                                        placeholder_id,
                                        run_id,
                                        resolved.entries,
                                    );
                                    if !added.is_empty() {
                                        app.pump_download_queue(cx);
                                    }
                                    finished = true;
                                }
                                PlaylistExpansionEvent::Finished(Err(err)) => {
                                    app.download_queue.fail_playlist_expansion(
                                        placeholder_id,
                                        run_id,
                                        err,
                                    );
                                    finished = true;
                                }
                            }
                        }

                        if disconnected && !finished {
                            app.download_queue.fail_playlist_expansion(
                                placeholder_id,
                                run_id,
                                "No se pudo leer la playlist.".to_string(),
                            );
                            finished = true;
                        }
                        cx.notify();
                    });
                    if update_res.is_err() {
                        break;
                    }
                }

                if !finished {
                    cx.background_executor()
                        .timer(Duration::from_millis(25))
                        .await;
                }
            }
        })
        .detach();
    }

    fn pump_download_queue(&mut self, cx: &mut Context<Self>) {
        if self.update_status == UpdateStatus::Updating {
            return;
        }
        let runtime = match &self.runtime {
            RuntimeStatus::Ready(runtime) => runtime.clone(),
            _ => return,
        };
        let max_concurrent = self.config.effective_max_concurrent_downloads();
        let next_ids = self.download_queue.next_ids_to_start(max_concurrent);
        for item_id in next_ids {
            self.start_queue_item(item_id, runtime.clone(), cx);
        }
    }

    fn start_queue_item(
        &mut self,
        item_id: u64,
        runtime: BundledRuntime,
        cx: &mut Context<Self>,
    ) {
        let Some((run_id, raw_url, run_config)) = self.download_queue.begin_item(item_id) else {
            return;
        };

        let (tx, rx) = mpsc::channel::<DownloadEvent>();
        let handle = start_download(runtime, raw_url, run_config, tx);
        if !self.download_queue.attach_cancel_handle(item_id, run_id, handle) {
            return;
        }

        cx.spawn(async move |this, cx| {
            let mut finished = false;
            while !finished {
                let mut batch = Vec::new();
                let mut disconnected = false;
                loop {
                    match rx.try_recv() {
                        Ok(ev) => batch.push(ev),
                        Err(mpsc::TryRecvError::Empty) => break,
                        Err(mpsc::TryRecvError::Disconnected) => {
                            disconnected = true;
                            break;
                        }
                    }
                }

                if !batch.is_empty() || disconnected {
                    let update_res = this.update(cx, |app, cx| {
                        let mut any_file_saved = false;
                        let mut finished_with_files = false;

                        for ev in batch {
                            let outcome = app.download_queue.apply_event(item_id, run_id, ev);
                            if outcome.ignored {
                                finished = true;
                                break;
                            }
                            if let Some(path) = outcome.saved_file {
                                std::thread::spawn(move || {
                                    register_managed_download(&path);
                                });
                                any_file_saved = true;
                            }
                            if outcome.finished {
                                finished = true;
                                finished_with_files |= outcome.finished_with_files;
                            }
                        }

                        if disconnected && !finished {
                            app.download_queue.mark_disconnected(item_id, run_id);
                            finished = true;
                        }

                        if finished {
                            app.pump_download_queue(cx);
                        }
                        if finished_with_files
                            || (any_file_saved && app.active_view == ActiveView::Downloads)
                        {
                            app.reload_downloads_async(false, cx);
                        }
                        cx.notify();
                    });
                    if update_res.is_err() {
                        break;
                    }
                }

                if !finished {
                    cx.background_executor()
                        .timer(Duration::from_millis(25))
                        .await;
                }
            }
        })
        .detach();
    }

    fn cancel_queue_item(&mut self, item_id: u64, cx: &mut Context<Self>) {
        if let Some(handle) = self.download_queue.cancel_item(item_id) {
            std::thread::spawn(move || handle.cancel());
        }
        self.pump_download_queue(cx);
        cx.notify();
    }

    fn cancel_all_queue_items(&mut self, cx: &mut Context<Self>) {
        let handles = self.download_queue.cancel_all();
        if !handles.is_empty() {
            std::thread::spawn(move || {
                for handle in handles {
                    handle.cancel();
                }
            });
        }
        cx.notify();
    }

    fn retry_queue_item(&mut self, item_id: u64, cx: &mut Context<Self>) {
        if self.update_status == UpdateStatus::Updating {
            self.set_input_feedback(
                "Esperá a que termine la actualización antes de reintentar.",
                cx,
            );
            return;
        }
        let is_expansion = self
            .download_queue
            .get(item_id)
            .is_some_and(|i| i.is_playlist_expansion);
        if is_expansion {
            let RuntimeStatus::Ready(runtime) = &self.runtime else {
                return;
            };
            let runtime = runtime.clone();
            if let Some((run_id, url, cfg)) = self.download_queue.restart_playlist_expansion(item_id)
            {
                self.input_feedback = None;
                self.spawn_playlist_expansion(item_id, run_id, url, cfg, runtime, cx);
                cx.notify();
            }
            return;
        }
        if self.download_queue.retry_item(item_id) {
            self.input_feedback = None;
            self.pump_download_queue(cx);
            cx.notify();
        }
    }

    fn open_queue_item(&mut self, item_id: u64, cx: &mut Context<Self>) {
        let Some(item) = self.download_queue.get(item_id) else {
            return;
        };
        if item.saved_files.len() == 1 && item.saved_files[0].exists() {
            open_downloaded_file(&item.saved_files[0]);
        } else {
            let dir = item.config.effective_output_dir();
            let _ = std::fs::create_dir_all(&dir);
            open_path_in_os(&dir, true);
        }
        let _ = cx;
    }

    fn remove_queue_item(&mut self, item_id: u64, cx: &mut Context<Self>) {
        if let Some(handle) = self.download_queue.remove_item(item_id) {
            std::thread::spawn(move || handle.cancel());
            self.pump_download_queue(cx);
        }
        cx.notify();
    }

    fn clear_finished_queue_items(&mut self, cx: &mut Context<Self>) {
        if self.download_queue.clear_finished() > 0 {
            cx.notify();
        }
    }

    fn toggle_queue_item_logs(&mut self, item_id: u64, cx: &mut Context<Self>) {
        if self.download_queue.toggle_item_logs(item_id) {
            cx.notify();
        }
    }

    fn copy_queue_item_logs(&mut self, item_id: u64, cx: &mut Context<Self>) {
        let Some(item) = self.download_queue.get_mut(item_id) else {
            return;
        };
        if item.logs.is_empty() {
            return;
        }
        cx.write_to_clipboard(ClipboardItem::new_string(item.logs.join("\n")));
        item.logs_copied = true;
        cx.notify();

        cx.spawn(async move |this, cx| {
            cx.background_executor()
                .timer(Duration::from_secs(2))
                .await;
            let _ = this.update(cx, |app, cx| {
                if let Some(item) = app.download_queue.get_mut(item_id) {
                    item.logs_copied = false;
                    cx.notify();
                }
            });
        })
        .detach();
    }

    fn shutdown_background_tasks(&mut self) {
        for handle in self.download_queue.cancel_all() {
            handle.cancel();
        }
        if let Some(handle) = self.update_cancel_handle.take() {
            handle.cancel();
        }
        if let Some(trim) = self.trim_modal.as_mut() {
            trim.preview_play_seq = trim.preview_play_seq.wrapping_add(1);
            if let Some(handle) = trim.preview_handle.take() {
                handle.stop();
            }
            trim.preview_playhead_secs = None;
        }
        if let Some(session) = self.login_session.take() {
            session.close();
        }
    }

    fn trigger_update(&mut self, cx: &mut Context<Self>) {
        if self.download_queue.has_in_flight() || self.update_status == UpdateStatus::Updating {
            return;
        }

        let runtime = match &self.runtime {
            RuntimeStatus::Ready(runtime) => runtime.clone(),
            _ => return,
        };

        self.update_available_modal = None;
        self.update_modal_dismissed = true;
        self.update_run_id = self.update_run_id.wrapping_add(1);
        let run_id = self.update_run_id;
        self.update_status = UpdateStatus::Updating;
        self.logs.clear();
        self.show_logs = false;
        self.logs_copied = false;

        let (tx, rx) = mpsc::channel::<UpdateEvent>();
        let handle = start_update(runtime, tx);
        self.update_cancel_handle = Some(handle);
        cx.notify();

        cx.spawn(async move |this, cx| {
            let mut finished = false;
            while !finished {
                let mut batch = Vec::new();
                let mut disconnected = false;
                loop {
                    match rx.try_recv() {
                        Ok(ev) => batch.push(ev),
                        Err(mpsc::TryRecvError::Empty) => break,
                        Err(mpsc::TryRecvError::Disconnected) => {
                            disconnected = true;
                            break;
                        }
                    }
                }

                if !batch.is_empty() || disconnected {
                    let update_res = this.update(cx, |app, cx| {
                        if app.update_run_id != run_id {
                            finished = true;
                            return;
                        }
                        for ev in batch {
                            match ev {
                                UpdateEvent::Started => {
                                    app.push_log("Buscando actualizaciones...".to_string());
                                }
                                UpdateEvent::Log(line) => {
                                    app.push_log(line);
                                }
                                UpdateEvent::Finished {
                                    success,
                                    message,
                                    app_restart_required,
                                    manual_release_url,
                                } => {
                                    app.update_status = if success {
                                        UpdateStatus::Success {
                                            message,
                                            restart_required: app_restart_required,
                                            manual_url: manual_release_url,
                                        }
                                    } else {
                                        UpdateStatus::Error {
                                            message,
                                            manual_url: manual_release_url,
                                        }
                                    };
                                    app.update_cancel_handle = None;
                                    finished = true;
                                }
                            }
                        }
                        if disconnected && !finished {
                            if app.update_status == UpdateStatus::Updating {
                                app.update_status = UpdateStatus::Error {
                                    message: "La actualización se interrumpió inesperadamente."
                                        .to_string(),
                                    manual_url: None,
                                };
                            }
                            app.update_cancel_handle = None;
                            finished = true;
                        }
                        cx.notify();
                    });
                    if update_res.is_err() {
                        break;
                    }
                }

                if !finished {
                    cx.background_executor()
                        .timer(Duration::from_millis(60))
                        .await;
                }
            }
        })
        .detach();
    }

    fn cancel_update(&mut self, cx: &mut Context<Self>) {
        self.update_run_id = self.update_run_id.wrapping_add(1);
        if let Some(handle) = self.update_cancel_handle.take() {
            std::thread::spawn(move || handle.cancel());
        }
        self.update_status = UpdateStatus::Error {
            message: "Actualización de yt-dlp cancelada.".to_string(),
            manual_url: None,
        };
        cx.notify();
    }

    fn push_log(&mut self, line: String) {
        self.logs.push(crate::ytdlp::redact_sensitive_text(&line));
        self.logs_copied = false;
        if self.logs.len() > 400 {
            let drain_count = self.logs.len() - 400;
            self.logs.drain(0..drain_count);
        }
    }

    fn copy_logs_to_clipboard(&mut self, cx: &mut Context<Self>) {
        if self.logs.is_empty() {
            return;
        }
        cx.write_to_clipboard(ClipboardItem::new_string(self.logs.join("\n")));
        self.logs_copied = true;
        cx.notify();

        cx.spawn(async move |this, cx| {
            cx.background_executor()
                .timer(Duration::from_secs(2))
                .await;
            let _ = this.update(cx, |app, cx| {
                app.logs_copied = false;
                cx.notify();
            });
        })
        .detach();
    }

    fn set_preset_dir(
        &mut self,
        path: Option<std::path::PathBuf>,
        window: &mut Window,
        cx: &mut Context<Self>,
    ) {
        if let Some(p) = path {
            self.sync_inputs_to_config_memory(cx);
            let s = p.to_string_lossy().to_string();
            self.config.output_dir = s.clone();
            self.persist_config();
            self.output_dir_input.update(cx, |input, cx| {
                input.set_value(s, window, cx);
            });
            cx.notify();
        }
    }

    fn choose_download_dir(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        let receiver = cx.prompt_for_paths(PathPromptOptions {
            files: false,
            directories: true,
            multiple: false,
            prompt: Some("Elegir carpeta de descargas".into()),
        });

        cx.spawn_in(window, async move |this, cx| {
            if let Ok(Ok(Some(paths))) = receiver.await
                && let Some(selected_dir) = paths.into_iter().next()
            {
                let _ = this.update_in(cx, |app, window, cx| {
                    app.set_preset_dir(Some(selected_dir), window, cx);
                });
            }
        })
        .detach();
    }

    fn start_login_assistant(&mut self, url: &'static str, cx: &mut Context<Self>) {
        self.login_capture_seq = self.login_capture_seq.wrapping_add(1);
        if let Some(prev) = self.login_session.take() {
            std::thread::spawn(move || prev.close());
        }
        self.login_capturing = false;
        match crate::cookies::start_login_browser(url) {
            Ok(session) => {
                self.login_session = Some(Arc::new(session));
                self.login_status = None;
            }
            Err(err) => {
                self.login_status = Some((true, format!("{err}")));
            }
        }
        cx.notify();
    }

    fn capture_login_session(&mut self, cx: &mut Context<Self>) {
        if self.login_capturing {
            return;
        }
        let Some(session) = self.login_session.clone() else {
            return;
        };

        self.login_capture_seq = self.login_capture_seq.wrapping_add(1);
        let capture_seq = self.login_capture_seq;
        self.login_capturing = true;
        self.login_status = None;
        cx.notify();

        Self::spawn_oneshot(
            60,
            move || {
                crate::cookies::capture_cookies_from_session(&session)
                    .map_err(|e| format!("{e}"))
            },
            move |app, res, cx| {
                if app.login_capture_seq != capture_seq {
                    return;
                }
                app.login_capturing = false;
                match res {
                    Ok(path) => {
                        app.sync_inputs_to_config_memory(cx);
                        app.config.cookies_file = path.to_string_lossy().to_string();
                        app.persist_config();
                        app.login_session = None;
                        app.login_status =
                            Some((false, "Sesión guardada correctamente.".to_string()));
                    }
                    Err(err) => {
                        app.login_status = Some((true, err));
                    }
                }
                cx.notify();
            },
            move |app, cx| {
                if app.login_capture_seq == capture_seq {
                    app.login_capturing = false;
                    cx.notify();
                }
            },
            cx,
        );
    }

    fn cancel_login_session(&mut self, cx: &mut Context<Self>) {
        self.login_capture_seq = self.login_capture_seq.wrapping_add(1);
        if let Some(session) = self.login_session.take() {
            std::thread::spawn(move || session.close());
        }
        self.login_capturing = false;
        self.login_status = None;
        cx.notify();
    }

    fn choose_cookies_file(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        let receiver = cx.prompt_for_paths(PathPromptOptions {
            files: true,
            directories: false,
            multiple: false,
            prompt: Some("Elegir archivo cookies.txt".into()),
        });

        cx.spawn_in(window, async move |this, cx| {
            if let Ok(Ok(Some(paths))) = receiver.await
                && let Some(selected_file) = paths.into_iter().next()
            {
                let _ = this.update_in(cx, |app, _, cx| {
                    app.sync_inputs_to_config_memory(cx);
                    app.config.cookies_file = selected_file.to_string_lossy().to_string();
                    app.persist_config();
                    app.login_status = Some((
                        false,
                        "Archivo de cookies cargado correctamente.".to_string(),
                    ));
                    cx.notify();
                });
            }
        })
        .detach();
    }

    fn clear_saved_cookies(&mut self, cx: &mut Context<Self>) {
        self.login_capture_seq = self.login_capture_seq.wrapping_add(1);
        let prev_session = self.login_session.take();
        std::thread::spawn(move || {
            if let Some(session) = prev_session {
                session.close();
            }
            crate::cookies::clear_managed_session();
        });
        self.login_capturing = false;
        self.sync_inputs_to_config_memory(cx);
        self.config.cookies_file.clear();
        self.persist_config();
        self.login_status = None;
        cx.notify();
    }

    fn clear_url_input(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        self.url_input.update(cx, |input, cx| {
            input.set_value(String::new(), window, cx);
        });
        cx.notify();
    }

    fn paste_url_from_clipboard(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        if let Some(item) = cx.read_from_clipboard()
            && let Some(text) = item.text()
        {
            let cleaned = text.trim().to_string();
            self.clipboard_tracker.mark_handled_url(&cleaned);
            self.url_input.update(cx, |input, cx| {
                input.set_value(cleaned, window, cx);
            });
            cx.notify();
        }
    }

    fn check_clipboard_suggestion(&mut self, cx: &mut Context<Self>) {
        if !self.config.auto_detect_clipboard {
            if self.clipboard_tracker.pending().is_some() {
                self.clipboard_tracker.clear_pending();
                cx.notify();
            }
            return;
        }
        if let Some(item) = cx.read_from_clipboard()
            && let Some(text) = item.text()
        {
            let current = self.url_input.read(cx).value().to_string();
            self.clipboard_tracker.evaluate(&text, &current);
            cx.notify();
        }
    }

    fn accept_clipboard_suggestion(&mut self, _window: &mut Window, cx: &mut Context<Self>) {
        let Some(url) = self.clipboard_tracker.accept() else {
            return;
        };
        self.sync_inputs_to_config(cx);
        let _ = self.enqueue_url(url, cx);
    }

    fn dismiss_clipboard_suggestion(&mut self, cx: &mut Context<Self>) {
        self.clipboard_tracker.dismiss();
        cx.notify();
    }

    fn active_format_summary(&self) -> String {
        match self.config.mode {
            DownloadMode::AudioOnly => self.config.audio_format.label().to_string(),
            DownloadMode::VideoAndAudio | DownloadMode::VideoOnly => format!(
                "{} · {}",
                self.config.quality.label(),
                self.config.video_container.label()
            ),
        }
    }

    fn active_dir_name(&self, cx: &App) -> String {
        let dir_raw = self.output_dir_input.read(cx).value().to_string();
        Path::new(dir_raw.trim())
            .file_name()
            .and_then(|n| n.to_str())
            .filter(|s| !s.is_empty())
            .unwrap_or("Descargas")
            .to_string()
    }

    fn render_sidebar_item(
        &self,
        id: &'static str,
        icon_bytes: &'static [u8],
        label: &'static str,
        active: bool,
        target: ActiveView,
        cx: &mut Context<Self>,
    ) -> impl IntoElement {
        div()
            .id(id)
            .w(px(72.0))
            .py_2p5()
            .rounded_xl()
            .flex()
            .flex_col()
            .items_center()
            .justify_center()
            .gap_1()
            .cursor_pointer()
            .bg(if active { rgb(0xf2f2f2) } else { rgba(0x00000000) })
            .hover(|s| {
                if active {
                    s.bg(rgb(0xffffff))
                } else {
                    s.bg(rgb(0x202020))
                }
            })
            .on_click(cx.listener(move |this, _, _, cx| {
                this.switch_view(target, cx);
            }))
            .child(svg_icon(
                icon_bytes,
                19.0,
                if active { rgb(0x0a0a0a) } else { rgb(0xb0b0b0) },
            ))
            .child(
                div()
                    .text_xs()
                    .font_weight(if active {
                        FontWeight::MEDIUM
                    } else {
                        FontWeight::NORMAL
                    })
                    .text_color(if active { rgb(0x0a0a0a) } else { rgb(0x8e8e8e) })
                    .child(label),
            )
    }

    fn render_sidebar(&self, cx: &mut Context<Self>) -> impl IntoElement {
        div()
            .w(px(86.0))
            .h_full()
            .flex_shrink_0()
            .bg(rgb(0x141414))
            .border_r_1()
            .border_color(rgb(0x1e1e1e))
            .py_3()
            .flex()
            .flex_col()
            .items_center()
            .justify_between()
            .child(
                // Top brand mark + primary action
                div()
                    .flex()
                    .flex_col()
                    .items_center()
                    .gap_2p5()
                    .child(
                        div()
                            .id("brand-home")
                            .w(px(64.0))
                            .h(px(40.0))
                            .flex()
                            .items_center()
                            .justify_center()
                            .cursor_pointer()
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.switch_view(ActiveView::Save, cx);
                            }))
                            .child(img(self.app_icon.clone()).size(px(34.0))),
                    )
                    .child(self.render_sidebar_item(
                        "nav-save",
                        ICON_DOWNLOAD_TRAY,
                        "Descargar",
                        self.active_view == ActiveView::Save,
                        ActiveView::Save,
                        cx,
                    ))
                    .child(self.render_sidebar_item(
                        "nav-downloads",
                        ICON_DOWNLOADS,
                        "Descargas",
                        self.active_view == ActiveView::Downloads,
                        ActiveView::Downloads,
                        cx,
                    )),
            )
            .child(
                // Bottom utility items
                div()
                    .flex()
                    .flex_col()
                    .items_center()
                    .gap_1()
                    .child(self.render_sidebar_item(
                        "nav-settings",
                        ICON_SETTINGS,
                        "Ajustes",
                        self.active_view == ActiveView::Settings,
                        ActiveView::Settings,
                        cx,
                    ))
                    .child(self.render_sidebar_item(
                        "nav-updates",
                        ICON_SPARKLES,
                        "Actualizar",
                        self.active_view == ActiveView::Updates,
                        ActiveView::Updates,
                        cx,
                    ))
                    .child(self.render_sidebar_item(
                        "nav-about",
                        ICON_INFO,
                        "Acerca de",
                        self.active_view == ActiveView::About,
                        ActiveView::About,
                        cx,
                    )),
            )
    }

    fn render_platform_badge(&self, raw_url: &str) -> Option<Div> {
        let trimmed = raw_url.trim();
        if trimmed.is_empty() {
            return None;
        }

        let platform = DetectedPlatform::detect(trimmed);
        let (dot_color, text_color) = match platform {
            DetectedPlatform::YouTube => (0xff5c6c, 0xd8d8d8),
            DetectedPlatform::Twitter => (0x4cb8ff, 0xd8d8d8),
            DetectedPlatform::Instagram => (0xf472b6, 0xd8d8d8),
            DetectedPlatform::Other => (0x9ca3af, 0xb8b8b8),
            DetectedPlatform::Invalid => (0xf59e0b, 0xf5b942),
        };

        Some(
            div()
                .flex()
                .items_center()
                .gap_1p5()
                .px_2p5()
                .py_1()
                .rounded_full()
                .bg(rgb(0x141414))
                .border_1()
                .border_color(rgb(0x262626))
                .text_xs()
                .text_color(rgb(text_color))
                .child(div().w_1p5().h_1p5().rounded_full().bg(rgb(dot_color)))
                .child(platform.label()),
        )
    }

    fn render_toggle_row(
        &self,
        id: &'static str,
        label: &'static str,
        checked: bool,
        on_toggle: impl Fn(&mut Self, &mut Context<Self>) + 'static,
        cx: &mut Context<Self>,
    ) -> impl IntoElement {
        div()
            .id(id)
            .flex()
            .items_center()
            .gap_2p5()
            .px_3()
            .py_2()
            .rounded_lg()
            .cursor_pointer()
            .bg(if checked { rgb(0x1e1e1e) } else { rgb(0x121212) })
            .border_1()
            .border_color(if checked { rgb(0x4a4a4a) } else { rgb(0x242424) })
            .hover(|s| s.bg(rgb(0x222222)))
            .on_click(cx.listener(move |this, _, _, cx| {
                this.sync_inputs_to_config_memory(cx);
                on_toggle(this, cx);
                this.persist_config();
                cx.notify();
            }))
            .child(
                div()
                    .w_4()
                    .h_4()
                    .rounded_sm()
                    .flex()
                    .items_center()
                    .justify_center()
                    .bg(if checked { rgb(0xf2f2f2) } else { rgb(0x1b1b1b) })
                    .border_1()
                    .border_color(if checked { rgb(0xf2f2f2) } else { rgb(0x3a3a3a) })
                    .text_xs()
                    .font_weight(FontWeight::BOLD)
                    .text_color(rgb(0x0a0a0a))
                    .child(if checked { "✓" } else { "" }),
            )
            .child(div().text_sm().text_color(rgb(0xe0e0e0)).child(label))
    }

    fn render_logs_drawer(&self, cx: &mut Context<Self>) -> Option<Div> {
        if self.logs.is_empty() {
            return None;
        }

        let log_count = self.logs.len();
        let logs_copied = self.logs_copied;
        let recent_logs: Vec<String> = self.logs.iter().rev().take(60).rev().cloned().collect();

        Some(
            div()
                .w_full()
                .flex()
                .flex_col()
                .gap_2()
                .p_3()
                .rounded_xl()
                .bg(rgb(0x111111))
                .border_1()
                .border_color(rgb(0x242424))
                .child(
                    div()
                        .flex()
                        .items_center()
                        .justify_between()
                        .gap_2()
                        .child(
                            pill_action_btn(
                                "toggle-logs",
                                if self.show_logs {
                                    format!("Ocultar registro ({log_count}) ▲")
                                } else {
                                    format!("Ver registro ({log_count}) ▼")
                                },
                                false,
                            )
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.show_logs = !this.show_logs;
                                cx.notify();
                            })),
                        )
                        .child(
                            div()
                                .flex()
                                .items_center()
                                .gap_1p5()
                                .child(
                                    pill_action_btn(
                                        "copy-logs",
                                        if logs_copied {
                                            "Copiado ✓".to_string()
                                        } else {
                                            "Copiar registro".to_string()
                                        },
                                        logs_copied,
                                    )
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.copy_logs_to_clipboard(cx);
                                    })),
                                )
                                .when(self.show_logs, |row| {
                                    row.child(
                                        pill_action_btn(
                                            "clear-logs",
                                            "Limpiar".to_string(),
                                            false,
                                        )
                                        .on_click(cx.listener(|this, _, _, cx| {
                                            this.logs.clear();
                                            this.show_logs = false;
                                            this.logs_copied = false;
                                            cx.notify();
                                        })),
                                    )
                                }),
                        ),
                )
                .when(self.show_logs, |card| {
                    card.child(
                        div()
                            .max_h(px(180.0))
                            .id("logs-scroll")
                            .overflow_y_scroll()
                            .flex()
                            .flex_col()
                            .gap_0p5()
                            .p_2p5()
                            .rounded_lg()
                            .bg(rgb(0x070707))
                            .border_1()
                            .border_color(rgb(0x1f1f1f))
                            .font_family(MONO_FONT)
                            .text_xs()
                            .text_color(rgb(0x9a9a9a))
                            .children(recent_logs.into_iter().map(|line| div().child(line))),
                    )
                }),
        )
    }

    fn render_save_view(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let current_url = self.url_input.read(cx).value().to_string();
        let has_url = !current_url.trim().is_empty();
        let has_active_downloads = self.download_queue.has_active();
        let has_queue_items = !self.download_queue.is_empty();
        let is_updating = self.update_status == UpdateStatus::Updating;
        let is_youtube = DetectedPlatform::detect(&current_url) == DetectedPlatform::YouTube;
        let format_summary = self.active_format_summary();
        let dir_name = self.active_dir_name(cx);

        // Top row: centered `+ servicios compatibles` pill + top-right circular downloads folder button
        let top_bar = div()
            .w_full()
            .flex()
            .items_center()
            .justify_between()
            .px_5()
            .pt_4()
            .pb_2()
            .child(div().w(px(34.0)))
            .child(
                div()
                    .id("supported-services-btn")
                    .flex()
                    .items_center()
                    .gap_2()
                    .px_3()
                    .py_1()
                    .rounded_full()
                    .cursor_pointer()
                    .hover(|s| s.bg(rgb(0x161616)))
                    .on_click(cx.listener(|this, _, _, cx| {
                        this.show_services = !this.show_services;
                        cx.notify();
                    }))
                    .child(
                        div()
                            .w(px(18.0))
                            .h(px(18.0))
                            .rounded_full()
                            .bg(rgb(0x222222))
                            .flex()
                            .items_center()
                            .justify_center()
                            .child(svg_icon(
                                if self.show_services { ICON_X } else { ICON_PLUS },
                                11.0,
                                rgb(0xcfcfcf),
                            )),
                    )
                    .child(
                        div()
                            .font_family(MONO_FONT)
                            .text_xs()
                            .text_color(rgb(0xcfcfcf))
                            .child("Servicios compatibles"),
                    ),
            )
            .child(
                div()
                    .id("open-downloads-dir-btn")
                    .w(px(34.0))
                    .h(px(34.0))
                    .rounded_full()
                    .bg(rgb(0x181818))
                    .border_1()
                    .border_color(if has_active_downloads {
                        rgb(0x525252)
                    } else {
                        rgb(0x242424)
                    })
                    .flex()
                    .items_center()
                    .justify_center()
                    .cursor_pointer()
                    .hover(|s| s.bg(rgb(0x242424)))
                    .on_click(cx.listener(|this, _, _, cx| {
                        this.open_downloads_folder(cx);
                    }))
                    .child(svg_icon(ICON_FOLDER, 16.0, rgb(0xd0d0d0))),
            );

        let services_panel = self.show_services.then(|| {
            div()
                .w_full()
                .max_w(px(440.0))
                .mx_auto()
                .px_4()
                .py_3()
                .rounded_xl()
                .bg(rgb(0x121212))
                .border_1()
                .border_color(rgb(0x262626))
                .flex()
                .flex_col()
                .gap_2()
                .child(
                    div()
                        .flex()
                        .items_center()
                        .justify_center()
                        .flex_wrap()
                        .gap_2()
                        .child(service_chip("YouTube", 0xff5c6c))
                        .child(service_chip("Twitter", 0x4cb8ff))
                        .child(service_chip("Instagram", 0xf472b6)),
                )
                .child(
                    div()
                        .text_xs()
                        .text_center()
                        .text_color(rgb(0x7a7a7a))
                        .child("Pegá el enlace directo y se detecta automáticamente."),
                )
        });

        // Segmented mode selector matching the reference: auto | audio | sin audio
        let mode_switcher = div()
            .flex()
            .items_center()
            .rounded_xl()
            .bg(rgb(0x191919))
            .border_1()
            .border_color(rgb(0x262626))
            .overflow_hidden()
            .children(DownloadMode::ALL.iter().copied().map(|mode| {
                let (icon, accent) = match mode {
                    DownloadMode::VideoAndAudio => (ICON_SPARKLES, 0xf5b942),
                    DownloadMode::AudioOnly => (ICON_MUSIC, 0xb084f5),
                    DownloadMode::VideoOnly => (ICON_VOLUME_X, 0xe06c75),
                };
                let label = mode.label();
                let selected = self.config.mode == mode;
                div()
                    .id(SharedString::from(format!("mode-{mode:?}")))
                    .flex()
                    .items_center()
                    .gap_1p5()
                    .px_3p5()
                    .py_2()
                    .rounded_xl()
                    .cursor_pointer()
                    .bg(if selected {
                        rgb(0xf2f2f2)
                    } else {
                        rgba(0x00000000)
                    })
                    .hover(|s| {
                        if selected {
                            s.bg(rgb(0xffffff))
                        } else {
                            s.bg(rgb(0x242424))
                        }
                    })
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.sync_inputs_to_config_memory(cx);
                        this.config.mode = mode;
                        this.persist_config();
                        cx.notify();
                    }))
                    .child(svg_icon(icon, 14.0, rgb(accent)))
                    .child(
                        div()
                            .font_family(MONO_FONT)
                            .text_xs()
                            .font_weight(if selected {
                                FontWeight::SEMIBOLD
                            } else {
                                FontWeight::NORMAL
                            })
                            .text_color(if selected { rgb(0x0a0a0a) } else { rgb(0xb8b8b8) })
                            .child(label),
                    )
            }));

        // Right-aligned paste button matching the screenshot
        let paste_button = div()
            .id("paste-btn")
            .flex()
            .items_center()
            .gap_1p5()
            .px_3p5()
            .py_2()
            .rounded_xl()
            .cursor_pointer()
            .bg(rgb(0x191919))
            .border_1()
            .border_color(rgb(0x262626))
            .hover(|s| s.bg(rgb(0x252525)))
            .on_click(cx.listener(|this, _, window, cx| {
                this.paste_url_from_clipboard(window, cx);
            }))
            .child(svg_icon(ICON_CLIPBOARD, 14.0, rgb(0xd4a373)))
            .child(
                div()
                    .font_family(MONO_FONT)
                    .text_xs()
                    .text_color(rgb(0xd4d4d4))
                    .child("Pegar"),
            );

        // Clean URL input pill with clear button on left and enqueue button on right (never blocks new links)
        let url_pill = div()
            .w_full()
            .h(px(46.0))
            .pl_2()
            .pr_2p5()
            .rounded_xl()
            .bg(rgb(0x050505))
            .border_1()
            .border_color(if has_url {
                rgb(0xe5e5e5)
            } else {
                rgb(0xb8b8b8)
            })
            .flex()
            .items_center()
            .gap_1p5()
            .child(
                div()
                    .id("clear-url-btn")
                    .w(px(28.0))
                    .h(px(28.0))
                    .rounded_lg()
                    .flex()
                    .items_center()
                    .justify_center()
                    .when(has_url, |el| {
                        el.cursor_pointer()
                            .hover(|s| s.bg(rgb(0x1f1f1f)))
                            .on_click(cx.listener(|this, _, window, cx| {
                                this.clear_url_input(window, cx);
                            }))
                    })
                    .child(svg_icon(
                        ICON_X,
                        14.0,
                        if has_url {
                            rgb(0xcfcfcf)
                        } else {
                            rgb(0x4a4a4a)
                        },
                    )),
            )
            .child(
                div()
                    .flex_1()
                    .font_family(MONO_FONT)
                    .child(Input::new(&self.url_input).appearance(false)),
            )
            .child(
                div()
                    .id("download-inline-btn")
                    .w(px(30.0))
                    .h(px(30.0))
                    .rounded_lg()
                    .bg(if has_url && !is_updating {
                        rgb(0xf2f2f2)
                    } else {
                        rgb(0x1a1a1a)
                    })
                    .flex()
                    .items_center()
                    .justify_center()
                    .cursor_pointer()
                    .hover(|s| {
                        if has_url && !is_updating {
                            s.bg(rgb(0xffffff))
                        } else {
                            s.bg(rgb(0x262626))
                        }
                    })
                    .on_click(cx.listener(|this, _, window, cx| {
                        if this.update_status != UpdateStatus::Updating {
                            this.trigger_download(Some(window), cx);
                        }
                    }))
                    .child(svg_icon(
                        ICON_CHEVRONS_RIGHT,
                        15.0,
                        if has_url && !is_updating {
                            rgb(0x0a0a0a)
                        } else {
                            rgb(0x707070)
                        },
                    )),
            );

        let runtime_footer_text = match &self.runtime {
            RuntimeStatus::Preparing => ("Iniciando...", 0xf5b942),
            RuntimeStatus::Ready(_) => ("Listo", 0x4ade80),
            RuntimeStatus::Failed(_) => ("Error de inicio", 0xf87171),
        };

        let clipboard_banner = self.clipboard_tracker.pending().map(|(suggested_url, platform)| {
            let platform_color = match platform {
                DetectedPlatform::YouTube => 0xff5a5f,
                DetectedPlatform::Twitter => 0x60a5fa,
                DetectedPlatform::Instagram => 0xe879f9,
                DetectedPlatform::Other => 0x4ade80,
                DetectedPlatform::Invalid => 0x8a8a8a,
            };
            let platform_label = if platform == DetectedPlatform::Other {
                "GIF"
            } else {
                platform.label()
            };
            let preview_url = if suggested_url.chars().count() > 54 {
                let truncated: String = suggested_url.chars().take(54).collect();
                format!("{truncated}…")
            } else {
                suggested_url.to_string()
            };

            div()
                .w_full()
                .px_3()
                .py_2()
                .rounded_xl()
                .bg(rgb(0x141414))
                .border_1()
                .border_color(rgb(0x2c2c2c))
                .flex()
                .items_center()
                .justify_between()
                .gap_3()
                .child(
                    div()
                        .flex_1()
                        .min_w_0()
                        .flex()
                        .flex_col()
                        .gap_0p5()
                        .child(
                            div()
                                .flex()
                                .items_center()
                                .gap_1p5()
                                .child(
                                    div()
                                        .w(px(7.0))
                                        .h(px(7.0))
                                        .rounded_full()
                                        .bg(rgb(platform_color)),
                                )
                                .child(
                                    div()
                                        .font_family(MONO_FONT)
                                        .text_xs()
                                        .font_weight(FontWeight::SEMIBOLD)
                                        .text_color(rgb(0xf2f2f2))
                                        .child(format!("¿Descargar este link de {platform_label}?")),
                                ),
                        )
                        .child(
                            div()
                                .font_family(MONO_FONT)
                                .text_xs()
                                .text_color(rgb(0x8e8e8e))
                                .truncate()
                                .child(preview_url),
                        ),
                )
                .child(
                    div()
                        .flex_shrink_0()
                        .flex()
                        .items_center()
                        .gap_1p5()
                        .child(
                            div()
                                .id("clipboard-accept-btn")
                                .px_3()
                                .py_1p5()
                                .rounded_lg()
                                .cursor_pointer()
                                .bg(rgb(0xf2f2f2))
                                .hover(|s| s.bg(rgb(0xffffff)))
                                .font_family(MONO_FONT)
                                .text_xs()
                                .font_weight(FontWeight::SEMIBOLD)
                                .text_color(rgb(0x0a0a0a))
                                .on_click(cx.listener(|this, _, window, cx| {
                                    this.accept_clipboard_suggestion(window, cx);
                                }))
                                .child(if has_active_downloads {
                                    "Encolar"
                                } else {
                                    "Descargar"
                                }),
                        )
                        .child(
                            div()
                                .id("clipboard-dismiss-btn")
                                .w(px(28.0))
                                .h(px(28.0))
                                .rounded_lg()
                                .cursor_pointer()
                                .bg(rgb(0x1f1f1f))
                                .border_1()
                                .border_color(rgb(0x2e2e2e))
                                .hover(|s| s.bg(rgb(0x2a2a2a)))
                                .flex()
                                .items_center()
                                .justify_center()
                                .on_click(cx.listener(|this, _, _, cx| {
                                    this.dismiss_clipboard_suggestion(cx);
                                }))
                                .child(svg_icon(ICON_X, 13.0, rgb(0xb8b8b8))),
                        ),
                )
        });

        let input_feedback_banner = self.input_feedback.as_ref().map(|msg| {
            div()
                .w_full()
                .px_3()
                .py_2()
                .rounded_xl()
                .bg(rgb(0x241013))
                .border_1()
                .border_color(rgb(0x5c2028))
                .flex()
                .items_center()
                .justify_between()
                .gap_2()
                .child(
                    div()
                        .flex_1()
                        .min_w_0()
                        .text_xs()
                        .text_color(rgb(0xffa4ad))
                        .child(msg.clone()),
                )
                .child(
                    div()
                        .id("dismiss-input-feedback-btn")
                        .w(px(24.0))
                        .h(px(24.0))
                        .rounded_md()
                        .cursor_pointer()
                        .hover(|s| s.bg(rgb(0x3a181e)))
                        .flex()
                        .items_center()
                        .justify_center()
                        .on_click(cx.listener(|this, _, _, cx| {
                            this.dismiss_input_feedback(cx);
                        }))
                        .child(svg_icon(ICON_X, 12.0, rgb(0xffa4ad))),
                )
        });

        let inline_queue_panel = has_queue_items.then(|| self.render_inline_download_queue(cx));

        // Main Save canvas: top bar, centered input (or top-anchored when queue has items), inline queue below input, subtle bottom footer
        div()
            .size_full()
            .flex()
            .flex_col()
            .justify_between()
            .child(
                div()
                    .flex()
                    .flex_col()
                    .gap_2()
                    .child(top_bar)
                    .children(services_panel),
            )
            .child(
                div()
                    .id("save-center-scroll")
                    .flex_1()
                    .min_w_0()
                    .overflow_y_scroll()
                    .px_6()
                    .flex()
                    .flex_col()
                    .items_center()
                    .when(!has_queue_items, |el| el.justify_center())
                    .when(has_queue_items, |el| el.pt_5().pb_6())
                    .child(
                        div()
                            .w_full()
                            .max_w(px(620.0))
                            .flex()
                            .flex_col()
                            .gap_3()
                            .children(clipboard_banner)
                            .child(url_pill)
                            .child(
                                div()
                                    .w_full()
                                    .flex()
                                    .items_center()
                                    .justify_between()
                                    .gap_2()
                                    .child(div().flex_shrink_0().child(mode_switcher))
                                    .child(
                                        div()
                                            .flex_1()
                                            .flex()
                                            .items_center()
                                            .justify_center()
                                            .gap_2p5()
                                            .when(has_url, |mid| {
                                                mid.children(
                                                    self.render_platform_badge(&current_url),
                                                )
                                                .when(is_youtube, |row| {
                                                    let dedicated_playlist =
                                                        is_dedicated_youtube_playlist_url(
                                                            &current_url,
                                                        );
                                                    let checked = self.download_youtube_playlist
                                                        || dedicated_playlist;
                                                    row.child(
                                                        div()
                                                            .id("opt-yt-playlist")
                                                            .flex()
                                                            .items_center()
                                                            .gap_1p5()
                                                            .when(!dedicated_playlist, |el| {
                                                                el.cursor_pointer().on_click(
                                                                    cx.listener(|this, _, _, cx| {
                                                                        this.download_youtube_playlist =
                                                                            !this.download_youtube_playlist;
                                                                        cx.notify();
                                                                    }),
                                                                )
                                                            })
                                                            .child(
                                                                div()
                                                                    .w(px(14.0))
                                                                    .h(px(14.0))
                                                                    .rounded(px(4.0))
                                                                    .flex()
                                                                    .items_center()
                                                                    .justify_center()
                                                                    .bg(if checked {
                                                                        rgb(0xf2f2f2)
                                                                    } else {
                                                                        rgba(0x00000000)
                                                                    })
                                                                    .border_1()
                                                                    .border_color(if checked {
                                                                        rgb(0xf2f2f2)
                                                                    } else {
                                                                        rgb(0x4a4a4a)
                                                                    })
                                                                    .text_xs()
                                                                    .font_weight(FontWeight::BOLD)
                                                                    .text_color(rgb(0x0a0a0a))
                                                                    .child(if checked {
                                                                        "✓"
                                                                    } else {
                                                                        ""
                                                                    }),
                                                            )
                                                            .child(
                                                                div()
                                                                    .font_family(MONO_FONT)
                                                                    .text_xs()
                                                                    .text_color(if checked {
                                                                        rgb(0xe5e5e5)
                                                                    } else {
                                                                        rgb(0x9a9a9a)
                                                                    })
                                                                    .child("Playlist"),
                                                            ),
                                                    )
                                                })
                                            }),
                                    )
                                    .child(div().flex_shrink_0().child(paste_button)),
                            )
                            .children(input_feedback_banner)
                            .children(inline_queue_panel),
                    ),
            )
            .child(
                // Minimal bottom center footer matching the screenshot's proportions
                div()
                    .w_full()
                    .px_5()
                    .pb_3()
                    .pt_2()
                    .flex()
                    .items_center()
                    .justify_center()
                    .gap_2()
                    .font_family(MONO_FONT)
                    .text_xs()
                    .text_color(rgb(0x6e6e6e))
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap_1p5()
                            .child(
                                div()
                                    .w_1p5()
                                    .h_1p5()
                                    .rounded_full()
                                    .bg(rgb(runtime_footer_text.1)),
                            )
                            .child(runtime_footer_text.0),
                    )
                    .child("·")
                    .child(
                        div()
                            .id("footer-settings-link")
                            .cursor_pointer()
                            .hover(|s| s.text_color(rgb(0xb8b8b8)))
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.switch_view(ActiveView::Settings, cx);
                            }))
                            .child(format_summary),
                    )
                    .child("·")
                    .child(
                        div()
                            .id("footer-choose-dir-btn")
                            .flex()
                            .items_center()
                            .gap_1()
                            .px_2()
                            .py_0p5()
                            .rounded_md()
                            .cursor_pointer()
                            .hover(|s| s.bg(rgb(0x161616)).text_color(rgb(0xd4d4d4)))
                            .on_click(cx.listener(|this, _, window, cx| {
                                this.choose_download_dir(window, cx);
                            }))
                            .child(svg_icon(ICON_FOLDER, 12.0, rgb(0x8a8a8a)))
                            .child(dir_name),
                    ),
            )
    }

    fn render_settings_view(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let is_audio_only = self.config.mode == DownloadMode::AudioOnly;

        let tab_bar = div()
            .flex()
            .items_center()
            .gap_1()
            .p_1()
            .rounded_xl()
            .bg(rgb(0x141414))
            .border_1()
            .border_color(rgb(0x242424))
            .children(SettingsTab::ALL.iter().copied().map(|tab| {
                let selected = self.settings_tab == tab;
                div()
                    .id(SharedString::from(format!("settings-tab-{tab:?}")))
                    .px_3()
                    .py_1p5()
                    .rounded_lg()
                    .cursor_pointer()
                    .bg(if selected {
                        rgb(0xf2f2f2)
                    } else {
                        rgba(0x00000000)
                    })
                    .hover(|s| {
                        if selected {
                            s.bg(rgb(0xffffff))
                        } else {
                            s.bg(rgb(0x202020))
                        }
                    })
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.sync_inputs_to_config(cx);
                        this.settings_tab = tab;
                        cx.notify();
                    }))
                    .font_family(MONO_FONT)
                    .text_xs()
                    .font_weight(if selected {
                        FontWeight::SEMIBOLD
                    } else {
                        FontWeight::NORMAL
                    })
                    .text_color(if selected { rgb(0x0a0a0a) } else { rgb(0x9a9a9a) })
                    .child(tab.label())
            }));

        let tab_content = match self.settings_tab {
            SettingsTab::Format => {
                let quality_row = div().flex().flex_wrap().gap_1p5().children(
                    VideoQuality::ALL.iter().copied().map(|q| {
                        let selected = self.config.quality == q;
                        pill_option_btn(
                            SharedString::from(format!("qual-{q:?}")),
                            q.label(),
                            selected,
                        )
                        .on_click(cx.listener(move |this, _, _, cx| {
                            this.sync_inputs_to_config_memory(cx);
                            this.config.quality = q;
                            this.persist_config();
                            cx.notify();
                        }))
                    }),
                );

                let container_row = div().flex().flex_wrap().gap_1p5().children(
                    VideoContainer::ALL.iter().copied().map(|c| {
                        let selected = self.config.video_container == c;
                        pill_option_btn(
                            SharedString::from(format!("cont-{c:?}")),
                            c.label(),
                            selected,
                        )
                        .on_click(cx.listener(move |this, _, _, cx| {
                            this.sync_inputs_to_config_memory(cx);
                            this.config.video_container = c;
                            this.persist_config();
                            cx.notify();
                        }))
                    }),
                );

                let audio_row = div().flex().flex_wrap().gap_1p5().children(
                    AudioFormat::ALL.iter().copied().map(|af| {
                        let selected = self.config.audio_format == af;
                        pill_option_btn(
                            SharedString::from(format!("aud-{af:?}")),
                            af.label(),
                            selected,
                        )
                        .on_click(cx.listener(move |this, _, _, cx| {
                            this.sync_inputs_to_config_memory(cx);
                            this.config.audio_format = af;
                            this.persist_config();
                            cx.notify();
                        }))
                    }),
                );

                div()
                    .flex()
                    .flex_col()
                    .gap_4()
                    .child(
                        section_card()
                            .when(!is_audio_only, |card| {
                                card.child(
                                    div()
                                        .flex()
                                        .flex_col()
                                        .gap_2()
                                        .child(section_label("CALIDAD MÁXIMA"))
                                        .child(quality_row),
                                )
                                .child(
                                    div()
                                        .flex()
                                        .flex_col()
                                        .gap_2()
                                        .pt_1()
                                        .child(section_label("TIPO DE ARCHIVO"))
                                        .child(container_row),
                                )
                            })
                            .when(is_audio_only, |card| {
                                card.child(
                                    div()
                                        .flex()
                                        .flex_col()
                                        .gap_2()
                                        .child(section_label("FORMATO DE AUDIO"))
                                        .child(audio_row),
                                )
                            }),
                    )
                    .child(
                        section_card()
                            .child(section_label("METADATOS Y SUBTÍTULOS"))
                            .child(
                                div()
                                    .flex()
                                    .flex_wrap()
                                    .gap_2()
                                    .child(if supports_thumbnail_embedding(&self.config) {
                                        self.render_toggle_row(
                                            "opt-thumb",
                                            "Incluir portada",
                                            self.config.embed_thumbnail,
                                            |this, _| {
                                                this.config.embed_thumbnail =
                                                    !this.config.embed_thumbnail;
                                            },
                                            cx,
                                        )
                                        .into_any_element()
                                    } else {
                                        div()
                                            .flex()
                                            .items_center()
                                            .px_3()
                                            .py_2()
                                            .rounded_lg()
                                            .bg(rgb(0x111111))
                                            .border_1()
                                            .border_color(rgb(0x222222))
                                            .text_sm()
                                            .text_color(rgb(0x6e6e6e))
                                            .child("Portada no compatible con este formato")
                                            .into_any_element()
                                    })
                                    .child(self.render_toggle_row(
                                        "opt-meta",
                                        "Incluir información del video",
                                        self.config.embed_metadata,
                                        |this, _| {
                                            this.config.embed_metadata =
                                                !this.config.embed_metadata;
                                        },
                                        cx,
                                    ))
                                    .child(self.render_toggle_row(
                                        "opt-subs",
                                        "Descargar subtítulos",
                                        self.config.download_subtitles,
                                        |this, _| {
                                            this.config.download_subtitles =
                                                !this.config.download_subtitles;
                                        },
                                        cx,
                                    ))
                                    .child(self.render_toggle_row(
                                        "opt-embed-subs",
                                        "Incrustar subtítulos en el video",
                                        self.config.embed_subtitles,
                                        |this, _| {
                                            this.config.embed_subtitles =
                                                !this.config.embed_subtitles;
                                        },
                                        cx,
                                    ))
                                    .child(self.render_toggle_row(
                                        "opt-sponsorblock",
                                        "Saltar anuncios integrados",
                                        self.config.sponsorblock_remove,
                                        |this, _| {
                                            this.config.sponsorblock_remove =
                                                !this.config.sponsorblock_remove;
                                        },
                                        cx,
                                    )),
                            )
                            .when(self.config.download_subtitles, |card| {
                                card.child(
                                    div()
                                        .flex()
                                        .flex_col()
                                        .gap_1()
                                        .pt_1()
                                        .child(
                                            div()
                                                .text_xs()
                                                .text_color(rgb(0x888888))
                                                .child("Idiomas de subtítulos"),
                                        )
                                        .child(styled_input_box(&self.subtitle_langs_input)),
                                )
                            }),
                    )
                    .child(
                        section_card()
                            .child(section_label("PORTAPAPELES"))
                            .child(self.render_toggle_row(
                                "opt-auto-clipboard",
                                "Detectar enlaces del portapapeles al enfocar la ventana",
                                self.config.auto_detect_clipboard,
                                |this, _| {
                                    this.config.auto_detect_clipboard =
                                        !this.config.auto_detect_clipboard;
                                    if !this.config.auto_detect_clipboard {
                                        this.clipboard_tracker.clear_pending();
                                    }
                                },
                                cx,
                            ))
                            .child(
                                div()
                                    .text_xs()
                                    .text_color(rgb(0x7c7c7c))
                                    .child("Lee el portapapeles y sugiere enlaces compatibles"),
                            ),
                    )
            }
            SettingsTab::Destination => {
                let tpl_raw = self.output_template_input.read(cx).value().to_string();
                let tpl_effective = if tpl_raw.trim().is_empty() {
                    "%(title)s [%(id)s].%(ext)s"
                } else {
                    tpl_raw.trim()
                };
                let sample_ext = match self.config.mode {
                    DownloadMode::AudioOnly => self.config.audio_format.ytdlp_value(),
                    DownloadMode::VideoAndAudio | DownloadMode::VideoOnly => {
                        self.config.video_container.ext().unwrap_or("mp4")
                    }
                };
                let preview_name = tpl_effective
                    .replace("%(title)s", "Mi video")
                    .replace("%(id)s", "abc123")
                    .replace("%(ext)s", sample_ext)
                    .replace("%(uploader)s", "Canal")
                    .replace("%(upload_date)s", "20261212");

                let legend_items: [(&'static str, &'static str); 4] = [
                    ("%(title)s", "Título del video o publicación"),
                    ("%(id)s", "Identificador único del enlace"),
                    ("%(ext)s", "Extensión del archivo (ej. mp4, mp3)"),
                    ("%(uploader)s", "Nombre del canal o autor (opcional)"),
                ];

                let auto_delete_row = div().flex().flex_wrap().gap_1p5().children(
                    AutoDeleteAfter::ALL.iter().copied().map(|period| {
                        let selected = self.config.auto_delete_after == period;
                        pill_option_btn(
                            SharedString::from(format!("auto-delete-{period:?}")),
                            period.label(),
                            selected,
                        )
                        .on_click(cx.listener(move |this, _, _, cx| {
                            this.sync_inputs_to_config(cx);
                            if period == this.config.auto_delete_after {
                                cx.notify();
                                return;
                            }
                            if period == AutoDeleteAfter::Never {
                                this.config.auto_delete_after = period;
                                this.persist_config();
                                this.pending_auto_delete_confirm = None;
                                this.pending_auto_delete_preview_count = 0;
                                cx.notify();
                            } else {
                                let dir = this.config.effective_output_dir();
                                let preview_count = period.max_age_secs().map_or(0, |max_age| {
                                    count_expired_managed_downloads_in_dir(&dir, max_age)
                                });
                                this.pending_auto_delete_preview_count = preview_count;
                                this.pending_auto_delete_confirm = Some(period);
                                cx.notify();
                            }
                        }))
                    }),
                );

                div()
                    .flex()
                    .flex_col()
                    .gap_4()
                    .child(
                        section_card()
                            .child(section_label("CARPETA DE DESTINO"))
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_2()
                                    .child(
                                        div()
                                            .flex_1()
                                            .child(styled_input_box(&self.output_dir_input)),
                                    )
                                    .child(
                                        div()
                                            .id("choose-dir-btn")
                                            .flex()
                                            .items_center()
                                            .gap_1p5()
                                            .px_3()
                                            .py_2()
                                            .rounded_lg()
                                            .cursor_pointer()
                                            .bg(rgb(0xf2f2f2))
                                            .hover(|s| s.bg(rgb(0xffffff)))
                                            .text_xs()
                                            .font_weight(FontWeight::SEMIBOLD)
                                            .text_color(rgb(0x0a0a0a))
                                            .on_click(cx.listener(|this, _, window, cx| {
                                                this.choose_download_dir(window, cx);
                                            }))
                                            .child(svg_icon(ICON_FOLDER, 14.0, rgb(0x0a0a0a)))
                                            .child("Elegir carpeta"),
                                    ),
                            )
                            .child(
                                div()
                                    .flex()
                                    .flex_col()
                                    .gap_2()
                                    .pt_2()
                                    .child(section_label("NOMBRE DEL ARCHIVO"))
                                    .child(styled_input_box(&self.output_template_input))
                                    .child(
                                        div()
                                            .flex()
                                            .flex_col()
                                            .gap_1p5()
                                            .p_3()
                                            .rounded_lg()
                                            .bg(rgb(0x0a0a0a))
                                            .border_1()
                                            .border_color(rgb(0x202020))
                                            .child(
                                                div()
                                                    .flex()
                                                    .items_center()
                                                    .gap_1p5()
                                                    .text_xs()
                                                    .child(
                                                        div()
                                                            .text_color(rgb(0x7c7c7c))
                                                            .child("Ejemplo:"),
                                                    )
                                                    .child(
                                                        div()
                                                            .font_family(MONO_FONT)
                                                            .text_color(rgb(0xe5e5e5))
                                                            .child(preview_name),
                                                    ),
                                            )
                                            .child(
                                                div()
                                                    .pt_1p5()
                                                    .border_t_1()
                                                    .border_color(rgb(0x1b1b1b))
                                                    .flex()
                                                    .flex_col()
                                                    .gap_1()
                                                    .children(legend_items.into_iter().map(
                                                        |(token, desc)| {
                                                            div()
                                                                .flex()
                                                                .items_center()
                                                                .gap_2()
                                                                .text_xs()
                                                                .child(
                                                                    div()
                                                                        .w(px(110.0))
                                                                        .font_family(MONO_FONT)
                                                                        .text_color(rgb(0xc8c8c8))
                                                                        .child(token),
                                                                )
                                                                .child(
                                                                    div()
                                                                        .text_color(rgb(0x888888))
                                                                        .child(desc),
                                                                )
                                                        },
                                                    )),
                                            ),
                                    ),
                            ),
                    )
                    .child(
                        section_card()
                            .child(section_label("LIMPIEZA AUTOMÁTICA"))
                            .child(auto_delete_row)
                            .child(
                                div()
                                    .text_xs()
                                    .text_color(rgb(0x7c7c7c))
                                    .child("Borra solo los archivos descargados o recortados por Download Any cuando superan el tiempo elegido. Nunca borra archivos personales previos de tu carpeta."),
                            ),
                    )
            }
            SettingsTab::Network => {
                let cookies_row = div().flex().flex_wrap().gap_1p5().children(
                    CookiesBrowser::ALL.iter().copied().map(|browser| {
                        let selected = self.config.cookies_browser == browser;
                        pill_option_btn(
                            SharedString::from(format!("cookie-{browser:?}")),
                            browser.label(),
                            selected,
                        )
                        .on_click(cx.listener(move |this, _, _, cx| {
                            this.sync_inputs_to_config_memory(cx);
                            this.config.cookies_browser = browser;
                            this.persist_config();
                            cx.notify();
                        }))
                    }),
                );

                let login_open = self.login_session.is_some();
                let login_capturing = self.login_capturing;
                let cookies_file_trimmed = self.config.cookies_file.trim().to_string();
                let cookies_file_name = if cookies_file_trimmed.is_empty() {
                    None
                } else {
                    Some(
                        Path::new(&cookies_file_trimmed)
                            .file_name()
                            .and_then(|n| n.to_str())
                            .filter(|s| !s.is_empty())
                            .unwrap_or("cookies.txt")
                            .to_string(),
                    )
                };
                let login_status = self.login_status.clone();

                let login_action_btn = |id: &'static str, label: &'static str| {
                    div()
                        .id(id)
                        .px_3()
                        .py_1p5()
                        .rounded_lg()
                        .cursor_pointer()
                        .bg(rgb(0x1b1b1b))
                        .border_1()
                        .border_color(rgb(0x2a2a2a))
                        .hover(|s| s.bg(rgb(0x242424)))
                        .text_xs()
                        .text_color(rgb(0xdcdcdc))
                        .child(label)
                };

                div()
                    .flex()
                    .flex_col()
                    .gap_4()
                    .child(
                        section_card()
                            .child(section_label("SESIÓN DEL NAVEGADOR"))
                            .child(
                                div()
                                    .text_xs()
                                    .text_color(rgb(0x7c7c7c))
                                    .child("Algunos videos requieren cuenta."),
                            )
                            .child(cookies_row)
                            .child(
                                div()
                                    .flex()
                                    .flex_col()
                                    .gap_2p5()
                                    .pt_3()
                                    .mt_1()
                                    .border_t_1()
                                    .border_color(rgb(0x222222))
                                    .child(section_label("SESIÓN GUARDADA (SIN EXTENSIONES)"))
                                    .child(
                                        div()
                                            .flex()
                                            .flex_wrap()
                                            .items_center()
                                            .gap_1p5()
                                            .child(
                                                login_action_btn("login-youtube", "YouTube")
                                                .on_click(cx.listener(|this, _, _, cx| {
                                                    this.start_login_assistant(
                                                        "https://accounts.google.com/ServiceLogin?service=youtube",
                                                        cx,
                                                    );
                                                })),
                                            )
                                            .child(
                                                login_action_btn("login-twitter", "Twitter")
                                                    .on_click(cx.listener(|this, _, _, cx| {
                                                        this.start_login_assistant(
                                                            "https://x.com/i/flow/login",
                                                            cx,
                                                        );
                                                    })),
                                            )
                                            .child(
                                                login_action_btn("login-instagram", "Instagram")
                                                    .on_click(cx.listener(|this, _, _, cx| {
                                                        this.start_login_assistant(
                                                            "https://www.instagram.com/accounts/login/",
                                                            cx,
                                                        );
                                                    })),
                                            )
                                            .child(
                                                login_action_btn(
                                                    "choose-cookies-file",
                                                    "Elegir cookies.txt",
                                                )
                                                .on_click(cx.listener(|this, _, window, cx| {
                                                    this.choose_cookies_file(window, cx);
                                                })),
                                            ),
                                    )
                                    .when(login_open, |sec| {
                                        sec.child(
                                            div()
                                                .flex()
                                                .items_center()
                                                .justify_between()
                                                .gap_3()
                                                .px_3()
                                                .py_2()
                                                .rounded_lg()
                                                .bg(rgb(0x111822))
                                                .border_1()
                                                .border_color(rgb(0x233852))
                                                .child(
                                                    div()
                                                        .flex_1()
                                                        .text_xs()
                                                        .text_color(rgb(0xcbd5e1))
                                                        .child("Iniciá sesión en la ventana del navegador y después tocá Guardar sesión."),
                                                )
                                                .child(
                                                    div()
                                                        .flex()
                                                        .items_center()
                                                        .gap_1p5()
                                                        .child(
                                                            div()
                                                                .id("save-login-session")
                                                                .px_3()
                                                                .py_1p5()
                                                                .rounded_lg()
                                                                .cursor_pointer()
                                                                .bg(if login_capturing {
                                                                    rgb(0x333333)
                                                                } else {
                                                                    rgb(0xf2f2f2)
                                                                })
                                                                .hover(|s| {
                                                                    if login_capturing {
                                                                        s
                                                                    } else {
                                                                        s.bg(rgb(0xffffff))
                                                                    }
                                                                })
                                                                .text_xs()
                                                                .font_weight(FontWeight::SEMIBOLD)
                                                                .text_color(if login_capturing {
                                                                    rgb(0x888888)
                                                                } else {
                                                                    rgb(0x0a0a0a)
                                                                })
                                                                .on_click(cx.listener(
                                                                    |this, _, _, cx| {
                                                                        this.capture_login_session(
                                                                            cx,
                                                                        );
                                                                    },
                                                                ))
                                                                .child(if login_capturing {
                                                                    "Guardando..."
                                                                } else {
                                                                    "Guardar sesión"
                                                                }),
                                                        )
                                                        .child(
                                                            div()
                                                                .id("cancel-login-session")
                                                                .px_2p5()
                                                                .py_1p5()
                                                                .rounded_lg()
                                                                .cursor_pointer()
                                                                .bg(rgb(0x1a1a1a))
                                                                .border_1()
                                                                .border_color(rgb(0x2e2e2e))
                                                                .hover(|s| s.bg(rgb(0x242424)))
                                                                .text_xs()
                                                                .text_color(rgb(0xb8b8b8))
                                                                .on_click(cx.listener(
                                                                    |this, _, _, cx| {
                                                                        this.cancel_login_session(
                                                                            cx,
                                                                        );
                                                                    },
                                                                ))
                                                                .child("Cancelar"),
                                                        ),
                                                ),
                                        )
                                    })
                                    .when_some(cookies_file_name, |sec, file_name| {
                                        sec.child(
                                            div()
                                                .flex()
                                                .items_center()
                                                .justify_between()
                                                .gap_2()
                                                .px_3()
                                                .py_1p5()
                                                .rounded_lg()
                                                .bg(rgb(0x0e1f16))
                                                .border_1()
                                                .border_color(rgb(0x1d4d34))
                                                .child(
                                                    div()
                                                        .flex()
                                                        .items_center()
                                                        .gap_2()
                                                        .text_xs()
                                                        .child(
                                                            div()
                                                                .font_weight(FontWeight::MEDIUM)
                                                                .text_color(rgb(0x6ee7a8))
                                                                .child("Sesión guardada ✓"),
                                                        )
                                                        .child(
                                                            div()
                                                                .font_family(MONO_FONT)
                                                                .text_color(rgb(0x9ca3af))
                                                                .child(file_name),
                                                        ),
                                                )
                                                .child(
                                                    div()
                                                        .id("clear-cookies-file")
                                                        .px_2p5()
                                                        .py_1()
                                                        .rounded_md()
                                                        .cursor_pointer()
                                                        .bg(rgb(0x181818))
                                                        .border_1()
                                                        .border_color(rgb(0x2c2c2c))
                                                        .hover(|s| s.bg(rgb(0x262626)))
                                                        .text_xs()
                                                        .text_color(rgb(0xd4d4d4))
                                                        .on_click(cx.listener(|this, _, _, cx| {
                                                            this.clear_saved_cookies(cx);
                                                        }))
                                                        .child("Borrar sesión"),
                                                ),
                                        )
                                    })
                                    .when_some(login_status, |sec, (is_err, msg)| {
                                        sec.child(
                                            div()
                                                .text_xs()
                                                .text_color(if is_err {
                                                    rgb(0xff8c97)
                                                } else {
                                                    rgb(0x6ee7a8)
                                                })
                                                .child(msg),
                                        )
                                    }),
                            ),
                    )
                    .child(
                        section_card()
                            .child(section_label("COLA DE DESCARGAS"))
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .justify_between()
                                    .gap_3()
                                    .child(
                                        div()
                                            .flex_1()
                                            .flex()
                                            .flex_col()
                                            .gap_0p5()
                                            .child(
                                                div()
                                                    .text_sm()
                                                    .text_color(rgb(0xe2e2e2))
                                                    .child("Descargas simultáneas"),
                                            )
                                            .child(
                                                div()
                                                    .text_xs()
                                                    .text_color(rgb(0x7c7c7c))
                                                    .child("Máximo de descargas activas al mismo tiempo."),
                                            ),
                                    )
                                    .child(
                                        div().flex().items_center().gap_1p5().children(
                                            (MIN_CONCURRENT_DOWNLOADS..=MAX_CONCURRENT_DOWNLOADS)
                                                .map(|limit| {
                                                    let selected = self
                                                        .config
                                                        .effective_max_concurrent_downloads()
                                                        == limit as usize;
                                                    let label: &'static str = match limit {
                                                        1 => "1",
                                                        2 => "2",
                                                        3 => "3",
                                                        _ => "4",
                                                    };
                                                    pill_option_btn(
                                                        SharedString::from(format!(
                                                            "concurrency-{limit}"
                                                        )),
                                                        label,
                                                        selected,
                                                    )
                                                    .on_click(cx.listener(move |this, _, _, cx| {
                                                        this.sync_inputs_to_config_memory(cx);
                                                        this.config.max_concurrent_downloads =
                                                            limit;
                                                        this.persist_config();
                                                        this.pump_download_queue(cx);
                                                        cx.notify();
                                                    }))
                                                }),
                                        ),
                                    ),
                            ),
                    )
                    .child(
                        section_card()
                            .child(section_label("RED Y OPCIONES PERSONALIZADAS"))
                            .child(
                                div()
                                    .flex()
                                    .gap_3()
                                    .child(
                                        div()
                                            .w(px(210.0))
                                            .flex()
                                            .flex_col()
                                            .gap_1()
                                            .child(
                                                div()
                                                    .text_xs()
                                                    .text_color(rgb(0x888888))
                                                    .child("Límite de velocidad"),
                                            )
                                            .child(styled_input_box(&self.rate_limit_input)),
                                    )
                                    .child(
                                        div()
                                            .flex_1()
                                            .flex()
                                            .flex_col()
                                            .gap_1()
                                            .child(
                                                div()
                                                    .text_xs()
                                                    .text_color(rgb(0x888888))
                                                    .child("Opciones personalizadas"),
                                            )
                                            .child(styled_input_box(&self.extra_args_input)),
                                    ),
                            ),
                    )
            }
        };

        div()
            .id("settings-scroll")
            .size_full()
            .overflow_y_scroll()
            .px_8()
            .py_7()
            .child(
                div()
                    .w_full()
                    .max_w(px(640.0))
                    .mx_auto()
                    .flex()
                    .flex_col()
                    .gap_4()
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .justify_between()
                            .child(
                                div()
                                    .font_family(MONO_FONT)
                                    .text_lg()
                                    .font_weight(FontWeight::BOLD)
                                    .text_color(rgb(0xf2f2f2))
                                    .child("Ajustes"),
                            )
                            .child(tab_bar),
                    )
                    .child(tab_content),
            )
    }

    fn render_updates_view(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let is_running = self.download_queue.has_in_flight();
        let is_updating = self.update_status == UpdateStatus::Updating;
        let is_ready = matches!(self.runtime, RuntimeStatus::Ready(_));
        let can_update = is_ready && !is_running && !is_updating;

        let (restart_required, manual_url) = match &self.update_status {
            UpdateStatus::Success {
                restart_required,
                manual_url,
                ..
            } => (*restart_required, manual_url.clone()),
            UpdateStatus::Error { manual_url, .. } => (false, manual_url.clone()),
            _ => (false, None),
        };

        let banner = match &self.update_status {
            UpdateStatus::Idle => None,
            UpdateStatus::Updating => Some(
                div()
                    .px_3p5()
                    .py_2()
                    .rounded_xl()
                    .bg(rgb(0x161616))
                    .border_1()
                    .border_color(rgb(0x333333))
                    .text_xs()
                    .text_color(rgb(0xd4d4d4))
                    .child("Buscando actualizaciones..."),
            ),
            UpdateStatus::Success { message, .. } => Some(
                div()
                    .px_3p5()
                    .py_2()
                    .rounded_xl()
                    .bg(rgb(0x0e1f16))
                    .border_1()
                    .border_color(rgb(0x1d4d34))
                    .text_xs()
                    .text_color(rgb(0x6ee7a8))
                    .child(message.clone()),
            ),
            UpdateStatus::Error { message, .. } => Some(
                div()
                    .px_3p5()
                    .py_2()
                    .rounded_xl()
                    .bg(rgb(0x241013))
                    .border_1()
                    .border_color(rgb(0x5c2028))
                    .text_xs()
                    .text_color(rgb(0xff8c97))
                    .child(message.clone()),
            ),
        };

        div()
            .id("updates-scroll")
            .size_full()
            .overflow_y_scroll()
            .px_8()
            .py_7()
            .child(
                div()
                    .w_full()
                    .max_w(px(560.0))
                    .mx_auto()
                    .flex()
                    .flex_col()
                    .gap_4()
                    .child(
                        div()
                            .font_family(MONO_FONT)
                            .text_lg()
                            .font_weight(FontWeight::BOLD)
                            .text_color(rgb(0xf2f2f2))
                            .child("Actualizar"),
                    )
                    .child(
                        section_card()
                            .child(
                                div()
                                    .text_sm()
                                    .text_color(rgb(0xd4d4d4))
                                    .child("Mantené al día Download Any y el motor interno para asegurar compatibilidad con YouTube, Twitter e Instagram."),
                            )
                            .child(
                                div()
                                    .flex()
                                    .flex_wrap()
                                    .items_center()
                                    .gap_2()
                                    .pt_1()
                                    .child(
                                        div()
                                            .id("run-update-btn")
                                            .px_4()
                                            .py_2()
                                            .rounded_xl()
                                            .font_family(MONO_FONT)
                                            .text_xs()
                                            .font_weight(FontWeight::SEMIBOLD)
                                            .bg(if can_update {
                                                rgb(0xf2f2f2)
                                            } else {
                                                rgb(0x222222)
                                            })
                                            .text_color(if can_update {
                                                rgb(0x0a0a0a)
                                            } else {
                                                rgb(0x707070)
                                            })
                                            .when(can_update, |b| {
                                                b.cursor_pointer().hover(|s| s.bg(rgb(0xffffff)))
                                            })
                                            .on_click(cx.listener(|this, _, _, cx| {
                                                this.trigger_update(cx);
                                            }))
                                            .child(if is_updating {
                                                "Actualizando..."
                                            } else {
                                                "Buscar actualizaciones"
                                            }),
                                    )
                                    .when(is_updating, |row| {
                                        row.child(
                                            div()
                                                .id("cancel-update-btn")
                                                .px_3p5()
                                                .py_2()
                                                .rounded_xl()
                                                .cursor_pointer()
                                                .bg(rgb(0x181818))
                                                .border_1()
                                                .border_color(rgb(0x2c2c2c))
                                                .hover(|s| s.bg(rgb(0x242424)))
                                                .font_family(MONO_FONT)
                                                .text_xs()
                                                .text_color(rgb(0xd4d4d4))
                                                .on_click(cx.listener(|this, _, _, cx| {
                                                    this.cancel_update(cx);
                                                }))
                                                .child("Cancelar"),
                                        )
                                    })
                                    .when(restart_required, |row| {
                                        row.child(
                                            div()
                                                .id("restart-app-btn")
                                                .px_4()
                                                .py_2()
                                                .rounded_xl()
                                                .cursor_pointer()
                                                .font_family(MONO_FONT)
                                                .text_xs()
                                                .font_weight(FontWeight::SEMIBOLD)
                                                .bg(rgb(0xf2f2f2))
                                                .hover(|s| s.bg(rgb(0xffffff)))
                                                .text_color(rgb(0x0a0a0a))
                                                .on_click(cx.listener(|this, _, _, cx| {
                                                    this.shutdown_background_tasks();
                                                    match crate::updater::restart_current_app() {
                                                        Ok(()) => cx.quit(),
                                                        Err(err) => {
                                                            this.push_log(format!(
                                                                "Error al reiniciar la aplicación: {err:#}"
                                                            ));
                                                            this.update_status = UpdateStatus::Error {
                                                                message: "No se pudo reiniciar automáticamente. Cerrá y abrí la aplicación manualmente.".to_string(),
                                                                manual_url: None,
                                                            };
                                                            cx.notify();
                                                        }
                                                    }
                                                }))
                                                .child("Reiniciar ahora"),
                                        )
                                    })
                                    .when_some(manual_url, |row, url| {
                                        row.child(
                                            div()
                                                .id("open-release-btn")
                                                .px_3p5()
                                                .py_2()
                                                .rounded_xl()
                                                .cursor_pointer()
                                                .bg(rgb(0x181818))
                                                .border_1()
                                                .border_color(rgb(0x2c2c2c))
                                                .hover(|s| s.bg(rgb(0x242424)))
                                                .font_family(MONO_FONT)
                                                .text_xs()
                                                .text_color(rgb(0xd4d4d4))
                                                .on_click(cx.listener(move |this, _, _, cx| {
                                                    match crate::updater::validate_github_release_url(
                                                        &url,
                                                    ) {
                                                        Ok(valid_url) => {
                                                            cx.open_url(valid_url);
                                                        }
                                                        Err(err) => {
                                                            this.push_log(format!(
                                                                "Se bloqueó la apertura de una URL de actualización no confiable: {err}"
                                                            ));
                                                            this.update_status =
                                                                UpdateStatus::Error {
                                                                    message: "No se pudo abrir el enlace de descarga porque la URL no pertenece al repositorio oficial de Download Any en GitHub.".to_string(),
                                                                    manual_url: None,
                                                                };
                                                            cx.notify();
                                                        }
                                                    }
                                                }))
                                                .child("Abrir descarga en GitHub ↗"),
                                        )
                                    }),
                            )
                            .children(banner),
                    )
                    .when(
                        matches!(self.update_status, UpdateStatus::Error { .. }),
                        |col| col.children(self.render_logs_drawer(cx)),
                    ),
            )
    }

    fn render_downloads_view(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let total_count = self.downloads.len();
        let feedback = self.downloads_feedback.clone();

        let cards: Vec<AnyElement> = self
            .downloads
            .iter()
            .enumerate()
            .map(|(idx, item)| {
                let is_renaming = self.renaming_path.as_ref() == Some(&item.path);
                let is_confirming_delete = self.confirm_delete_path.as_ref() == Some(&item.path);

                let ext_label = item
                    .path
                    .extension()
                    .and_then(|e| e.to_str())
                    .filter(|s| !s.is_empty())
                    .map(|s| s.to_ascii_uppercase());

                let mut subtitle_parts = vec![format_file_size(item.size_bytes)];
                if let Some(ext) = ext_label {
                    subtitle_parts.push(ext);
                }
                let subtitle = subtitle_parts.join(" · ");

                let card = div()
                    .w_full()
                    .p_3p5()
                    .rounded_xl()
                    .bg(rgb(0x111111))
                    .border_1()
                    .border_color(rgb(0x222222));

                if is_renaming {
                    card.child(
                        div()
                            .w_full()
                            .flex()
                            .items_center()
                            .gap_2()
                            .child(div().flex_1().min_w_0().child(styled_input_box(&self.rename_input)))
                            .child(
                                div()
                                    .id(("dl-save-rename", idx))
                                    .flex_shrink_0()
                                    .px_3()
                                    .py_1p5()
                                    .rounded_lg()
                                    .cursor_pointer()
                                    .bg(rgb(0xf2f2f2))
                                    .hover(|s| s.bg(rgb(0xffffff)))
                                    .text_xs()
                                    .font_weight(FontWeight::SEMIBOLD)
                                    .text_color(rgb(0x0a0a0a))
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.commit_rename(cx);
                                    }))
                                    .child("Guardar"),
                            )
                            .child(
                                div()
                                    .id(("dl-cancel-rename", idx))
                                    .flex_shrink_0()
                                    .px_3()
                                    .py_1p5()
                                    .rounded_lg()
                                    .cursor_pointer()
                                    .bg(rgb(0x181818))
                                    .border_1()
                                    .border_color(rgb(0x2c2c2c))
                                    .hover(|s| s.bg(rgb(0x242424)))
                                    .text_xs()
                                    .text_color(rgb(0xd4d4d4))
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.cancel_rename(cx);
                                    }))
                                    .child("Cancelar"),
                            ),
                    )
                    .into_any_element()
                } else {
                    let open_path = item.path.clone();
                    let trim_path = item.path.clone();
                    let trim_name = item.file_name.clone();
                    let rename_path = item.path.clone();
                    let rename_name = item.file_name.clone();
                    let delete_path = item.path.clone();
                    let confirm_path = item.path.clone();
                    let thumb = self.download_thumbs.get(&item.path).cloned();
                    let is_audio = item
                        .path
                        .extension()
                        .and_then(|e| e.to_str())
                        .is_some_and(|ext| {
                            matches!(
                                ext.to_ascii_lowercase().as_str(),
                                "mp3" | "m4a" | "opus" | "flac" | "wav"
                            )
                        });
                    let thumb_box = div()
                        .flex_shrink_0()
                        .w(px(76.0))
                        .h(px(46.0))
                        .rounded_lg()
                        .overflow_hidden()
                        .bg(rgb(0x181818))
                        .border_1()
                        .border_color(rgb(0x262626))
                        .flex()
                        .items_center()
                        .justify_center()
                        .child(if let Some(thumb_img) = thumb {
                            img(thumb_img)
                                .w(px(76.0))
                                .h(px(46.0))
                                .object_fit(ObjectFit::Cover)
                                .into_any_element()
                        } else {
                            svg_icon(
                                if is_audio { ICON_MUSIC } else { ICON_DOWNLOADS },
                                18.0,
                                rgb(0x6e6e6e),
                            )
                            .into_any_element()
                        });

                    card.child(
                        div()
                            .w_full()
                            .flex()
                            .items_center()
                            .justify_between()
                            .gap_3()
                            .child(thumb_box)
                            .child(
                                div()
                                    .flex_1()
                                    .min_w_0()
                                    .overflow_hidden()
                                    .flex()
                                    .flex_col()
                                    .gap_0p5()
                                    .child(
                                        div()
                                            .text_sm()
                                            .font_weight(FontWeight::MEDIUM)
                                            .text_color(rgb(0xf2f2f2))
                                            .truncate()
                                            .child(item.file_name.clone()),
                                    )
                                    .child(
                                        div()
                                            .font_family(MONO_FONT)
                                            .text_xs()
                                            .text_color(rgb(0x8a8a8a))
                                            .child(subtitle),
                                    ),
                            )
                            .child(if is_confirming_delete {
                                div()
                                    .flex_shrink_0()
                                    .flex()
                                    .items_center()
                                    .gap_1p5()
                                    .child(
                                        div()
                                            .id(("dl-confirm-delete", idx))
                                            .px_2p5()
                                            .py_1()
                                            .rounded_lg()
                                            .cursor_pointer()
                                            .bg(rgb(0x3a1518))
                                            .border_1()
                                            .border_color(rgb(0x7f1d1d))
                                            .hover(|s| s.bg(rgb(0x4c1a1e)))
                                            .text_xs()
                                            .font_weight(FontWeight::SEMIBOLD)
                                            .text_color(rgb(0xfca5a5))
                                            .on_click(cx.listener(move |this, _, _, cx| {
                                                this.confirm_delete(confirm_path.clone(), cx);
                                            }))
                                            .child("Confirmar"),
                                    )
                                    .child(
                                        div()
                                            .id(("dl-cancel-delete", idx))
                                            .px_2p5()
                                            .py_1()
                                            .rounded_lg()
                                            .cursor_pointer()
                                            .bg(rgb(0x181818))
                                            .border_1()
                                            .border_color(rgb(0x282828))
                                            .hover(|s| s.bg(rgb(0x262626)))
                                            .text_xs()
                                            .text_color(rgb(0xd4d4d4))
                                            .on_click(cx.listener(|this, _, _, cx| {
                                                this.confirm_delete_path = None;
                                                cx.notify();
                                            }))
                                            .child("Cancelar"),
                                    )
                            } else {
                                div()
                                    .flex_shrink_0()
                                    .flex()
                                    .items_center()
                                    .gap_1p5()
                                    .child(
                                        div()
                                            .id(("dl-open", idx))
                                            .px_2p5()
                                            .py_1()
                                            .rounded_lg()
                                            .cursor_pointer()
                                            .bg(rgb(0x181818))
                                            .border_1()
                                            .border_color(rgb(0x282828))
                                            .hover(|s| s.bg(rgb(0x262626)))
                                            .text_xs()
                                            .text_color(rgb(0xe5e5e5))
                                            .on_click(cx.listener(move |_, _, _, _| {
                                                open_downloaded_file(&open_path);
                                            }))
                                            .child("Abrir"),
                                    )
                                    .when(!is_audio, |row| {
                                        row.child(
                                            div()
                                                .id(("dl-trim", idx))
                                                .px_2p5()
                                                .py_1()
                                                .rounded_lg()
                                                .cursor_pointer()
                                                .bg(rgb(0x181818))
                                                .border_1()
                                                .border_color(rgb(0x282828))
                                                .hover(|s| s.bg(rgb(0x262626)))
                                                .text_xs()
                                                .text_color(rgb(0xe5e5e5))
                                                .on_click(cx.listener(move |this, _, _, cx| {
                                                    this.begin_trim_video(
                                                        trim_path.clone(),
                                                        trim_name.clone(),
                                                        cx,
                                                    );
                                                }))
                                                .child("Recortar"),
                                        )
                                    })
                                    .child(
                                        div()
                                            .id(("dl-rename", idx))
                                            .px_2p5()
                                            .py_1()
                                            .rounded_lg()
                                            .cursor_pointer()
                                            .bg(rgb(0x181818))
                                            .border_1()
                                            .border_color(rgb(0x282828))
                                            .hover(|s| s.bg(rgb(0x262626)))
                                            .text_xs()
                                            .text_color(rgb(0xd4d4d4))
                                            .on_click(cx.listener(move |this, _, window, cx| {
                                                this.begin_rename(
                                                    rename_path.clone(),
                                                    rename_name.clone(),
                                                    window,
                                                    cx,
                                                );
                                            }))
                                            .child("Renombrar"),
                                    )
                                    .child(
                                        div()
                                            .id(("dl-delete", idx))
                                            .px_2p5()
                                            .py_1()
                                            .rounded_lg()
                                            .cursor_pointer()
                                            .bg(rgb(0x181818))
                                            .border_1()
                                            .border_color(rgb(0x282828))
                                            .hover(|s| s.bg(rgb(0x2a1517)))
                                            .text_xs()
                                            .text_color(rgb(0xd4d4d4))
                                            .on_click(cx.listener(move |this, _, _, cx| {
                                                this.confirm_delete_path =
                                                    Some(delete_path.clone());
                                                this.renaming_path = None;
                                                cx.notify();
                                            }))
                                            .child("Borrar"),
                                    )
                            }),
                    )
                    .into_any_element()
                }
            })
            .collect();

        div()
            .id("downloads-scroll")
            .size_full()
            .overflow_y_scroll()
            .px_8()
            .py_7()
            .child(
                div()
                    .w_full()
                    .max_w(px(640.0))
                    .mx_auto()
                    .flex()
                    .flex_col()
                    .gap_4()
                    .child(
                        div()
                            .w_full()
                            .flex()
                            .items_center()
                            .justify_between()
                            .gap_3()
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_2p5()
                                    .child(
                                        div()
                                            .font_family(MONO_FONT)
                                            .text_lg()
                                            .font_weight(FontWeight::BOLD)
                                            .text_color(rgb(0xf2f2f2))
                                            .child("Descargas"),
                                    )
                                    .child(
                                        div()
                                            .px_2()
                                            .py_0p5()
                                            .rounded_full()
                                            .bg(rgb(0x181818))
                                            .border_1()
                                            .border_color(rgb(0x282828))
                                            .font_family(MONO_FONT)
                                            .text_xs()
                                            .text_color(rgb(0xa8a8a8))
                                            .child(format!("{total_count}")),
                                    ),
                            )
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_1p5()
                                    .child(
                                        pill_action_btn(
                                            "downloads-open-folder",
                                            "Abrir carpeta".to_string(),
                                            false,
                                        )
                                        .on_click(cx.listener(|this, _, _, cx| {
                                            this.open_downloads_folder(cx);
                                        })),
                                    )
                                    .child(
                                        pill_action_btn(
                                            "downloads-refresh",
                                            "Actualizar".to_string(),
                                            false,
                                        )
                                        .on_click(cx.listener(|this, _, _, cx| {
                                            this.refresh_downloads(cx);
                                        })),
                                    ),
                            ),
                    )
                    .when_some(feedback, |col, (is_ok, msg)| {
                        col.child(
                            div()
                                .w_full()
                                .flex()
                                .items_center()
                                .justify_between()
                                .gap_2()
                                .px_3p5()
                                .py_2p5()
                                .rounded_xl()
                                .bg(if is_ok { rgb(0x0b1f14) } else { rgb(0x231012) })
                                .border_1()
                                .border_color(if is_ok { rgb(0x1e4d32) } else { rgb(0x522126) })
                                .child(
                                    div()
                                        .flex_1()
                                        .text_xs()
                                        .text_color(if is_ok {
                                            rgb(0x86efac)
                                        } else {
                                            rgb(0xfca5a5)
                                        })
                                        .child(msg),
                                )
                                .child(
                                    div()
                                        .id("downloads-dismiss-feedback")
                                        .px_1p5()
                                        .py_0p5()
                                        .rounded_md()
                                        .cursor_pointer()
                                        .hover(|s| s.bg(rgba(0xffffff14)))
                                        .on_click(cx.listener(|this, _, _, cx| {
                                            this.downloads_feedback = None;
                                            cx.notify();
                                        }))
                                        .child(svg_icon(
                                            ICON_X,
                                            13.0,
                                            if is_ok { rgb(0x86efac) } else { rgb(0xfca5a5) },
                                        )),
                                ),
                        )
                    })
                    .child(if cards.is_empty() {
                        section_card()
                            .items_center()
                            .py_8()
                            .gap_1p5()
                            .child(
                                div()
                                    .text_sm()
                                    .font_weight(FontWeight::MEDIUM)
                                    .text_color(rgb(0xe5e5e5))
                                    .child("Todavía no hay descargas registradas."),
                            )
                            .child(
                                div()
                                    .text_xs()
                                    .text_color(rgb(0x8a8a8a))
                                    .child("Los archivos que descargues con Download Any van a aparecer acá."),
                            )
                            .into_any_element()
                    } else {
                        div()
                            .w_full()
                            .flex()
                            .flex_col()
                            .gap_2()
                            .children(cards)
                            .into_any_element()
                    }),
            )
    }

    fn render_about_view(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let credits: [(&'static str, &'static str, &'static str, &'static str); 5] = [
            (
                "credit-ytdlp",
                "yt-dlp",
                "Motor de extracción y descarga multimedia.",
                "https://github.com/yt-dlp/yt-dlp",
            ),
            (
                "credit-ffmpeg",
                "FFmpeg & BtbN",
                "Procesamiento, fusión y conversión de video y audio.",
                "https://github.com/BtbN/FFmpeg-Builds",
            ),
            (
                "credit-qjs",
                "QuickJS (quickjs-ng)",
                "Intérprete JavaScript liviano embebido.",
                "https://github.com/quickjs-ng/quickjs",
            ),
            (
                "credit-gpui",
                "GPUI & gpui-component",
                "Framework de interfaz gráfica nativa en Rust.",
                "https://www.gpui.rs",
            ),
            (
                "credit-cobalt",
                "cobalt",
                "Inspiración para el diseño limpio y minimalista.",
                "https://cobalt.tools",
            ),
        ];

        div()
            .id("about-scroll")
            .size_full()
            .overflow_y_scroll()
            .px_8()
            .py_7()
            .child(
                div()
                    .w_full()
                    .max_w(px(600.0))
                    .mx_auto()
                    .flex()
                    .flex_col()
                    .gap_4()
                    .child(
                        div()
                            .font_family(MONO_FONT)
                            .text_lg()
                            .font_weight(FontWeight::BOLD)
                            .text_color(rgb(0xf2f2f2))
                            .child("Acerca de"),
                    )
                    .child(
                        section_card()
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .justify_between()
                                    .child(
                                        div()
                                            .flex()
                                            .items_center()
                                            .gap_2p5()
                                            .child(img(self.app_icon.clone()).size(px(36.0)))
                                            .child(
                                                div()
                                                    .text_base()
                                                    .font_weight(FontWeight::SEMIBOLD)
                                                    .text_color(rgb(0xf2f2f2))
                                                    .child("Download Any"),
                                            ),
                                    )
                                    .child(
                                        div()
                                            .font_family(MONO_FONT)
                                            .text_xs()
                                            .text_color(rgb(0x7c7c7c))
                                            .child(concat!("v", env!("CARGO_PKG_VERSION"))),
                                    ),
                            )
                            .child(
                                div()
                                    .text_sm()
                                    .text_color(rgb(0xa8a8a8))
                                    .child("Aplicación de escritorio local para guardar videos y audios desde YouTube, Twitter e Instagram."),
                            )
                            .child(
                                div()
                                    .flex()
                                    .flex_wrap()
                                    .items_center()
                                    .gap_2()
                                    .pt_1()
                                    .child(
                                        div()
                                            .id("author-github")
                                            .px_3()
                                            .py_1p5()
                                            .rounded_lg()
                                            .cursor_pointer()
                                            .bg(rgb(0xf2f2f2))
                                            .hover(|s| s.bg(rgb(0xffffff)))
                                            .font_family(MONO_FONT)
                                            .text_xs()
                                            .font_weight(FontWeight::SEMIBOLD)
                                            .text_color(rgb(0x0a0a0a))
                                            .on_click(cx.listener(|_, _, _, cx| {
                                                cx.open_url("https://github.com/Leaandroo");
                                            }))
                                            .child("GitHub · @Leaandroo ↗"),
                                    )
                                    .child(
                                        div()
                                            .id("repo-github")
                                            .px_3()
                                            .py_1p5()
                                            .rounded_lg()
                                            .cursor_pointer()
                                            .bg(rgb(0x181818))
                                            .border_1()
                                            .border_color(rgb(0x2c2c2c))
                                            .hover(|s| s.bg(rgb(0x242424)))
                                            .font_family(MONO_FONT)
                                            .text_xs()
                                            .text_color(rgb(0xd4d4d4))
                                            .on_click(cx.listener(|_, _, _, cx| {
                                                cx.open_url(
                                                    "https://github.com/Leaandroo/download-any",
                                                );
                                            }))
                                            .child("Repositorio ↗"),
                                    ),
                            ),
                    )
                    .child(self.render_diagnostics_card(cx))
                    .child(
                        section_card()
                            .child(section_label("AGRADECIMIENTOS"))
                            .child(
                                div()
                                    .text_xs()
                                    .text_color(rgb(0x8e8e8e))
                                    .child("Gracias a los proyectos de código abierto e inspiraciones que hacen posible esta aplicación:"),
                            )
                            .child(
                                div().flex().flex_col().gap_1p5().children(
                                    credits.into_iter().map(|(id, name, desc, url)| {
                                        div()
                                            .id(id)
                                            .flex()
                                            .items_center()
                                            .justify_between()
                                            .gap_3()
                                            .px_3()
                                            .py_2()
                                            .rounded_lg()
                                            .cursor_pointer()
                                            .bg(rgb(0x161616))
                                            .border_1()
                                            .border_color(rgb(0x242424))
                                            .hover(|s| s.bg(rgb(0x1f1f1f)))
                                            .on_click(cx.listener(move |_, _, _, cx| {
                                                cx.open_url(url);
                                            }))
                                            .child(
                                                div()
                                                    .flex()
                                                    .flex_col()
                                                    .gap_0p5()
                                                    .child(
                                                        div()
                                                            .text_sm()
                                                            .font_weight(FontWeight::MEDIUM)
                                                            .text_color(rgb(0xededed))
                                                            .child(name),
                                                    )
                                                    .child(
                                                        div()
                                                            .text_xs()
                                                            .text_color(rgb(0x8a8a8a))
                                                            .child(desc),
                                                    ),
                                            )
                                            .child(
                                                div()
                                                    .font_family(MONO_FONT)
                                                    .text_xs()
                                                    .text_color(rgb(0x7c7c7c))
                                                    .child("↗"),
                                            )
                                    }),
                                ),
                            ),
                    ),
            )
    }

    fn render_diagnostics_card(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let running = self.diagnostic_running;
        let copied = self.diagnostic_copied;
        let has_report = self.diagnostic_report.is_some();

        section_card()
            .child(section_label("DIAGNÓSTICO DE SALUD"))
            .child(
                div()
                    .text_xs()
                    .text_color(rgb(0x8e8e8e))
                    .child("Verificá binarios embebidos, carpeta de descargas, cookies y conectividad HTTPS en un clic."),
            )
            .child(
                div()
                    .flex()
                    .flex_wrap()
                    .items_center()
                    .gap_2()
                    .pt_0p5()
                    .child(
                        div()
                            .id("run-diagnostics-btn")
                            .px_3()
                            .py_1p5()
                            .rounded_lg()
                            .font_family(MONO_FONT)
                            .text_xs()
                            .font_weight(FontWeight::SEMIBOLD)
                            .when(!running, |el| {
                                el.cursor_pointer()
                                    .bg(rgb(0xf2f2f2))
                                    .hover(|s| s.bg(rgb(0xffffff)))
                                    .text_color(rgb(0x0a0a0a))
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.run_health_diagnostics(cx);
                                    }))
                            })
                            .when(running, |el| {
                                el.bg(rgb(0x222222)).text_color(rgb(0x7c7c7c))
                            })
                            .child(if running {
                                "Analizando..."
                            } else {
                                "Ejecutar diagnóstico"
                            }),
                    )
                    .when(has_report && !running, |row| {
                        row.child(
                            div()
                                .id("copy-diagnostics-report-btn")
                                .px_3()
                                .py_1p5()
                                .rounded_lg()
                                .cursor_pointer()
                                .bg(if copied { rgb(0x162b1c) } else { rgb(0x181818) })
                                .border_1()
                                .border_color(if copied { rgb(0x275736) } else { rgb(0x2c2c2c) })
                                .hover(|s| s.bg(rgb(0x242424)))
                                .font_family(MONO_FONT)
                                .text_xs()
                                .text_color(if copied { rgb(0x86efac) } else { rgb(0xd4d4d4) })
                                .on_click(cx.listener(|this, _, _, cx| {
                                    this.copy_redacted_diagnostic_report(cx);
                                }))
                                .child(if copied {
                                    "¡Reporte copiado!"
                                } else {
                                    "Copiar reporte redactado"
                                }),
                        )
                    }),
            )
            .when_some(self.diagnostic_report.as_ref(), |card, report| {
                card.child(
                    div().flex().flex_col().gap_1p5().pt_1().children(
                        report.checks.iter().map(|check| {
                            let (badge_bg, badge_border, badge_text) = match check.severity {
                                crate::diagnostics::CheckSeverity::Ok => {
                                    (rgb(0x10291a), rgb(0x1e5c35), rgb(0x4ade80))
                                }
                                crate::diagnostics::CheckSeverity::Warning => {
                                    (rgb(0x2b2110), rgb(0x664918), rgb(0xfbbf24))
                                }
                                crate::diagnostics::CheckSeverity::Error => {
                                    (rgb(0x2b1215), rgb(0x6b2129), rgb(0xf87171))
                                }
                            };
                            let detail = check.detail.clone();
                            div()
                                .id(check.id)
                                .flex()
                                .items_start()
                                .justify_between()
                                .gap_3()
                                .px_3()
                                .py_2()
                                .rounded_lg()
                                .bg(rgb(0x161616))
                                .border_1()
                                .border_color(rgb(0x242424))
                                .child(
                                    div()
                                        .flex_1()
                                        .min_w_0()
                                        .flex()
                                        .flex_col()
                                        .gap_0p5()
                                        .child(
                                            div()
                                                .text_xs()
                                                .font_weight(FontWeight::SEMIBOLD)
                                                .text_color(rgb(0xededed))
                                                .child(check.title.clone()),
                                        )
                                        .child(
                                            div()
                                                .text_xs()
                                                .text_color(rgb(0xa3a3a3))
                                                .child(check.summary.clone()),
                                        )
                                        .when_some(detail, |col, d| {
                                            col.child(
                                                div()
                                                    .font_family(MONO_FONT)
                                                    .text_xs()
                                                    .text_color(rgb(0x737373))
                                                    .child(d),
                                            )
                                        }),
                                )
                                .child(
                                    div()
                                        .flex_shrink_0()
                                        .px_2()
                                        .py_0p5()
                                        .rounded_md()
                                        .bg(badge_bg)
                                        .border_1()
                                        .border_color(badge_border)
                                        .font_family(MONO_FONT)
                                        .text_xs()
                                        .font_weight(FontWeight::SEMIBOLD)
                                        .text_color(badge_text)
                                        .child(check.severity.ui_label()),
                                )
                        }),
                    ),
                )
            })
    }
    fn render_trim_modal(&self, trim: &VideoTrimState, cx: &mut Context<Self>) -> impl IntoElement {
        let total = trim.total_secs.max(1.0);
        let start_frac = (trim.start_secs / total).clamp(0.0, 1.0) as f32;
        let end_frac = (trim.end_secs / total).clamp(start_frac as f64, 1.0) as f32;
        let left_x = start_frac * TRIM_USABLE_WIDTH;
        let right_x = TRIM_HANDLE_WIDTH + end_frac * TRIM_USABLE_WIDTH;
        let sel_width = (right_x - left_x + TRIM_HANDLE_WIDTH).max(TRIM_HANDLE_WIDTH * 2.0);
        let selected_dur = (trim.end_secs - trim.start_secs).max(0.0);
        let busy = trim.busy;
        let is_previewing = trim.preview_handle.is_some();
        let is_gif = is_gif_path(&trim.path);
        let range_text = format!(
            "{} → {}",
            crate::trimmer::format_mm_ss(trim.start_secs),
            crate::trimmer::format_mm_ss(trim.end_secs)
        );
        let dur_badge = format!("{selected_dur:.1}s");
        let total_text = format!("Total {}", crate::trimmer::format_mm_ss(total));
        let preview = trim.preview_image.clone();
        let live_frame = trim.preview_live_frame.clone();
        let playhead_x = trim.preview_playhead_secs.map(|pos| {
            let frac = (pos / total).clamp(0.0, 1.0) as f32;
            TRIM_HANDLE_WIDTH + frac * TRIM_USABLE_WIDTH
        });
        let live_time_badge = if is_previewing {
            let elapsed = trim
                .preview_playhead_secs
                .map(|p| (p - trim.start_secs).clamp(0.0, selected_dur))
                .unwrap_or(0.0);
            Some(format!(
                "{} / {}",
                crate::trimmer::format_mm_ss(elapsed),
                crate::trimmer::format_mm_ss(selected_dur)
            ))
        } else {
            None
        };
        let preview_btn_label = if is_previewing {
            "Detener vista previa"
        } else if is_gif || !crate::trimmer::PREVIEW_AUDIO_SUPPORTED {
            "Ver vista previa"
        } else {
            "Ver y escuchar tramo"
        };
        let file_name = trim.file_name.clone();
        let err_msg = trim.error.clone();

        let step_btn = |id: &'static str, label: &'static str| {
            div()
                .id(id)
                .px_2()
                .py_1()
                .rounded_md()
                .bg(rgb(0x181818))
                .border_1()
                .border_color(rgb(0x2a2a2a))
                .cursor_pointer()
                .hover(|s| s.bg(rgb(0x242424)))
                .font_family(MONO_FONT)
                .text_xs()
                .text_color(rgb(0xd4d4d4))
                .child(label)
        };

        div()
            .id("trim-modal-backdrop")
            .absolute()
            .inset_0()
            .bg(rgba(0x000000cc))
            .flex()
            .items_center()
            .justify_center()
            .p_5()
            .on_mouse_move(cx.listener(|this, event: &MouseMoveEvent, _, cx| {
                let release_focus_ts = {
                    let Some(trim) = this.trim_modal.as_mut() else {
                        return;
                    };
                    if trim.busy {
                        return;
                    }
                    let Some(mode) = trim.drag_mode else {
                        return;
                    };
                    if event.pressed_button != Some(MouseButton::Left) {
                        trim.drag_mode = None;
                        Some(match mode {
                            TrimDragMode::Start | TrimDragMode::Window => trim.start_secs,
                            TrimDragMode::End => trim.end_secs,
                        })
                    } else {
                        let dx_px: f32 = f32::from(event.position.x) - trim.drag_origin_x;
                        let delta_secs =
                            (dx_px as f64 / TRIM_USABLE_WIDTH as f64) * trim.total_secs;
                        let min_span = 1.0_f64.min(trim.total_secs);

                        match mode {
                            TrimDragMode::Start => {
                                let max_s = (trim.drag_orig_end - min_span).max(0.0);
                                trim.start_secs =
                                    (trim.drag_orig_start + delta_secs).clamp(0.0, max_s);
                            }
                            TrimDragMode::End => {
                                let min_e = (trim.drag_orig_start + min_span).min(trim.total_secs);
                                trim.end_secs =
                                    (trim.drag_orig_end + delta_secs).clamp(min_e, trim.total_secs);
                            }
                            TrimDragMode::Window => {
                                let span =
                                    (trim.drag_orig_end - trim.drag_orig_start).max(min_span);
                                let max_s = (trim.total_secs - span).max(0.0);
                                let next_s = (trim.drag_orig_start + delta_secs).clamp(0.0, max_s);
                                trim.start_secs = next_s;
                                trim.end_secs = (next_s + span).min(trim.total_secs);
                            }
                        }
                        cx.notify();
                        None
                    }
                };
                if let Some(ts) = release_focus_ts {
                    this.request_trim_preview_frame(ts, cx);
                    cx.notify();
                }
            }))
            .on_mouse_up(
                MouseButton::Left,
                cx.listener(|this, _, _, cx| {
                    let focus_ts = {
                        let Some(trim) = this.trim_modal.as_mut() else {
                            return;
                        };
                        let mode = trim.drag_mode.take();
                        match mode {
                            Some(TrimDragMode::Start) | Some(TrimDragMode::Window) => {
                                Some(trim.start_secs)
                            }
                            Some(TrimDragMode::End) => Some(trim.end_secs),
                            None => None,
                        }
                    };
                    if let Some(ts) = focus_ts {
                        this.request_trim_preview_frame(ts, cx);
                    }
                }),
            )
            .child(
                div()
                    .id("trim-modal-card")
                    .w(px(500.0))
                    .rounded_2xl()
                    .bg(rgb(0x111111))
                    .border_1()
                    .border_color(rgb(0x2a2a2a))
                    .p_5()
                    .flex()
                    .flex_col()
                    .gap_2p5()
                    .on_click(|_, _, cx| {
                        cx.stop_propagation();
                    })
                    .child(
                        div()
                            .w_full()
                            .flex()
                            .items_center()
                            .justify_between()
                            .gap_2()
                            .child(
                                div()
                                    .flex_1()
                                    .min_w_0()
                                    .flex()
                                    .flex_col()
                                    .gap_0p5()
                                    .child(
                                        div()
                                            .font_family(MONO_FONT)
                                            .text_base()
                                            .font_weight(FontWeight::BOLD)
                                            .text_color(rgb(0xf5f5f5))
                                            .child("Recortar video"),
                                    )
                                    .child(
                                        div()
                                            .text_xs()
                                            .text_color(rgb(0x888888))
                                            .truncate()
                                            .child(file_name),
                                    ),
                            )
                            .child(
                                div()
                                    .id("trim-close-x")
                                    .w(px(28.0))
                                    .h(px(28.0))
                                    .rounded_lg()
                                    .flex()
                                    .items_center()
                                    .justify_center()
                                    .when(!busy, |el| {
                                        el.cursor_pointer()
                                            .hover(|s| s.bg(rgb(0x222222)))
                                            .on_click(cx.listener(|this, _, _, cx| {
                                                this.close_trim_modal(cx);
                                            }))
                                    })
                                    .child(svg_icon(ICON_X, 14.0, rgb(0x9a9a9a))),
                            ),
                    )
                    .child(
                        // Frame / live video preview box
                        div()
                            .relative()
                            .w(px(TRIM_BAR_WIDTH))
                            .h(px(crate::trimmer::PREVIEW_HEIGHT as f32))
                            .rounded_xl()
                            .overflow_hidden()
                            .bg(rgb(0x070707))
                            .border_1()
                            .border_color(if is_previewing {
                                rgb(0x285e40)
                            } else {
                                rgb(0x222222)
                            })
                            .flex()
                            .items_center()
                            .justify_center()
                            .child(if let Some(frame_img) = live_frame {
                                img(frame_img)
                                    .w(px(TRIM_BAR_WIDTH))
                                    .h(px(crate::trimmer::PREVIEW_HEIGHT as f32))
                                    .object_fit(ObjectFit::Contain)
                                    .into_any_element()
                            } else if let Some(frame_img) = preview {
                                img(frame_img)
                                    .max_w(px(TRIM_BAR_WIDTH))
                                    .max_h(px(crate::trimmer::PREVIEW_HEIGHT as f32))
                                    .object_fit(ObjectFit::Contain)
                                    .into_any_element()
                            } else {
                                div()
                                    .text_xs()
                                    .text_color(rgb(0x6e6e6e))
                                    .child("Cargando vista previa...")
                                    .into_any_element()
                            })
                            .when_some(live_time_badge, |box_el, badge| {
                                box_el.child(
                                    div()
                                        .absolute()
                                        .bottom_2()
                                        .right_2()
                                        .px_2()
                                        .py_0p5()
                                        .rounded_md()
                                        .bg(rgba(0x0a0a0acc))
                                        .border_1()
                                        .border_color(rgb(0x285e40))
                                        .font_family(MONO_FONT)
                                        .text_xs()
                                        .text_color(rgb(0x6ee7a8))
                                        .child(badge),
                                )
                            }),
                    )
                    .child(
                        // Range readout + total duration
                        div()
                            .w_full()
                            .flex()
                            .items_center()
                            .justify_between()
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_2()
                                    .child(
                                        div()
                                            .font_family(MONO_FONT)
                                            .text_sm()
                                            .font_weight(FontWeight::SEMIBOLD)
                                            .text_color(rgb(0xf2f2f2))
                                            .child(range_text),
                                    )
                                    .child(
                                        div()
                                            .px_2()
                                            .py_0p5()
                                            .rounded_md()
                                            .bg(rgb(0x181818))
                                            .border_1()
                                            .border_color(rgb(0x2a2a2a))
                                            .font_family(MONO_FONT)
                                            .text_xs()
                                            .text_color(rgb(0x6ee7a8))
                                            .child(dur_badge),
                                    ),
                            )
                            .child(
                                div()
                                    .font_family(MONO_FONT)
                                    .text_xs()
                                    .text_color(rgb(0x888888))
                                    .child(total_text),
                            ),
                    )
                    .child(
                        // Interactive dual-handle timeline trimmer
                        div()
                            .relative()
                            .w(px(TRIM_BAR_WIDTH))
                            .h(px(44.0))
                            .flex()
                            .items_center()
                            .child(
                                // Background track
                                div()
                                    .w_full()
                                    .h(px(36.0))
                                    .rounded_lg()
                                    .bg(rgb(0x090909))
                                    .border_1()
                                    .border_color(rgb(0x262626)),
                            )
                            .child(
                                // Active selected window + left/right drag handles
                                div()
                                    .absolute()
                                    .top_0()
                                    .left(px(left_x))
                                    .w(px(sel_width))
                                    .h(px(44.0))
                                    .rounded_lg()
                                    .bg(rgba(0xffffff26))
                                    .border_2()
                                    .border_color(rgb(0xf2f2f2))
                                    .flex()
                                    .flex_row()
                                    .items_center()
                                    .overflow_hidden()
                                    .child(trim_drag_handle(
                                        "trim-handle-start",
                                        TrimDragMode::Start,
                                        cx,
                                    ))
                                    .child(
                                        div()
                                            .id("trim-window-body")
                                            .flex_1()
                                            .h_full()
                                            .cursor_grab()
                                            .on_mouse_down(
                                                MouseButton::Left,
                                                cx.listener(|this, event: &MouseDownEvent, _, cx| {
                                                    this.start_trim_drag(
                                                        TrimDragMode::Window,
                                                        f32::from(event.position.x),
                                                        cx,
                                                    );
                                                }),
                                            ),
                                    )
                                    .child(trim_drag_handle(
                                        "trim-handle-end",
                                        TrimDragMode::End,
                                        cx,
                                    )),
                            )
                            .when_some(playhead_x, |track, px_x| {
                                track.child(
                                    div()
                                        .absolute()
                                        .top_0()
                                        .left(px(px_x))
                                        .w(px(2.0))
                                        .h(px(44.0))
                                        .rounded_full()
                                        .bg(rgb(0x6ee7a8)),
                                )
                            }),
                    )
                    .child(
                        // Precision nudge buttons for Start & End
                        div()
                            .w_full()
                            .flex()
                            .items_center()
                            .justify_between()
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_1()
                                    .child(
                                        div()
                                            .text_xs()
                                            .text_color(rgb(0x7c7c7c))
                                            .pr_1()
                                            .child("Inicio"),
                                    )
                                    .child(step_btn("trim-s-minus", "-1s").on_click(cx.listener(
                                        |this, _, _, cx| {
                                            this.nudge_trim_start(-1.0, cx);
                                        },
                                    )))
                                    .child(step_btn("trim-s-plus", "+1s").on_click(cx.listener(
                                        |this, _, _, cx| {
                                            this.nudge_trim_start(1.0, cx);
                                        },
                                    ))),
                            )
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_1()
                                    .child(
                                        div()
                                            .text_xs()
                                            .text_color(rgb(0x7c7c7c))
                                            .pr_1()
                                            .child("Fin"),
                                    )
                                    .child(step_btn("trim-e-minus", "-1s").on_click(cx.listener(
                                        |this, _, _, cx| {
                                            this.nudge_trim_end(-1.0, cx);
                                        },
                                    )))
                                    .child(step_btn("trim-e-plus", "+1s").on_click(cx.listener(
                                        |this, _, _, cx| {
                                            this.nudge_trim_end(1.0, cx);
                                        },
                                    ))),
                            ),
                    )
                    .child(
                        // Synchronized video + audio segment preview toggle button
                        div()
                            .id("trim-preview-toggle")
                            .w_full()
                            .py_2()
                            .px_3()
                            .rounded_xl()
                            .bg(if is_previewing {
                                rgb(0x102419)
                            } else {
                                rgb(0x181818)
                            })
                            .border_1()
                            .border_color(if is_previewing {
                                rgb(0x285e40)
                            } else {
                                rgb(0x2a2a2a)
                            })
                            .flex()
                            .items_center()
                            .justify_center()
                            .gap_2()
                            .font_family(MONO_FONT)
                            .text_xs()
                            .font_weight(FontWeight::MEDIUM)
                            .text_color(if is_previewing {
                                rgb(0x6ee7a8)
                            } else {
                                rgb(0xd4d4d4)
                            })
                            .when(!busy, |el| {
                                el.cursor_pointer()
                                    .hover(|s| {
                                        if is_previewing {
                                            s.bg(rgb(0x153022))
                                        } else {
                                            s.bg(rgb(0x222222))
                                        }
                                    })
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.toggle_trim_preview(cx);
                                    }))
                            })
                            .child(svg_icon(
                                if is_previewing { ICON_STOP } else { ICON_PLAY },
                                13.0,
                                if is_previewing {
                                    rgb(0x6ee7a8)
                                } else {
                                    rgb(0xd4d4d4)
                                },
                            ))
                            .child(preview_btn_label),
                    )
                    .when_some(err_msg, |card, msg| {
                        card.child(
                            div()
                                .px_3()
                                .py_2()
                                .rounded_lg()
                                .bg(rgb(0x241013))
                                .border_1()
                                .border_color(rgb(0x5c2028))
                                .text_xs()
                                .text_color(rgb(0xff8c97))
                                .child(msg),
                        )
                    })
                    .child(
                        div()
                            .pt_1()
                            .w_full()
                            .flex()
                            .items_center()
                            .justify_between()
                            .child(
                                div()
                                    .text_xs()
                                    .text_color(rgb(0x7c7c7c))
                                    .child(if busy {
                                        "Recortando video..."
                                    } else {
                                        "Arrastrá los bordes o el centro para ajustar."
                                    }),
                            )
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_2()
                                    .child(
                                        div()
                                            .id("trim-cancel-btn")
                                            .px_3p5()
                                            .py_2()
                                            .rounded_xl()
                                            .bg(rgb(0x181818))
                                            .border_1()
                                            .border_color(rgb(0x2c2c2c))
                                            .font_family(MONO_FONT)
                                            .text_xs()
                                            .text_color(rgb(0xc8c8c8))
                                            .when(!busy, |el| {
                                                el.cursor_pointer()
                                                    .hover(|s| s.bg(rgb(0x242424)))
                                                    .on_click(cx.listener(|this, _, _, cx| {
                                                        this.close_trim_modal(cx);
                                                    }))
                                            })
                                            .child("Cancelar"),
                                    )
                                    .child(
                                        div()
                                            .id("trim-save-btn")
                                            .px_4()
                                            .py_2()
                                            .rounded_xl()
                                            .bg(if busy { rgb(0x2a2a2a) } else { rgb(0xf2f2f2) })
                                            .font_family(MONO_FONT)
                                            .text_xs()
                                            .font_weight(FontWeight::SEMIBOLD)
                                            .text_color(if busy {
                                                rgb(0x888888)
                                            } else {
                                                rgb(0x0a0a0a)
                                            })
                                            .when(!busy, |el| {
                                                el.cursor_pointer()
                                                    .hover(|s| s.bg(rgb(0xffffff)))
                                                    .on_click(cx.listener(|this, _, _, cx| {
                                                        this.commit_trim_video(cx);
                                                    }))
                                            })
                                            .child(if busy {
                                                "Recortando..."
                                            } else {
                                                "Guardar recorte"
                                            }),
                                    ),
                            ),
                    ),
            )
    }

    fn render_inline_download_queue(&self, cx: &mut Context<Self>) -> Div {
        let active_count = self.download_queue.active_count();
        let queued_count = self.download_queue.queued_count();
        let in_flight_count = self.download_queue.in_flight_count();
        let clearable_count = self.download_queue.clearable_count();
        let max_concurrent = self.config.effective_max_concurrent_downloads();

        let mut summary_parts = Vec::new();
        if active_count > 0 {
            summary_parts.push(if active_count == 1 {
                "1 activa".to_string()
            } else {
                format!("{active_count} activas")
            });
        }
        if queued_count > 0 {
            summary_parts.push(format!("{queued_count} en cola"));
        }
        if summary_parts.is_empty() {
            let total = self.download_queue.items().len();
            summary_parts.push(if total == 1 {
                "1 finalizada".to_string()
            } else {
                format!("{total} finalizadas")
            });
        }
        summary_parts.push(format!("máx. {max_concurrent}"));
        let summary_text = summary_parts.join(" · ");

        let items: Vec<Stateful<Div>> = self
            .download_queue
            .items()
            .iter()
            .map(|item| self.render_queue_item_card(item, cx))
            .collect();

        div()
            .w_full()
            .mt_2()
            .flex()
            .flex_col()
            .gap_2p5()
            .child(
                div()
                    .w_full()
                    .min_w_0()
                    .flex()
                    .flex_wrap()
                    .items_center()
                    .justify_between()
                    .gap_2()
                    .px_0p5()
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap_2()
                            .child(
                                div()
                                    .font_family(MONO_FONT)
                                    .text_xs()
                                    .font_weight(FontWeight::SEMIBOLD)
                                    .text_color(rgb(0xd4d4d4))
                                    .child("Cola de descargas"),
                            )
                            .child(
                                div()
                                    .font_family(MONO_FONT)
                                    .text_xs()
                                    .text_color(rgb(0x7c7c7c))
                                    .child(summary_text),
                            ),
                    )
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap_1p5()
                            .when(in_flight_count > 1, |row| {
                                row.child(
                                    div()
                                        .id("queue-cancel-all-btn")
                                        .px_2p5()
                                        .py_1()
                                        .rounded_lg()
                                        .cursor_pointer()
                                        .bg(rgb(0x2a1215))
                                        .border_1()
                                        .border_color(rgb(0x6b242d))
                                        .hover(|s| s.bg(rgb(0x3b181d)))
                                        .font_family(MONO_FONT)
                                        .text_xs()
                                        .font_weight(FontWeight::SEMIBOLD)
                                        .text_color(rgb(0xff8c97))
                                        .on_click(cx.listener(|this, _, _, cx| {
                                            this.cancel_all_queue_items(cx);
                                        }))
                                        .child("Cancelar todo"),
                                )
                            })
                            .when(clearable_count > 0, |row| {
                                row.child(
                                    div()
                                        .id("queue-clear-finished-btn")
                                        .px_2p5()
                                        .py_1()
                                        .rounded_lg()
                                        .cursor_pointer()
                                        .bg(rgb(0x181818))
                                        .border_1()
                                        .border_color(rgb(0x2a2a2a))
                                        .hover(|s| s.bg(rgb(0x242424)))
                                        .font_family(MONO_FONT)
                                        .text_xs()
                                        .text_color(rgb(0xd4d4d4))
                                        .on_click(cx.listener(|this, _, _, cx| {
                                            this.clear_finished_queue_items(cx);
                                        }))
                                        .child("Limpiar finalizadas"),
                                )
                            }),
                    ),
            )
            .children(items)
    }

    fn render_queue_item_card(
        &self,
        item: &DownloadQueueItem,
        cx: &mut Context<Self>,
    ) -> Stateful<Div> {
        let item_id = item.id;
        let (dot_hex, badge_bg, badge_border, badge_text) = match item.status {
            QueueItemStatus::Queued => (0x9ca3af, 0x1a1a1d, 0x2c2c32, 0xc8c8d0),
            QueueItemStatus::Downloading => (0x60a5fa, 0x111c2b, 0x233b5c, 0x93c5fd),
            QueueItemStatus::Processing => (0xf5b942, 0x241c0d, 0x4a3916, 0xfbd38d),
            QueueItemStatus::Completed => (0x4ade80, 0x0e2116, 0x1e4d31, 0x86efac),
            QueueItemStatus::Failed => (0xf87171, 0x261114, 0x5c222a, 0xff9aa4),
            QueueItemStatus::Cancelled => (0x9a9a9a, 0x1a1a1a, 0x2d2d2d, 0xa8a8a8),
        };

        let platform_hex = match item.platform {
            DetectedPlatform::YouTube => 0xff5c6c,
            DetectedPlatform::Twitter => 0x4cb8ff,
            DetectedPlatform::Instagram => 0xf472b6,
            DetectedPlatform::Other => 0x4ade80,
            DetectedPlatform::Invalid => 0x8a8a8a,
        };

        let title_raw = item.display_title();
        let display_title = if title_raw.chars().count() > 68 {
            let truncated: String = title_raw.chars().take(68).collect();
            format!("{truncated}…")
        } else {
            title_raw
        };
        let format_tag = item.format_tag();
        let playlist_badge = item.effective_playlist_badge();

        let mut meta_parts = Vec::new();
        let speed = item.progress_speed.trim();
        if !speed.is_empty() && !speed.eq_ignore_ascii_case("n/a") {
            meta_parts.push(speed.to_string());
        }
        let eta = item.progress_eta.trim();
        if !eta.is_empty() && !eta.eq_ignore_ascii_case("n/a") {
            meta_parts.push(format!("Restante {eta}"));
        }
        let total = item.progress_total.trim();
        if !total.is_empty() && !total.eq_ignore_ascii_case("n/a") {
            meta_parts.push(total.to_string());
        }
        let meta_text = meta_parts.join(" · ");

        let status_dot = if item.status.is_active() {
            div()
                .w_1p5()
                .h_1p5()
                .rounded_full()
                .bg(rgb(dot_hex))
                .with_animation(
                    SharedString::from(format!("queue-pulse-{item_id}")),
                    Animation::new(Duration::from_millis(1200))
                        .repeat()
                        .with_easing(ease_in_out),
                    |dot, delta| {
                        let wave = (delta * std::f32::consts::PI).sin();
                        dot.opacity(0.35 + 0.65 * wave)
                    },
                )
                .into_any_element()
        } else {
            div()
                .w_1p5()
                .h_1p5()
                .rounded_full()
                .bg(rgb(dot_hex))
                .into_any_element()
        };

        let status_pill = div()
            .flex_shrink_0()
            .flex()
            .items_center()
            .gap_1p5()
            .px_2()
            .py_0p5()
            .rounded_full()
            .bg(rgb(badge_bg))
            .border_1()
            .border_color(rgb(badge_border))
            .child(status_dot)
            .child(
                div()
                    .font_family(MONO_FONT)
                    .text_xs()
                    .font_weight(FontWeight::SEMIBOLD)
                    .text_color(rgb(badge_text))
                    .child(item.status.label()),
            );

        let actions = match item.status {
            QueueItemStatus::Queued
            | QueueItemStatus::Downloading
            | QueueItemStatus::Processing => div()
                .flex_shrink_0()
                .flex()
                .items_center()
                .gap_1p5()
                .child(
                    div()
                        .id(SharedString::from(format!("queue-cancel-{item_id}")))
                        .px_2p5()
                        .py_1()
                        .rounded_lg()
                        .cursor_pointer()
                        .bg(rgb(0x2a1215))
                        .border_1()
                        .border_color(rgb(0x6b242d))
                        .hover(|s| s.bg(rgb(0x3b181d)))
                        .font_family(MONO_FONT)
                        .text_xs()
                        .font_weight(FontWeight::SEMIBOLD)
                        .text_color(rgb(0xff8c97))
                        .on_click(cx.listener(move |this, _, _, cx| {
                            this.cancel_queue_item(item_id, cx);
                        }))
                        .child("Cancelar"),
                ),
            QueueItemStatus::Completed => div()
                .flex_shrink_0()
                .flex()
                .items_center()
                .gap_1p5()
                .child(
                    div()
                        .id(SharedString::from(format!("queue-open-{item_id}")))
                        .px_2p5()
                        .py_1()
                        .rounded_lg()
                        .cursor_pointer()
                        .bg(rgb(0xf2f2f2))
                        .hover(|s| s.bg(rgb(0xffffff)))
                        .font_family(MONO_FONT)
                        .text_xs()
                        .font_weight(FontWeight::SEMIBOLD)
                        .text_color(rgb(0x0a0a0a))
                        .on_click(cx.listener(move |this, _, _, cx| {
                            this.open_queue_item(item_id, cx);
                        }))
                        .child("Abrir"),
                )
                .child(
                    div()
                        .id(SharedString::from(format!("queue-remove-{item_id}")))
                        .px_2()
                        .py_1()
                        .rounded_lg()
                        .cursor_pointer()
                        .bg(rgb(0x181818))
                        .border_1()
                        .border_color(rgb(0x2c2c2c))
                        .hover(|s| s.bg(rgb(0x262626)))
                        .font_family(MONO_FONT)
                        .text_xs()
                        .text_color(rgb(0xb8b8b8))
                        .on_click(cx.listener(move |this, _, _, cx| {
                            this.remove_queue_item(item_id, cx);
                        }))
                        .child("Quitar"),
                ),
            QueueItemStatus::Failed | QueueItemStatus::Cancelled => div()
                .flex_shrink_0()
                .flex()
                .items_center()
                .gap_1p5()
                .child(
                    div()
                        .id(SharedString::from(format!("queue-retry-{item_id}")))
                        .px_2p5()
                        .py_1()
                        .rounded_lg()
                        .cursor_pointer()
                        .bg(rgb(0xf2f2f2))
                        .hover(|s| s.bg(rgb(0xffffff)))
                        .font_family(MONO_FONT)
                        .text_xs()
                        .font_weight(FontWeight::SEMIBOLD)
                        .text_color(rgb(0x0a0a0a))
                        .on_click(cx.listener(move |this, _, _, cx| {
                            this.retry_queue_item(item_id, cx);
                        }))
                        .child("Reintentar"),
                )
                .child(
                    div()
                        .id(SharedString::from(format!("queue-remove-{item_id}")))
                        .px_2()
                        .py_1()
                        .rounded_lg()
                        .cursor_pointer()
                        .bg(rgb(0x181818))
                        .border_1()
                        .border_color(rgb(0x2c2c2c))
                        .hover(|s| s.bg(rgb(0x262626)))
                        .font_family(MONO_FONT)
                        .text_xs()
                        .text_color(rgb(0xb8b8b8))
                        .on_click(cx.listener(move |this, _, _, cx| {
                            this.remove_queue_item(item_id, cx);
                        }))
                        .child("Quitar"),
                ),
        };

        let mut card = div()
            .id(SharedString::from(format!("queue-item-{item_id}")))
            .w_full()
            .overflow_hidden()
            .p_3()
            .rounded_xl()
            .bg(rgb(0x101114))
            .border_1()
            .border_color(match item.status {
                QueueItemStatus::Failed => rgb(0x4c1f26),
                QueueItemStatus::Completed => rgb(0x1d3b29),
                _ => rgb(0x242428),
            })
            .flex()
            .flex_col()
            .gap_2()
            .child(
                div()
                    .w_full()
                    .flex()
                    .items_center()
                    .justify_between()
                    .gap_2()
                    .child(
                        div()
                            .flex_1()
                            .min_w_0()
                            .flex()
                            .items_center()
                            .gap_2()
                            .child(
                                div()
                                    .w_1p5()
                                    .h_1p5()
                                    .rounded_full()
                                    .flex_shrink_0()
                                    .bg(rgb(platform_hex)),
                            )
                            .child(
                                div()
                                    .flex_1()
                                    .min_w_0()
                                    .overflow_hidden()
                                    .font_family(MONO_FONT)
                                    .text_xs()
                                    .text_color(rgb(0xe8e8e8))
                                    .truncate()
                                    .child(display_title),
                            ),
                    )
                    .child(status_pill),
            );

        // Secondary info row + progress / error details
        match item.status {
            QueueItemStatus::Queued => {
                card = card.child(
                    div()
                        .w_full()
                        .flex()
                        .items_center()
                        .justify_between()
                        .gap_2()
                        .text_xs()
                        .text_color(rgb(0x8a8a8a))
                        .child(
                            div()
                                .flex_1()
                                .min_w_0()
                                .flex()
                                .items_center()
                                .gap_2()
                                .child(
                                    div()
                                        .min_w_0()
                                        .truncate()
                                        .child("Esperando turno en la cola..."),
                                )
                                .when_some(playlist_badge, |row, badge| {
                                    row.child(
                                        div()
                                            .flex_shrink_0()
                                            .px_2()
                                            .py_0p5()
                                            .rounded_full()
                                            .bg(rgb(0x1a1c22))
                                            .border_1()
                                            .border_color(rgb(0x2e313b))
                                            .font_family(MONO_FONT)
                                            .text_xs()
                                            .text_color(rgb(0xd4d4d4))
                                            .child(badge),
                                    )
                                }),
                        )
                        .child(
                            div()
                                .flex_shrink_0()
                                .font_family(MONO_FONT)
                                .text_color(rgb(0x707070))
                                .child(format_tag),
                        ),
                );
            }
            QueueItemStatus::Downloading | QueueItemStatus::Processing => {
                let stage_title = item.stage.title.clone();
                let stage_detail = item.stage.detail.clone();
                let is_determinate = item.stage.is_determinate && item.progress_percent > 0.0;
                let pct_text = if is_determinate {
                    format!("{:.1}%", item.progress_percent)
                } else {
                    String::new()
                };

                card = card
                    .child(
                        div()
                            .w_full()
                            .flex()
                            .items_center()
                            .justify_between()
                            .gap_2()
                            .text_xs()
                            .child(
                                div()
                                    .flex_1()
                                    .min_w_0()
                                    .flex()
                                    .items_center()
                                    .gap_2()
                                    .child(
                                        div()
                                            .min_w_0()
                                            .text_color(rgb(0xb8b8b8))
                                            .truncate()
                                            .child(if stage_detail.is_empty() {
                                                stage_title
                                            } else {
                                                format!("{stage_title} · {stage_detail}")
                                            }),
                                    )
                                    .when_some(playlist_badge, |row, badge| {
                                        row.child(
                                            div()
                                                .flex_shrink_0()
                                                .px_2()
                                                .py_0p5()
                                                .rounded_full()
                                                .bg(rgb(0x1a1c22))
                                                .border_1()
                                                .border_color(rgb(0x2e313b))
                                                .font_family(MONO_FONT)
                                                .text_xs()
                                                .text_color(rgb(0xd4d4d4))
                                                .child(badge),
                                        )
                                    }),
                            )
                            .child(
                                div()
                                    .flex_shrink_0()
                                    .flex()
                                    .items_center()
                                    .gap_2()
                                    .font_family(MONO_FONT)
                                    .when(!pct_text.is_empty(), |r| {
                                        r.child(
                                            div()
                                                .font_weight(FontWeight::SEMIBOLD)
                                                .text_color(rgb(0xf2f2f2))
                                                .child(pct_text),
                                        )
                                    })
                                    .when(!meta_text.is_empty(), |r| {
                                        r.child(
                                            div()
                                                .text_color(rgb(0x8a8a8a))
                                                .child(meta_text),
                                        )
                                    }),
                            ),
                    )
                    .child(if is_determinate {
                        Progress::new(SharedString::from(format!("queue-prog-{item_id}")))
                            .value(item.progress_percent)
                            .color(rgb(0xf2f2f2))
                            .into_any_element()
                    } else {
                        Progress::new(SharedString::from(format!("queue-load-{item_id}")))
                            .loading(true)
                            .color(rgb(0xf2f2f2))
                            .into_any_element()
                    });
            }
            QueueItemStatus::Completed => {
                let dest_name = item
                    .config
                    .effective_output_dir()
                    .file_name()
                    .and_then(|n| n.to_str())
                    .filter(|s| !s.is_empty())
                    .unwrap_or("Descargas")
                    .to_string();
                let detail = match item.saved_files.len() {
                    0 => format!("Guardado en {dest_name} · {format_tag}"),
                    1 => format!("Guardado en {dest_name} · {format_tag}"),
                    n => format!("{n} archivos guardados en {dest_name} · {format_tag}"),
                };
                card = card.child(
                    div()
                        .text_xs()
                        .text_color(rgb(0x86c99e))
                        .child(detail),
                );
            }
            QueueItemStatus::Failed => {
                let err_msg = if item.message.is_empty() {
                    "Error al descargar.".to_string()
                } else {
                    item.message.clone()
                };
                let has_logs = !item.logs.is_empty();
                let show_logs = item.show_logs;
                let logs_copied = item.logs_copied;
                let recent_logs: Vec<String> = item
                    .logs
                    .iter()
                    .rev()
                    .take(40)
                    .rev()
                    .cloned()
                    .collect();

                card = card
                    .child(
                        div()
                            .w_full()
                            .flex()
                            .items_start()
                            .justify_between()
                            .gap_2()
                            .child(
                                div()
                                    .flex_1()
                                    .min_w_0()
                                    .text_xs()
                                    .text_color(rgb(0xffa4ad))
                                    .child(err_msg),
                            )
                            .when(has_logs, |row| {
                                row.child(
                                    div()
                                        .id(SharedString::from(format!("queue-logs-toggle-{item_id}")))
                                        .flex_shrink_0()
                                        .px_2()
                                        .py_0p5()
                                        .rounded_md()
                                        .cursor_pointer()
                                        .bg(rgb(0x1a1a1a))
                                        .border_1()
                                        .border_color(rgb(0x2d2d2d))
                                        .hover(|s| s.bg(rgb(0x252525)))
                                        .font_family(MONO_FONT)
                                        .text_xs()
                                        .text_color(rgb(0xc8c8c8))
                                        .on_click(cx.listener(move |this, _, _, cx| {
                                            this.toggle_queue_item_logs(item_id, cx);
                                        }))
                                        .child(if show_logs {
                                            "Ocultar log"
                                        } else {
                                            "Ver log"
                                        }),
                                )
                            }),
                    )
                    .when(has_logs && show_logs, |c| {
                        c.child(
                            div()
                                .w_full()
                                .flex()
                                .flex_col()
                                .gap_1p5()
                                .p_2p5()
                                .rounded_lg()
                                .bg(rgb(0x09090b))
                                .border_1()
                                .border_color(rgb(0x222228))
                                .child(
                                    div()
                                        .flex()
                                        .items_center()
                                        .justify_between()
                                        .child(
                                            div()
                                                .text_xs()
                                                .text_color(rgb(0x7c7c7c))
                                                .child("Últimas líneas del registro"),
                                        )
                                        .child(
                                            div()
                                                .id(SharedString::from(format!(
                                                    "queue-logs-copy-{item_id}"
                                                )))
                                                .px_2()
                                                .py_0p5()
                                                .rounded_md()
                                                .cursor_pointer()
                                                .bg(rgb(0x181818))
                                                .border_1()
                                                .border_color(rgb(0x2c2c2c))
                                                .hover(|s| s.bg(rgb(0x262626)))
                                                .font_family(MONO_FONT)
                                                .text_xs()
                                                .text_color(if logs_copied {
                                                    rgb(0x86efac)
                                                } else {
                                                    rgb(0xd4d4d4)
                                                })
                                                .on_click(cx.listener(move |this, _, _, cx| {
                                                    this.copy_queue_item_logs(item_id, cx);
                                                }))
                                                .child(if logs_copied {
                                                    "Copiado ✓"
                                                } else {
                                                    "Copiar"
                                                }),
                                        ),
                                )
                                .child(
                                    div()
                                        .id(SharedString::from(format!("queue-logs-box-{item_id}")))
                                        .w_full()
                                        .min_w_0()
                                        .max_h(px(140.0))
                                        .overflow_y_scroll()
                                        .font_family(MONO_FONT)
                                        .text_xs()
                                        .text_color(rgb(0x9a9a9a))
                                        .children(
                                            recent_logs
                                                .into_iter()
                                                .map(|line| div().w_full().min_w_0().child(line)),
                                        ),
                                ),
                        )
                    });
            }
            QueueItemStatus::Cancelled => {
                card = card.child(
                    div()
                        .text_xs()
                        .text_color(rgb(0x888888))
                        .child("Descarga cancelada."),
                );
            }
        }

        card = card.child(div().w_full().flex().justify_end().child(actions));

        card
    }

    fn render_update_available_modal(
        &self,
        info: &AvailableUpdatesInfo,
        cx: &mut Context<Self>,
    ) -> impl IntoElement {
        let mut bullets: Vec<String> = Vec::new();
        if let Some(app_ver) = &info.app_latest_version {
            let formatted = if app_ver.starts_with('v') || app_ver.starts_with('V') {
                app_ver.clone()
            } else {
                format!("v{app_ver}")
            };
            bullets.push(format!(
                "Hay una nueva versión de la aplicación ({formatted})."
            ));
        }
        if info.yt_dlp_latest_version.is_some() {
            bullets.push(
                "Hay una actualización disponible para el motor de descargas.".to_string(),
            );
        }

        div()
            .id("update-available-backdrop")
            .absolute()
            .inset_0()
            .bg(rgba(0x000000cc))
            .flex()
            .items_center()
            .justify_center()
            .p_6()
            .on_click(cx.listener(|this, _, _, cx| {
                this.dismiss_update_available_modal(cx);
            }))
            .child(
                div()
                    .id("update-available-card")
                    .w_full()
                    .max_w(px(480.0))
                    .rounded_2xl()
                    .bg(rgb(0x111111))
                    .border_1()
                    .border_color(rgb(0x2a2a2a))
                    .p_5()
                    .flex()
                    .flex_col()
                    .gap_3p5()
                    .on_click(|_, _, cx| {
                        cx.stop_propagation();
                    })
                    .child(
                        div()
                            .w_full()
                            .flex()
                            .items_center()
                            .justify_between()
                            .gap_2()
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_2()
                                    .child(svg_icon(ICON_SPARKLES, 17.0, rgb(0xf5b942)))
                                    .child(
                                        div()
                                            .font_family(MONO_FONT)
                                            .text_base()
                                            .font_weight(FontWeight::BOLD)
                                            .text_color(rgb(0xf5f5f5))
                                            .child("Hay actualizaciones disponibles"),
                                    ),
                            )
                            .child(
                                div()
                                    .id("update-available-close-x")
                                    .w(px(28.0))
                                    .h(px(28.0))
                                    .rounded_lg()
                                    .flex()
                                    .items_center()
                                    .justify_center()
                                    .cursor_pointer()
                                    .hover(|s| s.bg(rgb(0x222222)))
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.dismiss_update_available_modal(cx);
                                    }))
                                    .child(svg_icon(ICON_X, 14.0, rgb(0x9a9a9a))),
                            ),
                    )
                    .child(
                        div()
                            .w_full()
                            .flex()
                            .flex_col()
                            .gap_2()
                            .children(bullets.into_iter().map(|entry| {
                                div()
                                    .w_full()
                                    .min_w_0()
                                    .flex()
                                    .flex_row()
                                    .items_start()
                                    .gap_2()
                                    .child(
                                        div()
                                            .flex_shrink_0()
                                            .text_sm()
                                            .text_color(rgb(0xa0a0a0))
                                            .child("•"),
                                    )
                                    .child(
                                        div()
                                            .flex_1()
                                            .min_w_0()
                                            .text_sm()
                                            .text_color(rgb(0xe0e0e0))
                                            .child(entry),
                                    )
                            })),
                    )
                    .child(
                        div()
                            .w_full()
                            .px_3p5()
                            .py_2p5()
                            .rounded_xl()
                            .bg(rgb(0x161616))
                            .border_1()
                            .border_color(rgb(0x262626))
                            .text_xs()
                            .text_color(rgb(0xb8b8b8))
                            .child("Para actualizar, hacé clic en el botón «Actualizar» en la parte inferior de la barra lateral izquierda y luego en «Buscar actualizaciones»."),
                    )
                    .child(
                        div()
                            .pt_1()
                            .flex()
                            .items_center()
                            .justify_end()
                            .gap_2()
                            .child(
                                div()
                                    .id("update-available-later-btn")
                                    .px_3p5()
                                    .py_2()
                                    .rounded_xl()
                                    .cursor_pointer()
                                    .bg(rgb(0x181818))
                                    .border_1()
                                    .border_color(rgb(0x2c2c2c))
                                    .hover(|s| s.bg(rgb(0x242424)))
                                    .font_family(MONO_FONT)
                                    .text_xs()
                                    .text_color(rgb(0xc8c8c8))
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.dismiss_update_available_modal(cx);
                                    }))
                                    .child("Después"),
                            )
                            .child(
                                div()
                                    .id("update-available-go-btn")
                                    .px_4()
                                    .py_2()
                                    .rounded_xl()
                                    .cursor_pointer()
                                    .bg(rgb(0xf2f2f2))
                                    .hover(|s| s.bg(rgb(0xffffff)))
                                    .font_family(MONO_FONT)
                                    .text_xs()
                                    .font_weight(FontWeight::SEMIBOLD)
                                    .text_color(rgb(0x0a0a0a))
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.dismiss_update_available_modal(cx);
                                        this.switch_view(ActiveView::Updates, cx);
                                    }))
                                    .child("Ir a Actualizar"),
                            ),
                    ),
            )
    }

    fn render_whats_new_modal(
        &self,
        release: &ChangelogRelease,
        cx: &mut Context<Self>,
    ) -> impl IntoElement {
        let version_badge = format!("v{}", release.version);
        let sections = release.sections.clone();
        let show_section_headers = sections.len() > 1;

        div()
            .id("whats-new-backdrop")
            .absolute()
            .inset_0()
            .bg(rgba(0x000000cc))
            .flex()
            .items_center()
            .justify_center()
            .p_6()
            .on_click(cx.listener(|this, _, _, cx| {
                this.dismiss_whats_new(cx);
            }))
            .child(
                div()
                    .id("whats-new-card")
                    .w_full()
                    .max_w(px(520.0))
                    .rounded_2xl()
                    .bg(rgb(0x111111))
                    .border_1()
                    .border_color(rgb(0x2a2a2a))
                    .p_5()
                    .flex()
                    .flex_col()
                    .gap_3p5()
                    .on_click(|_, _, cx| {
                        cx.stop_propagation();
                    })
                    .child(
                        div()
                            .w_full()
                            .flex()
                            .items_center()
                            .justify_between()
                            .gap_2()
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_2()
                                    .child(
                                        div()
                                            .font_family(MONO_FONT)
                                            .text_base()
                                            .font_weight(FontWeight::BOLD)
                                            .text_color(rgb(0xf5f5f5))
                                            .child("Qué hay de nuevo"),
                                    )
                                    .child(
                                        div()
                                            .px_2()
                                            .py_0p5()
                                            .rounded_full()
                                            .bg(rgb(0x1f1f1f))
                                            .border_1()
                                            .border_color(rgb(0x323232))
                                            .font_family(MONO_FONT)
                                            .text_xs()
                                            .text_color(rgb(0xd4d4d4))
                                            .child(version_badge),
                                    ),
                            )
                            .child(
                                div()
                                    .id("whats-new-close-x")
                                    .w(px(28.0))
                                    .h(px(28.0))
                                    .rounded_lg()
                                    .flex()
                                    .items_center()
                                    .justify_center()
                                    .cursor_pointer()
                                    .hover(|s| s.bg(rgb(0x222222)))
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.dismiss_whats_new(cx);
                                    }))
                                    .child(svg_icon(ICON_X, 14.0, rgb(0x9a9a9a))),
                            ),
                    )
                    .child(
                        div()
                            .id("whats-new-scroll")
                            .w_full()
                            .max_h(px(320.0))
                            .overflow_y_scroll()
                            .child(
                                div()
                                    .w_full()
                                    .flex()
                                    .flex_col()
                                    .gap_3()
                                    .pr_2()
                                    .children(sections.into_iter().map(move |section| {
                                        let sec_ver = format!("v{}", section.version);
                                        div()
                                            .w_full()
                                            .flex()
                                            .flex_col()
                                            .gap_2()
                                            .when(show_section_headers, |col| {
                                                col.child(
                                                    div()
                                                        .font_family(MONO_FONT)
                                                        .text_xs()
                                                        .font_weight(FontWeight::SEMIBOLD)
                                                        .text_color(rgb(0x9a9a9a))
                                                        .child(sec_ver),
                                                )
                                            })
                                            .children(section.items.into_iter().map(|entry| {
                                                div()
                                                    .w_full()
                                                    .min_w_0()
                                                    .flex()
                                                    .flex_row()
                                                    .items_start()
                                                    .gap_2p5()
                                                    .child(
                                                        div()
                                                            .flex_shrink_0()
                                                            .text_sm()
                                                            .text_color(rgb(0xa0a0a0))
                                                            .child("•"),
                                                    )
                                                    .child(
                                                        div()
                                                            .flex_1()
                                                            .min_w_0()
                                                            .text_sm()
                                                            .text_color(rgb(0xd4d4d4))
                                                            .child(entry),
                                                    )
                                            }))
                                    })),
                            ),
                    )
                    .child(
                        div()
                            .pt_1()
                            .flex()
                            .justify_end()
                            .child(
                                div()
                                    .id("whats-new-ok-btn")
                                    .px_4()
                                    .py_2()
                                    .rounded_xl()
                                    .cursor_pointer()
                                    .bg(rgb(0xf2f2f2))
                                    .hover(|s| s.bg(rgb(0xffffff)))
                                    .font_family(MONO_FONT)
                                    .text_xs()
                                    .font_weight(FontWeight::SEMIBOLD)
                                    .text_color(rgb(0x0a0a0a))
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.dismiss_whats_new(cx);
                                    }))
                                    .child("Entendido"),
                            ),
                    ),
            )
    }

    fn render_auto_delete_confirm_modal(
        &self,
        period: AutoDeleteAfter,
        cx: &mut Context<Self>,
    ) -> impl IntoElement {
        let target_dir = self.config.effective_output_dir();
        let dir_display = target_dir.display().to_string();
        let count = self.pending_auto_delete_preview_count;
        let preview_text = match count {
            0 => "Por ahora no hay archivos vencidos para borrar en esta carpeta.".to_string(),
            1 => "Se borrará ahora mismo 1 archivo descargado por la app que ya supera ese tiempo."
                .to_string(),
            n => format!(
                "Se borrarán ahora mismo {n} archivos descargados por la app que ya superan ese tiempo."
            ),
        };
        let period_label = period.label();

        div()
            .id("auto-delete-confirm-backdrop")
            .absolute()
            .inset_0()
            .bg(rgba(0x000000cc))
            .flex()
            .items_center()
            .justify_center()
            .p_6()
            .on_click(cx.listener(|this, _, _, cx| {
                this.pending_auto_delete_confirm = None;
                this.pending_auto_delete_preview_count = 0;
                cx.notify();
            }))
            .child(
                div()
                    .id("auto-delete-confirm-card")
                    .w_full()
                    .max_w(px(500.0))
                    .rounded_2xl()
                    .bg(rgb(0x111111))
                    .border_1()
                    .border_color(rgb(0x2a2a2a))
                    .p_5()
                    .flex()
                    .flex_col()
                    .gap_3p5()
                    .on_click(|_, _, cx| {
                        cx.stop_propagation();
                    })
                    .child(
                        div()
                            .w_full()
                            .flex()
                            .items_center()
                            .justify_between()
                            .gap_2()
                            .child(
                                div()
                                    .font_family(MONO_FONT)
                                    .text_base()
                                    .font_weight(FontWeight::BOLD)
                                    .text_color(rgb(0xf5f5f5))
                                    .child("Confirmar limpieza automática"),
                            )
                            .child(
                                div()
                                    .id("auto-delete-confirm-close-x")
                                    .w(px(28.0))
                                    .h(px(28.0))
                                    .rounded_lg()
                                    .flex()
                                    .items_center()
                                    .justify_center()
                                    .cursor_pointer()
                                    .hover(|s| s.bg(rgb(0x222222)))
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.pending_auto_delete_confirm = None;
                                        this.pending_auto_delete_preview_count = 0;
                                        cx.notify();
                                    }))
                                    .child(svg_icon(ICON_X, 14.0, rgb(0x9a9a9a))),
                            ),
                    )
                    .child(
                        div()
                            .text_sm()
                            .text_color(rgb(0xd8d8d8))
                            .child(format!(
                                "Al activar «{period_label}», Download Any borrará de forma permanente los archivos descargados o recortados por la app que superen ese tiempo en:"
                            )),
                    )
                    .child(
                        div()
                            .w_full()
                            .px_3()
                            .py_2()
                            .rounded_lg()
                            .bg(rgb(0x0a0a0a))
                            .border_1()
                            .border_color(rgb(0x222222))
                            .font_family(MONO_FONT)
                            .text_xs()
                            .text_color(rgb(0xc8c8c8))
                            .child(dir_display),
                    )
                    .child(
                        div()
                            .text_xs()
                            .text_color(rgb(0x9a9a9a))
                            .child("Nunca se borrarán otros archivos personales que ya estuvieran en esa carpeta."),
                    )
                    .child(
                        div()
                            .w_full()
                            .px_3p5()
                            .py_2p5()
                            .rounded_xl()
                            .bg(if count > 0 { rgb(0x1f1a10) } else { rgb(0x161616) })
                            .border_1()
                            .border_color(if count > 0 { rgb(0x4a3b1c) } else { rgb(0x262626) })
                            .text_xs()
                            .text_color(if count > 0 { rgb(0xf5b942) } else { rgb(0xb8b8b8) })
                            .child(preview_text),
                    )
                    .child(
                        div()
                            .pt_1()
                            .flex()
                            .items_center()
                            .justify_end()
                            .gap_2()
                            .child(
                                div()
                                    .id("auto-delete-confirm-cancel-btn")
                                    .px_3p5()
                                    .py_2()
                                    .rounded_xl()
                                    .cursor_pointer()
                                    .bg(rgb(0x181818))
                                    .border_1()
                                    .border_color(rgb(0x2c2c2c))
                                    .hover(|s| s.bg(rgb(0x242424)))
                                    .font_family(MONO_FONT)
                                    .text_xs()
                                    .text_color(rgb(0xc8c8c8))
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.pending_auto_delete_confirm = None;
                                        this.pending_auto_delete_preview_count = 0;
                                        cx.notify();
                                    }))
                                    .child("Cancelar"),
                            )
                            .child(
                                div()
                                    .id("auto-delete-confirm-ok-btn")
                                    .px_4()
                                    .py_2()
                                    .rounded_xl()
                                    .cursor_pointer()
                                    .bg(rgb(0xf2f2f2))
                                    .hover(|s| s.bg(rgb(0xffffff)))
                                    .font_family(MONO_FONT)
                                    .text_xs()
                                    .font_weight(FontWeight::SEMIBOLD)
                                    .text_color(rgb(0x0a0a0a))
                                    .on_click(cx.listener(move |this, _, _, cx| {
                                        this.sync_inputs_to_config_memory(cx);
                                        this.config.auto_delete_after = period;
                                        this.persist_config();
                                        this.pending_auto_delete_confirm = None;
                                        this.pending_auto_delete_preview_count = 0;
                                        this.reload_downloads_async(true, cx);
                                        cx.notify();
                                    }))
                                    .child("Activar limpieza"),
                            ),
                    ),
            )
    }
}

fn trim_drag_handle(
    id: &'static str,
    mode: TrimDragMode,
    cx: &mut Context<DownloadAnyApp>,
) -> impl IntoElement {
    div()
        .id(id)
        .w(px(TRIM_HANDLE_WIDTH))
        .h_full()
        .bg(rgb(0xf2f2f2))
        .cursor_ew_resize()
        .flex()
        .items_center()
        .justify_center()
        .on_mouse_down(
            MouseButton::Left,
            cx.listener(move |this, event: &MouseDownEvent, _, cx| {
                this.start_trim_drag(mode, f32::from(event.position.x), cx);
            }),
        )
        .child(
            div()
                .w(px(2.0))
                .h(px(16.0))
                .rounded_sm()
                .bg(rgb(0x0a0a0a)),
        )
}

fn svg_icon(data: &'static [u8], size_px: f32, color: Rgba) -> impl IntoElement {
    Icon::default()
        .data(data)
        .size(px(size_px))
        .text_color(color)
}

fn service_chip(name: &'static str, dot_hex: u32) -> impl IntoElement {
    div()
        .flex()
        .items_center()
        .gap_1p5()
        .px_2p5()
        .py_1()
        .rounded_full()
        .bg(rgb(0x1a1a1a))
        .border_1()
        .border_color(rgb(0x2a2a2a))
        .text_xs()
        .text_color(rgb(0xd8d8d8))
        .child(div().w_1p5().h_1p5().rounded_full().bg(rgb(dot_hex)))
        .child(name)
}

fn pill_option_btn(
    id: impl Into<ElementId>,
    label: &'static str,
    selected: bool,
) -> Stateful<Div> {
    div()
        .id(id)
        .px_3()
        .py_1p5()
        .rounded_lg()
        .cursor_pointer()
        .border_1()
        .border_color(if selected { rgb(0xf2f2f2) } else { rgb(0x282828) })
        .bg(if selected { rgb(0xf2f2f2) } else { rgb(0x181818) })
        .hover(|s| {
            if selected {
                s.bg(rgb(0xffffff))
            } else {
                s.bg(rgb(0x242424))
            }
        })
        .text_xs()
        .font_weight(if selected {
            FontWeight::SEMIBOLD
        } else {
            FontWeight::NORMAL
        })
        .text_color(if selected { rgb(0x0a0a0a) } else { rgb(0xc8c8c8) })
        .child(label)
}

fn pill_action_btn(id: &'static str, label: String, active: bool) -> Stateful<Div> {
    div()
        .id(id)
        .px_2p5()
        .py_1()
        .rounded_lg()
        .cursor_pointer()
        .border_1()
        .border_color(if active { rgb(0x4a4a4a) } else { rgb(0x282828) })
        .bg(if active { rgb(0x242424) } else { rgb(0x181818) })
        .hover(|s| s.bg(rgb(0x262626)))
        .text_xs()
        .text_color(rgb(0xd4d4d4))
        .child(label)
}

fn styled_input_box(state: &Entity<InputState>) -> impl IntoElement {
    div()
        .w_full()
        .px_3()
        .py_1p5()
        .rounded_lg()
        .bg(rgb(0x090909))
        .border_1()
        .border_color(rgb(0x2c2c2c))
        .child(Input::new(state).appearance(false))
}

fn section_card() -> Div {
    div()
        .flex()
        .flex_col()
        .gap_3()
        .p_4()
        .rounded_xl()
        .bg(rgb(0x111111))
        .border_1()
        .border_color(rgb(0x222222))
}

fn section_label(text: &'static str) -> impl IntoElement {
    div()
        .text_xs()
        .font_weight(FontWeight::SEMIBOLD)
        .text_color(rgb(0x7c7c7c))
        .child(text)
}

impl Drop for DownloadAnyApp {
    fn drop(&mut self) {
        self.shutdown_background_tasks();
    }
}

impl Render for DownloadAnyApp {
    fn render(&mut self, _window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        let whats_new = self.whats_new_modal.clone();
        let has_active_downloads = self.download_queue.has_active();
        let update_available = self
            .update_available_modal
            .as_ref()
            .filter(|_| {
                self.active_view == ActiveView::Save
                    && self.whats_new_modal.is_none()
                    && !has_active_downloads
                    && self.trim_modal.is_none()
                    && self.pending_auto_delete_confirm.is_none()
            })
            .cloned();

        div()
            .relative()
            .size_full()
            .flex()
            .flex_row()
            .bg(rgb(0x000000))
            .text_color(rgb(0xededed))
            .child(self.render_sidebar(cx))
            .child(
                div()
                    .flex_1()
                    .h_full()
                    .bg(rgb(0x000000))
                    .child(match self.active_view {
                        ActiveView::Save => self.render_save_view(cx).into_any_element(),
                        ActiveView::Downloads => self.render_downloads_view(cx).into_any_element(),
                        ActiveView::Settings => self.render_settings_view(cx).into_any_element(),
                        ActiveView::Updates => self.render_updates_view(cx).into_any_element(),
                        ActiveView::About => self.render_about_view(cx).into_any_element(),
                    }),
            )
            .when_some(whats_new, |root, release| {
                root.child(self.render_whats_new_modal(&release, cx))
            })
            .when_some(self.trim_modal.as_ref(), |root, trim| {
                root.child(self.render_trim_modal(trim, cx))
            })
            .when_some(self.pending_auto_delete_confirm, |root, period| {
                root.child(self.render_auto_delete_confirm_modal(period, cx))
            })
            .when_some(update_available, |root, info| {
                root.child(self.render_update_available_modal(&info, cx))
            })
    }
}
