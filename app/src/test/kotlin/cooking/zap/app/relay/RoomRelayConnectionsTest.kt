package cooking.zap.app.relay

import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier

/**
 * A room's relay has one connection, however many callers ask for it at the same moment, and none once
 * it's closed. Each case is repeated on many made-up relays, because the moment is short.
 */
class RoomRelayConnectionsTest {
    @get:Rule val limit: Timeout = Timeout.seconds(120)

    private val server = MockWebServer()
    private val pool = RelayPool()
    /** The connections that are open now, by host. */
    private val open = ConcurrentHashMap<WebSocket, String>()

    @Before fun start() {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val host = request.path!!.trim('/')
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { open[webSocket] = host }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { open.remove(webSocket) }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { open.remove(webSocket) }
                })
            }
        }
        server.start()
        val client = OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequests = 1_000; maxRequestsPerHost = 1_000 })
            .addInterceptor { chain ->
                val request = chain.request()
                chain.proceed(
                    request.newBuilder().url(server.url("/" + request.url.host)).removeHeader("Sec-WebSocket-Extensions").build(),
                )
            }.build()
        use(client)
    }

    private fun use(client: OkHttpClient) =
        RelayPool::class.java.getDeclaredField("client").apply { isAccessible = true }.set(pool, client)

    @After fun stop() {
        pool.disconnectAll()
        runCatching { server.shutdown() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun held(field: String): Map<String, Relay> =
        RelayPool::class.java.getDeclaredField(field).apply { isAccessible = true }.get(pool) as Map<String, Relay>

    private fun atOnce(vararg calls: () -> Unit) {
        val start = CyclicBarrier(calls.size)
        calls.map { call -> Thread { start.await(); call() }.apply { start() } }.forEach { it.join() }
    }

    /** In small groups: the test's server can't take hundreds of new connections at the same moment. */
    private fun forEachRelay(count: Int, call: (String) -> Unit) = repeat(count) { n ->
        call(url(n))
        if (n % 20 == 19) Thread.sleep(50)
    }

    private fun url(n: Int) = "wss://room$n.example.com"

    /** One open connection for each relay the pool holds, no others, and it stays like that. A failed one is tried again after 3 seconds. */
    private fun assertOnlyHeldOnesAreOpen() {
        val expected = held("groupRelays").keys.map { it.removePrefix("wss://") }.sorted()
        val end = System.currentTimeMillis() + 20_000
        var since = System.currentTimeMillis()
        while (System.currentTimeMillis() - since < 700) {
            val now = open.values.sorted()
            if (now != expected) {
                if (System.currentTimeMillis() > end) assertEquals("open connections", expected, now)
                since = System.currentTimeMillis()
            }
            Thread.sleep(10)
        }
        assertIndexMatches()
    }

    /** The pool finds a relay in one map and holds it in the other. */
    private fun assertIndexMatches() {
        val index = held("relayIndex")
        assertEquals(held("groupRelays").keys, index.keys)
        for ((url, relay) in held("groupRelays")) assertSame(url, relay, index[url])
    }

    @Test fun `callers at the same moment share one connection`() {
        forEachRelay(150) { atOnce({ pool.ensureGroupRelay(it) }, { pool.ensureGroupRelay(it) }, { pool.ensureGroupRelay(it) }) }
        assertEquals(150, held("groupRelays").size)
        assertOnlyHeldOnesAreOpen()
        pool.disconnectAll()
        assertEquals(0, held("groupRelays").size)
        assertOnlyHeldOnesAreOpen()
    }

    @Test fun `a temporary connection makes way for it`() {
        forEachRelay(150) {
            pool.connectEphemeralRelay(it)
            pool.ensureGroupRelay(it)
        }
        assertOnlyHeldOnesAreOpen()
    }

    @Test fun `none stays open when it's closed right after it was asked for`() {
        forEachRelay(75) {
            pool.ensureGroupRelay(it)
            pool.removeGroupRelay(it)
            pool.ensureGroupRelay(it)
            pool.disconnectAll()
        }
        assertEquals(0, held("groupRelays").size)
        assertOnlyHeldOnesAreOpen()
    }

    @Test fun `none stays open when one relay is closed while it's being added`() {
        forEachRelay(150) { atOnce({ pool.ensureGroupRelay(it) }, { pool.ensureGroupRelay(it) }, { pool.removeGroupRelay(it) }) }
        assertOnlyHeldOnesAreOpen()
        repeat(150) { n -> pool.removeGroupRelay(url(n)) }
        assertEquals(0, held("relayIndex").size)
        assertOnlyHeldOnesAreOpen()
    }

    @Test fun `none stays open when all are closed while one is being added`() {
        forEachRelay(150) { atOnce({ pool.ensureGroupRelay(it) }, { pool.ensureGroupRelay(it) }, { pool.disconnectAll() }) }
        assertOnlyHeldOnesAreOpen()
        pool.disconnectAll()
        assertOnlyHeldOnesAreOpen()
    }

    @Test fun `a relay that is closed while it's being added isn't found any more`() {
        // Nothing is connected here, so it can be tried many more times.
        use(OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build())
        repeat(3_000) { n ->
            atOnce({ pool.ensureGroupRelay(url(n % 150)) }, { pool.removeGroupRelay(url(n % 150)) })
            assertIndexMatches()
        }
    }
}
