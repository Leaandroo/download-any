package io.github.leaandroo.downloadany.core

import android.content.Context
import android.webkit.CookieManager
import java.io.File
import java.util.Locale

object CookiesManager {

    private const val NETSCAPE_HEADER = "# Netscape HTTP Cookie File\n"
    private const val COOKIE_EXPIRY = "2147483647"
    private const val MIN_VALID_COOKIE_FILE_BYTES = 30L

    private val SITE_COOKIE_SOURCES = listOf(
        "https://www.youtube.com" to ".youtube.com",
        "https://youtube.com" to ".youtube.com",
        "https://accounts.google.com" to ".accounts.google.com",
        "https://google.com" to ".google.com",
        "https://x.com" to ".x.com",
        "https://twitter.com" to ".twitter.com",
        "https://www.instagram.com" to ".instagram.com",
        "https://instagram.com" to ".instagram.com",
    )

    fun cookiesFile(context: Context): File = File(context.filesDir, "cookies.txt")

    fun hasSavedCookies(context: Context): Boolean {
        val file = cookiesFile(context)
        return file.isFile && file.length() > MIN_VALID_COOKIE_FILE_BYTES
    }

    fun cookiesFilePath(context: Context): String? {
        return if (hasSavedCookies(context)) cookiesFile(context).absolutePath else null
    }

    fun buildNetscapeCookiesFile(domainCookies: Map<String, String>): String {
        val entries = LinkedHashMap<Pair<String, String>, String>()

        for ((rawDomain, rawHeader) in domainCookies) {
            val domain = normalizeDomain(rawDomain) ?: continue
            if (rawHeader.isBlank()) continue

            for (part in rawHeader.split(';')) {
                val trimmed = part.trim()
                val eqIndex = trimmed.indexOf('=')
                if (eqIndex <= 0) continue

                val name = trimmed.substring(0, eqIndex).trim()
                val value = trimmed.substring(eqIndex + 1).trim()
                if (name.isEmpty() || name.any { it.isWhitespace() }) continue
                if (value.any { it == '\n' || it == '\r' || it == '\t' }) continue

                entries[domain to name] = value
            }
        }

        val sb = StringBuilder(NETSCAPE_HEADER)
        for ((key, value) in entries) {
            val (domain, name) = key
            sb.append(domain)
                .append('\t')
                .append("TRUE")
                .append('\t')
                .append('/')
                .append('\t')
                .append("TRUE")
                .append('\t')
                .append(COOKIE_EXPIRY)
                .append('\t')
                .append(name)
                .append('\t')
                .append(value)
                .append('\n')
        }
        return sb.toString()
    }

    fun saveCookiesFromWebView(context: Context): Int {
        val cookieManager = CookieManager.getInstance()
        cookieManager.flush()

        val collected = LinkedHashMap<String, String>()
        for ((url, domain) in SITE_COOKIE_SOURCES) {
            val header = cookieManager.getCookie(url)?.trim().orEmpty()
            if (header.isNotEmpty()) {
                val existing = collected[domain]
                collected[domain] = if (existing.isNullOrEmpty()) {
                    header
                } else {
                    "$existing; $header"
                }
            }
        }

        val content = buildNetscapeCookiesFile(collected)
        val count = content.lineSequence()
            .count { line -> line.isNotBlank() && !line.startsWith('#') }

        val target = cookiesFile(context)
        if (count > 0) {
            target.writeText(content, Charsets.UTF_8)
        } else {
            runCatching { target.delete() }
        }
        return count
    }

    fun clearSavedCookies(context: Context) {
        runCatching { cookiesFile(context).delete() }
        runCatching {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeAllCookies(null)
            cookieManager.flush()
        }
    }

    private fun normalizeDomain(rawDomain: String): String? {
        val cleaned = rawDomain.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
            .lowercase(Locale.ROOT)
        if (cleaned.isEmpty() || !cleaned.contains('.')) return null
        return if (cleaned.startsWith('.')) cleaned else ".$cleaned"
    }
}
