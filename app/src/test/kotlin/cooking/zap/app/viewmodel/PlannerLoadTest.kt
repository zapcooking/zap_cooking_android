package cooking.zap.app.viewmodel

import android.util.LruCache
import cooking.zap.app.mealplan.MealPlanEvents
import cooking.zap.app.mealplan.MealPlanGeneration
import cooking.zap.app.mealplan.PlannerLogic
import cooking.zap.app.mealplan.PlannerMutations
import cooking.zap.app.mealplan.PlannerWeekState
import cooking.zap.app.mealplan.Schema
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.PlannerRepository
import cooking.zap.app.repo.RelayListRepository
import cooking.zap.app.repo.deletedEventsForTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * A planned week is one saved record, so every save replaces all of it. A week that
 * didn't load must never look empty, and a save must never bring back an older plan.
 *
 * Runs the real view model, repository and relay pool. Every relay connection is sent
 * to a server in this test, and the keys are made for the run.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlannerLoadTest {
    private val week = "2026-W29"
    private val dTag = "mealplan-$week"

    private enum class Mode { ANSWERS, SILENT, REFUSES, DOWN }

    private val urls = RelayConfig.DEFAULTS.map { it.url }
    private val modes = ConcurrentHashMap<String, Mode>()
    /** Per relay, the newest event for each author and d-tag. */
    private val stored = ConcurrentHashMap<String, HashMap<String, JsonObject>>()
    private val server = MockWebServer()
    private lateinit var pool: RelayPool
    private val viewModels = mutableListOf<PlannerViewModel>()

    /** A signer that can be slow, or say no. */
    private class TestSigner(private val inner: NostrSigner) : NostrSigner by inner {
        @Volatile var slow: CompletableDeferred<Unit>? = null
        @Volatile var encrypting = CompletableDeferred<Unit>()
        @Volatile var deniesSaves = false
        @Volatile var slowUnlock: CompletableDeferred<Unit>? = null
        @Volatile var unlocking = CompletableDeferred<Unit>()
        /** What the cook declines to unlock. */
        val locked: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Everything it was asked to unlock. */
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()

        /** For the test itself: never slow or refused. */
        suspend fun readDirectly(ciphertext: String, peerPubkeyHex: String) = inner.nip44Decrypt(ciphertext, peerPubkeyHex)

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

    /** These say they didn't take an event, though some still store it. */
    private val refuseEvents: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val storeAnyway: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** These take an event and never say so. */
    private val quietAboutSaves: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Relay lists, held by every relay that answers. */
    private val relayLists = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()

    @Volatile private var relayListsUnanswered = false

    private fun onRelay(url: String, filter: JsonObject): List<JsonObject> = synchronized(stored) {
        if (filter["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == 10002 } == true) return relayLists.toList()
        val ds = filter["#d"]?.jsonArray?.map { it.jsonPrimitive.content }
        val authors = filter["authors"]?.jsonArray?.map { it.jsonPrimitive.content }
        stored[url]?.values.orEmpty().filter {
            (ds == null || it.tag("d") in ds) && (authors == null || it.author() in authors)
        }
    }

    private fun setAll(mode: Mode) = urls.forEach { modes[it] = mode }

    private suspend fun goOffline() {
        setAll(Mode.DOWN)
        pool.reconnectAll()
        withTimeout(10_000) { pool.connectedCount.first { it == 0 } }
    }

    private suspend fun goOnline() {
        setAll(Mode.ANSWERS)
        pool.reconnectAll()
        withTimeout(10_000) { pool.connectedCount.first { it == urls.size } }
    }

    @Before
    fun up() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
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
                                val took = url !in refuseEvents
                                if (took || url in storeAnyway) store(url, m[1].jsonObject)
                                if (url !in quietAboutSaves) webSocket.send("""["OK",${m[1].jsonObject["id"]},$took,""]""")
                            }
                            "REQ" -> if (relayListsUnanswered && m[2].jsonObject["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == 10002 } == true) {
                                Unit
                            } else when (modes[url] ?: Mode.ANSWERS) {
                                Mode.ANSWERS -> {
                                    onRelay(url, m[2].jsonObject).forEach { webSocket.send("""["EVENT",${m[1]},$it]""") }
                                    webSocket.send("""["EOSE",${m[1]}]""")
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
        viewModels.forEach { it.clear() }
        if (::pool.isInitialized) pool.updateRelays(emptyList())
        server.shutdown()
        Dispatchers.resetMain()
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

    private lateinit var repo: PlannerRepository
    @Volatile private var storageFails = false

    private fun planner(): PlannerViewModel {
        if (!::pool.isInitialized) connect()
        repo = plannerRepository()
        return PlannerViewModel().also { vm ->
            viewModels += vm
            bind(vm)
        }
    }

    private fun plannerRepository() = PlannerRepository(
        pool, router(), EventRepository().also { it.deletedEventsRepo = deletedEventsForTest() },
        readTimeouts = OwnRecordReader.Timeouts(connectMs = 1_000, silentMs = 1_500, slowGraceMs = 400, downGraceMs = 100),
        userPubkeyProvider = { signedIn.pubkeyHex },
        signerProvider = { signedIn },
        savedOnPhone = { author -> if (storageFails) error("storage") else onPhone.filter { it.pubkey == author } },
    )

    private fun bind(vm: PlannerViewModel) = vm.bind(repo, { true }, signedIn.pubkeyHex)

    private suspend fun plan(
        at: Long,
        signer: TestSigner = me,
        vararg meals: Pair<String, String>,
        newerApp: Boolean = false,
    ): NostrEvent {
        var plan = Schema.createEmptyMealPlan(week)
        for ((day, text) in meals) plan = PlannerMutations.setSlot(plan, day, "dinner", PlannerMutations.textSlot(text))
        // Not stampForPublish: a new plan is stamped with today, which would hide [at].
        val dated = Schema.MealPlan(JsonObject(plan.json + ("createdAt" to JsonPrimitive(at)) + ("updatedAt" to JsonPrimitive(at)) +
            ("schemaVersion" to JsonPrimitive(if (newerApp) 2 else 1))))
        return MealPlanEvents.createPlanEvent(signer, dated).also { assertEquals(at, it.created_at) }
    }

    private fun save(e: NostrEvent, vararg on: String = urls.toTypedArray()) = on.forEach { store(it, raw(e)) }

    private suspend fun awaitLoad(vm: PlannerViewModel): PlannerWeekState {
        withTimeout(30_000) { vm.weeks.first { it[week] != null && it[week] !is PlannerWeekState.Loading } }
        withTimeout(30_000) { vm.loading.first { !it } }
        return vm.weeks.value[week]!!
    }

    private suspend fun open(vm: PlannerViewModel): PlannerWeekState {
        vm.goToWeek(week)
        return awaitLoad(vm)
    }

    private suspend fun refresh(vm: PlannerViewModel): PlannerWeekState {
        vm.refresh()
        withTimeoutOrNull(2_000) { vm.loading.first { it } }
        return awaitLoad(vm)
    }

    private fun add(vm: PlannerViewModel, day: String, text: String) =
        vm.setSlot(week, day, "dinner", PlannerMutations.textSlot(text))

    private suspend fun saveNow(vm: PlannerViewModel) = withContext(Dispatchers.Default) { vm.saveNow() }

    private fun dinners(plan: Schema.MealPlan?) = Schema.DAY_KEYS.mapNotNull {
        plan?.slot(it, "dinner")?.get("text")?.jsonPrimitive?.content
    }

    private fun shown(vm: PlannerViewModel) = dinners(PlannerLogic.planOf(vm.weeks.value[week]))

    /** What [url] holds for this week, once it has settled. */
    private suspend fun saved(signer: TestSigner = me, url: String = urls[0]): List<String> {
        delay(300)
        val e = synchronized(stored) { stored[url]?.get("${signer.pubkeyHex}|$dTag") } ?: return emptyList()
        val text = signer.readDirectly(e["content"]!!.jsonPrimitive.content, signer.pubkeyHex)
        return dinners((Schema.parseMealPlanPayload(text, week) as Schema.MealPlanPayloadResult.Ok).plan)
    }

    private fun assertCantTouch(vm: PlannerViewModel) = runBlocking {
        val state = vm.weeks.value[week]
        assertFalse("shown as empty", state is PlannerWeekState.Empty)
        assertFalse("a meal", add(vm, "tue", "Soup"))
        assertFalse("a day note", vm.setDayNotes(week, "tue", "x"))
        assertFalse("a week note", vm.setWeekNotes(week, "x"))
        assertFalse(
            "Cheffy's plan",
            vm.applyGeneratedPlan(week, listOf(MealPlanGeneration.GeneratedMeal("tue", "dinner", "30023:a:b", "Soup"))),
        )
        assertEquals("groceries", null, PlannerLogic.planOf(state))
        saveNow(vm)
    }

    // ---- loading ------------------------------------------------------------

    @Test
    fun relaysAnswer_theWeekLoadsAndTakesAnEdit() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals(listOf("Cod", "Soup"), saved())
    }

    @Test
    fun newCook_canStartAPlan() = runBlocking {
        val vm = planner()
        assertTrue(open(vm) is PlannerWeekState.Empty)
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals(listOf("Soup"), saved())
    }

    @Test
    fun relaysSilent_theWeekIsNotEmpty_andRetryLoadsIt() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        setAll(Mode.SILENT)
        open(vm)
        assertCantTouch(vm)
        assertEquals(listOf("Cod"), saved())

        setAll(Mode.ANSWERS)
        refresh(vm)
        assertEquals(listOf("Cod"), shown(vm))
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals(listOf("Cod", "Soup"), saved())
    }

    @Test
    fun relaysRefuse_theWeekIsNotEmpty() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        setAll(Mode.REFUSES)
        open(vm)
        assertCantTouch(vm)
        assertEquals(listOf("Cod"), saved())
    }

    @Test
    fun offline_theWeekIsNotEmpty() = runBlocking {
        setAll(Mode.DOWN)
        val vm = planner()
        open(vm)
        assertCantTouch(vm)
    }

    @Test
    fun noRelaysToAsk_theWeekIsNotEmpty() = runBlocking {
        connect()
        pool.updateBlockedUrls(urls)
        val vm = planner()
        open(vm)
        assertCantTouch(vm)
    }

    @Test
    fun reconnectDuringTheLoad_theWeekIsNotEmpty() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        setAll(Mode.SILENT)
        val loading = async(Dispatchers.Default) { open(vm) }
        delay(500)
        pool.reconnectAll()
        loading.await()
        assertCantTouch(vm)
        assertEquals(listOf("Cod"), saved())
    }

    @Test
    fun oneOfThreeRelaysSaysNothing_isNotEnough() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"), urls[1], urls[2])
        val vm = planner()
        modes[urls[1]] = Mode.SILENT
        modes[urls[2]] = Mode.SILENT
        open(vm)
        assertCantTouch(vm)
        assertEquals(listOf("Cod"), saved(url = urls[1]))
    }

    @Test
    fun twoOfThreeRelaysSayNothing_isEnough() = runBlocking {
        modes[urls[2]] = Mode.SILENT
        val vm = planner()
        assertTrue(open(vm) is PlannerWeekState.Empty)
    }

    @Test
    fun newPhone_plansOnTheCooksOwnRelaysAreFound() = runBlocking {
        val own = "wss://mine.example"
        val alsoOwn = "wss://mine-too.example"
        val list = me.signEvent(10002, "", listOf(listOf("r", own), listOf("r", alsoOwn)), 1_750_000_000)
        relayLists += raw(list)
        save(plan(1_760_000_000, me, "mon" to "Cod"), own, alsoOwn)
        val vm = planner()
        open(vm)
        assertEquals(listOf("Cod"), shown(vm))
    }

    @Test
    fun newPhone_relayListUnanswered_theWeekIsNotEmpty() = runBlocking {
        relayListsUnanswered = true
        val vm = planner()
        open(vm)
        assertCantTouch(vm)

        relayListsUnanswered = false
        assertTrue(refresh(vm) is PlannerWeekState.Empty)
    }

    @Test
    fun phoneStorageFails_saysSo_andTheWeekIsNotEmpty() = runBlocking {
        storageFails = true
        val vm = planner()
        open(vm)
        assertEquals("storage", vm.error.value)
        assertCantTouch(vm)
    }

    @Test
    fun deleteOnAWeekThatDidNotLoad_isRefused() = runBlocking {
        val vm = planner()
        setAll(Mode.SILENT)
        open(vm)
        val before = vm.weeks.value[week]
        vm.deleteWeek(week)
        delay(500)
        assertEquals(before, vm.weeks.value[week])
        assertFalse(before is PlannerWeekState.Empty)
    }

    // ---- refreshing ---------------------------------------------------------

    @Test
    fun refresh_sameWeekAgain_isStillThere() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        assertEquals(listOf("Cod"), shown(vm))
        refresh(vm)
        assertEquals(listOf("Cod"), shown(vm))
    }

    @Test
    fun failedRefresh_keepsTheWeek() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        setAll(Mode.SILENT)
        refresh(vm)
        assertEquals(listOf("Cod"), shown(vm))
        assertTrue("says it may be out of date", week in vm.staleWeeks.value)
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals(listOf("Cod", "Soup"), saved())
        setAll(Mode.ANSWERS)
        refresh(vm)
        assertFalse(week in vm.staleWeeks.value)
    }

    @Test
    fun duringARefresh_theWeekShowsButCantBeChanged() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        setAll(Mode.SILENT)
        vm.refresh()
        delay(300)
        assertEquals(listOf("Cod"), shown(vm))
        assertTrue(week in vm.refreshingWeeks.value)
        assertFalse(add(vm, "tue", "Soup"))
        // It failed, so editing is back.
        awaitLoad(vm)
        assertFalse(week in vm.refreshingWeeks.value)
        assertTrue(week in vm.staleWeeks.value)
        assertTrue(add(vm, "tue", "Soup"))
    }

    @Test
    fun refreshFindsASaveThatIsJustFinishing_isNotANewerVersion() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        val published = CompletableDeferred<Unit>()
        val finish = java.util.concurrent.CountDownLatch(1)
        // Runs on the saving thread, after it has published but before the view model knows.
        val watching = launch(Dispatchers.Unconfined) {
            vm.writeResults.first()
            published.complete(Unit)
            finish.await()
        }
        add(vm, "tue", "Soup")
        val saving = async(Dispatchers.Default) { vm.saveNow() }
        withTimeout(10_000) { published.await() }
        refresh(vm)
        val newer = vm.newerVersions.value[week]
        finish.countDown()
        saving.await()
        watching.join()
        assertEquals(null, newer)
        assertFalse(vm.isDirty(week))
        assertEquals(listOf("Cod", "Soup"), saved())
    }

    @Test
    fun refreshWaitingOnTheSigner_doesNotStopEditsForever() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        vm.refreshHoldMs = 200
        save(plan(1_760_000_100, me, "mon" to "Pizza"))
        val unlocked = slowRefresh(vm)
        withTimeout(5_000) { vm.refreshingWeeks.first { it.isEmpty() } }
        assertTrue(week in vm.staleWeeks.value)
        // The newer version has arrived, so this can't replace it.
        assertTrue(add(vm, "tue", "Soup"))
        me.encrypting = CompletableDeferred()
        saveNow(vm)
        assertFalse("the signer was asked for nothing", me.encrypting.isCompleted)
        assertEquals(listOf("Pizza"), saved())
        unlocked.complete(Unit)
        awaitNewer(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertEquals(listOf("Pizza"), saved())
    }

    @Test
    fun deletedWhileARefreshWaitsOnTheSigner_theWeekDoesNotComeBack() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        vm.refreshHoldMs = 200
        val unlocked = slowRefresh(vm)
        withTimeout(5_000) { vm.refreshingWeeks.first { it.isEmpty() } }
        vm.deleteWeek(week)
        withTimeout(5_000) { vm.weeks.first { it[week] is PlannerWeekState.Empty } }
        unlocked.complete(Unit)
        awaitLoad(vm)
        assertEquals("the deleted plan came back", emptyList<String>(), shown(vm))
        assertTrue(vm.weeks.value[week] is PlannerWeekState.Empty)
        assertFalse("says it may be out of date", week in vm.staleWeeks.value)
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals("the deleted plan was saved again", listOf("Soup"), saved())
    }

    /** A refresh that has read the old version and is waiting for it to be unlocked. */
    private suspend fun slowRefresh(vm: PlannerViewModel): CompletableDeferred<Unit> {
        val unlocked = CompletableDeferred<Unit>()
        me.unlocking = CompletableDeferred()
        me.slowUnlock = unlocked
        vm.refresh()
        withTimeout(10_000) { me.unlocking.await() }
        return unlocked
    }

    @Test
    fun staleWeek_retryFindsANewerOne_itIsShownAndNotReplaced() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        setAll(Mode.SILENT)
        refresh(vm)
        assertTrue(week in vm.staleWeeks.value)
        save(plan(1_760_000_100, me, "mon" to "Pizza"))
        setAll(Mode.ANSWERS)
        val unlocked = slowRefresh(vm)
        assertFalse("while the newer week is on its way", add(vm, "tue", "Soup"))
        unlocked.complete(Unit)
        awaitLoad(vm)
        assertEquals(listOf("Pizza"), shown(vm))
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals(listOf("Pizza", "Soup"), saved())
    }

    // ---- a week the cook declined to unlock ----------------------------------

    private suspend fun retry(vm: PlannerViewModel): PlannerWeekState {
        vm.retry()
        withTimeoutOrNull(2_000) { vm.loading.first { it } }
        return awaitLoad(vm)
    }

    @Test
    fun declinedWeek_onlyRetryAsksAgain_onceEachTime() = runBlocking {
        val cod = plan(1_760_000_000, me, "mon" to "Cod")
        save(cod)
        me.locked += cod.content
        val vm = planner()
        assertTrue(open(vm) is PlannerWeekState.DecryptFailed)
        refresh(vm)
        assertEquals("a refresh", 1, me.asked.size)
        // Two declines in a row stop all other asking, but not Retry.
        repeat(3) {
            assertTrue(retry(vm) is PlannerWeekState.DecryptFailed)
            assertEquals("Retry", it + 2, me.asked.size)
        }
        refresh(vm)
        assertEquals("a refresh", 4, me.asked.size)
        me.locked.clear()
        retry(vm)
        assertEquals(listOf("Cod"), shown(vm))
        assertEquals(5, me.asked.size)
    }

    @Test
    fun declinedAgain_theWeeksBesideItAreNotAskedAbout() = runBlocking {
        val cod = plan(1_760_000_000, me, "mon" to "Cod")
        save(cod)
        me.locked += cod.content
        val vm = planner()
        assertTrue(open(vm) is PlannerWeekState.DecryptFailed)
        val next = MealPlanEvents.createPlanEvent(me, Schema.createEmptyMealPlan("2026-W30"))
        save(next)
        retry(vm)
        assertEquals(listOf(cod.content, cod.content), me.asked)
        me.locked.clear()
        retry(vm)
        assertEquals(listOf("Cod"), shown(vm))
        assertEquals("first the week on screen", cod.content, me.asked[2])
    }

    private suspend fun nextWeek(at: Long): NostrEvent {
        val empty = Schema.createEmptyMealPlan("2026-W30").json
        val dated = JsonObject(empty + ("createdAt" to JsonPrimitive(at)) + ("updatedAt" to JsonPrimitive(at)))
        return MealPlanEvents.createPlanEvent(me, Schema.MealPlan(dated)).also(::save)
    }

    @Test
    fun declinedAgain_afterTheSignerUnlockedAnother_stillStopsThere() = runBlocking {
        val cod = plan(1_760_000_000, me, "mon" to "Cod")
        save(cod)
        me.locked += cod.content
        val next = nextWeek(1_760_000_000)
        val vm = planner()
        open(vm)
        assertEquals("one declined, then one unlocked", listOf(cod.content, next.content), me.asked)
        nextWeek(1_760_000_100)
        retry(vm)
        assertEquals(listOf(cod.content, next.content, cod.content), me.asked)
    }

    @Test
    fun retry_asksAgainOnlyAboutTheWeekOnScreen() = runBlocking {
        val cod = plan(1_760_000_000, me, "mon" to "Cod")
        save(cod)
        val next = nextWeek(1_760_000_000)
        me.locked += next.content
        val vm = planner()
        open(vm)
        val asked = me.asked.count { it == next.content }
        assertEquals(1, asked)
        retry(vm)
        assertEquals(asked, me.asked.count { it == next.content })
    }

    // ---- an unsaved edit, and a newer version --------------------------------

    private suspend fun awaitNewer(vm: PlannerViewModel): PlannerViewModel.NewerVersion {
        withTimeout(10_000) { vm.newerVersions.first { v -> v[week]?.let { it.plan != null || it.locked } == true } }
        awaitLoad(vm)
        return vm.newerVersions.value[week]!!
    }

    /** "Soup" was added to "Cod" but not saved, and a refresh finds "Pizza". */
    private suspend fun unsavedThenNewer(lock: Boolean = false): PlannerViewModel {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        me.deniesSaves = true
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        me.deniesSaves = false
        val newer = plan(1_760_000_100, me, "mon" to "Pizza")
        if (lock) me.locked += newer.content
        save(newer)
        vm.refresh()
        val found = awaitNewer(vm)
        assertEquals(lock, found.locked)
        assertEquals(if (lock) emptyList<String>() else listOf("Pizza"), dinners(found.plan))
        assertEquals("the cook's version stays", listOf("Cod", "Soup"), shown(vm))
        return vm
    }

    @Test
    fun unsavedEdit_andANewerVersion_nothingIsSavedUntilTheCookChooses() = runBlocking {
        val vm = unsavedThenNewer()
        assertFalse(add(vm, "wed", "Tacos"))
        saveNow(vm)
        vm.deleteWeek(week)
        // Leaving and coming back isn't a choice.
        vm.bind(repo, { true }, signedIn.pubkeyHex, visit = "again")
        vm.load()
        awaitNewer(vm)
        delay(PlannerViewModel.SAVE_DEBOUNCE_MS + 300)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertEquals(listOf("Pizza"), saved())
    }

    @Test
    fun unsavedEdit_andANewerVersion_keepMine() = runBlocking {
        val vm = unsavedThenNewer()
        vm.keepMine(week)
        withTimeout(5_000) { while (saved() != listOf("Cod", "Soup")) delay(50) }
        assertTrue(vm.newerVersions.value.isEmpty())
        assertTrue(add(vm, "wed", "Tacos"))
        saveNow(vm)
        assertEquals(listOf("Cod", "Soup", "Tacos"), saved())
    }

    @Test
    fun unsavedEdit_andANewerVersion_useTheNewerOne() = runBlocking {
        val vm = unsavedThenNewer()
        setAll(Mode.DOWN) // it's already here, so this works offline
        vm.useNewer(week)
        withTimeout(10_000) { vm.weeks.first { dinners(PlannerLogic.planOf(it[week])) == listOf("Pizza") } }
        assertFalse(vm.isDirty(week))
        assertTrue(vm.newerVersions.value.isEmpty())
        assertEquals(listOf("Pizza"), saved())
    }

    @Test
    fun evenNewerVersionBeforeTheChoiceIsSaved_asksAgain() = runBlocking {
        val vm = unsavedThenNewer()
        save(plan(1_760_000_200, me, "mon" to "Curry"))
        repo.fetchMealPlans(listOf(week)) // it has arrived, but isn't on screen
        vm.keepMine(week)
        withTimeout(10_000) { vm.newerVersions.first { dinners(it[week]?.plan) == listOf("Curry") } }
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertEquals(listOf("Curry"), saved())
    }

    @Test
    fun evenNewerVersionWhileTheSignerAsks_asksAgain() = runBlocking {
        val vm = unsavedThenNewer()
        val approve = CompletableDeferred<Unit>()
        me.encrypting = CompletableDeferred()
        me.slow = approve
        vm.keepMine(week)
        withTimeout(5_000) { me.encrypting.await() }
        me.slow = null
        save(plan(1_760_000_200, me, "mon" to "Curry"))
        repo.fetchMealPlans(listOf(week))
        approve.complete(Unit)
        withTimeout(10_000) { vm.newerVersions.first { dinners(it[week]?.plan) == listOf("Curry") } }
        assertEquals(listOf("Curry"), saved())
    }

    /** "Soup" was added, and a save was refused because "Pizza" has arrived. */
    private suspend fun saveRefused(whileReloading: () -> Unit): PlannerViewModel {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        assertTrue(add(vm, "tue", "Soup"))
        save(plan(1_760_000_100, me, "mon" to "Pizza"))
        repo.fetchMealPlans(listOf(week)) // it has arrived, but isn't on screen
        whileReloading()
        saveNow(vm)
        return vm
    }

    @Test
    fun saveRefused_andTheNewerVersionDoesNotLoad_retryLoadsItThenAsks() = runBlocking {
        val unlocked = CompletableDeferred<Unit>()
        val vm = saveRefused { me.slowUnlock = unlocked } // the signer never answers
        vm.refreshHoldMs = 200
        vm.retry()
        withTimeout(5_000) { vm.refreshingWeeks.first { week in it } }
        withTimeout(5_000) { vm.refreshingWeeks.first { week !in it } }
        val newer = vm.newerVersions.value[week]!!
        assertFalse(newer.loaded)
        assertFalse(newer.canKeepMine)
        // Nothing to choose between yet.
        vm.keepMine(week)
        vm.useNewer(week)
        assertFalse(add(vm, "wed", "Tacos"))
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertEquals(listOf("Pizza"), saved())

        me.slowUnlock = null
        vm.retry()
        assertEquals(listOf("Pizza"), dinners(awaitNewer(vm).plan))
        assertTrue(vm.newerVersions.value[week]!!.canKeepMine)
        assertEquals(listOf("Pizza"), saved())
    }

    @Test
    fun saveRefused_relaysGoQuiet_theNewerVersionIsStillShown() = runBlocking {
        val vm = saveRefused { setAll(Mode.SILENT) } // it's already here
        assertEquals(listOf("Pizza"), dinners(awaitNewer(vm).plan))
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertEquals(listOf("Pizza"), saved())
    }

    @Test
    fun newerVersionFromANewerApp_canOnlyBeSeenOrUsed() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        me.deniesSaves = true
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        me.deniesSaves = false
        save(plan(1_760_000_100, me, "mon" to "Pizza", newerApp = true))
        vm.refresh()
        val newer = awaitNewer(vm)
        assertEquals(listOf("Pizza"), dinners(newer.plan))
        assertFalse(newer.canKeepMine)
        vm.keepMine(week)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        vm.useNewer(week)
        withTimeout(10_000) { vm.weeks.first { dinners(PlannerLogic.planOf(it[week])) == listOf("Pizza") } }
        assertTrue((vm.weeks.value[week] as PlannerWeekState.Loaded).readOnly)
    }

    @Test
    fun unsavedEdit_andANewerLockedVersion_retryUnlocksItThenAsks() = runBlocking {
        val vm = unsavedThenNewer(lock = true)
        vm.keepMine(week) // not offered, and refused
        assertFalse(add(vm, "wed", "Tacos"))
        saveNow(vm)
        delay(300)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertEquals(listOf("Pizza"), saved())
        me.locked.clear()
        vm.refresh() // only Retry asks the signer again
        delay(1_000)
        awaitLoad(vm)
        assertTrue(vm.newerVersions.value[week]!!.locked)
        vm.retry()
        withTimeout(10_000) { vm.newerVersions.first { dinners(it[week]?.plan) == listOf("Pizza") } }
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertEquals(listOf("Pizza"), saved())
    }

    @Test
    fun leavingWithAnUnsavedEdit_keepsIt_andLoadsTheRestAgain() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        me.deniesSaves = true
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        me.deniesSaves = false
        vm.bind(repo, { true }, signedIn.pubkeyHex, visit = "again")
        assertEquals(setOf(week), vm.weeks.value.keys)
        assertEquals(week, vm.currentWeekId.value)
        vm.load()
        withTimeout(10_000) { while (saved() != listOf("Cod", "Soup")) delay(50) }
        assertTrue(vm.newerVersions.value.isEmpty())
    }

    @Test
    fun saveFinishesDuringARefresh_theSaveIsKept() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        val approve = CompletableDeferred<Unit>()
        me.encrypting = CompletableDeferred()
        me.slow = approve
        assertTrue(add(vm, "tue", "Soup"))
        val saving = async(Dispatchers.Default) { vm.saveNow() }
        withTimeout(5_000) { me.encrypting.await() }
        val unlocked = slowRefresh(vm) // it read the week before the save
        approve.complete(Unit)
        saving.await()
        unlocked.complete(Unit)
        awaitLoad(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertTrue(vm.newerVersions.value.isEmpty())
        assertEquals(listOf("Cod", "Soup"), saved())
    }

    @Test
    fun switchAccountsAndBack_theWeekIsStillThere() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        signedIn = someoneElse
        bind(vm)
        open(vm)
        signedIn = me
        bind(vm)
        open(vm)
        assertEquals(listOf("Cod"), shown(vm))
    }

    // ---- copies saved on the phone ------------------------------------------

    @Test
    fun phoneCopy_offline_staysVisibleAndEditable() = runBlocking {
        onPhone += plan(1_760_000_000, me, "mon" to "Cod")
        setAll(Mode.DOWN)
        val vm = planner()
        open(vm)
        assertEquals(listOf("Cod"), shown(vm))
        assertTrue("says it may be out of date", week in vm.staleWeeks.value)
        assertTrue(add(vm, "tue", "Soup"))
        assertEquals(listOf("Cod", "Soup"), shown(vm))
    }

    @Test
    fun phoneCopyNewerThanRelays_wins() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        onPhone += plan(1_760_000_100, me, "mon" to "Cod", "tue" to "Soup")
        val vm = planner()
        open(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertTrue(add(vm, "wed", "Tacos"))
        saveNow(vm)
        assertEquals(listOf("Cod", "Soup", "Tacos"), saved())
    }

    @Test
    fun relayCopyNewerThanThePhone_wins() = runBlocking {
        onPhone += plan(1_760_000_000, me, "mon" to "Cod")
        save(plan(1_760_000_100, me, "mon" to "Cod", "tue" to "Soup"))
        val vm = planner()
        open(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
    }

    @Test
    fun newestOnThePhoneIsLocked_theWeekIsLocked() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val newest = plan(1_760_000_100, me, "mon" to "Cod", "tue" to "Soup")
        onPhone += newest
        me.locked += newest.content
        val vm = planner()
        assertTrue(open(vm) is PlannerWeekState.DecryptFailed)
        assertFalse(add(vm, "wed", "Tacos"))
    }

    @Test
    fun newestOnARelayIsLocked_theWeekIsLocked() = runBlocking {
        onPhone += plan(1_760_000_000, me, "mon" to "Cod")
        val newest = plan(1_760_000_100, me, "mon" to "Cod", "tue" to "Soup")
        save(newest)
        me.locked += newest.content
        val vm = planner()
        assertTrue(open(vm) is PlannerWeekState.DecryptFailed)
        assertFalse(add(vm, "wed", "Tacos"))
        assertEquals(listOf("Cod", "Soup"), saved())
    }

    // ---- saving -------------------------------------------------------------

    @Test
    fun editDuringASlowSave_isKeptAndSaved() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        val approve = CompletableDeferred<Unit>()
        me.encrypting = CompletableDeferred()
        me.slow = approve
        assertTrue(add(vm, "tue", "Soup"))
        val firstSave = async(Dispatchers.Default) { vm.saveNow() }
        withTimeout(5_000) { me.encrypting.await() }

        assertTrue(add(vm, "wed", "Tacos"))
        delay(PlannerViewModel.SAVE_DEBOUNCE_MS + 300) // its own save comes due while the first still waits
        approve.complete(Unit)
        firstSave.await()

        assertEquals(listOf("Cod", "Soup", "Tacos"), shown(vm))
        withTimeoutOrNull(5_000) { while (saved().size < 3) delay(50) }
        assertEquals(listOf("Cod", "Soup", "Tacos"), saved())
        assertEquals(listOf("Cod", "Soup", "Tacos"), shown(vm))
    }

    @Test
    fun saveRefusedBySigner_theEditIsNotLostByARefresh() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        me.deniesSaves = true
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        refresh(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        me.deniesSaves = false
        refresh(vm)
        withTimeout(5_000) { while (saved() != listOf("Cod", "Soup")) delay(50) }
    }

    @Test
    fun accountSwitchDuringASave_nothingCrossesOver() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        save(plan(1_760_000_000, someoneElse, "mon" to "Pizza"))
        val vm = planner()
        open(vm)
        val approve = CompletableDeferred<Unit>()
        me.encrypting = CompletableDeferred()
        me.slow = approve
        assertTrue(add(vm, "tue", "Soup"))
        val saving = async(Dispatchers.Default) { vm.saveNow() }
        withTimeout(5_000) { me.encrypting.await() }

        signedIn = someoneElse
        bind(vm)
        open(vm)
        assertEquals(listOf("Pizza"), shown(vm))
        // The last account's signer is still waiting, and mustn't hold this one up.
        assertTrue(add(vm, "wed", "Tacos"))
        withTimeout(5_000) { saveNow(vm) }
        approve.complete(Unit)
        saving.await()
        assertEquals(listOf("Pizza", "Tacos"), shown(vm))
        assertEquals(listOf("Pizza", "Tacos"), saved(someoneElse))
        assertEquals(listOf("Cod"), saved(me))
        // The old save finishing must not upset the new account's "Saving" state.
        assertTrue(add(vm, "thu", "Curry"))
        saveNow(vm)
        assertFalse(vm.saving.value)
    }

    @Test
    fun accountSwitchBeforeTheScreenCatchesUp_theOldPlanIsNotSavedAsTheNewAccount() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        save(plan(1_760_000_000, someoneElse, "mon" to "Pizza"))
        val vm = planner()
        open(vm)
        assertTrue(add(vm, "tue", "Soup"))
        signedIn = someoneElse // bind() hasn't run yet, and the save comes due
        someoneElse.encrypting = CompletableDeferred()
        saveNow(vm)
        assertFalse("the new account was asked to sign it", someoneElse.encrypting.isCompleted)
        assertEquals(listOf("Pizza"), saved(someoneElse))
    }

    // ---- changes made offline ------------------------------------------------

    /** Seth's steps: a meal added in airplane mode, and another day's saved somewhere else meanwhile. */
    @Test
    fun offlineMeal_thenAnotherDaySavedElsewhere_aRefreshKeepsBoth() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        goOffline()
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        save(plan(System.currentTimeMillis() / 1000 + 60, me, "mon" to "Cod", "thu" to "Pizza"))
        goOnline()
        refresh(vm)
        withTimeoutOrNull(5_000) { while (saved().size < 3) delay(50) }
        assertEquals("on screen", listOf("Cod", "Soup", "Pizza"), shown(vm))
        assertEquals("on relays", listOf("Cod", "Soup", "Pizza"), saved())
    }

    /** The other order: the offline change is the later one. */
    @Test
    fun offlineMeal_laterThanAnotherDaySavedElsewhere_aSaveKeepsBoth() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        goOffline()
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        save(plan(1_760_000_100, me, "mon" to "Cod", "thu" to "Pizza"))
        goOnline()
        refresh(vm)
        assertTrue(add(vm, "wed", "Tacos"))
        saveNow(vm)
        withTimeoutOrNull(5_000) { while (saved().size < 4) delay(50) }
        assertEquals("on screen", listOf("Cod", "Soup", "Tacos", "Pizza"), shown(vm))
        assertEquals("on relays", listOf("Cod", "Soup", "Tacos", "Pizza"), saved())
    }

    @Test
    fun everyRelayRefusesASave_theMealIsNotCountedAsSaved() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        refuseEvents += urls
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertTrue("not saved", vm.isDirty(week))
        refuseEvents.clear()
        save(plan(System.currentTimeMillis() / 1000 + 60, me, "mon" to "Cod", "thu" to "Pizza"))
        refresh(vm)
        withTimeoutOrNull(5_000) { while (saved().size < 3) delay(50) }
        assertEquals("on screen", listOf("Cod", "Soup", "Pizza"), shown(vm))
        assertEquals("on relays", listOf("Cod", "Soup", "Pizza"), saved())
    }
}
