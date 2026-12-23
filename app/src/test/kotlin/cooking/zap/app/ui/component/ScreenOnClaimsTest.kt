package cooking.zap.app.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenOnClaimsTest {

    private class FakeWindow { var screenOn = false }

    private var changes = 0
    private val window = FakeWindow()
    private val claims = ScreenOnClaims<FakeWindow> { w, on -> w.screenOn = on; changes++ }

    private val cooking = Any()
    private val video = Any()

    @Test
    fun `one owner turns the screen on and lets it sleep again`() {
        claims.update(window, video, true)
        assertTrue(window.screenOn)
        claims.update(window, video, false)
        assertFalse(window.screenOn)
    }

    @Test
    fun `a video that pauses, ends or closes can't end another claim`() {
        claims.update(window, cooking, true)
        claims.update(window, video, true)
        // Pause, end and close each release, whether or not it was playing.
        repeat(3) {
            claims.update(window, video, false)
            assertTrue(window.screenOn)
        }
        claims.update(window, cooking, false)
        assertFalse(window.screenOn)
    }

    @Test
    fun `leaving cooking keeps the screen on for a playing video until it pauses`() {
        claims.update(window, video, true)
        claims.update(window, cooking, true)
        claims.update(window, cooking, false)
        assertTrue(window.screenOn)
        claims.update(window, video, false)
        assertFalse(window.screenOn)
    }

    @Test
    fun `claiming twice needs only one release`() {
        claims.update(window, video, true)
        claims.update(window, video, true)
        claims.update(window, video, false)
        assertFalse(window.screenOn)
    }

    @Test
    fun `releasing a claim nobody made changes nothing`() {
        claims.update(window, video, false)
        assertEquals(0, changes)
        claims.update(window, cooking, true)
        assertTrue(window.screenOn)
    }

    @Test
    fun `equal owners are still separate owners`() {
        data class Owner(val name: String)
        val first = Owner("video")
        val second = Owner("video")
        claims.update(window, first, true)
        claims.update(window, second, true)
        claims.update(window, first, false)
        assertTrue(window.screenOn)
    }

    @Test
    fun `each window has its own claims`() {
        val rebuilt = FakeWindow()
        claims.update(window, cooking, true)
        assertFalse(rebuilt.screenOn)
        // The new screen claims before the old one lets go.
        claims.update(rebuilt, cooking, true)
        claims.update(window, cooking, false)
        assertFalse(window.screenOn)
        assertTrue(rebuilt.screenOn)
    }
}
