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

#[cfg(windows)]
#[link(name = "shell32")]
unsafe extern "system" {
    fn ShellExecuteW(
        hwnd: *mut std::ffi::c_void,
        lp_operation: *const u16,
        lp_file: *const u16,
        lp_parameters: *const u16,
        lp_directory: *const u16,
        n_show_cmd: i32,
    ) -> isize;
}

/// Encodes an `OsStr` as a NUL-terminated UTF-16 buffer for Win32 wide APIs.
/// Returns `None` if the input contains any interior NUL code unit (`0`).
#[cfg(windows)]
fn encode_wide_null(s: &OsStr) -> Option<Vec<u16>> {
    use std::os::windows::ffi::OsStrExt;
    let mut wide = Vec::with_capacity(s.len().saturating_add(1));
    for unit in s.encode_wide() {
        if unit == 0 {
            return None;
        }
        wide.push(unit);
    }
    wide.push(0);
    Some(wide)
}

/// Opens a file or directory on Windows directly via Win32 `ShellExecuteW`,
/// bypassing `cmd.exe` so shell metacharacters in filenames are never interpreted.
#[cfg(windows)]
fn open_path_with_shell_execute(path: &Path, is_dir: bool) -> Result<(), isize> {
    // Win32's `"open"` verb reliably handles both files (default handler) and
    // directories (Explorer, including UNC paths and special shell folders).
    let _ = is_dir;
    if path.as_os_str().is_empty() {
        return Err(0);
    }
    let Some(wide_path) = encode_wide_null(path.as_os_str()) else {
        return Err(0);
    };
    const SW_SHOWNORMAL: i32 = 1;
    const OPEN_VERB: [u16; 5] = [b'o' as u16, b'p' as u16, b'e' as u16, b'n' as u16, 0];

    // SAFETY: `OPEN_VERB` and `wide_path` are valid, NUL-terminated UTF-16 buffers
    // that remain alive across the FFI call. Null pointers are explicitly valid for
    // `hwnd`, `lp_parameters`, and `lp_directory` in `ShellExecuteW`.
    let rc = unsafe {
        ShellExecuteW(
            std::ptr::null_mut(),
            OPEN_VERB.as_ptr(),
            wide_path.as_ptr(),
            std::ptr::null(),
            std::ptr::null(),
            SW_SHOWNORMAL,
        )
    };
    if rc > 32 { Ok(()) } else { Err(rc) }
}

/// Builds the argument list for macOS `open`, always inserting `--` before the
/// path so filenames beginning with `-` cannot be parsed as CLI flags.
#[cfg(any(target_os = "macos", test))]
fn macos_open_args(path: &Path) -> [&OsStr; 2] {
    [OsStr::new("--"), path.as_os_str()]
}

/// Spawns a detached OS-opener process on Linux/macOS and reaps it on a
/// background thread so finished helper processes do not remain zombies.
#[cfg(any(target_os = "linux", target_os = "macos"))]
fn spawn_and_reap(cmd: &mut Command) {
    if let Ok(mut child) = cmd
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
    {
        std::thread::spawn(move || {
            let _ = child.wait();
        });
    }
}

/// Opens a file or directory using the operating system's default handler.
pub fn open_path_in_os(path: &Path, is_dir: bool) {
    #[cfg(target_os = "linux")]
    {
        let _ = is_dir;
        let mut cmd = Command::new("xdg-open");
        cmd.arg(path);
        spawn_and_reap(&mut cmd);
    }
    #[cfg(target_os = "macos")]
    {
        let _ = is_dir;
        let mut cmd = Command::new("open");
        cmd.args(macos_open_args(path));
        spawn_and_reap(&mut cmd);
    }
    #[cfg(windows)]
    {
        let _ = open_path_with_shell_execute(path, is_dir);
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

#[cfg(test)]
mod common_tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

    pub(super) fn make_temp_dir(prefix: &str) -> PathBuf {
        let id = TEST_COUNTER.fetch_add(1, Ordering::SeqCst);
        let dir = std::env::temp_dir().join(format!(
            "download-any-utils-test-{prefix}-{}-{id}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn old_path_and_stale_cleanup_preserve_filename() {
        let dir = make_temp_dir("old-path");
        let bin = dir.join("download_any.exe");
        let old = old_path_for(&bin);
        assert_eq!(old, dir.join("download_any.exe.old"));

        fs::write(&old, b"stale").unwrap();
        assert!(old.is_file());
        remove_stale_old_for(&bin);
        assert!(!old.exists());

        // Missing file removal is a safe no-op
        remove_stale_old_for(&bin);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn is_gif_path_is_case_insensitive() {
        assert!(is_gif_path(Path::new("clip.gif")));
        assert!(is_gif_path(Path::new("C:\\Videos\\MEME.GIF")));
        assert!(is_gif_path(Path::new("/tmp/anim.GiF")));
        assert!(!is_gif_path(Path::new("video.mp4")));
        assert!(!is_gif_path(Path::new("gif")));
        assert!(!is_gif_path(Path::new("clip.gif.mp4")));
    }

    #[test]
    fn unique_numbered_path_avoids_collisions_and_honors_allow_same_as() {
        let dir = make_temp_dir("unique");
        let first = unique_numbered_path(&dir, "clip", "mp4", None);
        assert_eq!(first, dir.join("clip.mp4"));

        fs::write(&first, b"one").unwrap();
        let second = unique_numbered_path(&dir, "clip", "mp4", None);
        assert_eq!(second, dir.join("clip (1).mp4"));

        // Allowing the same path skips collision numbering
        let same = unique_numbered_path(&dir, "clip", "mp4", Some(&first));
        assert_eq!(same, first);

        fs::write(&second, b"two").unwrap();
        let third = unique_numbered_path(&dir, "clip", "mp4", None);
        assert_eq!(third, dir.join("clip (2).mp4"));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn macos_open_args_always_inserts_option_terminator() {
        let cases = [
            Path::new("/Users/alice/Downloads/video.mp4"),
            Path::new("-a"),
            Path::new("-aCalculator"),
            Path::new("--flag"),
            Path::new("--args"),
            Path::new("-leading & dash.mp4"),
        ];
        for path in cases {
            let args = macos_open_args(path);
            assert_eq!(args[0], OsStr::new("--"));
            assert_eq!(args[1], path.as_os_str());
        }
    }
}

#[cfg(all(test, windows))]
mod windows_tests {
    use super::*;
    use std::os::windows::ffi::OsStringExt;

    #[test]
    fn encode_wide_null_preserves_metacharacters_and_unicode() {
        let raw = r#"C:\Videos\clip & ^ %COMSPEC% | > (foo) "quoted" 日本語 🎬.mp4"#;
        let wide = encode_wide_null(OsStr::new(raw))
            .expect("valid string without interior NUL must encode");
        let mut expected: Vec<u16> = raw.encode_utf16().collect();
        expected.push(0);
        assert_eq!(wide, expected);
        assert_eq!(wide.iter().filter(|&&u| u == 0).count(), 1);
        assert_eq!(wide.last(), Some(&0));

        assert_eq!(encode_wide_null(OsStr::new("")), Some(vec![0]));
    }

    #[test]
    fn encode_wide_null_rejects_interior_nul() {
        let mid_nul = OsString::from_wide(&[b'a' as u16, 0, b'b' as u16]);
        assert_eq!(encode_wide_null(&mid_nul), None);

        let leading_nul = OsString::from_wide(&[0, b'a' as u16]);
        assert_eq!(encode_wide_null(&leading_nul), None);

        let trailing_nul = OsString::from_wide(&[b'a' as u16, 0]);
        assert_eq!(encode_wide_null(&trailing_nul), None);
    }

    #[test]
    fn open_path_with_shell_execute_rejects_empty_and_embedded_nul() {
        assert_eq!(open_path_with_shell_execute(Path::new(""), false), Err(0));
        assert_eq!(open_path_with_shell_execute(Path::new(""), true), Err(0));

        let nul_path = PathBuf::from(OsString::from_wide(&[
            b'C' as u16,
            b':' as u16,
            b'\\' as u16,
            b'a' as u16,
            0,
            b'b' as u16,
        ]));
        assert_eq!(open_path_with_shell_execute(&nul_path, false), Err(0));
        assert_eq!(open_path_with_shell_execute(&nul_path, true), Err(0));
    }

    #[test]
    fn open_path_with_shell_execute_does_not_execute_cmd_injection() {
        let dir = common_tests::make_temp_dir("shell-exec-injection");
        let marker = dir.join("pwned_marker.txt");
        assert!(!marker.exists());

        let malicious_name = format!(
            r#"video&echo PWNED > "{}"&%COMSPEC%&rem.mp4"#,
            marker.display()
        );
        let malicious_path = dir.join(malicious_name);
        assert!(encode_wide_null(malicious_path.as_os_str()).is_some());

        match open_path_with_shell_execute(&malicious_path, false) {
            Err(rc) => assert!(
                rc <= 32,
                "expected ShellExecuteW failure rc <= 32 for non-existent path, got {rc}"
            ),
            Ok(()) => panic!("non-existent malicious path must not succeed"),
        }
        assert!(
            !marker.exists(),
            "cmd.exe injection must not execute or create marker file"
        );

        let ntfs_meta_path = dir.join("video&^%COMSPEC%(1).mp4");
        match open_path_with_shell_execute(&ntfs_meta_path, false) {
            Err(rc) => assert!(rc <= 32, "expected rc <= 32, got {rc}"),
            Ok(()) => panic!("non-existent path with metacharacters must not succeed"),
        }
        assert!(!marker.exists());

        let _ = fs::remove_dir_all(&dir);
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
