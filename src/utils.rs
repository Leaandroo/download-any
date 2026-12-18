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

/// Configures a `Command` to start in its own process group on Unix so the entire
/// process tree (including PyInstaller children, ffmpeg, qjs, or browser workers)
/// can be terminated cleanly without affecting the parent application.
#[cfg(unix)]
pub fn configure_process_group(cmd: &mut Command) {
    use std::os::unix::process::CommandExt;
    cmd.process_group(0);
}

/// No-op outside Unix (Windows uses `taskkill /T` to terminate process trees).
#[cfg(not(unix))]
pub fn configure_process_group(_cmd: &mut Command) {}

#[cfg(unix)]
unsafe extern "C" {
    fn kill(pid: i32, sig: i32) -> i32;
    fn getpgid(pid: i32) -> i32;
}

#[cfg(target_os = "linux")]
fn collect_descendant_pids(root_pid: u32) -> Vec<u32> {
    use std::collections::HashSet;

    fn visit(pid: u32, visited: &mut HashSet<u32>, out: &mut Vec<u32>) {
        let task_dir = format!("/proc/{pid}/task");
        let Ok(entries) = fs::read_dir(&task_dir) else {
            return;
        };
        for entry in entries.flatten() {
            let children_path = entry.path().join("children");
            let Ok(text) = fs::read_to_string(children_path) else {
                continue;
            };
            for tok in text.split_whitespace() {
                if let Ok(child_pid) = tok.parse::<u32>()
                    && visited.insert(child_pid)
                {
                    visit(child_pid, visited, out);
                    out.push(child_pid);
                }
            }
        }
    }

    let mut visited = HashSet::new();
    visited.insert(root_pid);
    let mut out = Vec::new();
    visit(root_pid, &mut visited, &mut out);
    out
}

#[cfg(unix)]
fn signal_process_tree(child: &Child, sig: i32) {
    let pid = child.id();
    let Ok(pid_i32) = i32::try_from(pid) else {
        return;
    };
    if pid_i32 <= 0 {
        return;
    }

    #[cfg(target_os = "linux")]
    let descendants = collect_descendant_pids(pid);

    // SAFETY: `getpgid` and `kill` are standard POSIX syscalls. We only signal
    // `-pid_i32` when `pid_i32` is confirmed to be the leader of its own process
    // group (created via `configure_process_group`), so the parent app's process
    // group is never targeted.
    unsafe {
        if getpgid(pid_i32) == pid_i32 {
            let _ = kill(-pid_i32, sig);
        }
        #[cfg(target_os = "linux")]
        for desc_pid in descendants {
            if let Ok(d) = i32::try_from(desc_pid)
                && d > 0
            {
                let _ = kill(d, sig);
            }
        }
        let _ = kill(pid_i32, sig);
    }
}

/// Sends a graceful termination signal (`SIGTERM`) to a child process and its
/// process tree on Unix, or force-terminates it on Windows.
pub fn terminate_process_tree(child: &mut Child) {
    #[cfg(unix)]
    {
        const SIGTERM: i32 = 15;
        signal_process_tree(child, SIGTERM);
    }
    #[cfg(not(unix))]
    {
        kill_process_tree(child);
    }
}

/// Force-terminates a child process and its entire process tree.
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
    #[cfg(unix)]
    {
        const SIGKILL: i32 = 9;
        signal_process_tree(child, SIGKILL);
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

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::io::Read;
    use std::time::{Duration, Instant};

    fn pid_is_alive(pid: i32) -> bool {
        // `kill(pid, 0)` returns 0 even for un-reaped zombies (`Z` state in `/proc/<pid>/stat`).
        if unsafe { kill(pid, 0) != 0 } {
            return false;
        }
        #[cfg(target_os = "linux")]
        if let Ok(stat) = fs::read_to_string(format!("/proc/{pid}/stat"))
            && let Some(after_comm) = stat.rfind(')')
        {
            let state = stat[after_comm + 1..].trim_start().chars().next();
            if matches!(state, Some('Z' | 'X' | 'x')) {
                return false;
            }
        }
        true
    }

    #[test]
    fn kill_process_tree_terminates_parent_and_grandchild_on_unix() {
        let mut cmd = Command::new("sh");
        cmd.args(["-c", "sleep 60 & echo $!; wait"])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        configure_process_group(&mut cmd);

        let mut child = cmd.spawn().expect("spawn sh");
        let mut stdout = child.stdout.take().expect("stdout");
        let mut buf = [0u8; 32];
        let mut text = String::new();
        let deadline = Instant::now() + Duration::from_secs(3);
        while !text.contains('\n') && Instant::now() < deadline {
            let n = stdout.read(&mut buf).expect("read grandchild pid");
            if n == 0 {
                break;
            }
            text.push_str(&String::from_utf8_lossy(&buf[..n]));
        }
        let grandchild_pid: i32 = text
            .trim()
            .parse()
            .expect("grandchild pid should be printed by sh");
        assert!(
            pid_is_alive(grandchild_pid),
            "grandchild {grandchild_pid} should be alive before kill"
        );

        kill_process_tree(&mut child);
        let _ = child.wait();

        // Wait briefly for the kernel to reap the reparented grandchild.
        let wait_deadline = Instant::now() + Duration::from_secs(2);
        while pid_is_alive(grandchild_pid) && Instant::now() < wait_deadline {
            std::thread::sleep(Duration::from_millis(20));
        }

        assert!(
            !pid_is_alive(grandchild_pid),
            "grandchild {grandchild_pid} must be terminated when process tree is killed"
        );
    }
}
