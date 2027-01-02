package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.GroceryEvents
import cooking.zap.app.nostr.GroceryEvents.GroceryItem
import cooking.zap.app.nostr.GroceryEvents.GroceryList
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.relay.DropsThenWantsLogin
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.relayListsFor
import cooking.zap.app.viewmodel.PhoneStorage
import cooking.zap.app.repo.GroceryRepository.NotDeleted
import cooking.zap.app.repo.GroceryRepository.NotSaved
import cooking.zap.app.repo.GroceryRepository.WriteResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.ConcurrentHashMap

/**
 * A grocery list is one saved record, so every save replaces all of it. Lists that didn't
 * load must never look like "you have none", and a save must never replace a newer version: the
 * cook's changes go on top of it, or wait.
 *
 * Runs the real repository and relay pool. Every relay connection is sent to a server in
 * this test, and the keys are made for the run.
 */
class GroceryLoadTest {
    @get:Rule val limit: Timeout = Timeout.seconds(60)

    private enum class Mode { ANSWERS, SILENT, REFUSES, DOWN }

    private val urls = RelayConfig.DEFAULTS.map { it.url }
    private val modes = ConcurrentHashMap<String, Mode>()
    /** Per relay, the newest event for each author and d-tag. */
    private val stored = ConcurrentHashMap<String, HashMap<String, JsonObject>>()
    private val server = MockWebServer()
    private lateinit var client: OkHttpClient

    /** While set, relays keep their answers to the check before a save or delete until [releaseChecks]. */
    @Volatile private var holdChecks = false
    private val heldChecks = java.util.concurrent.LinkedBlockingQueue<() -> Unit>()

    private fun whenReleased(subId: String, answer: () -> Unit) {
        if (holdChecks && subId.startsWith("grocery-check-")) heldChecks += answer else answer()
    }

    private fun releaseChecks() {
        holdChecks = false
        while (true) (heldChecks.poll() ?: break)()
    }
    private lateinit var pool: RelayPool

    /** A signer that can be slow, or say no. */
    private class TestSigner(val inner: NostrSigner) : NostrSigner by inner {
        // Each is read before the test hears that the signer was asked: the test may then set the next one.
        @Volatile var slow: CompletableDeferred<Unit>? = null
        @Volatile var encrypting = CompletableDeferred<Unit>()
        @Volatile var deniesSaves = false
        @Volatile var deniesDeletes = false
        @Volatile var slowDelete: CompletableDeferred<Unit>? = null
        val deleting = CompletableDeferred<Unit>()
        @Volatile var slowUnlock: CompletableDeferred<Unit>? = null
        @Volatile var unlocking = CompletableDeferred<Unit>()
        /** How many times it was asked to approve a save. */
        val approvals = java.util.concurrent.atomic.AtomicInteger()
        /** What the cook declines to unlock. */
        val locked: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Everything it was asked to unlock. */
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()

        /** For the test itself: never slow or refused. */
        suspend fun readDirectly(ciphertext: String, peerPubkeyHex: String) = inner.nip44Decrypt(ciphertext, peerPubkeyHex)

        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
            if (kind == 5) {
                if (deniesDeletes) throw SignerCancelledException("no")
                val hold = slowDelete
                deleting.complete(Unit)
                hold?.await()
            }
            return inner.signEvent(kind, content, tags, createdAt)
        }

        override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String): String {
            approvals.incrementAndGet()
            if (deniesSaves) throw SignerCancelledException("no")
            val hold = slow
            encrypting.complete(Unit)
            hold?.await()
            return inner.nip44Encrypt(plaintext, peerPubkeyHex)
        }

        override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String): String {
            asked += ciphertext
            if (ciphertext in locked) throw SignerCancelledException("no")
            val hold = slowUnlock
            unlocking.complete(Unit)
            hold?.await()
            return inner.nip44Decrypt(ciphertext, peerPubkeyHex)
        }
    }

    private fun newSigner() = Keys.generate().let { TestSigner(LocalSigner(it.privkey, it.pubkey)) }
    private val me = newSigner()
    private val someoneElse = newSigner()
    @Volatile private var signedIn: TestSigner = me
    private val onPhone = ArrayList<NostrEvent>()
    /** The most a relay sends at once, whatever it's asked for. */
    @Volatile private var pageCap = 500
    /** Relays send later pages, but never say they've ended. */
    @Volatile private var laterPagesHang = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val repos = mutableListOf<GroceryRepository>()

    // ---- relays -------------------------------------------------------------

    private fun JsonObject.tag(name: String) = this["tags"]!!.jsonArray.map { it.jsonArray }
        .firstOrNull { it[0].jsonPrimitive.content == name }?.get(1)?.jsonPrimitive?.content
    private fun JsonObject.at() = this["created_at"]!!.jsonPrimitive.long
    private fun JsonObject.author() = this["pubkey"]!!.jsonPrimitive.content
    private fun raw(e: NostrEvent) = Json.parseToJsonElement(ClientMessage.event(e)).jsonArray[1].jsonObject

    private fun store(url: String, e: JsonObject) = synchronized(stored) {
        if (e["kind"]!!.jsonPrimitive.int == 5) {
            deletions.getOrPut(url) { ArrayList() }.add(e)
            return@synchronized
        }
        if (e["kind"]!!.jsonPrimitive.int != 30078) return@synchronized
        val key = "${e.author()}|${e.tag("d")}"
        val relay = stored.getOrPut(url) { HashMap() }
        if ((relay[key]?.at() ?: 0L) < e.at()) relay[key] = e
    }

    /** Deletions each relay holds. They leave the lists themselves alone, as a relay that missed one does. */
    private val deletions = HashMap<String, MutableList<JsonObject>>()

    /** These say they didn't take an event, though some still store it. */
    private val refuseEvents: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val storeAnyway: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** How many events each relay was sent. */
    private val offered = ConcurrentHashMap<String, Int>()

    /** Relay lists, held by every relay that answers. */
    private val relayLists = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()

    @Volatile private var relayListsUnanswered = false

    /** Set when relays lose the connection at the next save. */
    @Volatile private var drops: DropsThenWantsLogin? = null

    /** What every relay does once it has been sent a save. */
    @Volatile private var afterSave: Mode? = null

    private fun onRelay(url: String, filter: JsonObject): List<JsonObject> = synchronized(stored) {
        if (filter["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == 10002 } == true) return relayLists.toList()
        if (filter["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == 5 } == true) {
            val wanted = filter["#a"]!!.jsonArray.map { it.jsonPrimitive.content }
            return deletions[url].orEmpty().filter { e ->
                e["tags"]!!.jsonArray.any { it.jsonArray[0].jsonPrimitive.content == "a" && it.jsonArray[1].jsonPrimitive.content in wanted }
            }
        }
        val ds = filter["#d"]?.jsonArray?.map { it.jsonPrimitive.content }
        val authors = filter["authors"]?.jsonArray?.map { it.jsonPrimitive.content }
        val until = filter["until"]?.jsonPrimitive?.long ?: Long.MAX_VALUE
        stored[url]?.values.orEmpty().filter {
            (ds == null || it.tag("d") in ds) && (authors == null || it.author() in authors) && it.at() <= until
        }.sortedByDescending { it.at() }.take(minOf(filter["limit"]?.jsonPrimitive?.int ?: 500, pageCap))
    }

    private fun setAll(mode: Mode) = urls.forEach { modes[it] = mode }

    /** How often each relay was asked to connect while it was down. */
    private val turnedAway = ConcurrentHashMap<String, Int>()

    /** Relays are down, then work again just after the app was turned away. It now waits six seconds to try again. */
    private suspend fun backJustAfterATry() {
        // The relay turns it away a moment before the app knows. Until then it still waits for that try.
        withTimeout(10_000) {
            while (urls.any { (turnedAway[it] ?: 0) < 2 } || stillTrying()) delay(20)
        }
        setAll(Mode.ANSWERS)
    }

    private fun stillTrying() = client.dispatcher.runningCalls().any { "wss://" + it.request().url.host in urls }

    @Before
    fun up() = runBlocking {
        setAll(Mode.ANSWERS)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = "wss://" + request.path!!.trim('/')
                if (modes[url] == Mode.DOWN) {
                    turnedAway.merge(url, 1, Int::plus)
                    return MockResponse().setResponseCode(503)
                }
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val m = Json.parseToJsonElement(text).jsonArray
                        when (m[0].jsonPrimitive.content) {
                            "AUTH" -> webSocket.send("""["OK",${m[1].jsonObject["id"]},true,""]""")
                            "EVENT" -> {
                                val id = m[1].jsonObject["id"]!!.jsonPrimitive.content
                                if (drops?.hears(webSocket, url, id) == true) return
                                offered.merge(url, 1, Int::plus)
                                val took = url !in refuseEvents
                                if (took || url in storeAnyway) store(url, m[1].jsonObject)
                                afterSave?.let { setAll(it) }
                                webSocket.send("""["OK",${m[1].jsonObject["id"]},$took,""]""")
                            }
                            "REQ" -> if (relayListsUnanswered && m[2].jsonObject["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == 10002 } == true) {
                                Unit
                            } else when (modes[url] ?: Mode.ANSWERS) {
                                Mode.ANSWERS -> whenReleased(m[1].jsonPrimitive.content) {
                                    m.drop(2).flatMap { onRelay(url, it.jsonObject) }.forEach { webSocket.send("""["EVENT",${m[1]},$it]""") }
                                    if (m[2].jsonObject["until"] == null || !laterPagesHang) {
                                        webSocket.send("""["EOSE",${m[1]}]""")
                                    }
                                }
                                Mode.REFUSES -> webSocket.send("""["CLOSED",${m[1]},"error: try later"]""")
                                else -> Unit
                            }
                        }
                    }
                })
            }
        }
        server.start()
    }

    @After
    fun down() {
        repos.forEach { it.reset() }
        scope.cancel()
        if (::pool.isInitialized) pool.updateRelays(emptyList())
        server.shutdown()
    }

    private fun connect() = runBlocking {
        pool = RelayPool()
        client = OkHttpClient.Builder().addInterceptor { c ->
            c.proceed(
                c.request().newBuilder().url(server.url("/" + c.request().url.host))
                    .removeHeader("Sec-WebSocket-Extensions").build(),
            )
        }.build()
        RelayPool::class.java.getDeclaredField("client").apply { isAccessible = true }.set(pool, client)
        pool.updateRelays(RelayConfig.DEFAULTS)
        val up = urls.count { modes[it] != Mode.DOWN }
        withTimeout(10_000) { pool.connectedCount.first { it == up } }
    }

    // ---- the app ------------------------------------------------------------

    /** Whose relay lists the phone knows. */
    private var relayListsKnown = relayListsFor()
    private fun router() = OutboxRouter(pool, relayListsKnown)

    private lateinit var repo: GroceryRepository
    @Volatile private var storageFails = false

    /** What the phone keeps for each account. */
    private val phone = ConcurrentHashMap<String, String>()
    @Volatile private var phoneUnreadable = false
    private val unsent = object : UnsentGroceryStore {
        override fun read(author: String) = if (phoneUnreadable) error("unreadable") else phone[author]
        override fun write(author: String, text: String?) {
            if (text == null) phone.remove(author) else phone[author] = text
        }
    }

    /** The plain file can always be read. */
    private val later = ConcurrentHashMap<String, String>()
    private val laterStore = object : UnsentGroceryStore {
        override fun read(author: String) = later[author]
        override fun write(author: String, text: String?) {
            if (text == null) later.remove(author) else later[author] = text
        }
    }

    /** The app is closed and opened again. */
    private suspend fun reopen(deleted: DeletedEventsRepository = deletedEventsForTest()) {
        settle()
        repo.reset()
        open(deleted)
    }

    /** Where the app's other screens put what they receive. */
    private lateinit var events: EventRepository

    private fun open(deleted: DeletedEventsRepository = deletedEventsForTest()): GroceryRepository {
        if (!::pool.isInitialized) connect()
        events = EventRepository().also { it.deletedEventsRepo = deleted }
        repo = GroceryRepository(
            pool, router(), events, scope,
            userPubkeyProvider = { signedIn.pubkeyHex },
            signerProvider = { signedIn },
            savedOnPhone = { author -> if (storageFails) error("storage") else onPhone.filter { it.pubkey == author } },
            unsentStore = unsent,
            laterStore = laterStore,
            readTimeouts = OwnRecordReader.Timeouts(connectMs = 1_000, silentMs = 1_500, slowGraceMs = 400, downGraceMs = 100),
        )
        repo.confirmMs = 1_000
        repos += repo
        return repo
    }

    private suspend fun load(then: () -> Unit = { repo.load() }) {
        then()
        loaded()
    }

    private suspend fun loaded() {
        withTimeout(20_000) { repo.isLoading.first { !it } }
        settle()
    }

    /**
     * A load then saves any edit still waiting. Let that finish, or it can save one the test
     * makes next. Not for long: some tests have a signer that never answers.
     */
    private suspend fun settle() {
        withTimeoutOrNull(700) { while (scope.coroutineContext.job.children.any { it.isActive }) delay(5) }
    }

    /** A saved list whose items are [items]. */
    private suspend fun list(
        at: Long,
        vararg items: String,
        id: String = "a",
        signer: TestSigner = me,
    ): NostrEvent = GroceryEvents.createListEvent(
        signer.inner,
        GroceryList(id, "List $id", items.map { GroceryItem(id = it, name = it) }, emptyList(), null, at, at),
    ).also { assertEquals(at, it.created_at) }

    private fun save(e: NostrEvent, vararg on: String = urls.toTypedArray()) = on.forEach { store(it, raw(e)) }

    private fun add(text: String, id: String = "a") = repo.addItem(id, GroceryItem(id = text, name = text))
    private fun shown(id: String = "a") = repo.lists.value.firstOrNull { it.id == id }?.items?.map { it.name }
    private fun status() = repo.status.value
    private fun notice(id: String = "a") = status().notices[id]
    private suspend fun awaitWhy(why: NotSaved?, id: String = "a") = withTimeout(20_000) {
        repo.status.first { it.notices[id]?.why == why && (why != null || !repo.isDirty(id)) }
    }
    /**
     * The phone's own copy of unsent changes counts too. After the app is opened again they are read
     * back in the background, and until then the list doesn't look changed.
     */
    private suspend fun awaitSaved(vararg items: String, id: String = "a") = withTimeout(20_000) {
        while (repo.isDirty(id) || phone[signedIn.pubkeyHex] != null || saved(id) != items.toList()) delay(50)
    }
    private suspend fun delete(id: String = "a") = repo.deleteList(id)!!.join()

    /** What [url] holds for a list, once it has settled. Null when it isn't there. */
    private suspend fun saved(id: String = "a", signer: TestSigner = me, url: String = urls[0]): List<String>? {
        delay(300)
        val e = synchronized(stored) { stored[url]?.get("${signer.pubkeyHex}|grocery-$id") } ?: return null
        val text = signer.readDirectly(e["content"]!!.jsonPrimitive.content, signer.pubkeyHex)
        return Json.parseToJsonElement(text).jsonObject["items"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
    }

    /** Starts saving, and returns once the signer is waiting for the cook: until `me.slow` completes. */
    private suspend fun startSlowSave(): Deferred<Unit> {
        me.encrypting = CompletableDeferred()
        me.slow = CompletableDeferred()
        return scope.async { repo.saveNow("a") }.also { withTimeout(5_000) { me.encrypting.await() } }
    }

    // ---- loading ------------------------------------------------------------

    @Test
    fun relaysAnswer_listsLoadAndTakeAnEdit() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        assertFalse(status().loadFailed)
        assertTrue(add("Eggs"))
        repo.saveNow("a")
        assertEquals(listOf("Milk", "Eggs"), saved())
    }

    @Test
    fun newCook_hasNone() = runBlocking {
        open(); load()
        assertTrue(status().initialized)
        assertFalse(status().loadFailed)
        assertTrue(repo.lists.value.isEmpty())
    }

    @Test
    fun relaysSilentOrRefusing_saysSo_andTryAgainLoadsThem() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open()
        for (mode in listOf(Mode.SILENT, Mode.REFUSES)) {
            setAll(mode)
            load()
            assertTrue("$mode", status().loadFailed)
            assertNull(shown())
        }
        setAll(Mode.ANSWERS)
        load { repo.retry() }
        assertFalse(status().loadFailed)
        assertEquals(listOf("Milk"), shown())
    }

    @Test
    fun relaysDown_saysSo() = runBlocking {
        setAll(Mode.DOWN)
        open(); load()
        assertTrue(status().loadFailed)
    }

    @Test
    fun oneOfThreeRelaysSaysNothing_isNotEnough() = runBlocking {
        save(list(1_760_000_000, "Milk"), urls[1], urls[2])
        modes[urls[1]] = Mode.SILENT
        modes[urls[2]] = Mode.SILENT
        open(); load()
        assertTrue(status().loadFailed)
    }

    /** That list could be anyone's, and its one relay says there are no lists. */
    @Test
    fun uncheckedRelayList_itsRelayDecidesNothing() = runBlocking {
        onPhone += list(1_760_000_000, "Milk")
        save(list(1_760_000_100, "Milk", "Bread"))
        relayListsKnown = relayListsFor(me.pubkeyHex, unchecked = "wss://bad.example.com")
        open()
        setAll(Mode.SILENT)
        load()
        assertTrue(status().loadFailed)
        assertTrue(add("Eggs"))
        repo.saveNow("a")
        awaitWhy(NotSaved.UNCONFIRMED)
        assertNull("the older copy isn't signed again", saved(url = "wss://bad.example.com"))
        assertEquals(listOf("Milk", "Bread"), saved())
    }

    @Test
    fun checkedRelayList_aNewCookHasNone() = runBlocking {
        relayListsKnown = relayListsFor(me.pubkeyHex)
        open(); load()
        assertFalse(status().loadFailed)
        assertTrue(repo.lists.value.isEmpty())
    }

    @Test
    fun failedRefresh_keepsListsOnScreen() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        setAll(Mode.SILENT)
        load()
        assertTrue(status().loadFailed)
        assertEquals(listOf("Milk"), shown())
        assertTrue("it can still be changed", add("Eggs"))
    }

    @Test
    fun moreRecordsThanOneAnswer_findsTheOldestList() = runBlocking {
        pageCap = 10
        save(list(1_700_000_000, "Milk", id = "oldest"))
        // Meal plans and other records of the same kind come first.
        repeat(35) { i ->
            save(me.signEvent(30078, "x", listOf(listOf("d", "mealplan-$i")), 1_760_000_000L + i / 3))
        }
        open(); load()
        assertFalse(status().loadFailed)
        assertEquals(listOf("Milk"), shown("oldest"))
    }

    @Test
    fun aPageEndsPartwayThroughASecond_theRestOfThatSecondIsFound() = runBlocking {
        pageCap = 10
        repeat(9) { i -> save(me.signEvent(30078, "x", listOf(listOf("d", "mealplan-$i")), 1_760_000_000L + i)) }
        // The first page has room for one of these.
        for (id in listOf("x", "y", "z")) save(list(1_700_000_000, "Milk", id = id))
        open(); load()
        assertFalse(status().loadFailed)
        assertEquals(setOf("x", "y", "z"), repo.lists.value.map { it.id }.toSet())
    }

    @Test
    fun aPageThatNeverEnds_isNotEnough() = runBlocking {
        pageCap = 10
        save(list(1_700_000_000, "Milk", id = "oldest"))
        repeat(20) { i -> save(me.signEvent(30078, "x", listOf(listOf("d", "mealplan-$i")), 1_760_000_000L + i)) }
        laterPagesHang = true
        open(); load()
        assertTrue(status().loadFailed)
        assertNull(shown("oldest"))
    }

    @Test
    fun savedOnThePhone_isShownUntilRelaysAnswer() = runBlocking {
        onPhone += list(1_760_000_000, "Milk")
        save(list(1_760_000_100, "Milk", "Bread"))
        setAll(Mode.SILENT)
        open()
        repo.load()
        withTimeout(1_000) { repo.lists.first { it.isNotEmpty() } }
        loaded()
        assertTrue(status().loadFailed)
        assertEquals(listOf("Milk"), shown())

        setAll(Mode.ANSWERS)
        load()
        assertEquals(listOf("Milk", "Bread"), shown())
    }

    @Test
    fun phoneStorageFails_saysSo() = runBlocking {
        storageFails = true
        save(list(1_760_000_000, "Milk"))
        open(); load()
        assertTrue(status().loadFailed)
    }

    @Test
    fun deletedList_doesNotComeBack() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        delete()
        assertNull(shown())
        load()
        assertNull("the relays still have it", shown())
        reopen(); load()
        assertNull(shown())
    }

    @Test
    fun deletedWhileARefreshWaitsOnTheSigner_doesNotComeBack() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        save(list(1_760_000_000, "Soap", id = "b"))
        open(); load()
        save(list(1_760_000_100, "Soap", "Rice", id = "b"))
        me.unlocking = CompletableDeferred()
        me.slowUnlock = CompletableDeferred()
        repo.slowLoadMs = 200
        // "b" goes first, so this is stuck before it gets to "a".
        repo.retry("b")
        withTimeout(10_000) { me.unlocking.await() }
        withTimeout(5_000) { repo.isLoading.first { !it } }
        delete()
        assertNull(shown())

        me.slowUnlock!!.complete(Unit)
        withTimeout(10_000) { repo.status.first { !it.loadFailed } }
        assertEquals("the refresh finished", listOf("Soap", "Rice"), shown("b"))
        assertNull("it came back", shown())
    }

    @Test
    fun declinedDelete_keepsTheList_andItsUnsavedChange() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        me.deniesDeletes = true
        val result = nextResult()
        delete()
        assertEquals(WriteResult.DeleteStopped("a", "List a", NotDeleted.REFUSED), result.await())
        assertEquals(listOf("Milk", "Eggs"), shown())
        awaitSaved("Milk", "Eggs")
    }

    // ---- locked ---------------------------------------------------------------

    @Test
    fun lockedList_isCounted_andTheOthersLoad() = runBlocking {
        val locked = list(1_760_000_000, "Milk")
        save(locked)
        save(list(1_760_000_000, "Soap", id = "b"))
        me.locked += locked.content
        open(); load()
        assertEquals(setOf("a"), status().locked)
        assertEquals(listOf("Soap"), shown("b"))
        assertNull(shown())

        // A refresh doesn't ask again. Try again does, once.
        load()
        assertEquals(1, me.asked.count { it == locked.content })
        load { repo.retry() }
        assertEquals(2, me.asked.count { it == locked.content })
        me.locked.clear()
        load { repo.retry() }
        assertEquals(emptySet<String>(), status().locked)
        assertEquals(listOf("Milk"), shown())
        assertEquals(listOf("Milk"), saved())
    }

    @Test
    fun tryAgainOnOneList_asksOnlyAboutThatOne() = runBlocking {
        val events = listOf("a", "b").map { list(1_760_000_000, "Milk", id = it) }.onEach { save(it) }
        me.locked += events.map { it.content }
        open(); load()
        assertEquals(setOf("a", "b"), status().locked)
        me.asked.clear()
        me.locked.clear()
        load { repo.retry("b") }
        assertEquals(listOf(events[1].content), me.asked.toList())
        assertEquals(setOf("a"), status().locked)
    }

    @Test
    fun declinedAgain_asksAboutNoMore() = runBlocking {
        val events = listOf("a", "b", "c").map { list(1_760_000_000, "Milk", id = it) }.onEach { save(it) }
        me.locked += events.map { it.content }
        open(); load()
        me.asked.clear()
        load { repo.retry() }
        assertEquals(1, me.asked.size)
        assertEquals(setOf("a", "b", "c"), status().locked)
    }

    @Test
    fun unlockedOnce_isNotAskedAboutAgain() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        load()
        load { repo.retry() }
        assertEquals(1, me.asked.size)
    }

    @Test
    fun newestIsLocked_theOlderOneIsNotShown() = runBlocking {
        onPhone += list(1_760_000_000, "Milk")
        val newest = list(1_760_000_100, "Milk", "Bread")
        save(newest)
        me.locked += newest.content
        open(); load()
        assertEquals(setOf("a"), status().locked)
        assertNull("an old copy", shown())
    }

    // ---- changes and refreshes -----------------------------------------------------

    @Test
    fun duringARefresh_theListCanBeChanged_andGoesOnTopOfTheNewerOne() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        save(list(1_760_000_100, "Milk", "Bread"))
        repo.load()
        assertTrue(add("Eggs"))
        repo.addFromRecipes("a", listOf("30023:x:y"), listOf(GroceryItem("e", "Salt"), GroceryItem("f", "Flour")))
        loaded()
        awaitSaved("Milk", "Bread", "Eggs", "Salt", "Flour")
        assertEquals(listOf("30023:x:y"), repo.lists.value.single().recipeLinks)
        assertNull(notice())
    }

    @Test
    fun ingredientsThatCantBeAdded_saysSo() = runBlocking {
        open(); load()
        val result = nextResult()
        repo.addFromRecipes("gone", emptyList(), listOf(GroceryItem("e", "Salt")))
        assertEquals(WriteResult.NotAdded("gone"), result.await())
    }

    @Test
    fun signerNeverAnswers_theLoadSaysItFailed_andFinishesLater() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        save(list(1_760_000_100, "Milk", "Bread"))
        me.slowUnlock = CompletableDeferred()
        repo.slowLoadMs = 1_500
        repo.load()
        withTimeout(10_000) { repo.isLoading.first { !it } }
        assertTrue("says it may be out of date", status().loadFailed)
        assertTrue(add("Eggs"))
        val saving = scope.async { repo.saveNow("a") }
        delay(500)
        assertEquals(listOf("Milk", "Bread"), saved())

        me.slowUnlock!!.complete(Unit)
        saving.await()
        awaitSaved("Milk", "Bread", "Eggs")
    }

    @Test
    fun saveFinishesDuringARefresh_theSaveIsKept() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        val saving = startSlowSave()
        repo.load()
        delay(300)
        me.slow!!.complete(Unit)
        saving.await()
        loaded()
        assertEquals(listOf("Milk", "Eggs"), shown())
        assertEquals(listOf("Milk", "Eggs"), saved())
        assertNull(notice())
    }

    @Test
    fun editDuringASlowSave_isSavedToo() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        val saving = startSlowSave()
        assertTrue(add("Flour"))
        me.slow!!.complete(Unit)
        saving.await()
        assertEquals(listOf("Milk", "Eggs", "Flour"), shown())
        assertEquals(listOf("Milk", "Eggs", "Flour"), saved())
        assertFalse(repo.isDirty("a"))
    }

    // ---- a newer version ----------------------------------------------------------

    /** What the app is told about the next save or delete. Listening by the time this returns. */
    private fun CoroutineScope.nextResult(): Deferred<WriteResult> =
        async(start = CoroutineStart.UNDISPATCHED) { withTimeout(30_000) { repo.writeResults.first() } }

    @Test
    fun newerVersionSavedElsewhere_isCheckedForBeforeSigning() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        // Only one relay has it, and nothing has been loaded since.
        save(list(1_760_000_100, "Milk", "Bread"), urls[1])
        add("Eggs")
        me.encrypting = CompletableDeferred()
        repo.saveNow("a")
        assertEquals(listOf("Milk", "Bread", "Eggs"), shown())
        assertEquals(listOf("Milk", "Bread", "Eggs"), saved())
        assertFalse(repo.isDirty("a"))
        load()
        assertEquals(listOf("Milk", "Bread", "Eggs"), shown())
    }

    @Test
    fun newerVersionArrivesWhileSigning_theSignerIsAskedOnceMore() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        val saving = startSlowSave()
        save(list(1_760_000_100, "Milk", "Bread"))
        val first = me.slow!!
        me.encrypting = CompletableDeferred()
        me.slow = CompletableDeferred()
        first.complete(Unit)
        withTimeout(10_000) { me.encrypting.await() }
        assertEquals("nothing was sent", listOf("Milk", "Bread"), saved())
        assertTrue("says why it asks again", notice()!!.signingAgain)
        assertFalse(status().isUnsaved("a"))
        me.slow!!.complete(Unit)
        saving.await()
        assertEquals(listOf("Milk", "Bread", "Eggs"), saved())
        assertNull(notice())
    }

    @Test
    fun aRefreshBringsANewerVersionWhileSigning_whatWasSignedIsNotSent() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        val saving = startSlowSave()
        save(list(1_760_000_100, "Milk", "Bread"))
        repo.load()
        withTimeout(20_000) { repo.isLoading.first { !it } }
        me.slow!!.complete(Unit)
        saving.await()
        assertEquals(listOf("Milk", "Bread", "Eggs"), saved())
        assertEquals(listOf("Milk", "Bread", "Eggs"), shown())
    }

    @Test
    fun itChangesTwiceWhileSaving_stopsUntilTheCookTriesAgain() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        val result = nextResult()
        val saving = startSlowSave()
        save(list(1_760_000_100, "Milk", "Bread"))
        val first = me.slow!!
        me.encrypting = CompletableDeferred()
        me.slow = CompletableDeferred()
        first.complete(Unit)
        withTimeout(10_000) { me.encrypting.await() }
        save(list(1_760_000_200, "Milk", "Bread", "Rice"))
        me.slow!!.complete(Unit)
        saving.await()
        assertEquals(WriteResult.SaveStopped("a", "List a", NotSaved.CHANGED), result.await())
        assertEquals(NotSaved.CHANGED, notice()!!.why)
        assertEquals(listOf("Milk", "Bread", "Rice"), saved())
        assertTrue(repo.isDirty("a"))
        repo.retrySave("a")
        awaitSaved("Milk", "Bread", "Rice", "Eggs")
        assertNull(notice())
    }

    @Test
    fun aNewerVersionThatCantBeUnlocked_stopsTheSave() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        val newest = list(1_760_000_100, "Milk", "Bread")
        save(newest)
        me.locked += newest.content
        add("Eggs")
        me.encrypting = CompletableDeferred()
        val result = nextResult()
        repo.saveNow("a")
        assertEquals(WriteResult.SaveStopped("a", "List a", NotSaved.LOCKED), result.await())
        assertEquals(NotSaved.LOCKED, notice()!!.why)
        assertFalse("the signer was asked to save", me.encrypting.isCompleted)
        assertEquals(listOf("Milk", "Eggs"), shown())
        // A load neither asks again nor replaces it.
        me.asked.clear()
        load()
        assertTrue(me.asked.isEmpty())
        assertEquals(listOf("Milk", "Bread"), saved())
        // It still exists when the relay that has it goes quiet.
        assertEquals(NotSaved.LOCKED, notice()!!.why)

        me.locked.clear()
        repo.retrySave("a")
        awaitSaved("Milk", "Bread", "Eggs")
        assertNull(notice())
    }

    @Test
    fun aLockedVersionSeenEarlier_stopsTheSaveEvenWhenNoRelayHasItNow() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        val newest = list(1_760_000_100, "Milk", "Bread")
        save(newest)
        me.locked += newest.content
        add("Eggs")
        repo.saveNow("a")
        synchronized(stored) { stored.clear() }
        repo.saveNow("a")
        assertEquals(NotSaved.LOCKED, notice()!!.why)
        assertNull(saved())
    }

    @Test
    fun aLoadThatAlreadyHasEveryChange_finishesTheSave_andNamesWhatWasKept() = runBlocking {
        save(list(1_760_000_000, "Onions", "Milk"))
        open(); load()
        setAll(Mode.SILENT)
        repo.removeItem("a", "Onions")
        repo.saveNow("a")
        assertEquals(NotSaved.UNCONFIRMED, notice()!!.why)
        // Changed there, so it's kept. Nothing is left to save.
        setAll(Mode.ANSWERS)
        save(GroceryEvents.createListEvent(me.inner, GroceryList("a", "List a", listOf(GroceryItem("Onions", "Onions", "3"), GroceryItem("Milk", "Milk")), emptyList(), null, 1, 1_760_000_100)))
        load()
        assertEquals(listOf("Onions", "Milk"), shown())
        assertFalse(repo.isDirty("a"))
        assertEquals(GroceryRepository.Notice(kept = listOf("Onions")), notice())
        assertEquals("nothing left on the phone", null, phone[me.pubkeyHex])
        repo.dismissKept("a")
        assertNull(notice())
    }

    @Test
    fun aSaveThatReachedARelay_butWasNotConfirmed_isBuiltOn() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        refuseEvents += urls
        storeAnyway += urls
        add("Eggs")
        val result = nextResult()
        repo.saveNow("a")
        assertEquals(WriteResult.SaveStopped("a", "List a", NotSaved.UNCONFIRMED), result.await())
        assertEquals(listOf("Milk", "Eggs"), saved())
        assertTrue(repo.isDirty("a"))
        assertTrue(status().isUnsaved("a"))
        // Taken off again. Without knowing what it was built on, it would look like it was added there.
        repo.removeItem("a", "Eggs")
        refuseEvents.clear()
        reopen(); load()
        awaitSaved("Milk")
        assertEquals(listOf("Milk"), shown())
    }

    /** The saves the phone remembers sending for its one unsaved list. */
    private fun sentFromPhone() = phone[me.pubkeyHex]?.let { UnsentList.decode(it).single().sent }.orEmpty()

    /** Two saves look failed, then another device adds Bread to the first one. */
    private suspend fun twoSavesFail_andTheFirstIsAddedTo() {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        refuseEvents += urls
        for (name in listOf("Eggs", "Tea")) {
            add(name)
            repo.saveNow("a")
            // It was sent, and has stopped. The second time that's no news, so the cook isn't told again.
            withTimeout(20_000) {
                while (sentFromPhone().none { save -> save.list.items.any { it.name == name } }) delay(20)
                repo.status.first { "a" !in it.saving && it.notices["a"]?.why == NotSaved.UNCONFIRMED }
            }
        }
        assertEquals(listOf("Milk"), saved())
        settle()
        refuseEvents.clear()
        save(list(System.currentTimeMillis() / 1000 + 100, "Milk", "Eggs", "Bread"))
    }

    @Test
    fun twoSavesFailed_andTheFirstWasAddedTo_nothingIsLost() = runBlocking {
        twoSavesFail_andTheFirstIsAddedTo()
        repo.retrySave("a")
        awaitSaved("Milk", "Eggs", "Bread", "Tea")
        assertEquals(listOf("Milk", "Eggs", "Bread", "Tea"), shown())
    }

    @Test
    fun twoSavesFailed_andTheAppWasClosed_nothingIsLostNextTime() = runBlocking {
        twoSavesFail_andTheFirstIsAddedTo()
        val added = sentFromPhone().map { it.added }.filter { it.isNotEmpty() }
        assertEquals(listOf(listOf("Eggs"), listOf("Tea")), added)
        // Eggs is taken off, which only counts if the phone still knows it was first added here.
        repo.removeItem("a", "Eggs")
        reopen(); load()
        awaitSaved("Milk", "Bread", "Tea")
    }

    /** The pool sends it again on the next connection. A relay that wants a login first hasn't said no yet. */
    @Test
    fun connectionLostDuringASave_andALoginWantedAfterIt_itIsSaved() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        repo.confirmMs = 15_000
        pool.setPinnedRelays(urls.toSet())
        pool.setAuthSigner { relay, challenge ->
            me.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        val relays = DropsThenWantsLogin().also { drops = it }
        me.approvals.set(0)
        add("Eggs")
        repo.saveNow("a")
        assertNull(notice())
        assertFalse(repo.isDirty("a"))
        assertEquals(1, me.approvals.get())
        withTimeout(10_000) { while (relays.heard(urls) != listOf(3, 3, 3)) delay(20) }
        assertEquals(listOf("Milk", "Eggs"), saved())
    }

    /** A save the app gave up on can still reach a relay later. */
    @Test
    fun anOlderVersionThatArrivesLate_changesNothingHere() = runBlocking {
        for (madeHere in listOf(false, true)) {
            synchronized(stored) { stored.clear() }
            phone.clear(); later.clear()
            save(list(1_760_000_000, "Milk"))
            open(); load()
            if (madeHere) {
                add("Bread")
                repo.saveNow("a")
            } else {
                save(list(1_760_000_100, "Milk", "Bread"))
                load()
            }
            assertEquals(listOf("Milk", "Bread"), shown())
            // On relays that never had the newer one.
            synchronized(stored) { stored.clear() }
            save(list(1_760_000_050, "Milk", "Eggs"))
            load()
            assertEquals("made here: $madeHere", listOf("Milk", "Bread"), shown())
            add("Tea")
            repo.saveNow("a")
            assertNull(notice())
            assertEquals("made here: $madeHere", listOf("Milk", "Bread", "Tea"), saved())
            repo.reset()
        }
    }

    // ---- relays that don't answer ----------------------------------------------------

    @Test
    fun tooFewRelays_savesNothing_untilOneCanBeAsked() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        setAll(Mode.SILENT)
        add("Eggs")
        me.encrypting = CompletableDeferred()
        repeat(2) {
            repo.retrySave("a")
            awaitWhy(NotSaved.UNCONFIRMED)
            settle()
            withTimeout(10_000) { repo.status.first { "a" !in it.saving } }
        }
        assertFalse("the signer was asked", me.encrypting.isCompleted)
        assertEquals(listOf("Milk"), saved())
        setAll(Mode.ANSWERS)
        load()
        awaitSaved("Milk", "Eggs")
    }

    @Test
    fun oneSilentRelay_stopsTheFirstSave_andIsSkippedAfterTryAgain() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        modes[urls.last()] = Mode.SILENT
        add("Eggs")
        repo.saveNow("a")
        assertEquals(NotSaved.UNCONFIRMED, notice()!!.why)
        // Never by itself.
        load()
        withTimeout(10_000) { repo.status.first { "a" !in it.saving } }
        assertEquals(listOf("Milk"), saved())
        repo.retrySave("a")
        awaitSaved("Milk", "Eggs")
        add("Flour")
        repo.saveNow("a")
        assertEquals(listOf("Milk", "Eggs", "Flour"), saved())
    }

    @Test
    fun declinedSave_isNotAskedAgainByItself() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        me.deniesSaves = true
        val result = nextResult()
        repo.saveNow("a")
        assertEquals(WriteResult.SaveStopped("a", "List a", NotSaved.REFUSED), result.await())
        me.deniesSaves = false
        me.encrypting = CompletableDeferred()
        load()
        repo.saveNow("a")
        assertFalse(me.encrypting.isCompleted)
        assertEquals(NotSaved.REFUSED, notice()!!.why)
        repo.retrySave("a")
        awaitSaved("Milk", "Eggs")
        assertNull(notice())
    }

    @Test
    fun declinedSave_isAskedAgainWithTheNextChange() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        me.deniesSaves = true
        repo.saveNow("a")
        me.deniesSaves = false
        add("Flour")
        awaitSaved("Milk", "Eggs", "Flour")
    }

    @Test
    fun relaysConnectAgain_unsentChangesAreSaved() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        repo.resendMs = emptyList() // reconnecting has to be enough
        repo.start()
        setAll(Mode.DOWN)
        client.dispatcher.cancelAll()
        withTimeout(10_000) { pool.connectedCount.first { it == 0 } }
        add("Eggs")
        repo.saveNow("a")
        assertEquals(NotSaved.UNCONFIRMED, notice()!!.why)
        setAll(Mode.ANSWERS)
        // What the app does when it's back online.
        pool.reconnectAll()
        awaitSaved("Milk", "Eggs")
    }

    private suspend fun goOffline() {
        setAll(Mode.DOWN)
        client.dispatcher.cancelAll()
        withTimeout(10_000) { pool.connectedCount.first { it == 0 } }
    }

    @Test
    fun relaysAreBack_tryAgainLoadsWithoutWaitingToReconnect() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        setAll(Mode.DOWN)
        open(); load()
        assertTrue(status().loadFailed)
        backJustAfterATry()
        load { repo.retry() }
        assertFalse(status().loadFailed)
        assertEquals(listOf("Milk"), shown())
    }

    @Test
    fun relaysAreBack_tryAgainSavesWithoutWaitingToReconnect() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        repo.resendMs = emptyList()
        goOffline()
        add("Eggs")
        repo.saveNow("a")
        assertEquals(NotSaved.UNCONFIRMED, notice()!!.why)
        backJustAfterATry()
        repo.retrySave("a")
        withTimeoutOrNull(4_000) { while (repo.isDirty("a")) delay(20) }
        assertFalse("still unsaved", repo.isDirty("a"))
        assertEquals(listOf("Milk", "Eggs"), saved())
    }

    @Test
    fun silentRelaysAnswerAgain_itIsSentWithoutReconnecting() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        repo.resendMs = listOf(500L, 1_000L, 2_000L, 2_000L, 2_000L)
        setAll(Mode.SILENT)
        add("Eggs")
        repo.saveNow("a")
        assertEquals(NotSaved.UNCONFIRMED, notice()!!.why)
        delay(2_500) // the first of the later tries has had no answer either
        save(list(1_760_000_100, "Milk", "Bread"))
        assertTrue(repo.isDirty("a"))
        setAll(Mode.ANSWERS)
        awaitSaved("Milk", "Bread", "Eggs")
        assertNull(notice())
    }

    @Test
    fun sendingAgain_asksTheSignerOnlyOnce_untilTheListChanges() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        repo.resendMs = List(3) { 200L }
        me.approvals.set(0)
        refuseEvents += urls
        add("Eggs")
        repo.saveNow("a")
        withTimeoutOrNull(10_000) { while ((offered[urls[0]] ?: 0) < 4) delay(20) }
        delay(1_000)
        assertEquals(NotSaved.UNCONFIRMED, notice()!!.why)
        assertEquals("sent again", 4, offered[urls[0]])
        assertEquals("asked again about the same list", 1, me.approvals.get())
        // Saved somewhere else meanwhile, though dated before the signed one, so the signed one would wipe it.
        save(list(1_760_000_100, "Milk", "Bread"))
        refuseEvents.clear()
        repo.retrySave("a")
        awaitSaved("Milk", "Bread", "Eggs")
        assertEquals(2, me.approvals.get())
    }

    @Test
    fun sendingAgain_doesNotHurryARelayThatIsDown() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        val down = urls.last()
        modes[down] = Mode.DOWN
        open(); load()
        repo.resendMs = listOf(500L)
        refuseEvents += urls
        add("Eggs")
        repo.saveNow("a")
        delay(200) // the first try asked it once more, since a save was left for it
        val asked = turnedAway[down]
        withTimeoutOrNull(10_000) { while ((offered[urls[0]] ?: 0) < 2) delay(20) }
        delay(300)
        assertEquals("sent again", 2, offered[urls[0]])
        assertEquals("asked to connect again", asked, turnedAway[down])
    }

    @Test
    fun aDeclineWhileTryingAgain_endsIt() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        repo.resendMs = List(5) { 200L }
        setAll(Mode.SILENT)
        add("Eggs")
        repo.saveNow("a")
        assertEquals(NotSaved.UNCONFIRMED, notice()!!.why)
        me.deniesSaves = true
        me.approvals.set(0)
        setAll(Mode.ANSWERS)
        awaitWhy(NotSaved.REFUSED)
        delay(2_000)
        assertEquals("asked after a decline", 1, me.approvals.get())
        assertEquals(listOf("Milk"), saved())
    }

    // ---- deleting ------------------------------------------------------------------

    private fun deletionDate(url: String = urls[0]) =
        synchronized(stored) { deletions[url]?.lastOrNull()?.at() }

    /** The app goes on once one relay has taken the deletion, so this one may not have it yet. */
    private suspend fun awaitDeletionDate(at: Long) {
        withTimeoutOrNull(5_000) { while (deletionDate() != at) delay(20) }
        assertEquals(at, deletionDate())
    }

    @Test
    fun deleteIsDatedAtTheVersionOnScreen() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        val result = nextResult()
        delete()
        assertEquals(WriteResult.Ok("a"), result.await())
        awaitDeletionDate(1_760_000_000L)
        // So one saved somewhere else meanwhile survives.
        save(list(1_760_000_100, "Milk", "Bread"))
        load()
        assertEquals(listOf("Milk", "Bread"), shown())
    }

    @Test
    fun changedElsewhere_nothingIsDeleted_andTheNewerOneIsShown() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        save(list(1_760_000_100, "Milk", "Bread"), urls[1])
        val result = nextResult()
        delete()
        assertEquals(WriteResult.DeleteStopped("a", "List a", NotDeleted.CHANGED), result.await())
        assertFalse("the signer was asked", me.deleting.isCompleted)
        assertEquals(listOf("Milk", "Bread"), shown())
        // Seen now, so it can be.
        delete()
        assertNull(shown())
        awaitDeletionDate(1_760_000_100L)
    }

    @Test
    fun changedWhileTheSignerWaits_nothingIsDeleted() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        me.slowDelete = CompletableDeferred()
        val result = nextResult()
        val deleting = repo.deleteList("a")!!
        withTimeout(5_000) { me.deleting.await() }
        assertTrue("a" in status().deleting)
        save(list(1_760_000_100, "Milk", "Bread"))
        load()
        me.slowDelete!!.complete(Unit)
        deleting.join()
        assertEquals(WriteResult.DeleteStopped("a", "List a", NotDeleted.CHANGED), result.await())
        assertEquals(listOf("Milk", "Bread"), shown())
        assertNull(deletionDate())
        assertTrue(status().deleting.isEmpty())
    }

    @Test
    fun stoppedDelete_withAnEditWaiting_theEditGoesOnTop() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        save(list(1_760_000_100, "Milk", "Bread"))
        val result = nextResult()
        delete()
        assertEquals(WriteResult.DeleteStopped("a", "List a", NotDeleted.CHANGED), result.await())
        assertEquals(listOf("Milk", "Bread", "Eggs"), shown())
        awaitSaved("Milk", "Bread", "Eggs")
    }

    @Test
    fun aSaveThatTakesInANewerVersionAfterTheTap_stopsTheDelete() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        refuseEvents += urls
        add("Eggs")
        val saving = startSlowSave()
        save(list(1_760_000_100, "Milk", "Bread"))
        val result = nextResult()
        val deleting = repo.deleteList("a")!!
        me.slow!!.complete(Unit)
        saving.await()
        deleting.join()
        assertEquals(WriteResult.DeleteStopped("a", "List a", NotDeleted.CHANGED), result.await())
        assertEquals(listOf("Milk", "Bread", "Eggs"), shown())
    }

    @Test
    fun aRefreshBringsANewerVersionAfterTheTap_nothingIsDeleted() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        holdChecks = true
        val result = nextResult()
        val deleting = repo.deleteList("a")!!
        withTimeout(5_000) { while (heldChecks.size < urls.size) delay(5) }
        save(list(1_760_000_100, "Milk", "Bread"))
        repo.load()
        withTimeout(5_000) { repo.lists.first { it.single().items.size == 2 } }
        releaseChecks()
        deleting.join()
        assertEquals(WriteResult.DeleteStopped("a", "List a", NotDeleted.CHANGED), result.await())
        assertEquals(listOf("Milk", "Bread"), shown())
        assertFalse("the signer was asked", me.deleting.isCompleted)
    }

    @Test
    fun aSaveUnderWayAtTheTap_isDeletedToo() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        val saving = startSlowSave()
        val deleting = repo.deleteList("a")!!
        me.slow!!.complete(Unit)
        saving.await()
        deleting.join()
        assertNull(shown())
        load()
        assertNull("the save brought it back", shown())
    }

    @Test
    fun anUnconfirmedSaveOfOurOwn_isDeletedToo() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        refuseEvents += urls
        storeAnyway += urls
        add("Eggs")
        repo.saveNow("a")
        assertEquals(listOf("Milk", "Eggs"), saved())
        refuseEvents.clear()
        delete()
        assertNull(shown())
        load()
        assertNull("the save brought it back", shown())
    }

    @Test
    fun aLockedNewerVersion_nothingIsDeleted() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        val newest = list(1_760_000_100, "Milk", "Bread")
        save(newest)
        me.locked += newest.content
        val result = nextResult()
        delete()
        assertEquals(WriteResult.DeleteStopped("a", "List a", NotDeleted.LOCKED), result.await())
        assertEquals(listOf("Milk"), shown())
        // Deleting it again asks the signer again. Then there's a version the cook hasn't seen.
        me.locked.clear()
        val again = nextResult()
        delete()
        assertEquals(WriteResult.DeleteStopped("a", "List a", NotDeleted.CHANGED), again.await())
        assertEquals(listOf("Milk", "Bread"), shown())
        assertNull(deletionDate())
    }

    @Test
    fun deleteThatCantBeChecked_deletesNothing_andCanBeTriedAgain() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        modes[urls.last()] = Mode.SILENT
        val result = nextResult()
        delete()
        assertEquals(WriteResult.DeleteStopped("a", "List a", NotDeleted.UNCHECKED), result.await())
        assertEquals(listOf("Milk"), shown())
        assertNull(deletionDate())
        delete()
        assertNull(shown())
    }

    @Test
    fun deleteNoRelayTook_staysOnScreen() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        refuseEvents += urls
        val result = nextResult()
        delete()
        assertEquals(WriteResult.DeleteStopped("a", "List a", NotDeleted.UNCONFIRMED), result.await())
        assertEquals(listOf("Milk"), shown())
    }

    @Test
    fun newListNoRelayHas_isDeletedWithoutAskingAnyone() = runBlocking {
        open(); load()
        me.deniesSaves = true
        val id = repo.createList("Party")!!
        awaitWhy(NotSaved.REFUSED, id)
        delete(id)
        assertNull(shown(id))
        assertFalse(me.deleting.isCompleted)
        // The phone is written to in the background.
        settle()
        assertNull(phone[me.pubkeyHex])
    }

    // ---- deleted somewhere else --------------------------------------------------------

    /** The cook's own deletion of a list, from another device. */
    private suspend fun deletedElsewhere(at: Long, vararg on: String = urls.toTypedArray(), signer: TestSigner = me) {
        val e = GroceryEvents.createDeletionEvent(signer.inner, "a", createdAt = at)
        on.forEach { store(it, raw(e)) }
    }

    @Test
    fun deletedElsewhere_itGoes_evenWhenOneRelayStillHasIt() = runBlocking {
        val old = list(1_760_000_000, "Milk")
        save(old)
        onPhone += old
        open(); load()
        assertEquals(listOf("Milk"), shown())
        // Only one relay has the deletion, and every one still has the list.
        deletedElsewhere(1_760_000_050, urls[2])
        load()
        assertNull(shown())
        reopen(); load()
        assertNull("the phone's copy came back", shown())
    }

    @Test
    fun onlyMissing_isNotDeleted_andSavesAsUsual() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        synchronized(stored) { stored.clear() }
        load()
        assertEquals(listOf("Milk"), shown())
        add("Eggs")
        repo.saveNow("a")
        assertNull(notice())
        assertEquals(listOf("Milk", "Eggs"), saved())
    }

    @Test
    fun aVersionNewerThanTheDeletion_isNotDeleted() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        deletedElsewhere(1_760_000_050)
        save(list(1_760_000_100, "Milk", "Bread"))
        add("Eggs")
        repo.saveNow("a")
        assertNull(notice())
        assertEquals(listOf("Milk", "Bread", "Eggs"), saved())
    }

    @Test
    fun someoneElsesDeletion_meansNothing() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        val theirs = someoneElse.signEvent(5, "", listOf(listOf("a", "30078:${me.pubkeyHex}:grocery-a")), 1_760_000_050)
        urls.forEach { store(it, raw(theirs)) }
        add("Eggs")
        repo.saveNow("a")
        load()
        assertEquals(listOf("Milk", "Eggs"), saved())
    }

    /** Deleted elsewhere, with an unsaved "Eggs" here. */
    private suspend fun deletedWithAnEdit(afterALoad: Boolean) {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        deletedElsewhere(1_760_000_050)
        if (afterALoad) load() else repo.saveNow("a")
        assertEquals(NotSaved.DELETED, notice()!!.why)
        assertEquals("it stays until the cook chooses", listOf("Milk", "Eggs"), shown())
    }

    @Test
    fun deletedWithAnUnsavedEdit_removeIt_publishesNothing() = runBlocking {
        deletedWithAnEdit(afterALoad = true)
        me.encrypting = CompletableDeferred()
        repo.removeDeleted("a")
        withTimeout(5_000) { repo.lists.first { it.isEmpty() } }
        delay(2_500)
        assertFalse(me.encrypting.isCompleted)
        assertFalse(me.deleting.isCompleted)
        assertEquals("the relays' old copy", listOf("Milk"), saved())
        assertEquals(1, deletions[urls[0]]!!.size)
        assertNull(notice())
        load()
        assertNull(shown())
        reopen(); load()
        assertNull(shown())
    }

    @Test
    fun deletedWithAnUnsavedEdit_keepIt_savesItAfterTheDeletion() = runBlocking {
        deletedWithAnEdit(afterALoad = false)
        repo.keepDeleted("a")
        awaitSaved("Milk", "Eggs")
        assertNull(notice())
        // It's dated later, so no device treats it as deleted.
        reopen(); load()
        assertEquals(listOf("Milk", "Eggs"), shown())
        // Deleted again after that is a new question.
        deletedElsewhere(repo.lists.value.single().updatedAt + 5)
        add("Flour")
        repo.saveNow("a")
        assertEquals(NotSaved.DELETED, notice()!!.why)
    }

    @Test
    fun keptAfterADeletionFromAClockThatIsAhead_staysKept() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        deletedElsewhere(System.currentTimeMillis() / 1000 + 600)
        repo.saveNow("a")
        assertEquals(NotSaved.DELETED, notice()!!.why)
        repo.keepDeleted("a")
        awaitSaved("Milk", "Eggs")
        reopen(); load()
        assertEquals(listOf("Milk", "Eggs"), shown())
    }

    @Test
    fun deletedWithAnUnsavedEdit_keepIt_whenItHasTurnedUpAgain() = runBlocking {
        deletedWithAnEdit(afterALoad = false)
        save(list(1_760_000_100, "Milk", "Bread"))
        repo.keepDeleted("a")
        awaitSaved("Milk", "Bread", "Eggs")
        assertNull(notice())
    }

    @Test
    fun deletedAndRemoved_whenItHasTurnedUpAgain_isNotRemoved() = runBlocking {
        deletedWithAnEdit(afterALoad = false)
        save(list(1_760_000_100, "Milk", "Bread"))
        load()
        repo.removeDeleted("a")
        awaitSaved("Milk", "Bread", "Eggs")
        assertEquals(listOf("Milk", "Bread", "Eggs"), shown())
    }

    // ---- accounts -------------------------------------------------------------------

    @Test
    fun accountSwitchDuringASave_nothingCrossesOver() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        save(list(1_760_000_000, "Tea", id = "b", signer = someoneElse))
        open(); load()
        add("Eggs")
        val saving = startSlowSave()
        signedIn = someoneElse
        repo.reset()
        load()
        // The last account's signer is still waiting, and doesn't hold up this one.
        assertTrue(add("Honey", "b"))
        withTimeout(5_000) { repo.saveNow("b") }
        me.slow!!.complete(Unit)
        saving.await()
        assertEquals(listOf("Tea", "Honey"), shown("b"))
        assertEquals(listOf("Milk"), saved())
        assertEquals(listOf("Tea", "Honey"), saved("b", signer = someoneElse))
    }

    @Test
    fun accountSwitchBeforeTheReset_theListIsNotSavedAsTheNewAccount() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        signedIn = someoneElse
        repo.saveNow("a")
        assertNull(saved(signer = someoneElse))
        assertFalse("the new account was asked", someoneElse.encrypting.isCompleted)
    }

    @Test
    fun newList_isSavedAtOnce_evenWhenTheLoadFailed() = runBlocking {
        open()
        load()
        val id = repo.createList("Party")!!
        assertEquals(emptyList<String>(), saved(id))
        assertTrue(add("Crisps", id))
        repo.saveNow(id)
        assertEquals(listOf("Crisps"), saved(id))
    }

    // ---- changes that wait on the phone -----------------------------------------------

    @Test
    fun appClosedBeforeSaving_theChangeIsSavedNextTime() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        setAll(Mode.SILENT)
        add("Eggs")
        repo.setChecked("a", "Milk", true)
        repo.saveNow("a")
        reopen()
        // Someone changed it there meanwhile.
        save(list(1_760_000_100, "Milk", "Bread"))
        setAll(Mode.ANSWERS)
        repo.resume()
        awaitSaved("Milk", "Bread", "Eggs")
        assertTrue(repo.lists.value.single().items.first().checked)
        settle()
        assertNull("nothing is left waiting", phone[me.pubkeyHex])
    }

    /** A list as web saves it, with fields this app doesn't know. */
    private suspend fun webList(at: Long, week: String, vararg items: String): NostrEvent {
        val text = """{"id":"a","title":"List a","items":[${items.joinToString()}],"recipeLinks":[],"sourceWeekId":"$week",""" +
            """"future":{"from":"$week"},"createdAt":1,"updatedAt":$at}"""
        return me.inner.signEvent(
            GroceryEvents.KIND, me.inner.nip44Encrypt(text, me.pubkeyHex),
            listOf(listOf("d", "grocery-a"), listOf("client", "Zap Cooking")), at,
        )
    }

    private fun webItem(name: String, quantity: String) =
        """{"id":"$name","name":"$name","quantity":"$quantity","category":"pantry","checked":false,"addedAt":1,""" +
            """"origin":"recipe","unit":"cup","normalizedName":"$name","sources":[{"occurrenceId":"mon","quantity":"$quantity","x":1}],"future":"$quantity"}"""

    /** The whole payload a relay holds. */
    private suspend fun savedPayload(): JsonObject {
        val e = synchronized(stored) { stored[urls[0]]!!["${me.pubkeyHex}|grocery-a"]!! }
        return Json.parseToJsonElement(me.readDirectly(e["content"]!!.jsonPrimitive.content, me.pubkeyHex)).jsonObject
    }

    /** The first relay's list once it has [item]. A list counts as saved when any relay took it. */
    private suspend fun savedPayloadWith(item: String): JsonObject = withTimeout(20_000) {
        while (item !in savedPayload().toString()) delay(20)
        savedPayload()
    }

    private fun JsonObject.item(name: String) = this["items"]!!.jsonArray.map { it.jsonObject }
        .single { it["name"]!!.jsonPrimitive.content == name }

    /** Ticks Oats and changes the amount of Flour with no relay answering, then the app is closed. */
    private suspend fun changeWebListOffline() {
        save(webList(1_760_000_000, "w1", webItem("Flour", "2 cups"), webItem("Oats", "1 cup")))
        open(); load()
        setAll(Mode.SILENT)
        repo.setChecked("a", "Oats", true)
        repo.editItem("a", repo.lists.value.single().items.first { it.name == "Flour" }.copy(quantity = "1 bag"))
        repo.saveNow("a")
        assertEquals(NotSaved.UNCONFIRMED, notice()!!.why)
        reopen()
        assertNotNull("the phone didn't keep the changes", phone[me.pubkeyHex])
    }

    private val typedIn = setOf("sources", "unit", "normalizedName")

    @Test
    fun savedAfterBeingOffline_fieldsWebSavedAreKept() = runBlocking {
        val before = Json.parseToJsonElement(webItem("Flour", "2 cups")).jsonObject
        changeWebListOffline()
        setAll(Mode.ANSWERS)
        repo.resume()
        awaitSaved("Flour", "Oats")
        val after = savedPayload()
        assertEquals("\"w1\"", after["sourceWeekId"].toString())
        assertEquals("""{"from":"w1"}""", after["future"].toString())
        val oats = Json.parseToJsonElement(webItem("Oats", "1 cup")).jsonObject
        assertEquals(oats - "checked", after.item("Oats") - "checked")
        assertEquals("true", after.item("Oats")["checked"].toString())
        assertEquals(before - typedIn - "quantity" - "origin", after.item("Flour") - "quantity" - "origin")
        assertEquals("\"1 bag\"", after.item("Flour")["quantity"].toString())
        assertEquals("\"manual\"", after.item("Flour")["origin"].toString())
    }

    @Test
    fun savedAfterBeingOffline_onTopOfANewerWebVersion_itsFieldsAreKept() = runBlocking {
        changeWebListOffline()
        save(webList(1_760_000_100, "w2", webItem("Flour", "3 cups"), webItem("Oats", "1 cup"), webItem("Salt", "1 tsp")))
        setAll(Mode.ANSWERS)
        repo.resume()
        awaitSaved("Flour", "Oats", "Salt")
        val after = savedPayload()
        assertEquals("\"w2\"", after["sourceWeekId"].toString())
        assertEquals("""{"from":"w2"}""", after["future"].toString())
        assertEquals(Json.parseToJsonElement(webItem("Salt", "1 tsp")), after.item("Salt"))
        assertEquals("true", after.item("Oats")["checked"].toString())
        assertTrue("sources" in after.item("Oats"))
        val flour = after.item("Flour")
        assertEquals("\"1 bag\"", flour["quantity"].toString())
        assertEquals("\"manual\"", flour["origin"].toString())
        assertEquals("the newer version's", "\"3 cups\"", flour["future"].toString())
        assertTrue("the cook's own, so web must not add it up again", typedIn.none { it in flour })
    }

    @Test
    fun restoredChangesAreShown_whenNoRelayAnswers() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        setAll(Mode.SILENT)
        refuseEvents += urls
        reopen(); load()
        assertEquals(listOf("Milk", "Eggs"), shown())
        awaitWhy(NotSaved.UNCONFIRMED)
        // A new list made now doesn't push them out.
        repo.createList("Party")
        reopen(); load()
        assertEquals(listOf("Milk", "Eggs"), shown())
        assertTrue(repo.lists.value.any { it.title == "Party" })
    }

    @Test
    fun newListMadeFirst_doesNotPushOutWhatWasWaiting() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        reopen()
        repo.createList("Party")
        assertEquals(listOf("Milk", "Eggs"), shown())
    }

    @Test
    fun declinedSave_isAskedAgainWhenTheAppOpens() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        me.deniesSaves = true
        repo.saveNow("a")
        me.deniesSaves = false
        reopen()
        repo.resume()
        awaitSaved("Milk", "Eggs")
    }

    @Test
    fun anotherAccountsChanges_waitForThatAccount() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        setAll(Mode.SILENT)
        add("Eggs")
        setAll(Mode.ANSWERS)
        signedIn = someoneElse
        someoneElse.encrypting = CompletableDeferred()
        repo.reset()
        load()
        repo.resume()
        settle()
        assertTrue(repo.lists.value.isEmpty())
        assertFalse(someoneElse.encrypting.isCompleted)
        assertNull(phone[someoneElse.pubkeyHex])
        assertNull(saved(signer = someoneElse))
        assertEquals(listOf("Milk"), saved())

        signedIn = me
        repo.reset()
        load()
        awaitSaved("Milk", "Eggs")
    }

    @Test
    fun whatWaitsOnThePhoneCantBeRead_theListsStillLoad() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        phone[me.pubkeyHex] = "not it"
        open(); load()
        assertEquals(listOf("Milk"), shown())
        assertTrue(add("Eggs"))
        awaitSaved("Milk", "Eggs")
    }

    /** "Eggs" was added but not saved. After a restart the phone can't read that back, and relays take no saves. */
    private suspend fun unreadableAfterRestart() {
        save(list(1_760_000_000, "Milk", "Bread"))
        open(); load()
        refuseEvents += urls
        add("Eggs")
        phoneUnreadable = true
        reopen(); load()
        assertEquals(listOf("Milk", "Bread"), shown())
    }

    @Test
    fun phoneCouldNotBeReadAtFirst_changesFromBeforeAndAfterAreKept() = runBlocking {
        unreadableAfterRestart()
        assertTrue(add("Jam"))
        repo.removeItem("a", "Bread")
        repo.saveNow("a")
        assertTrue("what was waiting is still there", "Eggs" in phone[me.pubkeyHex]!!)
        phoneUnreadable = false
        load()
        assertEquals(setOf("Milk", "Eggs", "Jam"), shown()!!.toSet())
        // And after another restart, before anything is sent.
        reopen(); load()
        assertEquals(setOf("Milk", "Eggs", "Jam"), shown()!!.toSet())
        refuseEvents.clear()
        repo.retrySave("a")
        withTimeout(20_000) { while (repo.isDirty("a")) delay(50) }
        assertEquals(setOf("Milk", "Eggs", "Jam"), saved()!!.toSet())
    }

    @Test
    fun phoneCanBeReadAgain_theNextEditIsEnough() = runBlocking {
        unreadableAfterRestart()
        phoneUnreadable = false
        refuseEvents.clear()
        assertTrue(add("Jam"))
        withTimeout(20_000) { while (repo.isDirty("a") || saved()!!.toSet() != setOf("Milk", "Bread", "Eggs", "Jam")) delay(50) }
    }

    @Test
    fun phoneCanBeReadAgain_aListThatWasNotChangedGetsItsStoredChanges() = runBlocking {
        unreadableAfterRestart()
        phoneUnreadable = false
        refuseEvents.clear()
        repo.resume()
        withTimeout(20_000) { while (repo.isDirty("a") || saved()!!.toSet() != setOf("Milk", "Bread", "Eggs")) delay(50) }
        settle()
        assertNull("nothing is left waiting", phone[me.pubkeyHex])
    }

    @Test
    fun phoneCouldNotBeReadAtFirst_theLaterChangeToTheSameItemStays() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        refuseEvents += urls
        repo.editItem("a", GroceryItem(id = "Milk", name = "Oat milk"))
        repo.renameList("a", "Before")
        phoneUnreadable = true
        reopen(); load()
        repo.editItem("a", GroceryItem(id = "Milk", name = "Soy milk"))
        phoneUnreadable = false
        load()
        assertEquals(listOf("Soy milk"), shown())
        assertEquals("Before", repo.lists.value.single().title)
    }

    @Test
    fun phoneCanBeReadAgain_whileOffline_bothChangesAreOnThePhone() = runBlocking {
        unreadableAfterRestart()
        setAll(Mode.REFUSES)
        assertTrue(add("Jam"))
        phoneUnreadable = false
        load()
        settle()
        val stored = phone[me.pubkeyHex]!!
        assertTrue(stored, "Eggs" in stored && "Jam" in stored)
    }

    @Test
    fun phoneCouldNotBeReadAtFirst_anItemRemovedElsewhereSinceStaysRemoved() = runBlocking {
        unreadableAfterRestart()
        save(list(1_760_000_100, "Milk"))
        load()
        assertEquals(listOf("Milk"), shown())
        phoneUnreadable = false
        load()
        assertEquals(listOf("Milk", "Eggs"), shown())
    }

    /**
     * Flour's amount is changed and Oats are ticked, but not saved. After a restart the phone
     * can't read that back, and web has saved a newer version meanwhile.
     */
    private suspend fun webSavedWhileUnreadable() {
        save(webList(1_760_000_000, "w1", webItem("Flour", "2 cups"), webItem("Oats", "1 cup")))
        open(); load()
        refuseEvents += urls
        repo.setChecked("a", "Oats", true)
        editAmount("1 bag")
        phoneUnreadable = true
        reopen()
        save(webList(1_760_000_100, "w2", webItem("Flour", "3 cups"), webItem("Oats", "1 cup"), webItem("Salt", "1 tsp")))
        load()
        assertEquals(listOf("Flour", "Oats", "Salt"), shown())
    }

    private fun editAmount(quantity: String) =
        repo.editItem("a", repo.lists.value.single().items.first { it.name == "Flour" }.copy(quantity = quantity))

    /** The phone can be read again, and everything is saved. */
    private suspend fun readableAgain(): JsonObject {
        phoneUnreadable = false
        refuseEvents.clear()
        repo.resume()
        withTimeout(20_000) { while (repo.isDirty("a") || !savedPayload().item("Oats")["checked"].toString().toBoolean()) delay(50) }
        return savedPayload()
    }

    private fun assertNewestWebFields(saved: JsonObject, amount: String) {
        assertEquals("\"w2\"", saved["sourceWeekId"].toString())
        assertEquals("""{"from":"w2"}""", saved["future"].toString())
        assertEquals(Json.parseToJsonElement(webItem("Salt", "1 tsp")), saved.item("Salt"))
        assertTrue("sources" in saved.item("Oats"))
        val flour = saved.item("Flour")
        assertEquals("\"$amount\"", flour["quantity"].toString())
        assertEquals("\"manual\"", flour["origin"].toString())
        assertEquals("web's newest", "\"3 cups\"", flour["future"].toString())
        assertTrue("the cook's own, so web must not add it up again", typedIn.none { it in flour })
    }

    @Test
    fun phoneCouldNotBeReadAtFirst_webSavedMeanwhile_itsFieldsAndTheUnsentEditsAreKept() = runBlocking {
        webSavedWhileUnreadable()
        assertNewestWebFields(readableAgain(), amount = "1 bag")
    }

    @Test
    fun phoneCouldNotBeReadAtFirst_webSavedMeanwhile_theLatestEditStays() = runBlocking {
        webSavedWhileUnreadable()
        editAmount("2 bags")
        add("Jam")
        val saved = readableAgain()
        assertNewestWebFields(saved, amount = "2 bags")
        saved.item("Jam")
        Unit
    }

    /** The later change is on the relays before the phone can be read again. */
    @Test
    fun phoneCouldNotBeReadAtFirst_theLatestEditWasSavedMeanwhile_itStays() = runBlocking {
        webSavedWhileUnreadable()
        refuseEvents.clear()
        editAmount("2 bags")
        add("Jam")
        repo.saveNow("a")
        assertFalse("it's saved", repo.isDirty("a"))
        val meanwhile = savedPayloadWith("Jam")
        assertEquals("\"2 bags\"", meanwhile.item("Flour")["quantity"].toString())
        assertEquals("the tick is still waiting", "false", meanwhile.item("Oats")["checked"].toString())
        val saved = readableAgain()
        assertNewestWebFields(saved, amount = "2 bags")
        saved.item("Jam")
        Unit
    }

    /** As above, but the relays never said they took it: it's found on them. */
    @Test
    fun phoneCouldNotBeReadAtFirst_theLatestEditWasStoredUnconfirmed_itStays() = runBlocking {
        webSavedWhileUnreadable()
        storeAnyway += urls
        editAmount("2 bags")
        // An edit made while the phone can't be read also starts a save by itself, and either one can be
        // first. Relays go on refusing, so it only counts as saved once a later save finds it on them.
        repo.saveNow("a")
        if (repo.isDirty("a")) repo.saveNow("a")
        assertFalse("it was found", repo.isDirty("a"))
        assertNewestWebFields(readableAgain(), amount = "2 bags")
    }

    /** What the later save didn't touch is still added from the phone, over what web has. */
    @Test
    fun phoneCouldNotBeReadAtFirst_somethingElseWasSavedMeanwhile_theWaitingEditIsAdded() = runBlocking {
        for (restart in listOf(false, true)) {
            webSavedWhileUnreadable()
            refuseEvents.clear()
            add("Jam")
            repo.saveNow("a")
            assertFalse("it's saved", repo.isDirty("a"))
            assertEquals("\"3 cups\"", savedPayloadWith("Jam").item("Flour")["quantity"].toString())
            if (restart) reopen()
            val saved = readableAgain()
            assertNewestWebFields(saved, amount = "1 bag")
            saved.item("Jam")
            stored.clear(); phone.clear(); repo.reset()
        }
    }

    /**
     * Waiting on the phone: Flour is now 1 bag of rye flour, Oats are ticked and Eggs added. After
     * a restart that can't be read, [change] is made and saved. Then the phone can be read again,
     * after another restart if [restart]. Returns what relays have in the end.
     */
    private suspend fun changedAgain(restart: Boolean, change: () -> Unit): JsonObject {
        save(webList(1_760_000_000, "w1", webItem("Flour", "2 cups"), webItem("Oats", "1 cup"), webItem("Rice", "1 bowl")))
        open(); load()
        refuseEvents += urls
        repo.editItem("a", repo.lists.value.single().items.first().copy(name = "Rye flour", quantity = "1 bag"))
        repo.setChecked("a", "Oats", true)
        add("Eggs")
        phoneUnreadable = true
        reopen(); load()
        assertEquals(listOf("Flour", "Oats", "Rice"), shown())
        refuseEvents.clear()
        change()
        repo.saveNow("a")
        assertFalse("it's saved", repo.isDirty("a"))
        assertEquals("but not what's waiting", null, savedPayload()["items"]!!.jsonArray.firstOrNull { "Eggs" in it.toString() })
        if (restart) {
            reopen(); load()
            repo.saveNow("a")
            reopen()
        }
        phoneUnreadable = false
        load()
        withTimeout(20_000) {
            while (repo.isDirty("a") || phone[me.pubkeyHex] != null || "Eggs" !in savedPayload().toString()) delay(50)
        }
        assertEquals("nothing is left to remember", null, later[me.pubkeyHex])
        return savedPayload().also { assertEquals("true", it.item("Oats")["checked"].toString()) }
    }

    private fun JsonObject.flour() = this["items"]!!.jsonArray.map { it.jsonObject }
        .singleOrNull { it["id"]!!.jsonPrimitive.content == "Flour" }
        ?.let { f -> listOf("name", "quantity", "checked").map { f[it]!!.jsonPrimitive.content } }

    private fun bothWays(expected: List<String>?, change: () -> Unit) = runBlocking {
        for (restart in listOf(false, true)) {
            assertEquals("restart: $restart", expected, changedAgain(restart, change).flour())
            stored.clear(); phone.clear(); repo.reset()
        }
    }

    @Test
    fun changedAgainAndSaved_theAmountStays_andTheWaitingNameIsAdded() =
        bothWays(listOf("Rye flour", "2 bags", "false")) { editAmount("2 bags") }

    @Test
    fun changedAgainAndSaved_theNameStays_andTheWaitingAmountIsAdded() =
        bothWays(listOf("Spelt", "1 bag", "false")) {
            repo.editItem("a", repo.lists.value.single().items.first().copy(name = "Spelt"))
        }

    @Test
    fun changedAgainAndSaved_theTickStays() =
        bothWays(listOf("Rye flour", "1 bag", "true")) { repo.setChecked("a", "Flour", true) }

    @Test
    fun changedAgainAndSaved_aRemovedItemStaysRemoved() = bothWays(null) { repo.removeItem("a", "Flour") }

    @Test
    fun anotherItemChangedAndSaved_theWaitingChangesAreAdded() =
        bothWays(listOf("Rye flour", "1 bag", "false")) { repo.removeItem("a", "Rice") }

    /** Not saved yet when the phone can be read again: the same. */
    @Test
    fun changedAgainAndNotSaved_ticksAndRemovalsStay() = runBlocking {
        webSavedWhileUnreadable()
        repo.setChecked("a", "Flour", true)
        phoneUnreadable = false
        load()
        assertTrue(repo.lists.value.single().items.first { it.id == "Flour" }.run { checked && quantity == "1 bag" })
        reopen(); load()
        phoneUnreadable = true
        reopen(); load()
        repo.removeItem("a", "Flour")
        phoneUnreadable = false
        load()
        assertEquals(listOf("Oats", "Salt"), shown())
    }

    @Test
    fun whatIsKeptOutsideTheEncryptedStorage_namesNothing() = runBlocking {
        webSavedWhileUnreadable()
        refuseEvents.clear()
        editAmount("2 bags")
        repo.addFromRecipes("a", listOf("30023:abc:soup"), listOf(GroceryItem(id = "Jam", name = "Jam")))
        repo.saveNow("a")
        settle()
        val text = later[me.pubkeyHex]!!
        for (word in listOf("Flour", "Jam", "bag", "soup", "abc:")) assertFalse(text, word in text)
    }


    @Test
    fun damagedChangesOnThePhone_areKeptAside_andNewOnesAreStored() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        phone[me.pubkeyHex] = "not it"
        open(); load()
        refuseEvents += urls
        assertTrue(add("Eggs"))
        reopen()
        assertEquals("the damaged text is gone", 1, phone.values.count { it == "not it" })
        load()
        assertEquals(listOf("Milk", "Eggs"), shown())
        assertTrue(repo.isDirty("a"))
    }

    @Test
    fun deletedElsewhereWhileTheAppWasClosed_theCookIsAsked() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        reopen()
        deletedElsewhere(1_760_000_050)
        load()
        assertEquals(NotSaved.DELETED, notice()!!.why)
        assertEquals(listOf("Milk", "Eggs"), shown())
    }

    // ---- deletions by id and by address ------------------------------------------------

    private suspend fun request(signer: TestSigner, vararg tags: List<String>, at: Long = 1_760_000_500) =
        signer.inner.signEvent(kind = 5, content = "", tags = tags.toList(), createdAt = at)

    private val address get() = "30078:${me.pubkeyHex}:grocery-a"

    @Test
    fun idOnlyDeletion_newestVersionStillLoads() = runBlocking {
        val newest = list(1_760_000_100, "Milk", "Bread")
        onPhone += list(1_760_000_000, "Milk")
        save(newest)
        open()
        events.addEvent(request(someoneElse, listOf("e", newest.id)))
        load()
        assertEquals(listOf("Milk", "Bread"), shown())
        add("Eggs")
        repo.saveNow("a")
        assertEquals(listOf("Milk", "Bread", "Eggs"), saved())
    }

    @Test
    fun idOnlyDeletion_versionSavedElsewhereIsFoundBeforeASave() = runBlocking {
        val old = list(1_760_000_000, "Milk")
        onPhone += old
        save(old)
        open(); load()
        val newest = list(1_760_000_100, "Milk", "Bread")
        save(newest)
        events.addEvent(request(someoneElse, listOf("e", newest.id)))
        assertEquals(listOf("Milk"), shown())
        add("Eggs")
        repo.saveNow("a")
        assertEquals(setOf("Milk", "Bread", "Eggs"), saved()!!.toSet())
    }

    @Test
    fun newestIdWasSavedAsDeletedEarlier_itStillLoads_andIsFoundBeforeASave() = runBlocking {
        val storage = PhoneStorage()
        val newest = list(1_760_000_100, "Milk", "Bread")
        val later = list(1_760_000_200, "Milk", "Bread", "Jam")
        storage.savedAsDeleted(newest, later)
        onPhone += list(1_760_000_000, "Milk")
        save(newest)
        val deleted = deletedEventsForTest(storage)
        assertTrue("the ids are still saved", deleted.isDeleted(newest) && deleted.isDeleted(later))
        open(deleted); load()
        assertEquals(listOf("Milk", "Bread"), shown())
        save(later)
        add("Eggs")
        repo.saveNow("a")
        assertEquals(setOf("Milk", "Bread", "Jam", "Eggs"), saved()!!.toSet())
    }

    @Test
    fun onlyThePhoneHasIt_andItsIdWasSavedAsDeleted_itStillLoads() = runBlocking {
        val mine = list(1_760_000_000, "Milk")
        onPhone += mine
        open(deletedEventsForTest(PhoneStorage().also { it.savedAsDeleted(mine) })); load()
        assertEquals(listOf("Milk"), shown())
    }

    @Test
    fun ownDeletionByAddress_staysAfterARestart_andALaterVersionComesBack() = runBlocking {
        val storage = PhoneStorage()
        val old = list(1_760_000_000, "Milk")
        onPhone += old
        save(old)
        open(deletedEventsForTest(storage))
        // No relay has the deletion: only the phone's own record says so.
        events.addEvent(GroceryEvents.createDeletionEvent(me.inner, "a", createdAt = 1_760_000_050))
        load()
        assertNull(shown())
        reopen(deletedEventsForTest(storage)); load()
        assertNull("came back after a restart", shown())
        save(list(1_760_000_100, "Milk", "Bread"))
        load()
        assertEquals(listOf("Milk", "Bread"), shown())
    }

    @Test
    fun anotherAccountsDeletionByAddress_changesNothing() = runBlocking {
        val old = list(1_760_000_000, "Milk")
        onPhone += old
        save(old)
        val theirs = request(someoneElse, listOf("a", address), listOf("e", old.id))
        urls.forEach { store(it, raw(theirs)) }
        open()
        events.addEvent(theirs)
        load()
        assertEquals(listOf("Milk"), shown())
        add("Eggs")
        repo.saveNow("a")
        assertNull(notice())
        assertEquals(listOf("Milk", "Eggs"), saved())
    }

    private suspend fun relaysStopAfterASave(how: Mode) {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        afterSave = how
        add("Eggs")
        repo.saveNow("a")
        assertEquals("a relay has it", listOf("Milk", "Eggs"), saved())
        assertFalse("nothing is unsaved", repo.isDirty("a"))
        assertNull("so nothing says it is", notice())
    }

    @Test
    fun `a list that saved says so when relays stop answering right after`() = runBlocking { relaysStopAfterASave(Mode.SILENT) }

    @Test
    fun `a list that saved says so when relays refuse right after`() = runBlocking { relaysStopAfterASave(Mode.REFUSES) }
}
