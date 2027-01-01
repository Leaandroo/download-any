package io.github.leaandroo.downloadany.core

import android.content.Context
import android.content.SharedPreferences

class ConfigStore(context: Context) {

    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): DownloadConfig {
        val defaults = DownloadConfig()
        return DownloadConfig(
            mode = parseEnum(prefs.getString(KEY_MODE, null), defaults.mode),
            quality = parseEnum(prefs.getString(KEY_QUALITY, null), defaults.quality),
            videoContainer = parseEnum(
                prefs.getString(KEY_VIDEO_CONTAINER, null),
                defaults.videoContainer,
            ),
            audioFormat = parseEnum(
                prefs.getString(KEY_AUDIO_FORMAT, null),
                defaults.audioFormat,
            ),
            outputTreeUri = prefs.getString(KEY_OUTPUT_TREE_URI, defaults.outputTreeUri)
                ?: defaults.outputTreeUri,
            outputFolderLabel = prefs.getString(KEY_OUTPUT_FOLDER_LABEL, defaults.outputFolderLabel)
                ?.ifBlank { defaults.outputFolderLabel }
                ?: defaults.outputFolderLabel,
            outputTemplate = prefs.getString(KEY_OUTPUT_TEMPLATE, defaults.outputTemplate)
                ?: defaults.outputTemplate,
            downloadSubtitles = prefs.getBoolean(KEY_DOWNLOAD_SUBTITLES, defaults.downloadSubtitles),
            embedSubtitles = prefs.getBoolean(KEY_EMBED_SUBTITLES, defaults.embedSubtitles),
            subtitleLangs = prefs.getString(KEY_SUBTITLE_LANGS, defaults.subtitleLangs)
                ?: defaults.subtitleLangs,
            embedThumbnail = prefs.getBoolean(KEY_EMBED_THUMBNAIL, defaults.embedThumbnail),
            embedMetadata = prefs.getBoolean(KEY_EMBED_METADATA, defaults.embedMetadata),
            sponsorblockRemove = prefs.getBoolean(
                KEY_SPONSORBLOCK_REMOVE,
                defaults.sponsorblockRemove,
            ),
            rateLimit = prefs.getString(KEY_RATE_LIMIT, defaults.rateLimit) ?: defaults.rateLimit,
            extraArgs = prefs.getString(KEY_EXTRA_ARGS, defaults.extraArgs) ?: defaults.extraArgs,
            autoDeleteAfter = parseEnum(
                prefs.getString(KEY_AUTO_DELETE_AFTER, null),
                defaults.autoDeleteAfter,
            ),
            autoDetectClipboard = prefs.getBoolean(
                KEY_AUTO_DETECT_CLIPBOARD,
                defaults.autoDetectClipboard,
            ),
            maxConcurrentDownloads = prefs.getInt(
                KEY_MAX_CONCURRENT_DOWNLOADS,
                defaults.maxConcurrentDownloads,
            ).coerceIn(
                DownloadConfig.MIN_CONCURRENT_DOWNLOADS,
                DownloadConfig.MAX_CONCURRENT_DOWNLOADS,
            ),
            lastSeenChangelogVersion = prefs.getString(
                KEY_LAST_SEEN_CHANGELOG_VERSION,
                defaults.lastSeenChangelogVersion,
            ) ?: defaults.lastSeenChangelogVersion,
        )
    }

    fun save(config: DownloadConfig) {
        prefs.edit().apply {
            putString(KEY_MODE, config.mode.name)
            putString(KEY_QUALITY, config.quality.name)
            putString(KEY_VIDEO_CONTAINER, config.videoContainer.name)
            putString(KEY_AUDIO_FORMAT, config.audioFormat.name)
            putString(KEY_OUTPUT_TREE_URI, config.outputTreeUri)
            putString(KEY_OUTPUT_FOLDER_LABEL, config.outputFolderLabel)
            putString(KEY_OUTPUT_TEMPLATE, config.outputTemplate)
            putBoolean(KEY_DOWNLOAD_SUBTITLES, config.downloadSubtitles)
            putBoolean(KEY_EMBED_SUBTITLES, config.embedSubtitles)
            putString(KEY_SUBTITLE_LANGS, config.subtitleLangs)
            putBoolean(KEY_EMBED_THUMBNAIL, config.embedThumbnail)
            putBoolean(KEY_EMBED_METADATA, config.embedMetadata)
            putBoolean(KEY_SPONSORBLOCK_REMOVE, config.sponsorblockRemove)
            putString(KEY_RATE_LIMIT, config.rateLimit)
            putString(KEY_EXTRA_ARGS, config.extraArgs)
            putString(KEY_AUTO_DELETE_AFTER, config.autoDeleteAfter.name)
            putBoolean(KEY_AUTO_DETECT_CLIPBOARD, config.autoDetectClipboard)
            putInt(KEY_MAX_CONCURRENT_DOWNLOADS, config.effectiveMaxConcurrentDownloads())
            putString(KEY_LAST_SEEN_CHANGELOG_VERSION, config.lastSeenChangelogVersion)
        }.apply()
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, default: T): T {
        if (raw.isNullOrBlank()) return default
        return try {
            enumValueOf<T>(raw)
        } catch (_: IllegalArgumentException) {
            default
        }
    }

    companion object {
        private const val PREFS_NAME = "download_any_config"
        private const val KEY_MODE = "mode"
        private const val KEY_QUALITY = "quality"
        private const val KEY_VIDEO_CONTAINER = "video_container"
        private const val KEY_AUDIO_FORMAT = "audio_format"
        private const val KEY_OUTPUT_TREE_URI = "output_tree_uri"
        private const val KEY_OUTPUT_FOLDER_LABEL = "output_folder_label"
        private const val KEY_OUTPUT_TEMPLATE = "output_template"
        private const val KEY_DOWNLOAD_SUBTITLES = "download_subtitles"
        private const val KEY_EMBED_SUBTITLES = "embed_subtitles"
        private const val KEY_SUBTITLE_LANGS = "subtitle_langs"
        private const val KEY_EMBED_THUMBNAIL = "embed_thumbnail"
        private const val KEY_EMBED_METADATA = "embed_metadata"
        private const val KEY_SPONSORBLOCK_REMOVE = "sponsorblock_remove"
        private const val KEY_RATE_LIMIT = "rate_limit"
        private const val KEY_EXTRA_ARGS = "extra_args"
        private const val KEY_AUTO_DELETE_AFTER = "auto_delete_after"
        private const val KEY_AUTO_DETECT_CLIPBOARD = "auto_detect_clipboard"
        private const val KEY_MAX_CONCURRENT_DOWNLOADS = "max_concurrent_downloads"
        private const val KEY_LAST_SEEN_CHANGELOG_VERSION = "last_seen_changelog_version"
    }
}
