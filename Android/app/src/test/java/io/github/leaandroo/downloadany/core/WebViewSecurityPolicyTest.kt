package io.github.leaandroo.downloadany.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewSecurityPolicyTest {

    @Test
    fun allowsAllConfiguredInitialLoginUrls() {
        val initialLoginUrls = listOf(
            "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2F",
            "https://x.com/i/flow/login",
            "https://www.instagram.com/accounts/login/",
        )

        for (url in initialLoginUrls) {
            assertTrue("Expected initial login URL to be allowed: $url", WebViewSecurityPolicy.isAllowedNavigationUrl(url))
            assertFalse("Expected shouldBlockNavigation=false for: $url", WebViewSecurityPolicy.shouldBlockNavigation(url))
        }
    }

    @Test
    fun allowsSupportedPlatformsSubdomainsAndOAuthProviders() {
        val validUrls = listOf(
            // YouTube & Google OAuth
            "https://youtube.com/",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://m.youtube.com/",
            "https://accounts.youtube.com/accounts/SetSID?ssdc=1",
            "https://google.com",
            "https://accounts.google.com/o/oauth2/v2/auth?client_id=123",
            "https://myaccount.google.com/security",
            "https://ssl.gstatic.com/accounts/ui/logo.png",
            "https://oauth2.googleapis.com/token",
            // X / Twitter
            "https://x.com/home",
            "https://mobile.x.com/i/flow/login",
            "https://twitter.com/i/flow/login",
            "https://api.twitter.com/oauth/authenticate",
            // Instagram & Meta / Facebook OAuth
            "https://instagram.com/",
            "https://www.instagram.com/accounts/login/?next=%2F",
            "https://accountscenter.instagram.com/profiles/",
            "https://facebook.com/login.php",
            "https://m.facebook.com/v18.0/dialog/oauth?ext[0]=1",
            "https://auth.meta.com/login",
            "https://scontent.fbcdn.net/v/t1.0-9/pic.jpg",
            // Apple OAuth (Sign in with Apple on X)
            "https://appleid.apple.com/auth/authorize?client_id=com.twitter",
            "https://idmsa.apple.com/appleauth/auth/signin",
            // Case-insensitive scheme/host and explicit default HTTPS port
            "HTTPS://ACCOUNTS.GOOGLE.COM/ServiceLogin",
            "https://www.YouTube.com:443/feed/subscriptions",
            "https://x.com:443?foo=bar#frag",
        )

        for (url in validUrls) {
            assertTrue("Expected URL to be allowed: $url", WebViewSecurityPolicy.isAllowedNavigationUrl(url))
            assertFalse("Expected URL not to be blocked: $url", WebViewSecurityPolicy.shouldBlockNavigation(url))
        }
    }

    @Test
    fun rejectsNonHttpsSchemes() {
        val forbiddenSchemes = listOf(
            "http://accounts.google.com/ServiceLogin",
            "http://youtube.com/",
            "http://x.com/i/flow/login",
            "http://www.instagram.com/accounts/login/",
            "file:///etc/passwd",
            "file:///data/data/io.github.leaandroo.downloadany/files/cookies.txt",
            "content://io.github.leaandroo.downloadany.fileprovider/shared/file.txt",
            "javascript:alert(document.cookie)",
            "JAVASCRIPT:void(0)",
            "intent://x.com/i/flow/login#Intent;scheme=https;package=com.twitter.android;end",
            "data:text/html,<script>alert(1)</script>",
            "about:blank",
            "blob:https://youtube.com/550e8400-e29b-41d4-a716-446655440000",
            "mailto:user@google.com",
            "tel:+1234567890",
            "ftp://youtube.com/file",
        )

        for (url in forbiddenSchemes) {
            assertFalse("Expected non-HTTPS URL to be rejected: $url", WebViewSecurityPolicy.isAllowedNavigationUrl(url))
            assertTrue("Expected non-HTTPS URL to be blocked: $url", WebViewSecurityPolicy.shouldBlockNavigation(url))
        }
    }

    @Test
    fun rejectsLookalikeAndUntrustedDomains() {
        val untrustedUrls = listOf(
            "https://evil.com/login",
            "https://evil-youtube.com/ServiceLogin",
            "https://youtube.com.evil.com/watch",
            "https://accounts.google.com.attacker.org/signin",
            "https://notgoogle.com/",
            "https://myx.com/i/flow/login",
            "https://x.com.phishing.net/",
            "https://instagram-login.com/accounts/login/",
            "https://apple.com/",
            "https://evil-appleid.apple.com/",
            "https://appleid.apple.com.evil.com/",
            "https://localhost/login",
            "https://youtube.com./watch",
            "https://.youtube.com/watch",
            "https://sub..youtube.com/watch",
            "https://-sub.youtube.com/watch",
            "https://sub-.youtube.com/watch",
        )

        for (url in untrustedUrls) {
            assertFalse("Expected untrusted domain to be rejected: $url", WebViewSecurityPolicy.isAllowedNavigationUrl(url))
        }
    }

    @Test
    fun rejectsUserinfoBackslashAndAuthorityParserDifferentials() {
        val differentialUrls = listOf(
            "https://youtube.com@evil.com/login",
            "https://accounts.google.com:443@evil.com/login",
            "https://user:pass@youtube.com/login",
            "https://user@x.com/i/flow/login",
            "https://evil.com\\@youtube.com/login",
            "https://youtube.com\\@evil.com/login",
            "https://youtube.com\\evil.com",
            "https://youtube.com/\\evil",
            "https://youtube.com%2f.evil.com/",
            "https://youtube.com%00.evil.com/",
            "https://youtube.com:8443/login",
            "https://youtube.com:80/login",
            "https://youtube.com:/login",
            "https://youtube.com:0443/login",
        )

        for (url in differentialUrls) {
            assertFalse("Expected parser-differential URL to be rejected: $url", WebViewSecurityPolicy.isAllowedNavigationUrl(url))
        }
    }

    @Test
    fun rejectsIpLiteralsAndMalformedUrls() {
        val invalidUrls = listOf(
            null,
            "",
            "   ",
            "not-a-url",
            "https://",
            "https:///",
            "https:///youtube.com",
            "https:youtube.com",
            "https:/youtube.com",
            " https://youtube.com",
            "https://youtube.com ",
            "https://you tube.com/",
            "https://youtube.com\nhttps://evil.com",
            "https://youtube.com/\r\nSet-Cookie: a=b",
            "https://youtube.com/\u0000",
            "https://127.0.0.1/login",
            "https://192.168.1.1/login",
            "https://142.250.190.78/",
            "https://[::1]/login",
            "https://[2001:db8::1]/login",
            "https://2130706433/",
            "https://0x7f000001/",
            "https://0x7f.0.0.1/",
            "https://127.1/",
        )

        for (url in invalidUrls) {
            assertFalse("Expected invalid/IP URL to be rejected: $url", WebViewSecurityPolicy.isAllowedNavigationUrl(url))
        }
    }

    @Test
    fun rejectsIpLiteralEvenIfPresentInCustomAllowlist() {
        assertFalse(
            WebViewSecurityPolicy.isAllowedNavigationUrl(
                rawUrl = "https://127.0.0.1/login",
                allowedDomains = setOf("127.0.0.1"),
            ),
        )
        assertFalse(
            WebViewSecurityPolicy.isAllowedNavigationUrl(
                rawUrl = "https://[::1]/login",
                allowedDomains = setOf("[::1]"),
            ),
        )
        assertFalse(
            WebViewSecurityPolicy.isAllowedNavigationUrl(
                rawUrl = "https://youtube.com/",
                allowedDomains = emptySet(),
            ),
        )
    }
}
