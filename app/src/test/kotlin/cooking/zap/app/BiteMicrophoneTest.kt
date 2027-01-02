package cooking.zap.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A released app asks for the microphone when Bites is on, and only then. */
class BiteMicrophoneTest {
    private val source: File = sequenceOf("src", "app/src").map(::File).first { File(it, "main").isDirectory }
    private fun asks(build: String) = "android.permission.RECORD_AUDIO" in File(source, "$build/AndroidManifest.xml").readText()

    @Test fun `the microphone comes with Bites`() {
        assertEquals(FeatureFlags.BITES_ENABLED, asks("main"))
        assertTrue("a test build has it either way", asks("main") || asks("debug"))
    }

    @Test fun `no build asks where the phone is`() {
        val asking = source.walkTopDown().filter { it.name == "AndroidManifest.xml" && "_LOCATION" in it.readText() }
        assertEquals(emptyList<File>(), asking.toList())
    }
}
