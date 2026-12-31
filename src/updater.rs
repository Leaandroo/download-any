use crate::utils::{hidden_command, remove_stale_old_for};
use anyhow::{Context, Result, bail};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::fs::{self, File, OpenOptions};
use std::io::Read;
use std::path::Path;
use std::process::{Command, Stdio};
use url::Url;

const GITHUB_LATEST_RELEASE_API: &str =
    "https://api.github.com/repos/Leaandroo/download-any/releases/latest";
const GITHUB_RELEASES_FALLBACK_URL: &str =
    "https://github.com/Leaandroo/download-any/releases/latest";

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

fn curl_command() -> Command {
    let mut cmd = hidden_command("curl");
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

fn sanitize_github_release_url(raw: Option<&str>) -> String {
    let Some(candidate) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
        return GITHUB_RELEASES_FALLBACK_URL.to_string();
    };
    if validate_https_url(candidate).is_err() {
        return GITHUB_RELEASES_FALLBACK_URL.to_string();
    }
    match Url::parse(candidate) {
        Ok(parsed)
            if parsed.port().is_none()
                && parsed
                    .host_str()
                    .is_some_and(|host| host.eq_ignore_ascii_case("github.com")) =>
        {
            candidate.to_string()
        }
        _ => GITHUB_RELEASES_FALLBACK_URL.to_string(),
    }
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

/// Removes a stale `<current_exe>.old` left behind after a Windows self-replacement.
pub fn cleanup_stale_old_exe() {
    if let Ok(exe) = std::env::current_exe() {
        remove_stale_old_for(&exe);
    }
}

/// Parses a version string like `v0.2.0`, `0.2`, or `V1.4.2-beta.1+build` into `(major, minor, patch)`.
pub fn parse_semver(raw: &str) -> Option<(u64, u64, u64)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }

    let without_v = trimmed
        .strip_prefix('v')
        .or_else(|| trimmed.strip_prefix('V'))
        .unwrap_or(trimmed);

    let core = without_v.split(['-', '+']).next()?;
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

    Some((major, minor, patch))
}

/// Returns true when `remote` is strictly newer than `current`.
pub fn is_newer_version(current: &str, remote: &str) -> bool {
    match (parse_semver(current), parse_semver(remote)) {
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

fn fetch_text_with_curl_timeout(
    url_str: &str,
    accept_github_json: bool,
    connect_timeout_secs: &str,
    max_time_secs: &str,
) -> Result<String> {
    validate_https_url(url_str)?;

    let mut cmd = curl_command();
    cmd.args([
        "-fsSL",
        "--proto",
        "=https",
        "--proto-redir",
        "=https",
        "--globoff",
        "--connect-timeout",
        connect_timeout_secs,
        "--max-time",
        max_time_secs,
        "-H",
        "User-Agent: download-any",
    ]);
    if accept_github_json {
        cmd.args(["-H", "Accept: application/vnd.github+json"]);
    }
    cmd.arg("--").arg(url_str);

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

fn download_file_with_curl(url_str: &str, dest: &Path) -> Result<()> {
    validate_https_url(url_str)?;

    let output = curl_command()
        .args([
            "-fsSL",
            "--proto",
            "=https",
            "--proto-redir",
            "=https",
            "--globoff",
            "--connect-timeout",
            "15",
            "--max-time",
            "180",
            "-H",
            "User-Agent: download-any",
            "-o",
        ])
        .arg(dest)
        .arg("--")
        .arg(url_str)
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

    let current_exe =
        std::env::current_exe().context("No se pudo localizar el ejecutable actual")?;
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

    on_log(format!("Download Any actualizado a {tag_name}."));
    Ok(AppUpdateOutcome::Updated {
        version: tag_name.to_string(),
    })
}

/// Spawns a fresh instance of the current executable detached so the caller can exit cleanly.
pub fn restart_current_app() -> Result<()> {
    let exe = std::env::current_exe().context("No se pudo localizar el ejecutable actual")?;
    Command::new(&exe)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .context("No se pudo iniciar la nueva versión de la aplicación")?;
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
            sanitize_github_release_url(None),
            GITHUB_RELEASES_FALLBACK_URL
        );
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
}
