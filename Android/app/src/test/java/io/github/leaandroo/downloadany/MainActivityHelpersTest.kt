package io.github.leaandroo.downloadany

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MainActivityHelpersTest {

    @Test
    fun extractValidatedUrlFromSharedTextExtractsUrlsAndRejectsArbitraryText() {
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ",
            extractValidatedUrlFromSharedText("Mirá este video https://youtu.be/dQw4w9WgXcQ."),
        )
        assertEquals(
            "https://x.com/user/status/1234567890",
            extractValidatedUrlFromSharedText("Check this out: https://fxtwitter.com/user/status/1234567890)"),
        )
        assertEquals(
            "https://youtu.be/abc",
            extractValidatedUrlFromSharedText("youtu.be/abc"),
        )

        // Plain non-URL text, empty text, and dangerous schemes must be rejected
        assertNull(extractValidatedUrlFromSharedText(null))
        assertNull(extractValidatedUrlFromSharedText("   "))
        assertNull(extractValidatedUrlFromSharedText("Hola cómo estás, esto no es un link"))
        assertNull(extractValidatedUrlFromSharedText("notadomain"))
        assertNull(extractValidatedUrlFromSharedText("file:///etc/passwd"))
        assertNull(extractValidatedUrlFromSharedText("--exec=id"))

        // Very long shared text beyond MAX_SHARED_TEXT_LENGTH is safely bounded
        val padded = "a".repeat(MAX_SHARED_TEXT_LENGTH + 500) + " https://youtu.be/dQw4w9WgXcQ"
        assertNull(extractValidatedUrlFromSharedText(padded))
    }

    @Test
    fun computeMissingRuntimePermissionsRespectsAndroid14PartialMediaAccess() {
        // Android 14+ (API 34) with READ_MEDIA_VISUAL_USER_SELECTED + AUDIO + NOTIFICATIONS granted
        // must NOT re-request READ_MEDIA_VIDEO or READ_MEDIA_IMAGES (prevents infinite prompt loop).
        val partialGranted = setOf(
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            Manifest.permission.READ_MEDIA_AUDIO,
        )
        val missingPartial = computeMissingRuntimePermissions(
            sdkInt = 34,
            grantedPermissions = partialGranted,
            includeMediaPermissions = true,
        )
        assertTrue(missingPartial.isEmpty())

        // Android 14+ with nothing granted requests visual + user_selected + audio + notifications
        val missingAll34 = computeMissingRuntimePermissions(
            sdkInt = 34,
            grantedPermissions = emptySet(),
            includeMediaPermissions = true,
        )
        assertTrue(Manifest.permission.POST_NOTIFICATIONS in missingAll34)
        assertTrue(Manifest.permission.READ_MEDIA_VIDEO in missingAll34)
        assertTrue(Manifest.permission.READ_MEDIA_IMAGES in missingAll34)
        assertTrue(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED in missingAll34)
        assertTrue(Manifest.permission.READ_MEDIA_AUDIO in missingAll34)

        // Initial launch on API 34 without media permissions requested only asks POST_NOTIFICATIONS
        val initialOnly34 = computeMissingRuntimePermissions(
            sdkInt = 34,
            grantedPermissions = emptySet(),
            includeMediaPermissions = false,
        )
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), initialOnly34)

        // Android 13 (API 33) requests granular media permissions without USER_SELECTED
        val missing33 = computeMissingRuntimePermissions(
            sdkInt = 33,
            grantedPermissions = setOf(Manifest.permission.POST_NOTIFICATIONS),
            includeMediaPermissions = true,
        )
        assertFalse(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED in missing33)
        assertTrue(Manifest.permission.READ_MEDIA_VIDEO in missing33)
        assertTrue(Manifest.permission.READ_MEDIA_AUDIO in missing33)
        assertTrue(Manifest.permission.READ_MEDIA_IMAGES in missing33)
    }
}
