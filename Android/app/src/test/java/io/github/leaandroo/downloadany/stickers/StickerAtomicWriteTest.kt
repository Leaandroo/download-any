package io.github.leaandroo.downloadany.stickers

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class StickerAtomicWriteTest {

    @Test
    fun writeBytesAtomicallyCreatesMissingParentsAndWritesExactContentWithoutResidualTemps() {
        val root = Files.createTempDirectory("download-any-sticker-atomic-create").toFile()
        try {
            val packDir = File(root, "nested/whatsapp_stickers/download_any_pack")
            val metaFile = File(packDir, "pack_meta.json")
            val trayFile = File(packDir, StickerPackStore.TRAY_ICON_FILE)

            val metaBytes = """{"identifier":"download_any_pack","imageDataVersion":1,"stickers":[]}"""
                .toByteArray(Charsets.UTF_8)
            val pngBytes = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            )

            StickerPackStore.writeBytesAtomically(metaFile, metaBytes)
            assertTrue(metaFile.isFile)
            assertArrayEquals(metaBytes, metaFile.readBytes())
            assertEquals(listOf("pack_meta.json"), packDir.list()?.sorted())

            StickerPackStore.writeBytesAtomically(trayFile, pngBytes)
            assertTrue(trayFile.isFile)
            assertArrayEquals(pngBytes, trayFile.readBytes())
            assertEquals(
                listOf("pack_meta.json", StickerPackStore.TRAY_ICON_FILE).sorted(),
                packDir.list()?.sorted(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun writeBytesAtomicallyOverwritesExistingFileWithoutLeavingTemporaryOrBackupFiles() {
        val root = Files.createTempDirectory("download-any-sticker-atomic-overwrite").toFile()
        try {
            val target = File(root, "pack_meta.json")
            val initial = """{"imageDataVersion":1,"name":"Old Pack","stickers":[]}"""
                .toByteArray(Charsets.UTF_8)
            val updated = """{"imageDataVersion":2,"name":"Updated Pack","stickers":[{"id":"abc123"}]}"""
                .toByteArray(Charsets.UTF_8)

            StickerPackStore.writeBytesAtomically(target, initial)
            assertArrayEquals(initial, target.readBytes())

            StickerPackStore.writeBytesAtomically(target, updated)
            assertArrayEquals(updated, target.readBytes())
            assertEquals(listOf("pack_meta.json"), root.list()?.sorted())

            val tray = File(root, StickerPackStore.TRAY_ICON_FILE)
            val firstTray = ByteArray(256) { i -> (i and 0xFF).toByte() }
            val secondTray = ByteArray(128) { i -> (255 - i).toByte() }
            StickerPackStore.writeBytesAtomically(tray, firstTray)
            StickerPackStore.writeBytesAtomically(tray, secondTray)
            assertArrayEquals(secondTray, tray.readBytes())
            assertEquals(
                listOf("pack_meta.json", StickerPackStore.TRAY_ICON_FILE).sorted(),
                root.list()?.sorted(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun writeAtomicallyPreservesOriginalFileAndCleansTempWhenWriteFailsMidStream() {
        val root = Files.createTempDirectory("download-any-sticker-atomic-fail-write").toFile()
        try {
            val target = File(root, "pack_meta.json")
            val original = """{"imageDataVersion":7,"name":"Intact Pack"}"""
                .toByteArray(Charsets.UTF_8)
            StickerPackStore.writeBytesAtomically(target, original)

            try {
                StickerPackStore.writeAtomically(target) { out ->
                    out.write("""{"imageDataVersion":8,"truncated":tr""".toByteArray(Charsets.UTF_8))
                    throw IOException("Simulated I/O failure mid-write")
                }
                fail("Expected IOException to be propagated")
            } catch (expected: IOException) {
                assertTrue(expected.message?.contains("Simulated I/O failure") == true)
            }

            assertTrue(target.isFile)
            assertArrayEquals(
                "Original file must remain untouched and untruncated on failure",
                original,
                target.readBytes(),
            )
            assertEquals(
                "Temporary files must be removed on failure",
                listOf("pack_meta.json"),
                root.list()?.sorted(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun writeBytesAtomicallyPreservesTargetAndCleansTempWhenTargetIsDirectory() {
        val root = Files.createTempDirectory("download-any-sticker-atomic-dir-target").toFile()
        try {
            val dirTarget = File(root, "pack_meta.json").apply { mkdirs() }
            val innerMarker = File(dirTarget, "keep.txt").apply { writeText("keep") }

            try {
                StickerPackStore.writeBytesAtomically(dirTarget, "payload".toByteArray(Charsets.UTF_8))
                fail("Expected IOException when target path is a directory")
            } catch (_: IOException) {
                // Expected
            }

            assertTrue(dirTarget.isDirectory)
            assertTrue(innerMarker.isFile)
            assertEquals(listOf("pack_meta.json"), root.list()?.sorted())
            assertFalse(root.listFiles().orEmpty().any { it.name.endsWith(".tmp") || it.name.endsWith(".bak") })
        } finally {
            root.deleteRecursively()
        }
    }
}
