package cooking.zap.app.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** A message sent at the moment a relay connects still reaches it. Each test forces one order. */
class RelaySendWhileConnectingTest {
    private val messages = listOf("""["REQ","feed",{"kinds":[1]}]""", """["EVENT",{"id":"made up"}]""")

    @Test
    fun sentAfterTheRelayOpened_butBeforeItsSocketWasKept() {
        for (message in messages) {
            lateinit var relay: Relay
            val client = FakeSocketClient { socket ->
                thread { socket.open() }
                // Time for the relay to count itself as connected, if it doesn't wait for its socket.
                waitUntil(500) { relay.isConnected }
                relay.send(message)
            }
            relay = Relay(RelayConfig("wss://one.example"), client)

            relay.connect()

            assertTrue(waitUntil { relay.isConnected && client.sockets.size == 1 })
            waitUntil(1_000) { client.sockets[0].sent.isNotEmpty() }
            assertEquals(listOf(message), client.sockets[0].sent.toList())
        }
    }

    @Test
    fun queuedJustAfterTheQueueWasSent() {
        for (message in messages) {
            val client = FakeSocketClient()
            val relay = Relay(RelayConfig("wss://one.example"), client)
            relay.connect()
            assertTrue(waitUntil { client.sockets.size == 1 })
            // The relay opens after send() saw it wasn't connected, and before the message is queued.
            val queue = object : ConcurrentLinkedQueue<String>() {
                val first = AtomicBoolean(true)
                override val size: Int
                    get() {
                        if (first.getAndSet(false)) thread { client.sockets[0].open() }.join(500)
                        return super.size
                    }
            }
            Relay::class.java.getDeclaredField("pendingMessages").apply { isAccessible = true }.set(relay, queue)

            relay.send(message)

            assertTrue(waitUntil { relay.isConnected })
            waitUntil(1_000) { client.sockets[0].sent.isNotEmpty() }
            assertEquals(listOf(message), client.sockets[0].sent.toList())
        }
    }
}
