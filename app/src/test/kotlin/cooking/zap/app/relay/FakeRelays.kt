package cooking.zap.app.relay

import android.content.ContextWrapper
import android.content.SharedPreferences
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.RelayListRepository
import cooking.zap.app.viewmodel.FakeSharedPreferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The app's real [RelayPool], with every connection sent to a server in this test.
 * Relays are named by host, such as `pantry.zap.cooking`.
 */
internal class FakeRelays : AutoCloseable {
    enum class Mode { ANSWERS, IGNORES_UNTIL, SILENT, REFUSES, DOWN }

    /** What every relay does, unless [modes] says otherwise for that host. */
    @Volatile var all = Mode.ANSWERS
    val modes = ConcurrentHashMap<String, Mode>()
    /** How long a host waits before it answers a request. */
    val lateMs = ConcurrentHashMap<String, Long>()
    /** Host to request, for everything the app asked. */
    val asked = CopyOnWriteArrayList<Pair<String, String>>()
    /** Host to subscription, for every request the app closed. */
    val closed = CopyOnWriteArrayList<Pair<String, String>>()
    /** What a host that is DOWN says. */
    @Volatile var downCode = 503
    /** How long every relay takes to connect. */
    @Volatile var connectMs = 0L
    /** Host to event. `*` is held by every relay. */
    val events = CopyOnWriteArrayList<Pair<String, NostrEvent>>()

    /** Host to event, for everything the app published. */
    val published = CopyOnWriteArrayList<Pair<String, NostrEvent>>()

    /** Whether a host takes an event. Taken ones are kept in [events]. Null, the default, is no answer. */
    @Volatile var takes: (String, NostrEvent) -> Boolean? = { _, _ -> null }

    /** A taken deletion takes what it names out of [events], as most relays do. */
    @Volatile var appliesDeletions = false

    /** Honor a request's `since` too, and send newest first. `until` and `limit` count either way. */
    @Volatile var pages = false

    /** Relays send events of anyone, whoever was asked for. */
    @Volatile var ignoresAuthors = false

    /** Host to subscription, for every request that arrived. */
    val requests = CopyOnWriteArrayList<Pair<String, String>>()

    /** Subscription to the number of the connection it came in on, counted over all hosts, for every request. */
    val cameInOn = CopyOnWriteArrayList<Pair<String, Int>>()

    /** What answers a request again, for each one that arrived. */
    private val again = CopyOnWriteArrayList<Triple<String, String, () -> Unit>>()

    /**
     * Answers every request [host] has had, as it would now. For one that was left waiting.
     * [name] limits it to requests that start with it: an event sent for a request the app
     * already closed is dropped, and so is its next copy.
     */
    fun answerOpen(host: String, name: String = "") =
        again.filter { it.first == host && it.second.startsWith(name) }.forEach { it.third() }

    /** End every request twice, as when the pool asks twice while a relay connects. */
    @Volatile var endsTwice = false

    /** What to send just before the answer to a request with this name, such as a late answer to an earlier one. */
    @Volatile var sendsFirst: (String) -> List<String> = { emptyList() }

    /** Requests for this kind get no answer, on any host. */
    @Volatile var silentKind: Int? = null

    /** Hosts that want a login before a request, and repeat one challenge per connection, like our inbox. */
    val wantsLogin = CopyOnWriteArrayList<String>()

    /** Hosts in [asksOnWrite] refuse a request only after the login it needed was accepted. */
    @Volatile var refusesAfterLogin = false

    /** Runs between asking for a login and refusing the request that needs it. */
    @Volatile var beforeRefusal: () -> Unit = {}

    /**
     * Hosts that keep rooms, like our Pantry. Anyone may read what a room is and who is in it, and the
     * messages of [publicRooms]. Asking for anything else starts a login. A change without one is refused,
     * and that doesn't start one.
     */
    val keepsRooms = CopyOnWriteArrayList<String>()
    val publicRooms = CopyOnWriteArrayList<String>()

    /** Hosts that only ask for a login when something is published. */
    val asksOnWrite = CopyOnWriteArrayList<String>()

    /** What a host in [keepsRooms] or [asksOnWrite] says to a good login. Null is no answer. */
    @Volatile var loginAnswer: Boolean? = true

    /** Every login that arrived, and everything refused for the lack of one. */
    val logins = CopyOnWriteArrayList<Pair<String, NostrEvent>>()
    val refused = CopyOnWriteArrayList<Pair<String, NostrEvent>>()

    /** Why a host didn't take an event. */
    @Volatile var reason = ""

    /** Whether the connection drops once the event is in, before the app hears about it. */
    @Volatile var dropsAfter: (NostrEvent) -> Boolean = { false }

    private val sockets = CopyOnWriteArrayList<Pair<String, WebSocket>>()

    /** [host] ends its connections. */
    fun drop(host: String) = sockets.filter { it.first == host }.forEach { it.second.close(1001, null) }

    /** Runs [then] once, when the app is about to give [host] this event or to queue it for that relay. */
    fun beforeGiven(host: String, eventId: String, then: () -> Unit) {
        val relay = relayAt(host)
        val before = relay.onEvent
        relay.onEvent = { message ->
            before?.invoke(message)
            if (SentEvent.of(message)?.id == eventId) {
                relay.onEvent = before
                then()
            }
        }
    }

    /** Runs [then] every time the app is about to give [host] an event, before the connection is looked at. */
    fun onGiven(host: String, then: (NostrEvent) -> Unit) {
        val relay = relayAt(host)
        val before = relay.onEvent
        relay.onEvent = { message ->
            before?.invoke(message)
            then(NostrEvent.fromJson(Json.parseToJsonElement(message).jsonArray[1].toString()))
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun relayAt(host: String) =
        (RelayPool::class.java.getDeclaredField("relayIndex").apply { isAccessible = true }.get(pool) as Map<String, Relay>).getValue("wss://$host")

    /** How many connections a host was asked for. */
    val connections = CopyOnWriteArrayList<String>()
    private val opened = AtomicInteger()

    private val server = MockWebServer()
    var pool: RelayPool
        private set

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val host = request.path!!.trim('/')
                Thread.sleep(connectMs)
                if (mode(host) == Mode.DOWN) return MockResponse().setResponseCode(downCode)
                connections += host
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    private val challenge = "challenge-${System.nanoTime()}"
                    private val number = opened.incrementAndGet()
                    private var loggedIn = false
                    private var lateRefusal: String? = null

                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        sockets += host to webSocket
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val m = Json.parseToJsonElement(text).jsonArray
                        if (m[0].jsonPrimitive.content == "EVENT") {
                            val event = NostrEvent.fromJson(m[1].toString())
                            if (!loggedIn && (host in keepsRooms || host in asksOnWrite)) {
                                refused += host to event
                                val why = if (host in keepsRooms) "restricted: kind ${event.kind} requires authentication on this relay" else {
                                    webSocket.send("[\"AUTH\",\"$challenge\"]")
                                    "auth-required: log in first"
                                }
                                webSocket.send("""["OK","${event.id}",false,"$why"]""")
                                return
                            }
                            published += host to event
                            val taken = takes(host, event)
                            if (taken == true) {
                                events += host to event
                                if (appliesDeletions && event.kind == 5) events.removeIf { (on, old) -> (on == host || on == "*") && event.deletes(old) }
                            }
                            if (dropsAfter(event)) webSocket.cancel()
                            else if (taken != null) webSocket.send("""["OK","${event.id}",$taken,"${if (taken) "" else reason}"]""")
                        }
                        if (m[0].jsonPrimitive.content == "AUTH") {
                            val login = NostrEvent.fromJson(m[1].toString())
                            val good = listOf("challenge", challenge) in login.tags
                            if (host in keepsRooms || host in asksOnWrite) {
                                logins += host to login
                                loggedIn = good && loginAnswer == true
                                (if (good) loginAnswer else false)?.let { webSocket.send("""["OK","${login.id}",$it,""]""") }
                                lateRefusal?.let(webSocket::send)
                                lateRefusal = null
                            } else if (good) loggedIn = true
                        }
                        if (m[0].jsonPrimitive.content == "CLOSE") closed += host to m[1].jsonPrimitive.content
                        if (m[0].jsonPrimitive.content != "REQ") return
                        asked += host to text
                        lateMs[host]?.let(Thread::sleep)
                        cameInOn += m[1].jsonPrimitive.content to number
                        requests += host to m[1].jsonPrimitive.content
                        again += Triple(host, m[1].jsonPrimitive.content) { answer(webSocket, m) }
                        if (!loggedIn && (host in wantsLogin || host in keepsRooms && m.drop(2).any { isPrivate(it.jsonObject) })) {
                            webSocket.send("[\"AUTH\",\"$challenge\"]")
                            beforeRefusal()
                            val refusal = "[\"CLOSED\",${m[1]},\"auth-required: log in first\"]"
                            if (refusesAfterLogin) lateRefusal = refusal else webSocket.send(refusal)
                            return
                        }
                        if (m.drop(2).any { f -> f.jsonObject["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == silentKind } == true }) return
                        answer(webSocket, m)
                    }

                    private fun answer(webSocket: WebSocket, m: JsonArray) {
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
        val pool = RelayPool()
        val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder().url(server.url("/" + chain.request().url.host))
                    .removeHeader("Sec-WebSocket-Extensions").build(),
            )
        }.build()
        RelayPool::class.java.getDeclaredField("client").apply { isAccessible = true }.set(pool, client)
        return pool
    }

    private fun NostrEvent.deletes(old: NostrEvent): Boolean {
        val address = "${old.kind}:${old.pubkey}:${old.tags.firstOrNull { it[0] == "d" }?.get(1).orEmpty()}"
        return old.pubkey == pubkey && (listOf("e", old.id) in tags || old.created_at <= created_at && listOf("a", address) in tags)
    }

    private fun mode(host: String) = modes[host] ?: all

    private fun asRead(host: String, filter: JsonObject) =
        if (mode(host) == Mode.IGNORES_UNTIL) JsonObject(filter - "until") else filter

    /** A filter with a limit gets the newest ones that match, in the order they're held unless [pages] is on. */
    private fun newest(held: List<NostrEvent>, filter: JsonObject): List<NostrEvent> {
        val since = filter["since"]?.jsonPrimitive?.long?.takeIf { pages } ?: 0
        val matching = held.filter { it.created_at >= since && matches(it, filter) }
        val limit = filter["limit"]?.jsonPrimitive?.int ?: if (pages) Int.MAX_VALUE else return matching
        val sent = matching.withIndex().sortedByDescending { it.value.created_at }.take(limit)
        return (if (pages) sent else sent.sortedBy { it.index }).map { it.value }
    }

    private fun isPrivate(filter: JsonObject): Boolean {
        val kinds = filter["kinds"]?.jsonArray?.map { it.jsonPrimitive.int }.orEmpty()
        if (kinds.isNotEmpty() && kinds.all { it in 39000..39009 }) return false
        val rooms = filter["#h"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        return rooms.isEmpty() || rooms.any { it !in publicRooms }
    }

    private fun matches(event: NostrEvent, filter: JsonObject): Boolean {
        fun list(name: String) = filter[name]?.jsonArray?.map { it.jsonPrimitive.content }
        fun tag(name: String) = event.tags.filter { it[0] == name }.map { it[1] }
        return (filter["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == event.kind } ?: true) &&
            (filter["until"]?.jsonPrimitive?.long?.let { event.created_at <= it } ?: true) &&
            (ignoresAuthors || list("authors")?.contains(event.pubkey) ?: true) &&
            (list("ids")?.contains(event.id) ?: true) &&
            (list("#p")?.any { it in tag("p") } ?: true) &&
            (list("#A")?.any { it in tag("A") } ?: true) &&
            (list("#d")?.any { it in tag("d") } ?: true) &&
            (list("#h")?.any { it in tag("h") } ?: true) &&
            (list("#a")?.any { it in tag("a") } ?: true) &&
            (list("#e")?.any { it in tag("e") } ?: true) &&
            (list("#t")?.any { it in tag("t") } ?: true)
    }

    /** An outbox router that knows only [author]'s relay list, checked: the default relays. */
    fun outboxRouter(author: String? = null) = OutboxRouter(pool, relayListsFor(author))

    /** How many requests asked for [kind], on [host] or anywhere. */
    fun asks(kind: Int, host: String? = null) = asked.count { (on, text) ->
        (host == null || on == host) && Json.parseToJsonElement(text).jsonArray.drop(2)
            .any { f -> f.jsonObject["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == kind } == true }
    }

    override fun close() {
        pool.updateRelays(emptyList())
        runCatching { server.shutdown() }
    }
}

/**
 * A relay that drops the connection at the first event, asks for a login at the next one, and is
 * like any other after that.
 */
internal class DropsThenWantsLogin {
    private val events = ConcurrentHashMap<String, Int>()

    /** Whether this was all the relay does with it. */
    fun hears(webSocket: WebSocket, url: String, eventId: String): Boolean = when (events.merge(url, 1, Int::plus)) {
        1 -> { webSocket.cancel(); true }
        2 -> {
            webSocket.send("""["AUTH","challenge of $url"]""")
            webSocket.send("""["OK","$eventId",false,"auth-required: log in first"]""")
        }
        else -> false
    }

    /** How many events every one of [urls] was sent. */
    fun heard(urls: List<String>) = urls.map { events[it] ?: 0 }
}

/**
 * The app's relay lists, on an empty phone that knows only [author]'s: the default relays.
 *
 * @param unchecked the relay on a list an earlier version saved for [author] without checking it.
 */
internal fun relayListsFor(author: String? = null, unchecked: String? = null): RelayListRepository {
    val files = HashMap<String, SharedPreferences>()
    if (unchecked != null) {
        files["wisp_relay_lists"] = FakeSharedPreferences().apply {
            values["rl_$author"] = """[{"url":"$unchecked"}]"""
            values["rl_ts_$author"] = 1_900_000_000L
        }
    }
    val lists = RelayListRepository(object : ContextWrapper(null) {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
    })
    if (author != null && unchecked == null) {
        lists.updateFromEvent(NostrEvent.createUnsigned(author, 10002, "", RelayConfig.DEFAULTS.map { listOf("r", it.url) }, 1))
    }
    return lists
}
