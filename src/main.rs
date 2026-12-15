#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod bundled;
mod changelog;
mod config;
mod cookies;
mod history;
mod trimmer;
mod ui;
mod updater;
mod ytdlp;

use gpui::*;
use gpui_component::Root;
use gpui_component::theme::{Theme, ThemeMode};
use std::sync::Arc;
use ui::DownloadAnyApp;

pub(crate) const APP_ICON_PNG: &[u8] = include_bytes!("../assets/icon.png");
pub(crate) const APP_ICON_UI_PNG: &[u8] = include_bytes!("../assets/icon-ui.png");

const LINUX_APP_ID: &str = "io.github.leaandroo.downloadany";

fn load_window_icon() -> Option<Arc<image::RgbaImage>> {
    image::load_from_memory_with_format(APP_ICON_PNG, image::ImageFormat::Png)
        .ok()
        .map(|img| Arc::new(img.to_rgba8()))
}

#[cfg(target_os = "linux")]
fn ensure_linux_desktop_icon() {
    let Some(data_dir) = dirs::data_local_dir() else {
        return;
    };

    // Clean up legacy `download-any` desktop/icon entries whose hyphenated name caused
    // KDE Breeze to fall back to the generic `download` symbolic icon.
    let _ = std::fs::remove_file(data_dir.join("applications").join("download-any.desktop"));
    let _ = std::fs::remove_file(
        data_dir
            .join("icons")
            .join("hicolor")
            .join("512x512")
            .join("apps")
            .join("download-any.png"),
    );

    let app_data_dir = data_dir.join("download-any");
    let icon_path = app_data_dir.join("icon.png");
    let mut updated = false;

    let needs_icon = std::fs::read(&icon_path)
        .map(|existing| existing != APP_ICON_PNG)
        .unwrap_or(true);
    if needs_icon && std::fs::create_dir_all(&app_data_dir).is_ok() {
        if std::fs::write(&icon_path, APP_ICON_PNG).is_ok() {
            updated = true;
        }
    }

    // Also install under hicolor as `download_any.png` (matching the binary name without `-`)
    // so KDE Plasma System Monitor resolves the real icon in its Processes tab.
    let hicolor_dir = data_dir
        .join("icons")
        .join("hicolor")
        .join("512x512")
        .join("apps");
    let hicolor_icon = hicolor_dir.join("download_any.png");
    let needs_hicolor = std::fs::read(&hicolor_icon)
        .map(|existing| existing != APP_ICON_PNG)
        .unwrap_or(true);
    if needs_hicolor && std::fs::create_dir_all(&hicolor_dir).is_ok() {
        if std::fs::write(&hicolor_icon, APP_ICON_PNG).is_ok() {
            updated = true;
        }
    }

    let apps_dir = data_dir.join("applications");
    let desktop_path = apps_dir.join(format!("{LINUX_APP_ID}.desktop"));
    if let Ok(exe) = std::env::current_exe()
        && std::fs::create_dir_all(&apps_dir).is_ok()
    {
        let exe_escaped = exe.to_string_lossy().replace('"', "\\\"");
        let icon_abs = icon_path.to_string_lossy();
        let content = format!(
            "[Desktop Entry]\n\
             Type=Application\n\
             Name=Download Any\n\
             Comment=Descargador local de videos y audios\n\
             Exec=\"{exe_escaped}\"\n\
             Icon={icon_abs}\n\
             StartupWMClass={LINUX_APP_ID}\n\
             Terminal=false\n\
             Categories=AudioVideo;Network;\n"
        );
        let needs_desktop = std::fs::read_to_string(&desktop_path)
            .map(|existing| existing != content)
            .unwrap_or(true);
        if needs_desktop && std::fs::write(&desktop_path, content).is_ok() {
            updated = true;
        }
    }

    if updated {
        // Best-effort refresh of KDE Plasma's service cache so the taskbar picks up the icon immediately.
        let _ = std::process::Command::new("kbuildsycoca6")
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status();
    }
}

fn main() {
    updater::cleanup_stale_old_exe();

    // Support `--check-runtime` CLI flag for automated verification without opening a GUI window.
    if std::env::args().any(|a| a == "--check-runtime") {
        #[cfg(windows)]
        {
            unsafe extern "system" {
                fn AttachConsole(dw_process_id: u32) -> i32;
            }
            unsafe {
                let _ = AttachConsole(u32::MAX);
            }
        }
        match bundled::BundledRuntime::prepare() {
            Ok(rt) => {
                let ver = ytdlp::query_bundled_version(&rt);
                println!("OK: runtime={:?} hash={}", rt.source, rt.bundle_hash);
                println!("yt-dlp: {} (v{})", rt.ytdlp_path.display(), ver);
                println!("ffmpeg: {}", rt.ffmpeg_path.display());
                println!("ffprobe: {}", rt.ffprobe_path.display());
                match &rt.qjs_path {
                    Some(qjs) => println!("qjs: {}", qjs.display()),
                    None => println!("qjs: (no empaquetado)"),
                }
                std::process::exit(0);
            }
            Err(err) => {
                eprintln!("ERROR: {err:#}");
                std::process::exit(1);
            }
        }
    }

    #[cfg(target_os = "linux")]
    ensure_linux_desktop_icon();

    let app = Application::with_platform(gpui_platform::current_platform(false));

    app.run(move |cx| {
        gpui_component::init(cx);
        Theme::change(ThemeMode::Dark, None, cx);

        let bounds = Bounds::centered(None, size(px(880.0), px(580.0)), cx);

        cx.spawn(async move |cx| {
            let options = WindowOptions {
                window_bounds: Some(WindowBounds::Windowed(bounds)),
                app_id: Some(LINUX_APP_ID.to_string()),
                icon: load_window_icon(),
                titlebar: Some(TitlebarOptions {
                    title: Some(SharedString::from("Download Any")),
                    ..Default::default()
                }),
                ..Default::default()
            };

            cx.open_window(options, |window, cx| {
                let view = cx.new(|cx| DownloadAnyApp::new(window, cx));
                cx.new(|cx| Root::new(view, window, cx))
            })
            .await?;

            Ok::<_, anyhow::Error>(())
        })
        .detach();
    });
}
