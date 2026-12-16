package io.github.leaandroo.downloadany.core

import android.content.Context

data class ChangelogVersionSection(
    val version: String,
    val items: List<String>,
)

data class ChangelogRelease(
    val version: String,
    val sections: List<ChangelogVersionSection>,
)

object ChangelogParser {

    private fun versionMinorSeries(version: String): Pair<Long, Long>? {
        val core = version.trim()
            .trimStart('v', 'V')
            .substringBefore('-')
            .substringBefore('+')
        val parts = core.split('.')
        if (parts.size < 2) return null
        val major = parts[0].toLongOrNull() ?: return null
        val minor = parts[1].toLongOrNull() ?: return null
        return major to minor
    }

    private fun parseAllSections(markdown: String): List<ChangelogVersionSection> {
        val sections = mutableListOf<ChangelogVersionSection>()
        var currentVersion: String? = null
        val currentItems = mutableListOf<String>()

        for (rawLine in markdown.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("## ")) {
                val existingVersion = currentVersion
                if (existingVersion != null && currentItems.isNotEmpty()) {
                    sections.add(
                        ChangelogVersionSection(
                            version = existingVersion,
                            items = currentItems.toList(),
                        ),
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

        val finalVersion = currentVersion
        if (finalVersion != null && currentItems.isNotEmpty()) {
            sections.add(
                ChangelogVersionSection(
                    version = finalVersion,
                    items = currentItems.toList(),
                ),
            )
        }
        return sections
    }

    fun parseLatestRelease(markdown: String): ChangelogRelease? {
        val all = parseAllSections(markdown)
        val first = all.firstOrNull() ?: return null
        val targetSeries = versionMinorSeries(first.version)
        val grouped = if (targetSeries != null) {
            all.filter { versionMinorSeries(it.version) == targetSeries }
        } else {
            listOf(first)
        }
        if (grouped.isEmpty()) return null
        return ChangelogRelease(
            version = first.version,
            sections = grouped,
        )
    }

    fun loadLatestFromAssets(context: Context): ChangelogRelease? {
        val raw = runCatching {
            context.assets.open("CHANGELOG.md").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull() ?: return null
        return parseLatestRelease(raw)
    }
}
