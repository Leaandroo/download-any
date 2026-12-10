#!/usr/bin/env bash
set -euo pipefail

# Downloads standalone yt-dlp and static ffmpeg binaries into vendor/bin/<target>/
# so that Cargo's build.rs can compress and embed them directly into the Rust executable.
#
# Usage:
#   ./scripts/fetch-binaries.sh [--target <linux-x86_64|linux-aarch64|windows-x86_64|macos-universal>]
#   ./scripts/fetch-binaries.sh [<target>]

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REQUESTED_TARGET=""

usage() {
  cat <<EOF
Usage: $0 [--target <target>] [<target>]

Supported targets:
  linux-x86_64
  linux-aarch64
  windows-x86_64
  macos-universal

When no target is specified, the host OS and architecture are detected automatically.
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
      REQUESTED_TARGET="$2"
      shift 2
      ;;
    --target=*)
      REQUESTED_TARGET="${1#*=}"
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 1
      ;;
    *)
      if [[ -n "${REQUESTED_TARGET}" ]]; then
        echo "Unexpected extra argument: $1" >&2
        usage >&2
        exit 1
      fi
      REQUESTED_TARGET="$1"
      shift
      ;;
  esac
done

if [[ -n "${REQUESTED_TARGET}" ]]; then
  TARGET="${REQUESTED_TARGET}"
else
  OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
  ARCH="$(uname -m)"
  case "${OS}-${ARCH}" in
    linux-x86_64)
      TARGET="linux-x86_64"
      ;;
    linux-aarch64|linux-arm64)
      TARGET="linux-aarch64"
      ;;
    darwin-*)
      TARGET="macos-universal"
      ;;
    mingw*-*|msys*-*|cygwin*-*)
      TARGET="windows-x86_64"
      ;;
    *)
      echo "Unsupported host platform: ${OS}-${ARCH}" >&2
      exit 1
      ;;
  esac
fi

EXT=""
ARCHIVE_KIND=""
case "${TARGET}" in
  linux-x86_64)
    YTDLP_URL="https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_linux"
    FFMPEG_URL="https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-linux64-gpl.tar.xz"
    ARCHIVE_KIND="tar.xz"
    ;;
  linux-aarch64)
    YTDLP_URL="https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_linux_aarch64"
    FFMPEG_URL="https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-linuxarm64-gpl.tar.xz"
    ARCHIVE_KIND="tar.xz"
    ;;
  windows-x86_64)
    EXT=".exe"
    YTDLP_URL="https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe"
    FFMPEG_URL="https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl.zip"
    ARCHIVE_KIND="zip"
    ;;
  macos-universal)
    YTDLP_URL="https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_macos"
    FFMPEG_URL=""
    ;;
  *)
    echo "Unsupported target: ${TARGET}" >&2
    usage >&2
    exit 1
    ;;
esac

OUT_DIR="${ROOT_DIR}/vendor/bin/${TARGET}"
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
  echo "==> yt-dlp already present at ${YTDLP_OUT}"
fi

FFMPEG_OUT="${OUT_DIR}/ffmpeg${EXT}"
FFPROBE_OUT="${OUT_DIR}/ffprobe${EXT}"
if [[ ! -f "${FFMPEG_OUT}" ]]; then
  if [[ -z "${FFMPEG_URL}" ]]; then
    echo "Please place a static ffmpeg binary in ${OUT_DIR}/" >&2
    exit 1
  fi
  rm -rf "${TMP_DIR}"
  mkdir -p "${TMP_DIR}"

  echo "==> Downloading static ffmpeg from ${FFMPEG_URL}..."
  if [[ "${ARCHIVE_KIND}" == "zip" ]]; then
    ARCHIVE="${TMP_DIR}/ffmpeg.zip"
    curl -fL --progress-bar "${FFMPEG_URL}" -o "${ARCHIVE}"
    echo "==> Extracting ffmpeg${EXT}..."
    unzip -o -q "${ARCHIVE}" -d "${TMP_DIR}"
  else
    ARCHIVE="${TMP_DIR}/ffmpeg.tar.xz"
    curl -fL --progress-bar "${FFMPEG_URL}" -o "${ARCHIVE}"
    echo "==> Extracting ffmpeg${EXT}..."
    tar -xJf "${ARCHIVE}" -C "${TMP_DIR}"
  fi

  FFMPEG_BIN="$(find "${TMP_DIR}" -type f -name "ffmpeg${EXT}" -path "*/bin/ffmpeg${EXT}" | head -n 1)"
  if [[ -z "${FFMPEG_BIN}" ]]; then
    echo "Failed to locate ffmpeg${EXT} in downloaded archive" >&2
    rm -rf "${TMP_DIR}"
    exit 1
  fi
  cp "${FFMPEG_BIN}" "${FFMPEG_OUT}"
  if [[ -z "${EXT}" ]]; then
    chmod +x "${FFMPEG_OUT}"
  fi

  FFPROBE_BIN="$(find "${TMP_DIR}" -type f -name "ffprobe${EXT}" -path "*/bin/ffprobe${EXT}" | head -n 1 || true)"
  if [[ -n "${FFPROBE_BIN}" ]]; then
    cp "${FFPROBE_BIN}" "${FFPROBE_OUT}"
    if [[ -z "${EXT}" ]]; then
      chmod +x "${FFPROBE_OUT}"
    fi
  fi

  rm -rf "${TMP_DIR}"
else
  echo "==> ffmpeg already present at ${FFMPEG_OUT}"
fi

echo "==> Bundled binaries ready:"
ls -lh "${OUT_DIR}"
