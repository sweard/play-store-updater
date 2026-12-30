package dev.zole.playstoreupdater

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SelfUpdateTest {
    private val tags = "https://github.com/sweard/play-store-updater/releases/tag/"

    @Test
    fun comparesVersionNumbersNumerically() {
        assertEquals("v1.0.10", SelfUpdate.newerTag(tags + "v1.0.10", "1.0.9"))
        assertEquals("v1.2.0", SelfUpdate.newerTag(tags + "v1.2.0", "1.1.99"))
        assertEquals("v2.0.0", SelfUpdate.newerTag(tags + "v2.0.0", "1.9.9"))
        assertNull(SelfUpdate.newerTag(tags + "v1.0.6", "1.0.6"))
        assertNull(SelfUpdate.newerTag(tags + "v1.0.5", "1.0.6"))
    }

    @Test
    fun rejectsUntrustedOrUnstableTargets() {
        for (url in listOf(tags + "v2.0.0-beta", tags + "v2.0.0/other", "https://example.org/releases/tag/v2.0.0")) {
            assertThrows(IOException::class.java) { SelfUpdate.newerTag(url, "1.0.6") }
        }
    }
}
