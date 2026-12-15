use anyhow::{Context, Result, bail};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::ffi::OsString;
use std::fs::{self, File, OpenOptions};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};

const GITHUB_LATEST_RELEASE_API: &str =
    "https://api.github.com/repos/Leaandroo/download-any/releases/latest";
const GITHUB_RELEASES_FALLBACK_URL: &str =
    "https://github.com/Leaandroo/download-any/releases/latest";

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AppUpdateOutcome {
    UpToDate {
        current: String,
    },
    Updated {
        version: String,
    },
    ManualDownloadNeeded {
        version: String,
        url: String,
        reason: String,
    },
}

#[cfg(windows)]
fn curl_command() -> Command {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let mut cmd = Command::new("curl");
    cmd.creation_flags(CREATE_NO_WINDOW);
    cmd.stdin(Stdio::null());
    cmd
}

#[cfg(not(windows))]
fn curl_command() -> Command {
    let mut cmd = Command::new("curl");
    cmd.stdin(Stdio::null());
    cmd
}

fn old_exe_path(exe: &Path) -> PathBuf {
    let mut raw: OsString = exe.as_os_str().to_os_string();
    raw.push(".old");
    PathBuf::from(raw)
}

/// Removes a stale `<current_exe>.old` left behind after a Windows self-replacement.
pub fn cleanup_stale_old_exe() {
    if let Ok(exe) = std::env::current_exe() {
        let _ = fs::remove_file(old_exe_path(&exe));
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
    url: &str,
    accept_github_json: bool,
    connect_timeout_secs: &str,
    max_time_secs: &str,
) -> Result<String> {
    let mut cmd = curl_command();
    cmd.args([
        "-fsSL",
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
    cmd.arg(url);

    let output = cmd
        .output()
        .context("No se pudo ejecutar curl para consultar actualizaciones")?;

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        if stderr.is_empty() {
            bail!("curl devolvió un error ({}) al consultar {url}", output.status);
        } else {
            bail!("Error al consultar {url}: {stderr}");
        }
    }

    String::from_utf8(output.stdout).context("La respuesta recibida no es UTF-8 válido")
}

fn fetch_text_with_curl(url: &str, accept_github_json: bool) -> Result<String> {
    fetch_text_with_curl_timeout(url, accept_github_json, "15", "180")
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

fn download_file_with_curl(url: &str, dest: &Path) -> Result<()> {
    let output = curl_command()
        .args([
            "-fsSL",
            "--connect-timeout",
            "15",
            "--max-time",
            "180",
            "-H",
            "User-Agent: download-any",
            "-o",
        ])
        .arg(dest)
        .arg(url)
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

/// Checks GitHub Releases for a newer version of Download Any, verifies its SHA-256 if
/// `SHA256SUMS.txt` is published, and atomically replaces the running executable.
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

    let html_url = release
        .get("html_url")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(GITHUB_RELEASES_FALLBACK_URL);

    let current = env!("CARGO_PKG_VERSION");
    if !is_newer_version(current, tag_name) {
        on_log(format!("Download Any está al día (v{current})."));
        return Ok(AppUpdateOutcome::UpToDate {
            current: current.to_string(),
        });
    }

    on_log(format!(
        "Nueva versión de Download Any disponible: {tag_name} (actual: v{current})."
    ));

    let Some(expected_name) = expected_asset_name() else {
        return Ok(AppUpdateOutcome::ManualDownloadNeeded {
            version: tag_name.to_string(),
            url: html_url.to_string(),
            reason: format!(
                "Hay una nueva versión ({tag_name}), pero tu sistema requiere descarga manual."
            ),
        });
    };

    let assets = release
        .get("assets")
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[]);

    let binary_url = assets.iter().find_map(|asset| {
        let name = asset.get("name").and_then(Value::as_str)?;
        if name == expected_name {
            asset.get("browser_download_url").and_then(Value::as_str)
        } else {
            None
        }
    });

    let Some(download_url) = binary_url else {
        return Ok(AppUpdateOutcome::ManualDownloadNeeded {
            version: tag_name.to_string(),
            url: html_url.to_string(),
            reason: format!(
                "Hay una nueva versión ({tag_name}), pero todavía no está publicado el binario para este sistema."
            ),
        });
    };

    let sums_url = assets.iter().find_map(|asset| {
        let name = asset.get("name").and_then(Value::as_str)?;
        if name == "SHA256SUMS.txt" {
            asset.get("browser_download_url").and_then(Value::as_str)
        } else {
            None
        }
    });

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
                version: tag_name.to_string(),
                url: html_url.to_string(),
                reason: format!(
                    "Hay una nueva versión ({tag_name}), pero la carpeta de la app no tiene permisos de escritura."
                ),
            });
        }
    }

    on_log(format!("Descargando {expected_name}..."));
    if let Err(err) = download_file_with_curl(download_url, &tmp_path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }

    if let Some(sums_download_url) = sums_url {
        on_log("Verificando integridad SHA-256...".to_string());
        let sums_text = match fetch_text_with_curl(sums_download_url, false) {
            Ok(text) => text,
            Err(err) => {
                let _ = fs::remove_file(&tmp_path);
                return Err(err).context("No se pudo descargar SHA256SUMS.txt");
            }
        };

        if let Some(expected_hash) = parse_sha256_for_asset(&sums_text, expected_name) {
            let actual_hash = match compute_file_sha256(&tmp_path) {
                Ok(h) => h,
                Err(err) => {
                    let _ = fs::remove_file(&tmp_path);
                    return Err(err);
                }
            };

            if actual_hash != expected_hash {
                let _ = fs::remove_file(&tmp_path);
                bail!(
                    "La verificación SHA-256 falló para {expected_name} (esperado {expected_hash}, obtenido {actual_hash})."
                );
            }
            on_log("Integridad SHA-256 verificada.".to_string());
        }
    }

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
        let old_path = old_exe_path(&current_exe);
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
}
