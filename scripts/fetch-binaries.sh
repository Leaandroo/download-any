#!/usr/bin/env bash
set -euo pipefail

# Downloads standalone yt-dlp, QuickJS (qjs), and shared ffmpeg+ffprobe bundles into
# vendor/bin/<target>/ so Cargo's build.rs can compress and embed them into the executable.
#
# Usage:
#   ./scripts/fetch-binaries.sh
#   ./scripts/fetch-binaries.sh --target linux-x86_64
#   ./scripts/fetch-binaries.sh --target windows-x86_64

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

TARGET="${TARGET_ARG:-$(detect_host_target)}"

EXT=""
FFMPEG_ARCHIVE_TYPE=""
FFMPEG_URL=""
QJS_URL=""

case "${TARGET}" in
  linux-x86_64)
    YTDLP_URL="https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_linux"
    FFMPEG_URL="https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-linux64-gpl-shared.tar.xz"
    FFMPEG_ARCHIVE_TYPE="tar.xz"
    QJS_URL="https://github.com/quickjs-ng/quickjs/releases/latest/download/qjs-linux-x86_64"
    ;;
  linux-aarch64)
    YTDLP_URL="https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_linux_aarch64"
    FFMPEG_URL="https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-linuxarm64-gpl-shared.tar.xz"
    FFMPEG_ARCHIVE_TYPE="tar.xz"
    QJS_URL="https://github.com/quickjs-ng/quickjs/releases/latest/download/qjs-linux-aarch64"
    ;;
  windows-x86_64)
    EXT=".exe"
    YTDLP_URL="https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe"
    FFMPEG_URL="https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl-shared.zip"
    FFMPEG_ARCHIVE_TYPE="zip"
    QJS_URL="https://github.com/quickjs-ng/quickjs/releases/latest/download/qjs-windows-x86_64.exe"
    ;;
  macos-universal)
    YTDLP_URL="https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_macos"
    QJS_URL="https://github.com/quickjs-ng/quickjs/releases/latest/download/qjs-darwin-arm64"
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

echo "==> Target: ${TARGET}"

YTDLP_OUT="${OUT_DIR}/yt-dlp${EXT}"
if [[ ! -f "${YTDLP_OUT}" ]]; then
  echo "==> Downloading standalone yt-dlp from ${YTDLP_URL}..."
  curl -fL --progress-bar "${YTDLP_URL}" -o "${YTDLP_OUT}"
  if [[ -z "${EXT}" ]]; then
    chmod +x "${YTDLP_OUT}"
  fi
else
  echo "==> yt-dlp${EXT} already present at ${YTDLP_OUT}"
fi

QJS_OUT="${OUT_DIR}/qjs${EXT}"
if [[ ! -f "${QJS_OUT}" && -n "${QJS_URL}" ]]; then
  echo "==> Downloading QuickJS (qjs) from ${QJS_URL}..."
  curl -fL --progress-bar "${QJS_URL}" -o "${QJS_OUT}"
  if [[ -z "${EXT}" ]]; then
    chmod +x "${QJS_OUT}"
  fi
else
  echo "==> qjs${EXT} already present at ${QJS_OUT}"
fi

FFMPEG_OUT="${BUNDLE_DIR}/bin/ffmpeg${EXT}"
FFPROBE_OUT="${BUNDLE_DIR}/bin/ffprobe${EXT}"
if [[ ! -f "${FFMPEG_OUT}" || ! -f "${FFPROBE_OUT}" ]]; then
  if [[ -z "${FFMPEG_URL}" ]]; then
    echo "Please place ffmpeg and ffprobe inside ${BUNDLE_DIR}/bin/" >&2
    exit 1
  fi

  rm -rf "${TMP_DIR}" "${BUNDLE_DIR}"
  mkdir -p "${TMP_DIR}" "${BUNDLE_DIR}/bin"

  if [[ "${FFMPEG_ARCHIVE_TYPE}" == "tar.xz" ]]; then
    ARCHIVE="${TMP_DIR}/ffmpeg.tar.xz"
    echo "==> Downloading shared ffmpeg+ffprobe from ${FFMPEG_URL}..."
    curl -fL --progress-bar "${FFMPEG_URL}" -o "${ARCHIVE}"
    echo "==> Extracting ffmpeg, ffprobe and shared libraries..."
    tar -xJf "${ARCHIVE}" -C "${TMP_DIR}"

    ROOT_EXTRACTED="$(find "${TMP_DIR}" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
    cp -a "${ROOT_EXTRACTED}/bin/ffmpeg" "${BUNDLE_DIR}/bin/ffmpeg"
    cp -a "${ROOT_EXTRACTED}/bin/ffprobe" "${BUNDLE_DIR}/bin/ffprobe"
    chmod +x "${BUNDLE_DIR}/bin/ffmpeg" "${BUNDLE_DIR}/bin/ffprobe"

    if [[ -d "${ROOT_EXTRACTED}/lib" ]]; then
      mkdir -p "${BUNDLE_DIR}/lib"
      find "${ROOT_EXTRACTED}/lib" -maxdepth 1 \( -name '*.so' -o -name '*.so.*' \) -exec cp -a {} "${BUNDLE_DIR}/lib/" \;
    fi
  elif [[ "${FFMPEG_ARCHIVE_TYPE}" == "zip" ]]; then
    if ! command -v unzip >/dev/null 2>&1; then
      echo "unzip is required to extract Windows ffmpeg archive." >&2
      exit 1
    fi
    ARCHIVE="${TMP_DIR}/ffmpeg.zip"
    echo "==> Downloading shared ffmpeg+ffprobe from ${FFMPEG_URL}..."
    curl -fL --progress-bar "${FFMPEG_URL}" -o "${ARCHIVE}"
    echo "==> Extracting ffmpeg.exe, ffprobe.exe and DLLs..."
    unzip -o -q "${ARCHIVE}" -d "${TMP_DIR}"

    ROOT_EXTRACTED="$(find "${TMP_DIR}" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
    cp -a "${ROOT_EXTRACTED}/bin/ffmpeg.exe" "${BUNDLE_DIR}/bin/ffmpeg.exe"
    cp -a "${ROOT_EXTRACTED}/bin/ffprobe.exe" "${BUNDLE_DIR}/bin/ffprobe.exe"
    find "${ROOT_EXTRACTED}/bin" -maxdepth 1 -iname '*.dll' -exec cp -a {} "${BUNDLE_DIR}/bin/" \;
  else
    echo "Unsupported archive type: ${FFMPEG_ARCHIVE_TYPE}" >&2
    exit 1
  fi

  rm -rf "${TMP_DIR}"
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
