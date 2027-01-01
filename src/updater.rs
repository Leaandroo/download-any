use crate::utils::{hidden_command, remove_stale_old_for};
use anyhow::{Context, Result, bail};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::ffi::{OsStr, OsString};
use std::fs::{self, File, OpenOptions};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::{Mutex, OnceLock};
use url::Url;

const GITHUB_LATEST_RELEASE_API: &str =
    "https://api.github.com/repos/Leaandroo/download-any/releases/latest";
const GITHUB_RELEASES_FALLBACK_URL: &str =
    "https://github.com/Leaandroo/download-any/releases/latest";
const GITHUB_REPO_RELEASES_PATH_PREFIX: &str = "/leaandroo/download-any/releases";
const LINUX_DELETED_EXE_SUFFIX: &str = " (deleted)";

static STARTUP_EXE_PATH: OnceLock<PathBuf> = OnceLock::new();
static UPDATED_EXE_PATH: Mutex<Option<PathBuf>> = Mutex::new(None);

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AppUpdateOutcome {
    UpToDate,
    Updated {
        version: String,
    },
    ManualDownloadNeeded {
        url: String,
        reason: String,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct ReleaseAssetUrls {
    binary_url: String,
    sha256sums_url: String,
}

const CURL_TEXT_MAX_FILESIZE: &str = "10485760"; // 10 MiB for release JSON / SHA256SUMS.txt
const CURL_BINARY_MAX_FILESIZE: &str = "314572800"; // 300 MiB upper bound for self-update binary

/// Resolves the `curl` executable safely, avoiding Windows CWD binary planting
/// by preferring `%SystemRoot%\System32\curl.exe`.
pub(crate) fn resolve_curl_program() -> PathBuf {
    #[cfg(windows)]
    {
        let sys_root = std::env::var_os("SystemRoot")
            .filter(|v| !v.is_empty())
            .or_else(|| std::env::var_os("WINDIR").filter(|v| !v.is_empty()));
        if let Some(root) = sys_root {
            let candidate = PathBuf::from(root).join("System32").join("curl.exe");
            if candidate.is_file() {
                return candidate;
            }
        }
        let fallback = PathBuf::from(r"C:\Windows\System32\curl.exe");
        if fallback.is_file() {
            return fallback;
        }
        PathBuf::from("curl.exe")
    }
    #[cfg(not(windows))]
    {
        PathBuf::from("curl")
    }
}

pub(crate) fn curl_command() -> Command {
    let mut cmd = hidden_command(resolve_curl_program());
    cmd.stdin(Stdio::null());
    cmd
}

fn validate_https_url(raw: &str) -> Result<()> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed != raw || trimmed.bytes().any(|b| b.is_ascii_control()) {
        bail!("URL de actualización inválida o vacía.");
    }

    let parsed = Url::parse(trimmed)
        .with_context(|| format!("URL de actualización inválida: {trimmed}"))?;
    if parsed.scheme() != "https" {
        bail!("Se rechazó una URL no HTTPS para actualización: {trimmed}");
    }
    if parsed.host_str().is_none_or(str::is_empty) {
        bail!("La URL HTTPS de actualización no contiene un host válido: {trimmed}");
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        bail!("Se rechazó una URL de actualización con credenciales incrustadas.");
    }

    Ok(())
}

/// Strictly validates that `url` points to a trusted GitHub Releases page for this repository.
///
/// Only accepts `https://` (case-insensitive) URLs with host `github.com` (optional `:443` port),
/// no userinfo (`@`), no backslashes, no whitespace or control characters, and a normalized path
/// under `/Leaandroo/download-any/releases` (case-insensitive on owner/repo).
pub(crate) fn validate_github_release_url(url: &str) -> std::result::Result<&str, String> {
    if url.is_empty()
        || url.trim() != url
        || url.chars().any(|c| c.is_control() || c.is_whitespace())
    {
        return Err("La URL de actualización está vacía o contiene caracteres inválidos.".to_string());
    }

    if url.contains('\\') {
        return Err("La URL de actualización contiene barras invertidas no permitidas.".to_string());
    }

    let Some(scheme_prefix) = url.get(..8) else {
        return Err("La URL de actualización debe comenzar con https://.".to_string());
    };
    if !scheme_prefix.eq_ignore_ascii_case("https://") {
        return Err("Solo se permiten URLs HTTPS oficiales de GitHub.".to_string());
    }

    let after_scheme = &url[8..];
    let authority_end = after_scheme
        .find(['/', '?', '#'])
        .unwrap_or(after_scheme.len());
    let raw_authority = &after_scheme[..authority_end];
    if raw_authority.is_empty() || raw_authority.contains('@') {
        return Err(
            "La URL de actualización contiene una autoridad inválida o credenciales incrustadas."
                .to_string(),
        );
    }
    if !raw_authority.eq_ignore_ascii_case("github.com")
        && !raw_authority.eq_ignore_ascii_case("github.com:443")
    {
        return Err(
            "La URL de actualización debe apuntar exactamente a github.com (puerto estándar HTTPS)."
                .to_string(),
        );
    }

    let raw_rest = &after_scheme[authority_end..];
    let raw_path_end = raw_rest.find(['?', '#']).unwrap_or(raw_rest.len());
    let raw_path = &raw_rest[..raw_path_end];
    let lower_raw_path = raw_path.to_ascii_lowercase();
    if lower_raw_path.contains("%2f")
        || lower_raw_path.contains("%5c")
        || lower_raw_path.contains("%2e")
    {
        return Err(
            "La ruta de la URL de actualización contiene secuencias codificadas no permitidas."
                .to_string(),
        );
    }
    if raw_path.split('/').any(|seg| seg == "." || seg == "..") {
        return Err(
            "La ruta de la URL de actualización no puede contener segmentos relativos.".to_string(),
        );
    }

    let parsed = Url::parse(url)
        .map_err(|_| "La URL de actualización tiene un formato inválido.".to_string())?;
    if parsed.scheme() != "https" {
        return Err("Solo se permiten URLs HTTPS oficiales de GitHub.".to_string());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("Se rechazó una URL de actualización con credenciales incrustadas.".to_string());
    }
    if parsed.port().is_some() {
        return Err("La URL de actualización utiliza un puerto no estándar.".to_string());
    }
    if !parsed
        .host_str()
        .is_some_and(|host| host.eq_ignore_ascii_case("github.com"))
    {
        return Err("La URL de actualización no corresponde a github.com.".to_string());
    }

    let normalized_path = parsed.path().to_ascii_lowercase();
    let is_repo_releases_path = normalized_path == GITHUB_REPO_RELEASES_PATH_PREFIX
        || normalized_path
            .strip_prefix(GITHUB_REPO_RELEASES_PATH_PREFIX)
            .is_some_and(|rest| rest.starts_with('/'));
    if !is_repo_releases_path {
        return Err(
            "La URL de actualización no pertenece a las releases oficiales de Download Any en GitHub."
                .to_string(),
        );
    }

    Ok(url)
}

fn sanitize_github_release_url(raw: Option<&str>) -> String {
    raw.and_then(|candidate| validate_github_release_url(candidate).ok())
        .unwrap_or(GITHUB_RELEASES_FALLBACK_URL)
        .to_string()
}

fn resolve_release_download_urls(
    release: &Value,
    expected_name: &str,
) -> Result<Option<ReleaseAssetUrls>> {
    let tag_name = release
        .get("tag_name")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("desconocida");

    let assets = release
        .get("assets")
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[]);

    let Some(binary_asset) = assets
        .iter()
        .find(|asset| asset.get("name").and_then(Value::as_str) == Some(expected_name))
    else {
        return Ok(None);
    };

    let binary_url = binary_asset
        .get("browser_download_url")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .with_context(|| {
            format!(
                "La release {tag_name} no incluye una URL de descarga válida para {expected_name}."
            )
        })?;
    validate_https_url(binary_url)?;

    let sums_asset = assets
        .iter()
        .find(|asset| {
            asset
                .get("name")
                .and_then(Value::as_str)
                .is_some_and(|name| name.eq_ignore_ascii_case("SHA256SUMS.txt"))
        })
        .with_context(|| {
            format!(
                "La release {tag_name} no incluye SHA256SUMS.txt; actualización abortada por seguridad."
            )
        })?;

    let sha256sums_url = sums_asset
        .get("browser_download_url")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .with_context(|| {
            format!(
                "La release {tag_name} no incluye una URL válida para SHA256SUMS.txt; actualización abortada por seguridad."
            )
        })?;
    validate_https_url(sha256sums_url)?;

    Ok(Some(ReleaseAssetUrls {
        binary_url: binary_url.to_string(),
        sha256sums_url: sha256sums_url.to_string(),
    }))
}

fn current_exe_canonical() -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    #[cfg(unix)]
    {
        Some(fs::canonicalize(&exe).unwrap_or(exe))
    }
    #[cfg(not(unix))]
    {
        Some(exe)
    }
}

fn strip_deleted_suffix_from_os_str(file_name: &OsStr) -> Option<OsString> {
    #[cfg(unix)]
    {
        use std::os::unix::ffi::OsStrExt;
        let stripped = file_name
            .as_bytes()
            .strip_suffix(LINUX_DELETED_EXE_SUFFIX.as_bytes())?;
        if stripped.is_empty() {
            return None;
        }
        Some(OsStr::from_bytes(stripped).to_os_string())
    }
    #[cfg(not(unix))]
    {
        let stripped = file_name.to_str()?.strip_suffix(LINUX_DELETED_EXE_SUFFIX)?;
        if stripped.is_empty() {
            return None;
        }
        Some(OsString::from(stripped))
    }
}

/// Defense-in-depth cleanup for Linux `/proc/self/exe` paths that end with `" (deleted)"`
/// after the running binary has been unlinked or atomically replaced via `rename()`.
///
/// If `path` itself exists as a file on disk (e.g., a binary literally named `app (deleted)`),
/// it is preserved unchanged. Otherwise, when the file name ends with `" (deleted)"` and the
/// stripped path exists as a file on disk, returns the stripped path.
fn strip_linux_deleted_suffix(path: &Path) -> PathBuf {
    if path.is_file() {
        return path.to_path_buf();
    }

    let Some(file_name) = path.file_name() else {
        return path.to_path_buf();
    };
    let Some(stripped_name) = strip_deleted_suffix_from_os_str(file_name) else {
        return path.to_path_buf();
    };

    let candidate = path.with_file_name(stripped_name);
    if candidate.is_file() {
        candidate
    } else {
        path.to_path_buf()
    }
}

/// Resolves the executable path to launch on restart or target during self-update.
///
/// Priority:
/// 1. Path captured immediately before replacing the binary during an in-place update.
/// 2. Canonical path captured at application startup.
/// 3. Fallback `current_exe` path (cleaning a Linux `" (deleted)"` suffix when the stripped
///    binary exists on disk and the original path does not).
fn resolve_restart_exe_path(
    updated_exe: Option<&Path>,
    startup_exe: Option<&Path>,
    current_exe: Option<&Path>,
) -> Option<PathBuf> {
    updated_exe
        .filter(|p| !p.as_os_str().is_empty())
        .or_else(|| startup_exe.filter(|p| !p.as_os_str().is_empty()))
        .or_else(|| current_exe.filter(|p| !p.as_os_str().is_empty()))
        .map(strip_linux_deleted_suffix)
}

/// Captures the executable's canonical path at startup before any self-update replacement
/// can cause Linux `/proc/self/exe` to report a `" (deleted)"` suffix.
pub fn capture_startup_exe_path() {
    if let Some(exe) = current_exe_canonical() {
        let _ = STARTUP_EXE_PATH.set(strip_linux_deleted_suffix(&exe));
    }
}

pub(crate) fn startup_exe_path() -> Option<&'static Path> {
    STARTUP_EXE_PATH
        .get()
        .map(PathBuf::as_path)
        .filter(|p| !p.as_os_str().is_empty())
}

fn record_updated_exe_path(path: PathBuf) {
    if path.as_os_str().is_empty() {
        return;
    }
    let mut guard = UPDATED_EXE_PATH
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    *guard = Some(path);
}

fn updated_exe_path() -> Option<PathBuf> {
    let guard = UPDATED_EXE_PATH
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    guard.clone().filter(|p| !p.as_os_str().is_empty())
}

/// Removes a stale `<current_exe>.old` left behind after a Windows self-replacement.
pub fn cleanup_stale_old_exe() {
    let exe = resolve_restart_exe_path(
        updated_exe_path().as_deref(),
        startup_exe_path(),
        std::env::current_exe().ok().as_deref(),
    );
    if let Some(exe) = exe {
        remove_stale_old_for(&exe);
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum PrereleaseId {
    Numeric(u64),
    AlphaNumeric(String),
}

impl Ord for PrereleaseId {
    fn cmp(&self, other: &Self) -> std::cmp::Ordering {
        use std::cmp::Ordering;
        match (self, other) {
            (Self::Numeric(a), Self::Numeric(b)) => a.cmp(b),
            // SemVer 2.0.0 §11.4.3: numeric identifiers always have lower precedence than non-numeric.
            (Self::Numeric(_), Self::AlphaNumeric(_)) => Ordering::Less,
            (Self::AlphaNumeric(_), Self::Numeric(_)) => Ordering::Greater,
            (Self::AlphaNumeric(a), Self::AlphaNumeric(b)) => a.cmp(b),
        }
    }
}

impl PartialOrd for PrereleaseId {
    fn partial_cmp(&self, other: &Self) -> Option<std::cmp::Ordering> {
        Some(self.cmp(other))
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct ParsedSemver {
    major: u64,
    minor: u64,
    patch: u64,
    prerelease: Vec<PrereleaseId>,
}

impl Ord for ParsedSemver {
    fn cmp(&self, other: &Self) -> std::cmp::Ordering {
        use std::cmp::Ordering;
        let core = (self.major, self.minor, self.patch).cmp(&(other.major, other.minor, other.patch));
        if core != Ordering::Equal {
            return core;
        }
        // SemVer 2.0.0 §11.3: a normal version has higher precedence than a pre-release version.
        match (self.prerelease.is_empty(), other.prerelease.is_empty()) {
            (true, true) => Ordering::Equal,
            (true, false) => Ordering::Greater,
            (false, true) => Ordering::Less,
            (false, false) => self.prerelease.cmp(&other.prerelease),
        }
    }
}

impl PartialOrd for ParsedSemver {
    fn partial_cmp(&self, other: &Self) -> Option<std::cmp::Ordering> {
        Some(self.cmp(other))
    }
}

fn parse_semver_full(raw: &str) -> Option<ParsedSemver> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }

    let without_v = trimmed
        .strip_prefix('v')
        .or_else(|| trimmed.strip_prefix('V'))
        .unwrap_or(trimmed);

    // Strip build metadata (+...) which does not affect precedence per SemVer 2.0.0 §10.
    let without_build = without_v.split('+').next()?;
    let (core, pre_opt) = match without_build.split_once('-') {
        Some((c, pre)) => (c, Some(pre)),
        None => (without_build, None),
    };

    let mut parts = core.split('.');
    let major = parts.next()?.parse::<u64>().ok()?;
    let minor = parts.next()?.parse::<u64>().ok()?;
    let patch = match parts.next() {
        Some(p) => p.parse::<u64>().ok()?,
        None => 0,
    };

    if parts.next().is_some() {
        return None;
    }

    let mut prerelease = Vec::new();
    if let Some(pre) = pre_opt {
        if pre.is_empty() {
            return None;
        }
        for ident in pre.split('.') {
            if ident.is_empty()
                || !ident
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-')
            {
                return None;
            }
            if ident.bytes().all(|b| b.is_ascii_digit()) {
                let n = ident.parse::<u64>().ok()?;
                prerelease.push(PrereleaseId::Numeric(n));
            } else {
                prerelease.push(PrereleaseId::AlphaNumeric(ident.to_string()));
            }
        }
    }

    Some(ParsedSemver {
        major,
        minor,
        patch,
        prerelease,
    })
}

/// Parses a version string like `v0.2.0`, `0.2`, or `V1.4.2-beta.1+build` into `(major, minor, patch)`.
#[cfg(test)]
pub fn parse_semver(raw: &str) -> Option<(u64, u64, u64)> {
    let parsed = parse_semver_full(raw)?;
    Some((parsed.major, parsed.minor, parsed.patch))
}

/// Returns true when `remote` is strictly newer than `current` (including SemVer prerelease precedence).
pub fn is_newer_version(current: &str, remote: &str) -> bool {
    match (parse_semver_full(current), parse_semver_full(remote)) {
        (Some(cur), Some(rem)) => rem > cur,
        _ => false,
    }
}

/// Extracts the lowercase 64-char hex SHA-256 hash for `asset_name` from a `SHA256SUMS.txt` file.
pub fn parse_sha256_for_asset(sums_text: &str, asset_name: &str) -> Option<String> {
    for raw_line in sums_text.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }

        let mut split = line.splitn(2, char::is_whitespace);
        let hash = split.next()?.trim();
        let rest = split.next()?.trim();
        if hash.len() != 64 || !hash.bytes().all(|b| b.is_ascii_hexdigit()) {
            continue;
        }

        let candidate = rest.trim_start_matches('*').trim_start_matches("./");
        let candidate_basename = Path::new(candidate)
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or(candidate);

        if candidate == asset_name || candidate_basename == asset_name {
            return Some(hash.to_ascii_lowercase());
        }
    }
    None
}

/// Returns the expected GitHub Release asset name for the current OS and architecture.
pub fn expected_asset_name() -> Option<&'static str> {
    #[cfg(all(target_os = "linux", target_arch = "x86_64"))]
    {
        Some("download-any-linux-x86_64")
    }
    #[cfg(all(target_os = "windows", target_arch = "x86_64"))]
    {
        Some("download-any-windows-x86_64.exe")
    }
    #[cfg(not(any(
        all(target_os = "linux", target_arch = "x86_64"),
        all(target_os = "windows", target_arch = "x86_64")
    )))]
    {
        None
    }
}

fn build_fetch_text_curl_args(
    url_str: &str,
    accept_github_json: bool,
    connect_timeout_secs: &str,
    max_time_secs: &str,
) -> Result<Vec<String>> {
    validate_https_url(url_str)?;

    let mut args = vec![
        "-fsSL".to_string(),
        "--proto".to_string(),
        "=https".to_string(),
        "--proto-redir".to_string(),
        "=https".to_string(),
        "--globoff".to_string(),
        "--max-filesize".to_string(),
        CURL_TEXT_MAX_FILESIZE.to_string(),
        "--connect-timeout".to_string(),
        connect_timeout_secs.to_string(),
        "--max-time".to_string(),
        max_time_secs.to_string(),
        "-H".to_string(),
        "User-Agent: download-any".to_string(),
    ];
    if accept_github_json {
        args.push("-H".to_string());
        args.push("Accept: application/vnd.github+json".to_string());
    }
    args.push("--".to_string());
    args.push(url_str.to_string());
    Ok(args)
}

fn fetch_text_with_curl_timeout(
    url_str: &str,
    accept_github_json: bool,
    connect_timeout_secs: &str,
    max_time_secs: &str,
) -> Result<String> {
    let args = build_fetch_text_curl_args(
        url_str,
        accept_github_json,
        connect_timeout_secs,
        max_time_secs,
    )?;

    let mut cmd = curl_command();
    cmd.args(&args);

    let output = cmd
        .output()
        .context("No se pudo ejecutar curl para consultar actualizaciones")?;

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        if stderr.is_empty() {
            bail!(
                "curl devolvió un error ({}) al consultar {url_str}",
                output.status
            );
        } else {
            bail!("Error al consultar {url_str}: {stderr}");
        }
    }

    String::from_utf8(output.stdout).context("La respuesta recibida no es UTF-8 válido")
}

fn fetch_text_with_curl(url_str: &str, accept_github_json: bool) -> Result<String> {
    fetch_text_with_curl_timeout(url_str, accept_github_json, "15", "180")
}

/// Fetches the `tag_name` from a GitHub Releases `latest` API endpoint with a short timeout.
/// Read-only and fails silently (`None`) on any network, HTTP, or JSON error.
pub fn fetch_latest_github_tag(api_url: &str) -> Option<String> {
    let raw_json = fetch_text_with_curl_timeout(api_url, true, "5", "8").ok()?;
    let release: Value = serde_json::from_str(&raw_json).ok()?;
    release
        .get("tag_name")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

/// Lightweight, read-only check for whether a newer Download Any release exists on GitHub.
/// Never downloads or modifies any binary, and silently returns `None` on errors.
pub fn check_app_update_available() -> Option<String> {
    let tag = fetch_latest_github_tag(GITHUB_LATEST_RELEASE_API)?;
    if is_newer_version(env!("CARGO_PKG_VERSION"), &tag) {
        Some(tag)
    } else {
        None
    }
}

fn build_download_file_curl_args(url_str: &str, dest: &Path) -> Result<Vec<OsString>> {
    validate_https_url(url_str)?;

    Ok(vec![
        OsString::from("-fsSL"),
        OsString::from("--proto"),
        OsString::from("=https"),
        OsString::from("--proto-redir"),
        OsString::from("=https"),
        OsString::from("--globoff"),
        OsString::from("--max-filesize"),
        OsString::from(CURL_BINARY_MAX_FILESIZE),
        OsString::from("--connect-timeout"),
        OsString::from("15"),
        OsString::from("--max-time"),
        OsString::from("180"),
        OsString::from("-H"),
        OsString::from("User-Agent: download-any"),
        OsString::from("-o"),
        dest.as_os_str().to_os_string(),
        OsString::from("--"),
        OsString::from(url_str),
    ])
}

fn download_file_with_curl(url_str: &str, dest: &Path) -> Result<()> {
    let args = build_download_file_curl_args(url_str, dest)?;

    let output = curl_command()
        .args(&args)
        .output()
        .context("No se pudo ejecutar curl para descargar la actualización")?;

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        if stderr.is_empty() {
            bail!(
                "curl devolvió un error ({}) al descargar la actualización",
                output.status
            );
        } else {
            bail!("Error al descargar la actualización: {stderr}");
        }
    }

    Ok(())
}

fn compute_file_sha256(path: &Path) -> Result<String> {
    let mut file = File::open(path)
        .with_context(|| format!("No se pudo abrir {} para verificar SHA-256", path.display()))?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(64);
    for byte in digest {
        use std::fmt::Write as _;
        let _ = write!(&mut hex, "{byte:02x}");
    }
    Ok(hex)
}

fn verify_file_sha256_against_sums(
    sums_text: &str,
    asset_name: &str,
    file_path: &Path,
) -> Result<String> {
    let expected_hash = parse_sha256_for_asset(sums_text, asset_name).with_context(|| {
        format!(
            "SHA256SUMS.txt no contiene un hash SHA-256 válido para {asset_name}; actualización abortada por seguridad."
        )
    })?;

    let actual_hash = compute_file_sha256(file_path)?;
    if !actual_hash.eq_ignore_ascii_case(&expected_hash) {
        bail!(
            "La verificación SHA-256 falló para {asset_name} (esperado {expected_hash}, obtenido {actual_hash})."
        );
    }

    Ok(actual_hash)
}

/// Checks GitHub Releases for a newer version of Download Any, requires and verifies its SHA-256
/// against `SHA256SUMS.txt`, and atomically replaces the running executable.
pub fn check_and_apply_app_update(on_log: &mut impl FnMut(String)) -> Result<AppUpdateOutcome> {
    on_log("Consultando última versión de Download Any en GitHub...".to_string());

    let raw_json = fetch_text_with_curl(GITHUB_LATEST_RELEASE_API, true)?;
    let release: Value =
        serde_json::from_str(&raw_json).context("No se pudo interpretar la respuesta de GitHub")?;

    let tag_name = release
        .get("tag_name")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .context("La release de GitHub no contiene un tag_name válido")?;

    let html_url = sanitize_github_release_url(release.get("html_url").and_then(Value::as_str));

    let current = env!("CARGO_PKG_VERSION");
    if !is_newer_version(current, tag_name) {
        on_log(format!("Download Any está al día (v{current})."));
        return Ok(AppUpdateOutcome::UpToDate);
    }

    on_log(format!(
        "Nueva versión de Download Any disponible: {tag_name} (actual: v{current})."
    ));

    let Some(expected_name) = expected_asset_name() else {
        return Ok(AppUpdateOutcome::ManualDownloadNeeded {
            url: html_url,
            reason: format!(
                "Hay una nueva versión ({tag_name}), pero tu sistema requiere descarga manual."
            ),
        });
    };

    let Some(asset_urls) = resolve_release_download_urls(&release, expected_name)? else {
        return Ok(AppUpdateOutcome::ManualDownloadNeeded {
            url: html_url,
            reason: format!(
                "Hay una nueva versión ({tag_name}), pero todavía no está publicado el binario para este sistema."
            ),
        });
    };

    let current_exe = resolve_restart_exe_path(
        updated_exe_path().as_deref(),
        startup_exe_path(),
        current_exe_canonical().as_deref(),
    )
    .context("No se pudo localizar el ejecutable actual")?;
    let exe_dir = current_exe
        .parent()
        .context("No se pudo determinar la carpeta del ejecutable actual")?;
    let tmp_path = exe_dir.join(".download-any.update.tmp");

    // Verify write access to the executable directory before downloading.
    match OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .open(&tmp_path)
    {
        Ok(_) => {}
        Err(err) => {
            on_log(format!(
                "No se pudo escribir en {}: {err}",
                exe_dir.display()
            ));
            return Ok(AppUpdateOutcome::ManualDownloadNeeded {
                url: html_url,
                reason: format!(
                    "Hay una nueva versión ({tag_name}), pero la carpeta de la app no tiene permisos de escritura."
                ),
            });
        }
    }

    on_log("Descargando SHA256SUMS.txt para verificar integridad...".to_string());
    let sums_text = match fetch_text_with_curl(&asset_urls.sha256sums_url, false) {
        Ok(text) => text,
        Err(err) => {
            let _ = fs::remove_file(&tmp_path);
            return Err(err).context("No se pudo descargar SHA256SUMS.txt");
        }
    };

    if parse_sha256_for_asset(&sums_text, expected_name).is_none() {
        let _ = fs::remove_file(&tmp_path);
        bail!(
            "SHA256SUMS.txt no contiene un hash SHA-256 válido para {expected_name}; actualización abortada por seguridad."
        );
    }

    on_log(format!("Descargando {expected_name}..."));
    if let Err(err) = download_file_with_curl(&asset_urls.binary_url, &tmp_path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }

    on_log("Verificando integridad SHA-256...".to_string());
    if let Err(err) = verify_file_sha256_against_sums(&sums_text, expected_name, &tmp_path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }
    on_log("Integridad SHA-256 verificada.".to_string());

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        if let Err(err) = fs::set_permissions(&tmp_path, fs::Permissions::from_mode(0o755)) {
            let _ = fs::remove_file(&tmp_path);
            return Err(err).context("No se pudieron asignar permisos de ejecución al nuevo binario");
        }
    }

    #[cfg(windows)]
    {
        let old_path = crate::utils::old_path_for(&current_exe);
        let _ = fs::remove_file(&old_path);
        if let Err(err) = fs::rename(&current_exe, &old_path) {
            let _ = fs::remove_file(&tmp_path);
            return Err(err).context("No se pudo preparar el reemplazo del ejecutable actual");
        }
        if let Err(err) = fs::rename(&tmp_path, &current_exe) {
            let _ = fs::rename(&old_path, &current_exe);
            let _ = fs::remove_file(&tmp_path);
            return Err(err).context("No se pudo reemplazar el ejecutable actual");
        }
    }

    #[cfg(not(windows))]
    {
        if let Err(err) = fs::rename(&tmp_path, &current_exe) {
            let _ = fs::remove_file(&tmp_path);
            return Err(err).context("No se pudo reemplazar el ejecutable actual");
        }
    }

    // Record the pre-replacement path so `restart_current_app()` launches the newly
    // installed binary instead of Linux's stale `/proc/self/exe` (`... (deleted)`).
    record_updated_exe_path(current_exe);

    on_log(format!("Download Any actualizado a {tag_name}."));
    Ok(AppUpdateOutcome::Updated {
        version: tag_name.to_string(),
    })
}

/// Spawns a fresh instance of the current executable detached so the caller can exit cleanly.
pub fn restart_current_app() -> Result<()> {
    let exe = resolve_restart_exe_path(
        updated_exe_path().as_deref(),
        startup_exe_path(),
        std::env::current_exe().ok().as_deref(),
    )
    .context("No se pudo localizar el ejecutable actual")?;

    Command::new(&exe)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .with_context(|| {
            format!(
                "No se pudo iniciar la nueva versión de la aplicación ({})",
                exe.display()
            )
        })?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_semver_variants() {
        assert_eq!(parse_semver("0.2"), Some((0, 2, 0)));
        assert_eq!(parse_semver("0.2.0"), Some((0, 2, 0)));
        assert_eq!(parse_semver("v0.2.1"), Some((0, 2, 1)));
        assert_eq!(parse_semver("V1.10.3"), Some((1, 10, 3)));
        assert_eq!(parse_semver("v2.3.4-beta.1"), Some((2, 3, 4)));
        assert_eq!(parse_semver("0.5+build.42"), Some((0, 5, 0)));
        assert_eq!(parse_semver("  v1.2.3  "), Some((1, 2, 3)));
        assert_eq!(parse_semver(""), None);
        assert_eq!(parse_semver("v1"), None);
        assert_eq!(parse_semver("1.2.3.4"), None);
        assert_eq!(parse_semver("vv1.2.3"), None);
        assert_eq!(parse_semver("not-a-version"), None);
    }

    #[test]
    fn compares_versions_correctly() {
        assert!(is_newer_version("0.2.0", "v0.2.1"));
        assert!(is_newer_version("0.2", "v0.3.0"));
        assert!(is_newer_version("0.2.0", "v0.10.0"));
        assert!(is_newer_version("0.9.9", "1.0.0"));

        assert!(!is_newer_version("0.2.0", "v0.2"));
        assert!(!is_newer_version("0.2.0", "0.2.0"));
        assert!(!is_newer_version("0.3.0", "v0.2.9"));
        assert!(!is_newer_version("0.2.0", "invalid"));

        // SemVer 2.0.0 prerelease precedence
        assert!(is_newer_version("0.5.3-beta.1", "0.5.3"));
        assert!(is_newer_version("0.5.3-alpha.1", "0.5.3-beta.1"));
        assert!(is_newer_version("0.5.3-beta.2", "0.5.3-beta.10"));
        assert!(is_newer_version("0.5.3-1", "0.5.3-alpha"));
        assert!(!is_newer_version("0.5.3", "0.5.3-beta.1"));
        assert!(!is_newer_version("0.5.3-beta.1", "0.5.3-beta.1+build.9"));
    }

    #[test]
    fn parses_sha256_for_matching_asset() {
        let sums = "\
# Checksums de release
0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef  download-any-linux-x86_64
ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789 *./download-any-windows-x86_64.exe
short_hash  download-any-broken
";

        assert_eq!(
            parse_sha256_for_asset(sums, "download-any-linux-x86_64"),
            Some("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".to_string())
        );
        assert_eq!(
            parse_sha256_for_asset(sums, "download-any-windows-x86_64.exe"),
            Some("abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789".to_string())
        );
        assert_eq!(parse_sha256_for_asset(sums, "download-any-broken"), None);
        assert_eq!(parse_sha256_for_asset(sums, "missing-asset"), None);
    }

    struct TempFileGuard(std::path::PathBuf);

    impl TempFileGuard {
        fn create(contents: &[u8]) -> Self {
            use std::sync::atomic::{AtomicU64, Ordering};
            static COUNTER: AtomicU64 = AtomicU64::new(0);
            let id = COUNTER.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!(
                "download-any-updater-test-{}-{id}.bin",
                std::process::id()
            ));
            fs::write(&path, contents).expect("failed to write test temp file");
            Self(path)
        }
    }

    impl Drop for TempFileGuard {
        fn drop(&mut self) {
            let _ = fs::remove_file(&self.0);
        }
    }

    #[test]
    fn validate_https_url_rejects_http_and_invalid_schemes() {
        assert!(
            validate_https_url("https://github.com/Leaandroo/download-any/releases/latest").is_ok()
        );
        assert!(
            validate_https_url("https://objects.githubusercontent.com/some/path?token=abc").is_ok()
        );

        assert!(validate_https_url("http://github.com/Leaandroo/download-any").is_err());
        assert!(validate_https_url("file:///etc/passwd").is_err());
        assert!(validate_https_url("ftp://example.com/binary").is_err());
        assert!(validate_https_url("javascript:alert(1)").is_err());
        assert!(validate_https_url("").is_err());
        assert!(validate_https_url("   ").is_err());
        assert!(validate_https_url(" https://github.com/foo").is_err());
        assert!(validate_https_url("https://user:pass@github.com/foo").is_err());
        assert!(validate_https_url("-o /tmp/evil").is_err());

        assert_eq!(
            sanitize_github_release_url(Some(
                "https://github.com/Leaandroo/download-any/releases/tag/v1.0.0"
            )),
            "https://github.com/Leaandroo/download-any/releases/tag/v1.0.0"
        );
        assert_eq!(
            sanitize_github_release_url(Some("http://github.com/Leaandroo/download-any")),
            GITHUB_RELEASES_FALLBACK_URL
        );
        assert_eq!(
            sanitize_github_release_url(Some("https://evil.example/releases")),
            GITHUB_RELEASES_FALLBACK_URL
        );
        assert_eq!(
            sanitize_github_release_url(Some("https://github.com/attacker/repo/releases")),
            GITHUB_RELEASES_FALLBACK_URL
        );
        assert_eq!(
            sanitize_github_release_url(None),
            GITHUB_RELEASES_FALLBACK_URL
        );
    }

    #[test]
    fn validate_github_release_url_accepts_trusted_release_urls() {
        let valid_urls = [
            "https://github.com/Leaandroo/download-any/releases",
            "https://github.com/Leaandroo/download-any/releases/",
            "https://github.com/Leaandroo/download-any/releases/latest",
            "https://github.com/Leaandroo/download-any/releases/tag/v0.6.0",
            "HTTPS://GITHUB.COM/leaandroo/Download-Any/releases/tag/v1.2.3",
            "https://github.com:443/Leaandroo/download-any/releases/latest",
        ];

        for url in valid_urls {
            assert_eq!(
                validate_github_release_url(url),
                Ok(url),
                "expected trusted release URL to pass: {url}"
            );
        }
    }

    #[test]
    fn validate_github_release_url_rejects_untrusted_schemes_hosts_paths_and_injections() {
        let rejected_urls = [
            // Forbidden schemes
            "http://github.com/Leaandroo/download-any/releases/latest",
            "file:///etc/passwd",
            "file://C:/Windows/System32/cmd.exe",
            "javascript:alert(1)",
            "cmd:/c calc",
            "ftp://github.com/Leaandroo/download-any/releases/latest",
            // Deceptive hosts
            "https://github.com.evil.com/Leaandroo/download-any/releases/latest",
            "https://evil-github.com/Leaandroo/download-any/releases/latest",
            "https://sub.github.com/Leaandroo/download-any/releases/latest",
            "https://github.com./Leaandroo/download-any/releases/latest",
            // Embedded userinfo / @
            "https://github.com@evil.com/Leaandroo/download-any/releases/latest",
            "https://user:pass@github.com/Leaandroo/download-any/releases/latest",
            "https://@github.com/Leaandroo/download-any/releases/latest",
            // Non-standard ports
            "https://github.com:8443/Leaandroo/download-any/releases/latest",
            "https://github.com:80/Leaandroo/download-any/releases/latest",
            "https://github.com:/Leaandroo/download-any/releases/latest",
            // Wrong GitHub repository or non-releases path / traversal
            "https://github.com/attacker/repo/releases",
            "https://github.com/attacker/download-any/releases/latest",
            "https://github.com/Leaandroo/other-repo/releases/latest",
            "https://github.com/Leaandroo/download-any",
            "https://github.com/Leaandroo/download-any/issues",
            "https://github.com/Leaandroo/download-any/releases-fake",
            "https://github.com/Leaandroo/download-any/releases/../../attacker/repo/releases",
            "https://github.com/Leaandroo/download-any/releases/%2e%2e/%2e%2e/attacker/repo/releases",
            "https://github.com/Leaandroo/download-any/releases/%2f..%2fattacker",
            // Backslashes, whitespace, and control chars
            r"https://github.com\Leaandroo\download-any\releases",
            r"https://github.com\@evil.com/Leaandroo/download-any/releases",
            "https://github.com/Leaandroo/download-any/releases/latest\n",
            "https://github.com/Leaandroo/download-any/releases/latest\r\n",
            "https://github.com/Leaandroo/download-any/releases/tag/v1\0",
            "https://github.com/Leaandroo/download-any/releases/tag/v1 2",
            " https://github.com/Leaandroo/download-any/releases/latest",
            "",
            "   ",
        ];

        for bad in rejected_urls {
            assert!(
                validate_github_release_url(bad).is_err(),
                "expected untrusted release URL to be rejected: {bad:?}"
            );
            assert_eq!(
                sanitize_github_release_url(Some(bad)),
                GITHUB_RELEASES_FALLBACK_URL,
                "expected sanitize_github_release_url to fall back for: {bad:?}"
            );
        }
    }

    #[test]
    fn resolve_release_assets_fails_closed_when_sha256sums_missing_or_http() {
        let missing_sums = serde_json::json!({
            "tag_name": "v0.6.0",
            "assets": [
                {
                    "name": "download-any-linux-x86_64",
                    "browser_download_url": "https://github.com/Leaandroo/download-any/releases/download/v0.6.0/download-any-linux-x86_64"
                }
            ]
        });
        let err = resolve_release_download_urls(&missing_sums, "download-any-linux-x86_64")
            .expect_err("must fail closed when SHA256SUMS.txt is missing");
        assert!(err.to_string().contains("SHA256SUMS.txt"));

        let http_sums = serde_json::json!({
            "tag_name": "v0.6.0",
            "assets": [
                {
                    "name": "download-any-linux-x86_64",
                    "browser_download_url": "https://github.com/Leaandroo/download-any/releases/download/v0.6.0/download-any-linux-x86_64"
                },
                {
                    "name": "SHA256SUMS.txt",
                    "browser_download_url": "http://github.com/Leaandroo/download-any/releases/download/v0.6.0/SHA256SUMS.txt"
                }
            ]
        });
        assert!(resolve_release_download_urls(&http_sums, "download-any-linux-x86_64").is_err());

        let http_binary = serde_json::json!({
            "tag_name": "v0.6.0",
            "assets": [
                {
                    "name": "download-any-linux-x86_64",
                    "browser_download_url": "http://github.com/Leaandroo/download-any/releases/download/v0.6.0/download-any-linux-x86_64"
                },
                {
                    "name": "SHA256SUMS.txt",
                    "browser_download_url": "https://github.com/Leaandroo/download-any/releases/download/v0.6.0/SHA256SUMS.txt"
                }
            ]
        });
        assert!(resolve_release_download_urls(&http_binary, "download-any-linux-x86_64").is_err());

        let missing_platform_binary = serde_json::json!({
            "tag_name": "v0.6.0",
            "assets": [
                {
                    "name": "SHA256SUMS.txt",
                    "browser_download_url": "https://github.com/Leaandroo/download-any/releases/download/v0.6.0/SHA256SUMS.txt"
                }
            ]
        });
        assert_eq!(
            resolve_release_download_urls(&missing_platform_binary, "download-any-linux-x86_64")
                .expect("absent platform asset should yield Ok(None)"),
            None
        );

        let valid_release = serde_json::json!({
            "tag_name": "v0.6.0",
            "assets": [
                {
                    "name": "download-any-linux-x86_64",
                    "browser_download_url": "https://github.com/Leaandroo/download-any/releases/download/v0.6.0/download-any-linux-x86_64"
                },
                {
                    "name": "SHA256SUMS.txt",
                    "browser_download_url": "https://github.com/Leaandroo/download-any/releases/download/v0.6.0/SHA256SUMS.txt"
                }
            ]
        });
        assert_eq!(
            resolve_release_download_urls(&valid_release, "download-any-linux-x86_64")
                .expect("valid HTTPS binary + SHA256SUMS.txt should succeed"),
            Some(ReleaseAssetUrls {
                binary_url: "https://github.com/Leaandroo/download-any/releases/download/v0.6.0/download-any-linux-x86_64".to_string(),
                sha256sums_url: "https://github.com/Leaandroo/download-any/releases/download/v0.6.0/SHA256SUMS.txt".to_string(),
            })
        );
    }

    #[test]
    fn verify_file_sha256_against_sums_fails_closed_on_missing_entry_or_mismatch() {
        let tmp = TempFileGuard::create(b"download-any-test-payload");
        let missing_entry_sums =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef  other-asset\n";
        let err = verify_file_sha256_against_sums(
            missing_entry_sums,
            "download-any-linux-x86_64",
            &tmp.0,
        )
        .expect_err("must fail closed when asset entry is missing from SHA256SUMS.txt");
        assert!(err.to_string().contains("SHA256SUMS.txt"));

        let wrong_hash_sums =
            "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff  download-any-linux-x86_64\n";
        let err = verify_file_sha256_against_sums(
            wrong_hash_sums,
            "download-any-linux-x86_64",
            &tmp.0,
        )
        .expect_err("must fail when file SHA-256 does not match");
        assert!(err.to_string().contains("SHA-256"));
    }

    #[test]
    fn verify_file_sha256_against_sums_succeeds_on_matching_file() {
        let tmp = TempFileGuard::create(b"hello world");
        // Known SHA-256 of "hello world" (uppercase to test case-insensitive match)
        let expected_upper = "B94D27B9934D3E08A52E52D7DA7DABFAC484EFE37A5380EE9088F7ACE2EFCDE9";
        let sums = format!("{expected_upper}  download-any-windows-x86_64.exe\n");

        let verified = verify_file_sha256_against_sums(
            &sums,
            "download-any-windows-x86_64.exe",
            &tmp.0,
        )
        .expect("matching file should pass SHA-256 verification");
        assert_eq!(verified, expected_upper.to_ascii_lowercase());
    }

    #[test]
    fn updater_curl_args_enforce_https_globoff_max_filesize_and_separator() {
        let url = "https://api.github.com/repos/Leaandroo/download-any/releases/latest";
        let text_args =
            build_fetch_text_curl_args(url, true, "5", "8").expect("valid https url");
        assert!(text_args.contains(&"--globoff".to_string()));
        assert!(text_args.windows(2).any(|w| w == ["--proto", "=https"]));
        assert!(text_args.windows(2).any(|w| w == ["--proto-redir", "=https"]));
        assert!(
            text_args
                .windows(2)
                .any(|w| w == ["--max-filesize", CURL_TEXT_MAX_FILESIZE])
        );
        assert_eq!(text_args.get(text_args.len() - 2).map(String::as_str), Some("--"));
        assert_eq!(text_args.last().map(String::as_str), Some(url));

        let dl_url = "https://github.com/Leaandroo/download-any/releases/download/v0.6.0/download-any-windows-x86_64.exe";
        let dl_args = build_download_file_curl_args(dl_url, Path::new("/tmp/update.tmp"))
            .expect("valid https download url");
        let dl_strings: Vec<String> = dl_args
            .iter()
            .map(|a| a.to_string_lossy().to_string())
            .collect();
        assert!(dl_strings.contains(&"--globoff".to_string()));
        assert!(dl_strings.windows(2).any(|w| w == ["--proto", "=https"]));
        assert!(dl_strings.windows(2).any(|w| w == ["--proto-redir", "=https"]));
        assert!(
            dl_strings
                .windows(2)
                .any(|w| w == ["--max-filesize", CURL_BINARY_MAX_FILESIZE])
        );
        assert_eq!(
            dl_strings.get(dl_strings.len() - 2).map(String::as_str),
            Some("--")
        );
        assert_eq!(dl_strings.last().map(String::as_str), Some(dl_url));

        assert!(build_fetch_text_curl_args("http://example.com/a", false, "5", "8").is_err());
        assert!(
            build_download_file_curl_args("file:///etc/passwd", Path::new("/tmp/x")).is_err()
        );
    }

    struct TempDirGuard(std::path::PathBuf);

    impl TempDirGuard {
        fn create(label: &str) -> Self {
            use std::sync::atomic::{AtomicU64, Ordering};
            static COUNTER: AtomicU64 = AtomicU64::new(0);
            let id = COUNTER.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!(
                "download-any-updater-dir-{label}-{}-{id}",
                std::process::id()
            ));
            fs::create_dir_all(&path).expect("failed to create test temp dir");
            Self(path)
        }
    }

    impl Drop for TempDirGuard {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn resolve_restart_exe_path_prioritizes_pre_replacement_over_deleted_current_exe() {
        let pre_replacement = Path::new("/opt/download-any/download-any");
        let startup = Path::new("/usr/local/bin/download-any");
        let deleted_current = Path::new("/opt/download-any/download-any (deleted)");

        assert_eq!(
            resolve_restart_exe_path(
                Some(pre_replacement),
                Some(startup),
                Some(deleted_current),
            ),
            Some(pre_replacement.to_path_buf())
        );

        // Even when startup_exe is absent, the pre-replacement path wins over `(deleted)`.
        assert_eq!(
            resolve_restart_exe_path(Some(pre_replacement), None, Some(deleted_current)),
            Some(pre_replacement.to_path_buf())
        );
    }

    #[test]
    fn resolve_restart_exe_path_falls_back_to_startup_path_without_updated_path() {
        let startup = Path::new("/opt/download-any/download-any");
        let deleted_current = Path::new("/opt/download-any/download-any (deleted)");

        assert_eq!(
            resolve_restart_exe_path(None, Some(startup), Some(deleted_current)),
            Some(startup.to_path_buf())
        );

        // Empty updated path is ignored in favor of startup path.
        assert_eq!(
            resolve_restart_exe_path(Some(Path::new("")), Some(startup), Some(deleted_current)),
            Some(startup.to_path_buf())
        );

        assert_eq!(resolve_restart_exe_path(None, None, None), None);
    }

    #[test]
    fn strip_linux_deleted_suffix_recovers_replaced_binary_and_preserves_literal_name() {
        let dir = TempDirGuard::create("deleted-suffix");
        let real_bin = dir.0.join("download-any");
        let deleted_reported = dir.0.join("download-any (deleted)");
        fs::write(&real_bin, b"new-binary").expect("failed to create replacement binary");

        // Defense-in-depth: `/.../download-any (deleted)` does not exist, while `/.../download-any`
        // exists -> resolves cleanly to the replacement binary.
        assert_eq!(strip_linux_deleted_suffix(&deleted_reported), real_bin);
        assert_eq!(
            resolve_restart_exe_path(None, None, Some(&deleted_reported)),
            Some(real_bin.clone())
        );

        // If a binary literally named `download-any (deleted)` actually exists on disk, do NOT
        // strip the suffix.
        fs::write(&deleted_reported, b"literal-binary").expect("failed to create literal binary");
        assert_eq!(
            strip_linux_deleted_suffix(&deleted_reported),
            deleted_reported
        );
        assert_eq!(
            resolve_restart_exe_path(None, None, Some(&deleted_reported)),
            Some(deleted_reported)
        );

        // If neither the `(deleted)` path nor the stripped path exists as a file, do not
        // fabricate a stripped path.
        let missing_deleted = dir.0.join("nonexistent (deleted)");
        assert_eq!(strip_linux_deleted_suffix(&missing_deleted), missing_deleted);

        // If the stripped path is a directory rather than a file, do not resolve to the directory.
        let subdir = dir.0.join("folder-name");
        fs::create_dir(&subdir).expect("failed to create subdir");
        let subdir_deleted = dir.0.join("folder-name (deleted)");
        assert_eq!(strip_linux_deleted_suffix(&subdir_deleted), subdir_deleted);
    }

    #[test]
    fn resolve_restart_exe_path_preserves_spaces_and_unicode_paths() {
        let dir = TempDirGuard::create("unicode-spaces");
        let nested = dir.0.join("Mi Carpeta (deleted)").join("Descargas 日本語 🚀");
        fs::create_dir_all(&nested).expect("failed to create unicode nested dir");

        let unicode_bin = nested.join("Download Any versión 2");
        fs::write(&unicode_bin, b"unicode-binary").expect("failed to write unicode binary");

        // Valid path with spaces, Unicode, and `(deleted)` in a parent directory is preserved.
        assert_eq!(
            resolve_restart_exe_path(Some(&unicode_bin), None, None),
            Some(unicode_bin.clone())
        );
        assert_eq!(
            resolve_restart_exe_path(None, None, Some(&unicode_bin)),
            Some(unicode_bin.clone())
        );

        // Defense-in-depth also handles Linux `(deleted)` appended to a spaced/Unicode filename.
        let unicode_deleted = nested.join("Download Any versión 2 (deleted)");
        assert_eq!(
            resolve_restart_exe_path(None, None, Some(&unicode_deleted)),
            Some(unicode_bin)
        );
    }

    #[test]
    fn resolve_curl_program_avoids_cwd_planting_on_windows() {
        let program = resolve_curl_program();
        #[cfg(windows)]
        {
            let lower = program.to_string_lossy().to_ascii_lowercase();
            assert!(
                program.is_absolute() && lower.ends_with(r"\system32\curl.exe"),
                "expected System32\\curl.exe on Windows, got: {}",
                program.display()
            );
        }
        #[cfg(not(windows))]
        {
            assert_eq!(program, PathBuf::from("curl"));
        }
    }
}
