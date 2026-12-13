package io.github.leaandroo.downloadany.core

import android.content.Context

data class ChangelogRelease(
    val version: String,
    val items: List<String>,
)

object ChangelogParser {

    fun parseLatestRelease(markdown: String): ChangelogRelease? {
        var currentVersion: String? = null
        val currentItems = mutableListOf<String>()

        for (rawLine in markdown.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("## ")) {
                val existingVersion = currentVersion
                if (existingVersion != null && currentItems.isNotEmpty()) {
                    return ChangelogRelease(
                        version = existingVersion,
                        items = currentItems.toList(),
                    )
                }
                val cleaned = line.removePrefix("## ").trim().trimStart('v', 'V').trim()
                currentVersion = cleaned.takeIf { it.isNotEmpty() }
                currentItems.clear()
                continue
            }

            if (currentVersion != null) {
                val item = when {
                    line.startsWith("- ") -> line.removePrefix("- ").trim()
                    line.startsWith("* ") -> line.removePrefix("* ").trim()
                    else -> ""
                }
                if (item.isNotEmpty()) {
                    currentItems.add(item)
                }
            }
        }

        val finalVersion = currentVersion ?: return null
        return if (currentItems.isNotEmpty()) {
            ChangelogRelease(version = finalVersion, items = currentItems.toList())
        } else {
            null
        }
    }

    fun loadLatestFromAssets(context: Context): ChangelogRelease? {
        val raw = runCatching {
            context.assets.open("CHANGELOG.md").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull() ?: return null
        return parseLatestRelease(raw)
    }
}
