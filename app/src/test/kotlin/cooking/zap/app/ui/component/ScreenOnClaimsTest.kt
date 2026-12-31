package cooking.zap.app.ui.component

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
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

    private class FakeScreen : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun `cooking holds the screen on only while the app is in front`() {
        val screen = FakeScreen()
        screen.registry.currentState = Lifecycle.State.STARTED
        screen.registry.addObserver(screenOnWhileShown { claims.update(window, cooking, it) })
        assertTrue("already shown when it starts watching", window.screenOn)
        screen.registry.currentState = Lifecycle.State.RESUMED
        assertTrue(window.screenOn)
        // To another app and back.
        screen.registry.currentState = Lifecycle.State.CREATED
        assertFalse(window.screenOn)
        screen.registry.currentState = Lifecycle.State.RESUMED
        assertTrue(window.screenOn)
        // Exit, Done and the back gesture all end the screen.
        screen.registry.currentState = Lifecycle.State.DESTROYED
        assertFalse(window.screenOn)
    }

    @Test
    fun `coming back to the app doesn't disturb a video's claim`() {
        val screen = FakeScreen()
        screen.registry.addObserver(screenOnWhileShown { claims.update(window, cooking, it) })
        screen.registry.currentState = Lifecycle.State.RESUMED
        claims.update(window, video, true)
        screen.registry.currentState = Lifecycle.State.DESTROYED
        assertTrue(window.screenOn)
        claims.update(window, video, false)
        assertFalse(window.screenOn)
    }
}
