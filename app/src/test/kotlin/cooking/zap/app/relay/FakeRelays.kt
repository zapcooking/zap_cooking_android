package cooking.zap.app.relay

import android.util.LruCache
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.RelayListRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The app's real [RelayPool], with every connection sent to a server in this test.
 * Relays are named by host, such as `pantry.zap.cooking`.
 */
internal class FakeRelays : AutoCloseable {
    enum class Mode { ANSWERS, IGNORES_UNTIL, SILENT, REFUSES, DOWN }

    /** What every relay does, unless [modes] says otherwise for that host. */
    @Volatile var all = Mode.ANSWERS
    val modes = ConcurrentHashMap<String, Mode>()
    /** How long every relay takes to connect. */
    @Volatile var connectMs = 0L
    /** Host to event. `*` is held by every relay. */
    val events = CopyOnWriteArrayList<Pair<String, NostrEvent>>()

    /** Host to event, for everything the app published. */
    val published = CopyOnWriteArrayList<Pair<String, NostrEvent>>()

    /** Whether a host takes an event. Taken ones are kept in [events]. Null, the default, is no answer. */
    @Volatile var takes: (String, NostrEvent) -> Boolean? = { _, _ -> null }

    /** Honor a request's `since` too, and always send newest first. `until` and `limit` count either way. */
    @Volatile var pages = false

    /** Host to subscription, for every request that arrived. */
    val requests = CopyOnWriteArrayList<Pair<String, String>>()

    /** End every request twice, as when the pool asks twice while a relay connects. */
    @Volatile var endsTwice = false

    /** What to send just before the answer to a request with this name, such as a late answer to an earlier one. */
    @Volatile var sendsFirst: (String) -> List<String> = { emptyList() }

    /** Requests for this kind get no answer, on any host. */
    @Volatile var silentKind: Int? = null

    /** Hosts that want a login before a request, and repeat one challenge per connection, like our inbox. */
    val wantsLogin = CopyOnWriteArrayList<String>()

    private val server = MockWebServer()
    var pool: RelayPool
        private set

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val host = request.path!!.trim('/')
                Thread.sleep(connectMs)
                if (mode(host) == Mode.DOWN) return MockResponse().setResponseCode(503)
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    private val challenge = "challenge-${System.nanoTime()}"
                    private var loggedIn = false

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val m = Json.parseToJsonElement(text).jsonArray
                        if (m[0].jsonPrimitive.content == "EVENT") {
                            val event = NostrEvent.fromJson(m[1].toString())
                            published += host to event
                            takes(host, event)?.let {
                                if (it) events += host to event
                                webSocket.send("""["OK","${event.id}",$it,""]""")
                            }
                        }
                        if (m[0].jsonPrimitive.content == "AUTH") {
                            val login = NostrEvent.fromJson(m[1].toString())
                            if (listOf("challenge", challenge) in login.tags) loggedIn = true
                        }
                        if (m[0].jsonPrimitive.content != "REQ") return
                        requests += host to m[1].jsonPrimitive.content
                        if (host in wantsLogin && !loggedIn) {
                            webSocket.send("[\"AUTH\",\"$challenge\"]")
                            webSocket.send("[\"CLOSED\",${m[1]},\"auth-required: log in first\"]")
                            return
                        }
                        if (m.drop(2).any { f -> f.jsonObject["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == silentKind } == true }) return
                        when (mode(host)) {
                            Mode.ANSWERS, Mode.IGNORES_UNTIL -> {
                                sendsFirst(m[1].jsonPrimitive.content).forEach { webSocket.send(it) }
                                val held = events.filter { (on, _) -> on == "*" || on == host }.map { it.second }
                                for (event in m.drop(2).flatMap { newest(held, asRead(host, it.jsonObject)) }.distinct()) {
                                    val json = Json.parseToJsonElement(ClientMessage.event(event)).jsonArray[1]
                                    webSocket.send("""["EVENT",${m[1]},$json]""")
                                }
                                repeat(if (endsTwice) 2 else 1) { webSocket.send("""["EOSE",${m[1]}]""") }
                            }
                            Mode.REFUSES -> webSocket.send("""["CLOSED",${m[1]},"error: try later"]""")
                            else -> Unit
                        }
                    }
                })
            }
        }
        server.start()
        pool = connectedPool()
    }

    /** The app was closed and opened again: its old connections, and late answers on them, are gone. */
    fun appRestarted() {
        pool.updateRelays(emptyList())
        pool = connectedPool()
    }

    private fun connectedPool(): RelayPool {
        val pool = RelayPool(null)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder().url(server.url("/" + chain.request().url.host))
                    .removeHeader("Sec-WebSocket-Extensions").build(),
            )
        }.build()
        RelayPool::class.java.getDeclaredField("client").apply { isAccessible = true }.set(pool, client)
        return pool
    }

    private fun mode(host: String) = modes[host] ?: all

    private fun asRead(host: String, filter: JsonObject) =
        if (mode(host) == Mode.IGNORES_UNTIL) JsonObject(filter - "until") else filter

    /** A filter with a limit gets the newest ones that match. */
    private fun newest(held: List<NostrEvent>, filter: JsonObject): List<NostrEvent> {
        val since = filter["since"]?.jsonPrimitive?.long?.takeIf { pages } ?: 0
        val matching = held.filter { it.created_at >= since && matches(it, filter) }
        val limit = filter["limit"]?.jsonPrimitive?.int ?: if (pages) Int.MAX_VALUE else return matching
        return matching.sortedByDescending { it.created_at }.take(limit)
    }

    private fun matches(event: NostrEvent, filter: JsonObject): Boolean {
        fun list(name: String) = filter[name]?.jsonArray?.map { it.jsonPrimitive.content }
        fun tag(name: String) = event.tags.filter { it[0] == name }.map { it[1] }
        return (filter["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == event.kind } ?: true) &&
            (filter["until"]?.jsonPrimitive?.long?.let { event.created_at <= it } ?: true) &&
            (list("authors")?.contains(event.pubkey) ?: true) &&
            (list("ids")?.contains(event.id) ?: true) &&
            (list("#p")?.any { it in tag("p") } ?: true) &&
            (list("#d")?.any { it in tag("d") } ?: true) &&
            (list("#t")?.any { it in tag("t") } ?: true)
    }

    /** An outbox router that knows only [author]'s relay list, without the phone storage it's kept in. */
    fun outboxRouter(author: String? = null): OutboxRouter {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val lists = type.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, RelayListRepository::class.java) as RelayListRepository
        RelayListRepository::class.java.getDeclaredField("cache").apply { isAccessible = true }
            .set(lists, LruCache<String, List<RelayConfig>>(1).apply { if (author != null) put(author, RelayConfig.DEFAULTS) })
        return OutboxRouter(pool, lists)
    }

    override fun close() {
        pool.updateRelays(emptyList())
        runCatching { server.shutdown() }
    }
}
