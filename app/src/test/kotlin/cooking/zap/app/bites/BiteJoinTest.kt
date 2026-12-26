package cooking.zap.app.bites

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** The file itself is made by the phone's encoder, so that part needs a phone or an emulator. */
class BiteJoinTest {
    private fun lengths(vararg seconds: Double) = BiteJoin.lengths(seconds.map { BiteShots.Shot(File("x"), it) })

    @Test fun `every shot goes in whole up to fifteen seconds`() {
        assertEquals(listOf(4_000L, 3_500L), lengths(4.0, 3.5))
        assertEquals(listOf(4_000L, 11_000L), lengths(4.0, 11.03))
    }

    @Test fun `what comes after fifteen seconds is left out`() {
        assertEquals(listOf(15_000L), lengths(15.03, 0.5))
        assertEquals(emptyList<Long>(), lengths())
    }
}
