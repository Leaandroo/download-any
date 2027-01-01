#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod bundled;
mod changelog;
mod config;
mod cookies;
mod diagnostics;
mod history;
mod queue;
mod trimmer;
mod ui;
mod updater;
mod utils;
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
fn sync_file_bytes(path: &std::path::Path, bytes: &[u8]) -> bool {
    let needs_write = std::fs::read(path)
        .map(|existing| existing != bytes)
        .unwrap_or(true);
    if !needs_write {
        return false;
    }
    if let Some(parent) = path.parent()
        && std::fs::create_dir_all(parent).is_err()
    {
        return false;
    }
    std::fs::write(path, bytes).is_ok()
}

/// Escapes an executable path for a FreeDesktop `.desktop` `Exec=` key.
///
/// Per the Desktop Entry Specification:
/// 1. Inside double-quoted arguments, `"`, `` ` ``, `$`, and `\` must be escaped with `\`.
/// 2. Percent signs must be doubled (`%%`) so they are not expanded as field codes.
/// 3. Finally, because `Exec=` is a `string` value, backslashes are escaped again (`\\`).
#[cfg(any(target_os = "linux", test))]
fn format_desktop_exec_value(exe: &str) -> String {
    let mut quoted_arg = String::with_capacity(exe.len() + 8);
    quoted_arg.push('"');
    for ch in exe.chars() {
        match ch {
            '"' | '`' | '$' | '\\' => {
                quoted_arg.push('\\');
                quoted_arg.push(ch);
            }
            '%' => quoted_arg.push_str("%%"),
            other => quoted_arg.push(other),
        }
    }
    quoted_arg.push('"');

    // Escape for the `.desktop` string layer (`\` -> `\\`, control chars stripped).
    let mut desktop_val = String::with_capacity(quoted_arg.len() + 8);
    for ch in quoted_arg.chars() {
        match ch {
            '\\' => desktop_val.push_str("\\\\"),
            '\n' | '\r' | '\0' => {}
            other => desktop_val.push(other),
        }
    }
    desktop_val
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

    let icon_path = data_dir.join("download-any").join("icon.png");
    let mut updated = sync_file_bytes(&icon_path, APP_ICON_PNG);

    // Also install under hicolor as `download_any.png` (matching the binary name without `-`)
    // so KDE Plasma System Monitor resolves the real icon in its Processes tab.
    let hicolor_icon = data_dir
        .join("icons")
        .join("hicolor")
        .join("512x512")
        .join("apps")
        .join("download_any.png");
    updated |= sync_file_bytes(&hicolor_icon, APP_ICON_PNG);

    let desktop_path = data_dir
        .join("applications")
        .join(format!("{LINUX_APP_ID}.desktop"));
    let exe_path = updater::startup_exe_path()
        .map(std::path::Path::to_path_buf)
        .or_else(|| std::env::current_exe().ok());
    if let Some(exe) = exe_path {
        let exec_value = format_desktop_exec_value(&exe.to_string_lossy());
        let icon_abs = icon_path.to_string_lossy();
        let content = format!(
            "[Desktop Entry]\n\
             Type=Application\n\
             Name=Download Any\n\
             Comment=Descargador local de videos y audios\n\
             Exec={exec_value}\n\
             Icon={icon_abs}\n\
             StartupWMClass={LINUX_APP_ID}\n\
             Terminal=false\n\
             Categories=AudioVideo;Network;\n"
        );
        updated |= sync_file_bytes(&desktop_path, content.as_bytes());
    }

    if updated {
        // Best-effort refresh of KDE Plasma's service cache asynchronously so startup is never blocked.
        std::thread::spawn(|| {
            if let Ok(mut child) = std::process::Command::new("kbuildsycoca6")
                .stdin(std::process::Stdio::null())
                .stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null())
                .spawn()
            {
                let _ = child.wait();
            }
        });
    }
}

fn main() {
    updater::capture_startup_exe_path();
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
                window_min_size: Some(size(px(760.0), px(520.0))),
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

#[cfg(test)]
mod tests {
    use super::format_desktop_exec_value;

    #[test]
    fn desktop_exec_escapes_percent_backslashes_and_special_chars() {
        assert_eq!(
            format_desktop_exec_value("/usr/local/bin/download_any"),
            "\"/usr/local/bin/download_any\""
        );
        assert_eq!(
            format_desktop_exec_value("/home/user/100% apps/download_any"),
            "\"/home/user/100%% apps/download_any\""
        );
        assert_eq!(
            format_desktop_exec_value(r#"/opt/a\b/"c"/$d/`e`/app"#),
            r#""/opt/a\\\\b/\\"c\\"/\\$d/\\`e\\`/app""#
        );
    }
}
