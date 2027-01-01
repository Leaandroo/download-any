use crate::config::CookiesBrowser;
use crate::utils::{configure_process_group, hidden_command, kill_process_tree};
use anyhow::{Context, Result, bail};
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
#[cfg(unix)]
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime};
use url::Url;

/// Maximum permitted WebSocket frame/message payload size (16 MiB) when talking to local CDP.
/// Large enough for sizable `Storage.getCookies` responses while preventing OOM/panic from
/// malformed or hostile 64-bit frame lengths.
const MAX_WS_FRAME_PAYLOAD_BYTES: usize = 16 * 1024 * 1024;

static COOKIES_TMP_COUNTER: AtomicU64 = AtomicU64::new(0);

/// Returns the managed cookies file path (`<config_dir>/download-any/cookies.txt`).
pub fn managed_cookies_path() -> Option<PathBuf> {
    dirs::config_dir().map(|d| d.join("download-any").join("cookies.txt"))
}

/// Returns the dedicated login browser profile directory
/// (`<data_local_dir>/download-any/login-profile`).
pub fn login_profile_dir() -> Option<PathBuf> {
    dirs::data_local_dir().map(|d| d.join("download-any").join("login-profile"))
}

/// Removes a login browser profile directory recursively if it exists.
/// Retries briefly to allow recently closed browser subprocesses to release locks.
pub fn clear_login_profile_at(profile_dir: &Path) -> Result<()> {
    if !profile_dir.exists() {
        return Ok(());
    }
    let mut last_err = None;
    for attempt in 0..4 {
        match fs::remove_dir_all(profile_dir) {
            Ok(()) => return Ok(()),
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(()),
            Err(err) => {
                last_err = Some(err);
                if attempt < 3 {
                    std::thread::sleep(Duration::from_millis(50));
                }
            }
        }
    }
    Err(last_err.unwrap()).with_context(|| {
        format!(
            "No se pudo eliminar el perfil de sesión en {}",
            profile_dir.display()
        )
    })
}

/// Clears the managed `cookies.txt` file and the dedicated `login-profile` directory.
pub fn clear_managed_session() {
    if let Some(managed) = managed_cookies_path() {
        let _ = fs::remove_file(managed);
    }
    if let Some(profile_dir) = login_profile_dir() {
        let _ = clear_login_profile_at(&profile_dir);
    }
}

/// Writes a cookies file atomically via a unique sibling temp file and rename.
/// On Unix, creates the file with mode `0600` (owner read/write only) before writing content.
fn write_cookies_file_secure(path: &Path, content: &str) -> Result<()> {
    let parent = path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    fs::create_dir_all(parent)
        .with_context(|| format!("No se pudo crear la carpeta {}", parent.display()))?;

    let pid = std::process::id();
    let mut created: Option<(PathBuf, fs::File)> = None;
    for _ in 0..16 {
        let seq = COOKIES_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let tmp_path = parent.join(format!(".cookies.{pid}.{seq}.tmp"));
        let mut opts = OpenOptions::new();
        opts.write(true).create_new(true);
        #[cfg(unix)]
        opts.mode(0o600);
        match opts.open(&tmp_path) {
            Ok(file) => {
                created = Some((tmp_path, file));
                break;
            }
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(err) => {
                return Err(err).with_context(|| {
                    format!("No se pudo crear el archivo temporal {}", tmp_path.display())
                });
            }
        }
    }

    let (tmp_path, mut file) =
        created.ok_or_else(|| anyhow::anyhow!("No se pudo crear un archivo temporal para cookies."))?;

    let write_res: Result<()> = (|| {
        file.write_all(content.as_bytes())?;
        file.flush()?;
        drop(file);

        #[cfg(unix)]
        fs::set_permissions(&tmp_path, fs::Permissions::from_mode(0o600))?;

        fs::rename(&tmp_path, path)?;
        Ok(())
    })();

    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp_path);
        return Err(err).with_context(|| format!("No se pudo guardar {}", path.display()));
    }

    Ok(())
}

/// Resolves the `--cookies-from-browser` argument for yt-dlp.
pub fn resolve_cookies_browser_arg(browser: CookiesBrowser) -> Option<String> {
    match browser {
        CookiesBrowser::None => None,
        CookiesBrowser::Auto => detect_default_browser_arg().or_else(detect_most_recent_browser_arg),
        CookiesBrowser::Helium => resolve_helium_arg(),
        CookiesBrowser::Firefox => Some(resolve_standard_browser_arg("firefox")),
        CookiesBrowser::Chrome => Some(resolve_standard_browser_arg("chrome")),
        CookiesBrowser::Chromium => Some(resolve_standard_browser_arg("chromium")),
        CookiesBrowser::Brave => Some(resolve_standard_browser_arg("brave")),
        CookiesBrowser::Edge => Some(resolve_standard_browser_arg("edge")),
    }
}

fn helium_candidate_dirs() -> Vec<PathBuf> {
    let mut dirs_out = Vec::new();
    #[cfg(target_os = "linux")]
    {
        if let Some(cfg) = dirs::config_dir() {
            dirs_out.push(cfg.join("net.imput.helium").join("Default"));
        }
        if let Some(home) = dirs::home_dir() {
            dirs_out.push(
                home.join(".var")
                    .join("app")
                    .join("net.imput.helium")
                    .join("config")
                    .join("net.imput.helium")
                    .join("Default"),
            );
        }
    }
    #[cfg(windows)]
    {
        if let Some(local) = dirs::data_local_dir() {
            dirs_out.push(
                local
                    .join("imput")
                    .join("Helium")
                    .join("User Data")
                    .join("Default"),
            );
        }
    }
    #[cfg(target_os = "macos")]
    {
        if let Some(data) = dirs::data_dir() {
            dirs_out.push(data.join("net.imput.helium").join("Default"));
        }
    }
    dirs_out
}

fn resolve_helium_arg() -> Option<String> {
    let candidates = helium_candidate_dirs();
    if let Some(existing) = candidates.iter().find(|p| p.is_dir()) {
        return Some(format!("chromium:{}", existing.to_string_lossy()));
    }
    candidates
        .into_iter()
        .next()
        .map(|p| format!("chromium:{}", p.to_string_lossy()))
}

fn zen_candidate_dirs() -> Vec<PathBuf> {
    let mut dirs_out = Vec::new();
    #[cfg(target_os = "linux")]
    {
        if let Some(home) = dirs::home_dir() {
            dirs_out.push(home.join(".zen"));
            dirs_out.push(
                home.join(".var")
                    .join("app")
                    .join("app.zen_browser.zen")
                    .join(".zen"),
            );
        }
    }
    #[cfg(windows)]
    {
        if let Some(roaming) = dirs::config_dir() {
            dirs_out.push(roaming.join("zen"));
        }
    }
    #[cfg(target_os = "macos")]
    {
        if let Some(data) = dirs::data_dir() {
            dirs_out.push(data.join("zen"));
        }
    }
    dirs_out
}

fn resolve_zen_arg() -> Option<String> {
    zen_candidate_dirs()
        .into_iter()
        .find(|p| p.is_dir())
        .map(|p| format!("firefox:{}", p.to_string_lossy()))
}

#[cfg(target_os = "linux")]
fn linux_browser_dirs(name: &str) -> Option<(PathBuf, PathBuf)> {
    let home = dirs::home_dir()?;
    let config = dirs::config_dir().unwrap_or_else(|| home.join(".config"));
    let flatpak = |app_id: &str, rel: &[&str]| {
        let mut p = home.join(".var").join("app").join(app_id);
        for seg in rel {
            p = p.join(seg);
        }
        p
    };

    Some(match name {
        "firefox" => (
            home.join(".mozilla").join("firefox"),
            flatpak("org.mozilla.firefox", &[".mozilla", "firefox"]),
        ),
        "brave" => (
            config.join("BraveSoftware").join("Brave-Browser"),
            flatpak(
                "com.brave.Browser",
                &["config", "BraveSoftware", "Brave-Browser"],
            ),
        ),
        "chrome" => (
            config.join("google-chrome"),
            flatpak("com.google.Chrome", &["config", "google-chrome"]),
        ),
        "chromium" => (
            config.join("chromium"),
            flatpak("org.chromium.Chromium", &["config", "chromium"]),
        ),
        "edge" => (
            config.join("microsoft-edge"),
            flatpak("com.microsoft.Edge", &["config", "microsoft-edge"]),
        ),
        _ => return None,
    })
}

#[cfg(target_os = "linux")]
fn resolve_standard_browser_arg(name: &str) -> String {
    let Some((native_dir, flatpak_dir)) = linux_browser_dirs(name) else {
        return name.to_string();
    };
    if !native_dir.is_dir() && flatpak_dir.is_dir() {
        format!("{name}:{}", flatpak_dir.to_string_lossy())
    } else {
        name.to_string()
    }
}

#[cfg(not(target_os = "linux"))]
fn resolve_standard_browser_arg(name: &str) -> String {
    name.to_string()
}

fn map_browser_hint_to_arg(hint_lower: &str) -> Option<String> {
    if hint_lower.contains("helium") {
        resolve_helium_arg()
    } else if hint_lower.contains("zen") {
        resolve_zen_arg()
    } else if hint_lower.contains("firefox") {
        Some(resolve_standard_browser_arg("firefox"))
    } else if hint_lower.contains("brave") {
        Some(resolve_standard_browser_arg("brave"))
    } else if hint_lower.contains("chromium") {
        Some(resolve_standard_browser_arg("chromium"))
    } else if hint_lower.contains("chrome") {
        Some(resolve_standard_browser_arg("chrome"))
    } else if hint_lower.contains("edge") || hint_lower.contains("msedge") {
        Some(resolve_standard_browser_arg("edge"))
    } else {
        None
    }
}

#[cfg(target_os = "linux")]
fn detect_default_browser_arg() -> Option<String> {
    let output = Command::new("xdg-settings")
        .args(["get", "default-web-browser"])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output()
        .ok()?;
    if !output.status.success() {
        return None;
    }
    let desktop = String::from_utf8_lossy(&output.stdout)
        .trim()
        .to_ascii_lowercase();
    if desktop.is_empty() {
        return None;
    }
    map_browser_hint_to_arg(&desktop)
}

#[cfg(windows)]
fn detect_default_browser_arg() -> Option<String> {
    let output = hidden_command("reg")
        .args([
            "query",
            r"HKCU\Software\Microsoft\Windows\Shell\Associations\UrlAssociations\https\UserChoice",
            "/v",
            "ProgId",
        ])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output()
        .ok()?;
    if !output.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&output.stdout).to_ascii_lowercase();
    for line in text.lines() {
        if line.contains("progid") {
            return map_browser_hint_to_arg(line);
        }
    }
    None
}

#[cfg(not(any(target_os = "linux", windows)))]
fn detect_default_browser_arg() -> Option<String> {
    None
}

fn newest_file_mtime(paths: &[PathBuf]) -> Option<SystemTime> {
    paths
        .iter()
        .filter_map(|p| fs::metadata(p).ok()?.modified().ok())
        .max()
}

fn newest_chromium_cookies_mtime(profile_or_root: &Path) -> Option<SystemTime> {
    let direct = [
        profile_or_root.join("Cookies"),
        profile_or_root.join("Network").join("Cookies"),
        profile_or_root.join("Default").join("Cookies"),
        profile_or_root
            .join("Default")
            .join("Network")
            .join("Cookies"),
    ];
    newest_file_mtime(&direct)
}

fn newest_firefox_cookies_mtime(root: &Path) -> Option<SystemTime> {
    let mut candidates = vec![root.join("cookies.sqlite")];
    if let Ok(entries) = fs::read_dir(root) {
        for entry in entries.flatten() {
            let p = entry.path();
            if p.is_dir() {
                candidates.push(p.join("cookies.sqlite"));
            }
        }
    }
    // Windows/macOS store Firefox profiles under `<root>/Profiles/<profile>/cookies.sqlite`
    let profiles_sub = root.join("Profiles");
    if let Ok(entries) = fs::read_dir(&profiles_sub) {
        for entry in entries.flatten() {
            let p = entry.path();
            if p.is_dir() {
                candidates.push(p.join("cookies.sqlite"));
            }
        }
    }
    newest_file_mtime(&candidates)
}

/// Scans known installed browser profiles and picks the one with the most recently modified
/// cookie database.
fn detect_most_recent_browser_arg() -> Option<String> {
    let mut best: Option<(SystemTime, String)> = None;
    let mut consider = |mtime: Option<SystemTime>, arg: String| {
        if let Some(t) = mtime
            && best.as_ref().is_none_or(|(best_t, _)| t > *best_t)
        {
            best = Some((t, arg));
        }
    };

    for dir in helium_candidate_dirs() {
        if dir.is_dir() {
            consider(
                newest_chromium_cookies_mtime(&dir),
                format!("chromium:{}", dir.to_string_lossy()),
            );
        }
    }

    for dir in zen_candidate_dirs() {
        if dir.is_dir() {
            consider(
                newest_firefox_cookies_mtime(&dir),
                format!("firefox:{}", dir.to_string_lossy()),
            );
        }
    }

    #[cfg(target_os = "linux")]
    {
        for (name, is_firefox) in [
            ("firefox", true),
            ("brave", false),
            ("chrome", false),
            ("chromium", false),
            ("edge", false),
        ] {
            if let Some((native_dir, flatpak_dir)) = linux_browser_dirs(name) {
                let mtime_of = |dir: &Path| {
                    if is_firefox {
                        newest_firefox_cookies_mtime(dir)
                    } else {
                        newest_chromium_cookies_mtime(dir)
                    }
                };
                if native_dir.is_dir() {
                    consider(mtime_of(&native_dir), name.to_string());
                }
                if flatpak_dir.is_dir() {
                    let arg = format!("{name}:{}", flatpak_dir.to_string_lossy());
                    consider(mtime_of(&flatpak_dir), arg);
                }
            }
        }
    }

    #[cfg(windows)]
    {
        if let Some(roaming) = dirs::config_dir() {
            let ff = roaming.join("Mozilla").join("Firefox");
            if ff.is_dir() {
                consider(newest_firefox_cookies_mtime(&ff), "firefox".to_string());
            }
        }
        if let Some(local) = dirs::data_local_dir() {
            let chromium_dirs = [
                (
                    local.join("BraveSoftware").join("Brave-Browser").join("User Data"),
                    "brave",
                ),
                (local.join("Google").join("Chrome").join("User Data"), "chrome"),
                (local.join("Chromium").join("User Data"), "chromium"),
                (local.join("Microsoft").join("Edge").join("User Data"), "edge"),
            ];
            for (dir, name) in chromium_dirs {
                if dir.is_dir() {
                    consider(newest_chromium_cookies_mtime(&dir), name.to_string());
                }
            }
        }
    }

    #[cfg(target_os = "macos")]
    {
        if let Some(data) = dirs::data_dir() {
            let ff = data.join("Firefox");
            if ff.is_dir() {
                consider(newest_firefox_cookies_mtime(&ff), "firefox".to_string());
            }
            let chromium_dirs = [
                (data.join("BraveSoftware").join("Brave-Browser"), "brave"),
                (data.join("Google").join("Chrome"), "chrome"),
                (data.join("Chromium"), "chromium"),
                (data.join("Microsoft Edge"), "edge"),
            ];
            for (dir, name) in chromium_dirs {
                if dir.is_dir() {
                    consider(newest_chromium_cookies_mtime(&dir), name.to_string());
                }
            }
        }
    }

    best.map(|(_, arg)| arg)
}

/// Active browser login session started with `--remote-debugging-port`.
pub struct LoginSession {
    child: Mutex<Option<Child>>,
    port: u16,
}

impl LoginSession {
    /// Terminates the login browser process cleanly.
    pub fn close(&self) {
        if let Ok(mut guard) = self.child.lock()
            && let Some(mut child) = guard.take()
        {
            kill_process_tree(&mut child);
            let _ = child.wait();
        }
    }
}

impl Drop for LoginSession {
    fn drop(&mut self) {
        self.close();
    }
}

fn find_in_path(binary_name: &str) -> Option<PathBuf> {
    let path_var = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_var) {
        let candidate = dir.join(binary_name);
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}

fn find_chromium_executable() -> Option<PathBuf> {
    #[cfg(windows)]
    {
        let mut candidates = Vec::new();
        if let Ok(pf86) = std::env::var("ProgramFiles(x86)") {
            candidates.push(PathBuf::from(&pf86).join(r"Microsoft\Edge\Application\msedge.exe"));
            candidates.push(PathBuf::from(&pf86).join(r"Google\Chrome\Application\chrome.exe"));
            candidates.push(
                PathBuf::from(&pf86).join(r"BraveSoftware\Brave-Browser\Application\brave.exe"),
            );
        }
        if let Ok(pf) = std::env::var("ProgramFiles") {
            candidates.push(PathBuf::from(&pf).join(r"Microsoft\Edge\Application\msedge.exe"));
            candidates.push(PathBuf::from(&pf).join(r"Google\Chrome\Application\chrome.exe"));
            candidates.push(
                PathBuf::from(&pf).join(r"BraveSoftware\Brave-Browser\Application\brave.exe"),
            );
        }
        if let Some(local) = dirs::data_local_dir() {
            candidates.push(local.join(r"imput\Helium\Application\helium.exe"));
            candidates.push(local.join(r"Google\Chrome\Application\chrome.exe"));
            candidates.push(local.join(r"BraveSoftware\Brave-Browser\Application\brave.exe"));
        }
        for path in candidates {
            if path.is_file() {
                return Some(path);
            }
        }
        for name in ["msedge.exe", "chrome.exe", "brave.exe", "helium.exe"] {
            if let Some(found) = find_in_path(name) {
                return Some(found);
            }
        }
        None
    }

    #[cfg(target_os = "linux")]
    {
        let names = [
            "helium",
            "helium-browser",
            "brave-browser",
            "brave",
            "google-chrome",
            "google-chrome-stable",
            "chromium",
            "chromium-browser",
            "microsoft-edge",
            "microsoft-edge-stable",
        ];
        for name in names {
            if let Some(found) = find_in_path(name) {
                return Some(found);
            }
            let usr_bin = Path::new("/usr/bin").join(name);
            if usr_bin.is_file() {
                return Some(usr_bin);
            }
        }
        None
    }

    #[cfg(target_os = "macos")]
    {
        let candidates = [
            "/Applications/Helium.app/Contents/MacOS/Helium",
            "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser",
            "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
            "/Applications/Chromium.app/Contents/MacOS/Chromium",
            "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
        ];
        for path in candidates {
            let p = PathBuf::from(path);
            if p.is_file() {
                return Some(p);
            }
        }
        None
    }
}

/// Launches a Chromium-family browser with a dedicated persistent profile and localhost CDP
/// debugging enabled so the user can log in without installing any browser extension.
pub fn start_login_browser(initial_url: &str) -> Result<LoginSession> {
    let browser_exe = find_chromium_executable().ok_or_else(|| {
        anyhow::anyhow!(
            "No se encontró ningún navegador compatible (Chrome, Edge, Brave, Chromium o Helium) para iniciar sesión."
        )
    })?;

    let listener = TcpListener::bind("127.0.0.1:0")
        .context("No se pudo reservar un puerto local para iniciar sesión.")?;
    let port = listener
        .local_addr()
        .context("No se pudo obtener el puerto local.")?
        .port();
    drop(listener);

    let profile_dir = login_profile_dir()
        .ok_or_else(|| anyhow::anyhow!("No se pudo determinar la carpeta de datos locales."))?;
    fs::create_dir_all(&profile_dir)
        .with_context(|| format!("No se pudo crear el perfil de sesión en {}", profile_dir.display()))?;

    let mut cmd = Command::new(&browser_exe);
    cmd.arg(format!("--user-data-dir={}", profile_dir.to_string_lossy()))
        .arg(format!("--remote-debugging-port={port}"))
        .arg("--no-first-run")
        .arg("--no-default-browser-check")
        .arg(initial_url)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    configure_process_group(&mut cmd);
    let child = cmd
        .spawn()
        .with_context(|| format!("No se pudo abrir el navegador ({})", browser_exe.display()))?;

    Ok(LoginSession {
        child: Mutex::new(Some(child)),
        port,
    })
}

/// Captures cookies from the active login browser via localhost CDP (`Storage.getCookies`),
/// writes them to `managed_cookies_path()` in Netscape format, and closes the login browser.
pub fn capture_cookies_from_session(session: &LoginSession) -> Result<PathBuf> {
    let version_url = format!("http://127.0.0.1:{}/json/version", session.port);
    let output = hidden_command("curl")
        .args(["-fsS", "--max-time", "5", &version_url])
        .stdin(Stdio::null())
        .output()
        .context("No se pudo ejecutar curl para leer la sesión del navegador.")?;

    if !output.status.success() {
        bail!(
            "No se pudo conectar con la ventana de inicio de sesión. Verificá que siga abierta e intentá de nuevo."
        );
    }

    let version_json: serde_json::Value = serde_json::from_slice(&output.stdout)
        .context("Respuesta inválida del navegador al leer la sesión.")?;
    let ws_url_str = version_json
        .get("webSocketDebuggerUrl")
        .and_then(|v| v.as_str())
        .ok_or_else(|| {
            anyhow::anyhow!("No se encontró la dirección de depuración del navegador.")
        })?;

    let ws_url = Url::parse(ws_url_str).context("Dirección WebSocket inválida.")?;
    let mut ws_path = ws_url.path().to_string();
    if let Some(q) = ws_url.query() {
        ws_path.push('?');
        ws_path.push_str(q);
    }

    let mut stream = TcpStream::connect(("127.0.0.1", session.port))
        .context("No se pudo conectar por WebSocket con la ventana de inicio de sesión.")?;
    stream.set_read_timeout(Some(Duration::from_secs(10)))?;
    stream.set_write_timeout(Some(Duration::from_secs(10)))?;

    let handshake = format!(
        "GET {ws_path} HTTP/1.1\r\n\
         Host: 127.0.0.1:{}\r\n\
         Upgrade: websocket\r\n\
         Connection: Upgrade\r\n\
         Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\
         Sec-WebSocket-Version: 13\r\n\
         \r\n",
        session.port
    );
    stream.write_all(handshake.as_bytes())?;
    stream.flush()?;

    // Read HTTP response headers byte-by-byte so we never over-read into the first WS frame.
    let mut header_buf = Vec::with_capacity(256);
    let mut byte = [0u8; 1];
    while !header_buf.ends_with(b"\r\n\r\n") {
        stream.read_exact(&mut byte)?;
        header_buf.push(byte[0]);
        if header_buf.len() > 16 * 1024 {
            bail!("Encabezado HTTP demasiado grande al conectar con el navegador.");
        }
    }
    let header_text = String::from_utf8_lossy(&header_buf);
    if !header_text.starts_with("HTTP/1.1 101") && !header_text.starts_with("HTTP/1.0 101") {
        bail!("El navegador rechazó la conexión de sesión.");
    }

    let request_payload = br#"{"id":1,"method":"Storage.getCookies"}"#;
    let frame = encode_ws_client_frame(0x1, request_payload);
    stream.write_all(&frame)?;
    stream.flush()?;

    let mut message_buf = Vec::new();
    let cookies_array = loop {
        let (fin, opcode, payload) = read_ws_frame(&mut stream)?;
        match opcode {
            0x8 => bail!("El navegador cerró la conexión antes de entregar las cookies."),
            0x9 => {
                // Ping -> reply with Pong
                let pong = encode_ws_client_frame(0xA, &payload);
                let _ = stream.write_all(&pong);
                let _ = stream.flush();
                continue;
            }
            0xA => continue,
            0x1 | 0x2 => {
                message_buf.clear();
                message_buf.extend_from_slice(&payload);
            }
            0x0 => {
                if message_buf.len().saturating_add(payload.len()) > MAX_WS_FRAME_PAYLOAD_BYTES {
                    bail!(
                        "Mensaje WebSocket demasiado grande (máximo permitido: {MAX_WS_FRAME_PAYLOAD_BYTES} bytes)."
                    );
                }
                message_buf.extend_from_slice(&payload);
            }
            _ => continue,
        }

        if fin && !message_buf.is_empty() {
            if let Ok(val) = serde_json::from_slice::<serde_json::Value>(&message_buf)
                && val.get("id").and_then(|v| v.as_u64()) == Some(1)
            {
                if let Some(cookies) = val
                    .get("result")
                    .and_then(|r| r.get("cookies"))
                    .and_then(|c| c.as_array())
                {
                    break cookies.clone();
                } else {
                    bail!("El navegador no devolvió cookies válidas.");
                }
            }
            message_buf.clear();
        }
    };

    let netscape = format_netscape_cookies(&cookies_array);
    let cookies_path = managed_cookies_path()
        .ok_or_else(|| anyhow::anyhow!("No se pudo determinar la carpeta de configuración."))?;
    write_cookies_file_secure(&cookies_path, &netscape)?;

    session.close();
    Ok(cookies_path)
}

fn encode_ws_client_frame(opcode: u8, payload: &[u8]) -> Vec<u8> {
    let mask = [0x37u8, 0xfa, 0x21, 0x3d];
    let len = payload.len();
    let mut out = Vec::with_capacity(14 + len);
    out.push(0x80 | (opcode & 0x0f));
    if len < 126 {
        out.push(0x80 | (len as u8));
    } else if len <= u16::MAX as usize {
        out.push(0x80 | 126);
        out.extend_from_slice(&(len as u16).to_be_bytes());
    } else {
        out.push(0x80 | 127);
        out.extend_from_slice(&(len as u64).to_be_bytes());
    }
    out.extend_from_slice(&mask);
    for (i, b) in payload.iter().enumerate() {
        out.push(b ^ mask[i % 4]);
    }
    out
}

fn read_ws_frame<R: Read>(reader: &mut R) -> Result<(bool, u8, Vec<u8>)> {
    let mut hdr = [0u8; 2];
    reader.read_exact(&mut hdr)?;
    let fin = (hdr[0] & 0x80) != 0;
    let opcode = hdr[0] & 0x0f;
    let masked = (hdr[1] & 0x80) != 0;
    let len7 = (hdr[1] & 0x7f) as u64;

    let payload_len_u64: u64 = match len7 {
        0..=125 => len7,
        126 => {
            let mut ext = [0u8; 2];
            reader.read_exact(&mut ext)?;
            u16::from_be_bytes(ext) as u64
        }
        127 => {
            let mut ext = [0u8; 8];
            reader.read_exact(&mut ext)?;
            u64::from_be_bytes(ext)
        }
        _ => unreachable!(),
    };

    if payload_len_u64 > MAX_WS_FRAME_PAYLOAD_BYTES as u64 {
        bail!(
            "Frame WebSocket demasiado grande ({payload_len_u64} bytes; máximo permitido: {MAX_WS_FRAME_PAYLOAD_BYTES} bytes)."
        );
    }
    let payload_len = payload_len_u64 as usize;

    let mask_key = if masked {
        let mut m = [0u8; 4];
        reader.read_exact(&mut m)?;
        Some(m)
    } else {
        None
    };

    let mut payload = vec![0u8; payload_len];
    if payload_len > 0 {
        reader.read_exact(&mut payload)?;
    }

    if let Some(m) = mask_key {
        for (i, b) in payload.iter_mut().enumerate() {
            *b ^= m[i % 4];
        }
    }

    Ok((fin, opcode, payload))
}

fn contains_forbidden_netscape_char(s: &str) -> bool {
    s.chars()
        .any(|c| matches!(c, '\t' | '\r' | '\n' | '\0') || c.is_control())
}

/// Converts a CDP `Storage.getCookies` JSON array into a standard Netscape HTTP Cookie File.
///
/// To prevent Netscape record/column injection without silently corrupting cookie values,
/// any cookie whose `domain`, `path`, `name`, or `value` contains `\t`, `\r`, `\n`, `\0`
/// (or any other control character), or whose `domain`/`name` contains whitespace or starts
/// a comment (`#`), is rejected and omitted.
pub fn format_netscape_cookies(cookies: &[serde_json::Value]) -> String {
    let mut out = String::from(
        "# Netscape HTTP Cookie File\n\
         # https://curl.se/docs/http-cookies.html\n\
         # This file was generated by Download Any.\n\n",
    );

    for cookie in cookies {
        let domain_raw = cookie
            .get("domain")
            .and_then(|v| v.as_str())
            .unwrap_or("");
        if contains_forbidden_netscape_char(domain_raw) {
            continue;
        }
        let domain = domain_raw.trim();
        let name = cookie
            .get("name")
            .and_then(|v| v.as_str())
            .unwrap_or("");
        if domain.is_empty()
            || domain.starts_with('#')
            || domain.chars().any(char::is_whitespace)
            || name.is_empty()
            || contains_forbidden_netscape_char(name)
            || name.chars().any(char::is_whitespace)
        {
            continue;
        }

        let include_subdomains = if domain.starts_with('.') {
            "TRUE"
        } else {
            "FALSE"
        };
        let path_raw = cookie
            .get("path")
            .and_then(|v| v.as_str())
            .unwrap_or("");
        if contains_forbidden_netscape_char(path_raw) {
            continue;
        }
        let path = if path_raw.is_empty() { "/" } else { path_raw };
        let secure = if cookie
            .get("secure")
            .and_then(|v| v.as_bool())
            .unwrap_or(false)
        {
            "TRUE"
        } else {
            "FALSE"
        };
        let expires = cookie
            .get("expires")
            .and_then(|v| v.as_f64())
            .map(|e| if e <= 0.0 { 0i64 } else { e.floor() as i64 })
            .unwrap_or(0);
        let value = cookie
            .get("value")
            .and_then(|v| v.as_str())
            .unwrap_or("");
        if contains_forbidden_netscape_char(value) {
            continue;
        }

        out.push_str(&format!(
            "{domain}\t{include_subdomains}\t{path}\t{secure}\t{expires}\t{name}\t{value}\n"
        ));
    }

    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn formats_cdp_cookies_to_netscape_format() {
        let cookies = vec![
            json!({
                "domain": ".youtube.com",
                "path": "/",
                "secure": true,
                "expires": 1893456000.75,
                "name": "SID",
                "value": "abc123"
            }),
            json!({
                "domain": "x.com",
                "path": "/",
                "secure": false,
                "expires": -1,
                "name": "auth_token",
                "value": "tok_xyz"
            }),
            json!({
                "domain": "",
                "name": "ignored",
                "value": "nope"
            }),
        ];

        let text = format_netscape_cookies(&cookies);
        assert!(text.starts_with("# Netscape HTTP Cookie File\n"));
        assert!(text.contains(".youtube.com\tTRUE\t/\tTRUE\t1893456000\tSID\tabc123\n"));
        assert!(text.contains("x.com\tFALSE\t/\tFALSE\t0\tauth_token\ttok_xyz\n"));
        assert!(!text.contains("ignored"));
    }

    #[test]
    fn resolves_none_and_helium_browser_args() {
        assert_eq!(resolve_cookies_browser_arg(CookiesBrowser::None), None);
        let helium = resolve_cookies_browser_arg(CookiesBrowser::Helium).unwrap();
        assert!(helium.starts_with("chromium:"));
        assert!(helium.contains("Default"));
    }

    #[test]
    fn roundtrips_ws_frame_small_and_medium() {
        let small = b"hello cdp";
        let encoded = encode_ws_client_frame(0x1, small);
        let (fin, op, decoded) = read_ws_frame(&mut std::io::Cursor::new(encoded)).unwrap();
        assert!(fin);
        assert_eq!(op, 0x1);
        assert_eq!(decoded, small);

        let medium = vec![b'x'; 500];
        let encoded_med = encode_ws_client_frame(0x1, &medium);
        let (fin2, op2, decoded2) = read_ws_frame(&mut std::io::Cursor::new(encoded_med)).unwrap();
        assert!(fin2);
        assert_eq!(op2, 0x1);
        assert_eq!(decoded2, medium);
    }

    #[test]
    fn handles_empty_unmasked_and_truncated_ws_frames() {
        let empty = encode_ws_client_frame(0x9, b"");
        let (fin, op, decoded) = read_ws_frame(&mut std::io::Cursor::new(empty)).unwrap();
        assert!(fin);
        assert_eq!(op, 0x9);
        assert!(decoded.is_empty());

        // Server-to-client unmasked text frame ("ok")
        let unmasked = vec![0x81, 0x02, b'o', b'k'];
        let (fin_u, op_u, decoded_u) = read_ws_frame(&mut std::io::Cursor::new(unmasked)).unwrap();
        assert!(fin_u);
        assert_eq!(op_u, 0x1);
        assert_eq!(decoded_u, b"ok");

        // Truncated header or payload must return an error
        assert!(read_ws_frame(&mut std::io::Cursor::new(vec![0x81])).is_err());
        assert!(read_ws_frame(&mut std::io::Cursor::new(vec![0x81, 0x05, b'a', b'b'])).is_err());
    }

    #[test]
    fn formats_netscape_cookies_defaults_missing_fields_cleanly() {
        let cookies = vec![
            json!({
                "domain": "example.com",
                "name": "session",
                "value": "val=123",
                "path": ""
            }),
            json!({
                "domain": "  .sub.example.com  ",
                "name": "",
                "value": "skipped"
            }),
        ];
        let text = format_netscape_cookies(&cookies);
        assert!(text.contains("example.com\tFALSE\t/\tFALSE\t0\tsession\tval=123\n"));
        assert!(!text.contains("skipped"));
    }

    #[test]
    fn rejects_netscape_injection_and_control_chars_in_all_fields() {
        let cookies = vec![
            json!({
                "domain": ".youtube.com",
                "path": "/",
                "secure": true,
                "expires": 1893456000,
                "name": "VALID",
                "value": "ok value"
            }),
            json!({
                "domain": ".evil.com\n.injected.com\tTRUE\t/\tFALSE\t0\tadmin\t1",
                "path": "/",
                "name": "bad_dom_nl",
                "value": "x"
            }),
            json!({
                "domain": ".evil.com\tTRUE",
                "path": "/",
                "name": "bad_dom_tab",
                "value": "x"
            }),
            json!({
                "domain": ".evil.com\r",
                "path": "/",
                "name": "bad_dom_cr",
                "value": "x"
            }),
            json!({
                "domain": ".evil.com\0",
                "path": "/",
                "name": "bad_dom_nul",
                "value": "x"
            }),
            json!({
                "domain": "#comment.com",
                "path": "/",
                "name": "bad_dom_comment",
                "value": "x"
            }),
            json!({
                "domain": "example.com",
                "path": "/ok\n.injected.com",
                "name": "bad_path_nl",
                "value": "x"
            }),
            json!({
                "domain": "example.com",
                "path": "/ok\tbad",
                "name": "bad_path_tab",
                "value": "x"
            }),
            json!({
                "domain": "example.com",
                "path": "/ok\r\0",
                "name": "bad_path_nul",
                "value": "x"
            }),
            json!({
                "domain": "example.com",
                "path": "/",
                "name": "bad\tname",
                "value": "x"
            }),
            json!({
                "domain": "example.com",
                "path": "/",
                "name": "bad\nname",
                "value": "x"
            }),
            json!({
                "domain": "example.com",
                "path": "/",
                "name": "bad\0name",
                "value": "x"
            }),
            json!({
                "domain": "example.com",
                "path": "/",
                "name": "bad_val_nl",
                "value": "abc\n.evil.com\tTRUE\t/\tFALSE\t0\tSID\tpwn"
            }),
            json!({
                "domain": "example.com",
                "path": "/",
                "name": "bad_val_tab",
                "value": "abc\tdef"
            }),
            json!({
                "domain": "example.com",
                "path": "/",
                "name": "bad_val_cr",
                "value": "abc\rdef"
            }),
            json!({
                "domain": "example.com",
                "path": "/",
                "name": "bad_val_nul",
                "value": "abc\0def"
            }),
        ];

        let text = format_netscape_cookies(&cookies);
        let data_lines: Vec<&str> = text
            .lines()
            .filter(|l| !l.is_empty() && !l.starts_with('#'))
            .collect();
        assert_eq!(
            data_lines,
            vec![".youtube.com\tTRUE\t/\tTRUE\t1893456000\tVALID\tok value"]
        );
    }

    #[test]
    fn rejects_oversized_ws_frame_without_allocating() {
        // 64-bit length equal to MAX_WS_FRAME_PAYLOAD_BYTES + 1
        let over_limit = (MAX_WS_FRAME_PAYLOAD_BYTES as u64) + 1;
        let mut frame_over = vec![0x81, 127];
        frame_over.extend_from_slice(&over_limit.to_be_bytes());
        let err_over = read_ws_frame(&mut std::io::Cursor::new(frame_over)).unwrap_err();
        assert!(
            err_over.to_string().contains("demasiado grande"),
            "unexpected error: {err_over}"
        );

        // Hostile 64-bit length equal to u64::MAX must fail cleanly without OOM/panic
        let mut frame_max = vec![0x81, 127];
        frame_max.extend_from_slice(&u64::MAX.to_be_bytes());
        let err_max = read_ws_frame(&mut std::io::Cursor::new(frame_max)).unwrap_err();
        assert!(
            err_max.to_string().contains("demasiado grande"),
            "unexpected error: {err_max}"
        );
    }

    #[test]
    fn writes_cookies_file_securely_and_atomically() {
        let dir = std::env::temp_dir().join(format!(
            "download-any-cookies-secure-test-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        let target = dir.join("cookies.txt");

        write_cookies_file_secure(&target, "# Netscape HTTP Cookie File\nfirst\n").unwrap();
        assert_eq!(
            fs::read_to_string(&target).unwrap(),
            "# Netscape HTTP Cookie File\nfirst\n"
        );

        // Overwrite atomically and verify no stray temp files remain
        write_cookies_file_secure(&target, "# Netscape HTTP Cookie File\nsecond\n").unwrap();
        assert_eq!(
            fs::read_to_string(&target).unwrap(),
            "# Netscape HTTP Cookie File\nsecond\n"
        );

        let entries: Vec<String> = fs::read_dir(&dir)
            .unwrap()
            .filter_map(|e| e.ok())
            .map(|e| e.file_name().to_string_lossy().to_string())
            .collect();
        assert_eq!(entries, vec!["cookies.txt"]);

        #[cfg(unix)]
        {
            let mode = fs::metadata(&target).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600, "cookies.txt must have mode 0600 on Unix");
        }

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn clears_login_profile_directory_recursively() {
        let base = std::env::temp_dir().join(format!(
            "download-any-login-profile-test-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&base);
        let profile = base.join("login-profile");
        let nested = profile.join("Default").join("Network");
        fs::create_dir_all(&nested).unwrap();
        fs::write(nested.join("Cookies"), b"sqlite-session-data").unwrap();

        assert!(profile.is_dir());
        clear_login_profile_at(&profile).unwrap();
        assert!(!profile.exists());

        // Calling again when already deleted must succeed idempotently
        clear_login_profile_at(&profile).unwrap();

        let _ = fs::remove_dir_all(&base);
    }
}
