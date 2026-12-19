package cooking.zap.app.repo

import android.util.LruCache
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.GroceryEvents
import cooking.zap.app.nostr.GroceryEvents.GroceryItem
import cooking.zap.app.nostr.GroceryEvents.GroceryList
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * A grocery list is one saved record, so every save replaces all of it. Lists that didn't
 * load must never look like "you have none", and a save must never replace a newer version
 * the cook hasn't seen.
 *
 * Runs the real repository and relay pool. Every relay connection is sent to a server in
 * this test, and the keys are made for the run.
 */
class GroceryLoadTest {
    private enum class Mode { ANSWERS, SILENT, REFUSES, DOWN }

    private val urls = RelayConfig.DEFAULTS.map { it.url }
    private val modes = ConcurrentHashMap<String, Mode>()
    /** Per relay, the newest event for each author and d-tag. */
    private val stored = ConcurrentHashMap<String, HashMap<String, JsonObject>>()
    private val server = MockWebServer()
    private lateinit var pool: RelayPool

    /** A signer that can be slow, or say no. */
    private class TestSigner(private val inner: NostrSigner) : NostrSigner by inner {
        @Volatile var slow: CompletableDeferred<Unit>? = null
        @Volatile var encrypting = CompletableDeferred<Unit>()
        @Volatile var deniesSaves = false
        @Volatile var deniesDeletes = false
        @Volatile var slowDelete: CompletableDeferred<Unit>? = null
        val deleting = CompletableDeferred<Unit>()
        @Volatile var slowUnlock: CompletableDeferred<Unit>? = null
        @Volatile var unlocking = CompletableDeferred<Unit>()
        /** What the cook declines to unlock. */
        val locked: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Everything it was asked to unlock. */
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()

        /** For the test itself: never slow or refused. */
        suspend fun readDirectly(ciphertext: String, peerPubkeyHex: String) = inner.nip44Decrypt(ciphertext, peerPubkeyHex)

        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
            if (kind == 5) {
                if (deniesDeletes) throw SignerCancelledException("no")
                deleting.complete(Unit)
                slowDelete?.await()
            }
            return inner.signEvent(kind, content, tags, createdAt)
        }

        override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String): String {
            if (deniesSaves) throw SignerCancelledException("no")
            encrypting.complete(Unit)
            slow?.await()
            return inner.nip44Encrypt(plaintext, peerPubkeyHex)
        }

        override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String): String {
            asked += ciphertext
            if (ciphertext in locked) throw SignerCancelledException("no")
            unlocking.complete(Unit)
            slowUnlock?.await()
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
        if (e["kind"]!!.jsonPrimitive.int != 30078) return@synchronized
        val key = "${e.author()}|${e.tag("d")}"
        val relay = stored.getOrPut(url) { HashMap() }
        if ((relay[key]?.at() ?: 0L) < e.at()) relay[key] = e
    }

    /** Relay lists, held by every relay that answers. */
    private val relayLists = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()

    @Volatile private var relayListsUnanswered = false

    private fun onRelay(url: String, filter: JsonObject): List<JsonObject> = synchronized(stored) {
        if (filter["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == 10002 } == true) return relayLists.toList()
        val ds = filter["#d"]?.jsonArray?.map { it.jsonPrimitive.content }
        val authors = filter["authors"]?.jsonArray?.map { it.jsonPrimitive.content }
        val until = filter["until"]?.jsonPrimitive?.long ?: Long.MAX_VALUE
        stored[url]?.values.orEmpty().filter {
            (ds == null || it.tag("d") in ds) && (authors == null || it.author() in authors) && it.at() <= until
        }.sortedByDescending { it.at() }.take(minOf(filter["limit"]?.jsonPrimitive?.int ?: 500, pageCap))
    }

    private fun setAll(mode: Mode) = urls.forEach { modes[it] = mode }

    @Before
    fun up() = runBlocking {
        setAll(Mode.ANSWERS)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = "wss://" + request.path!!.trim('/')
                if (modes[url] == Mode.DOWN) return MockResponse().setResponseCode(503)
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val m = Json.parseToJsonElement(text).jsonArray
                        when (m[0].jsonPrimitive.content) {
                            "EVENT" -> {
                                store(url, m[1].jsonObject)
                                webSocket.send("""["OK",${m[1].jsonObject["id"]},true,""]""")
                            }
                            "REQ" -> if (relayListsUnanswered && m[2].jsonObject["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == 10002 } == true) {
                                Unit
                            } else when (modes[url] ?: Mode.ANSWERS) {
                                Mode.ANSWERS -> {
                                    onRelay(url, m[2].jsonObject).forEach { webSocket.send("""["EVENT",${m[1]},$it]""") }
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
        pool = RelayPool(null)
        val client = OkHttpClient.Builder().addInterceptor { c ->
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

    private fun router(): OutboxRouter {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val lists = type.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, RelayListRepository::class.java) as RelayListRepository
        RelayListRepository::class.java.getDeclaredField("cache").apply { isAccessible = true }
            .set(lists, LruCache<String, List<RelayConfig>>(1))
        return OutboxRouter(pool, lists)
    }

    private lateinit var repo: GroceryRepository
    @Volatile private var storageFails = false

    private fun open(): GroceryRepository {
        if (!::pool.isInitialized) connect()
        repo = GroceryRepository(
            pool, router(), EventRepository().also { it.deletedEventsRepo = deletedEventsForTest() }, scope,
            userPubkeyProvider = { signedIn.pubkeyHex },
            signerProvider = { signedIn },
            savedOnPhone = { author -> if (storageFails) error("storage") else onPhone.filter { it.pubkey == author } },
            readTimeouts = OwnRecordReader.Timeouts(connectMs = 1_000, silentMs = 1_500, slowGraceMs = 400, downGraceMs = 100),
        )
        repos += repo
        return repo
    }

    private suspend fun load(then: () -> Unit = { repo.load() }) {
        then()
        loaded()
    }

    private suspend fun loaded() {
        withTimeout(20_000) { repo.isLoading.first { !it } }
        // A load then saves any edit still waiting. Let that finish, or it can save one the test
        // makes next. Not for long: some tests have a signer that never answers.
        withTimeoutOrNull(500) { while (scope.coroutineContext.job.children.any { it.isActive }) delay(5) }
    }

    /** A saved list whose items are [items]. */
    private suspend fun list(
        at: Long,
        vararg items: String,
        id: String = "a",
        signer: TestSigner = me,
    ): NostrEvent = GroceryEvents.createListEvent(
        signer,
        GroceryList(id, "List $id", items.map { GroceryItem(id = it, name = it) }, emptyList(), null, at, at),
    ).also { assertEquals(at, it.created_at) }

    private fun save(e: NostrEvent, vararg on: String = urls.toTypedArray()) = on.forEach { store(it, raw(e)) }

    private fun add(text: String, id: String = "a") = repo.addItem(id, GroceryItem(id = text, name = text))
    private fun shown(id: String = "a") = repo.lists.value.firstOrNull { it.id == id }?.items?.map { it.name }
    private fun status() = repo.status.value
    private fun newer(id: String = "a") = status().newer[id]

    /** What [url] holds for a list, once it has settled. Null when it isn't there. */
    private suspend fun saved(id: String = "a", signer: TestSigner = me, url: String = urls[0]): List<String>? {
        delay(300)
        val e = synchronized(stored) { stored[url]?.get("${signer.pubkeyHex}|grocery-$id") } ?: return null
        val text = signer.readDirectly(e["content"]!!.jsonPrimitive.content, signer.pubkeyHex)
        return Json.parseToJsonElement(text).jsonObject["items"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
    }

    private suspend fun awaitNewer(test: (GroceryRepository.NewerVersion?) -> Boolean) =
        withTimeout(10_000) { repo.status.first { test(it.newer["a"]) && "a" !in it.refreshing } }

    /** Starts saving, and returns once the signer is waiting for the cook: until `me.slow` completes. */
    private suspend fun startSlowSave(): Deferred<Unit> {
        // Making the test's lists used the signer too.
        me.encrypting = CompletableDeferred()
        me.slow = CompletableDeferred()
        return scope.async { repo.saveNow("a") }.also { withTimeout(5_000) { me.encrypting.await() } }
    }

    private fun assertCantChange(id: String = "a") {
        val before = shown(id)
        assertFalse("add", add("Soap", id))
        assertFalse("rename", repo.renameList(id, "x"))
        assertFalse("note", repo.setNotes(id, "x"))
        assertFalse("check", repo.setChecked(id, "Milk", true))
        assertFalse("remove", repo.removeItem(id, "Milk"))
        assertEquals(before, shown(id))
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
    fun savedOnThePhone_isShownButNotChangedUntilRelaysAnswer() = runBlocking {
        onPhone += list(1_760_000_000, "Milk")
        save(list(1_760_000_100, "Milk", "Bread"))
        setAll(Mode.SILENT)
        open()
        repo.load()
        withTimeout(1_000) { repo.lists.first { it.isNotEmpty() } }
        assertTrue("a" in status().refreshing)
        assertCantChange()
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
        repo.deleteList("a")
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
        repo.refreshHoldMs = 200
        // "b" goes first, so this is stuck before it gets to "a".
        repo.retry("b")
        withTimeout(10_000) { me.unlocking.await() }
        withTimeout(5_000) { repo.status.first { it.refreshing.isEmpty() } }
        repo.deleteList("a")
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
        repo.deleteList("a")
        assertEquals(listOf("Milk", "Eggs"), shown())
        withTimeout(5_000) { while (saved() != listOf("Milk", "Eggs")) delay(50) }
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

    // ---- refreshing -------------------------------------------------------------

    @Test
    fun duringARefresh_theListStaysButCantBeChanged() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        setAll(Mode.SILENT)
        repo.load()
        assertEquals(listOf("Milk"), shown())
        assertCantChange()
        repo.deleteList("a")
        assertEquals(listOf("Milk"), shown())
        loaded()
        assertTrue(add("Eggs"))
    }

    @Test
    fun leavingTheScreenDuringARefresh_doesNotSaveYet() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        save(list(1_760_000_100, "Milk", "Bread"))
        setAll(Mode.SILENT)
        repo.load()
        me.encrypting = CompletableDeferred()
        repo.saveNow("a")
        assertFalse("the signer was asked", me.encrypting.isCompleted)
        assertEquals(listOf("Milk", "Bread"), saved())
        assertTrue(repo.isDirty("a"))
    }

    @Test
    fun ingredientsAddedDuringARefresh_waitForIt() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        save(list(1_760_000_100, "Milk", "Bread"))
        repo.load()
        repo.addFromRecipes("a", listOf("30023:x:y"), listOf(GroceryItem("e", "Eggs"), GroceryItem("f", "Flour")))
        withTimeout(10_000) { repo.lists.first { it.firstOrNull()?.items?.size == 4 } }
        repo.saveNow("a")
        assertEquals(listOf("Milk", "Bread", "Eggs", "Flour"), saved())
        assertEquals(listOf("30023:x:y"), repo.lists.value.single().recipeLinks)
    }

    @Test
    fun ingredientsThatCantBeAdded_saysSo() = runBlocking {
        conflict()
        val result = async(Dispatchers.Default) { repo.writeResults.first { it is WriteResult.NotAdded } }
        delay(200)
        repo.addFromRecipes("a", emptyList(), listOf(GroceryItem("e", "Salt")))
        withTimeout(5_000) { result.await() }
        assertEquals(listOf("Milk", "Eggs"), shown())
    }

    @Test
    fun signerNeverAnswers_theHoldEnds() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        save(list(1_760_000_100, "Milk", "Bread"))
        me.slowUnlock = CompletableDeferred()
        repo.refreshHoldMs = 1_500
        repo.load()
        assertCantChange()
        loaded()
        assertTrue("says it may be out of date", status().loadFailed)
        me.encrypting = CompletableDeferred()
        assertTrue(add("Eggs"))
        repo.saveNow("a")
        assertFalse("the signer was asked to save over a newer one", me.encrypting.isCompleted)
        assertEquals(listOf("Milk", "Bread"), saved())
        assertFalse(newer()!!.loaded)

        me.slowUnlock!!.complete(Unit)
        awaitNewer { it?.list != null }
        repo.keepMine("a")
        withTimeout(5_000) { while (saved() != listOf("Milk", "Eggs")) delay(50) }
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
        assertNull(newer())
    }

    @Test
    fun newerVersionArrivesWhileSigning_itIsNotReplaced() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        save(list(1_760_000_100, "Milk", "Bread"))
        val saving = startSlowSave()
        repo.load()
        awaitNewer { it?.list != null }
        me.slow!!.complete(Unit)
        saving.await()
        assertEquals(listOf("Milk", "Bread"), saved())
        assertEquals(listOf("Milk", "Eggs"), shown())
        assertTrue(repo.isDirty("a"))
    }

    /** What the app is told about the next save or delete. Listening by the time this returns. */
    private fun CoroutineScope.nextResult(): Deferred<WriteResult> =
        async(start = CoroutineStart.UNDISPATCHED) { withTimeout(20_000) { repo.writeResults.first() } }

    @Test
    fun stoppedSave_saysTheChangesArentSaved() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        save(list(1_760_000_100, "Milk", "Bread"))
        val saving = startSlowSave()
        repo.load()
        awaitNewer { it?.list != null }
        val result = nextResult()
        me.slow!!.complete(Unit)
        saving.await()
        assertEquals(WriteResult.NewerExists("a", "List a"), result.await())
    }

    /** Starts a delete, and has a newer version arrive while the signer waits for the cook. */
    private suspend fun CoroutineScope.stoppedDelete(): WriteResult {
        save(list(1_760_000_100, "Milk", "Bread"))
        me.slowDelete = CompletableDeferred()
        val deleting = scope.async { repo.deleteList("a") }
        withTimeout(5_000) { me.deleting.await() }
        repo.load()
        withTimeout(20_000) { repo.isLoading.first { !it } }
        val result = nextResult()
        me.slowDelete!!.complete(Unit)
        deleting.await()
        return result.await()
    }

    @Test
    fun stoppedDelete_saysNothingWasDeleted_andShowsTheNewerOne() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        assertEquals(WriteResult.DeleteStopped("a", "List a"), stoppedDelete())
        loaded()
        assertEquals(listOf("Milk", "Bread"), shown())
        assertEquals(listOf("Milk", "Bread"), saved())
        assertNull("there's nothing to choose", newer())
    }

    @Test
    fun deleteWhenANewerVersionIsStillLoading_isStoppedBeforeTheSignerIsAsked() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        save(list(1_760_000_100, "Milk", "Bread"))
        me.unlocking = CompletableDeferred()
        me.slowUnlock = CompletableDeferred()
        repo.refreshHoldMs = 200
        repo.load()
        withTimeout(10_000) { me.unlocking.await() }
        withTimeout(5_000) { repo.status.first { it.refreshing.isEmpty() } }
        val result = nextResult()
        repo.deleteList("a")
        assertEquals(WriteResult.DeleteStopped("a", "List a"), result.await())
        assertFalse("the signer was asked", me.deleting.isCompleted)
        me.slowUnlock!!.complete(Unit)
        withTimeout(10_000) { while (shown() != listOf("Milk", "Bread")) delay(20) }
    }

    @Test
    fun stoppedDelete_withAnUnsavedChange_alsoSaysNothingWasDeleted() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        assertEquals(WriteResult.DeleteStopped("a", "List a"), stoppedDelete())
        loaded()
        assertEquals(listOf("Milk", "Eggs"), shown())
        assertEquals(listOf("Milk", "Bread"), newer()!!.list!!.items.map { it.name })
        assertTrue(repo.isDirty("a"))
    }

    @Test
    fun editDuringASlowSave_isKeptAndSaved() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        val saving = startSlowSave()
        assertTrue(add("Flour"))
        me.slow!!.complete(Unit)
        saving.await()
        assertEquals(listOf("Milk", "Eggs", "Flour"), shown())
        repo.saveNow("a")
        assertEquals(listOf("Milk", "Eggs", "Flour"), saved())
    }

    @Test
    fun declinedSave_isTriedAgainOnTheNextLoad() = runBlocking {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        add("Eggs")
        me.deniesSaves = true
        repo.saveNow("a")
        assertTrue(repo.isDirty("a"))
        me.deniesSaves = false
        load()
        withTimeout(5_000) { while (saved() != listOf("Milk", "Eggs")) delay(50) }
        assertFalse(repo.isDirty("a"))
    }

    // ---- a newer version ----------------------------------------------------------

    /** An unsaved "Eggs" here, and a newer version with "Bread" saved elsewhere. */
    private suspend fun conflict(locked: Boolean = false): NostrEvent {
        save(list(1_760_000_000, "Milk"))
        open(); load()
        assertTrue(add("Eggs"))
        val newest = list(1_760_000_100, "Milk", "Bread")
        save(newest)
        if (locked) me.locked += newest.content
        load()
        return newest
    }

    @Test
    fun unsavedEdit_andANewerVersion_savesNothingUntilTheCookChooses() = runBlocking {
        conflict()
        assertEquals(listOf("Milk", "Bread"), newer()!!.list!!.items.map { it.name })
        assertEquals("theirs stays on screen", listOf("Milk", "Eggs"), shown())
        assertCantChange()
        repo.saveNow("a")
        delay(2_500)
        assertEquals(listOf("Milk", "Bread"), saved())

        // The version they chose to replace is older than theirs from then on.
        repo.keepMine("a")
        withTimeout(5_000) { while (saved() != listOf("Milk", "Eggs")) delay(50) }
        load()
        assertEquals(listOf("Milk", "Eggs"), shown())
        assertNull(newer())
    }

    @Test
    fun unsavedEdit_andANewerVersion_useTheNewerOne() = runBlocking {
        conflict()
        repo.useNewer("a")
        assertEquals(listOf("Milk", "Bread"), shown())
        assertFalse(repo.isDirty("a"))
        assertTrue(add("Flour"))
        repo.saveNow("a")
        assertEquals(listOf("Milk", "Bread", "Flour"), saved())
    }

    @Test
    fun unsavedEdit_andALockedNewerVersion_cantBeReplaced() = runBlocking {
        conflict(locked = true)
        assertTrue(newer()!!.locked)
        repo.keepMine("a")
        repo.useNewer("a")
        assertEquals(listOf("Milk", "Eggs"), shown())
        assertEquals(listOf("Milk", "Bread"), saved())

        me.locked.clear()
        load { repo.retry("a") }
        assertEquals(listOf("Milk", "Bread"), newer()!!.list!!.items.map { it.name })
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
}
