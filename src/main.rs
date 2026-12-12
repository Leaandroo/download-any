#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod bundled;
mod config;
mod ui;
mod ytdlp;

use gpui::*;
use gpui_component::Root;
use gpui_component::theme::{Theme, ThemeMode};
use ui::DownloadAnyApp;

fn main() {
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

    let app = Application::with_platform(gpui_platform::current_platform(false));

    app.run(move |cx| {
        gpui_component::init(cx);
        Theme::change(ThemeMode::Dark, None, cx);

        let bounds = Bounds::centered(None, size(px(900.0), px(760.0)), cx);

        cx.spawn(async move |cx| {
            let options = WindowOptions {
                window_bounds: Some(WindowBounds::Windowed(bounds)),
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
