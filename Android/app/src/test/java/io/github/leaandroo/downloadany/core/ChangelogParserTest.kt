package io.github.leaandroo.downloadany.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChangelogParserTest {

    @Test
    fun returnsNullForEmptyOrBulletlessMarkdown() {
        assertNull(ChangelogParser.parseLatestRelease(""))
        assertNull(ChangelogParser.parseLatestRelease("# Changelog\n\nTexto sin versiones"))
        assertNull(ChangelogParser.parseLatestRelease("## 1.0.0\n\nSin viñetas"))
    }

    @Test
    fun skipsEmptyTopSectionAndParsesPrereleaseTags() {
        val sample = """
            ## 2.0.0
            Próximamente

            ## V1.4.2-rc.1+build7
            - Primera mejora.
            * Segunda mejora.

            ## 1.4.0
            - Base de serie 1.4.

            ## 1.3.9
            - Serie anterior excluida.
        """.trimIndent()

        val parsed = ChangelogParser.parseLatestRelease(sample)
        assertEquals("1.4.2-rc.1+build7", parsed?.version)
        assertEquals(listOf("1.4.2-rc.1+build7", "1.4.0"), parsed?.sections?.map { it.version })
        assertEquals(
            listOf("Primera mejora.", "Segunda mejora."),
            parsed?.sections?.first()?.items,
        )
    }
}
