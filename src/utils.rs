use std::ffi::{OsStr, OsString};
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};

/// Creates a `Command` that suppresses console windows on Windows (`CREATE_NO_WINDOW`).
#[cfg(windows)]
pub fn hidden_command(program: impl AsRef<OsStr>) -> Command {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let mut cmd = Command::new(program);
    cmd.creation_flags(CREATE_NO_WINDOW);
    cmd
}

/// Creates a `Command` (no extra flags required outside Windows).
#[cfg(not(windows))]
pub fn hidden_command(program: impl AsRef<OsStr>) -> Command {
    Command::new(program)
}

/// Force-terminates a child process and its process tree on Windows.
pub fn kill_process_tree(child: &mut Child) {
    #[cfg(windows)]
    {
        let pid = child.id().to_string();
        let _ = hidden_command("taskkill")
            .args(["/PID", &pid, "/T", "/F"])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
    }
    let _ = child.kill();
}

/// Opens a file or directory using the operating system's default handler.
pub fn open_path_in_os(path: &Path, is_dir: bool) {
    #[cfg(target_os = "linux")]
    {
        let _ = is_dir;
        let _ = Command::new("xdg-open")
            .arg(path)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
    }
    #[cfg(target_os = "macos")]
    {
        let _ = is_dir;
        let _ = Command::new("open")
            .arg(path)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
    }
    #[cfg(windows)]
    {
        let mut cmd = if is_dir {
            let mut c = hidden_command("explorer");
            c.arg(path);
            c
        } else {
            let mut c = hidden_command("cmd");
            c.args(["/C", "start", ""]).arg(path);
            c
        };
        let _ = cmd
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
    }
}

/// Returns `<path>.old` (preserving full OsString encoding).
pub fn old_path_for(path: &Path) -> PathBuf {
    let mut raw: OsString = path.as_os_str().to_os_string();
    raw.push(".old");
    PathBuf::from(raw)
}

/// Best-effort removal of `<path>.old` left behind by Windows self-updates.
pub fn remove_stale_old_for(path: &Path) {
    let _ = fs::remove_file(old_path_for(path));
}

/// Returns true if `path` has a `.gif` extension (ASCII case-insensitive).
pub fn is_gif_path(path: &Path) -> bool {
    path.extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case("gif"))
}

/// Returns a non-colliding file path in `dir` named `<stem>.<ext>` or `<stem> (N).<ext>`.
/// If `allow_same_as` matches the initial `<stem>.<ext>`, returns it directly without numbering.
pub fn unique_numbered_path(
    dir: &Path,
    stem: &str,
    ext: &str,
    allow_same_as: Option<&Path>,
) -> PathBuf {
    let mut candidate = dir.join(format!("{stem}.{ext}"));
    if !candidate.exists() || allow_same_as.is_some_and(|same| candidate == same) {
        return candidate;
    }

    let mut counter = 1u32;
    loop {
        candidate = dir.join(format!("{stem} ({counter}).{ext}"));
        if !candidate.exists() {
            return candidate;
        }
        counter += 1;
    }
}
