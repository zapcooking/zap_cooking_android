package cooking.zap.app.bites

import cooking.zap.app.bites.BitePress.Act
import cooking.zap.app.bites.BitePress.Button
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The record button. Same cases as the iPhone's, with times in milliseconds. */
class BitePressTest {
    private val press = BitePress()

    @Test fun `holding records until let go`() {
        assertEquals(Act.START, press.down(0, Button.READY))
        assertEquals(Act.END, press.up(2000))
        assertNull(press.lost())
    }

    @Test fun `a tap records until the next tap`() {
        assertEquals(Act.START, press.down(0, Button.READY))
        assertNull(press.up(200))
        assertEquals(Act.END, press.down(5000, Button.RECORDING))
        assertNull(press.up(5100))
    }

    @Test fun `a moving finger counts once, and one that was lifted isn't taken away`() {
        assertEquals(Act.START, press.down(0, Button.READY))
        assertNull(press.down(50, Button.RECORDING))
        assertNull(press.up(100))
        assertNull(press.lost())
        assertEquals(Act.END, press.down(5000, Button.RECORDING))
        assertNull(press.down(5100, Button.WAITING))
        assertNull(press.ready())
        assertNull(press.down(5200, Button.READY))
        assertNull(press.up(5300))
        assertNull(press.lost())
        assertEquals(Act.START, press.down(6000, Button.READY))
    }

    @Test fun `a touch the phone took ends the shot`() {
        assertEquals(Act.START, press.down(0, Button.READY))
        assertEquals(Act.END, press.lost())
        assertNull(press.up(100))
    }

    @Test fun `a finger that is still down starts the shot once the button is ready`() {
        assertNull(press.down(0, Button.WAITING))
        assertEquals(Act.START, press.ready())
        assertNull(press.ready())
        assertEquals(Act.END, press.up(2000))
    }

    @Test fun `a finger that was lifted before that starts nothing`() {
        assertNull(press.down(0, Button.WAITING))
        assertNull(press.up(1000))
        assertNull(press.ready())
        assertNull(press.down(2000, Button.WAITING))
        assertNull(press.lost())
        assertNull(press.ready())
    }

    @Test fun `the tap that ends a shot doesn't start the next`() {
        assertEquals(Act.END, press.down(0, Button.RECORDING))
        assertNull(press.ready())
        assertNull(press.up(1000))
    }
}
