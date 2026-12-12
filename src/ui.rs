use crate::bundled::BundledRuntime;
use crate::config::{
    AudioFormat, CookiesBrowser, DownloadConfig, DownloadMode, VideoContainer, VideoQuality,
};
use crate::ytdlp::{
    CancelHandle, DetectedPlatform, DownloadEvent, UpdateEvent, start_download, start_update,
    supports_thumbnail_embedding,
};
use gpui::prelude::*;
use gpui::*;
use gpui_component::Disableable;
use gpui_component::button::{Button, ButtonVariants};
use gpui_component::input::{Input, InputState};
use gpui_component::progress::Progress;
use std::sync::mpsc;
use std::time::Duration;

#[derive(Debug, Clone)]
enum RuntimeStatus {
    Preparing,
    Ready(BundledRuntime),
    Failed(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum DownloadStatus {
    Idle,
    Running,
    Success(String),
    Error(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum UpdateStatus {
    Idle,
    Updating,
    Success(String),
    Error(String),
}

pub struct DownloadAnyApp {
    runtime: RuntimeStatus,
    config: DownloadConfig,

    // Inputs managed by gpui-component
    url_input: Entity<InputState>,
    output_dir_input: Entity<InputState>,
    output_template_input: Entity<InputState>,
    subtitle_langs_input: Entity<InputState>,
    rate_limit_input: Entity<InputState>,
    extra_args_input: Entity<InputState>,

    // Active download state
    status: DownloadStatus,
    update_status: UpdateStatus,
    progress_percent: f32,
    progress_speed: String,
    progress_eta: String,
    progress_total: String,
    logs: Vec<String>,
    cancel_handle: Option<CancelHandle>,
    show_advanced: bool,
    show_logs: bool,
    logs_copied: bool,
    download_youtube_playlist: bool,
}

impl DownloadAnyApp {
    pub fn new(window: &mut Window, cx: &mut Context<Self>) -> Self {
        let config = DownloadConfig::load();

        let url_input = cx.new(|cx| {
            InputState::new(window, cx)
                .placeholder("Pegá el enlace acá...")
        });

        let default_dir = config.output_dir.clone();
        #[cfg(windows)]
        let output_dir_placeholder = r"C:\Users\usuario\Downloads";
        #[cfg(not(windows))]
        let output_dir_placeholder = "/home/usuario/Downloads";
        let output_dir_input = cx.new(|cx| {
            InputState::new(window, cx)
                .placeholder(output_dir_placeholder)
                .default_value(default_dir)
        });

        let default_tpl = config.output_template.clone();
        let output_template_input = cx.new(|cx| {
            InputState::new(window, cx)
                .placeholder("%(title)s [%(id)s].%(ext)s")
                .default_value(default_tpl)
        });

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

        // Prepare bundled yt-dlp + ffmpeg asynchronously so the window opens immediately.
        let (tx, rx) = mpsc::channel::<Result<BundledRuntime, String>>();
        std::thread::spawn(move || {
            let res = BundledRuntime::prepare().map_err(|e| format!("{e:#}"));
            let _ = tx.send(res);
        });

        cx.spawn(async move |this, cx| {
            loop {
                if let Ok(res) = rx.try_recv() {
                    let _ = this.update(cx, |app, cx| {
                        app.runtime = match res {
                            Ok(runtime) => RuntimeStatus::Ready(runtime),
                            Err(err) => RuntimeStatus::Failed(err),
                        };
                        cx.notify();
                    });
                    break;
                }
                cx.background_executor()
                    .timer(Duration::from_millis(60))
                    .await;
            }
        })
        .detach();

        Self {
            runtime: RuntimeStatus::Preparing,
            config,
            url_input,
            output_dir_input,
            output_template_input,
            subtitle_langs_input,
            rate_limit_input,
            extra_args_input,
            status: DownloadStatus::Idle,
            update_status: UpdateStatus::Idle,
            progress_percent: 0.0,
            progress_speed: String::new(),
            progress_eta: String::new(),
            progress_total: String::new(),
            logs: Vec::new(),
            cancel_handle: None,
            show_advanced: false,
            show_logs: false,
            logs_copied: false,
            download_youtube_playlist: false,
        }
    }

    fn sync_inputs_to_config(&mut self, cx: &App) {
        self.config.output_dir = self.output_dir_input.read(cx).value().to_string();
        self.config.output_template = self.output_template_input.read(cx).value().to_string();
        self.config.subtitle_langs = self.subtitle_langs_input.read(cx).value().to_string();
        self.config.rate_limit = self.rate_limit_input.read(cx).value().to_string();
        self.config.extra_args = self.extra_args_input.read(cx).value().to_string();
        self.config.save();
    }

    fn trigger_download(&mut self, cx: &mut Context<Self>) {
        if self.status == DownloadStatus::Running {
            return;
        }
        if self.update_status == UpdateStatus::Updating {
            self.status = DownloadStatus::Error(
                "Esperá a que termine la actualización antes de descargar.".to_string(),
            );
            cx.notify();
            return;
        }

        let runtime = match &self.runtime {
            RuntimeStatus::Ready(runtime) => runtime.clone(),
            RuntimeStatus::Preparing => {
                self.status = DownloadStatus::Error(
                    "Esperá un momento, la aplicación se está iniciando...".to_string(),
                );
                cx.notify();
                return;
            }
            RuntimeStatus::Failed(err) => {
                self.status = DownloadStatus::Error(err.clone());
                cx.notify();
                return;
            }
        };

        self.sync_inputs_to_config(cx);
        let raw_url = self.url_input.read(cx).value().to_string();
        if raw_url.trim().is_empty() {
            self.status = DownloadStatus::Error(
                "Pegá un enlace antes de descargar.".to_string(),
            );
            cx.notify();
            return;
        }

        self.status = DownloadStatus::Running;
        self.progress_percent = 0.0;
        self.progress_speed.clear();
        self.progress_eta.clear();
        self.progress_total.clear();
        self.logs.clear();
        self.show_logs = false;
        self.logs_copied = false;

        let mut run_config = self.config.clone();
        let is_youtube = DetectedPlatform::detect(&raw_url) == DetectedPlatform::YouTube;
        run_config.no_playlist = !(is_youtube && self.download_youtube_playlist);

        let (tx, rx) = mpsc::channel::<DownloadEvent>();
        let handle = start_download(runtime, raw_url, run_config, tx);
        self.cancel_handle = Some(handle);
        cx.notify();

        cx.spawn(async move |this, cx| {
            let mut finished = false;
            while !finished {
                let mut batch = Vec::new();
                while let Ok(ev) = rx.try_recv() {
                    batch.push(ev);
                }

                if !batch.is_empty() {
                    let update_res = this.update(cx, |app, cx| {
                        for ev in batch {
                            match ev {
                                DownloadEvent::Started { command_preview } => {
                                    app.push_log(format!("$ {command_preview}"));
                                }
                                DownloadEvent::Progress {
                                    percent,
                                    speed,
                                    eta,
                                    total,
                                } => {
                                    app.progress_percent = percent;
                                    app.progress_speed = speed;
                                    app.progress_eta = eta;
                                    app.progress_total = total;
                                }
                                DownloadEvent::Log(line) => {
                                    app.push_log(line);
                                }
                                DownloadEvent::Finished { success, message } => {
                                    if success {
                                        app.progress_percent = 100.0;
                                        app.status = DownloadStatus::Success(message);
                                    } else {
                                        app.status = DownloadStatus::Error(message);
                                    }
                                    app.cancel_handle = None;
                                    finished = true;
                                }
                            }
                        }
                        cx.notify();
                    });
                    if update_res.is_err() {
                        break;
                    }
                }

                if !finished {
                    cx.background_executor()
                        .timer(Duration::from_millis(50))
                        .await;
                }
            }
        })
        .detach();
    }

    fn trigger_update(&mut self, cx: &mut Context<Self>) {
        if self.status == DownloadStatus::Running
            || self.update_status == UpdateStatus::Updating
        {
            return;
        }

        let runtime = match &self.runtime {
            RuntimeStatus::Ready(runtime) => runtime.clone(),
            _ => return,
        };

        self.update_status = UpdateStatus::Updating;
        self.logs.clear();
        self.show_logs = false;
        self.logs_copied = false;
        cx.notify();

        let (tx, rx) = mpsc::channel::<UpdateEvent>();
        start_update(runtime, tx);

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
                                UpdateEvent::Started => {
                                    app.push_log("Buscando actualizaciones...".to_string());
                                }
                                UpdateEvent::Log(line) => {
                                    app.push_log(line);
                                }
                                UpdateEvent::Finished { success, message } => {
                                    if success {
                                        app.update_status = UpdateStatus::Success(message);
                                    } else {
                                        app.update_status = UpdateStatus::Error(message);
                                    }
                                    finished = true;
                                }
                            }
                        }
                        if disconnected && !finished {
                            app.update_status = UpdateStatus::Error(
                                "La actualización se interrumpió inesperadamente.".to_string(),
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
                        .timer(Duration::from_millis(60))
                        .await;
                }
            }
        })
        .detach();
    }

    fn cancel_download(&mut self, cx: &mut Context<Self>) {
        if let Some(handle) = self.cancel_handle.take() {
            handle.cancel();
            self.push_log("Cancelando descarga...".to_string());
            cx.notify();
        }
    }

    fn push_log(&mut self, line: String) {
        self.logs.push(line);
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

    fn set_preset_dir(&mut self, path: Option<std::path::PathBuf>, window: &mut Window, cx: &mut Context<Self>) {
        if let Some(p) = path {
            let s = p.to_string_lossy().to_string();
            self.config.output_dir = s.clone();
            self.config.save();
            self.output_dir_input.update(cx, |input, cx| {
                input.set_value(s, window, cx);
            });
            cx.notify();
        }
    }

    fn paste_url_from_clipboard(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        if let Some(item) = cx.read_from_clipboard()
            && let Some(text) = item.text()
        {
            let cleaned = text.trim().to_string();
            self.url_input.update(cx, |input, cx| {
                input.set_value(cleaned, window, cx);
            });
            cx.notify();
        }
    }

    fn render_runtime_badge(&self) -> impl IntoElement {
        match &self.runtime {
            RuntimeStatus::Preparing => div()
                .px_3()
                .py_1()
                .rounded_full()
                .bg(rgb(0x2a2414))
                .border_1()
                .border_color(rgb(0x6b5314))
                .text_xs()
                .text_color(rgb(0xf5c451))
                .child("Iniciando..."),
            RuntimeStatus::Ready(_) => div()
                .px_3()
                .py_1()
                .rounded_full()
                .bg(rgb(0x122b20))
                .border_1()
                .border_color(rgb(0x1f6b47))
                .text_xs()
                .text_color(rgb(0x52e09b))
                .child("● Listo"),
            RuntimeStatus::Failed(_) => div()
                .px_3()
                .py_1()
                .rounded_full()
                .bg(rgb(0x331619))
                .border_1()
                .border_color(rgb(0x8c2832))
                .text_xs()
                .text_color(rgb(0xff7b88))
                .child("● Error al iniciar"),
        }
    }

    fn render_platform_badge(&self, raw_url: &str) -> Option<Div> {
        let trimmed = raw_url.trim();
        if trimmed.is_empty() {
            return None;
        }

        let platform = DetectedPlatform::detect(trimmed);
        let (bg, border, fg) = match platform {
            DetectedPlatform::YouTube => (0x361519, 0x8f2430, 0xff6b7a),
            DetectedPlatform::Twitter => (0x132638, 0x226699, 0x5cc3ff),
            DetectedPlatform::Instagram => (0x36172d, 0x992b78, 0xff7ad9),
            DetectedPlatform::Other => (0x1e2238, 0x455099, 0x99a8ff),
            DetectedPlatform::Invalid => (0x2e2315, 0x7d5822, 0xf2b95c),
        };

        Some(
            div()
                .px_2p5()
                .py_1()
                .rounded_md()
                .bg(rgb(bg))
                .border_1()
                .border_color(rgb(border))
                .text_xs()
                .font_weight(FontWeight::SEMIBOLD)
                .text_color(rgb(fg))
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
            .rounded_md()
            .cursor_pointer()
            .bg(if checked { rgb(0x1a2636) } else { rgb(0x161922) })
            .border_1()
            .border_color(if checked { rgb(0x2e5b8f) } else { rgb(0x262b38) })
            .on_click(cx.listener(move |this, _, _, cx| {
                on_toggle(this, cx);
                this.config.save();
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
                    .bg(if checked { rgb(0x3b82f6) } else { rgb(0x232836) })
                    .border_1()
                    .border_color(if checked { rgb(0x60a5fa) } else { rgb(0x3d465c) })
                    .text_xs()
                    .text_color(rgb(0xffffff))
                    .child(if checked { "✓" } else { "" }),
            )
            .child(div().text_sm().text_color(rgb(0xdbe3f0)).child(label))
    }
}

fn section_card() -> Div {
    div()
        .flex()
        .flex_col()
        .gap_3()
        .p_4()
        .rounded_xl()
        .bg(rgb(0x13161f))
        .border_1()
        .border_color(rgb(0x232838))
}

fn section_label(text: &'static str) -> impl IntoElement {
    div()
        .text_xs()
        .font_weight(FontWeight::SEMIBOLD)
        .text_color(rgb(0x8c97ad))
        .child(text)
}

impl Render for DownloadAnyApp {
    fn render(&mut self, _window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        let current_url = self.url_input.read(cx).value().to_string();
        let is_running = self.status == DownloadStatus::Running;
        let is_updating = self.update_status == UpdateStatus::Updating;
        let is_ready = matches!(self.runtime, RuntimeStatus::Ready(_));
        let is_audio_only = self.config.mode == DownloadMode::AudioOnly;

        // Mode chips
        let mode_row = div().flex().flex_wrap().gap_2().children(
            DownloadMode::ALL.iter().copied().map(|mode| {
                let selected = self.config.mode == mode;
                let mut btn = Button::new(SharedString::from(format!("mode-{mode:?}")))
                    .label(mode.label())
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.config.mode = mode;
                        this.config.save();
                        cx.notify();
                    }));
                if selected {
                    btn = btn.primary();
                }
                btn
            }),
        );

        // Quality chips
        let quality_row = div().flex().flex_wrap().gap_2().children(
            VideoQuality::ALL.iter().copied().map(|q| {
                let selected = self.config.quality == q;
                let mut btn = Button::new(SharedString::from(format!("qual-{q:?}")))
                    .label(q.label())
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.config.quality = q;
                        this.config.save();
                        cx.notify();
                    }));
                if selected {
                    btn = btn.primary();
                }
                btn
            }),
        );

        // Container chips
        let container_row = div().flex().flex_wrap().gap_2().children(
            VideoContainer::ALL.iter().copied().map(|c| {
                let selected = self.config.video_container == c;
                let mut btn = Button::new(SharedString::from(format!("cont-{c:?}")))
                    .label(c.label())
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.config.video_container = c;
                        this.config.save();
                        cx.notify();
                    }));
                if selected {
                    btn = btn.primary();
                }
                btn
            }),
        );

        // Audio format chips
        let audio_row = div().flex().flex_wrap().gap_2().children(
            AudioFormat::ALL.iter().copied().map(|af| {
                let selected = self.config.audio_format == af;
                let mut btn = Button::new(SharedString::from(format!("aud-{af:?}")))
                    .label(af.label())
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.config.audio_format = af;
                        this.config.save();
                        cx.notify();
                    }));
                if selected {
                    btn = btn.primary();
                }
                btn
            }),
        );

        // Cookies browser chips
        let cookies_row = div().flex().flex_wrap().gap_2().children(
            CookiesBrowser::ALL.iter().copied().map(|browser| {
                let selected = self.config.cookies_browser == browser;
                let mut btn = Button::new(SharedString::from(format!("cookie-{browser:?}")))
                    .label(browser.label())
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.config.cookies_browser = browser;
                        this.config.save();
                        cx.notify();
                    }));
                if selected {
                    btn = btn.primary();
                }
                btn
            }),
        );

        // Update banner
        let update_banner = match &self.update_status {
            UpdateStatus::Idle => None,
            UpdateStatus::Updating => Some(
                div()
                    .px_3()
                    .py_2()
                    .rounded_md()
                    .bg(rgb(0x132238))
                    .border_1()
                    .border_color(rgb(0x28568f))
                    .text_sm()
                    .text_color(rgb(0x7cc0ff))
                    .child("Buscando actualizaciones..."),
            ),
            UpdateStatus::Success(msg) => Some(
                div()
                    .flex()
                    .items_center()
                    .justify_between()
                    .gap_3()
                    .px_3()
                    .py_2()
                    .rounded_md()
                    .bg(rgb(0x11291e))
                    .border_1()
                    .border_color(rgb(0x216b48))
                    .text_sm()
                    .text_color(rgb(0x63e6a6))
                    .child(div().flex_1().child(msg.clone()))
                    .child(
                        div()
                            .id("dismiss-update-success")
                            .px_2()
                            .py_0p5()
                            .rounded_sm()
                            .cursor_pointer()
                            .text_sm()
                            .font_weight(FontWeight::BOLD)
                            .text_color(rgb(0x63e6a6))
                            .hover(|s| s.bg(rgb(0x1a3d2d)))
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.update_status = UpdateStatus::Idle;
                                cx.notify();
                            }))
                            .child("×"),
                    ),
            ),
            UpdateStatus::Error(msg) => Some(
                div()
                    .flex()
                    .items_center()
                    .justify_between()
                    .gap_3()
                    .px_3()
                    .py_2()
                    .rounded_md()
                    .bg(rgb(0x33161a))
                    .border_1()
                    .border_color(rgb(0x8c2a36))
                    .text_sm()
                    .text_color(rgb(0xff808d))
                    .child(div().flex_1().child(msg.clone()))
                    .child(
                        div()
                            .id("dismiss-update-error")
                            .px_2()
                            .py_0p5()
                            .rounded_sm()
                            .cursor_pointer()
                            .text_sm()
                            .font_weight(FontWeight::BOLD)
                            .text_color(rgb(0xff808d))
                            .hover(|s| s.bg(rgb(0x4d2026)))
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.update_status = UpdateStatus::Idle;
                                cx.notify();
                            }))
                            .child("×"),
                    ),
            ),
        };

        // Status banner
        let status_banner = match &self.status {
            DownloadStatus::Idle => None,
            DownloadStatus::Running => Some(
                div()
                    .px_3()
                    .py_2()
                    .rounded_md()
                    .bg(rgb(0x132238))
                    .border_1()
                    .border_color(rgb(0x28568f))
                    .text_sm()
                    .text_color(rgb(0x7cc0ff))
                    .child(format!(
                        "Descargando... {:.1}%{}{}{}",
                        self.progress_percent,
                        if self.progress_speed.is_empty() {
                            String::new()
                        } else {
                            format!(" · {}", self.progress_speed)
                        },
                        if self.progress_eta.is_empty() {
                            String::new()
                        } else {
                            format!(" · ETA {}", self.progress_eta)
                        },
                        if self.progress_total.is_empty() {
                            String::new()
                        } else {
                            format!(" · {}", self.progress_total)
                        },
                    )),
            ),
            DownloadStatus::Success(msg) => Some(
                div()
                    .px_3()
                    .py_2()
                    .rounded_md()
                    .bg(rgb(0x11291e))
                    .border_1()
                    .border_color(rgb(0x216b48))
                    .text_sm()
                    .text_color(rgb(0x63e6a6))
                    .child(msg.clone()),
            ),
            DownloadStatus::Error(msg) => Some(
                div()
                    .px_3()
                    .py_2()
                    .rounded_md()
                    .bg(rgb(0x33161a))
                    .border_1()
                    .border_color(rgb(0x8c2a36))
                    .text_sm()
                    .text_color(rgb(0xff808d))
                    .child(msg.clone()),
            ),
        };

        div()
            .size_full()
            .flex()
            .flex_col()
            .bg(rgb(0x0c0e14))
            .text_color(rgb(0xe8edf5))
            .child(
                // Top Header Bar
                div()
                    .flex()
                    .items_center()
                    .justify_between()
                    .px_6()
                    .py_4()
                    .border_b_1()
                    .border_color(rgb(0x1e2230))
                    .bg(rgb(0x10131c))
                    .child(
                        div()
                            .flex()
                            .flex_col()
                            .gap_0p5()
                            .child(
                                div()
                                    .text_lg()
                                    .font_weight(FontWeight::BOLD)
                                    .text_color(rgb(0xf4f7fc))
                                    .child("Download Any"),
                            )
                            .child(
                                div()
                                    .text_xs()
                                    .text_color(rgb(0x8590a6))
                                    .child("Descargá videos y audios de YouTube, Twitter e Instagram"),
                            ),
                    )
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap_2p5()
                            .child(
                                Button::new("update-btn")
                                    .label(if is_updating {
                                        "Actualizando..."
                                    } else {
                                        "Actualizar"
                                    })
                                    .disabled(is_updating || is_running || !is_ready)
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.trigger_update(cx);
                                    })),
                            )
                            .child(self.render_runtime_badge()),
                    ),
            )
            .child(
                // Scrollable Main Body
                div()
                    .id("main-scroll")
                    .flex_1()
                    .overflow_y_scroll()
                    .p_6()
                    .flex()
                    .flex_col()
                    .gap_4()
                    .children(update_banner)
                    // 1. Direct URL Input Card
                    .child(
                        section_card()
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .justify_between()
                                    .child(section_label("ENLACE"))
                                    .children(self.render_platform_badge(&current_url)),
                            )
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap_2()
                                    .child(div().flex_1().child(Input::new(&self.url_input)))
                                    .child(
                                        Button::new("paste-btn")
                                            .label("Pegar")
                                            .on_click(cx.listener(|this, _, window, cx| {
                                                this.paste_url_from_clipboard(window, cx);
                                            })),
                                    )
                                    .child(if is_running {
                                        Button::new("cancel-btn")
                                            .danger()
                                            .label("Cancelar")
                                            .on_click(cx.listener(|this, _, _, cx| {
                                                this.cancel_download(cx);
                                            }))
                                    } else {
                                        Button::new("download-btn")
                                            .primary()
                                            .label("Descargar")
                                            .on_click(cx.listener(|this, _, _, cx| {
                                                this.trigger_download(cx);
                                            }))
                                    }),
                            )
                            .when(
                                DetectedPlatform::detect(&current_url) == DetectedPlatform::YouTube,
                                |this| {
                                    this.child(self.render_toggle_row(
                                        "opt-yt-playlist",
                                        "¿Descargar la playlist completa?",
                                        self.download_youtube_playlist,
                                        |this, _| {
                                            this.download_youtube_playlist =
                                                !this.download_youtube_playlist;
                                        },
                                        cx,
                                    ))
                                },
                            )
                            .when(is_running || self.progress_percent > 0.0, |this| {
                                this.child(
                                    Progress::new("download-progress")
                                        .value(self.progress_percent),
                                )
                            })
                            .children(status_banner),
                    )
                    // 2. Format & Quality Card
                    .child(
                        section_card()
                            .child(section_label("FORMATO"))
                            .child(mode_row)
                            .when(!is_audio_only, |this| {
                                this.child(
                                    div()
                                        .flex()
                                        .flex_col()
                                        .gap_2()
                                        .pt_1()
                                        .child(section_label("CALIDAD"))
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
                            .when(is_audio_only, |this| {
                                this.child(
                                    div()
                                        .flex()
                                        .flex_col()
                                        .gap_2()
                                        .pt_1()
                                        .child(section_label("FORMATO DE AUDIO"))
                                        .child(audio_row),
                                )
                            }),
                    )
                    // 3. Destination Card
                    .child(
                        section_card()
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .justify_between()
                                    .child(section_label("GUARDAR EN"))
                                    .child(
                                        div()
                                            .flex()
                                            .gap_1p5()
                                            .child(
                                                Button::new("dir-downloads")
                                                    .label("Descargas")
                                                    .on_click(cx.listener(|this, _, window, cx| {
                                                        this.set_preset_dir(
                                                            Some(DownloadConfig::default_download_dir()),
                                                            window,
                                                            cx,
                                                        );
                                                    })),
                                            )
                                            .child(
                                                Button::new("dir-videos")
                                                    .label("Videos")
                                                    .on_click(cx.listener(|this, _, window, cx| {
                                                        this.set_preset_dir(dirs::video_dir(), window, cx);
                                                    })),
                                            )
                                            .child(
                                                Button::new("dir-music")
                                                    .label("Música")
                                                    .on_click(cx.listener(|this, _, window, cx| {
                                                        this.set_preset_dir(dirs::audio_dir(), window, cx);
                                                    })),
                                            ),
                                    ),
                            )
                            .child(Input::new(&self.output_dir_input)),
                    )
                    // 4. Options Card
                    .child(
                        section_card()
                            .child(section_label("OPCIONES"))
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
                                                    !this.config.embed_thumbnail
                                            },
                                            cx,
                                        )
                                        .into_any_element()
                                    } else {
                                        div()
                                            .flex()
                                            .items_center()
                                            .gap_2p5()
                                            .px_3()
                                            .py_2()
                                            .rounded_md()
                                            .bg(rgb(0x13161e))
                                            .border_1()
                                            .border_color(rgb(0x222633))
                                            .text_sm()
                                            .text_color(rgb(0x6e788c))
                                            .child("Portada no compatible con este formato")
                                            .into_any_element()
                                    })
                                    .child(self.render_toggle_row(
                                        "opt-meta",
                                        "Incluir información del video",
                                        self.config.embed_metadata,
                                        |this, _| this.config.embed_metadata = !this.config.embed_metadata,
                                        cx,
                                    ))
                                    .child(self.render_toggle_row(
                                        "opt-subs",
                                        "Descargar subtítulos",
                                        self.config.download_subtitles,
                                        |this, _| this.config.download_subtitles = !this.config.download_subtitles,
                                        cx,
                                    ))
                                    .child(self.render_toggle_row(
                                        "opt-embed-subs",
                                        "Incrustar subtítulos en el video",
                                        self.config.embed_subtitles,
                                        |this, _| this.config.embed_subtitles = !this.config.embed_subtitles,
                                        cx,
                                    ))
                                    .child(self.render_toggle_row(
                                        "opt-sponsorblock",
                                        "Saltar anuncios integrados",
                                        self.config.sponsorblock_remove,
                                        |this, _| this.config.sponsorblock_remove = !this.config.sponsorblock_remove,
                                        cx,
                                    )),
                            )
                            .when(self.config.download_subtitles, |this| {
                                this.child(
                                    div()
                                        .flex()
                                        .flex_col()
                                        .gap_1()
                                        .child(div().text_xs().text_color(rgb(0x7c869c)).child("Idiomas de subtítulos"))
                                        .child(Input::new(&self.subtitle_langs_input)),
                                )
                            })
                            .child(
                                div()
                                    .flex()
                                    .flex_col()
                                    .gap_2()
                                    .pt_1()
                                    .child(section_label("SESIÓN DEL NAVEGADOR (OPCIONAL, PARA CONTENIDO PRIVADO)"))
                                    .child(cookies_row),
                            )
                            .child(
                                div()
                                    .pt_1()
                                    .flex()
                                    .items_center()
                                    .justify_between()
                                    .child(
                                        Button::new("toggle-advanced")
                                            .label(if self.show_advanced {
                                                "Menos opciones ▲"
                                            } else {
                                                "Más opciones ▼"
                                            })
                                            .on_click(cx.listener(|this, _, _, cx| {
                                                this.show_advanced = !this.show_advanced;
                                                cx.notify();
                                            })),
                                    ),
                            )
                            .when(self.show_advanced, |this| {
                                this.child(
                                    div()
                                        .flex()
                                        .flex_col()
                                        .gap_3()
                                        .pt_1()
                                        .child(
                                            div()
                                                .flex()
                                                .flex_col()
                                                .gap_1()
                                                .child(div().text_xs().text_color(rgb(0x7c869c)).child("Nombre del archivo"))
                                                .child(Input::new(&self.output_template_input)),
                                        )
                                        .child(
                                            div()
                                                .flex()
                                                .gap_3()
                                                .child(
                                                    div()
                                                        .w_56()
                                                        .flex()
                                                        .flex_col()
                                                        .gap_1()
                                                        .child(div().text_xs().text_color(rgb(0x7c869c)).child("Límite de velocidad"))
                                                        .child(Input::new(&self.rate_limit_input)),
                                                )
                                                .child(
                                                    div()
                                                        .flex_1()
                                                        .flex()
                                                        .flex_col()
                                                        .gap_1()
                                                        .child(div().text_xs().text_color(rgb(0x7c869c)).child("Opciones personalizadas"))
                                                        .child(Input::new(&self.extra_args_input)),
                                                ),
                                        ),
                                )
                            }),
                    )
                    // 5. Collapsible Output / Logs Card (closed by default)
                    .when(!self.logs.is_empty(), |this| {
                        let log_count = self.logs.len();
                        let logs_copied = self.logs_copied;
                        let recent_logs: Vec<String> = self
                            .logs
                            .iter()
                            .rev()
                            .take(60)
                            .rev()
                            .cloned()
                            .collect();
                        this.child(
                            section_card()
                                .child(
                                    div()
                                        .flex()
                                        .items_center()
                                        .justify_between()
                                        .gap_2()
                                        .child(
                                            Button::new("toggle-logs")
                                                .label(if self.show_logs {
                                                    format!("Ocultar registro ({log_count}) ▲")
                                                } else {
                                                    format!("Ver registro ({log_count}) ▼")
                                                })
                                                .on_click(cx.listener(|this, _, _, cx| {
                                                    this.show_logs = !this.show_logs;
                                                    cx.notify();
                                                })),
                                        )
                                        .child(
                                            div()
                                                .flex()
                                                .items_center()
                                                .gap_2()
                                                .child(
                                                    Button::new("copy-logs")
                                                        .label(if logs_copied {
                                                            "Copiado ✓"
                                                        } else {
                                                            "Copiar registro"
                                                        })
                                                        .on_click(cx.listener(|this, _, _, cx| {
                                                            this.copy_logs_to_clipboard(cx);
                                                        })),
                                                )
                                                .when(self.show_logs, |row| {
                                                    row.child(
                                                        Button::new("clear-logs")
                                                            .label("Limpiar")
                                                            .on_click(cx.listener(
                                                                |this, _, _, cx| {
                                                                    this.logs.clear();
                                                                    this.show_logs = false;
                                                                    this.logs_copied = false;
                                                                    cx.notify();
                                                                },
                                                            )),
                                                    )
                                                }),
                                        ),
                                )
                                .when(self.show_logs, |card| {
                                    #[cfg(windows)]
                                    let log_font = "Consolas";
                                    #[cfg(not(windows))]
                                    let log_font = "monospace";
                                    card.child(
                                        div()
                                            .flex()
                                            .flex_col()
                                            .gap_1()
                                            .p_3()
                                            .rounded_md()
                                            .bg(rgb(0x090b10))
                                            .border_1()
                                            .border_color(rgb(0x1d2230))
                                            .font_family(log_font)
                                            .text_xs()
                                            .text_color(rgb(0xaab4c8))
                                            .children(
                                                recent_logs.into_iter().map(|line| div().child(line)),
                                            ),
                                    )
                                }),
                        )
                    }),
            )
    }
}
