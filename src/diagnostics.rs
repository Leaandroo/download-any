use crate::bundled::BundledRuntime;
use crate::config::{CookiesBrowser, DownloadConfig};
use crate::utils::hidden_command;
use crate::ytdlp::redact_sensitive_text;
use std::collections::BTreeSet;
use std::fs::{self, OpenOptions};
use std::path::Path;
use std::process::Stdio;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Instant;

const STORAGE_ERROR_THRESHOLD_BYTES: u64 = 50 * 1024 * 1024; // 50 MiB
const STORAGE_WARN_THRESHOLD_BYTES: u64 = 250 * 1024 * 1024; // 250 MiB
const MAX_RECENT_LOGS_IN_REPORT: usize = 15;

static PROBE_FILE_SEQ: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CheckSeverity {
    Ok,
    Warning,
    Error,
}

impl CheckSeverity {
    pub fn tag(self) -> &'static str {
        match self {
            Self::Ok => "OK",
            Self::Warning => "WARN",
            Self::Error => "ERROR",
        }
    }

    pub fn ui_label(self) -> &'static str {
        match self {
            Self::Ok => "OK",
            Self::Warning => "AVISO",
            Self::Error => "ERROR",
        }
    }
}

#[derive(Debug, Clone)]
pub struct DiagnosticCheck {
    pub id: &'static str,
    pub title: String,
    pub severity: CheckSeverity,
    pub summary: String,
    pub detail: Option<String>,
}

#[derive(Debug, Clone)]
pub struct DiagnosticReport {
    pub app_version: String,
    pub os_info: String,
    pub checks: Vec<DiagnosticCheck>,
}

/// Runs the complete local health & network diagnostics suite synchronously.
/// Intended to be invoked on a background worker thread.
pub fn run_diagnostics(
    runtime: Option<&BundledRuntime>,
    config: &DownloadConfig,
) -> DiagnosticReport {
    let mut checks = Vec::with_capacity(8);

    // 1. Embedded binaries: yt-dlp, FFmpeg, FFprobe, QuickJS
    checks.push(check_ytdlp(runtime));
    checks.push(check_ffmpeg_binary(
        "ffmpeg",
        "FFmpeg",
        runtime.map(|rt| rt.ffmpeg_path.as_path()),
    ));
    checks.push(check_ffmpeg_binary(
        "ffprobe",
        "FFprobe",
        runtime.map(|rt| rt.ffprobe_path.as_path()),
    ));
    checks.push(check_quickjs(runtime));

    // 2. Output folder permissions & free disk space
    checks.push(check_storage_and_folder(config));

    // 3. Cookies / session status (metadata only, zero secret values)
    checks.push(check_cookies_status(config));

    // 4. HTTPS connectivity checks (GitHub releases & extractor endpoint)
    checks.push(check_https_endpoint(
        "net_github",
        "Red · GitHub Releases",
        "https://api.github.com/repos/Leaandroo/download-any/releases/latest",
        true,
    ));
    checks.push(check_https_endpoint(
        "net_extractor",
        "Red · Extractor (YouTube)",
        "https://www.youtube.com/generate_204",
        false,
    ));

    DiagnosticReport {
        app_version: env!("CARGO_PKG_VERSION").to_string(),
        os_info: format!("{} ({})", std::env::consts::OS, std::env::consts::ARCH),
        checks,
    }
}

fn check_ytdlp(runtime: Option<&BundledRuntime>) -> DiagnosticCheck {
    let Some(rt) = runtime else {
        return DiagnosticCheck {
            id: "ytdlp",
            title: "yt-dlp".to_string(),
            severity: CheckSeverity::Error,
            summary: "El entorno local no se pudo inicializar.".to_string(),
            detail: None,
        };
    };

    if !rt.ytdlp_path.is_file() {
        return DiagnosticCheck {
            id: "ytdlp",
            title: "yt-dlp".to_string(),
            severity: CheckSeverity::Error,
            summary: "Binario yt-dlp no encontrado.".to_string(),
            detail: None,
        };
    }

    match crate::ytdlp::query_ytdlp_version_at(&rt.ytdlp_path) {
        Some(ver) => DiagnosticCheck {
            id: "ytdlp",
            title: "yt-dlp".to_string(),
            severity: CheckSeverity::Ok,
            summary: format!("v{ver}"),
            detail: Some(match rt.source {
                crate::bundled::RuntimeSource::EmbeddedExtracted => {
                    "Binario empaquetado activo".to_string()
                }
                crate::bundled::RuntimeSource::PortableAdjacent => {
                    "Binario portable junto al ejecutable".to_string()
                }
            }),
        },
        None => DiagnosticCheck {
            id: "ytdlp",
            title: "yt-dlp".to_string(),
            severity: CheckSeverity::Warning,
            summary: "Presente, pero no respondió a --version.".to_string(),
            detail: Some("Puede estar bloqueado por antivirus o permisos de ejecución.".to_string()),
        },
    }
}

fn check_ffmpeg_binary(
    id: &'static str,
    title: &str,
    path: Option<&Path>,
) -> DiagnosticCheck {
    let Some(bin) = path else {
        return DiagnosticCheck {
            id,
            title: title.to_string(),
            severity: CheckSeverity::Error,
            summary: "Entorno no inicializado.".to_string(),
            detail: None,
        };
    };

    if !bin.is_file() {
        return DiagnosticCheck {
            id,
            title: title.to_string(),
            severity: CheckSeverity::Error,
            summary: format!("Binario {title} no encontrado."),
            detail: None,
        };
    }

    match query_first_line_version(bin, &["-version"]) {
        Some(line) => DiagnosticCheck {
            id,
            title: title.to_string(),
            severity: CheckSeverity::Ok,
            summary: summarize_ffmpeg_version_line(&line),
            detail: None,
        },
        None => DiagnosticCheck {
            id,
            title: title.to_string(),
            severity: CheckSeverity::Warning,
            summary: "Presente, pero no respondió a -version.".to_string(),
            detail: None,
        },
    }
}

fn check_quickjs(runtime: Option<&BundledRuntime>) -> DiagnosticCheck {
    let Some(rt) = runtime else {
        return DiagnosticCheck {
            id: "qjs",
            title: "QuickJS".to_string(),
            severity: CheckSeverity::Warning,
            summary: "Entorno no inicializado.".to_string(),
            detail: None,
        };
    };

    let Some(qjs_path) = rt.qjs_path.as_deref() else {
        return DiagnosticCheck {
            id: "qjs",
            title: "QuickJS".to_string(),
            severity: CheckSeverity::Warning,
            summary: "No disponible en el paquete local.".to_string(),
            detail: Some(
                "Algunos extractores que evalúan desafíos JS pueden requerirlo.".to_string(),
            ),
        };
    };

    if !qjs_path.is_file() {
        return DiagnosticCheck {
            id: "qjs",
            title: "QuickJS".to_string(),
            severity: CheckSeverity::Warning,
            summary: "Archivo de QuickJS faltante.".to_string(),
            detail: None,
        };
    }

    let version_line = query_first_line_version(qjs_path, &["--version"])
        .or_else(|| query_first_line_version(qjs_path, &["-h"]));
    match version_line {
        Some(line) => DiagnosticCheck {
            id: "qjs",
            title: "QuickJS".to_string(),
            severity: CheckSeverity::Ok,
            summary: line.chars().take(64).collect(),
            detail: None,
        },
        None => DiagnosticCheck {
            id: "qjs",
            title: "QuickJS".to_string(),
            severity: CheckSeverity::Ok,
            summary: "Binario disponible".to_string(),
            detail: None,
        },
    }
}

fn query_first_line_version(bin: &Path, args: &[&str]) -> Option<String> {
    let output = hidden_command(bin)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .output()
        .ok()?;
    let stdout = String::from_utf8_lossy(&output.stdout);
    let first_stdout = stdout.lines().find(|l| !l.trim().is_empty());
    if let Some(line) = first_stdout {
        return Some(line.trim().to_string());
    }
    let stderr = String::from_utf8_lossy(&output.stderr);
    stderr
        .lines()
        .find(|l| !l.trim().is_empty())
        .map(|l| l.trim().to_string())
}

pub(crate) fn summarize_ffmpeg_version_line(line: &str) -> String {
    let trimmed = line.trim();
    if let Some(idx) = trimmed.find(" Copyright") {
        return trimmed[..idx].trim().to_string();
    }
    trimmed.chars().take(72).collect()
}

fn check_storage_and_folder(config: &DownloadConfig) -> DiagnosticCheck {
    let target_dir = config.effective_output_dir();
    let writable = probe_directory_writable(&target_dir);
    let free_bytes = query_available_disk_bytes(&target_dir);
    let (severity, summary) = classify_storage_status(writable, free_bytes);
    let detail = if writable {
        Some(redact_personal_paths(&target_dir.to_string_lossy()))
    } else {
        Some(format!(
            "Verificá permisos de escritura en {}.",
            redact_personal_paths(&target_dir.to_string_lossy())
        ))
    };

    DiagnosticCheck {
        id: "storage",
        title: "Carpeta y almacenamiento".to_string(),
        severity,
        summary,
        detail,
    }
}

pub(crate) fn probe_directory_writable(dir: &Path) -> bool {
    if !dir.exists() && fs::create_dir_all(dir).is_err() {
        return false;
    }
    if !dir.is_dir() {
        return false;
    }
    let seq = PROBE_FILE_SEQ.fetch_add(1, Ordering::Relaxed);
    let probe_path = dir.join(format!(
        ".download-any-diag-{}-{seq}.tmp",
        std::process::id()
    ));
    let created = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&probe_path);
    match created {
        Ok(file) => {
            drop(file);
            let _ = fs::remove_file(&probe_path);
            true
        }
        Err(_) => false,
    }
}

pub(crate) fn classify_storage_status(
    writable: bool,
    free_bytes: Option<u64>,
) -> (CheckSeverity, String) {
    if !writable {
        return (
            CheckSeverity::Error,
            "Sin permisos de escritura en la carpeta de descargas.".to_string(),
        );
    }
    let Some(bytes) = free_bytes else {
        return (
            CheckSeverity::Ok,
            "Carpeta escribible (espacio libre no disponible).".to_string(),
        );
    };

    let human = format_bytes_human(bytes);
    if bytes < STORAGE_ERROR_THRESHOLD_BYTES {
        (
            CheckSeverity::Error,
            format!("Espacio crítico en disco: solo {human} libres."),
        )
    } else if bytes < STORAGE_WARN_THRESHOLD_BYTES {
        (
            CheckSeverity::Warning,
            format!("Carpeta escribible · espacio bajo ({human} libres)."),
        )
    } else {
        (
            CheckSeverity::Ok,
            format!("Carpeta escribible · {human} libres."),
        )
    }
}

pub(crate) fn format_bytes_human(bytes: u64) -> String {
    const KIB: f64 = 1024.0;
    const MIB: f64 = KIB * 1024.0;
    const GIB: f64 = MIB * 1024.0;
    let b = bytes as f64;
    if b >= GIB {
        format!("{:.1} GB", b / GIB)
    } else if b >= MIB {
        format!("{:.0} MB", b / MIB)
    } else if b >= KIB {
        format!("{:.0} KB", b / KIB)
    } else {
        format!("{bytes} B")
    }
}

#[cfg(windows)]
#[link(name = "kernel32")]
unsafe extern "system" {
    fn GetDiskFreeSpaceExW(
        lp_directory_name: *const u16,
        lp_free_bytes_available_to_caller: *mut u64,
        lp_total_number_of_bytes: *mut u64,
        lp_total_number_of_free_bytes: *mut u64,
    ) -> i32;
}

#[cfg(windows)]
fn query_available_disk_bytes(dir: &Path) -> Option<u64> {
    use std::os::windows::ffi::OsStrExt;
    let mut wide: Vec<u16> = dir.as_os_str().encode_wide().collect();
    if wide.contains(&0) {
        return None;
    }
    wide.push(0);
    let mut avail: u64 = 0;
    let mut total: u64 = 0;
    let mut free: u64 = 0;
    // SAFETY: `wide` is NUL-terminated UTF-16 and all out-pointers are valid writable `u64`s.
    let ok = unsafe { GetDiskFreeSpaceExW(wide.as_ptr(), &mut avail, &mut total, &mut free) };
    if ok != 0 { Some(avail) } else { None }
}

#[cfg(not(windows))]
fn query_available_disk_bytes(dir: &Path) -> Option<u64> {
    let output = hidden_command("df")
        .args(["-kP"])
        .arg(dir)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .output()
        .ok()?;
    if !output.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&output.stdout);
    let data_line = text.lines().nth(1)?;
    let cols: Vec<&str> = data_line.split_whitespace().collect();
    if cols.len() < 4 {
        return None;
    }
    let avail_kib: u64 = cols[3].parse().ok()?;
    avail_kib.checked_mul(1024)
}

fn check_cookies_status(config: &DownloadConfig) -> DiagnosticCheck {
    if config.cookies_browser != CookiesBrowser::None {
        return DiagnosticCheck {
            id: "cookies",
            title: "Cookies y sesión".to_string(),
            severity: CheckSeverity::Ok,
            summary: format!("Lectura desde navegador ({}).", config.cookies_browser.label()),
            detail: Some("Los valores de sesión nunca se incluyen en los reportes.".to_string()),
        };
    }

    let custom_path = config.cookies_file.trim();
    if !custom_path.is_empty() {
        let p = Path::new(custom_path);
        return inspect_cookies_file_check(p, "Archivo de cookies configurado");
    }

    if let Some(managed) = crate::cookies::managed_cookies_path()
        && managed.is_file()
    {
        return inspect_cookies_file_check(&managed, "Sesión integrada");
    }

    DiagnosticCheck {
        id: "cookies",
        title: "Cookies y sesión".to_string(),
        severity: CheckSeverity::Ok,
        summary: "Sin cookies configuradas (modo anónimo).".to_string(),
        detail: Some(
            "Podés iniciar sesión en Ajustes → Red si un video requiere cuenta.".to_string(),
        ),
    }
}

pub(crate) fn inspect_cookies_file_metadata(path: &Path) -> Result<(usize, Vec<String>), String> {
    if !path.is_file() {
        return Err("El archivo de cookies no existe.".to_string());
    }
    let raw = fs::read_to_string(path).map_err(|_| "No se pudo leer el archivo de cookies.".to_string())?;
    let mut count = 0usize;
    let mut domains = BTreeSet::new();

    for line in raw.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() >= 7 {
            let domain = cols[0].trim().trim_start_matches('.').to_ascii_lowercase();
            if !domain.is_empty() {
                count += 1;
                domains.insert(normalize_cookie_domain_label(&domain));
            }
        }
    }

    Ok((count, domains.into_iter().collect()))
}

fn normalize_cookie_domain_label(domain: &str) -> String {
    let parts: Vec<&str> = domain.split('.').filter(|p| !p.is_empty()).collect();
    if parts.len() >= 2 {
        format!("{}.{}", parts[parts.len() - 2], parts[parts.len() - 1])
    } else {
        domain.to_string()
    }
}

fn inspect_cookies_file_check(path: &Path, source_label: &str) -> DiagnosticCheck {
    match inspect_cookies_file_metadata(path) {
        Ok((0, _)) => DiagnosticCheck {
            id: "cookies",
            title: "Cookies y sesión".to_string(),
            severity: CheckSeverity::Warning,
            summary: format!("{source_label} presente pero sin entradas válidas."),
            detail: None,
        },
        Ok((count, domains)) => {
            let domain_preview = if domains.is_empty() {
                String::new()
            } else {
                let shown: Vec<&str> = domains.iter().take(4).map(String::as_str).collect();
                format!("Dominios: {}", shown.join(", "))
            };
            DiagnosticCheck {
                id: "cookies",
                title: "Cookies y sesión".to_string(),
                severity: CheckSeverity::Ok,
                summary: format!("{source_label} activa ({count} entradas)."),
                detail: (!domain_preview.is_empty()).then_some(domain_preview),
            }
        }
        Err(err) => DiagnosticCheck {
            id: "cookies",
            title: "Cookies y sesión".to_string(),
            severity: CheckSeverity::Warning,
            summary: format!("{source_label}: {err}"),
            detail: None,
        },
    }
}

fn check_https_endpoint(
    id: &'static str,
    title: &str,
    url: &str,
    allow_github_rate_limit: bool,
) -> DiagnosticCheck {
    let null_sink = if cfg!(windows) { "NUL" } else { "/dev/null" };
    let started = Instant::now();
    let output = hidden_command("curl")
        .args([
            "-sS",
            "-o",
            null_sink,
            "-w",
            "%{http_code}",
            "--proto",
            "=https",
            "--connect-timeout",
            "5",
            "--max-time",
            "10",
            "-A",
            concat!("Download-Any/", env!("CARGO_PKG_VERSION")),
            url,
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .output();
    let elapsed_ms = started.elapsed().as_millis();

    match output {
        Ok(out) => {
            let code_str = String::from_utf8_lossy(&out.stdout).trim().to_string();
            let http_code: u16 = code_str.parse().unwrap_or(0);
            if out.status.success() && (200..400).contains(&http_code) {
                DiagnosticCheck {
                    id,
                    title: title.to_string(),
                    severity: CheckSeverity::Ok,
                    summary: format!("HTTPS accesible (HTTP {http_code} · {elapsed_ms} ms)."),
                    detail: None,
                }
            } else if allow_github_rate_limit && http_code == 403 {
                DiagnosticCheck {
                    id,
                    title: title.to_string(),
                    severity: CheckSeverity::Warning,
                    summary: format!("GitHub accesible pero con límite temporal (HTTP 403 · {elapsed_ms} ms)."),
                    detail: None,
                }
            } else {
                let stderr = String::from_utf8_lossy(&out.stderr).trim().to_string();
                let summary = if http_code > 0 {
                    format!("Respuesta inesperada HTTP {http_code} ({elapsed_ms} ms).")
                } else {
                    "Sin conexión HTTPS o tiempo agotado.".to_string()
                };
                DiagnosticCheck {
                    id,
                    title: title.to_string(),
                    severity: CheckSeverity::Error,
                    summary,
                    detail: (!stderr.is_empty()).then(|| redact_diagnostic_text(&stderr)),
                }
            }
        }
        Err(_) => DiagnosticCheck {
            id,
            title: title.to_string(),
            severity: CheckSeverity::Warning,
            summary: "No se pudo ejecutar curl para probar la conectividad.".to_string(),
            detail: None,
        },
    }
}

/// Masks personal OS home directory paths (`C:\Users\<name>`, `/Users/<name>`, `/home/<name>`)
/// so copied diagnostic reports never expose the local OS username.
pub fn redact_personal_paths(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let bytes = input.as_bytes();
    let mut i = 0;

    while i < bytes.len() {
        // Windows: `<Drive>:\Users\<user>` or `<Drive>:/Users/<user>`
        if i + 8 < bytes.len()
            && bytes[i].is_ascii_alphabetic()
            && bytes[i + 1] == b':'
            && (bytes[i + 2] == b'\\' || bytes[i + 2] == b'/')
            && input[i + 3..].len() >= 6
            && input[i + 3..i + 8].eq_ignore_ascii_case("users")
            && (bytes[i + 8] == b'\\' || bytes[i + 8] == b'/')
        {
            let mut end = i + 9;
            while end < bytes.len()
                && !matches!(
                    bytes[end],
                    b'\\' | b'/' | b' ' | b'\t' | b'\r' | b'\n' | b'"' | b'\'' | b')' | b']'
                )
            {
                end += 1;
            }
            if end > i + 9 {
                out.push_str("<USER_DIR>");
                i = end;
                continue;
            }
        }

        // macOS `/Users/<user>` or Linux `/home/<user>`
        let unix_prefix_len = if input[i..].starts_with("/Users/") {
            Some(7)
        } else if input[i..].starts_with("/home/") {
            Some(6)
        } else {
            None
        };

        if let Some(plen) = unix_prefix_len {
            let preceded_by_ident = i > 0
                && (bytes[i - 1].is_ascii_alphanumeric()
                    || bytes[i - 1] == b'_'
                    || bytes[i - 1] == b'-');
            if !preceded_by_ident {
                let mut end = i + plen;
                while end < bytes.len()
                    && !matches!(
                        bytes[end],
                        b'/' | b' ' | b'\t' | b'\r' | b'\n' | b'"' | b'\'' | b')' | b']' | b':'
                    )
                {
                    end += 1;
                }
                if end > i + plen {
                    out.push_str("<USER_DIR>");
                    i = end;
                    continue;
                }
            }
        }

        if let Some(ch) = input[i..].chars().next() {
            out.push(ch);
            i += ch.len_utf8();
        } else {
            break;
        }
    }

    out
}

/// Applies both sensitive token/cookie/query redaction and personal path masking.
pub fn redact_diagnostic_text(input: &str) -> String {
    let without_secrets = redact_sensitive_text(input);
    redact_personal_paths(&without_secrets)
}

/// Formats a complete, privacy-safe plain-text diagnostic report suitable for sharing.
pub fn format_redacted_report(report: &DiagnosticReport, recent_logs: &[String]) -> String {
    let mut lines = Vec::new();
    lines.push(format!(
        "=== Download Any · Reporte de diagnóstico (v{}) ===",
        report.app_version
    ));
    lines.push(format!("Sistema: {}", report.os_info));
    lines.push(String::new());
    lines.push("Chequeos:".to_string());

    for check in &report.checks {
        lines.push(format!(
            "- [{}] {}: {}",
            check.severity.tag(),
            check.title,
            redact_diagnostic_text(&check.summary)
        ));
        if let Some(detail) = &check.detail
            && !detail.trim().is_empty()
        {
            lines.push(format!("    {}", redact_diagnostic_text(detail)));
        }
    }

    let tail_logs: Vec<String> = recent_logs
        .iter()
        .rev()
        .filter(|l| !l.trim().is_empty())
        .take(MAX_RECENT_LOGS_IN_REPORT)
        .collect::<Vec<_>>()
        .into_iter()
        .rev()
        .map(|l| redact_diagnostic_text(l))
        .collect();

    lines.push(String::new());
    if tail_logs.is_empty() {
        lines.push("Logs recientes: (sin registros en esta sesión)".to_string());
    } else {
        lines.push(format!("Logs recientes (últimos {}):", tail_logs.len()));
        for entry in tail_logs {
            lines.push(format!("  {entry}"));
        }
    }

    lines.join("\n")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    fn make_temp_dir(prefix: &str) -> PathBuf {
        let seq = PROBE_FILE_SEQ.fetch_add(1, Ordering::SeqCst);
        let dir = std::env::temp_dir().join(format!(
            "download-any-diag-test-{prefix}-{}-{seq}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn redact_personal_paths_masks_windows_macos_and_linux_homes() {
        assert_eq!(
            redact_personal_paths(r"Guardado en C:\Users\Leandro\Downloads\clip.mp4"),
            r"Guardado en <USER_DIR>\Downloads\clip.mp4"
        );
        assert_eq!(
            redact_personal_paths("Error reading C:/Users/Alice/AppData/Local/download-any"),
            "Error reading <USER_DIR>/AppData/Local/download-any"
        );
        assert_eq!(
            redact_personal_paths("Failed opening /Users/bob/Downloads/file.mp4"),
            "Failed opening <USER_DIR>/Downloads/file.mp4"
        );
        assert_eq!(
            redact_personal_paths("No access to /home/carol/Videos/test.mkv"),
            "No access to <USER_DIR>/Videos/test.mkv"
        );
        // Non-home paths remain untouched
        assert_eq!(
            redact_personal_paths("Binary at /usr/local/bin/ffmpeg"),
            "Binary at /usr/local/bin/ffmpeg"
        );
    }

    #[test]
    fn classify_storage_status_applies_thresholds_and_write_permissions() {
        let (sev, _) = classify_storage_status(false, Some(10 * 1024 * 1024 * 1024));
        assert_eq!(sev, CheckSeverity::Error);

        let (sev, _) = classify_storage_status(true, Some(10 * 1024 * 1024));
        assert_eq!(sev, CheckSeverity::Error);

        let (sev, _) = classify_storage_status(true, Some(120 * 1024 * 1024));
        assert_eq!(sev, CheckSeverity::Warning);

        let (sev, msg) = classify_storage_status(true, Some(4 * 1024 * 1024 * 1024));
        assert_eq!(sev, CheckSeverity::Ok);
        assert!(msg.contains("4.0 GB"));
    }

    #[test]
    fn probe_directory_writable_succeeds_and_cleans_up_probe_file() {
        let dir = make_temp_dir("writable");
        assert!(probe_directory_writable(&dir));
        let remaining: Vec<_> = fs::read_dir(&dir).unwrap().collect();
        assert!(remaining.is_empty(), "probe temp file must be removed");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn inspect_cookies_file_metadata_counts_domains_without_exposing_values() {
        let dir = make_temp_dir("cookies");
        let file = dir.join("cookies.txt");
        let content = "\
# Netscape HTTP Cookie File
.youtube.com\tTRUE\t/\tTRUE\t2147483647\tSID\tSUPER_SECRET_SID_VALUE_999
.accounts.google.com\tTRUE\t/\tTRUE\t2147483647\tHSID\tANOTHER_SECRET_TOKEN
.x.com\tTRUE\t/\tTRUE\t2147483647\tauth_token\tTWITTER_SECRET_COOKIE
";
        fs::write(&file, content).unwrap();

        let (count, domains) = inspect_cookies_file_metadata(&file).unwrap();
        assert_eq!(count, 3);
        assert_eq!(domains, vec!["google.com", "x.com", "youtube.com"]);

        let check = inspect_cookies_file_check(&file, "Sesión integrada");
        assert_eq!(check.severity, CheckSeverity::Ok);
        let serialized = format!("{} {:?}", check.summary, check.detail);
        assert!(!serialized.contains("SUPER_SECRET_SID_VALUE_999"));
        assert!(!serialized.contains("TWITTER_SECRET_COOKIE"));
        assert!(!serialized.contains("auth_token"));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn format_redacted_report_filters_tokens_cookies_query_params_and_personal_paths() {
        let report = DiagnosticReport {
            app_version: "0.5.3".to_string(),
            os_info: "windows (x86_64)".to_string(),
            checks: vec![DiagnosticCheck {
                id: "storage",
                title: "Carpeta y almacenamiento".to_string(),
                severity: CheckSeverity::Ok,
                summary: "Carpeta escribible · 12.0 GB libres.".to_string(),
                detail: Some(r"C:\Users\Leandro\Downloads".to_string()),
            }],
        };

        let logs = vec![
            "ERROR: https://example.com/v?token=SECRET123&sig=DEAD#frag".to_string(),
            "Cookie: sessionid=MY_PRIVATE_SESSION".to_string(),
            r"Path: C:\Users\Leandro\Videos\clip.mp4".to_string(),
            "Authorization: Bearer super_secret_jwt_token".to_string(),
        ];

        let formatted = format_redacted_report(&report, &logs);
        assert!(formatted.contains("Download Any · Reporte de diagnóstico (v0.5.3)"));
        assert!(formatted.contains("[OK] Carpeta y almacenamiento"));
        assert!(formatted.contains("<USER_DIR>\\Downloads"));
        assert!(formatted.contains("<USER_DIR>\\Videos\\clip.mp4"));
        assert!(!formatted.contains("Leandro"));
        assert!(!formatted.contains("SECRET123"));
        assert!(!formatted.contains("MY_PRIVATE_SESSION"));
        assert!(!formatted.contains("super_secret_jwt_token"));
    }

    #[test]
    fn summarize_ffmpeg_version_line_strips_copyright_tail() {
        let line = "ffmpeg version 7.1-essentials Copyright (c) 2000-2024 the FFmpeg developers";
        assert_eq!(
            summarize_ffmpeg_version_line(line),
            "ffmpeg version 7.1-essentials"
        );
    }
}
