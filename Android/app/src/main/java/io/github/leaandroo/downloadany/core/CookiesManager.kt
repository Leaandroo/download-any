package io.github.leaandroo.downloadany.core

import android.content.Context
import android.webkit.CookieManager
import java.io.File
import java.io.IOException
import java.util.Locale

object CookiesManager {

    internal const val COOKIES_FILE_NAME = "cookies.txt"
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

    fun cookiesFile(context: Context): File =
        resolveCookiesFile(context.noBackupFilesDir, context.filesDir)

    fun hasSavedCookies(context: Context): Boolean {
        val file = cookiesFile(context)
        return isValidCookiesFile(file)
    }

    fun cookiesFilePath(context: Context): String? {
        val file = cookiesFile(context)
        return if (isValidCookiesFile(file)) file.absolutePath else null
    }

    internal fun resolveCookiesFile(noBackupDir: File, legacyFilesDir: File): File {
        val target = File(noBackupDir, COOKIES_FILE_NAME)
        val legacy = File(legacyFilesDir, COOKIES_FILE_NAME)

        if (legacy.isFile && legacy.absoluteFile != target.absoluteFile) {
            if (!isValidCookiesFile(target) && isValidCookiesFile(legacy)) {
                val migrated = runCatching {
                    val content = legacy.readText(Charsets.UTF_8)
                    writeFileAtomically(target, content)
                }.isSuccess
                if (migrated) {
                    runCatching { legacy.delete() }
                }
            } else {
                // Either target is already populated or legacy is empty/invalid: remove backup-eligible copy.
                runCatching { legacy.delete() }
            }
        }

        return target
    }

    internal fun writeFileAtomically(target: File, content: String) {
        val parent = target.parentFile ?: throw IOException("Missing parent directory for ${target.name}")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Could not create directory ${parent.absolutePath}")
        }

        val tmpFile = File.createTempFile(".cookies-", ".tmp", parent)
        try {
            restrictOwnerOnlyPermissions(tmpFile)
            tmpFile.writeText(content, Charsets.UTF_8)

            if (!tmpFile.renameTo(target)) {
                if (!target.exists() || !target.delete() || !tmpFile.renameTo(target)) {
                    throw IOException("Could not replace ${target.name} atomically")
                }
            }
            restrictOwnerOnlyPermissions(target)
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }
    }

    internal fun clearCookiesFiles(noBackupDir: File, legacyFilesDir: File) {
        runCatching { File(noBackupDir, COOKIES_FILE_NAME).delete() }
        runCatching { File(legacyFilesDir, COOKIES_FILE_NAME).delete() }
    }

    /**
     * Builds a Netscape HTTP Cookie File from domain -> Cookie header mappings.
     *
     * Entries whose domain, name, or value contain `\r`, `\n`, `\t`, `\u0000` (or other
     * ISO control characters), or whose domain/name contain whitespace, are discarded to
     * prevent Netscape record/column injection.
     */
    fun buildNetscapeCookiesFile(domainCookies: Map<String, String>): String {
        val entries = LinkedHashMap<Pair<String, String>, String>()

        for ((rawDomain, rawHeader) in domainCookies) {
            val domain = normalizeDomain(rawDomain) ?: continue
            if (rawHeader.isBlank()) continue

            for (part in rawHeader.split(';')) {
                if (containsForbiddenNetscapeChar(part)) continue
                val trimmed = part.trim(' ')
                val eqIndex = trimmed.indexOf('=')
                if (eqIndex <= 0) continue

                val name = trimmed.substring(0, eqIndex).trim(' ')
                val value = trimmed.substring(eqIndex + 1).trim(' ')
                if (name.isEmpty() || name.any { it.isWhitespace() } || containsForbiddenNetscapeChar(name)) {
                    continue
                }
                if (containsForbiddenNetscapeChar(value)) continue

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

        val target = File(context.noBackupFilesDir, COOKIES_FILE_NAME)
        if (count > 0) {
            writeFileAtomically(target, content)
            runCatching { File(context.filesDir, COOKIES_FILE_NAME).delete() }
        } else {
            clearCookiesFiles(context.noBackupFilesDir, context.filesDir)
        }
        return count
    }

    fun clearSavedCookies(context: Context) {
        clearCookiesFiles(context.noBackupFilesDir, context.filesDir)
        runCatching {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeAllCookies(null)
            cookieManager.flush()
        }
    }

    private fun isValidCookiesFile(file: File): Boolean =
        file.isFile && file.length() > MIN_VALID_COOKIE_FILE_BYTES

    private fun restrictOwnerOnlyPermissions(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }

    private fun containsForbiddenNetscapeChar(text: String): Boolean =
        text.any { ch ->
            ch == '\r' || ch == '\n' || ch == '\t' || ch == '\u0000' || Character.isISOControl(ch)
        }

    private fun normalizeDomain(rawDomain: String): String? {
        if (containsForbiddenNetscapeChar(rawDomain)) return null
        val cleaned = rawDomain.trim(' ')
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
            .lowercase(Locale.ROOT)
        if (cleaned.isEmpty() || !cleaned.contains('.') || cleaned.startsWith('#') || cleaned.any { it.isWhitespace() }) {
            return null
        }
        return if (cleaned.startsWith('.')) cleaned else ".$cleaned"
    }
}
