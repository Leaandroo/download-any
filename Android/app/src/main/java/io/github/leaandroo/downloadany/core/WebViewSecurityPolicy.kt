package io.github.leaandroo.downloadany.core

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * Navigation security policy for the embedded login WebView.
 *
 * Pure JVM/Kotlin (no Android framework dependencies) so it can be unit-tested directly
 * on the JVM without Robolectric.
 */
object WebViewSecurityPolicy {

    private const val HTTPS_PREFIX = "https://"

    /**
     * Exact hostnames and base domains allowed for the login flows supported by
     * `WebViewLoginDialog` (YouTube/Google, X/Twitter, Instagram/Meta) and their
     * federated OAuth providers (Google, Facebook/Meta, Apple).
     */
    val ALLOWED_LOGIN_DOMAINS: Set<String> = setOf(
        // YouTube & Google OAuth
        "youtube.com",
        "google.com",
        "gstatic.com",
        "googleapis.com",
        // X / Twitter
        "x.com",
        "twitter.com",
        // Instagram & Meta / Facebook OAuth
        "instagram.com",
        "facebook.com",
        "meta.com",
        "fbcdn.net",
        // Apple OAuth ("Sign in with Apple" on X)
        "appleid.apple.com",
        "idmsa.apple.com",
    )

    private val HOST_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
    private val ALL_DIGITS_REGEX = Regex("^[0-9]+$")
    private val IPV4_REGEX = Regex("^(?:[0-9]{1,3}\\.){3}[0-9]{1,3}$")

    /**
     * Returns `true` only if [rawUrl] is a well-formed `https://` URL whose host matches
     * one of [allowedDomains] (exact match or valid subdomain), with no userinfo,
     * no IP literal, no non-standard port, and no parser-differential characters.
     */
    fun isAllowedNavigationUrl(
        rawUrl: String?,
        allowedDomains: Set<String> = ALLOWED_LOGIN_DOMAINS,
    ): Boolean {
        if (rawUrl.isNullOrEmpty() || allowedDomains.isEmpty()) return false
        if (containsControlChars(rawUrl)) return false
        if (!rawUrl.startsWith(HTTPS_PREFIX, ignoreCase = true)) return false

        val authorityEnd = findAuthorityEnd(rawUrl, HTTPS_PREFIX.length)
        val rawAuthority = rawUrl.substring(HTTPS_PREFIX.length, authorityEnd)
        if (rawAuthority.isEmpty()) return false

        // Reject userinfo, backslashes, percent-encoding, and whitespace in the authority
        // to eliminate parser differentials between java.net.URI and Chromium/WebView.
        if (rawAuthority.any { ch ->
                ch == '@' || ch == '\\' || ch == '%' || ch.isWhitespace()
            }
        ) {
            return false
        }

        // Also reject backslashes in the path before query/fragment (WHATWG treats '\' as '/').
        val pathAndRest = rawUrl.substring(authorityEnd)
        val queryOrFragmentStart = pathAndRest.indexOfFirst { it == '?' || it == '#' }
            .let { if (it == -1) pathAndRest.length else it }
        if (pathAndRest.substring(0, queryOrFragmentStart).contains('\\')) {
            return false
        }

        val uri = try {
            URI("$HTTPS_PREFIX$rawAuthority")
        } catch (_: URISyntaxException) {
            return false
        }

        if (uri.isOpaque) return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.rawUserInfo != null || uri.userInfo != null) return false

        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (host.isEmpty()) return false

        // Only allow default HTTPS port (omitted or explicit :443).
        if (uri.port != -1 && uri.port != 443) return false

        val normalizedAuthority = uri.rawAuthority?.lowercase(Locale.ROOT) ?: return false
        if (normalizedAuthority != host && normalizedAuthority != "$host:443") {
            return false
        }

        if (!isValidPublicHostname(host)) return false

        return allowedDomains.any { allowed ->
            val domain = allowed.trim().lowercase(Locale.ROOT)
            isValidPublicHostname(domain) && (host == domain || host.endsWith(".$domain"))
        }
    }

    /**
     * Convenience helper for `WebViewClient.shouldOverrideUrlLoading`:
     * returns `true` to block navigation and `false` to allow WebView to load [rawUrl].
     */
    fun shouldBlockNavigation(
        rawUrl: String?,
        allowedDomains: Set<String> = ALLOWED_LOGIN_DOMAINS,
    ): Boolean = !isAllowedNavigationUrl(rawUrl, allowedDomains)

    internal fun isIpLiteral(host: String): Boolean {
        if (host.isEmpty()) return true
        // IPv6 literals contain ':' or brackets
        if (host.contains(':') || host.contains('[') || host.contains(']')) return true
        // Standard dotted-quad IPv4
        if (IPV4_REGEX.matches(host)) return true
        // Single-label or dotted numeric/hex/octal IPv4 forms (e.g. 2130706433, 0x7f000001, 0x7f.0.0.1)
        val labels = host.split('.')
        if (labels.all { isNumericIpComponent(it) }) return true
        return false
    }

    internal fun isValidPublicHostname(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.startsWith('.') || host.endsWith('.') || host.contains("..")) return false
        if (isIpLiteral(host)) return false

        val labels = host.split('.')
        if (labels.size < 2) return false
        if (labels.any { !HOST_LABEL_REGEX.matches(it) }) return false

        // Reject all-numeric TLDs (also catches any remaining dotted-numeric IP forms).
        if (ALL_DIGITS_REGEX.matches(labels.last())) return false

        return true
    }

    private fun containsControlChars(value: String): Boolean =
        value.any { ch -> ch.code < 0x20 || ch.code == 0x7F }

    private fun findAuthorityEnd(url: String, startIndex: Int): Int {
        for (i in startIndex until url.length) {
            when (url[i]) {
                '/', '?', '#' -> return i
            }
        }
        return url.length
    }

    private fun isNumericIpComponent(label: String): Boolean {
        if (label.isEmpty()) return false
        if (ALL_DIGITS_REGEX.matches(label)) return true
        if (label.startsWith("0x", ignoreCase = true) && label.length > 2) {
            return label.substring(2).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        }
        return false
    }
}
