package io.github.leaandroo.downloadany.core

enum class DownloadMode(val label: String) {
    VideoAndAudio("Auto"),
    AudioOnly("Audio"),
    VideoOnly("Sin audio"),
}

enum class VideoQuality(val label: String, val maxHeight: Int?) {
    Best("Máxima", null),
    P2160("4K (2160p)", 2160),
    P1440("2K (1440p)", 1440),
    P1080("1080p", 1080),
    P720("720p", 720),
    P480("480p", 480),
}

enum class VideoContainer(val label: String, val ext: String?) {
    Auto("Auto", null),
    Mp4("MP4", "mp4"),
    Mkv("MKV", "mkv"),
    Webm("WebM", "webm"),
    Gif("GIF", "gif"),
}

enum class AudioFormat(val label: String, val ytdlpValue: String) {
    Mp3("MP3", "mp3"),
    M4a("M4A", "m4a"),
    Opus("Opus", "opus"),
    Flac("FLAC", "flac"),
    Wav("WAV", "wav"),
}

enum class AutoDeleteAfter(val label: String, val maxAgeMillis: Long?) {
    Never("Nunca", null),
    OneDay("1 día", 86_400_000L),
    OneWeek("1 semana", 7L * 86_400_000L),
    OneMonth("1 mes", 30L * 86_400_000L),
}

data class DownloadConfig(
    val mode: DownloadMode = DownloadMode.VideoAndAudio,
    val quality: VideoQuality = VideoQuality.P1080,
    val videoContainer: VideoContainer = VideoContainer.Mp4,
    val audioFormat: AudioFormat = AudioFormat.Mp3,
    val outputTreeUri: String = "",
    val outputFolderLabel: String = "Descargas",
    val outputTemplate: String = "%(title)s [%(id)s].%(ext)s",
    val downloadSubtitles: Boolean = false,
    val embedSubtitles: Boolean = false,
    val subtitleLangs: String = "es,en",
    val embedThumbnail: Boolean = true,
    val embedMetadata: Boolean = true,
    val noPlaylist: Boolean = true,
    val sponsorblockRemove: Boolean = false,
    val rateLimit: String = "",
    val extraArgs: String = "",
    val autoDeleteAfter: AutoDeleteAfter = AutoDeleteAfter.Never,
    val autoDetectClipboard: Boolean = false,
    val maxConcurrentDownloads: Int = DEFAULT_MAX_CONCURRENT_DOWNLOADS,
    val lastSeenChangelogVersion: String = "",
) {
    fun effectiveMaxConcurrentDownloads(): Int =
        maxConcurrentDownloads.coerceIn(MIN_CONCURRENT_DOWNLOADS, MAX_CONCURRENT_DOWNLOADS)

    companion object {
        const val MIN_CONCURRENT_DOWNLOADS = 1
        const val DEFAULT_MAX_CONCURRENT_DOWNLOADS = 2
        const val MAX_CONCURRENT_DOWNLOADS = 4
    }
}
