#!/usr/bin/env bash
set -euo pipefail

# Downloads standalone yt-dlp, QuickJS (qjs), and shared ffmpeg+ffprobe bundles into
# vendor/bin/<target>/ so Cargo's build.rs can compress and embed them into the executable.
#
# All downloads enforce HTTPS-only transport and fail-closed SHA-256 verification before
# binaries or archives are moved/extracted into vendor/bin/.
#
# Usage:
#   ./scripts/fetch-binaries.sh
#   ./scripts/fetch-binaries.sh --target linux-x86_64
#   ./scripts/fetch-binaries.sh --target windows-x86_64
#
# Optional environment variable overrides:
#   GITHUB_TOKEN / GH_TOKEN   Bearer token for GitHub Releases API requests
#   YTDLP_TAG, YTDLP_SHA256   Pin yt-dlp release tag and/or expected 64-hex SHA-256
#   QJS_TAG, QJS_SHA256       Pin quickjs-ng release tag and/or expected 64-hex SHA-256
#   FFMPEG_TAG, FFMPEG_SHA256 Pin BtbN/FFmpeg-Builds tag and/or expected 64-hex archive SHA-256

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TARGET_ARG=""

usage() {
  cat <<'EOF'
Usage: ./scripts/fetch-binaries.sh [--target <target> | <target>]

Supported targets:
  linux-x86_64
  linux-aarch64
  windows-x86_64
  macos-universal
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --target)
      if [[ $# -lt 2 ]]; then
        echo "Missing value for --target" >&2
        usage >&2
        exit 1
      fi
      TARGET_ARG="$2"
      shift 2
      ;;
    --target=*)
      TARGET_ARG="${1#--target=}"
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      if [[ -z "${TARGET_ARG}" ]]; then
        TARGET_ARG="$1"
        shift
      else
        echo "Unexpected argument: $1" >&2
        usage >&2
        exit 1
      fi
      ;;
  esac
done

detect_host_target() {
  local os arch
  os="$(uname -s | tr '[:upper:]' '[:lower:]')"
  arch="$(uname -m)"

  case "${os}" in
    mingw*|msys*|cygwin*)
      echo "windows-x86_64"
      return
      ;;
  esac

  case "${os}-${arch}" in
    linux-x86_64)
      echo "linux-x86_64"
      ;;
    linux-aarch64|linux-arm64)
      echo "linux-aarch64"
      ;;
    darwin-*)
      echo "macos-universal"
      ;;
    *)
      echo "Unsupported host platform: ${os}-${arch}" >&2
      exit 1
      ;;
  esac
}

detect_json_tool() {
  if command -v jq >/dev/null 2>&1; then
    echo "jq"
  elif command -v python3 >/dev/null 2>&1; then
    echo "python3"
  else
    echo "ERROR: Either 'jq' or 'python3' is required to parse GitHub Release metadata." >&2
    exit 1
  fi
}

assert_https_url() {
  local url="$1"
  if [[ -z "${url}" || "${url}" != https://* ]]; then
    echo "ERROR: Refused non-HTTPS or empty URL: '${url}'" >&2
    exit 1
  fi
  if [[ "${url}" =~ [[:space:]] ]]; then
    echo "ERROR: Refused URL containing whitespace: '${url}'" >&2
    exit 1
  fi
}

validate_sha256_hex() {
  local value="$1"
  local label="$2"
  value="${value#"${value%%[![:space:]]*}"}"
  value="${value%"${value##*[![:space:]]}"}"
  if [[ ${#value} -ne 64 || ! "${value}" =~ ^[0-9a-fA-F]+$ ]]; then
    echo "ERROR: Invalid SHA-256 value for ${label}: expected 64 hex characters." >&2
    exit 1
  fi
  printf '%s' "${value}" | tr '[:upper:]' '[:lower:]'
}

validate_release_tag() {
  local tag="$1"
  local env_name="$2"
  tag="${tag#"${tag%%[![:space:]]*}"}"
  tag="${tag%"${tag##*[![:space:]]}"}"
  if [[ -z "${tag}" || ! "${tag}" =~ ^[A-Za-z0-9._+-]+$ ]]; then
    echo "ERROR: Invalid release tag in ${env_name}: '${tag}'." >&2
    exit 1
  fi
  printf '%s' "${tag}"
}

compute_sha256() {
  local file="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "${file}" | awk '{print tolower($1)}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "${file}" | awk '{print tolower($1)}'
  else
    echo "ERROR: Neither sha256sum nor shasum is available to verify SHA-256." >&2
    exit 1
  fi
}

fetch_github_release_json() {
  local api_url="$1"
  local dest_file="$2"
  assert_https_url "${api_url}"

  local auth_token="${GITHUB_TOKEN:-${GH_TOKEN:-}}"
  local auth_cfg=""
  local -a curl_args=(
    -fsSL
    --proto =https
    --proto-redir =https
    --globoff
    --connect-timeout 20
    --max-time 60
    -H "User-Agent: download-any-build"
    -H "Accept: application/vnd.github+json"
  )

  if [[ -n "${auth_token}" ]]; then
    if [[ "${auth_token}" == *$'\n'* || "${auth_token}" == *$'\r'* || "${auth_token}" == *'"'* ]]; then
      echo "ERROR: GITHUB_TOKEN/GH_TOKEN contains unsupported characters." >&2
      exit 1
    fi
    auth_cfg="${TMP_DIR}/gh-auth.curl"
    (
      umask 077
      printf 'header = "Authorization: Bearer %s"\n' "${auth_token}" > "${auth_cfg}"
    )
    curl_args+=(-K "${auth_cfg}")
  fi

  local rc=0
  curl "${curl_args[@]}" -o "${dest_file}" -- "${api_url}" || rc=$?
  if [[ -n "${auth_cfg}" ]]; then
    rm -f "${auth_cfg}"
  fi
  if [[ ${rc} -ne 0 ]]; then
    echo "ERROR: Failed to fetch GitHub release metadata from ${api_url}" >&2
    exit ${rc}
  fi
}

download_https_file() {
  local url="$1"
  local dest_file="$2"
  local show_progress="${3:-0}"
  assert_https_url "${url}"

  local -a curl_args=(
    -fL
    --proto =https
    --proto-redir =https
    --globoff
    --connect-timeout 20
    --max-time 300
    -H "User-Agent: download-any-build"
  )
  if [[ "${show_progress}" == "1" ]]; then
    curl_args+=(--progress-bar)
  else
    curl_args+=(-sS)
  fi

  curl "${curl_args[@]}" -o "${dest_file}" -- "${url}"
}

json_get_tag() {
  local json_file="$1"
  if [[ "${JSON_TOOL}" == "jq" ]]; then
    jq -r '.tag_name // empty' "${json_file}"
  else
    python3 - "${json_file}" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    data = json.load(f)
print(data.get("tag_name") or "")
PY
  fi
}

json_write_body() {
  local json_file="$1"
  local out_file="$2"
  if [[ "${JSON_TOOL}" == "jq" ]]; then
    jq -r '.body // empty' "${json_file}" > "${out_file}"
  else
    python3 - "${json_file}" > "${out_file}" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    data = json.load(f)
sys.stdout.write(data.get("body") or "")
PY
  fi
}

json_get_asset_field() {
  local json_file="$1"
  local asset_name="$2"
  local field="$3"
  if [[ "${JSON_TOOL}" == "jq" ]]; then
    jq -r --arg name "${asset_name}" --arg field "${field}" \
      '(.assets // []) | map(select(.name == $name)) | .[0][$field] // empty' \
      "${json_file}"
  else
    python3 - "${json_file}" "${asset_name}" "${field}" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    data = json.load(f)
name, field = sys.argv[2], sys.argv[3]
matches = [a for a in (data.get("assets") or []) if a.get("name") == name]
val = matches[0].get(field) if matches else None
print(val or "")
PY
  fi
}

normalize_asset_digest() {
  local raw="$1"
  local lower hash
  raw="${raw#"${raw%%[![:space:]]*}"}"
  raw="${raw%"${raw##*[![:space:]]}"}"
  if [[ -z "${raw}" ]]; then
    return 0
  fi
  lower="$(printf '%s' "${raw}" | tr '[:upper:]' '[:lower:]')"
  if [[ "${lower}" == sha256:* ]]; then
    hash="${lower#sha256:}"
    if [[ ${#hash} -eq 64 && "${hash}" =~ ^[0-9a-f]+$ ]]; then
      printf '%s' "${hash}"
    fi
  fi
}

parse_sha256_from_sums() {
  local sums_file="$1"
  local target="$2"
  local found=""
  local line hash rest candidate base

  while IFS= read -r line || [[ -n "${line}" ]]; do
    line="${line%$'\r'}"
    line="${line#"${line%%[![:space:]]*}"}"
    [[ -z "${line}" || "${line:0:1}" == "#" ]] && continue

    hash="${line%%[[:space:]]*}"
    rest="${line#"${hash}"}"
    rest="${rest#"${rest%%[![:space:]]*}"}"
    rest="${rest%"${rest##*[![:space:]]}"}"

    if [[ ${#hash} -ne 64 || ! "${hash}" =~ ^[0-9a-fA-F]+$ ]]; then
      continue
    fi

    candidate="${rest#\*}"
    candidate="${candidate#./}"
    base="${candidate##*/}"
    if [[ "${candidate}" == "${target}" || "${base}" == "${target}" ]]; then
      hash="$(printf '%s' "${hash}" | tr '[:upper:]' '[:lower:]')"
      if [[ -n "${found}" && "${found}" != "${hash}" ]]; then
        echo "ERROR: Conflicting SHA-256 entries for '${target}' in checksums file." >&2
        return 1
      fi
      found="${hash}"
    fi
  done < "${sums_file}"

  printf '%s' "${found}"
}

parse_sha256_from_body() {
  local body_file="$1"
  local target="$2"
  local found=""
  local line clean_assets clean_hashes token candidate lower_tok hash line_hash mentions_target
  local -a asset_tokens hash_tokens

  while IFS= read -r line || [[ -n "${line}" ]]; do
    line="${line%$'\r'}"
    [[ -z "${line}" ]] && continue

    clean_assets="$(printf '%s' "${line}" | tr '`|,;()[]:' '         ')"
    asset_tokens=()
    read -r -a asset_tokens <<< "${clean_assets}" || true
    mentions_target=0
    if [[ ${#asset_tokens[@]} -gt 0 ]]; then
      for token in "${asset_tokens[@]}"; do
        [[ -z "${token}" ]] && continue
        candidate="${token#\*}"
        candidate="${candidate#./}"
        if [[ "${candidate}" == "${target}" || "${candidate##*/}" == "${target}" ]]; then
          mentions_target=1
          break
        fi
      done
    fi

    if [[ "${mentions_target}" -eq 0 ]]; then
      continue
    fi

    clean_hashes="$(printf '%s' "${line}" | tr '`|,;()[]' '        ')"
    hash_tokens=()
    read -r -a hash_tokens <<< "${clean_hashes}" || true
    line_hash=""
    if [[ ${#hash_tokens[@]} -gt 0 ]]; then
      for token in "${hash_tokens[@]}"; do
        [[ -z "${token}" ]] && continue
        token="${token%:}"
        lower_tok="$(printf '%s' "${token}" | tr '[:upper:]' '[:lower:]')"
        hash=""
        if [[ "${lower_tok}" == sha256:* || "${lower_tok}" == *:sha256:* ]]; then
          hash="${lower_tok##*sha256:}"
        else
          hash="${lower_tok}"
        fi
        if [[ ${#hash} -eq 64 && "${hash}" =~ ^[0-9a-f]+$ ]]; then
          if [[ -n "${line_hash}" && "${line_hash}" != "${hash}" ]]; then
            echo "ERROR: Ambiguous SHA-256 hashes for '${target}' in release body." >&2
            return 1
          fi
          line_hash="${hash}"
        fi
      done
    fi

    if [[ -n "${line_hash}" ]]; then
      if [[ -n "${found}" && "${found}" != "${line_hash}" ]]; then
        echo "ERROR: Conflicting SHA-256 hashes for '${target}' in release body." >&2
        return 1
      fi
      found="${line_hash}"
    fi
  done < "${body_file}"

  printf '%s' "${found}"
}

RESOLVED_URL=""
RESOLVED_SHA256=""
RESOLVED_TAG=""
RESOLVED_SOURCE=""

resolve_verified_release_asset() {
  local repo="$1"
  local asset_name="$2"
  local default_endpoint="$3"
  local tag_override="$4"
  local tag_env_name="$5"
  local sha_override="$6"
  local sha_env_name="$7"
  local checksums_asset_name="$8"
  local allow_body_hash="$9"

  local api_url valid_tag
  if [[ -n "${tag_override}" ]]; then
    valid_tag="$(validate_release_tag "${tag_override}" "${tag_env_name}")"
    api_url="https://api.github.com/repos/${repo}/releases/tags/${valid_tag}"
  else
    api_url="https://api.github.com/repos/${repo}/${default_endpoint}"
  fi

  local release_json="${TMP_DIR}/release-${asset_name}.json"
  echo "==> Resolving ${repo} (${asset_name}) from ${api_url}..."
  fetch_github_release_json "${api_url}" "${release_json}"

  local release_tag download_url
  release_tag="$(json_get_tag "${release_json}")"
  release_tag="${release_tag:-unknown}"

  download_url="$(json_get_asset_field "${release_json}" "${asset_name}" "browser_download_url")"
  if [[ -z "${download_url}" ]]; then
    echo "ERROR: Asset '${asset_name}' not found in ${repo} release '${release_tag}'." >&2
    exit 1
  fi
  assert_https_url "${download_url}"

  if [[ -n "${sha_override}" ]]; then
    RESOLVED_URL="${download_url}"
    RESOLVED_SHA256="$(validate_sha256_hex "${sha_override}" "${sha_env_name}")"
    RESOLVED_TAG="${release_tag}"
    RESOLVED_SOURCE="${sha_env_name}"
    return 0
  fi

  local raw_digest asset_digest secondary_hash secondary_source
  raw_digest="$(json_get_asset_field "${release_json}" "${asset_name}" "digest")"
  asset_digest="$(normalize_asset_digest "${raw_digest}")"
  secondary_hash=""
  secondary_source=""

  if [[ -n "${checksums_asset_name}" ]]; then
    local sums_url sums_file
    sums_url="$(json_get_asset_field "${release_json}" "${checksums_asset_name}" "browser_download_url")"
    if [[ -n "${sums_url}" ]]; then
      assert_https_url "${sums_url}"
      sums_file="${TMP_DIR}/${checksums_asset_name}.${asset_name}.txt"
      echo "==> Fetching ${checksums_asset_name} for ${repo} (${release_tag})..."
      download_https_file "${sums_url}" "${sums_file}" "0"
      secondary_hash="$(parse_sha256_from_sums "${sums_file}" "${asset_name}")"
      secondary_source="${checksums_asset_name}"
    fi
  elif [[ "${allow_body_hash}" == "1" ]]; then
    local body_file="${TMP_DIR}/release-body-${asset_name}.txt"
    json_write_body "${release_json}" "${body_file}"
    secondary_hash="$(parse_sha256_from_body "${body_file}" "${asset_name}")"
    secondary_source="release body"
  fi

  if [[ -n "${asset_digest}" && -n "${secondary_hash}" && "${asset_digest}" != "${secondary_hash}" ]]; then
    echo "ERROR: SHA-256 mismatch for '${asset_name}' in ${repo} (${release_tag}): GitHub asset digest (${asset_digest}) != ${secondary_source} (${secondary_hash}). Aborting." >&2
    exit 1
  fi

  if [[ -n "${secondary_hash}" && -n "${asset_digest}" ]]; then
    RESOLVED_SHA256="${secondary_hash}"
    RESOLVED_SOURCE="${secondary_source} + GitHub asset digest"
  elif [[ -n "${secondary_hash}" ]]; then
    RESOLVED_SHA256="${secondary_hash}"
    RESOLVED_SOURCE="${secondary_source}"
  elif [[ -n "${asset_digest}" ]]; then
    RESOLVED_SHA256="${asset_digest}"
    RESOLVED_SOURCE="GitHub asset digest"
  else
    echo "ERROR: No trusted SHA-256 checksum found for '${asset_name}' in ${repo} (${release_tag}). Set ${sha_env_name} or verify upstream release metadata. Aborting (fail-closed)." >&2
    exit 1
  fi

  RESOLVED_URL="${download_url}"
  RESOLVED_TAG="${release_tag}"
}

download_and_verify() {
  local url="$1"
  local tmp_file="$2"
  local expected_sha="$3"
  local label="$4"

  echo "==> Downloading ${label} from ${url}..."
  download_https_file "${url}" "${tmp_file}" "1"

  local actual_sha
  actual_sha="$(compute_sha256 "${tmp_file}")"
  if [[ "${actual_sha}" != "${expected_sha}" ]]; then
    rm -f "${tmp_file}"
    echo "ERROR: SHA-256 verification FAILED for ${label}: expected ${expected_sha}, got ${actual_sha}." >&2
    exit 1
  fi
  echo "==> Verified SHA-256 for ${label}: ${actual_sha}"
}

TARGET="${TARGET_ARG:-$(detect_host_target)}"
JSON_TOOL="$(detect_json_tool)"

EXT=""
YTDLP_ASSET_NAME=""
QJS_ASSET_NAME=""
FFMPEG_ARCHIVE_NAME=""
FFMPEG_ARCHIVE_TYPE=""

case "${TARGET}" in
  linux-x86_64)
    YTDLP_ASSET_NAME="yt-dlp_linux"
    QJS_ASSET_NAME="qjs-linux-x86_64"
    FFMPEG_ARCHIVE_NAME="ffmpeg-master-latest-linux64-gpl-shared.tar.xz"
    FFMPEG_ARCHIVE_TYPE="tar.xz"
    ;;
  linux-aarch64)
    YTDLP_ASSET_NAME="yt-dlp_linux_aarch64"
    QJS_ASSET_NAME="qjs-linux-aarch64"
    FFMPEG_ARCHIVE_NAME="ffmpeg-master-latest-linuxarm64-gpl-shared.tar.xz"
    FFMPEG_ARCHIVE_TYPE="tar.xz"
    ;;
  windows-x86_64)
    EXT=".exe"
    YTDLP_ASSET_NAME="yt-dlp.exe"
    QJS_ASSET_NAME="qjs-windows-x86_64.exe"
    FFMPEG_ARCHIVE_NAME="ffmpeg-master-latest-win64-gpl-shared.zip"
    FFMPEG_ARCHIVE_TYPE="zip"
    ;;
  macos-universal)
    YTDLP_ASSET_NAME="yt-dlp_macos"
    QJS_ASSET_NAME="qjs-darwin-arm64"
    ;;
  *)
    echo "Unsupported target: ${TARGET}" >&2
    usage >&2
    exit 1
    ;;
esac

OUT_DIR="${ROOT_DIR}/vendor/bin/${TARGET}"
BUNDLE_DIR="${OUT_DIR}/ffmpeg-bundle"
TMP_DIR="${ROOT_DIR}/vendor/tmp/${TARGET}"
mkdir -p "${OUT_DIR}"

cleanup() {
  rm -rf "${TMP_DIR}"
}
trap cleanup EXIT
rm -rf "${TMP_DIR}"
mkdir -p "${TMP_DIR}"

echo "==> Target: ${TARGET}"

YTDLP_OUT="${OUT_DIR}/yt-dlp${EXT}"
if [[ ! -f "${YTDLP_OUT}" ]]; then
  resolve_verified_release_asset \
    "yt-dlp/yt-dlp" \
    "${YTDLP_ASSET_NAME}" \
    "releases/latest" \
    "${YTDLP_TAG:-}" \
    "YTDLP_TAG" \
    "${YTDLP_SHA256:-}" \
    "YTDLP_SHA256" \
    "SHA2-256SUMS" \
    "0"
  echo "==> yt-dlp ${RESOLVED_TAG} expected SHA-256 (${RESOLVED_SOURCE}): ${RESOLVED_SHA256}"

  YTDLP_TMP="${TMP_DIR}/yt-dlp${EXT}.download"
  download_and_verify "${RESOLVED_URL}" "${YTDLP_TMP}" "${RESOLVED_SHA256}" "${YTDLP_ASSET_NAME}"
  if [[ -z "${EXT}" ]]; then
    chmod +x "${YTDLP_TMP}"
  fi
  mv -f "${YTDLP_TMP}" "${YTDLP_OUT}"
else
  if [[ -n "${YTDLP_SHA256:-}" ]]; then
    EXPECTED_YTDLP_SHA="$(validate_sha256_hex "${YTDLP_SHA256}" "YTDLP_SHA256")"
    ACTUAL_YTDLP_SHA="$(compute_sha256 "${YTDLP_OUT}")"
    if [[ "${ACTUAL_YTDLP_SHA}" != "${EXPECTED_YTDLP_SHA}" ]]; then
      echo "ERROR: Existing yt-dlp${EXT} SHA-256 mismatch: expected ${EXPECTED_YTDLP_SHA}, got ${ACTUAL_YTDLP_SHA}." >&2
      exit 1
    fi
  fi
  echo "==> yt-dlp${EXT} already present at ${YTDLP_OUT}"
fi

QJS_OUT="${OUT_DIR}/qjs${EXT}"
if [[ ! -f "${QJS_OUT}" && -n "${QJS_ASSET_NAME}" ]]; then
  resolve_verified_release_asset \
    "quickjs-ng/quickjs" \
    "${QJS_ASSET_NAME}" \
    "releases/latest" \
    "${QJS_TAG:-}" \
    "QJS_TAG" \
    "${QJS_SHA256:-}" \
    "QJS_SHA256" \
    "" \
    "1"
  echo "==> quickjs-ng ${RESOLVED_TAG} expected SHA-256 (${RESOLVED_SOURCE}): ${RESOLVED_SHA256}"

  QJS_TMP="${TMP_DIR}/qjs${EXT}.download"
  download_and_verify "${RESOLVED_URL}" "${QJS_TMP}" "${RESOLVED_SHA256}" "${QJS_ASSET_NAME}"
  if [[ -z "${EXT}" ]]; then
    chmod +x "${QJS_TMP}"
  fi
  mv -f "${QJS_TMP}" "${QJS_OUT}"
else
  if [[ -f "${QJS_OUT}" && -n "${QJS_SHA256:-}" ]]; then
    EXPECTED_QJS_SHA="$(validate_sha256_hex "${QJS_SHA256}" "QJS_SHA256")"
    ACTUAL_QJS_SHA="$(compute_sha256 "${QJS_OUT}")"
    if [[ "${ACTUAL_QJS_SHA}" != "${EXPECTED_QJS_SHA}" ]]; then
      echo "ERROR: Existing qjs${EXT} SHA-256 mismatch: expected ${EXPECTED_QJS_SHA}, got ${ACTUAL_QJS_SHA}." >&2
      exit 1
    fi
  fi
  echo "==> qjs${EXT} already present at ${QJS_OUT}"
fi

FFMPEG_OUT="${BUNDLE_DIR}/bin/ffmpeg${EXT}"
FFPROBE_OUT="${BUNDLE_DIR}/bin/ffprobe${EXT}"
if [[ ! -f "${FFMPEG_OUT}" || ! -f "${FFPROBE_OUT}" ]]; then
  if [[ -z "${FFMPEG_ARCHIVE_NAME}" ]]; then
    echo "Please place ffmpeg and ffprobe inside ${BUNDLE_DIR}/bin/" >&2
    exit 1
  fi

  resolve_verified_release_asset \
    "BtbN/FFmpeg-Builds" \
    "${FFMPEG_ARCHIVE_NAME}" \
    "releases/tags/latest" \
    "${FFMPEG_TAG:-}" \
    "FFMPEG_TAG" \
    "${FFMPEG_SHA256:-}" \
    "FFMPEG_SHA256" \
    "checksums.sha256" \
    "0"
  echo "==> FFmpeg-Builds ${RESOLVED_TAG} expected SHA-256 (${RESOLVED_SOURCE}): ${RESOLVED_SHA256}"

  EXTRACT_DIR="${TMP_DIR}/ffmpeg-extract"
  STAGED_BUNDLE_DIR="${TMP_DIR}/ffmpeg-bundle"
  mkdir -p "${EXTRACT_DIR}" "${STAGED_BUNDLE_DIR}/bin"

  if [[ "${FFMPEG_ARCHIVE_TYPE}" == "tar.xz" ]]; then
    ARCHIVE="${TMP_DIR}/ffmpeg.tar.xz"
    download_and_verify "${RESOLVED_URL}" "${ARCHIVE}" "${RESOLVED_SHA256}" "${FFMPEG_ARCHIVE_NAME}"
    echo "==> Extracting ffmpeg, ffprobe and shared libraries..."
    tar -xJf "${ARCHIVE}" -C "${EXTRACT_DIR}"

    ROOT_EXTRACTED="$(find "${EXTRACT_DIR}" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
    if [[ -z "${ROOT_EXTRACTED}" || ! -f "${ROOT_EXTRACTED}/bin/ffmpeg" || ! -f "${ROOT_EXTRACTED}/bin/ffprobe" ]]; then
      echo "ERROR: Failed to locate ffmpeg/ffprobe inside extracted archive." >&2
      exit 1
    fi
    cp -a "${ROOT_EXTRACTED}/bin/ffmpeg" "${STAGED_BUNDLE_DIR}/bin/ffmpeg"
    cp -a "${ROOT_EXTRACTED}/bin/ffprobe" "${STAGED_BUNDLE_DIR}/bin/ffprobe"
    chmod +x "${STAGED_BUNDLE_DIR}/bin/ffmpeg" "${STAGED_BUNDLE_DIR}/bin/ffprobe"

    if [[ -d "${ROOT_EXTRACTED}/lib" ]]; then
      mkdir -p "${STAGED_BUNDLE_DIR}/lib"
      find "${ROOT_EXTRACTED}/lib" -maxdepth 1 \( -name '*.so' -o -name '*.so.*' \) -exec cp -a {} "${STAGED_BUNDLE_DIR}/lib/" \;
    fi
  elif [[ "${FFMPEG_ARCHIVE_TYPE}" == "zip" ]]; then
    if ! command -v unzip >/dev/null 2>&1; then
      echo "unzip is required to extract Windows ffmpeg archive." >&2
      exit 1
    fi
    ARCHIVE="${TMP_DIR}/ffmpeg.zip"
    download_and_verify "${RESOLVED_URL}" "${ARCHIVE}" "${RESOLVED_SHA256}" "${FFMPEG_ARCHIVE_NAME}"
    echo "==> Extracting ffmpeg.exe, ffprobe.exe and DLLs..."
    unzip -o -q "${ARCHIVE}" -d "${EXTRACT_DIR}"

    ROOT_EXTRACTED="$(find "${EXTRACT_DIR}" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
    if [[ -z "${ROOT_EXTRACTED}" || ! -f "${ROOT_EXTRACTED}/bin/ffmpeg.exe" || ! -f "${ROOT_EXTRACTED}/bin/ffprobe.exe" ]]; then
      echo "ERROR: Failed to locate ffmpeg.exe/ffprobe.exe inside extracted archive." >&2
      exit 1
    fi
    cp -a "${ROOT_EXTRACTED}/bin/ffmpeg.exe" "${STAGED_BUNDLE_DIR}/bin/ffmpeg.exe"
    cp -a "${ROOT_EXTRACTED}/bin/ffprobe.exe" "${STAGED_BUNDLE_DIR}/bin/ffprobe.exe"
    find "${ROOT_EXTRACTED}/bin" -maxdepth 1 -iname '*.dll' -exec cp -a {} "${STAGED_BUNDLE_DIR}/bin/" \;
  else
    echo "Unsupported archive type: ${FFMPEG_ARCHIVE_TYPE}" >&2
    exit 1
  fi

  rm -rf "${BUNDLE_DIR}"
  mv "${STAGED_BUNDLE_DIR}" "${BUNDLE_DIR}"
else
  echo "==> ffmpeg-bundle already present at ${BUNDLE_DIR}"
fi

# Clean up legacy standalone static ffmpeg if present
rm -f "${OUT_DIR}/ffmpeg${EXT}" "${OUT_DIR}/ffprobe${EXT}"

echo "==> Bundled binaries ready:"
ls -lh "${OUT_DIR}"
ls -lh "${BUNDLE_DIR}/bin"
if [[ -d "${BUNDLE_DIR}/lib" ]]; then
  ls -lh "${BUNDLE_DIR}/lib"
fi
