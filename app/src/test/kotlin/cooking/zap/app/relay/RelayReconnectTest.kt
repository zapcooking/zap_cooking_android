package cooking.zap.app.relay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** How a [Relay] notices that its connection ended, and when it tries again. Nothing here goes online. */
class RelayReconnectTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = MockWebServer()
    private val relays = CopyOnWriteArrayList<Relay>()

    /** When each connection was asked for, in milliseconds. */
    private val asked = CopyOnWriteArrayList<Long>()

    /** What the server does with a connection that opened, by its number from 0. */
    @Volatile private var onOpened: (Int, WebSocket) -> Unit = { _, _ -> }

    @After
    fun tearDown() {
        relays.forEach { it.disconnect() }
        scope.cancel()
        runCatching { server.shutdown() }
    }

    private fun relayOnServer(wait: ReconnectWait = ReconnectWait()): Relay {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val number = asked.size
                asked += System.nanoTime() / 1_000_000
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) = onOpened(number, webSocket)
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }
                })
            }
        }
        server.start()
        val url = "ws://${server.hostName}:${server.port}"
        return Relay(RelayConfig(url), OkHttpClient(), scope, wait).also { relays += it }
    }

    private fun fakeRelay(client: OkHttpClient, wait: ReconnectWait = ReconnectWait(firstMs = 50)) =
        Relay(RelayConfig("wss://one.example"), client, scope, wait).also { relays += it }

    private fun states(relay: Relay) = CopyOnWriteArrayList<Boolean>().also { seen ->
        scope.launch(start = CoroutineStart.UNDISPATCHED) { relay.connectionState.collect { seen += it } }
    }

    @Test
    fun aRelayThatCloses_isNoticedAtOnce_andConnectedToAgain() = noticesClose(1001)

    @Test
    fun aRelayThatClosesNormally_isConnectedToAgainToo() = noticesClose(1000)

    private fun noticesClose(code: Int) {
        onOpened = { number, socket -> if (number == 0) socket.close(code, "bye") }
        val relay = relayOnServer(ReconnectWait(firstMs = 200))
        val states = states(relay)

        relay.connect()

        val cameBack = waitUntil { asked.size == 2 && relay.isConnected }
        assertTrue("asked ${asked.size} times", cameBack)
        waitUntil { states.size >= 3 }
        assertEquals(listOf(true, false, true), states.toList())
    }

    @Test
    fun aRelayThatClosesEveryTime_isAskedLessAndLessOften_butNeverGivenUp() {
        onOpened = { _, socket -> socket.close(1001, "go away") }
        val relay = relayOnServer(ReconnectWait(firstMs = 100, maxMs = 800))

        relay.connect()

        val askedOften = waitUntil(20_000) { asked.size >= 7 }
        assertTrue("asked ${asked.size} times", askedOften)
        val gaps = asked.zipWithNext { a, b -> b - a }
        for ((gap, least) in gaps.zip(listOf(100L, 200, 400, 800, 800, 800))) {
            assertTrue("waits were $gaps", gap >= least - 5)
        }
    }

    @Test
    fun aDroppedConnection_isTriedAgainAfterThreeSeconds() {
        val client = FakeSocketClient()
        val relay = fakeRelay(client, ReconnectWait())
        relay.connect()
        assertTrue(waitUntil { client.sockets.size == 1 })
        val socket = client.sockets[0]
        socket.open()

        val dropped = System.nanoTime()
        socket.listener.onFailure(socket, IOException("dropped"), null)

        assertFalse(relay.isConnected)
        assertTrue(waitUntil(20_000) { client.sockets.size == 2 })
        val waited = (System.nanoTime() - dropped) / 1_000_000
        assertTrue("waited $waited ms", waited in 2_990..9_000)
        client.sockets[1].open()
        assertTrue(relay.isConnected)
    }

    private fun impatientRelay(client: OkHttpClient, url: String = "wss://one.example") =
        Relay(RelayConfig(url), client, scope, ReconnectWait(firstMs = 50), openWithinMs = 1_000).also { relays += it }

    @Test
    fun aConnectionThatIsNeverAnswered_isGivenUp_andTriedAgain() {
        val client = FakeSocketClient()
        val relay = impatientRelay(client)
        val states = states(relay)
        relay.connect()

        assertTrue(waitUntil { client.sockets.size == 2 })
        val (first, second) = client.sockets
        assertTrue(waitUntil { first.cancelled })
        // The answer comes after all, but too late.
        first.open()
        assertFalse(relay.isConnected)
        second.open()

        // And one that opened in time is left alone.
        Thread.sleep(1_500)
        assertTrue(relay.isConnected)
        assertFalse(second.cancelled)
        assertEquals(2, client.sockets.size)
        assertEquals(listOf(false, true), states.toList())
    }

    @Test
    fun aServerThatNeverAnswers_isAskedAgain() {
        // The app's own client, so this also shows that nothing in it ends the wait.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        server.start()
        val relay = impatientRelay(Relay.createClient(), "ws://${server.hostName}:${server.port}")

        relay.connect()

        assertTrue(waitUntil { relay.isConnected })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun givingUp_leavesARelayAloneThatWasLetGo() {
        val client = FakeSocketClient()
        val relay = impatientRelay(client)
        relay.connect()
        assertTrue(waitUntil { client.sockets.size == 1 })
        relay.disconnect()

        Thread.sleep(1_500)
        assertEquals(1, client.sockets.size)
    }

    @Test
    fun lateNewsFromAnOldSocket_changesNothing() {
        val client = FakeSocketClient()
        val relay = fakeRelay(client)
        relay.connect()
        assertTrue(waitUntil { client.sockets.size == 1 })
        client.sockets[0].open()
        relay.disconnect()
        relay.connect()
        assertTrue(waitUntil { client.sockets.size == 2 })
        client.sockets[1].open()
        assertTrue(relay.isConnected)
        val states = states(relay)
        states.clear()

        val old = client.sockets[0]
        old.listener.onClosing(old, 1001, "late")
        old.listener.onClosed(old, 1001, "late")
        old.listener.onFailure(old, IOException("late"), null)
        old.open()

        Thread.sleep(300)
        assertTrue(relay.isConnected)
        assertEquals(emptyList<Boolean>(), states.toList())
        assertEquals(2, client.sockets.size)
        relay.send("still here")
        assertEquals(listOf("still here"), client.sockets[1].sent.toList())
    }

    @Test
    fun aRelayLetGoWhileItDrops_staysAway() {
        val client = FakeSocketClient()
        val relay = fakeRelay(client)
        relay.connect()
        assertTrue(waitUntil { client.sockets.size == 1 })
        client.sockets[0].open()
        // Runs inside the news that the connection is gone, before the next try is planned.
        scope.launch(Dispatchers.Unconfined) { relay.connectionState.collect { if (!it) relay.disconnect() } }

        val socket = client.sockets[0]
        socket.listener.onFailure(socket, IOException("dropped"), null)

        Thread.sleep(400)
        assertFalse(relay.isConnected)
        assertEquals(1, client.sockets.size)
    }

    @Test
    fun aRelayLetGoBeforeItsTurnToConnect_staysAway() {
        // Relays connect four at a time. Keep all four busy.
        val goOn = CountDownLatch(1)
        val busy = FakeSocketClient { goOn.await(10, TimeUnit.SECONDS) }
        val others = List(4) { fakeRelay(busy) }
        others.forEach { it.connect() }
        assertTrue(waitUntil { busy.sockets.size == 4 })
        val client = FakeSocketClient()
        val relay = fakeRelay(client)

        relay.connect()
        relay.disconnect()
        goOn.countDown()

        Thread.sleep(300)
        assertEquals(0, client.sockets.size)
    }

    @Test
    fun askingAgainWhileASocketIsMade_doesNotHoldUpTheCaller() {
        val goOn = CountDownLatch(1)
        val client = FakeSocketClient { goOn.await(10, TimeUnit.SECONDS) }
        val relay = fakeRelay(client)
        relay.connect()
        assertTrue(waitUntil { client.sockets.size == 1 })

        val caller = thread { relay.connect() }

        caller.join(3_000)
        val returned = !caller.isAlive
        goOn.countDown()
        assertTrue(returned)
    }

    /** A relay that just dropped, and would wait ten minutes before it tries again. */
    private fun droppedRelay(client: FakeSocketClient, maxWithEventMs: Long = 600_000): Relay {
        val relay = fakeRelay(client, ReconnectWait(firstMs = 600_000, maxMs = 600_000, maxWithEventMs = maxWithEventMs))
        relay.connect()
        assertTrue(waitUntil { client.sockets.size == 1 })
        client.sockets[0].open()
        drop(client.sockets[0])
        return relay
    }

    private fun drop(socket: FakeSocket) = socket.listener.onFailure(socket, IOException("dropped"), null)

    private val event = """["EVENT",{"id":"made up"}]"""

    @Test
    fun anEventSentDuringTheWait_connectsAtOnce_andLeaves() {
        val client = FakeSocketClient()
        val relay = droppedRelay(client)

        relay.send(event)

        assertTrue(waitUntil { client.sockets.size == 2 })
        client.sockets[1].open()
        assertEquals(listOf(event), client.sockets[1].sent.toList())
    }

    @Test
    fun anEventStillQueuedAfterAFailedTry_isNotLeftForLong() {
        val client = FakeSocketClient()
        val relay = droppedRelay(client, maxWithEventMs = 100)
        relay.send(event)
        assertTrue(waitUntil { client.sockets.size == 2 })

        drop(client.sockets[1])

        assertTrue(waitUntil { client.sockets.size == 3 })
        client.sockets[2].open()
        assertEquals(listOf(event), client.sockets[2].sent.toList())
    }

    @Test
    fun aRequestSentDuringTheWait_doesNotEndIt() {
        val client = FakeSocketClient()
        val relay = droppedRelay(client, maxWithEventMs = 100)

        relay.send("""["REQ","feed",{"kinds":[1]}]""")

        Thread.sleep(400)
        assertEquals(1, client.sockets.size)
    }

    @Test
    fun anEventForARelayThatShouldStayAway_doesNotConnectIt() {
        val stops = listOf<(Relay) -> Unit>(
            { it.disconnect() },
            { it.reconnectEnabled = false },
            { it.autoReconnect = false },
            { it.cooldownUntil = System.currentTimeMillis() + 600_000 },
        )
        val clients = stops.map { stop ->
            FakeSocketClient().also { client ->
                val relay = droppedRelay(client)
                stop(relay)
                relay.send(event)
            }
        }

        Thread.sleep(400)
        assertEquals(listOf(1, 1, 1, 1), clients.map { it.sockets.size })
    }

    @Test
    fun aQueueFullOfCloses_stillTakesAnEvent() {
        val client = FakeSocketClient()
        val relay = droppedRelay(client)
        val closes = List(50) { """["CLOSE","feed-$it"]""" }
        closes.forEach { relay.send(it) }

        relay.send(event)

        assertTrue(waitUntil { client.sockets.size == 2 })
        client.sockets[1].open()
        assertEquals(closes.drop(1) + event, client.sockets[1].sent.toList())
    }

    @Test
    fun queuedEvents_areNeverDroppedForSomethingElse() {
        val client = FakeSocketClient()
        val relay = fakeRelay(client)
        val events = List(50) { """["EVENT",{"id":"made up $it"}]""" }
        events.forEach { relay.send(it) }

        relay.send("""["CLOSE","feed"]""")
        relay.send(event)

        relay.connect()
        assertTrue(waitUntil { client.sockets.size == 1 })
        client.sockets[0].open()
        assertEquals(events, client.sockets[0].sent.toList())
    }
}
