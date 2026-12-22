package cooking.zap.app.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** [RelayPool.connectedCount] while relays connect on different threads. Nothing here goes online. */
class ConnectedCountTest {
    /** Read last when relays are counted. The first count stops here until [goOn]. */
    private class PausesTheFirstCount : ConcurrentHashMap<String, Relay>() {
        val paused = CountDownLatch(1)
        val goOn = CountDownLatch(1)

        override val values: MutableCollection<Relay>
            get() {
                if (paused.count > 0) {
                    paused.countDown()
                    goOn.await(10, TimeUnit.SECONDS)
                }
                return super.values
            }
    }

    @Test
    fun aSlowCount_isNotWrittenOverANewerOne() {
        val pool = RelayPool(null)
        val pausing = PausesTheFirstCount()
        RelayPool::class.java.getDeclaredField("ephemeralRelays").apply { isAccessible = true }.set(pool, pausing)
        val relay = Relay(RelayConfig("wss://one.example", read = true, write = true), Relay.createClient())
        @Suppress("UNCHECKED_CAST")
        val relays = RelayPool::class.java.getDeclaredField("relays").apply { isAccessible = true }.get(pool) as MutableList<Relay>
        relays += relay
        val count = RelayPool::class.java.getDeclaredMethod("updateConnectedCount").apply { isAccessible = true }

        // Counts none, and is slow to say so.
        val slow = thread { count.invoke(pool) }
        assertTrue(pausing.paused.await(10, TimeUnit.SECONDS))
        // Meanwhile the relay connects, and is counted on another thread.
        Relay::class.java.getDeclaredField("isConnected").apply { isAccessible = true }.setBoolean(relay, true)
        val newer = thread { count.invoke(pool) }
        newer.join(500)
        pausing.goOn.countDown()
        slow.join(10_000)
        newer.join(10_000)

        assertEquals(1, pool.connectedCount.value)
    }
}
