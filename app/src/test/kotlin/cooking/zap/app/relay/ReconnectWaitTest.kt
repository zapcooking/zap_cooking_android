package cooking.zap.app.relay

import org.junit.Assert.assertEquals
import org.junit.Test

class ReconnectWaitTest {
    private var now = 0L
    private val wait = ReconnectWait(now = { now })

    @Test
    fun doublesFromThreeSecondsToFiveMinutes() {
        assertEquals(listOf(3L, 6, 12, 24, 48, 96, 192, 300, 300), List(9) { wait.next() / 1000 })
        repeat(100) { assertEquals(300_000L, wait.next()) }
    }

    @Test
    fun aConnectionOpenForAMinute_startsOver() {
        repeat(5) { wait.next() }
        wait.opened()
        now += 60_000
        assertEquals(3_000L, wait.next())
        assertEquals(6_000L, wait.next())
    }

    @Test
    fun aShorterConnection_doesNotStartOver() {
        repeat(3) { wait.next() }
        wait.opened()
        now += 59_999
        assertEquals(24_000L, wait.next())
        // Nor does the time spent waiting count as time connected.
        now += 120_000
        assertEquals(48_000L, wait.next())
    }

    @Test
    fun reset_startsOver() {
        repeat(5) { wait.next() }
        wait.reset()
        assertEquals(3_000L, wait.next())
    }

    @Test
    fun aQueuedEvent_keepsTheWaitAtThirtySecondsOrLess() {
        assertEquals(listOf(3L, 6, 12, 24, 30, 30), List(6) { wait.next(eventQueued = true) / 1000 })
        // The wait behind it still grew, for when nothing is queued.
        assertEquals(192L, wait.next() / 1000)
    }
}
