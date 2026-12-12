use crate::config::CookiesBrowser;
use anyhow::{Context, Result, bail};
use std::fs;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::Mutex;
use std::time::{Duration, SystemTime};
use url::Url;

#[cfg(windows)]
fn hidden_command(program: &str) -> Command {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let mut cmd = Command::new(program);
    cmd.creation_flags(CREATE_NO_WINDOW);
    cmd
}

#[cfg(not(windows))]
fn hidden_command(program: &str) -> Command {
    Command::new(program)
}

/// Returns the managed cookies file path (`<config_dir>/download-any/cookies.txt`).
pub fn managed_cookies_path() -> Option<PathBuf> {
    dirs::config_dir().map(|d| d.join("download-any").join("cookies.txt"))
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
fn resolve_standard_browser_arg(name: &str) -> String {
    let Some(home) = dirs::home_dir() else {
        return name.to_string();
    };
    let config = dirs::config_dir().unwrap_or_else(|| home.join(".config"));

    let (native_dir, flatpak_dir) = match name {
        "firefox" => (
            home.join(".mozilla").join("firefox"),
            home.join(".var")
                .join("app")
                .join("org.mozilla.firefox")
                .join(".mozilla")
                .join("firefox"),
        ),
        "brave" => (
            config.join("BraveSoftware").join("Brave-Browser"),
            home.join(".var")
                .join("app")
                .join("com.brave.Browser")
                .join("config")
                .join("BraveSoftware")
                .join("Brave-Browser"),
        ),
        "chrome" => (
            config.join("google-chrome"),
            home.join(".var")
                .join("app")
                .join("com.google.Chrome")
                .join("config")
                .join("google-chrome"),
        ),
        "chromium" => (
            config.join("chromium"),
            home.join(".var")
                .join("app")
                .join("org.chromium.Chromium")
                .join("config")
                .join("chromium"),
        ),
        "edge" => (
            config.join("microsoft-edge"),
            home.join(".var")
                .join("app")
                .join("com.microsoft.Edge")
                .join("config")
                .join("microsoft-edge"),
        ),
        _ => return name.to_string(),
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
        if let Some(home) = dirs::home_dir() {
            let cfg = dirs::config_dir().unwrap_or_else(|| home.join(".config"));
            let firefox_dirs = [
                (home.join(".mozilla").join("firefox"), "firefox".to_string()),
                (
                    home.join(".var")
                        .join("app")
                        .join("org.mozilla.firefox")
                        .join(".mozilla")
                        .join("firefox"),
                    format!(
                        "firefox:{}",
                        home.join(".var")
                            .join("app")
                            .join("org.mozilla.firefox")
                            .join(".mozilla")
                            .join("firefox")
                            .to_string_lossy()
                    ),
                ),
            ];
            for (dir, arg) in firefox_dirs {
                if dir.is_dir() {
                    consider(newest_firefox_cookies_mtime(&dir), arg);
                }
            }

            let chromium_dirs = [
                (cfg.join("BraveSoftware").join("Brave-Browser"), "brave".to_string()),
                (
                    home.join(".var")
                        .join("app")
                        .join("com.brave.Browser")
                        .join("config")
                        .join("BraveSoftware")
                        .join("Brave-Browser"),
                    format!(
                        "brave:{}",
                        home.join(".var")
                            .join("app")
                            .join("com.brave.Browser")
                            .join("config")
                            .join("BraveSoftware")
                            .join("Brave-Browser")
                            .to_string_lossy()
                    ),
                ),
                (cfg.join("google-chrome"), "chrome".to_string()),
                (
                    home.join(".var")
                        .join("app")
                        .join("com.google.Chrome")
                        .join("config")
                        .join("google-chrome"),
                    format!(
                        "chrome:{}",
                        home.join(".var")
                            .join("app")
                            .join("com.google.Chrome")
                            .join("config")
                            .join("google-chrome")
                            .to_string_lossy()
                    ),
                ),
                (cfg.join("chromium"), "chromium".to_string()),
                (
                    home.join(".var")
                        .join("app")
                        .join("org.chromium.Chromium")
                        .join("config")
                        .join("chromium"),
                    format!(
                        "chromium:{}",
                        home.join(".var")
                            .join("app")
                            .join("org.chromium.Chromium")
                            .join("config")
                            .join("chromium")
                            .to_string_lossy()
                    ),
                ),
                (cfg.join("microsoft-edge"), "edge".to_string()),
                (
                    home.join(".var")
                        .join("app")
                        .join("com.microsoft.Edge")
                        .join("config")
                        .join("microsoft-edge"),
                    format!(
                        "edge:{}",
                        home.join(".var")
                            .join("app")
                            .join("com.microsoft.Edge")
                            .join("config")
                            .join("microsoft-edge")
                            .to_string_lossy()
                    ),
                ),
            ];
            for (dir, arg) in chromium_dirs {
                if dir.is_dir() {
                    consider(newest_chromium_cookies_mtime(&dir), arg);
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
    #[allow(dead_code)]
    profile_dir: PathBuf,
}

impl LoginSession {
    /// Terminates the login browser process cleanly.
    pub fn close(&self) {
        if let Ok(mut guard) = self.child.lock()
            && let Some(mut child) = guard.take()
        {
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

    let profile_dir = dirs::data_local_dir()
        .ok_or_else(|| anyhow::anyhow!("No se pudo determinar la carpeta de datos locales."))?
        .join("download-any")
        .join("login-profile");
    fs::create_dir_all(&profile_dir)
        .with_context(|| format!("No se pudo crear el perfil de sesión en {}", profile_dir.display()))?;

    let child = Command::new(&browser_exe)
        .arg(format!("--user-data-dir={}", profile_dir.to_string_lossy()))
        .arg(format!("--remote-debugging-port={port}"))
        .arg("--no-first-run")
        .arg("--no-default-browser-check")
        .arg(initial_url)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .with_context(|| format!("No se pudo abrir el navegador ({})", browser_exe.display()))?;

    Ok(LoginSession {
        child: Mutex::new(Some(child)),
        port,
        profile_dir,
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
    if let Some(parent) = cookies_path.parent() {
        fs::create_dir_all(parent)?;
    }
    fs::write(&cookies_path, netscape)
        .with_context(|| format!("No se pudo guardar {}", cookies_path.display()))?;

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

    let payload_len: usize = match len7 {
        0..=125 => len7 as usize,
        126 => {
            let mut ext = [0u8; 2];
            reader.read_exact(&mut ext)?;
            u16::from_be_bytes(ext) as usize
        }
        127 => {
            let mut ext = [0u8; 8];
            reader.read_exact(&mut ext)?;
            let n = u64::from_be_bytes(ext);
            usize::try_from(n).context("Frame WebSocket demasiado grande.")?
        }
        _ => unreachable!(),
    };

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

/// Converts a CDP `Storage.getCookies` JSON array into a standard Netscape HTTP Cookie File.
pub fn format_netscape_cookies(cookies: &[serde_json::Value]) -> String {
    let mut out = String::from(
        "# Netscape HTTP Cookie File\n\
         # https://curl.se/docs/http-cookies.html\n\
         # This file was generated by Download Any.\n\n",
    );

    for cookie in cookies {
        let domain = cookie
            .get("domain")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim();
        let name = cookie
            .get("name")
            .and_then(|v| v.as_str())
            .unwrap_or("");
        if domain.is_empty() || name.is_empty() {
            continue;
        }

        let include_subdomains = if domain.starts_with('.') {
            "TRUE"
        } else {
            "FALSE"
        };
        let path = cookie
            .get("path")
            .and_then(|v| v.as_str())
            .filter(|p| !p.is_empty())
            .unwrap_or("/");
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
}
