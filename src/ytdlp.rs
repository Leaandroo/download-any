use crate::bundled::BundledRuntime;
use crate::config::{AudioFormat, DownloadConfig, DownloadMode, VideoContainer};
use crate::utils::{
    configure_process_group, hidden_command, is_gif_path, kill_process_tree,
    terminate_process_tree, unique_numbered_path,
};
use anyhow::{Context, Result, bail};
use std::collections::VecDeque;
use std::ffi::{OsStr, OsString};
use std::io::{BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::Sender;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use url::Url;

/// yt-dlp is a Python program: when its stdout is a pipe on Windows it writes in the
/// ANSI code page (cp1252), not UTF-8. Force UTF-8 so titles with accents/emoji survive.
fn ytdlp_command(program: &Path) -> Command {
    let mut cmd = hidden_command(program);
    cmd.env("PYTHONIOENCODING", "utf-8:replace")
        .env("PYTHONUTF8", "1");
    cmd
}

fn has_explicit_scheme(raw: &str) -> Option<&str> {
    let scheme_end = raw.find("://")?;
    let scheme = &raw[..scheme_end];
    let mut chars = scheme.chars();
    let first = chars.next()?;
    if !first.is_ascii_alphabetic() {
        return None;
    }
    if chars.all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.')) {
        Some(scheme)
    } else {
        None
    }
}

fn parse_url_with_default_scheme(raw_url: &str) -> Option<Url> {
    if raw_url.bytes().any(|b| b.is_ascii_control()) {
        return None;
    }
    let trimmed = raw_url.trim();
    if trimmed.is_empty() || trimmed.starts_with('-') {
        return None;
    }
    let normalized = if let Some(scheme) = has_explicit_scheme(trimmed) {
        if !scheme.eq_ignore_ascii_case("http") && !scheme.eq_ignore_ascii_case("https") {
            return None;
        }
        trimmed.to_string()
    } else {
        format!("https://{trimmed}")
    };
    let parsed = Url::parse(&normalized).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return None;
    }
    match parsed.host()? {
        url::Host::Domain(domain) => {
            if domain.is_empty()
                || domain.starts_with('.')
                || domain.ends_with('.')
                || !domain.contains('.')
            {
                return None;
            }
        }
        url::Host::Ipv4(_) | url::Host::Ipv6(_) => {}
    }
    Some(parsed)
}

fn is_twitter_host(host_lower: &str) -> bool {
    host_lower == "x.com"
        || host_lower.ends_with(".x.com")
        || host_lower == "twitter.com"
        || host_lower.ends_with(".twitter.com")
        || host_lower == "fxtwitter.com"
        || host_lower == "vxtwitter.com"
        || host_lower == "twimg.com"
        || host_lower.ends_with(".twimg.com")
}

const REDACTED: &str = "[REDACTED]";

const SENSITIVE_LONG_FLAGS: &[&str] = &[
    "--proxy",
    "--password",
    "--twofactor",
    "--video-password",
    "--ap-password",
    "--ap-username",
    "--cookies",
    "--cookies-from-browser",
    "--add-header",
    "--add-headers",
    "--username",
    "--netrc-location",
];

const SENSITIVE_SHORT_FLAGS: &[&str] = &["-p", "-2", "-u"];

const SENSITIVE_QUERY_KEYS: &[&str] = &[
    "token",
    "sig",
    "signature",
    "auth",
    "key",
    "apikey",
    "api_key",
    "access_token",
    "refresh_token",
    "id_token",
    "session",
    "cookie",
    "passwd",
    "password",
    "secret",
];

const SENSITIVE_HTTP_HEADERS: &[&str] = &[
    "authorization:",
    "proxy-authorization:",
    "cookie:",
    "set-cookie:",
];

fn is_sensitive_long_flag(flag: &str) -> bool {
    let lower = flag.to_ascii_lowercase();
    SENSITIVE_LONG_FLAGS.contains(&lower.as_str())
}

fn is_sensitive_query_key(key: &str) -> bool {
    SENSITIVE_QUERY_KEYS
        .iter()
        .any(|k| key.eq_ignore_ascii_case(k))
}

fn redact_query_pairs(query: &str) -> String {
    query
        .split('&')
        .map(|pair| {
            if let Some((key, _val)) = pair.split_once('=')
                && is_sensitive_query_key(key)
            {
                format!("{key}={REDACTED}")
            } else {
                pair.to_string()
            }
        })
        .collect::<Vec<_>>()
        .join("&")
}

fn redact_url_str(raw_url: &str) -> String {
    let Some(scheme_end) = raw_url.find("://") else {
        return raw_url.to_string();
    };
    let prefix = &raw_url[..scheme_end + 3];
    let rest = &raw_url[scheme_end + 3..];
    let auth_end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let authority = &rest[..auth_end];
    let tail = &rest[auth_end..];

    let redacted_authority = if let Some(at_pos) = authority.rfind('@') {
        format!("***{}", &authority[at_pos..])
    } else {
        authority.to_string()
    };

    let (before_frag, frag_opt) = match tail.split_once('#') {
        Some((before, frag)) => (before, Some(frag)),
        None => (tail, None),
    };
    let (path, query_opt) = match before_frag.split_once('?') {
        Some((p, q)) => (p, Some(q)),
        None => (before_frag, None),
    };

    let mut out = String::with_capacity(raw_url.len() + 16);
    out.push_str(prefix);
    out.push_str(&redacted_authority);
    out.push_str(path);
    if let Some(q) = query_opt {
        out.push('?');
        out.push_str(&redact_query_pairs(q));
    }
    if let Some(frag) = frag_opt {
        out.push('#');
        if frag.contains('=') {
            out.push_str(&redact_query_pairs(frag));
        } else {
            out.push_str(frag);
        }
    }
    out
}

fn redact_urls_in_text(input: &str) -> String {
    if !input.contains("://") {
        return input.to_string();
    }
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut cursor = 0usize;

    while let Some(rel) = input[cursor..].find("://") {
        let sep = cursor + rel;
        let mut scheme_start = sep;
        while scheme_start > cursor {
            let b = bytes[scheme_start - 1];
            if b.is_ascii_alphanumeric() || matches!(b, b'+' | b'-' | b'.') {
                scheme_start -= 1;
            } else {
                break;
            }
        }
        let valid_scheme = scheme_start < sep
            && bytes[scheme_start].is_ascii_alphabetic()
            && (scheme_start == cursor
                || !(bytes[scheme_start - 1].is_ascii_alphanumeric()
                    || bytes[scheme_start - 1] == b'_'));

        if !valid_scheme {
            out.push_str(&input[cursor..sep + 3]);
            cursor = sep + 3;
            continue;
        }

        let mut url_end = sep + 3;
        let mut bracket_depth = 0usize;
        for (off, ch) in input[sep + 3..].char_indices() {
            if ch == '[' {
                bracket_depth += 1;
            } else if ch == ']' {
                if bracket_depth == 0 {
                    break;
                }
                bracket_depth -= 1;
            } else if ch.is_whitespace() || matches!(ch, '"' | '\'' | '<' | '>' | '`' | ')') {
                break;
            }
            url_end = sep + 3 + off + ch.len_utf8();
        }

        out.push_str(&input[cursor..scheme_start]);
        out.push_str(&redact_url_str(&input[scheme_start..url_end]));
        cursor = url_end;
    }

    out.push_str(&input[cursor..]);
    out
}

fn skip_cli_value_token(s: &str) -> usize {
    let mut chars = s.char_indices();
    let Some((_, first)) = chars.next() else {
        return 0;
    };
    if first == '"' || first == '\'' {
        let quote = first;
        let mut escaped = false;
        for (idx, ch) in chars {
            if escaped {
                escaped = false;
                continue;
            }
            if ch == '\\' && quote == '"' {
                escaped = true;
                continue;
            }
            if ch == quote {
                return idx + ch.len_utf8();
            }
        }
        return s.len();
    }
    for (idx, ch) in s.char_indices() {
        if ch.is_whitespace() {
            return idx;
        }
    }
    s.len()
}

fn redact_inline_flags_and_headers_line(line: &str) -> String {
    let bytes = line.as_bytes();
    let mut out = String::with_capacity(line.len());
    let mut i = 0usize;

    while i < line.len() {
        let at_boundary = i == 0
            || bytes[i - 1].is_ascii_whitespace()
            || matches!(bytes[i - 1], b'"' | b'\'');

        if at_boundary && line[i..].starts_with("--") {
            let mut flag_end = i + 2;
            while flag_end < line.len()
                && (bytes[flag_end].is_ascii_alphanumeric() || bytes[flag_end] == b'-')
            {
                flag_end += 1;
            }
            let flag = &line[i..flag_end];
            if is_sensitive_long_flag(flag) {
                if flag_end < line.len() && bytes[flag_end] == b'=' {
                    let val_len = skip_cli_value_token(&line[flag_end + 1..]);
                    out.push_str(flag);
                    out.push('=');
                    out.push_str(REDACTED);
                    i = flag_end + 1 + val_len;
                    continue;
                }
                if flag_end < line.len() && bytes[flag_end].is_ascii_whitespace() {
                    let mut ws_end = flag_end;
                    while ws_end < line.len() && bytes[ws_end].is_ascii_whitespace() {
                        ws_end += 1;
                    }
                    out.push_str(flag);
                    out.push_str(&line[flag_end..ws_end]);
                    if ws_end < line.len() {
                        let val_len = skip_cli_value_token(&line[ws_end..]);
                        out.push_str(REDACTED);
                        i = ws_end + val_len;
                    } else {
                        i = ws_end;
                    }
                    continue;
                }
            }
        }

        if at_boundary {
            let rest = &line[i..];
            if let Some(header) = SENSITIVE_HTTP_HEADERS.iter().find(|h| {
                rest.len() >= h.len()
                    && rest.as_bytes()[..h.len()].eq_ignore_ascii_case(h.as_bytes())
            }) {
                let closing_quote = if i > 0 && matches!(bytes[i - 1], b'"' | b'\'') {
                    Some(bytes[i - 1] as char)
                } else {
                    None
                };
                out.push_str(&rest[..header.len()]);
                out.push(' ');
                out.push_str(REDACTED);
                if let Some(q) = closing_quote
                    && let Some(rel_end) = rest[header.len()..].find(q)
                {
                    i += header.len() + rel_end;
                    continue;
                }
                break;
            }
        }

        let ch = line[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }

    out
}

/// Redacts sensitive URL credentials/query tokens, sensitive long CLI flags, and sensitive
/// HTTP header values (`Authorization`, `Cookie`, etc.) from arbitrary log/error text.
pub(crate) fn redact_sensitive_text(input: &str) -> String {
    let urls_redacted = redact_urls_in_text(input);
    if !urls_redacted.contains('\n') {
        return redact_inline_flags_and_headers_line(&urls_redacted);
    }
    urls_redacted
        .split('\n')
        .map(redact_inline_flags_and_headers_line)
        .collect::<Vec<_>>()
        .join("\n")
}

/// Redacts sensitive CLI argument values (credentials, cookies, proxies, custom headers)
/// and URL secrets from a structured argument list before displaying or writing logs.
pub(crate) fn redact_command_args<S: AsRef<str>>(args: &[S]) -> Vec<String> {
    let mut out = Vec::with_capacity(args.len());
    let mut redact_next = false;

    for raw in args {
        let arg = raw.as_ref();
        if redact_next {
            out.push(REDACTED.to_string());
            redact_next = false;
            continue;
        }

        if arg.starts_with("--") {
            if let Some((flag, _val)) = arg.split_once('=')
                && is_sensitive_long_flag(flag)
            {
                out.push(format!("{flag}={REDACTED}"));
                continue;
            }
            if is_sensitive_long_flag(arg) {
                out.push(arg.to_string());
                redact_next = true;
                continue;
            }
        } else if SENSITIVE_SHORT_FLAGS.contains(&arg) {
            out.push(arg.to_string());
            redact_next = true;
            continue;
        } else if let Some(prefix) = SENSITIVE_SHORT_FLAGS
            .iter()
            .copied()
            .find(|p| arg.starts_with(p) && arg.len() > p.len())
        {
            let rest = &arg[prefix.len()..];
            if rest.starts_with('=') {
                out.push(format!("{prefix}={REDACTED}"));
            } else {
                out.push(format!("{prefix}{REDACTED}"));
            }
            continue;
        }

        out.push(redact_sensitive_text(arg));
    }

    out
}

fn format_redacted_command<S: AsRef<str>>(program: &str, args: &[S]) -> String {
    format!("{program} {}", redact_command_args(args).join(" "))
}

fn format_redacted_command_os(program: &str, args: &[OsString]) -> String {
    let lossy: Vec<String> = args
        .iter()
        .map(|a| a.to_string_lossy().into_owned())
        .collect();
    format_redacted_command(program, &lossy)
}

const MAX_COLLECTED_LOGS: usize = 2000;
const MAX_PIPE_LINE_BYTES: usize = 64 * 1024;

fn push_bounded_log(logs: &mut VecDeque<String>, line: String) {
    if logs.len() >= MAX_COLLECTED_LOGS {
        logs.pop_front();
    }
    logs.push_back(line);
}

fn write_error_log(target_dir: &Path, url: &str, command_preview: &str, logs: &[String]) {
    let safe_url = redact_sensitive_text(url);
    let safe_preview = redact_sensitive_text(command_preview);
    let safe_logs: Vec<String> = logs.iter().map(|l| redact_sensitive_text(l)).collect();
    let log_body = format!(
        "Download Any - Registro de error\nURL: {safe_url}\nComando: $ {safe_preview}\n----------------------------------------\n{}\n",
        safe_logs.join("\n")
    );
    let _ = std::fs::write(target_dir.join("error-log.txt"), log_body);
}

const PIPE_READ_BUFFER_BYTES: usize = 32 * 1024;

/// Reads a child pipe line by line until EOF, never stopping on invalid UTF-8 and capping
/// per-line memory usage so an unbounded single line cannot exhaust RAM.
/// Stopping early would close the pipe and make yt-dlp fail with
/// `[Errno 22] Invalid argument` (Windows) / broken pipe on its next write.
fn for_each_line_lossy<R: std::io::Read>(source: R, mut f: impl FnMut(&str)) {
    let mut reader = BufReader::with_capacity(PIPE_READ_BUFFER_BYTES, source);
    let mut buf = Vec::new();
    let mut overflow = false;
    loop {
        let chunk = match reader.fill_buf() {
            Ok(&[]) => {
                if !buf.is_empty() || overflow {
                    while matches!(buf.last(), Some(b'\n' | b'\r')) {
                        buf.pop();
                    }
                    let decoded = String::from_utf8_lossy(&buf);
                    f(&decoded);
                    buf.clear();
                }
                break;
            }
            Ok(data) => data,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        };

        let mut consumed = 0usize;
        while consumed < chunk.len() {
            if let Some(rel_nl) = chunk[consumed..].iter().position(|&b| b == b'\n') {
                let slice = &chunk[consumed..consumed + rel_nl];
                if !overflow {
                    let remaining = MAX_PIPE_LINE_BYTES.saturating_sub(buf.len());
                    if slice.len() <= remaining {
                        buf.extend_from_slice(slice);
                    } else {
                        buf.extend_from_slice(&slice[..remaining]);
                    }
                }
                while matches!(buf.last(), Some(b'\r')) {
                    buf.pop();
                }
                let decoded = String::from_utf8_lossy(&buf);
                f(&decoded);
                buf.clear();
                overflow = false;
                consumed += rel_nl + 1;
            } else {
                let slice = &chunk[consumed..];
                if !overflow {
                    let remaining = MAX_PIPE_LINE_BYTES.saturating_sub(buf.len());
                    if slice.len() <= remaining {
                        buf.extend_from_slice(slice);
                    } else {
                        buf.extend_from_slice(&slice[..remaining]);
                        overflow = true;
                    }
                }
                consumed = chunk.len();
            }
        }
        reader.consume(consumed);
    }
}

/// Passive platform badge inferred purely from the URL host.
/// The user is NEVER asked to select a site — yt-dlp resolves the URL directly.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DetectedPlatform {
    YouTube,
    Twitter,
    Instagram,
    Other,
    Invalid,
}

impl DetectedPlatform {
    pub fn detect(raw_url: &str) -> Self {
        let Some(parsed) = parse_url_with_default_scheme(raw_url) else {
            return Self::Invalid;
        };

        let Some(host) = parsed.host_str() else {
            return Self::Invalid;
        };
        let host = host.to_ascii_lowercase();

        if host == "youtu.be"
            || host == "youtube.com"
            || host.ends_with(".youtube.com")
            || host == "youtube-nocookie.com"
            || host.ends_with(".youtube-nocookie.com")
        {
            Self::YouTube
        } else if is_twitter_host(&host) {
            Self::Twitter
        } else if host == "instagram.com"
            || host.ends_with(".instagram.com")
            || host == "instagr.am"
        {
            Self::Instagram
        } else if host.contains('.') {
            Self::Other
        } else {
            Self::Invalid
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Self::YouTube => "YouTube",
            Self::Twitter => "Twitter",
            Self::Instagram => "Instagram",
            Self::Other => "Enlace válido",
            Self::Invalid => "Enlace inválido",
        }
    }
}

/// Normalizes user-pasted URLs without asking for platform selection.
pub fn normalize_url(raw_url: &str) -> Result<String> {
    let trimmed = raw_url.trim();
    if trimmed.is_empty() {
        bail!("Pegá un enlace de YouTube, Twitter o Instagram para descargar.");
    }

    let mut parsed = parse_url_with_default_scheme(trimmed)
        .with_context(|| format!("La URL no es válida: {trimmed}"))?;

    // Normalize common Twitter embed proxies and trailing `/video/1` (which Twitter's
    // "Copy GIF address" appends, causing yt-dlp to fail with `Media #1 is not a video` on GIFs).
    if let Some(host) = parsed.host_str() {
        let lower = host.to_ascii_lowercase();
        if lower == "fxtwitter.com" || lower == "vxtwitter.com" {
            let _ = parsed.set_host(Some("x.com"));
        }
        if is_twitter_host(&lower) {
            let path = parsed.path().trim_end_matches('/').to_string();
            if let Some(stripped) = path
                .strip_suffix("/video/1")
                .or_else(|| path.strip_suffix("/photo/1"))
                && stripped.contains("/status/")
            {
                parsed.set_path(stripped);
            }
        }
    }

    Ok(parsed.to_string())
}

/// Returns true if yt-dlp can embed a cover thumbnail into the selected output format.
pub fn supports_thumbnail_embedding(config: &DownloadConfig) -> bool {
    match config.mode {
        DownloadMode::AudioOnly => config.audio_format != AudioFormat::Wav,
        DownloadMode::VideoAndAudio | DownloadMode::VideoOnly => {
            !matches!(
                config.video_container,
                VideoContainer::Webm | VideoContainer::Gif
            )
        }
    }
}

/// Preferred yt-dlp format sort order for video downloads:
/// preserve yt-dlp's video-first and original-language audio priority (`hasvid,ie_pref,lang`)
/// so YouTube auto-dubbed tracks never win over the original audio just for being smaller,
/// then keep the requested resolution/framerate, prioritize AV1 (`av01`), and fall back to
/// other codecs preferring the smallest file size / lowest bitrate.
const VIDEO_CODEC_SORT_ORDER: &str = "hasvid,ie_pref,lang,res,fps,vcodec:av01,+size,+br";
const HLS_FALLBACK_SORT_ORDER: &str = "hasvid,ie_pref,lang,proto:m3u8,res,fps";

const BLOCKED_EXTRA_LONG_FLAGS: &[(&str, &str)] = &[
    ("--exec", "--exe"),
    ("--exec-before-download", "--exec-b"),
    ("--config-locations", "--conf"),
    ("--config-location", "--conf"),
    ("--batch-file", "--ba"),
    ("--ffmpeg-location", "--ff"),
    ("--js-runtimes", "--js"),
    ("--paths", "--pat"),
    ("--output", "--out"),
    ("--cookies", "--cook"),
    ("--cookies-from-browser", "--cookies-f"),
    ("--load-info-json", "--load-i"),
    ("--write-info-json", "--write-i"),
    ("--print-to-file", "--print-t"),
    ("--alias", "--ali"),
    ("--plugin-dirs", "--plu"),
    ("--use-postprocessor", "--use-p"),
];

const BLOCKED_EXTRA_SHORT_FLAGS: &[char] = &['a', 'P', 'o'];

/// Short options in yt-dlp that consume the remainder of the token as their argument value.
const VALUE_TAKING_SHORT_FLAGS: &[char] = &['f', 'S', 'r', 'R', 'N', 'I', 'u', 'p', '2', 't'];

fn has_unparenthesized_colon(s: &str) -> bool {
    let bytes = s.as_bytes();
    let mut depth = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'%' && bytes.get(i + 1) == Some(&b'(') {
            depth += 1;
            i += 2;
            continue;
        }
        match bytes[i] {
            b'(' if depth > 0 => depth += 1,
            b')' if depth > 0 => depth -= 1,
            b':' if depth == 0 => return true,
            _ => {}
        }
        i += 1;
    }
    false
}

/// Validates a user-configured yt-dlp output filename template.
pub fn validate_output_template(raw: &str) -> Result<Option<&str>> {
    if raw.chars().any(char::is_control) {
        bail!("La plantilla de nombre de archivo contiene caracteres de control no permitidos.");
    }
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    if trimmed == "." || trimmed == ".." || trimmed.starts_with('-') {
        bail!("La plantilla de nombre de archivo no puede empezar con '-' ni ser una ruta especial.");
    }
    if trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains("..") {
        bail!("La plantilla de nombre de archivo no puede incluir subcarpetas ni '..'.");
    }
    if Path::new(trimmed).is_absolute()
        || (trimmed.len() >= 2
            && trimmed.as_bytes()[0].is_ascii_alphabetic()
            && trimmed.as_bytes()[1] == b':')
    {
        bail!("La plantilla de nombre de archivo no puede ser una ruta absoluta.");
    }
    if has_unparenthesized_colon(trimmed) {
        bail!("La plantilla de nombre de archivo no puede incluir ':' fuera de campos %(...)s.");
    }
    Ok(Some(trimmed))
}

fn validate_output_dir(dir: &Path) -> Result<OsString> {
    let os = dir.as_os_str();
    if os.is_empty() {
        bail!("La carpeta de destino contiene caracteres no permitidos.");
    }
    let rendered = os.to_string_lossy();
    if rendered.trim().is_empty() || rendered.chars().any(char::is_control) {
        bail!("La carpeta de destino contiene caracteres no permitidos.");
    }
    Ok(os.to_os_string())
}

fn prefix_os_str(prefix: &str, value: &OsStr) -> OsString {
    let mut out = OsString::with_capacity(prefix.len() + value.len());
    out.push(prefix);
    out.push(value);
    out
}

/// Validates a yt-dlp `--limit-rate` value (e.g. `50K`, `4.2M`, `500`).
pub fn validate_rate_limit(raw: &str) -> Result<Option<&str>> {
    if raw.chars().any(char::is_control) {
        bail!("El límite de velocidad no tiene un formato válido (ej.: 500K o 4.2M).");
    }
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    if trimmed.starts_with('-') || trimmed.chars().any(char::is_whitespace) {
        bail!("El límite de velocidad no tiene un formato válido (ej.: 500K o 4.2M).");
    }
    let bytes = trimmed.as_bytes();
    let mut i = 0;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    if i == 0 {
        bail!("El límite de velocidad no tiene un formato válido (ej.: 500K o 4.2M).");
    }
    if i < bytes.len() && bytes[i] == b'.' {
        i += 1;
        let frac_start = i;
        while i < bytes.len() && bytes[i].is_ascii_digit() {
            i += 1;
        }
        if i == frac_start {
            bail!("El límite de velocidad no tiene un formato válido (ej.: 500K o 4.2M).");
        }
    }
    let num_str = &trimmed[..i];
    let unit_lower = trimmed[i..].to_ascii_lowercase();
    let valid_unit = matches!(
        unit_lower.as_str(),
        "" | "b"
            | "k"
            | "m"
            | "g"
            | "t"
            | "kb"
            | "mb"
            | "gb"
            | "tb"
            | "kib"
            | "mib"
            | "gib"
            | "tib"
    );
    let num_ok = num_str
        .parse::<f64>()
        .is_ok_and(|v| v.is_finite() && v > 0.0);
    if !valid_unit || !num_ok {
        bail!("El límite de velocidad no tiene un formato válido (ej.: 500K o 4.2M).");
    }
    Ok(Some(trimmed))
}

/// Validates a yt-dlp `--sub-langs` specification (e.g. `es,en`, `es-419,en.*`, `all,-live_chat`).
pub fn validate_subtitle_langs(raw: &str) -> Result<Option<&str>> {
    if raw.chars().any(char::is_control) {
        bail!("Los idiomas de subtítulos no tienen un formato válido (ej.: es,en).");
    }
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    if trimmed.starts_with('-') || trimmed.chars().any(char::is_whitespace) {
        bail!("Los idiomas de subtítulos no tienen un formato válido (ej.: es,en).");
    }
    for part in trimmed.split(',') {
        if part.is_empty()
            || !part
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.' | '*'))
        {
            bail!("Los idiomas de subtítulos contienen caracteres no permitidos (ej.: es,en).");
        }
    }
    Ok(Some(trimmed))
}

/// Validates a user-configured `--cookies` file path against flag/control-character injection.
pub fn validate_cookies_file(raw: &str) -> Result<Option<&str>> {
    if raw.chars().any(char::is_control) {
        bail!("La ruta del archivo de cookies no es válida.");
    }
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    if trimmed.starts_with('-') {
        bail!("La ruta del archivo de cookies no es válida.");
    }
    Ok(Some(trimmed))
}

fn is_blocked_extra_arg_token(token: &str) -> Option<&'static str> {
    if token == "--" {
        return Some("--");
    }
    if token == "-" {
        return Some("-");
    }
    if token.starts_with("--") {
        let flag_name = token.split('=').next().unwrap_or(token).to_ascii_lowercase();
        for &(full, min_prefix) in BLOCKED_EXTRA_LONG_FLAGS {
            if flag_name == full
                || (flag_name.starts_with(min_prefix) && full.starts_with(&flag_name))
            {
                return Some(full);
            }
        }
        return None;
    }
    if let Some(short_body) = token.strip_prefix('-') {
        for ch in short_body.chars() {
            if ch == '=' {
                break;
            }
            if BLOCKED_EXTRA_SHORT_FLAGS.contains(&ch) {
                return Some(match ch {
                    'a' => "-a",
                    'P' => "-P",
                    'o' => "-o",
                    _ => "-",
                });
            }
            if VALUE_TAKING_SHORT_FLAGS.contains(&ch) {
                break;
            }
        }
    }
    None
}

/// Splits and validates user-supplied extra yt-dlp CLI arguments, blocking dangerous
/// execution, config-file, binary-override, and arbitrary-file options.
pub fn validate_extra_args(raw: &str) -> Result<Vec<String>> {
    if raw.chars().any(|c| c.is_control() && !matches!(c, '\t' | ' ')) {
        bail!("Los argumentos extra contienen caracteres de control no permitidos.");
    }
    let tokens = split_shell_args(raw);
    if let Some(first) = tokens.first()
        && !first.starts_with('-')
    {
        bail!("Los argumentos extra deben comenzar con una opción válida (ej.: --no-mtime).");
    }
    for token in &tokens {
        if let Some(blocked) = is_blocked_extra_arg_token(token) {
            bail!("La opción '{blocked}' no está permitida en los argumentos extra por seguridad.");
        }
    }
    Ok(tokens)
}

/// Inserts a yt-dlp CLI flag immediately before the `--` option terminator (or the URL).
fn insert_ytdlp_flag_before_url(args: &mut Vec<OsString>, flag: &str) {
    let insert_pos = args
        .iter()
        .rposition(|a| a == OsStr::new("--"))
        .unwrap_or_else(|| args.len().saturating_sub(1));
    args.insert(insert_pos, OsString::from(flag));
}

/// Builds the exact yt-dlp CLI arguments as lossless `OsString`s (preserving non-UTF-8 paths on Unix).
#[cfg(test)]
pub fn try_build_ytdlp_args_os(
    url: &str,
    config: &DownloadConfig,
    ffmpeg_dir: &Path,
    qjs_path: Option<&Path>,
) -> Result<Vec<OsString>> {
    build_ytdlp_args_inner(url, config, ffmpeg_dir, qjs_path, None, None, false)
}

/// Builds the exact yt-dlp CLI arguments using the bundled ffmpeg/ffprobe and QuickJS locations,
/// returning a validation error if any user-controlled setting is unsafe or malformed.
#[cfg(test)]
pub fn try_build_ytdlp_args(
    url: &str,
    config: &DownloadConfig,
    ffmpeg_dir: &Path,
    qjs_path: Option<&Path>,
) -> Result<Vec<String>> {
    let os_args = build_ytdlp_args_inner(url, config, ffmpeg_dir, qjs_path, None, None, false)?;
    Ok(os_args
        .into_iter()
        .map(|a| a.to_string_lossy().into_owned())
        .collect())
}

/// Builds the exact yt-dlp CLI arguments using the bundled ffmpeg/ffprobe and QuickJS locations.
#[cfg(test)]
pub fn build_ytdlp_args(
    url: &str,
    config: &DownloadConfig,
    ffmpeg_dir: &Path,
    qjs_path: Option<&Path>,
) -> Vec<String> {
    try_build_ytdlp_args(url, config, ffmpeg_dir, qjs_path)
        .expect("test DownloadConfig should produce valid yt-dlp args")
}

fn build_ytdlp_args_inner(
    url: &str,
    config: &DownloadConfig,
    ffmpeg_dir: &Path,
    qjs_path: Option<&Path>,
    temp_dir: Option<&Path>,
    override_playlist_item: Option<u32>,
    prefer_hls_fallback: bool,
) -> Result<Vec<OsString>> {
    if url.trim().is_empty() || url.chars().any(char::is_control) {
        bail!("La URL proporcionada no es válida.");
    }

    let extra_args = validate_extra_args(&config.extra_args)?;
    let out_dir = validate_output_dir(&config.effective_output_dir())?;
    let template = validate_output_template(&config.output_template)?;
    let subtitle_langs = if config.download_subtitles {
        validate_subtitle_langs(&config.subtitle_langs)?
    } else {
        None
    };
    let cookies_file = validate_cookies_file(&config.cookies_file)?;
    let rate_limit = validate_rate_limit(&config.rate_limit)?;

    let mut args: Vec<OsString> = vec![
        OsString::from("--newline"),
        OsString::from("--no-quiet"),
        OsString::from("--progress"),
        OsString::from("--progress-template"),
        OsString::from(
            "download:PROG|%(progress._percent_str)s|%(progress._speed_str)s|%(progress._eta_str)s|%(progress._total_bytes_estimate_str)s",
        ),
        OsString::from("--no-simulate"),
        OsString::from("--print"),
        OsString::from("after_move:SAVED_FILE|%(filepath)s"),
        OsString::from("--ffmpeg-location"),
        ffmpeg_dir.as_os_str().to_os_string(),
    ];

    if DetectedPlatform::detect(url) == DetectedPlatform::Twitter
        && config.mode != DownloadMode::AudioOnly
        && config.video_container != VideoContainer::Gif
    {
        args.push(OsString::from("--print"));
        args.push(OsString::from(
            "before_dl:MEDIA_URL|%(url)s|%(requested_formats.0.url)s",
        ));
    }

    if let Some(qjs) = qjs_path {
        args.push(OsString::from("--no-js-runtimes"));
        args.push(OsString::from("--js-runtimes"));
        args.push(prefix_os_str("quickjs:", qjs.as_os_str()));
    }

    // Output path & template (always defaults to the user's Downloads directory).
    // Always use an explicit `home:` prefix on `-P` so paths containing `:` or leading `-`
    // can never be misinterpreted by yt-dlp as a `-P TYPE:PATH` prefix or CLI flag.
    // Route intermediate/partial files into a per-download temp directory so cancelling
    // or aborting leaves zero `.part`/`.ytdl`/unmerged garbage files in the output folder.
    args.push(OsString::from("-P"));
    args.push(prefix_os_str("home:", &out_dir));
    if let Some(temp) = temp_dir {
        args.push(OsString::from("-P"));
        args.push(prefix_os_str("temp:", temp.as_os_str()));
    }
    if let Some(template) = template {
        args.push(OsString::from("-o"));
        args.push(OsString::from(template));
    }

    let has_custom_format_sort = extra_args.iter().any(|a| {
        a == "-S"
            || a.starts_with("-S=")
            || a == "--format-sort"
            || a.starts_with("--format-sort=")
    });

    // Format selection based on mode + quality + container
    let sort_order = if prefer_hls_fallback {
        HLS_FALLBACK_SORT_ORDER
    } else {
        VIDEO_CODEC_SORT_ORDER
    };
    match config.mode {
        DownloadMode::VideoAndAudio => {
            if config.video_container == VideoContainer::Gif {
                let format_expr = if prefer_hls_fallback {
                    match config.quality.max_height() {
                        Some(h) => format!(
                            "bestvideo[height<={h}][protocol^=m3u8]/best[height<={h}][protocol^=m3u8]/bestvideo[height<={h}]/best[height<={h}]/best"
                        ),
                        None => "bestvideo[protocol^=m3u8]/best[protocol^=m3u8]/bestvideo/best"
                            .to_string(),
                    }
                } else {
                    match config.quality.max_height() {
                        Some(h) => format!("bestvideo[height<={h}]/best[height<={h}]/best"),
                        None => "bestvideo/best".to_string(),
                    }
                };
                args.push(OsString::from("-f"));
                args.push(OsString::from(format_expr));
                args.push(OsString::from("--recode-video"));
                args.push(OsString::from("gif"));
            } else {
                let format_expr = if prefer_hls_fallback {
                    match config.quality.max_height() {
                        Some(h) => format!(
                            "bestvideo[height<={h}][protocol^=m3u8]+bestaudio[protocol^=m3u8]/best[height<={h}][protocol^=m3u8]/bestvideo[height<={h}]+bestaudio/best[height<={h}]/best"
                        ),
                        None => {
                            "bestvideo[protocol^=m3u8]+bestaudio[protocol^=m3u8]/best[protocol^=m3u8]/bestvideo+bestaudio/best"
                                .to_string()
                        }
                    }
                } else {
                    match (config.quality.max_height(), config.video_container) {
                        (Some(h), VideoContainer::Mp4) => format!(
                            "bestvideo[height<={h}]+bestaudio[ext=m4a]/bestvideo[height<={h}]+bestaudio/best[height<={h}]/best"
                        ),
                        (Some(h), _) => {
                            format!("bestvideo[height<={h}]+bestaudio/best[height<={h}]/best")
                        }
                        (None, VideoContainer::Mp4) => {
                            "bestvideo+bestaudio[ext=m4a]/bestvideo+bestaudio/best".to_string()
                        }
                        (None, _) => "bestvideo+bestaudio/best".to_string(),
                    }
                };
                args.push(OsString::from("-f"));
                args.push(OsString::from(format_expr));

                if !has_custom_format_sort {
                    args.push(OsString::from("-S"));
                    args.push(OsString::from(sort_order));
                }

                if let Some(ext) = config.video_container.ext() {
                    args.push(OsString::from("--merge-output-format"));
                    args.push(OsString::from(ext));
                }
            }
        }
        DownloadMode::AudioOnly => {
            let format_expr = if prefer_hls_fallback {
                "bestaudio[protocol^=m3u8]/bestaudio/best"
            } else {
                "bestaudio/best"
            };
            args.push(OsString::from("-f"));
            args.push(OsString::from(format_expr));
            args.push(OsString::from("-x"));
            args.push(OsString::from("--audio-format"));
            args.push(OsString::from(config.audio_format.ytdlp_value()));
            args.push(OsString::from("--audio-quality"));
            args.push(OsString::from("0"));
        }
        DownloadMode::VideoOnly => {
            let format_expr = if prefer_hls_fallback {
                match config.quality.max_height() {
                    Some(h) => {
                        format!("bestvideo[height<={h}][protocol^=m3u8]/bestvideo[height<={h}]/bestvideo")
                    }
                    None => "bestvideo[protocol^=m3u8]/bestvideo".to_string(),
                }
            } else {
                match config.quality.max_height() {
                    Some(h) => format!("bestvideo[height<={h}]/bestvideo"),
                    None => "bestvideo".to_string(),
                }
            };
            args.push(OsString::from("-f"));
            args.push(OsString::from(format_expr));
            if config.video_container == VideoContainer::Gif {
                args.push(OsString::from("--recode-video"));
                args.push(OsString::from("gif"));
            } else {
                if !has_custom_format_sort {
                    args.push(OsString::from("-S"));
                    args.push(OsString::from(sort_order));
                }
                if let Some(ext) = config.video_container.ext() {
                    args.push(OsString::from("--remux-video"));
                    args.push(OsString::from(ext));
                }
            }
        }
    }

    // Download only 1 video by default (prevents Twitter quote-tweets / multi-video posts
    // and Instagram carousels from downloading extra items). Full playlists are only
    // enabled when the user explicitly toggles YouTube playlist downloads.
    let allow_youtube_playlist =
        !config.no_playlist && DetectedPlatform::detect(url) == DetectedPlatform::YouTube;
    if let Some(item_idx) = override_playlist_item {
        args.push(OsString::from("--playlist-items"));
        args.push(OsString::from(item_idx.to_string()));
    } else if !allow_youtube_playlist {
        args.push(OsString::from("--no-playlist"));
        args.push(OsString::from("--playlist-items"));
        args.push(OsString::from("1"));
    } else {
        args.push(OsString::from("--print"));
        args.push(OsString::from("before_dl:ITEM_TITLE|%(title)s"));
    }

    if config.download_subtitles {
        args.push(OsString::from("--write-subs"));
        args.push(OsString::from("--write-auto-subs"));
        if let Some(langs) = subtitle_langs {
            args.push(OsString::from("--sub-langs"));
            args.push(OsString::from(langs));
        }
    }

    if config.embed_subtitles
        && config.mode != DownloadMode::AudioOnly
        && config.video_container != VideoContainer::Gif
    {
        args.push(OsString::from("--embed-subs"));
    }

    if config.embed_thumbnail && supports_thumbnail_embedding(config) {
        args.push(OsString::from("--embed-thumbnail"));
    }

    if config.embed_metadata {
        args.push(OsString::from("--embed-metadata"));
    }

    if config.sponsorblock_remove {
        args.push(OsString::from("--sponsorblock-remove"));
        args.push(OsString::from("sponsor"));
    }

    if let Some(cookies_file) = cookies_file {
        args.push(OsString::from("--cookies"));
        args.push(OsString::from(cookies_file));
    } else if let Some(browser_arg) =
        crate::cookies::resolve_cookies_browser_arg(config.cookies_browser)
    {
        args.push(OsString::from("--cookies-from-browser"));
        args.push(OsString::from(browser_arg));
    }

    if let Some(rate) = rate_limit {
        args.push(OsString::from("--limit-rate"));
        args.push(OsString::from(rate));
    }

    let has_custom_trim = extra_args
        .iter()
        .any(|a| a == "--trim-filenames" || a.starts_with("--trim-filenames="));
    if !has_custom_trim {
        args.push(OsString::from("--trim-filenames"));
        args.push(OsString::from("180"));
    }

    let has_custom_concurrent_fragments = extra_args.iter().any(|a| {
        a == "-N"
            || a.starts_with("-N=")
            || (a.starts_with("-N") && a.len() > 2 && a.as_bytes()[2].is_ascii_digit())
            || a == "--concurrent-fragments"
            || a.starts_with("--concurrent-fragments=")
    });
    if !has_custom_concurrent_fragments {
        args.push(OsString::from("--concurrent-fragments"));
        args.push(OsString::from("4"));
    }

    let has_custom_socket_timeout = extra_args
        .iter()
        .any(|a| a == "--socket-timeout" || a.starts_with("--socket-timeout="));
    if !has_custom_socket_timeout {
        args.push(OsString::from("--socket-timeout"));
        args.push(OsString::from("20"));
    }

    let has_custom_retries = extra_args.iter().any(|a| {
        a == "-R"
            || a.starts_with("-R=")
            || a == "--retries"
            || a.starts_with("--retries=")
    });
    if !has_custom_retries {
        args.push(OsString::from("--retries"));
        args.push(OsString::from("3"));
    }

    let has_custom_fragment_retries = extra_args
        .iter()
        .any(|a| a == "--fragment-retries" || a.starts_with("--fragment-retries="));
    if !has_custom_fragment_retries {
        args.push(OsString::from("--fragment-retries"));
        args.push(OsString::from("3"));
    }

    for extra in extra_args {
        args.push(OsString::from(extra));
    }

    args.push(OsString::from("--"));
    args.push(OsString::from(url));
    Ok(args)
}

/// Simple quote-aware splitter for extra yt-dlp flags, preserving empty quoted arguments (`""`).
pub fn split_shell_args(input: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut current = String::new();
    let mut in_single = false;
    let mut in_double = false;
    let mut has_token = false;

    for ch in input.chars() {
        match ch {
            '\'' if !in_double => {
                in_single = !in_single;
                has_token = true;
            }
            '"' if !in_single => {
                in_double = !in_double;
                has_token = true;
            }
            c if c.is_whitespace() && !in_single && !in_double => {
                if has_token {
                    out.push(std::mem::take(&mut current));
                    has_token = false;
                }
            }
            c => {
                current.push(c);
                has_token = true;
            }
        }
    }
    if has_token {
        out.push(current);
    }
    out
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DownloadStage {
    pub title: String,
    pub detail: String,
    pub is_determinate: bool,
}

impl DownloadStage {
    pub fn new(
        title: impl Into<String>,
        detail: impl Into<String>,
        is_determinate: bool,
    ) -> Self {
        Self {
            title: title.into(),
            detail: detail.into(),
            is_determinate,
        }
    }

    pub fn preparing() -> Self {
        Self::new("Preparando descarga", "Iniciando el proceso...", false)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlaylistProgress {
    pub current: usize,
    pub total: Option<usize>,
    pub current_title: Option<String>,
}

impl PlaylistProgress {
    pub fn new(current: usize, total: Option<usize>) -> Self {
        Self {
            current,
            total,
            current_title: None,
        }
    }

    pub fn badge_label(&self) -> String {
        match self.total {
            Some(total) => format!("Playlist · {} de {}", self.current, total),
            None => format!("Playlist · #{}", self.current),
        }
    }
}

#[derive(Debug, Clone)]
pub enum DownloadEvent {
    Started {
        command_preview: String,
    },
    Stage(DownloadStage),
    PlaylistProgress {
        current: usize,
        total: Option<usize>,
    },
    PlaylistItemTitle(String),
    Progress {
        percent: f32,
        speed: String,
        eta: String,
        total: String,
    },
    Log(String),
    FileSaved(PathBuf),
    Finished {
        success: bool,
        message: String,
    },
}

/// Maps raw yt-dlp stdout/stderr status lines into clear Rioplatense Spanish download stages.
pub fn parse_download_stage(line: &str, is_audio_only: bool) -> Option<DownloadStage> {
    let trimmed = line.trim();
    if trimmed.is_empty() {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();

    if trimmed.starts_with("[Merger]") {
        return Some(DownloadStage::new(
            "Uniendo archivos",
            "Uniendo video y audio...",
            false,
        ));
    }

    if trimmed.starts_with("[VideoRemuxer]") {
        return Some(DownloadStage::new(
            "Empaquetando video",
            "Ajustando el formato del video...",
            false,
        ));
    }

    if trimmed.starts_with("[VideoConvertor]") {
        if lower.contains("gif") {
            return Some(DownloadStage::new(
                "Convirtiendo a GIF",
                "Generando animación GIF...",
                false,
            ));
        }
        return Some(DownloadStage::new(
            "Convirtiendo video",
            "Convirtiendo formato de video...",
            false,
        ));
    }

    if trimmed.starts_with("[ExtractAudio]") {
        return Some(DownloadStage::new(
            "Convirtiendo audio",
            "Extrayendo y convirtiendo el audio...",
            false,
        ));
    }

    if trimmed.starts_with("[SponsorBlock]") || trimmed.starts_with("[ModifyChapters]") {
        return Some(DownloadStage::new(
            "Quitando segmentos",
            "Eliminando segmentos patrocinados...",
            false,
        ));
    }

    if trimmed.starts_with("[EmbedSubtitle]") {
        return Some(DownloadStage::new(
            "Incrustando subtítulos",
            "Agregando subtítulos al video...",
            false,
        ));
    }

    if trimmed.starts_with("[ThumbnailsConvertor]") || trimmed.starts_with("[EmbedThumbnail]") {
        return Some(DownloadStage::new(
            "Incrustando portada",
            "Agregando imagen de portada...",
            false,
        ));
    }

    if trimmed.starts_with("[Metadata]") {
        return Some(DownloadStage::new(
            "Guardando metadatos",
            "Agregando información del archivo...",
            false,
        ));
    }

    if trimmed.starts_with("[Fixup") {
        return Some(DownloadStage::new(
            "Ajustando archivo",
            "Corrigiendo el contenedor final...",
            false,
        ));
    }

    if trimmed.starts_with("[MoveFiles]") {
        return Some(DownloadStage::new(
            "Guardando archivo",
            "Guardando en la carpeta de descargas...",
            false,
        ));
    }

    if let Some(rest) = trimmed.strip_prefix("[download]") {
        let rest = rest.trim();
        if let Some(dest) = rest.strip_prefix("Destination:") {
            let dest_path = dest.trim();
            let dest_lower = dest_path.to_ascii_lowercase();
            let ext = Path::new(dest_path)
                .extension()
                .and_then(|e| e.to_str())
                .map(|e| e.to_ascii_lowercase());
            if matches!(ext.as_deref(), Some("vtt" | "srt" | "ass" | "lrc")) {
                return Some(DownloadStage::new(
                    "Descargando subtítulos",
                    "Descargando subtítulos...",
                    false,
                ));
            }
            if matches!(ext.as_deref(), Some("jpg" | "jpeg" | "png" | "webp")) {
                return Some(DownloadStage::new(
                    "Descargando portada",
                    "Descargando miniatura...",
                    false,
                ));
            }
            let is_audio_ext = matches!(
                ext.as_deref(),
                Some("m4a" | "mp3" | "opus" | "ogg" | "wav" | "flac" | "aac" | "weba")
            );
            let is_known_yt_audio_fmt = [
                ".f233.mp4",
                ".f234.mp4",
                ".f249.webm",
                ".f250.webm",
                ".f251.webm",
                ".f139.m4a",
                ".f140.m4a",
                ".f141.m4a",
                ".f256.m4a",
                ".f258.m4a",
                ".f599.m4a",
                ".f600.webm",
            ]
            .iter()
            .any(|suffix| dest_lower.ends_with(suffix));

            if is_audio_only || is_audio_ext || is_known_yt_audio_fmt {
                return Some(DownloadStage::new(
                    "Descargando audio",
                    "Descargando pista de audio...",
                    true,
                ));
            }
            return Some(DownloadStage::new(
                "Descargando video",
                "Descargando video...",
                true,
            ));
        }

        if let Some(item_rest) = rest.strip_prefix("Downloading item ") {
            let parts: Vec<&str> = item_rest.split_whitespace().collect();
            if parts.len() >= 3 && parts[1].eq_ignore_ascii_case("of") {
                return Some(DownloadStage::new(
                    "Descargando playlist",
                    format!("Elemento {} de {}", parts[0], parts[2]),
                    false,
                ));
            }
        }

        if lower.contains("has already been downloaded") {
            return Some(DownloadStage::new(
                "Verificando archivo",
                "El archivo ya estaba descargado",
                false,
            ));
        }

        return None;
    }

    if trimmed.starts_with("[info]") {
        if lower.contains("thumbnail") {
            return Some(DownloadStage::new(
                "Descargando portada",
                "Descargando miniatura...",
                false,
            ));
        }
        if lower.contains("subtitle") {
            return Some(DownloadStage::new(
                "Descargando subtítulos",
                "Descargando subtítulos...",
                false,
            ));
        }
        if lower.contains("testing format") {
            return Some(DownloadStage::new(
                "Preparando descarga",
                "Verificando formatos disponibles...",
                false,
            ));
        }
        if lower.contains("downloading") {
            return Some(DownloadStage::new(
                "Preparando descarga",
                "Seleccionando la mejor calidad...",
                false,
            ));
        }
        return None;
    }

    if trimmed.starts_with("[hlsnative]") {
        return Some(DownloadStage::new(
            "Preparando transmisión",
            "Obteniendo segmentos del video...",
            false,
        ));
    }

    if lower.contains("solving js challenges") {
        return Some(DownloadStage::new(
            "Procesando contenido",
            "Resolviendo verificación de YouTube...",
            false,
        ));
    }

    if let Some(after_open) = trimmed.strip_prefix('[')
        && let Some(close_idx) = after_open.find(']')
    {
        let tag = after_open[..close_idx].to_ascii_lowercase();
        let body = after_open[close_idx + 1..].to_ascii_lowercase();
        let is_known_extractor = [
            "youtube",
            "twitter",
            "instagram",
            "generic",
            "tiktok",
            "facebook",
            "reddit",
            "twitch",
            "vimeo",
            "soundcloud",
            "threads",
            "bluesky",
        ]
        .iter()
        .any(|name| tag == *name || tag.starts_with(&format!("{name}:")));

        let is_generic_analysis = !tag.is_empty()
            && !matches!(tag.as_str(), "download" | "info" | "debug")
            && [
                "extracting url",
                "downloading webpage",
                "downloading api",
                "downloading player",
                "downloading tv client",
                "downloading m3u8",
                "downloading json",
            ]
            .iter()
            .any(|needle| body.contains(needle));

        if is_known_extractor || is_generic_analysis {
            if tag == "twitter" && body.contains("playlist") {
                return None;
            }
            return Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false,
            ));
        }
    }

    None
}

/// Parses `[download] Downloading item N of M` (or `Downloading video N of M` / `Downloading item N`).
/// Returns `Some((current, total))` only for valid multi-item playlist progress (`total > 1`,
/// unknown total, or `current > 1`), ignoring single-item `1 of 1` runs.
pub fn parse_playlist_item_line(line: &str) -> Option<(usize, Option<usize>)> {
    let rest = line.trim().strip_prefix("[download]")?.trim();
    let item_rest = rest
        .strip_prefix("Downloading item ")
        .or_else(|| rest.strip_prefix("Downloading video "))?;
    let parts: Vec<&str> = item_rest.split_whitespace().collect();
    let current = parts.first()?.parse::<usize>().ok()?;
    if current == 0 {
        return None;
    }

    let total = if parts.len() >= 3 && parts[1].eq_ignore_ascii_case("of") {
        let t = parts[2].parse::<usize>().ok()?;
        if t == 0 {
            return None;
        }
        Some(t)
    } else if parts.len() == 1 {
        None
    } else {
        return None;
    };

    if total == Some(1) && current == 1 {
        return None;
    }

    Some((current, total))
}

/// Parses an `ITEM_TITLE|<title>` line emitted by `--print before_dl:...` for playlists.
pub fn parse_item_title_line(line: &str) -> Option<String> {
    let rest = line.trim().strip_prefix("ITEM_TITLE|")?.trim();
    if rest.is_empty() || rest.eq_ignore_ascii_case("na") {
        return None;
    }
    Some(rest.to_string())
}

/// Parses a `PROG|percent|speed|eta|total` line emitted by our `--progress-template`.
pub fn parse_progress_line(line: &str) -> Option<(f32, String, String, String)> {
    let rest = line.trim().strip_prefix("PROG|")?;
    let mut parts = rest.split('|');
    let pct_raw = parts.next()?.trim().trim_end_matches('%').trim();
    let raw_percent = pct_raw.parse::<f32>().ok()?;
    if !raw_percent.is_finite() {
        return None;
    }
    let percent = raw_percent.clamp(0.0, 100.0);
    let speed = parts.next().unwrap_or("").trim().to_string();
    let eta = parts.next().unwrap_or("").trim().to_string();
    let total = parts.next().unwrap_or("").trim().to_string();
    Some((percent, speed, eta, total))
}

/// Parses a `SAVED_FILE|<filepath>` line emitted by `--print after_move:...`.
pub fn parse_saved_file_line(line: &str) -> Option<PathBuf> {
    let rest = line.trim().strip_prefix("SAVED_FILE|")?.trim();
    if rest.is_empty() {
        return None;
    }
    Some(PathBuf::from(rest))
}

/// Returns true if a URL directly points to Twitter's dedicated animated GIF endpoint.
pub fn is_twitter_gif_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    lower.contains("twimg.com/tweet_video/") || lower.contains("/tweet_video/")
}

/// Parses a `MEDIA_URL|...` line emitted by `--print before_dl:...`.
/// Returns `Some(true)` if the resolved media URL is a Twitter animated GIF (`tweet_video`).
pub fn parse_media_url_is_twitter_gif(line: &str) -> Option<bool> {
    let rest = line.trim().strip_prefix("MEDIA_URL|")?;
    Some(is_twitter_gif_url(rest))
}

fn run_cancellable_output(
    mut cmd: Command,
    child_slot: &Arc<Mutex<Option<Child>>>,
    cancelled: &Arc<AtomicBool>,
) -> std::io::Result<Option<std::process::Output>> {
    if cancelled.load(Ordering::SeqCst) {
        return Ok(None);
    }
    configure_process_group(&mut cmd);
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    let mut child = cmd.spawn()?;
    let stdout = child.stdout.take();
    let stderr = child.stderr.take();

    {
        if let Ok(mut guard) = child_slot.lock() {
            if cancelled.load(Ordering::SeqCst) {
                kill_process_tree(&mut child);
                let _ = child.wait();
                return Ok(None);
            }
            *guard = Some(child);
        }
    }

    let stderr_handle = std::thread::spawn(move || -> Vec<u8> {
        let mut buf = Vec::new();
        if let Some(mut s) = stderr {
            let _ = std::io::Read::read_to_end(&mut s, &mut buf);
        }
        buf
    });
    let mut stdout_buf = Vec::new();
    if let Some(mut s) = stdout {
        let _ = std::io::Read::read_to_end(&mut s, &mut stdout_buf);
    }
    let stderr_buf = stderr_handle.join().unwrap_or_default();

    let status = child_slot
        .lock()
        .ok()
        .and_then(|mut guard| guard.take())
        .and_then(|mut c| c.wait().ok());

    if cancelled.load(Ordering::SeqCst) {
        return Ok(None);
    }

    let Some(status) = status else {
        return Ok(None);
    };

    Ok(Some(std::process::Output {
        status,
        stdout: stdout_buf,
        stderr: stderr_buf,
    }))
}

fn convert_video_to_gif(
    ffmpeg_path: &Path,
    input_path: &Path,
    child_slot: &Arc<Mutex<Option<Child>>>,
    cancelled: &Arc<AtomicBool>,
) -> Result<Option<PathBuf>> {
    let parent = input_path.parent().unwrap_or_else(|| Path::new("."));
    let stem = input_path
        .file_stem()
        .and_then(|s| s.to_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("animacion");

    let gif_path = unique_numbered_path(parent, stem, "gif", Some(input_path));

    let mut cmd = hidden_command(ffmpeg_path);
    cmd.args(["-y", "-i"])
        .arg(input_path)
        .args([
            "-vf",
            "split[s0][s1];[s0]palettegen[p];[s1][p]paletteuse",
            "-loop",
            "0",
        ])
        .arg(&gif_path);

    let output = run_cancellable_output(cmd, child_slot, cancelled)
        .with_context(|| format!("No se pudo ejecutar ffmpeg en {}", ffmpeg_path.display()))?;

    let Some(output) = output else {
        if gif_path != input_path {
            let _ = std::fs::remove_file(&gif_path);
        }
        return Ok(None);
    };

    if !output.status.success() || !gif_path.is_file() {
        let _ = std::fs::remove_file(&gif_path);
        let stderr = String::from_utf8_lossy(&output.stderr);
        bail!("ffmpeg falló al convertir a GIF: {}", stderr.trim());
    }

    if gif_path != input_path {
        let _ = std::fs::remove_file(input_path);
    }

    Ok(Some(gif_path))
}

#[cfg(unix)]
unsafe extern "C" {
    fn kill(pid: i32, sig: i32) -> i32;
    fn getpgid(pid: i32) -> i32;
}

#[cfg(unix)]
fn child_own_pgid(child: &Child) -> Option<i32> {
    let pid_i32 = i32::try_from(child.id()).ok()?;
    if pid_i32 <= 0 {
        return None;
    }
    // SAFETY: `getpgid` is a standard POSIX syscall. Comparing the returned pgid with
    // `pid_i32` ensures we only target a process group created for this child via
    // `configure_process_group`, never the parent application's process group.
    if unsafe { getpgid(pid_i32) } == pid_i32 {
        Some(pid_i32)
    } else {
        None
    }
}

#[cfg(unix)]
fn process_group_is_alive(pgid: i32) -> bool {
    if pgid <= 0 {
        return false;
    }
    // SAFETY: `kill(-pgid, 0)` performs a standard POSIX existence check for the
    // process group `pgid` without delivering a signal.
    let rc = unsafe { kill(-pgid, 0) };
    if rc == 0 {
        return true;
    }
    // `ESRCH` is 3 on both Linux and macOS; any other error (e.g. `EPERM`) indicates
    // at least one process in the group still exists.
    const ESRCH: i32 = 3;
    std::io::Error::last_os_error().raw_os_error() != Some(ESRCH)
}

#[derive(Clone, Default)]
pub struct CancelHandle {
    child: Arc<Mutex<Option<Child>>>,
    cancelled: Arc<AtomicBool>,
}

impl CancelHandle {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Ordering::SeqCst)
    }

    pub fn cancel(&self) {
        self.cancelled.store(true, Ordering::SeqCst);
        #[cfg(unix)]
        let mut target_pgid: Option<i32> = None;

        let has_running_child = if let Ok(mut guard) = self.child.lock() {
            if let Some(child) = guard.as_mut() {
                #[cfg(unix)]
                {
                    target_pgid = child_own_pgid(child);
                }
                terminate_process_tree(child);
                true
            } else {
                false
            }
        } else {
            false
        };

        #[cfg(unix)]
        if has_running_child {
            let child_slot = self.child.clone();
            std::thread::spawn(move || {
                const SIGKILL: i32 = 9;
                for _ in 0..14 {
                    std::thread::sleep(Duration::from_millis(25));
                    let mut parent_exited = true;
                    if let Ok(mut guard) = child_slot.lock()
                        && let Some(child) = guard.as_mut()
                    {
                        parent_exited = matches!(child.try_wait(), Ok(Some(_)));
                    }
                    let group_alive = target_pgid.is_some_and(process_group_is_alive);
                    if parent_exited && !group_alive {
                        return;
                    }
                }
                if let Ok(mut guard) = child_slot.lock()
                    && let Some(child) = guard.as_mut()
                {
                    kill_process_tree(child);
                    let _ = child.try_wait();
                }
                if let Some(pgid) = target_pgid
                    && process_group_is_alive(pgid)
                {
                    // SAFETY: `pgid` was verified via `child_own_pgid` to be the child's
                    // dedicated process group, never the parent app's group.
                    unsafe {
                        let _ = kill(-pgid, SIGKILL);
                    }
                }
            });
        }
        #[cfg(not(unix))]
        let _ = has_running_child;
    }
}

/// Extracts `(base_status_url, media_index)` from a Twitter URL pointing to `/status/<id>/video/<N>`
/// or `/status/<id>/photo/<N>` (Twitter mobile copies GIF links with `/photo/<N>`).
pub fn extract_twitter_media_index(url: &str) -> Option<(String, u32)> {
    if DetectedPlatform::detect(url) != DetectedPlatform::Twitter {
        return None;
    }
    let parsed = Url::parse(url).ok()?;
    let segments: Vec<&str> = parsed.path_segments()?.filter(|s| !s.is_empty()).collect();
    if segments.len() < 4 {
        return None;
    }
    let status_pos = segments
        .iter()
        .position(|s| s.eq_ignore_ascii_case("status") || s.eq_ignore_ascii_case("statuses"))?;
    if status_pos + 3 >= segments.len() {
        return None;
    }
    let status_id = segments[status_pos + 1];
    if !status_id.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let media_kind = segments[status_pos + 2];
    if !media_kind.eq_ignore_ascii_case("video") && !media_kind.eq_ignore_ascii_case("photo") {
        return None;
    }
    let idx: u32 = segments[status_pos + 3].parse().ok()?;
    if idx == 0 {
        return None;
    }
    let mut base = parsed.clone();
    base.set_query(None);
    base.set_fragment(None);
    let new_path = format!("/{}", segments[..=status_pos + 1].join("/"));
    base.set_path(&new_path);
    Some((base.to_string(), idx))
}

/// High-level phases tracked by [`DownloadStageProfiler`] during a download.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DownloadPhase {
    Startup,
    Metadata,
    Download,
    PostProcess,
    Save,
    Retry,
}

impl DownloadPhase {
    fn from_stage_title(title: &str) -> Self {
        match title {
            "Preparando descarga" => Self::Startup,
            "Analizando enlace" | "Procesando contenido" | "Preparando transmisión" => {
                Self::Metadata
            }
            "Descargando video"
            | "Descargando audio"
            | "Descargando archivo"
            | "Descargando GIF"
            | "Descargando portada"
            | "Descargando subtítulos"
            | "Descargando playlist"
            | "Verificando archivo" => Self::Download,
            "Uniendo archivos"
            | "Empaquetando video"
            | "Convirtiendo video"
            | "Convirtiendo a GIF"
            | "Convirtiendo audio"
            | "Quitando segmentos"
            | "Incrustando subtítulos"
            | "Incrustando portada"
            | "Guardando metadatos"
            | "Ajustando archivo" => Self::PostProcess,
            "Guardando archivo" => Self::Save,
            "Reintentando descarga" => Self::Retry,
            _ => Self::Metadata,
        }
    }
}

/// Lightweight per-stage wall-clock profiler for download runs.
#[derive(Debug, Clone)]
pub struct DownloadStageProfiler {
    started_at: std::time::Instant,
    phase_started_at: std::time::Instant,
    current_phase: DownloadPhase,
    totals: [Duration; 6],
    finished: bool,
}

impl DownloadStageProfiler {
    pub fn start() -> Self {
        Self::start_at(std::time::Instant::now())
    }

    pub fn start_at(now: std::time::Instant) -> Self {
        Self {
            started_at: now,
            phase_started_at: now,
            current_phase: DownloadPhase::Startup,
            totals: [Duration::ZERO; 6],
            finished: false,
        }
    }

    fn index(phase: DownloadPhase) -> usize {
        match phase {
            DownloadPhase::Startup => 0,
            DownloadPhase::Metadata => 1,
            DownloadPhase::Download => 2,
            DownloadPhase::PostProcess => 3,
            DownloadPhase::Save => 4,
            DownloadPhase::Retry => 5,
        }
    }

    pub fn enter(&mut self, next: DownloadPhase) {
        self.enter_at(next, std::time::Instant::now());
    }

    pub fn enter_at(&mut self, next: DownloadPhase, now: std::time::Instant) {
        if self.finished || next == self.current_phase {
            return;
        }
        let elapsed = now.saturating_duration_since(self.phase_started_at);
        self.totals[Self::index(self.current_phase)] += elapsed;
        self.current_phase = next;
        self.phase_started_at = now;
    }

    pub fn enter_stage(&mut self, stage: &DownloadStage) {
        self.enter(DownloadPhase::from_stage_title(&stage.title));
    }

    pub fn finish_at(&mut self, now: std::time::Instant) {
        if self.finished {
            return;
        }
        let elapsed = now.saturating_duration_since(self.phase_started_at);
        self.totals[Self::index(self.current_phase)] += elapsed;
        self.phase_started_at = now;
        self.finished = true;
    }

    pub fn duration_of(&self, phase: DownloadPhase) -> Duration {
        self.totals[Self::index(phase)]
    }

    pub fn format_summary(&mut self) -> String {
        self.format_summary_at(std::time::Instant::now())
    }

    pub fn format_summary_at(&mut self, now: std::time::Instant) -> String {
        self.finish_at(now);
        let total = now.saturating_duration_since(self.started_at);
        let labels = [
            (DownloadPhase::Startup, "inicio"),
            (DownloadPhase::Metadata, "metadatos"),
            (DownloadPhase::Download, "descarga"),
            (DownloadPhase::PostProcess, "FFmpeg"),
            (DownloadPhase::Save, "guardado"),
            (DownloadPhase::Retry, "reintento"),
        ];
        let mut parts = vec![format!("total {:.1}s", total.as_secs_f64())];
        for (phase, label) in labels {
            let d = self.duration_of(phase);
            if d.as_millis() >= 50 {
                parts.push(format!("{label} {:.1}s", d.as_secs_f64()));
            }
        }
        format!("Perfil de descarga: {}", parts.join(" · "))
    }
}

/// Returns true when the error output indicates a definitive non-retryable failure
/// (authentication, private/removed/geo-blocked video, rate limit, invalid URL, or local I/O error).
pub fn is_definitive_download_error(logs: &[String]) -> bool {
    let combined = extract_error_text(logs);
    combined.contains("sign in")
        || combined.contains("login required")
        || combined.contains("authentication required")
        || combined.contains("age-restricted")
        || combined.contains("private video")
        || combined.contains("this video is private")
        || combined.contains("account is private")
        || combined.contains("members-only")
        || combined.contains("protected tweets")
        || combined.contains("http error 401")
        || combined.contains("http error 404")
        || combined.contains("returned error: 404")
        || combined.contains("http error 410")
        || combined.contains("http error 429")
        || combined.contains("too many requests")
        || combined.contains("video unavailable")
        || combined.contains("has been removed")
        || combined.contains("does not exist")
        || combined.contains("status not found")
        || combined.contains("not available in your country")
        || combined.contains("geo-restricted")
        || combined.contains("blocked it in your country")
        || combined.contains("unsupported url")
        || combined.contains("no video formats found")
        || combined.contains("no space left on device")
        || combined.contains("not enough space on the disk")
        || combined.contains("permission denied")
        || combined.contains("access is denied")
        || combined.contains("winerror 5")
}

/// Removes only partial/temporary yt-dlp artifacts inside `dir` before retrying a failed attempt.
pub fn clear_partial_retry_artifacts(dir: &Path) -> usize {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return 0;
    };
    let mut removed = 0usize;
    for entry in entries.flatten() {
        let path = entry.path();
        if !path.is_file() {
            continue;
        }
        let lower = entry.file_name().to_string_lossy().to_ascii_lowercase();
        let is_partial = lower.ends_with(".part")
            || lower.ends_with(".ytdl")
            || lower.contains(".part-frag")
            || lower.contains(".temp.")
            || is_ytdlp_unmerged_stream_name(&lower);
        if is_partial && std::fs::remove_file(&path).is_ok() {
            removed += 1;
        }
    }
    removed
}

/// Detects yt-dlp unmerged format-stream temp filenames like `title [id].f398.mp4` or `.f139.m4a`.
fn is_ytdlp_unmerged_stream_name(lower: &str) -> bool {
    let Some((stem, ext)) = lower.rsplit_once('.') else {
        return false;
    };
    if ext.is_empty() || ext.len() > 6 {
        return false;
    }
    let Some((_, fmt_tag)) = stem.rsplit_once(".f") else {
        return false;
    };
    !fmt_tag.is_empty() && fmt_tag.bytes().all(|b| b.is_ascii_digit())
}

/// Returns `Some((stripped_url, media_index))` when yt-dlp's `--no-playlist` + `/video/<N>` path
/// falsely rejects a multi-GIF/multi-media Twitter post with `"Media #<N> is not a video"`.
pub fn should_retry_twitter_media_index(
    platform: DetectedPlatform,
    url: &str,
    logs: &[String],
) -> Option<(String, u32)> {
    if platform != DetectedPlatform::Twitter || is_definitive_download_error(logs) {
        return None;
    }
    let combined = logs.join("\n").to_ascii_lowercase();
    if !combined.contains("is not a video") {
        return None;
    }
    extract_twitter_media_index(url)
}

/// Returns true when a YouTube download failed with a transient HTTP 403 Forbidden
/// (and not an auth/age/private or other definitive error) and should be automatically
/// retried once with fresh extraction.
pub fn should_retry_youtube_403(platform: DetectedPlatform, logs: &[String]) -> bool {
    if platform != DetectedPlatform::YouTube || is_definitive_download_error(logs) {
        return false;
    }
    let combined = logs.join("\n").to_ascii_lowercase();
    combined.contains("http error 403")
}

fn is_informative_log_line(trimmed_lower: &str) -> bool {
    if trimmed_lower.is_empty()
        || trimmed_lower.starts_with("warning:")
        || trimmed_lower.starts_with("destination:")
        || trimmed_lower.starts_with("debug:")
        || trimmed_lower.starts_with("prog|")
        || trimmed_lower.starts_with("saved_file|")
        || trimmed_lower.starts_with("item_title|")
        || trimmed_lower.starts_with("media_url|")
        || trimmed_lower.starts_with("extracting cookies from ")
        || (trimmed_lower.starts_with("extracted ") && trimmed_lower.contains(" cookies from "))
    {
        return true;
    }

    if let Some(after_open) = trimmed_lower.strip_prefix('[')
        && let Some(close_idx) = after_open.find(']')
    {
        let tag = &after_open[..close_idx];
        let is_ytdlp_tag = matches!(
            tag,
            "cookies"
                | "info"
                | "download"
                | "debug"
                | "merger"
                | "extractaudio"
                | "videoremuxer"
                | "videoconvertor"
                | "metadata"
                | "embedthumbnail"
                | "thumbnailsconvertor"
                | "embedsubtitle"
                | "sponsorblock"
                | "modifychapters"
                | "movefiles"
                | "hlsnative"
                | "generic"
                | "youtube"
                | "twitter"
                | "instagram"
                | "tiktok"
                | "facebook"
                | "reddit"
                | "twitch"
                | "vimeo"
                | "soundcloud"
                | "threads"
                | "bluesky"
        ) || tag.starts_with("fixup")
            || tag.starts_with("youtube:")
            || tag.starts_with("twitter:")
            || tag.starts_with("instagram:")
            || tag.starts_with("tiktok:")
            || tag.starts_with("reddit:")
            || tag.starts_with("twitch:")
            || tag.starts_with("facebook:")
            || tag.starts_with("generic:");
        if is_ytdlp_tag {
            return true;
        }
    }

    false
}

fn is_error_log_line(trimmed_lower: &str) -> bool {
    if is_informative_log_line(trimmed_lower) {
        return false;
    }
    if trimmed_lower.starts_with("error:") {
        return true;
    }
    if let Some(rest) = trimmed_lower
        .strip_prefix("yt-dlp:")
        .or_else(|| trimmed_lower.strip_prefix("yt-dlp.exe:"))
    {
        return rest.trim_start().starts_with("error:");
    }
    false
}

fn extract_error_text(logs: &[String]) -> String {
    let mut error_lines = Vec::new();
    let mut fallback_lines = Vec::new();

    for entry in logs {
        for raw_line in entry.lines() {
            let trimmed = raw_line.trim();
            if trimmed.is_empty() {
                continue;
            }
            let lower = trimmed.to_ascii_lowercase();
            if is_error_log_line(&lower) {
                error_lines.push(lower);
            } else if !is_informative_log_line(&lower) {
                fallback_lines.push(lower);
            }
        }
    }

    if !error_lines.is_empty() {
        error_lines.join("\n")
    } else {
        fallback_lines.join("\n")
    }
}

/// Translates raw yt-dlp error logs into clear, human-friendly Rioplatense Spanish messages.
pub fn classify_download_error(logs: &[String]) -> String {
    let combined = extract_error_text(logs);

    // 1. Browser cookie lock / Windows DPAPI / ABE / keyring errors
    if combined.contains("could not copy chrome cookie")
        || (combined.contains("could not copy") && combined.contains("cookie"))
        || combined.contains("failed to decrypt with dpapi")
        || combined.contains("cookie database")
        || combined.contains("cookies database")
        || combined.contains("cannot find cookies")
        || combined.contains("could not load cookies")
        || combined.contains("keyring")
    {
        return "Tu navegador bloqueó el acceso a las cookies. Cerralo un momento, probá con Firefox o usá 'Iniciar sesión' en Ajustes → Sesión y red.".to_string();
    }

    // 2. Local disk space / filesystem permissions
    if combined.contains("no space left on device")
        || combined.contains("not enough space on the disk")
        || combined.contains("errno 28")
    {
        return "No hay suficiente espacio libre en el disco.".to_string();
    }
    if combined.contains("permission denied")
        || combined.contains("access is denied")
        || combined.contains("errno 13")
        || combined.contains("winerror 5")
    {
        return "No hay permisos para guardar en la carpeta elegida. Probá cambiar la carpeta de destino.".to_string();
    }

    // 3. Unambiguous network / DNS / timeout transport failures
    if combined.contains("getaddrinfo failed")
        || combined.contains("failed to resolve")
        || combined.contains("could not resolve host")
        || combined.contains("connection refused")
        || combined.contains("connection reset")
        || combined.contains("timed out")
        || combined.contains("network is unreachable")
        || combined.contains("temporary failure in name resolution")
        || combined.contains("name or service not known")
        || combined.contains("nodename nor servname provided")
        || combined.contains("no route to host")
        || combined.contains("urlopen error")
    {
        return "Sin conexión a internet o el servidor no respondió. Revisá tu red e intentá de nuevo.".to_string();
    }

    // 4. Geo-blocked (checked before generic "video unavailable")
    if combined.contains("not available in your country")
        || combined.contains("geo-restricted")
        || combined.contains("not made this video available in your country")
        || combined.contains("blocked it in your country")
    {
        return "Este video no está disponible en tu país.".to_string();
    }

    // 5. Auth / age-restricted / private / sensitive / bot check (strict phrases only;
    // checked before generic "video unavailable" because YouTube prefixes private videos with it)
    if combined.contains("sign in to confirm")
        || combined.contains("sign in to view")
        || combined.contains("login required")
        || combined.contains("authentication required")
        || combined.contains("requires authentication")
        || combined.contains("not logged in")
        || combined.contains("must be logged in")
        || combined.contains("private video")
        || combined.contains("this video is private")
        || combined.contains("account is private")
        || combined.contains("age-restricted")
        || combined.contains("inappropriate for some users")
        || combined.contains("confirm your age")
        || combined.contains("sensitive content")
        || combined.contains("nsfw")
        || combined.contains("members-only")
        || combined.contains("protected tweets")
        || combined.contains("only available to followers")
        || combined.contains("use --cookies")
        || combined.contains("cookies are needed")
        || combined.contains("cookies-from-browser")
    {
        return "Algunos videos requieren cuenta. Activá 'Automático' o iniciá sesión en Ajustes → Sesión y red.".to_string();
    }

    // 6. Unavailable / deleted / HTTP 404
    if combined.contains("video unavailable")
        || combined.contains("has been removed")
        || combined.contains("does not exist")
        || combined.contains("http error 404")
        || combined.contains("returned error: 404")
        || combined.contains("this video is unavailable")
        || combined.contains("status not found")
    {
        return "El video no está disponible o fue eliminado.".to_string();
    }

    // 7. No video / unsupported URL
    if combined.contains("unsupported url")
        || combined.contains("no video formats found")
        || combined.contains("there is no video in this tweet")
        || combined.contains("is not a video")
    {
        return "No se encontró ningún video descargable en ese enlace.".to_string();
    }

    // 8. HTTP 429 rate limiting
    if combined.contains("http error 429")
        || combined.contains("too many requests")
        || combined.contains("returned error: 429")
    {
        return "La plataforma limitó temporalmente las descargas (HTTP 429). Esperá unos minutos e intentá de nuevo.".to_string();
    }

    // 9. Extractor outdated / HTTP 403 / nsig
    if combined.contains("http error 403")
        || combined.contains("returned error: 403")
        || combined.contains("signature extraction failed")
        || combined.contains("unable to extract")
        || combined.contains("nsig")
    {
        return "La plataforma bloqueó la descarga o cambió su formato. Probá actualizar desde la pestaña Actualizar.".to_string();
    }

    // 10. Generic webpage download failure when no more specific HTTP error was matched
    if combined.contains("unable to download webpage") {
        return "Sin conexión a internet o el servidor no respondió. Revisá tu red e intentá de nuevo.".to_string();
    }

    // 11. Default fallback
    "No se pudo completar la descarga. Abrí el registro para ver el detalle.".to_string()
}

const GIF_HTML_MAX_FILESIZE: &str = "10485760"; // 10 MiB for Tenor/Giphy HTML
const GIF_FILE_MAX_FILESIZE: &str = "52428800"; // 50 MiB for direct GIF download

fn parse_safe_http_url(url: &str, https_only: bool) -> Option<Url> {
    let trimmed = url.trim();
    if trimmed.is_empty()
        || trimmed != url
        || trimmed.bytes().any(|b| b.is_ascii_control())
    {
        return None;
    }
    let parsed = Url::parse(trimmed).ok()?;
    let scheme_ok = if https_only {
        parsed.scheme() == "https"
    } else {
        matches!(parsed.scheme(), "http" | "https")
    };
    if !scheme_ok
        || parsed.host_str().is_none_or(str::is_empty)
        || !parsed.username().is_empty()
        || parsed.password().is_some()
    {
        return None;
    }
    Some(parsed)
}

fn is_trusted_gif_cdn_host(host_lower: &str) -> bool {
    host_lower == "tenor.com"
        || host_lower.ends_with(".tenor.com")
        || host_lower == "giphy.com"
        || host_lower.ends_with(".giphy.com")
        || host_lower == "twimg.com"
        || host_lower.ends_with(".twimg.com")
}

/// Returns true if `candidate` is an `https://` `.gif` URL on an expected GIF CDN host
/// without embedded credentials or non-standard ports.
pub fn is_trusted_gif_cdn_url(candidate: &str) -> bool {
    let Some(parsed) = parse_safe_http_url(candidate, true) else {
        return false;
    };
    if parsed.port().is_some() {
        return false;
    }
    if !parsed.path().to_ascii_lowercase().ends_with(".gif") {
        return false;
    }
    parsed
        .host_str()
        .is_some_and(|h| is_trusted_gif_cdn_host(&h.to_ascii_lowercase()))
}

/// Maximum clipboard text length scanned for supported URLs.
pub const MAX_CLIPBOARD_SCAN_CHARS: usize = 4096;

/// Extracts and normalizes a supported platform or GIF URL from clipboard text.
/// Only returns URLs for recognized media sources (YouTube, Twitter/X, Instagram, or direct/page GIFs)
/// so unrelated copied links never trigger noisy suggestions.
pub fn extract_supported_clipboard_url(raw: &str) -> Option<(String, DetectedPlatform)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }

    let bounded: String = trimmed.chars().take(MAX_CLIPBOARD_SCAN_CHARS).collect();
    let lower = bounded.to_ascii_lowercase();
    let candidate = if let Some(idx) = lower.find("https://").or_else(|| lower.find("http://")) {
        let rest = &bounded[idx..];
        let end = rest.find(char::is_whitespace).unwrap_or(rest.len());
        rest[..end].trim_end_matches(['.', ',', ';', '!', ')', ']', '"', '\''])
    } else if !bounded.chars().any(char::is_whitespace) {
        bounded.trim_end_matches(['.', ',', ';', '!', ')', ']', '"', '\''])
    } else {
        return None;
    };

    let normalized = normalize_url(candidate).ok()?;
    let platform = DetectedPlatform::detect(&normalized);
    let is_supported = matches!(
        platform,
        DetectedPlatform::YouTube | DetectedPlatform::Twitter | DetectedPlatform::Instagram
    ) || is_direct_gif_url(&normalized)
        || is_gif_page_host(&normalized);

    is_supported.then_some((normalized, platform))
}

/// Tracks opt-in clipboard link suggestions while remembering the last dismissed or accepted link
/// so the same URL is never suggested twice.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct ClipboardSuggestionTracker {
    pending: Option<(String, DetectedPlatform)>,
    last_handled: Option<String>,
}

impl ClipboardSuggestionTracker {
    pub fn pending(&self) -> Option<(&str, DetectedPlatform)> {
        self.pending.as_ref().map(|(url, p)| (url.as_str(), *p))
    }

    pub fn clear_pending(&mut self) {
        self.pending = None;
    }

    pub fn evaluate(
        &mut self,
        clipboard_text: &str,
        current_input_url: &str,
    ) -> Option<(&str, DetectedPlatform)> {
        let Some((normalized, platform)) = extract_supported_clipboard_url(clipboard_text) else {
            return self.pending();
        };

        let current_norm = normalize_url(current_input_url).ok();
        if current_norm.as_deref() == Some(normalized.as_str())
            || self.last_handled.as_deref() == Some(normalized.as_str())
        {
            if self
                .pending
                .as_ref()
                .is_some_and(|(p_url, _)| p_url == &normalized)
            {
                self.pending = None;
            }
            return self.pending();
        }

        self.pending = Some((normalized, platform));
        self.pending()
    }

    pub fn accept(&mut self) -> Option<String> {
        let (url, _) = self.pending.take()?;
        self.last_handled = Some(url.clone());
        Some(url)
    }

    pub fn dismiss(&mut self) {
        if let Some((url, _)) = self.pending.take() {
            self.last_handled = Some(url);
        }
    }

    pub fn mark_handled_url(&mut self, raw_url: &str) {
        if let Ok(normalized) = normalize_url(raw_url) {
            if self
                .pending
                .as_ref()
                .is_some_and(|(p_url, _)| p_url == &normalized)
            {
                self.pending = None;
            }
            self.last_handled = Some(normalized);
        }
    }
}

/// Returns true if the URL points directly to a `.gif` file over HTTP/HTTPS.
pub fn is_direct_gif_url(url: &str) -> bool {
    parse_safe_http_url(url, false)
        .map(|u| u.path().to_ascii_lowercase().ends_with(".gif"))
        .unwrap_or(false)
}

/// Returns true if the URL is a Tenor or Giphy HTML page whose embedded `.gif` should be resolved.
pub fn is_gif_page_host(url: &str) -> bool {
    let Some(parsed) = parse_safe_http_url(url, false) else {
        return false;
    };
    let Some(host) = parsed.host_str() else {
        return false;
    };
    let lower = host.to_ascii_lowercase();
    lower == "tenor.com"
        || lower.ends_with(".tenor.com")
        || lower == "giphy.com"
        || lower.ends_with(".giphy.com")
}

/// Extracts a trusted `https://` `.gif` CDN URL from HTML metadata (`og:image` / `contentUrl` / direct media link).
pub fn extract_gif_url_from_html(html: &str) -> Option<String> {
    let lower = html.to_ascii_lowercase();
    let mut search_from = 0usize;
    while let Some(rel) = lower[search_from..].find("https://") {
        let start = search_from + rel;
        let rest = &html[start..];
        let end = rest
            .find(['"', '\'', '<', '>', ' ', '\n', '\r', '\\'])
            .unwrap_or(rest.len());
        let candidate = &rest[..end];
        if is_trusted_gif_cdn_url(candidate) {
            return Some(candidate.to_string());
        }
        search_from = start + 8;
    }
    None
}

/// Verifies that a downloaded file starts with a valid GIF magic header (`GIF87a` or `GIF89a`).
pub fn has_valid_gif_magic(path: &Path) -> bool {
    use std::io::Read;
    let Ok(mut file) = std::fs::File::open(path) else {
        return false;
    };
    let mut header = [0u8; 6];
    if file.read_exact(&mut header).is_err() {
        return false;
    }
    &header == b"GIF87a" || &header == b"GIF89a"
}

fn build_gif_html_curl_args(url: &str) -> Result<Vec<String>> {
    let Some(parsed) = parse_safe_http_url(url, false) else {
        bail!("URL de página GIF inválida.");
    };
    let proto_spec = if parsed.scheme() == "https" {
        "=https"
    } else {
        "=http,https"
    };
    Ok(vec![
        "-fsSL".to_string(),
        "--globoff".to_string(),
        "--proto".to_string(),
        proto_spec.to_string(),
        "--proto-redir".to_string(),
        proto_spec.to_string(),
        "--max-filesize".to_string(),
        GIF_HTML_MAX_FILESIZE.to_string(),
        "--connect-timeout".to_string(),
        "15".to_string(),
        "--max-time".to_string(),
        "30".to_string(),
        "-A".to_string(),
        "Mozilla/5.0".to_string(),
        "--".to_string(),
        url.to_string(),
    ])
}

fn build_gif_download_curl_args(url: &str, dest_path: &Path) -> Result<Vec<OsString>> {
    let Some(parsed) = parse_safe_http_url(url, false) else {
        bail!("URL de GIF inválida.");
    };
    let proto_spec = if parsed.scheme() == "https" {
        "=https"
    } else {
        "=http,https"
    };
    Ok(vec![
        OsString::from("-fsSL"),
        OsString::from("--globoff"),
        OsString::from("--proto"),
        OsString::from(proto_spec),
        OsString::from("--proto-redir"),
        OsString::from(proto_spec),
        OsString::from("--max-filesize"),
        OsString::from(GIF_FILE_MAX_FILESIZE),
        OsString::from("--connect-timeout"),
        OsString::from("15"),
        OsString::from("--max-time"),
        OsString::from("120"),
        OsString::from("-A"),
        OsString::from("Mozilla/5.0"),
        OsString::from("-o"),
        dest_path.as_os_str().to_os_string(),
        OsString::from("--"),
        OsString::from(url),
    ])
}

fn strip_gif_suffix_case_insensitive(s: &str) -> Option<&str> {
    if s.len() >= 4
        && s.is_char_boundary(s.len() - 4)
        && s[s.len() - 4..].eq_ignore_ascii_case(".gif")
    {
        Some(&s[..s.len() - 4])
    } else {
        None
    }
}

fn is_windows_reserved_device_name(stem: &str) -> bool {
    let base = stem.split('.').next().unwrap_or(stem).trim_end();
    let upper = base.to_ascii_uppercase();
    matches!(
        upper.as_str(),
        "CON"
            | "PRN"
            | "AUX"
            | "NUL"
            | "COM1"
            | "COM2"
            | "COM3"
            | "COM4"
            | "COM5"
            | "COM6"
            | "COM7"
            | "COM8"
            | "COM9"
            | "LPT1"
            | "LPT2"
            | "LPT3"
            | "LPT4"
            | "LPT5"
            | "LPT6"
            | "LPT7"
            | "LPT8"
            | "LPT9"
    )
}

/// Builds a safe `.gif` filename from a direct GIF URL, avoiding collisions in `target_dir`.
fn build_unique_gif_path(target_dir: &Path, gif_url: &str) -> std::path::PathBuf {
    const MAX_STEM_CHARS: usize = 120;

    let raw_name = Url::parse(gif_url)
        .ok()
        .and_then(|u| {
            u.path_segments()
                .and_then(|mut s| s.rfind(|seg| !seg.is_empty()).map(str::to_string))
        })
        .unwrap_or_else(|| "animacion.gif".to_string());

    let sanitized: String = raw_name
        .chars()
        .filter(|c| !c.is_control())
        .map(|c| match c {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => '_',
            other => other,
        })
        .collect();
    let trimmed = sanitized.trim().trim_matches('.');
    let mut stem = if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("giphy.gif") {
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        format!("gif_{ts}")
    } else if let Some(stripped) = strip_gif_suffix_case_insensitive(trimmed) {
        stripped.trim().trim_matches('.').to_string()
    } else {
        trimmed.to_string()
    };

    if stem.chars().count() > MAX_STEM_CHARS {
        stem = stem.chars().take(MAX_STEM_CHARS).collect::<String>();
        stem = stem.trim().trim_matches('.').to_string();
    }

    if stem.is_empty() || is_windows_reserved_device_name(&stem) {
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        stem = format!("gif_{ts}");
    }

    unique_numbered_path(target_dir, &stem, "gif", None)
}

fn resolve_direct_gif_url(
    url: &str,
    child_slot: &Arc<Mutex<Option<Child>>>,
    cancelled: &Arc<AtomicBool>,
) -> Option<String> {
    if is_direct_gif_url(url) {
        return Some(url.to_string());
    }
    if !is_gif_page_host(url) {
        return None;
    }

    let curl_args = build_gif_html_curl_args(url).ok()?;
    let mut cmd = crate::updater::curl_command();
    cmd.args(&curl_args);
    let output = run_cancellable_output(cmd, child_slot, cancelled).ok()??;
    if !output.status.success() {
        return None;
    }
    let html = String::from_utf8_lossy(&output.stdout);
    extract_gif_url_from_html(&html)
}

const DOWNLOAD_TEMP_DIR_PREFIX: &str = ".download-any-tmp-";
#[cfg(windows)]
const PYINSTALLER_TEMP_DIR_PREFIX: &str = "da-mei-";

#[cfg(windows)]
fn set_hidden_attribute_windows(path: &Path) {
    use std::os::windows::ffi::OsStrExt;
    const FILE_ATTRIBUTE_HIDDEN: u32 = 0x0000_0002;

    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn GetFileAttributesW(lp_file_name: *const u16) -> u32;
        fn SetFileAttributesW(lp_file_name: *const u16, dw_file_attributes: u32) -> i32;
    }

    let mut wide: Vec<u16> = path.as_os_str().encode_wide().collect();
    if wide.contains(&0) {
        return;
    }
    wide.push(0);
    // SAFETY: `wide` is a valid NUL-terminated UTF-16 buffer alive for both calls.
    unsafe {
        let existing = GetFileAttributesW(wide.as_ptr());
        if existing != u32::MAX {
            let _ = SetFileAttributesW(wide.as_ptr(), existing | FILE_ATTRIBUTE_HIDDEN);
        }
    }
}

fn cleanup_stale_prefixed_dirs_in(dir: &Path, prefix: &str, max_age: Duration) -> usize {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return 0;
    };
    let now = std::time::SystemTime::now();
    let mut removed = 0usize;

    for entry in entries.flatten() {
        let file_name = entry.file_name();
        let Some(name) = file_name.to_str() else {
            continue;
        };
        if !name.starts_with(prefix) {
            continue;
        }

        let path = entry.path();
        let Ok(meta) = std::fs::symlink_metadata(&path) else {
            continue;
        };
        let file_type = meta.file_type();
        if file_type.is_symlink() || !file_type.is_dir() {
            continue;
        }

        let is_stale = if max_age.is_zero() {
            true
        } else {
            let Ok(modified) = meta.modified() else {
                continue;
            };
            now.duration_since(modified)
                .is_ok_and(|age| age >= max_age)
        };

        if is_stale && std::fs::remove_dir_all(&path).is_ok() {
            removed += 1;
        }
    }

    removed
}

/// Scans the top level of `dir` and removes abandoned `.download-any-tmp-*` directories
/// whose modification time is at least `max_age` old. Never follows symlinks and never
/// removes regular files or unrelated user folders.
pub fn cleanup_stale_temp_dirs_in(dir: &Path, max_age: Duration) -> usize {
    cleanup_stale_prefixed_dirs_in(dir, DOWNLOAD_TEMP_DIR_PREFIX, max_age)
}

/// Removes abandoned per-process Windows PyInstaller temp directories (`da-mei-*`) from
/// the system temp directory so cancelled downloads do not leak `_MEI*` folders.
pub fn cleanup_stale_pyinstaller_temp_dirs(max_age: Duration) -> usize {
    #[cfg(windows)]
    {
        cleanup_stale_prefixed_dirs_in(&std::env::temp_dir(), PYINSTALLER_TEMP_DIR_PREFIX, max_age)
    }
    #[cfg(not(windows))]
    {
        let _ = max_age;
        0
    }
}

static DOWNLOAD_TEMP_DIR_SEQ: AtomicU64 = AtomicU64::new(0);

/// Per-download temporary staging folder placed inside the output directory so
/// completed files move atomically on the same filesystem while cancelled or failed
/// downloads leave zero partial/intermediate files behind.
struct DownloadTempDir {
    path: PathBuf,
}

impl DownloadTempDir {
    fn create_in(target_dir: &Path) -> Option<Self> {
        let pid = std::process::id();
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let seq = DOWNLOAD_TEMP_DIR_SEQ.fetch_add(1, Ordering::Relaxed);
        let path = target_dir.join(format!("{DOWNLOAD_TEMP_DIR_PREFIX}{pid}-{nanos}-{seq}"));
        std::fs::create_dir_all(&path).ok()?;
        #[cfg(windows)]
        set_hidden_attribute_windows(&path);
        Some(Self { path })
    }

    #[cfg(windows)]
    fn create_pyinstaller_temp() -> Option<Self> {
        let pid = std::process::id();
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let seq = DOWNLOAD_TEMP_DIR_SEQ.fetch_add(1, Ordering::Relaxed);
        let path =
            std::env::temp_dir().join(format!("{PYINSTALLER_TEMP_DIR_PREFIX}{pid}-{nanos}-{seq}"));
        std::fs::create_dir_all(&path).ok()?;
        Some(Self { path })
    }

    fn path(&self) -> &Path {
        &self.path
    }

    fn cleanup(&self) {
        for attempt in 0..10 {
            if !self.path.exists() {
                return;
            }
            if std::fs::remove_dir_all(&self.path).is_ok() {
                return;
            }
            if attempt < 9 {
                std::thread::sleep(std::time::Duration::from_millis(50));
            }
        }
    }
}

impl Drop for DownloadTempDir {
    fn drop(&mut self) {
        self.cleanup();
    }
}

/// Spawns yt-dlp in a background thread and streams progress + log events to `tx`.
pub fn start_download(
    runtime: BundledRuntime,
    raw_url: String,
    config: DownloadConfig,
    tx: Sender<DownloadEvent>,
) -> CancelHandle {
    let cancel_handle = CancelHandle::new();
    let child_slot = cancel_handle.child.clone();
    let cancelled = cancel_handle.cancelled.clone();

    std::thread::spawn(move || {
        let mut profiler = DownloadStageProfiler::start();
        let _ = tx.send(DownloadEvent::Stage(DownloadStage::preparing()));

        let url = match normalize_url(&raw_url) {
            Ok(u) => u,
            Err(err) => {
                let _ = tx.send(DownloadEvent::Finished {
                    success: false,
                    message: err.to_string(),
                });
                return;
            }
        };

        let target_dir = config.effective_output_dir();
        if let Err(err) = std::fs::create_dir_all(&target_dir) {
            let _ = tx.send(DownloadEvent::Finished {
                success: false,
                message: format!(
                    "No se pudo crear la carpeta de descargas ({}): {err}",
                    target_dir.display()
                ),
            });
            return;
        }

        // Handle direct `.gif` URLs and Tenor/Giphy pages directly (yt-dlp rejects `image/gif`).
        if is_direct_gif_url(&url) || is_gif_page_host(&url) {
            profiler.enter(DownloadPhase::Metadata);
            let _ = tx.send(DownloadEvent::Stage(DownloadStage::new(
                "Analizando enlace",
                "Buscando animación GIF...",
                false,
            )));
        }
        if let Some(direct_gif_url) = resolve_direct_gif_url(&url, &child_slot, &cancelled) {
            if cancelled.load(Ordering::SeqCst) {
                let _ = tx.send(DownloadEvent::Finished {
                    success: false,
                    message: "Descarga cancelada.".to_string(),
                });
                return;
            }

            let dest_path = build_unique_gif_path(&target_dir, &direct_gif_url);
            let curl_args = match build_gif_download_curl_args(&direct_gif_url, &dest_path) {
                Ok(a) => a,
                Err(err) => {
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: err.to_string(),
                    });
                    return;
                }
            };
            let curl_preview_args: Vec<String> = curl_args
                .iter()
                .map(|a| a.to_string_lossy().into_owned())
                .collect();
            let preview = format_redacted_command("curl", &curl_preview_args);
            let _ = tx.send(DownloadEvent::Started {
                command_preview: preview.clone(),
            });

            profiler.enter(DownloadPhase::Download);
            let _ = tx.send(DownloadEvent::Stage(DownloadStage::new(
                "Descargando GIF",
                "Descargando animación...",
                false,
            )));
            let _ = tx.send(DownloadEvent::Log(format!(
                "Descargando GIF directo en {}...",
                dest_path.display()
            )));

            let mut cmd = crate::updater::curl_command();
            cmd.args(&curl_args);
            let output = run_cancellable_output(cmd, &child_slot, &cancelled);

            match output {
                Ok(None) => {
                    let _ = std::fs::remove_file(&dest_path);
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: "Descarga cancelada.".to_string(),
                    });
                }
                Ok(Some(out)) if out.status.success() && dest_path.is_file() => {
                    profiler.enter(DownloadPhase::Save);
                    if !has_valid_gif_magic(&dest_path) {
                        let _ = std::fs::remove_file(&dest_path);
                        let logs = vec![
                            "El archivo descargado no tiene una cabecera GIF válida (GIF87a/GIF89a)."
                                .to_string(),
                        ];
                        write_error_log(&target_dir, &url, &preview, &logs);
                        let _ = tx.send(DownloadEvent::Finished {
                            success: false,
                            message: "El archivo descargado no es un GIF válido.".to_string(),
                        });
                        return;
                    }
                    let _ = tx.send(DownloadEvent::Log(profiler.format_summary()));
                    let _ = tx.send(DownloadEvent::Progress {
                        percent: 100.0,
                        speed: String::new(),
                        eta: String::new(),
                        total: String::new(),
                    });
                    let _ = tx.send(DownloadEvent::FileSaved(dest_path));
                    let _ = tx.send(DownloadEvent::Finished {
                        success: true,
                        message: "¡Descarga completada!".to_string(),
                    });
                }
                Ok(Some(out)) => {
                    let _ = std::fs::remove_file(&dest_path);
                    let err_text = String::from_utf8_lossy(&out.stderr).trim().to_string();
                    let logs = if err_text.is_empty() {
                        vec!["Error al descargar el archivo GIF directo.".to_string()]
                    } else {
                        vec![err_text]
                    };
                    let _ = tx.send(DownloadEvent::Log(profiler.format_summary()));
                    write_error_log(&target_dir, &url, &preview, &logs);
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: classify_download_error(&logs),
                    });
                }
                Err(err) => {
                    let _ = std::fs::remove_file(&dest_path);
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: format!("No se pudo descargar el GIF: {err}"),
                    });
                }
            }
            return;
        }
        if cancelled.load(Ordering::SeqCst) {
            let _ = tx.send(DownloadEvent::Finished {
                success: false,
                message: "Descarga cancelada.".to_string(),
            });
            return;
        }

        let mut effective_config = config;
        if is_twitter_gif_url(&url) && effective_config.mode != DownloadMode::AudioOnly {
            effective_config.video_container = VideoContainer::Gif;
        }

        let temp_dir_guard = DownloadTempDir::create_in(&target_dir);
        let temp_dir_path = temp_dir_guard.as_ref().map(DownloadTempDir::path);

        let args = match build_ytdlp_args_inner(
            &url,
            &effective_config,
            &runtime.ffmpeg_dir,
            runtime.qjs_path.as_deref(),
            temp_dir_path,
            None,
            false,
        ) {
            Ok(a) => a,
            Err(err) => {
                drop(temp_dir_guard);
                let _ = tx.send(DownloadEvent::Finished {
                    success: false,
                    message: err.to_string(),
                });
                return;
            }
        };
        let preview = format_redacted_command_os("yt-dlp", &args);
        let _ = tx.send(DownloadEvent::Started {
            command_preview: preview.clone(),
        });

        let platform = DetectedPlatform::detect(&url);
        let is_audio_only = effective_config.mode == DownloadMode::AudioOnly;
        let mut current_args = args;

        for attempt in 0..2u8 {
            if cancelled.load(Ordering::SeqCst) {
                drop(temp_dir_guard);
                let _ = tx.send(DownloadEvent::Finished {
                    success: false,
                    message: "Descarga cancelada.".to_string(),
                });
                return;
            }

            #[cfg(windows)]
            let _pyinstaller_tmp = DownloadTempDir::create_pyinstaller_temp();

            let mut cmd = ytdlp_command(&runtime.ytdlp_path);
            configure_process_group(&mut cmd);
            #[cfg(windows)]
            if let Some(ref py_tmp) = _pyinstaller_tmp {
                cmd.env("TEMP", py_tmp.path()).env("TMP", py_tmp.path());
            }
            cmd.args(&current_args)
                .env("PYTHONUNBUFFERED", "1")
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::piped());

            let mut child = match cmd.spawn() {
                Ok(c) => c,
                Err(err) => {
                    drop(temp_dir_guard);
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: format!("No se pudo ejecutar yt-dlp empaquetado: {err}"),
                    });
                    return;
                }
            };

            let stdout = child.stdout.take();
            let stderr = child.stderr.take();

            {
                if let Ok(mut guard) = child_slot.lock() {
                    if cancelled.load(Ordering::SeqCst) {
                        kill_process_tree(&mut child);
                        let _ = child.wait();
                        drop(temp_dir_guard);
                        let _ = tx.send(DownloadEvent::Finished {
                            success: false,
                            message: "Descarga cancelada.".to_string(),
                        });
                        return;
                    }
                    *guard = Some(child);
                }
            }

            // Read stderr in a helper thread so pipes never deadlock
            let tx_err = tx.clone();
            let err_thread = std::thread::spawn(move || -> VecDeque<String> {
                let mut lines = VecDeque::new();
                if let Some(stderr) = stderr {
                    for_each_line_lossy(stderr, |line| {
                        let trimmed = line.trim();
                        if !trimmed.is_empty() {
                            if let Some((current, total)) = parse_playlist_item_line(trimmed) {
                                let _ = tx_err.send(DownloadEvent::PlaylistProgress {
                                    current,
                                    total,
                                });
                            }
                            if let Some(stage) = parse_download_stage(trimmed, is_audio_only) {
                                let _ = tx_err.send(DownloadEvent::Stage(stage));
                            }
                            let s = redact_sensitive_text(trimmed);
                            let _ = tx_err.send(DownloadEvent::Log(s.clone()));
                            push_bounded_log(&mut lines, s);
                        }
                    });
                }
                lines
            });

            let mut collected_logs_queue = VecDeque::new();
            let mut detected_twitter_gif = false;
            let mut deferred_gif_files: Vec<PathBuf> = Vec::new();
            if let Some(stdout) = stdout {
                for_each_line_lossy(stdout, |line| {
                    if let Some(is_gif) = parse_media_url_is_twitter_gif(line) {
                        detected_twitter_gif = is_gif;
                    } else if let Some(title) = parse_item_title_line(line) {
                        let _ = tx.send(DownloadEvent::PlaylistItemTitle(title));
                    } else if let Some(saved_path) = parse_saved_file_line(line) {
                        profiler.enter(DownloadPhase::Save);
                        if detected_twitter_gif {
                            deferred_gif_files.push(saved_path);
                        } else {
                            let _ = tx.send(DownloadEvent::FileSaved(saved_path));
                        }
                        detected_twitter_gif = false;
                    } else if let Some((percent, speed, eta, total)) = parse_progress_line(line) {
                        profiler.enter(DownloadPhase::Download);
                        let _ = tx.send(DownloadEvent::Progress {
                            percent,
                            speed,
                            eta,
                            total,
                        });
                    } else {
                        let trimmed = line.trim();
                        if !trimmed.is_empty() {
                            if let Some((current, total)) = parse_playlist_item_line(trimmed) {
                                let _ = tx.send(DownloadEvent::PlaylistProgress {
                                    current,
                                    total,
                                });
                            }
                            if let Some(stage) = parse_download_stage(trimmed, is_audio_only) {
                                profiler.enter_stage(&stage);
                                let _ = tx.send(DownloadEvent::Stage(stage));
                            }
                            let s = redact_sensitive_text(trimmed);
                            let _ = tx.send(DownloadEvent::Log(s.clone()));
                            push_bounded_log(&mut collected_logs_queue, s);
                        }
                    }
                });
            }

            if let Ok(err_lines) = err_thread.join() {
                for line in err_lines {
                    push_bounded_log(&mut collected_logs_queue, line);
                }
            }
            let collected_logs: Vec<String> = collected_logs_queue.into_iter().collect();

            let exit_status = child_slot
                .lock()
                .ok()
                .and_then(|mut guard| guard.take())
                .and_then(|mut c| c.wait().ok());

            if cancelled.load(Ordering::SeqCst) {
                for saved_path in deferred_gif_files {
                    let _ = std::fs::remove_file(&saved_path);
                }
                drop(temp_dir_guard);
                let _ = tx.send(DownloadEvent::Finished {
                    success: false,
                    message: "Descarga cancelada.".to_string(),
                });
                return;
            }

            match exit_status {
                Some(status) if status.success() => {
                    for (idx, saved_path) in deferred_gif_files.iter().enumerate() {
                        if cancelled.load(Ordering::SeqCst) {
                            for leftover in &deferred_gif_files[idx..] {
                                let _ = std::fs::remove_file(leftover);
                            }
                            drop(temp_dir_guard);
                            let _ = tx.send(DownloadEvent::Finished {
                                success: false,
                                message: "Descarga cancelada.".to_string(),
                            });
                            return;
                        }
                        let already_gif = is_gif_path(saved_path);
                        let final_path = if already_gif {
                            saved_path.clone()
                        } else {
                            profiler.enter(DownloadPhase::PostProcess);
                            let _ = tx.send(DownloadEvent::Stage(DownloadStage::new(
                                "Convirtiendo a GIF",
                                "Generando animación GIF...",
                                false,
                            )));
                            let _ = tx.send(DownloadEvent::Log(
                                "GIF de Twitter detectado: convirtiendo automáticamente a .gif..."
                                    .to_string(),
                            ));
                            match convert_video_to_gif(
                                &runtime.ffmpeg_path,
                                saved_path,
                                &child_slot,
                                &cancelled,
                            ) {
                                Ok(Some(gif_path)) => gif_path,
                                Ok(None) => {
                                    for leftover in &deferred_gif_files[idx..] {
                                        let _ = std::fs::remove_file(leftover);
                                    }
                                    drop(temp_dir_guard);
                                    let _ = tx.send(DownloadEvent::Finished {
                                        success: false,
                                        message: "Descarga cancelada.".to_string(),
                                    });
                                    return;
                                }
                                Err(err) => {
                                    let _ = tx.send(DownloadEvent::Log(format!(
                                        "Aviso: no se pudo convertir a GIF ({err}), se conserva el archivo original."
                                    )));
                                    saved_path.clone()
                                }
                            }
                        };
                        profiler.enter(DownloadPhase::Save);
                        let _ = tx.send(DownloadEvent::FileSaved(final_path));
                    }
                    drop(temp_dir_guard);
                    let _ = tx.send(DownloadEvent::Log(profiler.format_summary()));
                    let _ = tx.send(DownloadEvent::Finished {
                        success: true,
                        message: "¡Descarga completada!".to_string(),
                    });
                    return;
                }
                Some(status) => {
                    if attempt == 0 && should_retry_youtube_403(platform, &collected_logs) {
                        profiler.enter(DownloadPhase::Retry);
                        let _ = tx.send(DownloadEvent::Stage(DownloadStage::new(
                            "Reintentando descarga",
                            "YouTube rechazó el stream directo, probando formato HLS alternativo...",
                            false,
                        )));
                        let _ = tx.send(DownloadEvent::Log(
                            "YouTube devolvió HTTP 403; reintentando automáticamente con formato HLS alternativo..."
                                .to_string(),
                        ));
                        if let Some(tmp_path) = temp_dir_path {
                            let _ = clear_partial_retry_artifacts(tmp_path);
                        }
                        for _ in 0..8 {
                            if cancelled.load(Ordering::SeqCst) {
                                drop(temp_dir_guard);
                                let _ = tx.send(DownloadEvent::Finished {
                                    success: false,
                                    message: "Descarga cancelada.".to_string(),
                                });
                                return;
                            }
                            std::thread::sleep(std::time::Duration::from_millis(100));
                        }
                        current_args = match build_ytdlp_args_inner(
                            &url,
                            &effective_config,
                            &runtime.ffmpeg_dir,
                            runtime.qjs_path.as_deref(),
                            temp_dir_path,
                            None,
                            true,
                        ) {
                            Ok(mut a) => {
                                insert_ytdlp_flag_before_url(&mut a, "--no-cache-dir");
                                a
                            }
                            Err(err) => {
                                drop(temp_dir_guard);
                                let _ = tx.send(DownloadEvent::Finished {
                                    success: false,
                                    message: err.to_string(),
                                });
                                return;
                            }
                        };
                        profiler.enter(DownloadPhase::Metadata);
                        continue;
                    }
                    if attempt == 0
                        && let Some((stripped_url, media_index)) =
                            should_retry_twitter_media_index(platform, &url, &collected_logs)
                    {
                        profiler.enter(DownloadPhase::Retry);
                        let _ = tx.send(DownloadEvent::Stage(DownloadStage::new(
                            "Reintentando descarga",
                            format!("Obteniendo el archivo #{media_index} de la publicación..."),
                            false,
                        )));
                        let _ = tx.send(DownloadEvent::Log(format!(
                            "Reintentando publicación múltiple de Twitter seleccionando el elemento #{media_index}..."
                        )));
                        if let Some(tmp_path) = temp_dir_path {
                            let _ = clear_partial_retry_artifacts(tmp_path);
                        }
                        current_args = match build_ytdlp_args_inner(
                            &stripped_url,
                            &effective_config,
                            &runtime.ffmpeg_dir,
                            runtime.qjs_path.as_deref(),
                            temp_dir_path,
                            Some(media_index),
                            false,
                        ) {
                            Ok(a) => a,
                            Err(err) => {
                                drop(temp_dir_guard);
                                let _ = tx.send(DownloadEvent::Finished {
                                    success: false,
                                    message: err.to_string(),
                                });
                                return;
                            }
                        };
                        profiler.enter(DownloadPhase::Metadata);
                        continue;
                    }
                    drop(temp_dir_guard);
                    let _ = tx.send(DownloadEvent::Log(profiler.format_summary()));
                    let attempt_preview = format_redacted_command_os("yt-dlp", &current_args);
                    let msg = if cancelled.load(Ordering::SeqCst) {
                        "Descarga cancelada.".to_string()
                    } else if status.code().is_some() {
                        write_error_log(&target_dir, &url, &attempt_preview, &collected_logs);
                        classify_download_error(&collected_logs)
                    } else {
                        let mut crash_logs = collected_logs;
                        crash_logs.push(format!(
                            "Proceso yt-dlp terminado inesperadamente sin código de salida ({status})."
                        ));
                        write_error_log(&target_dir, &url, &attempt_preview, &crash_logs);
                        "El proceso de descarga se cerró inesperadamente. Abrí el registro para ver el detalle."
                            .to_string()
                    };
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: msg,
                    });
                    return;
                }
                None => {
                    drop(temp_dir_guard);
                    let msg = if cancelled.load(Ordering::SeqCst) {
                        "Descarga cancelada.".to_string()
                    } else {
                        "El proceso de descarga se cerró inesperadamente.".to_string()
                    };
                    let _ = tx.send(DownloadEvent::Finished {
                        success: false,
                        message: msg,
                    });
                    return;
                }
            }
        }
    });

    cancel_handle
}

/// Returns true if the URL is a dedicated YouTube / YouTube Music playlist URL
/// (e.g. `youtube.com/playlist?list=...`, `music.youtube.com/playlist?list=...`, or `music.youtube.com/browse/VL...`),
/// as opposed to a single video URL that merely carries a `&list=...` parameter.
pub fn is_dedicated_youtube_playlist_url(raw_url: &str) -> bool {
    if DetectedPlatform::detect(raw_url) != DetectedPlatform::YouTube {
        return false;
    }
    let Some(parsed) = parse_url_with_default_scheme(raw_url) else {
        return false;
    };
    let path = parsed.path().trim_end_matches('/');
    if path.eq_ignore_ascii_case("/playlist") {
        let has_list = parsed
            .query_pairs()
            .any(|(k, v)| k.eq_ignore_ascii_case("list") && !v.trim().is_empty());
        let has_video = parsed
            .query_pairs()
            .any(|(k, v)| k.eq_ignore_ascii_case("v") && !v.trim().is_empty());
        return has_list && !has_video;
    }
    if path.starts_with("/browse/VL") || path.starts_with("/browse/OLAK") {
        return true;
    }
    false
}

/// Returns true if a YouTube URL references a playlist or multi-video collection
/// (either a dedicated playlist URL, a watch/short link with `list=...`, or a channel/album path).
pub fn has_youtube_playlist_hint(raw_url: &str) -> bool {
    if DetectedPlatform::detect(raw_url) != DetectedPlatform::YouTube {
        return false;
    }
    if is_dedicated_youtube_playlist_url(raw_url) {
        return true;
    }
    let Some(parsed) = parse_url_with_default_scheme(raw_url) else {
        return false;
    };
    if parsed
        .query_pairs()
        .any(|(k, v)| k.eq_ignore_ascii_case("list") && !v.trim().is_empty())
    {
        return true;
    }
    let path = parsed.path();
    path.starts_with("/@")
        || path.starts_with("/channel/")
        || path.starts_with("/c/")
        || path.starts_with("/user/")
        || path.starts_with("/browse/")
}

/// Decides whether a submitted URL should be expanded into individual parallel queue items
/// via `yt-dlp --flat-playlist` before downloading.
pub fn should_expand_playlist_url(raw_url: &str, download_youtube_playlist: bool) -> bool {
    if DetectedPlatform::detect(raw_url) != DetectedPlatform::YouTube {
        return false;
    }
    is_dedicated_youtube_playlist_url(raw_url)
        || (download_youtube_playlist && has_youtube_playlist_hint(raw_url))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlaylistEntry {
    pub url: String,
    pub title: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ResolvedPlaylist {
    pub playlist_title: Option<String>,
    pub entries: Vec<PlaylistEntry>,
}

#[derive(Debug, Clone)]
pub enum PlaylistExpansionEvent {
    Progress {
        found: usize,
        playlist_title: Option<String>,
    },
    Log(String),
    Finished(Result<ResolvedPlaylist, String>),
}

fn is_music_youtube_url(raw_url: &str) -> bool {
    parse_url_with_default_scheme(raw_url)
        .and_then(|u| u.host_str().map(|h| h.eq_ignore_ascii_case("music.youtube.com")))
        .unwrap_or(false)
}

fn is_unavailable_playlist_title(title: &str) -> bool {
    let lower = title.trim().to_ascii_lowercase();
    matches!(
        lower.as_str(),
        "[private video]" | "[deleted video]" | "[unavailable video]"
    )
}

/// Parses one NDJSON line emitted by `yt-dlp --flat-playlist --dump-json`.
/// Returns `(entry, optional_playlist_title)` or `None` for non-entry / unavailable items.
pub fn parse_flat_playlist_entry_json(
    line: &str,
    source_url: &str,
) -> Option<(PlaylistEntry, Option<String>)> {
    let trimmed = line.trim();
    if !trimmed.starts_with('{') {
        return None;
    }
    let val: serde_json::Value = serde_json::from_str(trimmed).ok()?;

    let title = val
        .get("title")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    if let Some(ref t) = title
        && is_unavailable_playlist_title(t)
    {
        return None;
    }

    let id = val
        .get("id")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let http_candidate = val
        .get("webpage_url")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|u| u.starts_with("http://") || u.starts_with("https://"))
        .or_else(|| {
            val.get("url")
                .and_then(|v| v.as_str())
                .map(str::trim)
                .filter(|u| u.starts_with("http://") || u.starts_with("https://"))
        });

    let music_source = is_music_youtube_url(source_url);
    let raw_entry_url = if music_source {
        if let Some(vid) = id {
            let candidate_is_yt = http_candidate
                .is_none_or(|c| DetectedPlatform::detect(c) == DetectedPlatform::YouTube);
            if candidate_is_yt {
                format!("https://music.youtube.com/watch?v={vid}")
            } else {
                http_candidate.unwrap().to_string()
            }
        } else {
            http_candidate?.to_string()
        }
    } else if let Some(candidate) = http_candidate {
        candidate.to_string()
    } else if let Some(vid) = id {
        format!("https://www.youtube.com/watch?v={vid}")
    } else {
        return None;
    };

    let normalized_entry_url = normalize_url(&raw_entry_url).ok()?;
    let playlist_title = val
        .get("playlist_title")
        .or_else(|| val.get("playlist"))
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);

    Some((
        PlaylistEntry {
            url: normalized_entry_url,
            title,
        },
        playlist_title,
    ))
}

/// Builds yt-dlp CLI arguments for fast flat-playlist metadata extraction.
pub fn build_playlist_probe_args(
    url: &str,
    config: &DownloadConfig,
    qjs_path: Option<&Path>,
) -> Result<Vec<OsString>> {
    if url.trim().is_empty() || url.chars().any(char::is_control) {
        bail!("La URL proporcionada no es válida.");
    }
    let cookies_file = validate_cookies_file(&config.cookies_file)?;

    let mut args: Vec<OsString> = vec![
        OsString::from("--flat-playlist"),
        OsString::from("--dump-json"),
        OsString::from("--yes-playlist"),
        OsString::from("--no-warnings"),
        OsString::from("--ignore-errors"),
        OsString::from("--socket-timeout"),
        OsString::from("20"),
    ];

    if let Some(qjs) = qjs_path {
        args.push(OsString::from("--no-js-runtimes"));
        args.push(OsString::from("--js-runtimes"));
        args.push(prefix_os_str("quickjs:", qjs.as_os_str()));
    }

    if let Some(cookies_file) = cookies_file {
        args.push(OsString::from("--cookies"));
        args.push(OsString::from(cookies_file));
    } else if let Some(browser_arg) =
        crate::cookies::resolve_cookies_browser_arg(config.cookies_browser)
    {
        args.push(OsString::from("--cookies-from-browser"));
        args.push(OsString::from(browser_arg));
    }

    args.push(OsString::from("--"));
    args.push(OsString::from(url));
    Ok(args)
}

/// Resolves a playlist URL into individual entries via `yt-dlp --flat-playlist --dump-json`
/// in a background thread, streaming progress and returning a `CancelHandle`.
pub fn start_playlist_expansion(
    runtime: BundledRuntime,
    raw_url: String,
    config: DownloadConfig,
    tx: Sender<PlaylistExpansionEvent>,
) -> CancelHandle {
    let cancel_handle = CancelHandle::new();
    let child_slot = Arc::clone(&cancel_handle.child);
    let cancelled = Arc::clone(&cancel_handle.cancelled);

    std::thread::spawn(move || {
        let url = match normalize_url(&raw_url) {
            Ok(u) => u,
            Err(err) => {
                let _ = tx.send(PlaylistExpansionEvent::Finished(Err(err.to_string())));
                return;
            }
        };

        let args = match build_playlist_probe_args(&url, &config, runtime.qjs_path.as_deref()) {
            Ok(a) => a,
            Err(err) => {
                let _ = tx.send(PlaylistExpansionEvent::Finished(Err(err.to_string())));
                return;
            }
        };

        let preview = format_redacted_command_os("yt-dlp", &args);
        let _ = tx.send(PlaylistExpansionEvent::Log(format!("$ {preview}")));

        if cancelled.load(Ordering::SeqCst) {
            let _ = tx.send(PlaylistExpansionEvent::Finished(Err(
                "Descarga cancelada.".to_string(),
            )));
            return;
        }

        #[cfg(windows)]
        let _pyinstaller_tmp = DownloadTempDir::create_pyinstaller_temp();

        let mut cmd = ytdlp_command(&runtime.ytdlp_path);
        configure_process_group(&mut cmd);
        #[cfg(windows)]
        if let Some(ref py_tmp) = _pyinstaller_tmp {
            cmd.env("TEMP", py_tmp.path()).env("TMP", py_tmp.path());
        }
        cmd.args(&args)
            .env("PYTHONUNBUFFERED", "1")
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        let mut child = match cmd.spawn() {
            Ok(c) => c,
            Err(err) => {
                let _ = tx.send(PlaylistExpansionEvent::Finished(Err(format!(
                    "No se pudo ejecutar yt-dlp empaquetado: {err}"
                ))));
                return;
            }
        };

        let stdout = child.stdout.take();
        let stderr = child.stderr.take();

        {
            if let Ok(mut guard) = child_slot.lock() {
                if cancelled.load(Ordering::SeqCst) {
                    kill_process_tree(&mut child);
                    let _ = child.wait();
                    let _ = tx.send(PlaylistExpansionEvent::Finished(Err(
                        "Descarga cancelada.".to_string(),
                    )));
                    return;
                }
                *guard = Some(child);
            }
        }

        let tx_err = tx.clone();
        let err_thread = std::thread::spawn(move || -> VecDeque<String> {
            let mut lines = VecDeque::new();
            if let Some(stderr) = stderr {
                for_each_line_lossy(stderr, |line| {
                    let trimmed = line.trim();
                    if !trimmed.is_empty() {
                        let s = redact_sensitive_text(trimmed);
                        let _ = tx_err.send(PlaylistExpansionEvent::Log(s.clone()));
                        push_bounded_log(&mut lines, s);
                    }
                });
            }
            lines
        });

        let mut entries = Vec::new();
        let mut seen_urls = std::collections::HashSet::new();
        let mut playlist_title: Option<String> = None;
        let mut collected_logs = VecDeque::new();

        if let Some(stdout) = stdout {
            for_each_line_lossy(stdout, |line| {
                if let Some((entry, pl_title)) = parse_flat_playlist_entry_json(line, &url) {
                    if playlist_title.is_none() && pl_title.is_some() {
                        playlist_title = pl_title;
                    }
                    if seen_urls.insert(entry.url.clone()) {
                        entries.push(entry);
                        let count = entries.len();
                        if count == 1 || count % 5 == 0 {
                            let _ = tx.send(PlaylistExpansionEvent::Progress {
                                found: count,
                                playlist_title: playlist_title.clone(),
                            });
                        }
                    }
                } else {
                    let trimmed = line.trim();
                    if !trimmed.is_empty() && !trimmed.starts_with('{') {
                        let s = redact_sensitive_text(trimmed);
                        let _ = tx.send(PlaylistExpansionEvent::Log(s.clone()));
                        push_bounded_log(&mut collected_logs, s);
                    }
                }
            });
        }

        if let Ok(err_lines) = err_thread.join() {
            for line in err_lines {
                push_bounded_log(&mut collected_logs, line);
            }
        }

        let exit_status = child_slot
            .lock()
            .ok()
            .and_then(|mut guard| guard.take())
            .and_then(|mut c| c.wait().ok());

        if cancelled.load(Ordering::SeqCst) {
            let _ = tx.send(PlaylistExpansionEvent::Finished(Err(
                "Descarga cancelada.".to_string(),
            )));
            return;
        }

        if !entries.is_empty() {
            let _ = tx.send(PlaylistExpansionEvent::Finished(Ok(ResolvedPlaylist {
                playlist_title,
                entries,
            })));
            return;
        }

        let logs_vec: Vec<String> = collected_logs.into_iter().collect();
        let err_msg = match exit_status {
            Some(status) if !status.success() && !logs_vec.is_empty() => {
                classify_download_error(&logs_vec)
            }
            _ => "No se encontraron elementos disponibles en esta playlist.".to_string(),
        };
        let _ = tx.send(PlaylistExpansionEvent::Finished(Err(err_msg)));
    });

    cancel_handle
}

const YTDLP_LATEST_RELEASE_API: &str =
    "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest";

/// Parses a dot-separated numeric yt-dlp version string (e.g. `2026.03.13` or `2026.03.13.1`).
pub fn parse_ytdlp_version(raw: &str) -> Option<Vec<u32>> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let without_v = trimmed
        .strip_prefix('v')
        .or_else(|| trimmed.strip_prefix('V'))
        .unwrap_or(trimmed);

    let mut segments = Vec::new();
    for part in without_v.split('.') {
        if part.is_empty() || !part.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        segments.push(part.parse::<u32>().ok()?);
    }

    if segments.len() < 2 {
        return None;
    }
    Some(segments)
}

/// Returns true when `remote` yt-dlp version is strictly newer than `current`.
pub fn is_newer_ytdlp_version(current: &str, remote: &str) -> bool {
    let (Some(cur), Some(rem)) = (parse_ytdlp_version(current), parse_ytdlp_version(remote)) else {
        return false;
    };
    let len = cur.len().max(rem.len());
    for i in 0..len {
        let c = cur.get(i).copied().unwrap_or(0);
        let r = rem.get(i).copied().unwrap_or(0);
        if r != c {
            return r > c;
        }
    }
    false
}

/// Queries the version string of a specific `yt-dlp` executable locally.
pub(crate) fn query_ytdlp_version_at(ytdlp_path: &Path) -> Option<String> {
    ytdlp_command(ytdlp_path)
        .arg("--version")
        .stdin(Stdio::null())
        .output()
        .ok()
        .filter(|o| o.status.success())
        .and_then(|o| {
            let s = String::from_utf8_lossy(&o.stdout).trim().to_string();
            (!s.is_empty()).then_some(s)
        })
}

/// Queries the bundled yt-dlp version string (runs completely locally).
pub fn query_bundled_version(runtime: &BundledRuntime) -> String {
    query_ytdlp_version_at(&runtime.ytdlp_path).unwrap_or_else(|| "desconocida".to_string())
}

/// Lightweight, read-only startup check for whether a newer yt-dlp release exists on GitHub.
/// Never modifies any binary, and silently returns `None` on any error.
pub fn check_ytdlp_update_available(runtime: &BundledRuntime) -> Option<String> {
    let current = query_bundled_version(runtime);
    let latest = crate::updater::fetch_latest_github_tag(YTDLP_LATEST_RELEASE_API)?;
    if is_newer_ytdlp_version(&current, &latest) {
        Some(latest)
    } else {
        None
    }
}

#[derive(Debug, Clone)]
pub enum UpdateEvent {
    Started,
    Log(String),
    Finished {
        success: bool,
        message: String,
        app_restart_required: bool,
        manual_release_url: Option<String>,
    },
}

const YTDLP_SELF_UPDATE_TIMEOUT: Duration = Duration::from_secs(120);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ChildWaitOutcome {
    Exited(std::process::ExitStatus),
    TimedOut,
    Cancelled,
}

fn try_take_exited_child(
    child_slot: &Arc<Mutex<Option<Child>>>,
) -> std::result::Result<Option<std::process::ExitStatus>, ()> {
    let Ok(mut guard) = child_slot.lock() else {
        return Err(());
    };
    let Some(child) = guard.as_mut() else {
        return Err(());
    };
    match child.try_wait() {
        Ok(Some(status)) => {
            let _ = guard.take();
            Ok(Some(status))
        }
        Ok(None) => Ok(None),
        Err(_) => {
            let _ = guard.take();
            Err(())
        }
    }
}

fn terminate_and_reap_child_slot(child_slot: &Arc<Mutex<Option<Child>>>) {
    #[cfg(unix)]
    {
        const SIGKILL: i32 = 9;
        let mut target_pgid: Option<i32> = None;
        let has_child = if let Ok(mut guard) = child_slot.lock()
            && let Some(child) = guard.as_mut()
        {
            target_pgid = child_own_pgid(child);
            terminate_process_tree(child);
            true
        } else {
            false
        };

        if !has_child {
            return;
        }

        for _ in 0..14 {
            let mut parent_exited = true;
            if let Ok(mut guard) = child_slot.lock()
                && let Some(child) = guard.as_mut()
            {
                parent_exited = matches!(child.try_wait(), Ok(Some(_)));
            }
            let group_alive = target_pgid.is_some_and(process_group_is_alive);
            if parent_exited && !group_alive {
                if let Ok(mut guard) = child_slot.lock() {
                    let _ = guard.take();
                }
                return;
            }
            std::thread::sleep(Duration::from_millis(25));
        }

        let taken = child_slot.lock().ok().and_then(|mut guard| guard.take());
        if let Some(mut child) = taken {
            kill_process_tree(&mut child);
            let _ = child.wait();
        }
        if let Some(pgid) = target_pgid
            && process_group_is_alive(pgid)
        {
            // SAFETY: `pgid` was verified via `child_own_pgid` to be the child's
            // dedicated process group, never the parent app's group.
            unsafe {
                let _ = kill(-pgid, SIGKILL);
            }
        }
    }

    #[cfg(not(unix))]
    {
        let taken = child_slot.lock().ok().and_then(|mut guard| guard.take());
        if let Some(mut child) = taken
            && !matches!(child.try_wait(), Ok(Some(_)))
        {
            kill_process_tree(&mut child);
            let _ = child.wait();
        }
    }
}

fn wait_child_with_timeout_and_cancel(
    cancel_handle: &CancelHandle,
    timeout: Duration,
) -> ChildWaitOutcome {
    let deadline = Instant::now() + timeout;
    loop {
        if cancel_handle.is_cancelled() {
            terminate_and_reap_child_slot(&cancel_handle.child);
            return ChildWaitOutcome::Cancelled;
        }

        match try_take_exited_child(&cancel_handle.child) {
            Ok(Some(status)) => {
                if cancel_handle.is_cancelled() {
                    return ChildWaitOutcome::Cancelled;
                }
                return ChildWaitOutcome::Exited(status);
            }
            Ok(None) => {}
            Err(()) => {
                return if cancel_handle.is_cancelled() {
                    ChildWaitOutcome::Cancelled
                } else {
                    ChildWaitOutcome::TimedOut
                };
            }
        }

        let now = Instant::now();
        if now >= deadline {
            terminate_and_reap_child_slot(&cancel_handle.child);
            return ChildWaitOutcome::TimedOut;
        }

        let remaining = deadline.saturating_duration_since(now);
        std::thread::sleep(remaining.min(Duration::from_millis(25)));
    }
}

fn run_command_with_timeout_and_cancel(
    mut cmd: Command,
    cancel_handle: &CancelHandle,
    timeout: Duration,
    on_line: impl Fn(&str) + Send + Sync + 'static,
) -> std::io::Result<(ChildWaitOutcome, Vec<String>)> {
    if cancel_handle.is_cancelled() {
        return Ok((ChildWaitOutcome::Cancelled, Vec::new()));
    }

    configure_process_group(&mut cmd);
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    let mut child = cmd.spawn()?;
    let stdout = child.stdout.take();
    let stderr = child.stderr.take();

    {
        if let Ok(mut guard) = cancel_handle.child.lock() {
            if cancel_handle.is_cancelled() {
                kill_process_tree(&mut child);
                let _ = child.wait();
                return Ok((ChildWaitOutcome::Cancelled, Vec::new()));
            }
            *guard = Some(child);
        }
    }

    let on_line = Arc::new(on_line);
    let on_stdout = on_line.clone();
    let out_thread = std::thread::spawn(move || -> VecDeque<String> {
        let mut lines = VecDeque::new();
        if let Some(stdout) = stdout {
            for_each_line_lossy(stdout, |line| {
                let trimmed = line.trim();
                if !trimmed.is_empty() {
                    let s = redact_sensitive_text(trimmed);
                    on_stdout(&s);
                    push_bounded_log(&mut lines, s);
                }
            });
        }
        lines
    });

    let on_stderr = on_line;
    let err_thread = std::thread::spawn(move || -> VecDeque<String> {
        let mut lines = VecDeque::new();
        if let Some(stderr) = stderr {
            for_each_line_lossy(stderr, |line| {
                let trimmed = line.trim();
                if !trimmed.is_empty() {
                    let s = redact_sensitive_text(trimmed);
                    on_stderr(&s);
                    push_bounded_log(&mut lines, s);
                }
            });
        }
        lines
    });

    let outcome = wait_child_with_timeout_and_cancel(cancel_handle, timeout);

    let mut collected_queue = out_thread.join().unwrap_or_default();
    if let Ok(err_lines) = err_thread.join() {
        for line in err_lines {
            push_bounded_log(&mut collected_queue, line);
        }
    }
    let collected: Vec<String> = collected_queue.into_iter().collect();

    Ok((outcome, collected))
}

enum YtdlpUpdateOutcome {
    UpToDate,
    Updated(Option<String>),
    Cancelled,
    Failed(String),
}

fn run_ytdlp_self_update_with_timeout(
    runtime: &BundledRuntime,
    tx: &Sender<UpdateEvent>,
    cancel_handle: &CancelHandle,
    timeout: Duration,
) -> YtdlpUpdateOutcome {
    runtime.cleanup_stale_old_binary();

    let mut cmd = ytdlp_command(&runtime.ytdlp_path);
    cmd.arg("-U");

    let tx_log = tx.clone();
    let (wait_outcome, collected) = match run_command_with_timeout_and_cancel(
        cmd,
        cancel_handle,
        timeout,
        move |line| {
            let _ = tx_log.send(UpdateEvent::Log(line.to_string()));
        },
    ) {
        Ok(res) => res,
        Err(err) => {
            let _ = tx.send(UpdateEvent::Log(format!("Error al ejecutar yt-dlp -U: {err}")));
            return YtdlpUpdateOutcome::Failed(format!(
                "No se pudo ejecutar yt-dlp para actualizar: {err}"
            ));
        }
    };

    match wait_outcome {
        ChildWaitOutcome::Cancelled => {
            let _ = tx.send(UpdateEvent::Log(
                "Actualización de yt-dlp cancelada.".to_string(),
            ));
            YtdlpUpdateOutcome::Cancelled
        }
        ChildWaitOutcome::TimedOut => {
            let _ = tx.send(UpdateEvent::Log(
                "La actualización de yt-dlp superó el tiempo límite.".to_string(),
            ));
            YtdlpUpdateOutcome::Failed(
                "La actualización de yt-dlp superó el tiempo límite.".to_string(),
            )
        }
        ChildWaitOutcome::Exited(status) => {
            let combined_lower = collected.join("\n").to_ascii_lowercase();
            if status.success() {
                runtime.cleanup_stale_old_binary();
                let ver = query_bundled_version(runtime);
                if combined_lower.contains("is up to date") {
                    YtdlpUpdateOutcome::UpToDate
                } else if ver != "desconocida" {
                    YtdlpUpdateOutcome::Updated(Some(ver))
                } else {
                    YtdlpUpdateOutcome::Updated(None)
                }
            } else if combined_lower.contains("permission denied")
                || combined_lower.contains("access is denied")
                || combined_lower.contains("acceso denegado")
                || combined_lower.contains("errno 13")
                || combined_lower.contains("winerror 5")
            {
                YtdlpUpdateOutcome::Failed(
                    "No se pudo actualizar por falta de permisos en la carpeta del ejecutable. \
                     Verificá los permisos de escritura o ejecutá la app desde una carpeta de usuario."
                        .to_string(),
                )
            } else {
                YtdlpUpdateOutcome::Failed(
                    "No se pudo actualizar el motor. Abrí el registro para ver el detalle."
                        .to_string(),
                )
            }
        }
    }
}

fn run_ytdlp_self_update(
    runtime: &BundledRuntime,
    tx: &Sender<UpdateEvent>,
    cancel_handle: &CancelHandle,
) -> YtdlpUpdateOutcome {
    run_ytdlp_self_update_with_timeout(runtime, tx, cancel_handle, YTDLP_SELF_UPDATE_TIMEOUT)
}

/// Runs `yt-dlp -U` and checks GitHub Releases for app updates in a background thread,
/// streaming progress logs and the combined final status to `tx`.
pub fn start_update(runtime: BundledRuntime, tx: Sender<UpdateEvent>) -> CancelHandle {
    let cancel_handle = CancelHandle::new();
    let worker_cancel = cancel_handle.clone();

    std::thread::spawn(move || {
        let _ = tx.send(UpdateEvent::Started);

        let ytdlp_outcome = run_ytdlp_self_update(&runtime, &tx, &worker_cancel);
        if matches!(ytdlp_outcome, YtdlpUpdateOutcome::Cancelled) || worker_cancel.is_cancelled() {
            let _ = tx.send(UpdateEvent::Finished {
                success: false,
                message: "Actualización de yt-dlp cancelada.".to_string(),
                app_restart_required: false,
                manual_release_url: None,
            });
            return;
        }

        let app_outcome = crate::updater::check_and_apply_app_update(&mut |line| {
            let _ = tx.send(UpdateEvent::Log(line));
        });

        if worker_cancel.is_cancelled() {
            let _ = tx.send(UpdateEvent::Finished {
                success: false,
                message: "Actualización de yt-dlp cancelada.".to_string(),
                app_restart_required: false,
                manual_release_url: None,
            });
            return;
        }

        let (success, message, app_restart_required, manual_release_url) = match app_outcome {
            Ok(crate::updater::AppUpdateOutcome::Updated { version }) => {
                let msg = match ytdlp_outcome {
                    YtdlpUpdateOutcome::Updated(Some(ver)) => format!(
                        "App actualizada a {version} y motor actualizado ({ver}). Reiniciá para aplicar los cambios."
                    ),
                    YtdlpUpdateOutcome::Updated(None) => format!(
                        "App actualizada a {version} y motor actualizado. Reiniciá para aplicar los cambios."
                    ),
                    YtdlpUpdateOutcome::UpToDate => format!(
                        "App actualizada a {version}. Reiniciá para aplicar los cambios."
                    ),
                    YtdlpUpdateOutcome::Cancelled | YtdlpUpdateOutcome::Failed(_) => format!(
                        "App actualizada a {version}, pero el motor no se pudo actualizar. Reiniciá para aplicar los cambios."
                    ),
                };
                (true, msg, true, None)
            }
            Ok(crate::updater::AppUpdateOutcome::ManualDownloadNeeded { url, reason }) => {
                let (ok, msg) = match ytdlp_outcome {
                    YtdlpUpdateOutcome::Updated(Some(ver)) => {
                        (true, format!("Motor actualizado ({ver}). {reason}"))
                    }
                    YtdlpUpdateOutcome::Updated(None) => {
                        (true, format!("Motor actualizado. {reason}"))
                    }
                    YtdlpUpdateOutcome::UpToDate => (true, reason),
                    YtdlpUpdateOutcome::Cancelled | YtdlpUpdateOutcome::Failed(_) => {
                        (false, format!("No se pudo actualizar el motor. {reason}"))
                    }
                };
                (ok, msg, false, Some(url))
            }
            Ok(crate::updater::AppUpdateOutcome::UpToDate) => match ytdlp_outcome {
                YtdlpUpdateOutcome::UpToDate => (
                    true,
                    "Ya tenés la última versión de la app y del motor.".to_string(),
                    false,
                    None,
                ),
                YtdlpUpdateOutcome::Updated(Some(ver)) => (
                    true,
                    format!("Motor actualizado ({ver}) y app al día."),
                    false,
                    None,
                ),
                YtdlpUpdateOutcome::Updated(None) => (
                    true,
                    "Motor actualizado y app al día.".to_string(),
                    false,
                    None,
                ),
                YtdlpUpdateOutcome::Cancelled => (
                    false,
                    "Actualización de yt-dlp cancelada.".to_string(),
                    false,
                    None,
                ),
                YtdlpUpdateOutcome::Failed(err_msg) => (false, err_msg, false, None),
            },
            Err(app_err) => {
                let _ = tx.send(UpdateEvent::Log(format!(
                    "Error al buscar actualización de la app: {app_err:#}"
                )));
                let msg = match ytdlp_outcome {
                    YtdlpUpdateOutcome::Updated(Some(ver)) => format!(
                        "Motor actualizado ({ver}), pero no se pudo comprobar la versión de la app. Abrí el registro para ver el detalle."
                    ),
                    YtdlpUpdateOutcome::Updated(None) => {
                        "Motor actualizado, pero no se pudo comprobar la versión de la app. Abrí el registro para ver el detalle."
                            .to_string()
                    }
                    YtdlpUpdateOutcome::UpToDate => {
                        "El motor está al día, pero no se pudo comprobar la versión de la app. Abrí el registro para ver el detalle."
                            .to_string()
                    }
                    YtdlpUpdateOutcome::Cancelled => {
                        "Actualización de yt-dlp cancelada.".to_string()
                    }
                    YtdlpUpdateOutcome::Failed(err_msg) => err_msg,
                };
                (false, msg, false, None)
            }
        };

        let _ = tx.send(UpdateEvent::Finished {
            success,
            message,
            app_restart_required,
            manual_release_url,
        });
    });

    cancel_handle
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    #[test]
    fn detects_supported_platforms_automatically() {
        assert_eq!(
            DetectedPlatform::detect("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
            DetectedPlatform::YouTube
        );
        assert_eq!(
            DetectedPlatform::detect("https://youtu.be/dQw4w9WgXcQ"),
            DetectedPlatform::YouTube
        );
        assert_eq!(
            DetectedPlatform::detect("https://x.com/user/status/1234567890"),
            DetectedPlatform::Twitter
        );
        assert_eq!(
            DetectedPlatform::detect("https://twitter.com/user/status/1234567890"),
            DetectedPlatform::Twitter
        );
        assert_eq!(DetectedPlatform::Twitter.label(), "Twitter");
        assert_eq!(
            DetectedPlatform::detect("https://www.instagram.com/reel/Cxyz12345/"),
            DetectedPlatform::Instagram
        );
        assert_eq!(
            DetectedPlatform::detect("https://vimeo.com/123456"),
            DetectedPlatform::Other
        );
        assert_eq!(DetectedPlatform::detect(""), DetectedPlatform::Invalid);
    }

    #[test]
    fn builds_args_with_bundled_ffmpeg_location() {
        let cfg = DownloadConfig::default();
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");
        let qjs = PathBuf::from("/tmp/bundled-runtime/qjs");
        let args = build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, Some(&qjs));
        assert!(args.contains(&"--no-quiet".to_string()));
        assert!(args.contains(&"--ffmpeg-location".to_string()));
        assert!(args.contains(&"/tmp/bundled-runtime/bin".to_string()));
        assert!(args.contains(&"--no-js-runtimes".to_string()));
        assert!(args.contains(&"--js-runtimes".to_string()));
        assert!(args.contains(&"quickjs:/tmp/bundled-runtime/qjs".to_string()));
        assert!(args.contains(&"--no-playlist".to_string()));
        assert!(args.contains(&"--playlist-items".to_string()));
        assert!(args.contains(&"--embed-thumbnail".to_string()));
        assert_eq!(args.last().map(String::as_str), Some("https://youtu.be/abc"));
    }

    #[test]
    fn prioritizes_av1_and_smaller_fallback_for_video_modes() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        let cfg = DownloadConfig {
            video_container: VideoContainer::Mp4,
            ..Default::default()
        };
        let args = build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None);
        let sort_pos = args.iter().position(|a| a == "-S").expect("missing -S");
        assert_eq!(args.get(sort_pos + 1).map(String::as_str), Some(VIDEO_CODEC_SORT_ORDER));
        let sort_val = args[sort_pos + 1].as_str();
        assert!(
            sort_val.find("lang").unwrap() < sort_val.find("+size").unwrap(),
            "original audio language preference must precede +size so auto-dubbed tracks don't win"
        );
        let f_pos = args.iter().position(|a| a == "-f").expect("missing -f");
        assert!(
            !args[f_pos + 1].contains("[ext=mp4]"),
            "video stream should not lock out non-mp4 fallback codecs"
        );

        let video_only = DownloadConfig {
            mode: DownloadMode::VideoOnly,
            ..Default::default()
        };
        let vo_args = build_ytdlp_args("https://youtu.be/abc", &video_only, &ffmpeg_dir, None);
        assert!(vo_args.contains(&VIDEO_CODEC_SORT_ORDER.to_string()));

        let audio_only = DownloadConfig {
            mode: DownloadMode::AudioOnly,
            ..Default::default()
        };
        let ao_args = build_ytdlp_args("https://youtu.be/abc", &audio_only, &ffmpeg_dir, None);
        assert!(!ao_args.contains(&"-S".to_string()));

        let gif_cfg = DownloadConfig {
            video_container: VideoContainer::Gif,
            ..Default::default()
        };
        let gif_args = build_ytdlp_args("https://youtu.be/abc", &gif_cfg, &ffmpeg_dir, None);
        assert!(!gif_args.contains(&"-S".to_string()));

        let custom_sort = DownloadConfig {
            extra_args: "-S vcodec:h264".to_string(),
            ..Default::default()
        };
        let custom_args = build_ytdlp_args("https://youtu.be/abc", &custom_sort, &ffmpeg_dir, None);
        assert!(!custom_args.contains(&VIDEO_CODEC_SORT_ORDER.to_string()));
        assert!(custom_args.contains(&"vcodec:h264".to_string()));
    }

    #[test]
    fn skips_embed_thumbnail_for_webm_and_wav() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        let webm_cfg = DownloadConfig {
            embed_thumbnail: true,
            video_container: VideoContainer::Webm,
            ..Default::default()
        };
        let webm_args = build_ytdlp_args("https://youtu.be/abc", &webm_cfg, &ffmpeg_dir, None);
        assert!(!webm_args.contains(&"--embed-thumbnail".to_string()));

        let mkv_cfg = DownloadConfig {
            embed_thumbnail: true,
            video_container: VideoContainer::Mkv,
            ..Default::default()
        };
        let mkv_args = build_ytdlp_args("https://youtu.be/abc", &mkv_cfg, &ffmpeg_dir, None);
        assert!(mkv_args.contains(&"--embed-thumbnail".to_string()));

        let wav_cfg = DownloadConfig {
            embed_thumbnail: true,
            mode: DownloadMode::AudioOnly,
            audio_format: AudioFormat::Wav,
            ..Default::default()
        };
        let wav_args = build_ytdlp_args("https://youtu.be/abc", &wav_cfg, &ffmpeg_dir, None);
        assert!(!wav_args.contains(&"--embed-thumbnail".to_string()));
    }

    #[test]
    fn youtube_playlist_toggle_allows_playlist_only_for_youtube() {
        let cfg = DownloadConfig {
            no_playlist: false,
            ..Default::default()
        };
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime");

        let yt_args = build_ytdlp_args(
            "https://www.youtube.com/watch?v=abc&list=PL123",
            &cfg,
            &ffmpeg_dir,
            None,
        );
        assert!(!yt_args.contains(&"--no-playlist".to_string()));
        assert!(!yt_args.contains(&"--playlist-items".to_string()));

        let tw_args = build_ytdlp_args(
            "https://twitter.com/user/status/1234567890",
            &cfg,
            &ffmpeg_dir,
            None,
        );
        assert!(tw_args.contains(&"--no-playlist".to_string()));
        assert!(tw_args.contains(&"--playlist-items".to_string()));

        let tw_retry_args = build_ytdlp_args_inner(
            "https://x.com/user/status/1234567890",
            &cfg,
            &ffmpeg_dir,
            None,
            Some(Path::new("/tmp/session-tmp")),
            Some(2),
            false,
        )
        .expect("valid twitter retry args");
        assert!(tw_retry_args.contains(&OsString::from("temp:/tmp/session-tmp")));
        assert!(!tw_retry_args.contains(&OsString::from("--no-playlist")));
        assert_eq!(
            tw_retry_args
                .iter()
                .filter(|a| a.as_os_str() == "--playlist-items")
                .count(),
            1
        );
        let pos = tw_retry_args
            .iter()
            .position(|a| a == "--playlist-items")
            .unwrap();
        assert_eq!(
            tw_retry_args.get(pos + 1).and_then(|s| s.to_str()),
            Some("2")
        );
    }

    #[test]
    fn parses_progress_template_lines() {
        let parsed = parse_progress_line("PROG| 42.5%| 3.20MiB/s|00:12| 50.00MiB").unwrap();
        assert!((parsed.0 - 42.5).abs() < 0.01);
        assert_eq!(parsed.1, "3.20MiB/s");
        assert_eq!(parsed.2, "00:12");
        assert_eq!(parsed.3, "50.00MiB");
    }

    #[test]
    fn parses_saved_file_lines() {
        assert_eq!(
            parse_saved_file_line("SAVED_FILE|/home/user/Downloads/video.mp4"),
            Some(PathBuf::from("/home/user/Downloads/video.mp4"))
        );
        assert_eq!(
            parse_saved_file_line("  SAVED_FILE| C:\\Users\\test\\clip.mp3  "),
            Some(PathBuf::from(r"C:\Users\test\clip.mp3"))
        );
        assert_eq!(parse_saved_file_line("SAVED_FILE|   "), None);
        assert_eq!(parse_saved_file_line("[download] 100% of 10MiB"), None);
    }

    #[test]
    fn splits_quoted_extra_args() {
        let args = split_shell_args(r#"--retries 5 --user-agent "Mozilla/5.0 Test""#);
        assert_eq!(args, vec!["--retries", "5", "--user-agent", "Mozilla/5.0 Test"]);
    }

    #[test]
    fn reads_non_utf8_pipe_lines_without_stopping_early() {
        // Simulates Windows cp1252 output on a tweet title containing accents (0xe1 = 'á', 0xf1 = 'ñ')
        // followed by a progress line and final log line.
        let mut payload = Vec::new();
        payload.extend_from_slice(b"[info] Downloading video thumbnail small ...\r\n");
        payload.extend_from_slice(b"[info] Writing video thumbnail small to: Espa\xf1a caf\xe9 [123].jpg\r\n");
        payload.extend_from_slice(b"PROG| 50.0%| 2.00MiB/s|00:05| 10.00MiB\r\n");
        payload.extend_from_slice(b"[Merger] Merging formats into \"out.mkv\"\n");

        let mut lines = Vec::new();
        for_each_line_lossy(std::io::Cursor::new(payload), |line| {
            lines.push(line.to_string());
        });

        assert_eq!(lines.len(), 4);
        assert_eq!(lines[0], "[info] Downloading video thumbnail small ...");
        assert!(lines[1].starts_with("[info] Writing video thumbnail small to: Espa"));
        assert!(parse_progress_line(&lines[2]).is_some());
        assert_eq!(lines[3], "[Merger] Merging formats into \"out.mkv\"");
    }

    #[test]
    fn adds_default_trim_filenames_unless_overridden() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        let cfg = DownloadConfig::default();
        let args = build_ytdlp_args("https://x.com/user/status/123", &cfg, &ffmpeg_dir, None);
        assert!(args.contains(&"--trim-filenames".to_string()));
        assert!(args.contains(&"180".to_string()));

        let custom = DownloadConfig {
            extra_args: "--trim-filenames 80".to_string(),
            ..Default::default()
        };
        let custom_args =
            build_ytdlp_args("https://x.com/user/status/123", &custom, &ffmpeg_dir, None);
        assert_eq!(
            custom_args.iter().filter(|a| a.as_str() == "--trim-filenames").count(),
            1
        );
        assert!(custom_args.contains(&"80".to_string()));
    }

    #[test]
    fn cookies_file_takes_precedence_over_browser() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");
        let cfg = DownloadConfig {
            cookies_browser: crate::config::CookiesBrowser::Firefox,
            cookies_file: "/tmp/my-cookies.txt".to_string(),
            ..Default::default()
        };

        let args = build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None);
        assert!(args.contains(&"--cookies".to_string()));
        assert!(args.contains(&"/tmp/my-cookies.txt".to_string()));
        assert!(!args.contains(&"--cookies-from-browser".to_string()));
    }

    #[test]
    fn classifies_download_errors_in_friendly_spanish() {
        // Windows DPAPI / ABE cookie lock
        let dpapi = classify_download_error(&[
            "ERROR: Failed to decrypt with DPAPI".to_string(),
        ]);
        assert!(dpapi.contains("Tu navegador bloqueó el acceso a las cookies"));

        let locked = classify_download_error(&[
            "ERROR: Could not copy Chrome cookie database".to_string(),
        ]);
        assert!(locked.contains("Tu navegador bloqueó el acceso a las cookies"));

        // Age-restricted / login / bot check
        let age = classify_download_error(&[
            "ERROR: [youtube] abc: Sign in to confirm your age. This video may be inappropriate for some users.".to_string(),
        ]);
        assert!(age.contains("Algunos videos requieren cuenta"));

        // Network / DNS
        let net = classify_download_error(&[
            "ERROR: Unable to download webpage: <urlopen error [Errno 11001] getaddrinfo failed>".to_string(),
        ]);
        assert!(net.contains("Sin conexión a internet"));

        // Unavailable
        let unavail = classify_download_error(&[
            "ERROR: [youtube] abc: Video unavailable".to_string(),
        ]);
        assert_eq!(unavail, "El video no está disponible o fue eliminado.");

        // Fallback
        let unknown = classify_download_error(&[
            "ERROR: Something completely unexpected happened".to_string(),
        ]);
        assert_eq!(
            unknown,
            "No se pudo completar la descarga. Abrí el registro para ver el detalle."
        );
    }

    #[test]
    fn classify_download_error_ignores_informative_cookie_and_title_logs() {
        // Active browser cookies + network error -> must classify as network, NOT login required
        let net_with_cookies = classify_download_error(&[
            "[cookies] Extracting cookies from chrome".to_string(),
            "[youtube] abc: Downloading webpage".to_string(),
            "ERROR: Unable to download webpage: <urlopen error [Errno 11001] getaddrinfo failed>"
                .to_string(),
        ]);
        assert!(
            net_with_cookies.contains("Sin conexión a internet"),
            "expected network error, got: {net_with_cookies}"
        );

        // Active browser cookies + unavailable video -> must classify as unavailable/deleted
        let unavail_with_cookies = classify_download_error(&[
            "[cookies] Extracting cookies from firefox".to_string(),
            "ERROR: [youtube] abc: Video unavailable".to_string(),
        ]);
        assert_eq!(
            unavail_with_cookies,
            "El video no está disponible o fue eliminado."
        );

        // Active browser cookies + HTTP 403 -> must classify as platform blocked / 403
        let http403_with_cookies = classify_download_error(&[
            "[cookies] Extracting cookies from edge".to_string(),
            "ERROR: HTTP Error 403: Forbidden".to_string(),
        ]);
        assert!(
            http403_with_cookies.contains("La plataforma bloqueó la descarga"),
            "expected HTTP 403 classification, got: {http403_with_cookies}"
        );

        // Active browser cookies + webpage wrapper around HTTP 403 / 404 / 429
        let wrapped_403 = classify_download_error(&[
            "[cookies] Extracting cookies from edge".to_string(),
            "ERROR: Unable to download webpage: HTTP Error 403: Forbidden".to_string(),
        ]);
        assert!(
            wrapped_403.contains("La plataforma bloqueó la descarga"),
            "expected wrapped HTTP 403 classification, got: {wrapped_403}"
        );

        let wrapped_429 = classify_download_error(&[
            "[cookies] Extracting cookies from chrome".to_string(),
            "ERROR: Unable to download webpage: HTTP Error 429: Too Many Requests".to_string(),
        ]);
        assert!(
            wrapped_429.contains("HTTP 429"),
            "expected HTTP 429 classification, got: {wrapped_429}"
        );

        // Active browser cookies + geo-blocked video with "Video unavailable." prefix
        let geoblocked_with_cookies = classify_download_error(&[
            "[cookies] Extracting cookies from chrome".to_string(),
            "ERROR: [youtube] abc: Video unavailable. The uploader has not made this video available in your country".to_string(),
        ]);
        assert_eq!(
            geoblocked_with_cookies,
            "Este video no está disponible en tu país."
        );

        // Video title containing "cookies" and "sensitive" + disk space error -> must classify as disk space
        let disk_with_cookie_title = classify_download_error(&[
            "[download] Destination: Making cookies for sensitive stomachs [abc123].mp4"
                .to_string(),
            "ERROR: No space left on device".to_string(),
        ]);
        assert_eq!(
            disk_with_cookie_title,
            "No hay suficiente espacio libre en el disco."
        );

        // Same case without ERROR: prefix (fallback path must still filter informative prefixes)
        let disk_no_error_prefix = classify_download_error(&[
            "[cookies] Extracting cookies from chrome".to_string(),
            "[download] Destination: Making cookies for sensitive stomachs [abc123].mp4"
                .to_string(),
            "No space left on device".to_string(),
        ]);
        assert_eq!(
            disk_no_error_prefix,
            "No hay suficiente espacio libre en el disco."
        );

        // Unknown error with active cookies must fall back to generic error, NOT login required
        let unknown_with_cookies = classify_download_error(&[
            "[cookies] Extracting cookies from chrome".to_string(),
            "WARNING: [youtube] sensitive warning".to_string(),
            "ERROR: Something completely unexpected happened".to_string(),
        ]);
        assert_eq!(
            unknown_with_cookies,
            "No se pudo completar la descarga. Abrí el registro para ver el detalle."
        );

        // Genuine authentication errors must still classify as login required
        let yt_bot_auth = classify_download_error(&[
            "[cookies] Extracting cookies from chrome".to_string(),
            "ERROR: [youtube] abc: Sign in to confirm you're not a bot. Use --cookies-from-browser or --cookies for the authentication.".to_string(),
        ]);
        assert!(
            yt_bot_auth.contains("Algunos videos requieren cuenta"),
            "expected auth error for YouTube bot check, got: {yt_bot_auth}"
        );

        let yt_bot_auth_redacted = classify_download_error(&[redact_sensitive_text(
            "ERROR: [youtube] abc: Sign in to confirm you're not a bot. Use --cookies-from-browser or --cookies for the authentication.",
        )]);
        assert!(
            yt_bot_auth_redacted.contains("Algunos videos requieren cuenta"),
            "expected auth error for redacted YouTube bot check, got: {yt_bot_auth_redacted}"
        );

        let x_sensitive = classify_download_error(&[
            "ERROR: [x] 123: This tweet contains sensitive content".to_string(),
        ]);
        assert!(
            x_sensitive.contains("Algunos videos requieren cuenta"),
            "expected auth error for X sensitive content, got: {x_sensitive}"
        );

        let ig_login = classify_download_error(&[
            "ERROR: [instagram] xyz: Login required".to_string(),
        ]);
        assert!(
            ig_login.contains("Algunos videos requieren cuenta"),
            "expected auth error for Instagram login required, got: {ig_login}"
        );

        let yt_private = classify_download_error(&[
            "[cookies] Extracting cookies from firefox".to_string(),
            "ERROR: [youtube] abc: Video unavailable. This video is private".to_string(),
        ]);
        assert!(
            yt_private.contains("Algunos videos requieren cuenta"),
            "expected auth error for private YouTube video, got: {yt_private}"
        );
    }

    #[test]
    fn detects_direct_gif_and_extracts_from_html() {
        assert!(is_direct_gif_url("https://media.giphy.com/media/abc/giphy.gif?cid=123"));
        assert!(is_direct_gif_url("https://media1.tenor.com/m/xyz/cat.GIF"));
        assert!(!is_direct_gif_url("https://x.com/user/status/123"));
        assert!(is_gif_page_host("https://tenor.com/view/funny-cat-123"));
        assert!(is_gif_page_host("https://giphy.com/gifs/abc-123"));

        let html = r#"<meta property="og:image" content="https://media1.tenor.com/m/abc/cat.gif">"#;
        assert_eq!(
            extract_gif_url_from_html(html).as_deref(),
            Some("https://media1.tenor.com/m/abc/cat.gif")
        );

        assert_eq!(
            normalize_url("https://x.com/miensha00/status/2119869530327732250/video/1").unwrap(),
            "https://x.com/miensha00/status/2119869530327732250"
        );
        assert_eq!(
            normalize_url("https://x.com/miensha00/status/2119869530327732250/video/2").unwrap(),
            "https://x.com/miensha00/status/2119869530327732250/video/2"
        );
    }

    #[test]
    fn detects_twitter_gif_urls_and_media_print_lines() {
        assert!(is_twitter_gif_url("https://video.twimg.com/tweet_video/AbCdEf123.mp4"));
        assert!(!is_twitter_gif_url("https://video.twimg.com/ext_tw_video/123/pu/vid/720x720/a.mp4"));
        assert_eq!(
            DetectedPlatform::detect("https://video.twimg.com/tweet_video/AbCdEf123.mp4"),
            DetectedPlatform::Twitter
        );
        assert_eq!(
            parse_media_url_is_twitter_gif(
                "MEDIA_URL|https://video.twimg.com/tweet_video/AbCdEf123.mp4|NA"
            ),
            Some(true)
        );
        assert_eq!(
            parse_media_url_is_twitter_gif(
                "MEDIA_URL|https://video.twimg.com/ext_tw_video/123/a.mp4|NA"
            ),
            Some(false)
        );
        assert_eq!(parse_media_url_is_twitter_gif("[download] 100%"), None);

        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");
        let cfg = DownloadConfig::default();
        let tw_args = build_ytdlp_args("https://x.com/user/status/123", &cfg, &ffmpeg_dir, None);
        assert!(tw_args.iter().any(|a| a.starts_with("before_dl:MEDIA_URL|")));

        let yt_args = build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None);
        assert!(!yt_args.iter().any(|a| a.starts_with("before_dl:MEDIA_URL|")));
    }

    #[test]
    fn compares_ytdlp_versions_correctly() {
        assert!(is_newer_ytdlp_version("2026.02.04", "2026.03.13"));
        assert!(is_newer_ytdlp_version("2026.03.13", "2026.03.13.1"));
        assert!(is_newer_ytdlp_version("2025.12.08", "2026.01.01"));
        assert!(is_newer_ytdlp_version("2026.02.04", "2026.2.10"));

        assert!(!is_newer_ytdlp_version("2026.03.13", "2026.03.13"));
        assert!(!is_newer_ytdlp_version("2026.03.13", "2026.3.13"));
        assert!(!is_newer_ytdlp_version("2026.03.13", "2026.03.13.0"));
        assert!(!is_newer_ytdlp_version("2026.03.13", "2026.02.04"));
        assert!(!is_newer_ytdlp_version("desconocida", "2026.03.13"));
        assert!(!is_newer_ytdlp_version("2026.03.13", ""));
        assert!(!is_newer_ytdlp_version("2026.03.13", "invalid"));
    }

    #[test]
    fn parses_download_stages_in_friendly_spanish() {
        assert_eq!(
            parse_download_stage("[youtube] dQw4w9WgXcQ: Downloading webpage", false),
            Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[Instagram] Cxyz12345: Downloading webpage", false),
            Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[twitter] 12345: Downloading GraphQL JSON", false),
            Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[reddit] abc123: Downloading JSON metadata", false),
            Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[dailymotion] x9abc: Downloading webpage", false),
            Some(DownloadStage::new(
                "Analizando enlace",
                "Obteniendo información del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[info] Downloading video thumbnail 41 ...", false),
            Some(DownloadStage::new(
                "Descargando portada",
                "Descargando miniatura...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[info] Writing video subtitles to: clip.es.vtt", false),
            Some(DownloadStage::new(
                "Descargando subtítulos",
                "Descargando subtítulos...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[info] dQw4w9WgXcQ: Downloading 1 format(s): 248+251", false),
            Some(DownloadStage::new(
                "Preparando descarga",
                "Seleccionando la mejor calidad...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[download] Downloading item 2 of 8", false),
            Some(DownloadStage::new(
                "Descargando playlist",
                "Elemento 2 de 8",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/video.f137.mp4", false),
            Some(DownloadStage::new(
                "Descargando video",
                "Descargando video...",
                true
            ))
        );
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/audio.f140.m4a", false),
            Some(DownloadStage::new(
                "Descargando audio",
                "Descargando pista de audio...",
                true
            ))
        );
        // YouTube opus audio stream in .webm container should be classified as audio even in video+audio mode
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/video.f251.webm", false),
            Some(DownloadStage::new(
                "Descargando audio",
                "Descargando pista de audio...",
                true
            ))
        );
        // Audio-only mode classifies generic container downloads as audio while preserving subtitles/thumbnails
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/track.webm", true),
            Some(DownloadStage::new(
                "Descargando audio",
                "Descargando pista de audio...",
                true
            ))
        );
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/subs.es.vtt", true),
            Some(DownloadStage::new(
                "Descargando subtítulos",
                "Descargando subtítulos...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[download] Destination: /tmp/thumb.webp", true),
            Some(DownloadStage::new(
                "Descargando portada",
                "Descargando miniatura...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[download] clip.mp4 has already been downloaded", false),
            Some(DownloadStage::new(
                "Verificando archivo",
                "El archivo ya estaba descargado",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[Merger] Merging formats into \"video.mp4\"", false),
            Some(DownloadStage::new(
                "Uniendo archivos",
                "Uniendo video y audio...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[VideoRemuxer] Remuxing video from webm to mp4", false),
            Some(DownloadStage::new(
                "Empaquetando video",
                "Ajustando el formato del video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[VideoConvertor] Converting video from mp4 to gif", false),
            Some(DownloadStage::new(
                "Convirtiendo a GIF",
                "Generando animación GIF...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[VideoConvertor] Converting video from webm to mkv", false),
            Some(DownloadStage::new(
                "Convirtiendo video",
                "Convirtiendo formato de video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[ExtractAudio] Destination: song.mp3", true),
            Some(DownloadStage::new(
                "Convirtiendo audio",
                "Extrayendo y convirtiendo el audio...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[SponsorBlock] Fetching SponsorBlock segments", false),
            Some(DownloadStage::new(
                "Quitando segmentos",
                "Eliminando segmentos patrocinados...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[EmbedSubtitle] Embedding subtitles in \"video.mkv\"", false),
            Some(DownloadStage::new(
                "Incrustando subtítulos",
                "Agregando subtítulos al video...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[EmbedThumbnail] ffmpeg: Adding thumbnail to \"song.mp3\"", true),
            Some(DownloadStage::new(
                "Incrustando portada",
                "Agregando imagen de portada...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[Metadata] Adding metadata to \"video.mp4\"", false),
            Some(DownloadStage::new(
                "Guardando metadatos",
                "Agregando información del archivo...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[FixupM4a] Correcting container of \"audio.m4a\"", false),
            Some(DownloadStage::new(
                "Ajustando archivo",
                "Corrigiendo el contenedor final...",
                false
            ))
        );
        assert_eq!(
            parse_download_stage("[MoveFiles] Moving file \"a.mp4\" to \"b.mp4\"", false),
            Some(DownloadStage::new(
                "Guardando archivo",
                "Guardando en la carpeta de descargas...",
                false
            ))
        );
        // Errors / warnings should not trigger stage changes
        assert_eq!(parse_download_stage("ERROR: [youtube] abc: Video unavailable", false), None);
        assert_eq!(parse_download_stage("WARNING: [youtube] Some warning", false), None);
        assert_eq!(parse_download_stage("", false), None);
    }

    #[test]
    fn retries_only_transient_youtube_http_403() {
        assert!(should_retry_youtube_403(
            DetectedPlatform::YouTube,
            &["ERROR: unable to download video data: HTTP Error 403: Forbidden".to_string()]
        ));
        assert!(!should_retry_youtube_403(
            DetectedPlatform::Twitter,
            &["ERROR: HTTP Error 403: Forbidden".to_string()]
        ));
        assert!(!should_retry_youtube_403(
            DetectedPlatform::YouTube,
            &[
                "ERROR: Sign in to confirm your age".to_string(),
                "HTTP Error 403".to_string()
            ]
        ));
        assert!(!should_retry_youtube_403(
            DetectedPlatform::YouTube,
            &["ERROR: Video unavailable".to_string()]
        ));
    }

    #[test]
    fn extracts_and_retries_twitter_video_index_urls() {
        let url = "https://x.com/vishalvinjapuri/status/2132360215660220769/video/2";
        assert_eq!(
            extract_twitter_media_index(url),
            Some((
                "https://x.com/vishalvinjapuri/status/2132360215660220769".to_string(),
                2
            ))
        );
        assert_eq!(
            should_retry_twitter_media_index(
                DetectedPlatform::Twitter,
                url,
                &["ERROR: [twitter] 2132360215660220769: Media #2 is not a video".to_string()]
            ),
            Some((
                "https://x.com/vishalvinjapuri/status/2132360215660220769".to_string(),
                2
            ))
        );
        assert_eq!(
            extract_twitter_media_index("https://x.com/user/status/12345"),
            None
        );

        let photo_url = "https://x.com/vishalvinjapuri/status/2132360215660220769/photo/2";
        assert_eq!(
            extract_twitter_media_index(photo_url),
            Some((
                "https://x.com/vishalvinjapuri/status/2132360215660220769".to_string(),
                2
            ))
        );
        assert_eq!(
            should_retry_twitter_media_index(
                DetectedPlatform::Twitter,
                photo_url,
                &["ERROR: [twitter] 2132360215660220769: Media #2 is not a video".to_string()]
            ),
            Some((
                "https://x.com/vishalvinjapuri/status/2132360215660220769".to_string(),
                2
            ))
        );
        assert_eq!(
            normalize_url("https://x.com/miensha00/status/2119869530327732250/photo/1").unwrap(),
            "https://x.com/miensha00/status/2119869530327732250"
        );
        assert_eq!(
            normalize_url(photo_url).unwrap(),
            photo_url
        );
        assert_eq!(
            parse_download_stage("[youtube] [jsc:quickjs] Solving JS challenges using quickjs", false),
            Some(DownloadStage::new(
                "Procesando contenido",
                "Resolviendo verificación de YouTube...",
                false
            ))
        );
    }

    #[test]
    fn parses_playlist_progress_and_item_titles() {
        assert_eq!(
            parse_playlist_item_line("[download] Downloading item 1 of 12"),
            Some((1, Some(12)))
        );
        assert_eq!(
            parse_playlist_item_line("[download] Downloading item 3 of 12"),
            Some((3, Some(12)))
        );
        assert_eq!(
            parse_playlist_item_line("[download] Downloading video 2 of 5"),
            Some((2, Some(5)))
        );
        assert_eq!(
            parse_playlist_item_line("[download] Downloading item 4"),
            Some((4, None))
        );
        // Single-item runs should not show a playlist counter
        assert_eq!(
            parse_playlist_item_line("[download] Downloading item 1 of 1"),
            None
        );
        assert_eq!(
            parse_playlist_item_line("[download] Downloading item 0 of 5"),
            None
        );
        assert_eq!(
            parse_playlist_item_line("[download] Downloading playlist: My List"),
            None
        );

        assert_eq!(
            PlaylistProgress::new(3, Some(12)).badge_label(),
            "Playlist · 3 de 12"
        );
        assert_eq!(
            PlaylistProgress::new(4, None).badge_label(),
            "Playlist · #4"
        );

        assert_eq!(
            parse_item_title_line("ITEM_TITLE|Mi canción favorita"),
            Some("Mi canción favorita".to_string())
        );
        assert_eq!(parse_item_title_line("ITEM_TITLE|NA"), None);
        assert_eq!(parse_item_title_line("ITEM_TITLE|   "), None);
        assert_eq!(parse_item_title_line("[download] 100%"), None);

        let cfg = DownloadConfig {
            no_playlist: false,
            ..Default::default()
        };
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime");
        let yt_args = build_ytdlp_args(
            "https://www.youtube.com/playlist?list=PL123",
            &cfg,
            &ffmpeg_dir,
            None,
        );
        assert!(yt_args.contains(&"before_dl:ITEM_TITLE|%(title)s".to_string()));
    }

    #[cfg(target_os = "linux")]
    fn find_live_procs_matching(needle: &str) -> Vec<(u32, String)> {
        let mut found = Vec::new();
        let Ok(entries) = std::fs::read_dir("/proc") else {
            return found;
        };
        for entry in entries.flatten() {
            let Ok(pid) = entry.file_name().to_string_lossy().parse::<u32>() else {
                continue;
            };
            if pid == std::process::id() {
                continue;
            }
            if let Ok(stat) = std::fs::read_to_string(format!("/proc/{pid}/stat"))
                && let Some(after) = stat.rfind(')')
                && matches!(
                    stat[after + 1..].trim_start().chars().next(),
                    Some('Z' | 'X' | 'x')
                )
            {
                continue;
            }
            let Ok(cmdline) = std::fs::read(format!("/proc/{pid}/cmdline")) else {
                continue;
            };
            let text = String::from_utf8_lossy(&cmdline).replace('\0', " ");
            if text.contains(needle) {
                found.push((pid, text));
            }
        }
        found
    }

    #[test]
    #[ignore]
    fn e2e_offline_trimmer_gif_and_history() {
        let rt = BundledRuntime::prepare().expect("bundled runtime");
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis();
        let dir = std::env::temp_dir().join(format!("download-any-e2e-offline-{ts}"));
        std::fs::create_dir_all(&dir).unwrap();

        // 1. Generate a 5-second test MP4 with video + audio using bundled ffmpeg
        let mp4 = dir.join("sample_video.mp4");
        let gen_out = hidden_command(&rt.ffmpeg_path)
            .args([
                "-y",
                "-f",
                "lavfi",
                "-i",
                "testsrc=duration=5:size=320x240:rate=24",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:duration=5",
                "-c:v",
                "libx264",
                "-preset",
                "ultrafast",
                "-pix_fmt",
                "yuv420p",
                "-c:a",
                "aac",
                "-shortest",
            ])
            .arg(&mp4)
            .output()
            .expect("run ffmpeg testsrc");
        assert!(
            gen_out.status.success(),
            "ffmpeg generate failed: {}",
            String::from_utf8_lossy(&gen_out.stderr)
        );

        // 2. Probe duration via bundled ffprobe
        let dur = crate::trimmer::probe_duration_secs(&rt.ffprobe_path, &mp4)
            .expect("probe duration");
        assert!(
            (dur - 5.0).abs() < 0.5,
            "expected ~5.0s duration, got {dur}"
        );

        // 3. Extract PNG preview frame
        let png = crate::trimmer::extract_preview_frame_png(&rt.ffmpeg_path, &mp4, 1.5)
            .expect("extract preview PNG");
        assert!(png.starts_with(b"\x89PNG"), "preview frame must be valid PNG");

        // 4. Trim MP4 (1.0s..3.0s) and verify duration + collision numbering
        let trimmed1 =
            crate::trimmer::trim_video(&rt.ffmpeg_path, &mp4, 1.0, 2.0).expect("trim mp4 #1");
        assert!(trimmed1.is_file());
        let trimmed_dur = crate::trimmer::probe_duration_secs(&rt.ffprobe_path, &trimmed1)
            .expect("probe trimmed mp4");
        assert!(
            (trimmed_dur - 2.0).abs() < 0.6,
            "expected ~2.0s trimmed duration, got {trimmed_dur}"
        );
        let trimmed2 =
            crate::trimmer::trim_video(&rt.ffmpeg_path, &mp4, 0.5, 1.5).expect("trim mp4 #2");
        assert!(
            trimmed2
                .file_name()
                .unwrap()
                .to_string_lossy()
                .contains("(1)"),
            "second trim should be numbered: {}",
            trimmed2.display()
        );

        // 5. Convert trimmed2 to GIF and trim the resulting GIF
        let child_slot = Arc::new(Mutex::new(None));
        let cancelled = Arc::new(AtomicBool::new(false));
        let gif = convert_video_to_gif(&rt.ffmpeg_path, &trimmed2, &child_slot, &cancelled)
            .expect("convert to gif")
            .expect("not cancelled");
        assert!(gif.is_file());
        assert!(!trimmed2.exists(), "source mp4 should be removed after gif conversion");
        let gif_bytes = std::fs::read(&gif).unwrap();
        assert!(gif_bytes.starts_with(b"GIF8"), "output must be a real GIF");

        let trimmed_gif =
            crate::trimmer::trim_video(&rt.ffmpeg_path, &gif, 0.0, 0.8).expect("trim gif");
        assert!(trimmed_gif.is_file());
        assert!(std::fs::read(&trimmed_gif).unwrap().starts_with(b"GIF8"));

        // 6. History scan, real ffmpeg thumbnail generation, rename, delete
        let items = crate::history::list_downloads_in_dir(&dir);
        assert_eq!(items.len(), 4, "expected mp4, trimmed1, gif, trimmed_gif");

        let thumb = crate::history::ensure_thumbnail(&mp4, &rt.ffmpeg_path)
            .expect("generate real ffmpeg thumbnail");
        assert!(std::fs::read(&thumb).unwrap().starts_with(b"\x89PNG"));

        let renamed = crate::history::rename_download(&trimmed1, "clip_renombrado")
            .expect("rename download");
        assert_eq!(
            renamed.file_name().unwrap().to_string_lossy(),
            "clip_renombrado.mp4"
        );
        crate::history::delete_download(&renamed).expect("delete download");
        assert!(!renamed.exists());

        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_file(&thumb);
    }

    #[test]
    #[ignore]
    #[cfg(target_os = "linux")]
    fn e2e_offline_cancel_real_ytdlp_process_tree() {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        use std::sync::mpsc;
        use std::time::{Duration, Instant};

        let rt = BundledRuntime::prepare().expect("bundled runtime");
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis();
        let dir = std::env::temp_dir().join(format!("download-any-e2e-cancel-{ts}"));
        std::fs::create_dir_all(&dir).unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").expect("bind local server");
        let port = listener.local_addr().unwrap().port();
        let connected = Arc::new(AtomicBool::new(false));
        let stop_server = Arc::new(AtomicBool::new(false));
        let connected_srv = connected.clone();
        let stop_srv = stop_server.clone();

        let server_thread = std::thread::spawn(move || {
            let _ = listener.set_nonblocking(true);
            let deadline = Instant::now() + Duration::from_secs(15);
            while !stop_srv.load(Ordering::SeqCst) && Instant::now() < deadline {
                if let Ok((mut stream, _)) = listener.accept() {
                    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
                    let mut req = [0u8; 1024];
                    let _ = stream.read(&mut req);
                    connected_srv.store(true, Ordering::SeqCst);
                    let header = "HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nContent-Length: 50000000\r\nConnection: close\r\n\r\n";
                    if stream.write_all(header.as_bytes()).is_err() {
                        continue;
                    }
                    let chunk = vec![0u8; 1024];
                    while !stop_srv.load(Ordering::SeqCst) {
                        if stream.write_all(&chunk).is_err() {
                            break;
                        }
                        std::thread::sleep(Duration::from_millis(80));
                    }
                } else {
                    std::thread::sleep(Duration::from_millis(20));
                }
            }
        });

        let marker = format!("cancel_test_{ts}.mp4");
        let url = format!("http://127.0.0.1:{port}/{marker}");
        let cfg = DownloadConfig {
            output_dir: dir.to_string_lossy().to_string(),
            ..Default::default()
        };
        let (tx, rx) = mpsc::channel();
        let handle = start_download(rt, url, cfg, tx);

        // Wait until PyInstaller yt-dlp has forked Python and started downloading
        let wait_conn = Instant::now() + Duration::from_secs(15);
        while !connected.load(Ordering::SeqCst) && Instant::now() < wait_conn {
            std::thread::sleep(Duration::from_millis(30));
        }
        assert!(
            connected.load(Ordering::SeqCst),
            "yt-dlp never connected to local test server"
        );
        // Let it dribble a few chunks so yt-dlp writes a `.part` file inside its temp dir
        std::thread::sleep(Duration::from_millis(500));
        let pre_cancel_entries: Vec<String> = std::fs::read_dir(&dir)
            .unwrap()
            .filter_map(|e| e.ok())
            .map(|e| e.file_name().to_string_lossy().to_string())
            .collect();
        assert!(
            pre_cancel_entries.iter().all(|name| name.starts_with(".download-any-tmp-")),
            "no partial files should be written directly to target_dir while downloading: {pre_cancel_entries:?}"
        );

        let cancel_started = Instant::now();
        handle.cancel();

        let mut finished_msg = None;
        let finish_deadline = Instant::now() + Duration::from_secs(5);
        while Instant::now() < finish_deadline {
            match rx.recv_timeout(Duration::from_millis(100)) {
                Ok(DownloadEvent::Finished { success, message }) => {
                    assert!(!success, "cancelled download must report success=false");
                    finished_msg = Some(message);
                    break;
                }
                Ok(_) => {}
                Err(mpsc::RecvTimeoutError::Timeout) => {}
                Err(mpsc::RecvTimeoutError::Disconnected) => break,
            }
        }
        let elapsed = cancel_started.elapsed();
        assert_eq!(
            finished_msg.as_deref(),
            Some("Descarga cancelada."),
            "expected cancellation finished event"
        );
        assert!(
            elapsed < Duration::from_secs(2),
            "cancellation took too long: {elapsed:?}"
        );

        // Give OS a brief moment to clean up process entries and check /proc
        std::thread::sleep(Duration::from_millis(200));
        let survivors = find_live_procs_matching(&marker);
        let remaining_entries: Vec<String> = std::fs::read_dir(&dir)
            .unwrap()
            .filter_map(|e| e.ok())
            .map(|e| e.file_name().to_string_lossy().to_string())
            .collect();
        stop_server.store(true, Ordering::SeqCst);
        let _ = server_thread.join();
        let _ = std::fs::remove_dir_all(&dir);

        assert!(
            survivors.is_empty(),
            "yt-dlp child processes survived cancellation: {survivors:?}"
        );
        assert!(
            remaining_entries.is_empty(),
            "partial/garbage files remained in output dir after cancellation: {remaining_entries:?}"
        );
        eprintln!(
            "PASS: real PyInstaller yt-dlp cancelled in {elapsed:?} with 0 surviving processes and 0 leftover files"
        );
    }

    #[test]
    fn builds_args_for_audio_only_video_only_gif_subtitles_and_rate_limit() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        let audio_cfg = DownloadConfig {
            mode: DownloadMode::AudioOnly,
            audio_format: AudioFormat::Opus,
            embed_metadata: true,
            embed_thumbnail: true,
            rate_limit: "2M".to_string(),
            sponsorblock_remove: true,
            ..Default::default()
        };
        let audio_args = build_ytdlp_args("https://youtu.be/abc", &audio_cfg, &ffmpeg_dir, None);
        assert!(audio_args.contains(&"-x".to_string()));
        assert!(audio_args.contains(&"--audio-format".to_string()));
        assert!(audio_args.contains(&"opus".to_string()));
        assert!(audio_args.contains(&"--embed-metadata".to_string()));
        assert!(audio_args.contains(&"--embed-thumbnail".to_string()));
        assert!(audio_args.contains(&"--limit-rate".to_string()));
        assert!(audio_args.contains(&"2M".to_string()));
        assert!(audio_args.contains(&"--sponsorblock-remove".to_string()));

        let subs_cfg = DownloadConfig {
            mode: DownloadMode::VideoAndAudio,
            video_container: VideoContainer::Mkv,
            download_subtitles: true,
            embed_subtitles: true,
            subtitle_langs: "es,en".to_string(),
            ..Default::default()
        };
        let subs_args = build_ytdlp_args("https://youtu.be/abc", &subs_cfg, &ffmpeg_dir, None);
        assert!(subs_args.contains(&"--write-subs".to_string()));
        assert!(subs_args.contains(&"--write-auto-subs".to_string()));
        assert!(subs_args.contains(&"--embed-subs".to_string()));
        assert!(subs_args.contains(&"--sub-langs".to_string()));
        assert!(subs_args.contains(&"es,en".to_string()));

        let gif_cfg = DownloadConfig {
            mode: DownloadMode::VideoAndAudio,
            video_container: VideoContainer::Gif,
            ..Default::default()
        };
        let gif_args = build_ytdlp_args("https://youtu.be/abc", &gif_cfg, &ffmpeg_dir, None);
        assert!(gif_args.contains(&"--recode-video".to_string()));
        assert!(gif_args.contains(&"gif".to_string()));
        assert!(!gif_args.contains(&"--embed-thumbnail".to_string()));
    }

    #[test]
    fn normalizes_urls_and_rewrites_twitter_proxy_domains() {
        assert_eq!(
            normalize_url("  youtu.be/dQw4w9WgXcQ  ").unwrap(),
            "https://youtu.be/dQw4w9WgXcQ"
        );
        assert_eq!(
            normalize_url("https://fxtwitter.com/user/status/12345?s=20").unwrap(),
            "https://x.com/user/status/12345?s=20"
        );
        assert_eq!(
            normalize_url("vxtwitter.com/user/status/12345").unwrap(),
            "https://x.com/user/status/12345"
        );
        assert!(normalize_url("   ").is_err());
    }

    #[test]
    fn builds_unique_gif_paths_avoiding_collisions() {
        let dir = std::env::temp_dir().join(format!(
            "download-any-gif-path-test-{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let p1 = build_unique_gif_path(&dir, "https://media.giphy.com/media/abc/funny_cat.gif");
        assert_eq!(p1, dir.join("funny_cat.gif"));

        std::fs::write(&p1, b"GIF89a").unwrap();
        let p2 = build_unique_gif_path(&dir, "https://media.giphy.com/media/abc/funny_cat.gif");
        assert_eq!(p2, dir.join("funny_cat (1).gif"));

        let fallback = build_unique_gif_path(&dir, "https://tenor.com/");
        assert!(fallback.file_name().unwrap().to_str().unwrap().ends_with(".gif"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn terminates_ytdlp_options_with_double_dash_before_url_and_on_retry() {
        let cfg = DownloadConfig::default();
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");
        let url = "https://youtu.be/abc";
        let mut args = try_build_ytdlp_args_os(url, &cfg, &ffmpeg_dir, None).unwrap();

        assert_eq!(args.get(args.len() - 2).and_then(|s| s.to_str()), Some("--"));
        assert_eq!(args.last().and_then(|s| s.to_str()), Some(url));

        // Simulating a YouTube 403 retry must insert `--no-cache-dir` BEFORE `--`
        insert_ytdlp_flag_before_url(&mut args, "--no-cache-dir");
        let dash_pos = args.iter().rposition(|a| a == "--").expect("missing --");
        let cache_pos = args
            .iter()
            .position(|a| a == "--no-cache-dir")
            .expect("missing --no-cache-dir");
        assert!(cache_pos < dash_pos);
        assert_eq!(args.get(dash_pos + 1).and_then(|s| s.to_str()), Some(url));
    }

    #[test]
    fn prefixes_output_dir_with_home_to_prevent_path_type_injection() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");
        let cfg = DownloadConfig {
            output_dir: "/tmp/my:videos:2026".to_string(),
            ..Default::default()
        };
        let args = try_build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None)
            .expect("colon in output_dir should be safely prefixed");
        let p_pos = args.iter().position(|a| a == "-P").expect("missing -P");
        assert_eq!(
            args.get(p_pos + 1).map(String::as_str),
            Some("home:/tmp/my:videos:2026")
        );

        let dash_dir_cfg = DownloadConfig {
            output_dir: "-weird-dir".to_string(),
            ..Default::default()
        };
        let dash_args =
            try_build_ytdlp_args("https://youtu.be/abc", &dash_dir_cfg, &ffmpeg_dir, None)
                .expect("leading dash dir should be prefixed with home:");
        let p2 = dash_args.iter().position(|a| a == "-P").expect("missing -P");
        assert_eq!(
            dash_args.get(p2 + 1).map(String::as_str),
            Some("home:-weird-dir")
        );
    }

    #[test]
    fn rejects_dangerous_output_templates_and_accepts_safe_ones() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        for valid in [
            "%(title)s [%(id)s].%(ext)s",
            "%(uploader)s - %(title)s.%(ext)s",
            "%(duration>%H:%M:%S)s %(title)s.%(ext)s",
            "",
        ] {
            let cfg = DownloadConfig {
                output_template: valid.to_string(),
                ..Default::default()
            };
            assert!(
                try_build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None).is_ok(),
                "expected valid template to succeed: {valid:?}"
            );
        }

        for invalid in [
            "-",
            "--exec=whoami",
            "-o evil.mp4",
            "/etc/passwd",
            "../evil.%(ext)s",
            "sub/dir/%(title)s.%(ext)s",
            r"sub\dir\%(title)s.%(ext)s",
            r"C:\Windows\evil.mp4",
            "C:evil.mp4",
            "subtitle:%(title)s.%(ext)s",
            ".",
            "%(title)s\n--exec",
        ] {
            let cfg = DownloadConfig {
                output_template: invalid.to_string(),
                ..Default::default()
            };
            assert!(
                try_build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None).is_err(),
                "expected dangerous template to be rejected: {invalid:?}"
            );
        }
    }

    #[test]
    fn validates_rate_limit_subtitle_langs_and_cookies_file() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        for valid_rate in ["", "50K", "4.2M", "500", "1.5G", "250KB", "10MiB"] {
            let cfg = DownloadConfig {
                rate_limit: valid_rate.to_string(),
                ..Default::default()
            };
            assert!(
                try_build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None).is_ok(),
                "valid rate_limit rejected: {valid_rate:?}"
            );
        }

        for invalid_rate in [
            "-r",
            "--exec=id",
            "0",
            "0.0M",
            "50K --exec id",
            "abc",
            "50K\n",
            ".5M",
            "5.M",
        ] {
            let cfg = DownloadConfig {
                rate_limit: invalid_rate.to_string(),
                ..Default::default()
            };
            assert!(
                try_build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None).is_err(),
                "invalid rate_limit accepted: {invalid_rate:?}"
            );
        }

        for valid_subs in ["", "es,en", "es-419,en-US", "all,-live_chat", "en.*", "pt_BR"] {
            let cfg = DownloadConfig {
                download_subtitles: true,
                subtitle_langs: valid_subs.to_string(),
                ..Default::default()
            };
            assert!(
                try_build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None).is_ok(),
                "valid subtitle_langs rejected: {valid_subs:?}"
            );
        }

        for invalid_subs in [
            "-es",
            "--exec=id",
            "es --exec id",
            "es,,en",
            ",es",
            "es,",
            "es/en",
            "es\nen",
        ] {
            let cfg = DownloadConfig {
                download_subtitles: true,
                subtitle_langs: invalid_subs.to_string(),
                ..Default::default()
            };
            assert!(
                try_build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None).is_err(),
                "invalid subtitle_langs accepted: {invalid_subs:?}"
            );
        }

        for invalid_cookie in ["--exec=id", "-", "/tmp/cookies\n.txt"] {
            let cfg = DownloadConfig {
                cookies_file: invalid_cookie.to_string(),
                ..Default::default()
            };
            assert!(
                try_build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None).is_err(),
                "invalid cookies_file accepted: {invalid_cookie:?}"
            );
        }
    }

    #[test]
    fn blocks_dangerous_extra_args_and_preserves_benign_flags() {
        let ffmpeg_dir = PathBuf::from("/tmp/bundled-runtime/bin");

        let benign = DownloadConfig {
            extra_args: r#"--no-mtime --embed-chapters --geo-bypass --force-ipv4 --retries 5 --user-agent "Mozilla/5.0" -S vcodec:h264"#.to_string(),
            ..Default::default()
        };
        let args = try_build_ytdlp_args("https://youtu.be/abc", &benign, &ffmpeg_dir, None)
            .expect("benign extra_args must be preserved");
        assert!(args.contains(&"--no-mtime".to_string()));
        assert!(args.contains(&"--embed-chapters".to_string()));
        assert!(args.contains(&"--geo-bypass".to_string()));
        assert!(args.contains(&"--force-ipv4".to_string()));
        assert!(args.contains(&"--retries".to_string()));
        assert!(args.contains(&"5".to_string()));

        // Short value-taking flags whose values contain 'a', 'o', or 'P' must still work
        let benign_short = DownloadConfig {
            extra_args: "-Svcodec:av01 -fbestaudio -4".to_string(),
            ..Default::default()
        };
        assert!(
            try_build_ytdlp_args("https://youtu.be/abc", &benign_short, &ffmpeg_dir, None).is_ok()
        );

        let dangerous_cases = [
            "--exec 'calc.exe'",
            "--exec=whoami",
            "--EXEC=whoami",
            "--exec-before-download 'id'",
            "--exec-before-download=id",
            "--exec-before=id",
            "--config-locations /tmp/evil.conf",
            "--config-location=/tmp/evil.conf",
            "--config-loc=/tmp/evil.conf",
            "--batch-file /etc/hosts",
            "--batch-file=/etc/hosts",
            "-a /etc/hosts",
            "-a/etc/hosts",
            "-ia /etc/hosts",
            "--ffmpeg-location /tmp/evil-bin",
            "--ffmpeg-loc=/tmp/evil-bin",
            "--js-runtimes quickjs:/tmp/evil",
            "--js-runtime=node:/tmp/evil",
            "--paths /tmp/evil",
            "--paths=/tmp/evil",
            "-P /tmp/evil",
            "-P/tmp/evil",
            "-4P/tmp/evil",
            "--output /tmp/evil.mp4",
            "--output=/tmp/evil.mp4",
            "-o /tmp/evil.mp4",
            "-o/tmp/evil.mp4",
            "-vo/tmp/evil.mp4",
            "--cookies /etc/shadow",
            "--cookies=/etc/shadow",
            "--cookies-from-browser chrome",
            "--cookies-from-browser=firefox",
            "--load-info-json /tmp/a.json",
            "--write-info-json",
            "--print-to-file title /tmp/pwn",
            "--print-to-file=title /tmp/pwn",
            "--alias --foo '--exec id'",
            "--plugin-dirs /tmp/plugins",
            "--use-postprocessor CustomPP",
            "-- https://evil.example/video",
            "-",
            "https://evil.example/injected-url",
            "--no-mtime\n--exec id",
        ];

        for payload in dangerous_cases {
            let cfg = DownloadConfig {
                extra_args: payload.to_string(),
                ..Default::default()
            };
            assert!(
                try_build_ytdlp_args("https://youtu.be/abc", &cfg, &ffmpeg_dir, None).is_err(),
                "dangerous extra_args must be rejected: {payload:?}"
            );
        }
    }

    #[test]
    fn hardens_gif_curl_args_cdn_host_filtering_and_magic_header_verification() {
        // HTML extraction must only accept trusted HTTPS GIF CDNs and skip untrusted hosts
        let mixed_html = r#"
            <img src="http://media.giphy.com/insecure.gif">
            <img src="https://evil.example/payload.gif">
            <img src="https://user:pass@media.giphy.com/media/1/giphy.gif">
            <img src="https://media.giphy.com:8443/media/1/giphy.gif">
            <meta property="og:image" content="https://media1.tenor.com/m/abc/cat.gif">
        "#;
        assert_eq!(
            extract_gif_url_from_html(mixed_html).as_deref(),
            Some("https://media1.tenor.com/m/abc/cat.gif")
        );
        assert_eq!(
            extract_gif_url_from_html(r#"<img src="https://evil.example/x.gif">"#),
            None
        );
        assert!(is_trusted_gif_cdn_url("https://pbs.twimg.com/media/a.gif"));
        assert!(is_trusted_gif_cdn_url("https://video.twimg.com/tweet_video/a.gif"));
        assert!(is_trusted_gif_cdn_url("https://media.giphy.com/media/1/giphy.gif"));
        assert!(!is_trusted_gif_cdn_url("http://media.giphy.com/media/1/giphy.gif"));
        assert!(!is_direct_gif_url("file:///etc/evil.gif"));
        assert!(!is_gif_page_host("file://tenor.com/view/cat"));

        // curl args for HTML & GIF download must include --globoff, --proto, --proto-redir, --max-filesize, and --
        let html_args =
            build_gif_html_curl_args("https://tenor.com/view/cat-123").expect("valid html url");
        assert!(html_args.contains(&"--globoff".to_string()));
        assert!(html_args.windows(2).any(|w| w == ["--proto", "=https"]));
        assert!(html_args.windows(2).any(|w| w == ["--proto-redir", "=https"]));
        assert!(
            html_args
                .windows(2)
                .any(|w| w == ["--max-filesize", GIF_HTML_MAX_FILESIZE])
        );
        assert_eq!(html_args.get(html_args.len() - 2).map(String::as_str), Some("--"));
        assert_eq!(
            html_args.last().map(String::as_str),
            Some("https://tenor.com/view/cat-123")
        );

        let dl_args = build_gif_download_curl_args(
            "https://media1.tenor.com/m/abc/cat.gif",
            Path::new("/tmp/cat.gif"),
        )
        .expect("valid gif url");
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
                .any(|w| w == ["--max-filesize", GIF_FILE_MAX_FILESIZE])
        );
        assert_eq!(
            dl_strings.get(dl_strings.len() - 2).map(String::as_str),
            Some("--")
        );
        assert_eq!(
            dl_strings.last().map(String::as_str),
            Some("https://media1.tenor.com/m/abc/cat.gif")
        );
        assert!(
            build_gif_download_curl_args("file:///etc/passwd", Path::new("/tmp/x.gif")).is_err()
        );

        // GIF magic header check (GIF87a / GIF89a)
        let dir = std::env::temp_dir().join(format!(
            "download-any-gif-magic-test-{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let gif89 = dir.join("ok89.gif");
        std::fs::write(&gif89, b"GIF89a\x01\x00\x01\x00").unwrap();
        assert!(has_valid_gif_magic(&gif89));

        let gif87 = dir.join("ok87.gif");
        std::fs::write(&gif87, b"GIF87a\x01\x00\x01\x00").unwrap();
        assert!(has_valid_gif_magic(&gif87));

        let html_fake = dir.join("fake.gif");
        std::fs::write(&html_fake, b"<!DOCTYPE html><html></html>").unwrap();
        assert!(!has_valid_gif_magic(&html_fake));

        let too_short = dir.join("short.gif");
        std::fs::write(&too_short, b"GIF8").unwrap();
        assert!(!has_valid_gif_magic(&too_short));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn normalize_url_rejects_non_http_schemes_and_flag_like_inputs() {
        assert!(normalize_url("file:///etc/passwd").is_err());
        assert!(normalize_url("ftp://example.com/file.mp4").is_err());
        assert!(normalize_url("--exec=whoami").is_err());
        assert!(normalize_url("-o /tmp/evil").is_err());
        assert!(normalize_url("https://youtu.be/abc\n--exec").is_err());
    }

    #[test]
    fn redacts_sensitive_command_args_in_separate_and_inline_forms() {
        let args = vec![
            "--proxy",
            "http://alice:s3cr3t@proxy.internal:8080",
            "--proxy=socks5://bob:hunter2@127.0.0.1:1080",
            "--password",
            "my_pass_1",
            "--password=my_pass_2",
            "-p",
            "short_pass",
            "-pattached_pass",
            "-p=eq_pass",
            "--twofactor",
            "123456",
            "--twofactor=654321",
            "-2",
            "999888",
            "-2777666",
            "--video-password",
            "vidpass",
            "--video-password=vidpass2",
            "--ap-password",
            "appass",
            "--ap-password=appass2",
            "--cookies",
            "/home/alice/.config/download-any/cookies.txt",
            "--cookies=/tmp/secret-cookies.txt",
            "--cookies-from-browser",
            "chrome:Default",
            "--cookies-from-browser=firefox",
            "--add-header",
            "Authorization: Bearer tok_12345",
            "--add-headers=Cookie: SID=abc; HSID=def",
            "--username",
            "alice_user",
            "--username=bob_user",
            "-u",
            "short_user",
            "-uattached_user",
            "-P",
            "home:/tmp/downloads",
            "--",
            "https://user:pass@example.com/watch?v=dQw4w9WgXcQ&token=tok_secret&sig=sig_secret&api_key=k123&auth=a1",
        ];

        let redacted = redact_command_args(&args);
        let joined = redacted.join(" ");

        // Ensure all secrets are completely absent
        for secret in [
            "s3cr3t",
            "hunter2",
            "my_pass_1",
            "my_pass_2",
            "short_pass",
            "attached_pass",
            "eq_pass",
            "123456",
            "654321",
            "999888",
            "777666",
            "vidpass",
            "appass",
            "cookies.txt",
            "chrome:Default",
            "firefox",
            "tok_12345",
            "SID=abc",
            "alice_user",
            "bob_user",
            "short_user",
            "attached_user",
            "user:pass",
            "tok_secret",
            "sig_secret",
            "k123",
            "a1",
        ] {
            assert!(
                !joined.contains(secret),
                "secret {secret:?} leaked in redacted command: {joined}"
            );
        }

        // Non-sensitive flags and parameters must be preserved
        assert!(redacted.windows(2).any(|w| w == ["-P", "home:/tmp/downloads"]));
        assert!(redacted.windows(2).any(|w| w == ["--proxy", "[REDACTED]"]));
        assert!(redacted.contains(&"--proxy=[REDACTED]".to_string()));
        assert!(redacted.contains(&"-p[REDACTED]".to_string()));
        assert!(redacted.contains(&"-p=[REDACTED]".to_string()));
        assert!(redacted.contains(&"-2[REDACTED]".to_string()));
        assert!(redacted.contains(&"-u[REDACTED]".to_string()));
        assert!(redacted.contains(&"--add-headers=[REDACTED]".to_string()));
        assert_eq!(
            redacted.last().map(String::as_str),
            Some(
                "https://***@example.com/watch?v=dQw4w9WgXcQ&token=[REDACTED]&sig=[REDACTED]&api_key=[REDACTED]&auth=[REDACTED]"
            )
        );
    }

    #[test]
    fn redacts_urls_query_params_headers_and_writes_redacted_error_log() {
        let raw_url = "https://alice:topsecret@media.example.com/v?v=42&signature=s1&key=k1&apikey=k2&access_token=at1&session=ses1&cookie=ck1&passwd=pw1&password=pw2#access_token=frag_tok";
        let redacted_url = redact_sensitive_text(raw_url);
        assert_eq!(
            redacted_url,
            "https://***@media.example.com/v?v=42&signature=[REDACTED]&key=[REDACTED]&apikey=[REDACTED]&access_token=[REDACTED]&session=[REDACTED]&cookie=[REDACTED]&passwd=[REDACTED]&password=[REDACTED]#access_token=[REDACTED]"
        );
        // Idempotent when applied twice
        assert_eq!(redact_sensitive_text(&redacted_url), redacted_url);

        // IPv6 host with embedded credentials and bracket-wrapped URLs in prose
        assert_eq!(
            redact_sensitive_text("proxy [http://user:pw@[::1]:8080/p?token=abc] failed"),
            "proxy [http://***@[::1]:8080/p?token=[REDACTED]] failed"
        );

        let dir = std::env::temp_dir().join(format!(
            "download-any-error-log-redact-test-{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let preview = "yt-dlp --cookies /home/u/cookies.txt --add-header \"Authorization: Bearer my_jwt\" --password=secretpass -- https://u:p@example.com/x?token=xyz";
        let logs = vec![
            "DEBUG: Sending header Authorization: Bearer log_jwt_secret".to_string(),
            "DEBUG: Cookie: SID=cookie_secret_val".to_string(),
            "ERROR: Failed fetching https://bob:pw@cdn.example.com/video.mp4?sig=deadbeef&id=99"
                .to_string(),
        ];

        write_error_log(&dir, raw_url, preview, &logs);
        let written = std::fs::read_to_string(dir.join("error-log.txt")).unwrap();

        for secret in [
            "topsecret",
            "s1",
            "k1",
            "k2",
            "at1",
            "ses1",
            "ck1",
            "pw1",
            "pw2",
            "frag_tok",
            "cookies.txt",
            "my_jwt",
            "secretpass",
            "u:p@",
            "xyz",
            "log_jwt_secret",
            "cookie_secret_val",
            "bob:pw@",
            "deadbeef",
        ] {
            assert!(
                !written.contains(secret),
                "secret {secret:?} leaked in error-log.txt:\n{written}"
            );
        }

        assert!(written.contains("https://***@media.example.com/v?v=42"));
        assert!(written.contains("https://***@cdn.example.com/video.mp4?sig=[REDACTED]&id=99"));
        assert!(written.contains("Authorization: [REDACTED]"));
        assert!(written.contains("Cookie: [REDACTED]"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn cleanup_stale_temp_dirs_removes_only_old_temp_directories() {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let base = std::env::temp_dir().join(format!(
            "download-any-stale-tmp-test-{}-{nanos}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&base);
        std::fs::create_dir_all(&base).unwrap();

        let old_tmp = base.join(".download-any-tmp-old");
        std::fs::create_dir_all(&old_tmp).unwrap();
        std::fs::write(old_tmp.join("partial.part"), b"partial").unwrap();

        let tmp_file = base.join(".download-any-tmp-file");
        std::fs::write(&tmp_file, b"not a directory").unwrap();

        let user_dir = base.join("mis-videos");
        std::fs::create_dir_all(&user_dir).unwrap();
        std::fs::write(user_dir.join("clip.mp4"), b"user video").unwrap();

        #[cfg(unix)]
        let (symlink_target, symlink_path) = {
            let target = base.join("linked-user-folder");
            std::fs::create_dir_all(&target).unwrap();
            let link = base.join(".download-any-tmp-symlink");
            std::os::unix::fs::symlink(&target, &link).unwrap();
            (target, link)
        };

        // Wait briefly so `old_tmp` is measurably older than `fresh_tmp`.
        std::thread::sleep(Duration::from_millis(160));

        let fresh_tmp = base.join(".download-any-tmp-fresh");
        std::fs::create_dir_all(&fresh_tmp).unwrap();
        std::fs::write(fresh_tmp.join("active.part"), b"active").unwrap();

        // With a long max_age, nothing should be deleted.
        assert_eq!(
            cleanup_stale_temp_dirs_in(&base, Duration::from_secs(3600)),
            0
        );
        assert!(old_tmp.is_dir());
        assert!(fresh_tmp.is_dir());

        // With a threshold between fresh_tmp (~0ms) and old_tmp (>=160ms), only old_tmp is removed.
        assert_eq!(
            cleanup_stale_temp_dirs_in(&base, Duration::from_millis(80)),
            1
        );
        assert!(!old_tmp.exists(), "old temp dir should be deleted");
        assert!(fresh_tmp.is_dir(), "fresh temp dir must be preserved");
        assert!(tmp_file.is_file(), "regular file with temp prefix must be preserved");
        assert!(user_dir.join("clip.mp4").is_file(), "user folder must be preserved");

        #[cfg(unix)]
        {
            assert!(
                std::fs::symlink_metadata(&symlink_path).is_ok(),
                "symlink must not be removed"
            );
            assert!(symlink_target.is_dir(), "symlink target must not be removed");
        }

        // With max_age = ZERO, the remaining fresh temp dir is also cleaned up,
        // while regular files and user folders remain untouched.
        assert_eq!(cleanup_stale_temp_dirs_in(&base, Duration::ZERO), 1);
        assert!(!fresh_tmp.exists());
        assert!(tmp_file.is_file());
        assert!(user_dir.join("clip.mp4").is_file());

        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn self_update_helper_enforces_timeout_and_cancellation() {
        fn make_sleep_cmd() -> Command {
            #[cfg(windows)]
            {
                let mut cmd = hidden_command("powershell");
                cmd.args([
                    "-NoProfile",
                    "-NonInteractive",
                    "-Command",
                    "Start-Sleep -Seconds 10",
                ]);
                cmd
            }
            #[cfg(not(windows))]
            {
                let mut cmd = hidden_command("sh");
                cmd.args(["-c", "sleep 10"]);
                cmd
            }
        }

        fn make_fast_cmd() -> Command {
            #[cfg(windows)]
            {
                let mut cmd = hidden_command("cmd");
                cmd.args(["/C", "echo yt-dlp-ok"]);
                cmd
            }
            #[cfg(not(windows))]
            {
                let mut cmd = hidden_command("sh");
                cmd.args(["-c", "echo yt-dlp-ok"]);
                cmd
            }
        }

        // 1. Normal fast completion collects output and reports Exited(success).
        let fast_cancel = CancelHandle::new();
        let (fast_outcome, fast_lines) = run_command_with_timeout_and_cancel(
            make_fast_cmd(),
            &fast_cancel,
            Duration::from_secs(5),
            |_| {},
        )
        .expect("fast command should spawn");
        match fast_outcome {
            ChildWaitOutcome::Exited(status) => assert!(status.success()),
            other => panic!("expected Exited(success), got {other:?}"),
        }
        assert!(
            fast_lines.iter().any(|l| l.contains("yt-dlp-ok")),
            "expected stdout line in {fast_lines:?}"
        );

        // 2. Timeout terminates a slow process promptly without hanging on pipes.
        let timeout_cancel = CancelHandle::new();
        let started = Instant::now();
        let (timeout_outcome, _) = run_command_with_timeout_and_cancel(
            make_sleep_cmd(),
            &timeout_cancel,
            Duration::from_millis(150),
            |_| {},
        )
        .expect("slow command should spawn");
        let timeout_elapsed = started.elapsed();
        assert_eq!(timeout_outcome, ChildWaitOutcome::TimedOut);
        assert!(
            timeout_elapsed < Duration::from_secs(5),
            "timeout took too long: {timeout_elapsed:?}"
        );

        // 3. Cancellation from another thread terminates a slow process promptly.
        let live_cancel = CancelHandle::new();
        let cancel_trigger = live_cancel.clone();
        let cancel_thread = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(150));
            cancel_trigger.cancel();
        });
        let started_cancel = Instant::now();
        let (cancel_outcome, _) = run_command_with_timeout_and_cancel(
            make_sleep_cmd(),
            &live_cancel,
            Duration::from_secs(10),
            |_| {},
        )
        .expect("slow command for cancellation should spawn");
        let cancel_elapsed = started_cancel.elapsed();
        let _ = cancel_thread.join();
        assert_eq!(cancel_outcome, ChildWaitOutcome::Cancelled);
        assert!(
            cancel_elapsed < Duration::from_secs(5),
            "cancellation took too long: {cancel_elapsed:?}"
        );

        // 4. Pre-cancelled handle returns Cancelled immediately without spawning.
        let pre_cancelled = CancelHandle::new();
        pre_cancelled.cancel();
        let (pre_outcome, _) = run_command_with_timeout_and_cancel(
            make_sleep_cmd(),
            &pre_cancelled,
            Duration::from_secs(5),
            |_| {},
        )
        .expect("pre-cancelled command should return Ok");
        assert_eq!(pre_outcome, ChildWaitOutcome::Cancelled);
    }

    #[test]
    fn m10_parsing_and_path_edge_cases() {
        // parse_progress_line rejects NaN and +/-inf
        assert!(parse_progress_line("PROG|NaN%|1MiB/s|00:01|10MiB").is_none());
        assert!(parse_progress_line("PROG|inf%|1MiB/s|00:01|10MiB").is_none());
        assert!(parse_progress_line("PROG|-inf%|1MiB/s|00:01|10MiB").is_none());
        let ok = parse_progress_line("PROG| 42.5% | 2.0MiB/s | 00:05 | 10MiB ").unwrap();
        assert!((ok.0 - 42.5).abs() < 0.01);

        // normalize_url handles uppercase HTTPS:// and rejects dotless hosts like "foo"
        assert_eq!(
            normalize_url("HTTPS://YouTube.com/watch?v=abc").unwrap(),
            "https://youtube.com/watch?v=abc"
        );
        assert!(normalize_url("foo").is_err());
        assert!(normalize_url("https://foo/bar").is_err());

        // split_shell_args preserves empty quoted arguments
        assert_eq!(
            split_shell_args(r#"--output-na-placeholder "" --no-mtime ''"#),
            vec!["--output-na-placeholder", "", "--no-mtime", ""]
        );

        // build_unique_gif_path never panics on multibyte UTF-8, caps length, and avoids reserved Windows names
        let dir = std::env::temp_dir().join(format!(
            "download-any-gif-path-test-{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let utf8_path = build_unique_gif_path(&dir, "https://media.tenor.com/🚀a");
        assert!(utf8_path.to_string_lossy().ends_with(".gif"));

        let reserved_path = build_unique_gif_path(&dir, "https://media.tenor.com/CON.gif");
        let reserved_stem = reserved_path.file_stem().unwrap().to_str().unwrap();
        assert!(!is_windows_reserved_device_name(reserved_stem));

        let long_name = "a".repeat(250);
        let long_url = format!("https://media.tenor.com/{long_name}.gif");
        let long_path = build_unique_gif_path(&dir, &long_url);
        let long_stem_len = long_path.file_stem().unwrap().to_str().unwrap().chars().count();
        assert!(long_stem_len <= 120);

        // for_each_line_lossy bounds line memory while continuing to read subsequent lines
        let mut huge = vec![b'x'; MAX_PIPE_LINE_BYTES + 4096];
        huge.push(b'\n');
        huge.extend_from_slice(b"next-line\n");
        let mut lines = Vec::new();
        for_each_line_lossy(std::io::Cursor::new(huge), |l| lines.push(l.to_string()));
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].len(), MAX_PIPE_LINE_BYTES);
        assert_eq!(lines[1], "next-line");

        // push_bounded_log caps length cleanly
        let mut q = VecDeque::new();
        for i in 0..(MAX_COLLECTED_LOGS + 50) {
            push_bounded_log(&mut q, format!("line-{i}"));
        }
        assert_eq!(q.len(), MAX_COLLECTED_LOGS);
        assert_eq!(q.front().map(String::as_str), Some("line-50"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn build_ytdlp_args_preserves_os_string_paths() {
        let mut cfg = DownloadConfig::default();
        let ffmpeg = Path::new("/opt/ffmpeg/bin");
        let qjs = Path::new("/opt/qjs/qjs");
        cfg.output_dir = "/tmp/descargas".to_string();
        let args = try_build_ytdlp_args_os(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            &cfg,
            ffmpeg,
            Some(qjs),
        )
        .unwrap();
        assert!(args.contains(&OsString::from("/opt/ffmpeg/bin")));
        assert!(args.contains(&OsString::from("quickjs:/opt/qjs/qjs")));
        assert!(args.contains(&OsString::from("home:/tmp/descargas")));
    }

    #[test]
    fn default_download_performance_flags_applied_and_respect_user_overrides() {
        let cfg = DownloadConfig::default();
        let args = build_ytdlp_args("https://www.youtube.com/watch?v=dQw4w9WgXcQ", &cfg, Path::new("/ff"), None);
        assert!(args.windows(2).any(|w| w == ["--concurrent-fragments", "4"]));
        assert!(args.windows(2).any(|w| w == ["--socket-timeout", "20"]));
        assert!(args.windows(2).any(|w| w == ["--retries", "3"]));
        assert!(args.windows(2).any(|w| w == ["--fragment-retries", "3"]));

        // User overrides in extra_args must prevent duplicate defaults
        let custom = DownloadConfig {
            extra_args: "--concurrent-fragments 8 --socket-timeout 15 --retries 1 --fragment-retries 2"
                .to_string(),
            ..Default::default()
        };
        let custom_args = build_ytdlp_args("https://www.youtube.com/watch?v=dQw4w9WgXcQ", &custom, Path::new("/ff"), None);
        assert_eq!(custom_args.iter().filter(|a| a.as_str() == "--concurrent-fragments").count(), 1);
        assert!(custom_args.windows(2).any(|w| w == ["--concurrent-fragments", "8"]));
        assert_eq!(custom_args.iter().filter(|a| a.as_str() == "--socket-timeout").count(), 1);
        assert!(custom_args.windows(2).any(|w| w == ["--socket-timeout", "15"]));
        assert_eq!(custom_args.iter().filter(|a| a.as_str() == "--retries").count(), 1);
        assert!(custom_args.windows(2).any(|w| w == ["--retries", "1"]));
        assert_eq!(custom_args.iter().filter(|a| a.as_str() == "--fragment-retries").count(), 1);
        assert!(custom_args.windows(2).any(|w| w == ["--fragment-retries", "2"]));
    }

    #[test]
    fn download_stage_profiler_tracks_durations_and_formats_summary() {
        let t0 = Instant::now();
        let mut profiler = DownloadStageProfiler::start_at(t0);
        profiler.enter_at(DownloadPhase::Metadata, t0 + Duration::from_millis(120));
        profiler.enter_at(DownloadPhase::Download, t0 + Duration::from_millis(620));
        profiler.enter_at(DownloadPhase::PostProcess, t0 + Duration::from_millis(2120));
        profiler.enter_at(DownloadPhase::Save, t0 + Duration::from_millis(2620));
        profiler.finish_at(t0 + Duration::from_millis(2820));

        assert_eq!(profiler.duration_of(DownloadPhase::Startup), Duration::from_millis(120));
        assert_eq!(profiler.duration_of(DownloadPhase::Metadata), Duration::from_millis(500));
        assert_eq!(profiler.duration_of(DownloadPhase::Download), Duration::from_millis(1500));
        assert_eq!(profiler.duration_of(DownloadPhase::PostProcess), Duration::from_millis(500));
        assert_eq!(profiler.duration_of(DownloadPhase::Save), Duration::from_millis(200));

        let summary = profiler.format_summary_at(t0 + Duration::from_millis(2820));
        assert!(summary.contains("Perfil de descarga:"));
        assert!(summary.contains("inicio 0.1s"));
        assert!(summary.contains("metadatos 0.5s"));
        assert!(summary.contains("descarga 1.5s"));
        assert!(summary.contains("FFmpeg 0.5s"));
        assert!(summary.contains("guardado 0.2s"));
    }

    #[test]
    fn retries_fail_fast_on_definitive_errors_and_cleanup_removes_only_partials() {
        // Definitive errors block retries even when HTTP 403 or media index text appears
        assert!(is_definitive_download_error(&[
            "ERROR: [youtube] xyz: Video unavailable".to_string()
        ]));
        assert!(is_definitive_download_error(&[
            "ERROR: Sign in to confirm your age".to_string()
        ]));
        assert!(is_definitive_download_error(&[
            "ERROR: [Errno 28] No space left on device".to_string()
        ]));
        assert!(!is_definitive_download_error(&[
            "ERROR: unable to download video data: HTTP Error 403: Forbidden".to_string()
        ]));

        assert!(!should_retry_youtube_403(
            DetectedPlatform::YouTube,
            &[
                "HTTP Error 403: Forbidden".to_string(),
                "ERROR: Video unavailable".to_string(),
            ],
        ));
        assert!(should_retry_youtube_403(
            DetectedPlatform::YouTube,
            &["ERROR: unable to download video data: HTTP Error 403: Forbidden".to_string()],
        ));

        // Partial retry artifact cleanup removes .part/.ytdl/.temp.* and keeps finished files
        let dir = std::env::temp_dir().join(format!(
            "download-any-partial-cleanup-{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("clip.mp4.part"), b"partial").unwrap();
        std::fs::write(dir.join("clip.mp4.part-Frag1"), b"frag").unwrap();
        std::fs::write(dir.join("clip.mp4.ytdl"), b"meta").unwrap();
        std::fs::write(dir.join("clip.temp.mp4"), b"tmp").unwrap();
        std::fs::write(dir.join("clip [abc].f398.mp4"), b"unmerged").unwrap();
        std::fs::write(dir.join("finished.mp4"), b"keep").unwrap();

        let removed = clear_partial_retry_artifacts(&dir);
        assert_eq!(removed, 5);
        assert!(dir.join("finished.mp4").is_file());
        assert!(!dir.join("clip.mp4.part").exists());
        assert!(!dir.join("clip.temp.mp4").exists());
        assert!(!dir.join("clip [abc].f398.mp4").exists());

        // HLS fallback retry switches format selector and sort order to prefer m3u8
        let hls_args: Vec<String> = build_ytdlp_args_inner(
            "https://music.youtube.com/watch?v=2zWUlVbtHHc",
            &DownloadConfig::default(),
            Path::new("/tmp/ffmpeg"),
            None,
            None,
            None,
            true,
        )
        .unwrap()
        .into_iter()
        .map(|s| s.to_string_lossy().into_owned())
        .collect();
        let f_pos = hls_args.iter().position(|a| a == "-f").unwrap();
        assert!(hls_args[f_pos + 1].contains("protocol^=m3u8"));
        let s_pos = hls_args.iter().position(|a| a == "-S").unwrap();
        assert_eq!(hls_args[s_pos + 1], HLS_FALLBACK_SORT_ORDER);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn clipboard_url_extraction_and_tracker_deduplicate_handled_and_dismissed_links() {
        // Supported platforms extracted cleanly even from surrounding text
        let yt = extract_supported_clipboard_url("Mirá este video https://youtu.be/dQw4w9WgXcQ!").unwrap();
        assert_eq!(yt.0, "https://youtu.be/dQw4w9WgXcQ");
        assert_eq!(yt.1, DetectedPlatform::YouTube);

        let x = extract_supported_clipboard_url("https://x.com/user/status/123456").unwrap();
        assert_eq!(x.1, DetectedPlatform::Twitter);

        let ig = extract_supported_clipboard_url("https://www.instagram.com/reel/ABC123/").unwrap();
        assert_eq!(ig.1, DetectedPlatform::Instagram);

        // Unsupported domains or non-URLs are ignored
        assert!(extract_supported_clipboard_url("https://example.com/page").is_none());
        assert!(extract_supported_clipboard_url("just some copied text").is_none());

        // Tracker behavior: suggest once, dismiss remembers, accept clears and remembers
        let mut tracker = ClipboardSuggestionTracker::default();
        assert!(tracker.evaluate("https://youtu.be/abc123", "").is_some());
        assert_eq!(
            tracker.pending(),
            Some(("https://youtu.be/abc123", DetectedPlatform::YouTube))
        );

        // Same URL does not re-notify after dismiss
        tracker.dismiss();
        assert!(tracker.pending().is_none());
        assert!(tracker.evaluate("https://youtu.be/abc123", "").is_none());

        // Already present in input is ignored
        assert!(tracker.evaluate("https://x.com/a/status/99", "https://x.com/a/status/99").is_none());

        // New URL triggers suggestion, accept returns it and prevents duplicate prompts
        assert!(tracker.evaluate("https://x.com/a/status/100", "").is_some());
        assert_eq!(tracker.accept().as_deref(), Some("https://x.com/a/status/100"));
        assert!(tracker.evaluate("https://x.com/a/status/100", "").is_none());
    }

    #[test]
    fn playlist_url_detection_and_flat_json_parsing_work_as_expected() {
        // Dedicated YouTube & YouTube Music playlist URLs auto-expand even when toggle is off
        assert!(is_dedicated_youtube_playlist_url(
            "https://music.youtube.com/playlist?list=PLR2bJ4YrGOsQ"
        ));
        assert!(is_dedicated_youtube_playlist_url(
            "https://www.youtube.com/playlist?list=PL12345"
        ));
        assert!(should_expand_playlist_url(
            "https://music.youtube.com/playlist?list=PLR2bJ4YrGOsQ",
            false
        ));

        // Watch URL with list= only expands when toggle is enabled
        assert!(!is_dedicated_youtube_playlist_url(
            "https://www.youtube.com/watch?v=abc123&list=PL12345"
        ));
        assert!(!should_expand_playlist_url(
            "https://www.youtube.com/watch?v=abc123&list=PL12345",
            false
        ));
        assert!(should_expand_playlist_url(
            "https://www.youtube.com/watch?v=abc123&list=PL12345",
            true
        ));

        // Plain single YouTube video does not waste a flat-playlist probe even with toggle on
        assert!(!should_expand_playlist_url(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            true
        ));
        assert!(!should_expand_playlist_url(
            "https://x.com/user/status/123",
            true
        ));

        // Flat-playlist NDJSON parsing preserves music.youtube.com host and filters private/deleted
        let music_line = r#"{"_type":"url","id":"abc123XYZ_-","url":"https://www.youtube.com/watch?v=abc123XYZ_-","title":"Track One","playlist_title":"My Mix"}"#;
        let (entry, pl_title) = parse_flat_playlist_entry_json(
            music_line,
            "https://music.youtube.com/playlist?list=PLR2bJ4YrGOsQ",
        )
        .expect("should parse music entry");
        assert_eq!(entry.url, "https://music.youtube.com/watch?v=abc123XYZ_-");
        assert_eq!(entry.title.as_deref(), Some("Track One"));
        assert_eq!(pl_title.as_deref(), Some("My Mix"));

        let yt_id_only = r#"{"id":"dQw4w9WgXcQ","title":"Regular Video"}"#;
        let (yt_entry, _) = parse_flat_playlist_entry_json(
            yt_id_only,
            "https://www.youtube.com/playlist?list=PL123",
        )
        .expect("should parse id-only entry");
        assert_eq!(yt_entry.url, "https://www.youtube.com/watch?v=dQw4w9WgXcQ");

        let deleted_line = r#"{"id":"dead0000000","title":"[Deleted video]"}"#;
        assert!(
            parse_flat_playlist_entry_json(
                deleted_line,
                "https://www.youtube.com/playlist?list=PL123"
            )
            .is_none()
        );
        let private_line = r#"{"id":"priv0000000","title":"[Private video]"}"#;
        assert!(
            parse_flat_playlist_entry_json(
                private_line,
                "https://www.youtube.com/playlist?list=PL123"
            )
            .is_none()
        );
    }
}
