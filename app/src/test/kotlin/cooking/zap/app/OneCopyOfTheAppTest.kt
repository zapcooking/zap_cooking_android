package cooking.zap.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Links open in the copy of the app that is already there, once it can show them. */
class OneCopyOfTheAppTest {
    private val android = "http://schemas.android.com/apk/res/android"
    private val main: File = sequenceOf("src/main", "app/src/main").map(::File).first { it.isDirectory }

    @Test fun `there is one screen that others can open, and only one copy of it`() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val found = factory.newDocumentBuilder().parse(File(main, "AndroidManifest.xml")).getElementsByTagName("activity")
        val exported = (0 until found.length).map { found.item(it) as Element }
            .filter { it.getAttributeNS(android, "exported") == "true" }
        assertEquals(listOf(".MainActivity"), exported.map { it.getAttributeNS(android, "name") })
        assertEquals("singleTask", exported.single().getAttributeNS(android, "launchMode"))
    }

    @Test fun `a link waits during sign-in, loading and key backup`() {
        val waits = setOf(Routes.LOADING, Routes.GOOGLE_AUTH, Routes.BACKUP_KEY)
        assertTrue(canOpenLink(Routes.FEED, waits, loaded = true))
        assertTrue(canOpenLink(Routes.COMPOSE, waits, loaded = true))
        waits.forEach { assertFalse(it, canOpenLink(it, waits, loaded = true)) }
        assertFalse(canOpenLink(null, waits, loaded = true))
        assertFalse("about to load", canOpenLink(Routes.FEED, waits, loaded = false))
    }

    @Test fun `coming back without a link keeps the one that waits`() {
        val code = File(main, "kotlin/cooking/zap/app/MainActivity.kt").readText().substringAfter("override fun onNewIntent")
        assertTrue(code.contains("intent.data?.let { deepLinkUri.value = it.toString() }"))
    }
}
