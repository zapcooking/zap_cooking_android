package cooking.zap.app.viewmodel

import cooking.zap.app.mealplan.MealPlanEvents
import cooking.zap.app.mealplan.MealPlanGeneration
import cooking.zap.app.mealplan.PlannerLogic
import cooking.zap.app.mealplan.PlannerMutations
import cooking.zap.app.mealplan.PlannerWeekState
import cooking.zap.app.mealplan.Schema
import cooking.zap.app.mealplan.Week
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.relay.DropsThenWantsLogin
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.OwnRecordRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.relayListsFor
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.mealplan.PlanCombine
import cooking.zap.app.repo.ListVersion
import cooking.zap.app.repo.PlannerRepository
import cooking.zap.app.repo.PlannerRepository.NotSaved
import cooking.zap.app.repo.UnsentGroceryStore
import cooking.zap.app.repo.UnsentPlan
import cooking.zap.app.repo.UnsentPlans
import cooking.zap.app.repo.deletedEventsForTest
import cooking.zap.app.repo.savedAsDeleted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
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
    private val ownWork = OwnWork(this)
    private val week = "2026-W29"
    private val dTag = "mealplan-$week"

    private enum class Mode { ANSWERS, SILENT, REFUSES, DOWN }

    private val urls = RelayConfig.DEFAULTS.map { it.url }
    private val modes = ConcurrentHashMap<String, Mode>()
    /** Per relay, the newest event for each author and d-tag. */
    private val stored = ConcurrentHashMap<String, HashMap<String, JsonObject>>()
    private val server = MockWebServer()
    private lateinit var client: OkHttpClient
    private lateinit var pool: RelayPool
    private val viewModels = mutableListOf<PlannerViewModel>()

    /** A signer that can be slow, or say no. */
    /** One that waits for something that never comes would stop the whole run. */
    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    private class TestSigner(private val inner: NostrSigner) : NostrSigner by inner {
        // Each is read before the test hears that the signer was asked: the test may then set the next one.
        @Volatile var slow: CompletableDeferred<Unit>? = null
        @Volatile var encrypting = CompletableDeferred<Unit>()
        @Volatile var deniesSaves = false
        /** How many times it was asked to approve a save. */
        val approvals = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var slowUnlock: CompletableDeferred<Unit>? = null
        @Volatile var unlocking = CompletableDeferred<Unit>()
        /** What the cook declines to unlock. */
        val locked: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Everything it was asked to unlock. */
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()

        /** For the test itself: never slow or refused. */
        suspend fun readDirectly(ciphertext: String, peerPubkeyHex: String) = inner.nip44Decrypt(ciphertext, peerPubkeyHex)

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

    /** Deletions each relay holds. They leave the plans themselves alone, as a relay that missed one does. */
    private val deletions = HashMap<String, MutableList<JsonObject>>()

    /** The relay each event was sent to. */
    private val eventsOffered = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** The last event any of them was sent. */
    @Volatile private var lastOffered: JsonObject? = null
    /** What each relay was asked and sent, when, and how it was set to answer: shown when a test fails. */
    private val heard = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** These say they didn't take an event, though some still store it. */
    private val refuseEvents: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val storeAnyway: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** These take an event and never say so. */
    private val quietAboutSaves: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** While set, a load's answers wait here, holding what relays had when they were asked. */
    @Volatile private var lateAnswers: java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>? = null

    /** Relay lists, held by every relay that answers. */
    private val relayLists = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()

    @Volatile private var relayListsUnanswered = false

    /** Set when relays lose the connection at the next save. */
    @Volatile private var drops: DropsThenWantsLogin? = null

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
        stored[url]?.values.orEmpty().filter {
            (ds == null || it.tag("d") in ds) && (authors == null || it.author() in authors)
        }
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

    private suspend fun goOffline() {
        setAll(Mode.DOWN)
        turnedAway.clear()
        pool.reconnectAll()
        withTimeout(10_000) { pool.connectedCount.first { it == 0 } }
    }

    /** These three, however many others the app has connected to meanwhile. */
    private suspend fun allConnected() = withTimeout(10_000) { pool.connectedCount.first { urls.all(pool::isRelayConnected) } }

    private suspend fun goOnline() {
        setAll(Mode.ANSWERS)
        pool.reconnectAll()
        allConnected()
    }

    @Before
    fun up() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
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
                        heard += "${System.currentTimeMillis() % 100_000} $url ${modes[url]} ${text.take(60)}"
                        when (m[0].jsonPrimitive.content) {
                            "AUTH" -> webSocket.send("""["OK",${m[1].jsonObject["id"]},true,""]""")
                            "EVENT" -> {
                                val id = m[1].jsonObject["id"]!!.jsonPrimitive.content
                                if (drops?.hears(webSocket, url, id) == true) return
                                eventsOffered += url
                                lastOffered = m[1].jsonObject
                                val took = url !in refuseEvents
                                if (took || url in storeAnyway) store(url, m[1].jsonObject)
                                if (url !in quietAboutSaves) webSocket.send("""["OK",${m[1].jsonObject["id"]},$took,""]""")
                            }
                            "REQ" -> if (relayListsUnanswered && m[2].jsonObject["kinds"]?.jsonArray?.any { it.jsonPrimitive.int == 10002 } == true) {
                                Unit
                            } else when (modes[url] ?: Mode.ANSWERS) {
                                Mode.ANSWERS -> {
                                    val found = m.drop(2).flatMap { onRelay(url, it.jsonObject) }
                                    val answer = {
                                        found.forEach { webSocket.send("""["EVENT",${m[1]},$it]""") }
                                        webSocket.send("""["EOSE",${m[1]}]""")
                                    }
                                    val sub = m[1].jsonPrimitive.content
                                    val late = lateAnswers.takeIf { sub.startsWith("mealplan-") && !sub.startsWith("mealplan-check-") }
                                    if (late == null) answer() else late.add { answer() }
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
        ownWork.endThenResetMain()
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

    private lateinit var repo: PlannerRepository
    @Volatile private var storageFails = false

    /** Where the app's other screens put what they receive. */
    private lateinit var events: EventRepository

    private fun planner(deleted: DeletedEventsRepository = deletedEventsForTest()): PlannerViewModel {
        if (!::pool.isInitialized) connect()
        repo = plannerRepository(deleted)
        return ownWork.of(PlannerViewModel()).also { vm ->
            viewModels += vm
            bind(vm)
        }
    }

    /** What the phone keeps for each account. */
    private val phone = ConcurrentHashMap<String, String>()
    @Volatile private var phoneUnreadable = false
    /** Holds up reading what's kept for [me]. */
    @Volatile private var slowRead: java.util.concurrent.CountDownLatch? = null
    private val unsent = object : UnsentGroceryStore {
        override fun read(author: String): String? {
            if (phoneUnreadable) error("unreadable")
            val text = phone[author]
            slowRead?.takeIf { author == me.pubkeyHex }?.await(10, java.util.concurrent.TimeUnit.SECONDS)
            return text
        }
        override fun write(author: String, text: String?) {
            if (text == null) phone.remove(author) else phone[author] = text
        }
    }

    /** The app is closed and opened again. */
    private suspend fun reopen(old: PlannerViewModel, deleted: DeletedEventsRepository = deletedEventsForTest()): PlannerViewModel {
        delay(300) // what was just changed reaches the phone
        old.clear()
        return planner(deleted)
    }

    private fun plannerRepository(deleted: DeletedEventsRepository = deletedEventsForTest()) = PlannerRepository(
        pool, router(), EventRepository().also { it.deletedEventsRepo = deleted; events = it },
        readTimeouts = OwnRecordReader.Timeouts(connectMs = 1_000, silentMs = 1_500, slowGraceMs = 400, downGraceMs = 100),
        userPubkeyProvider = { signedIn.pubkeyHex },
        signerProvider = { signedIn },
        savedOnPhone = { author -> if (storageFails) error("storage") else onPhone.filter { it.pubkey == author } },
        unsentStore = unsent,
    ).also { it.confirmMs = 1_000 }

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

    /** That list could be anyone's, and its one relay says there is no plan. */
    @Test
    fun uncheckedRelayList_itsRelayCantSayTheWeekIsEmpty() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        relayListsKnown = relayListsFor(me.pubkeyHex, unchecked = "wss://bad.example.com")
        val vm = planner()
        setAll(Mode.SILENT)
        open(vm)
        assertCantTouch(vm)
        assertEquals(emptyList<String>(), saved(url = "wss://bad.example.com"))
    }

    /** The same relay also sent a blocked list that shuts out the genuine ones. */
    @Test
    fun uncheckedRelayList_whileTheCooksRelaysAreBlocked_theWeekIsNotEmpty() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        relayListsKnown = relayListsFor(me.pubkeyHex, unchecked = "wss://bad.example.com")
        connect()
        pool.updateBlockedUrls(OwnRecordRelays.BUILT_IN)
        val vm = planner()
        open(vm)
        assertCantTouch(vm)
        assertEquals(emptyList<String>(), saved(url = "wss://bad.example.com"))
    }

    @Test
    fun checkedRelayList_aNewCookCanStartAPlan() = runBlocking {
        relayListsKnown = relayListsFor(me.pubkeyHex)
        val vm = planner()
        assertTrue(open(vm) is PlannerWeekState.Empty)
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals(listOf("Soup"), saved())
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
        // Nobody can say whether there's a newer one, so this can't replace it.
        assertEquals(listOf("Cod"), saved())
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        setAll(Mode.ANSWERS)
        refresh(vm)
        awaitSaved("Cod", "Soup")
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
    fun refreshFindsASaveThatIsStillWaitingForItsAnswer_countsItAsSaved() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        quietAboutSaves += urls
        me.encrypting = CompletableDeferred()
        assertTrue(add(vm, "tue", "Soup"))
        val saving = async(Dispatchers.Default) { vm.saveNow() }
        withTimeout(10_000) { while (saved().size < 2) delay(50) }
        refresh(vm)
        saving.await()
        awaitClean(vm)
        assertTrue(vm.newerVersions.value.isEmpty())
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
        withTimeout(5_000) { vm.staleWeeks.first { week in it } } // a moment after the refresh lets go
        assertTrue(vm.refreshingWeeks.value.isEmpty())
        // The newer version has arrived, so this can't replace it.
        assertTrue(add(vm, "tue", "Soup"))
        me.encrypting = CompletableDeferred()
        val saving = launch(Dispatchers.Default) { vm.saveNow() }
        delay(500)
        assertFalse("the signer was asked for nothing", me.encrypting.isCompleted)
        assertEquals(listOf("Pizza"), saved())
        unlocked.complete(Unit)
        saving.join()
        awaitSaved("Pizza", "Soup")
        assertEquals(listOf("Pizza", "Soup"), shown(vm))
    }

    @Test
    fun deletedWhileARefreshIsSlow_theWeekDoesNotComeBack() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        vm.refreshHoldMs = 200
        val arrive = lateRefresh(vm)
        withTimeout(5_000) { vm.refreshingWeeks.first { it.isEmpty() } }
        vm.deleteWeek(week)
        withTimeout(5_000) { vm.weeks.first { it[week] is PlannerWeekState.Empty } }
        arrive()
        awaitLoad(vm)
        assertEquals("the deleted plan came back", emptyList<String>(), shown(vm))
        assertTrue(vm.weeks.value[week] is PlannerWeekState.Empty)
        assertFalse("says it may be out of date", week in vm.staleWeeks.value)
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals("the deleted plan was saved again", listOf("Soup"), saved())
    }

    /** A refresh whose answers are still on their way. Run what this returns to let them arrive. */
    private suspend fun lateRefresh(vm: PlannerViewModel): () -> Unit {
        val late = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
        lateAnswers = late
        vm.refresh()
        withTimeout(10_000) { while (late.size < urls.size) delay(10) }
        lateAnswers = null
        return { late.forEach { it() } }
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
        withTimeout(10_000) { vm.newerVersions.first { v -> v[week] != null } }
        awaitLoad(vm)
        return vm.newerVersions.value[week]!!
    }

    private suspend fun awaitSaved(vararg meals: String, signer: TestSigner = me) {
        withTimeoutOrNull(15_000) { while (saved(signer) != meals.toList()) delay(50) }
        val found = saved(signer)
        assertEquals(if (found == meals.toList()) "" else "on relays: ${state(viewModels.last())}", meals.toList(), found)
    }

    /** Everything that can hold up a save. */
    private fun state(vm: PlannerViewModel) = "why=${vm.unsaved.value[week]} saving=${week in vm.savingWeeks.value} " +
        "refreshing=${week in vm.refreshingWeeks.value} asks=${week in vm.newerVersions.value} approvals=${me.approvals.get()} " +
        "unlocks=${me.asked.size} offered=$eventsOffered connected=${urls.filter(pool::isRelayConnected)} " +
        "dirty=${vm.isDirty(week)} now=${System.currentTimeMillis() % 100_000}\n" + heard.toList().takeLast(60).joinToString("\n")

    private suspend fun awaitClean(vm: PlannerViewModel) {
        withTimeoutOrNull(10_000) { while (vm.isDirty(week) || week in vm.savingWeeks.value) delay(20) }
        assertFalse(if (vm.isDirty(week)) "still unsaved: ${state(vm)}" else "", vm.isDirty(week))
        assertEquals(null, vm.unsaved.value[week])
    }

    /**
     * Relays connecting makes the app send what's unsaved again, 1.5 seconds later. If they
     * already hold it, that finds it there and clears [PlannerViewModel.unsaved], which a slow
     * machine can miss. After this, only the test's own saves are left.
     */
    private suspend fun afterTheFirstResend() = delay(2_500)

    private suspend fun awaitWhy(vm: PlannerViewModel, why: NotSaved) {
        withTimeoutOrNull(10_000) { vm.unsaved.first { it[week] == why } }
        assertEquals(why, vm.unsaved.value[week])
        assertTrue(vm.isDirty(week))
    }

    private val mondayDinner = listOf(PlanCombine.Spot("mon", "dinner"))
    private val tuesdayDinner = listOf(PlanCombine.Spot("tue", "dinner"))

    /**
     * "Cod" became "Soup" here, with "Salad" on Tuesday, but none of it was saved. A refresh
     * finds that it became "Pizza" somewhere else, with "Ramen" on Thursday.
     */
    private suspend fun unsavedThenNewer(lock: Boolean = false): PlannerViewModel {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        me.deniesSaves = true
        assertTrue(add(vm, "mon", "Soup"))
        assertTrue(add(vm, "tue", "Salad"))
        saveNow(vm)
        assertEquals(NotSaved.REFUSED, vm.unsaved.value[week])
        me.deniesSaves = false
        val newer = plan(1_760_000_100, me, "mon" to "Pizza", "thu" to "Ramen")
        if (lock) me.locked += newer.content
        save(newer)
        vm.refresh()
        val found = awaitNewer(vm)
        assertEquals(lock, found.locked)
        assertEquals("the cook's version stays", listOf("Soup", "Salad"), shown(vm))
        if (!lock) assertChoice(found)
        return vm
    }

    private fun assertChoice(found: PlannerViewModel.NewerVersion) {
        assertEquals(mondayDinner, found.conflicts)
        assertEquals(listOf("Soup", "Salad", "Ramen"), dinners(found.mine))
        assertEquals(listOf("Pizza", "Salad", "Ramen"), dinners(found.other))
    }

    @Test
    fun sameMealChangedElsewhere_nothingIsSavedUntilTheCookChooses() = runBlocking {
        val vm = unsavedThenNewer()
        assertFalse(add(vm, "wed", "Tacos"))
        saveNow(vm)
        vm.deleteWeek(week)
        // Leaving and coming back isn't a choice.
        vm.bind(repo, { true }, signedIn.pubkeyHex, visit = "again")
        vm.load()
        awaitNewer(vm)
        delay(PlannerViewModel.SAVE_DEBOUNCE_MS + 300)
        assertEquals(listOf("Soup", "Salad"), shown(vm))
        assertEquals(listOf("Pizza", "Ramen"), saved())
    }

    @Test
    fun sameMealChangedElsewhere_keepMine_keepsTheirOtherChanges() = runBlocking {
        val vm = unsavedThenNewer()
        vm.keepMine(week)
        awaitSaved("Soup", "Salad", "Ramen")
        awaitClean(vm)
        assertTrue(vm.newerVersions.value.isEmpty())
        assertEquals(listOf("Soup", "Salad", "Ramen"), shown(vm))
        assertTrue(add(vm, "wed", "Tacos"))
        saveNow(vm)
        assertEquals(listOf("Soup", "Salad", "Tacos", "Ramen"), saved())
    }

    @Test
    fun sameMealChangedElsewhere_useTheOther_keepsMyOtherChanges() = runBlocking {
        val vm = unsavedThenNewer()
        vm.useOther(week)
        awaitSaved("Pizza", "Salad", "Ramen")
        awaitClean(vm)
        assertEquals(listOf("Pizza", "Salad", "Ramen"), shown(vm))
    }

    @Test
    fun theChoiceSurvivesTheAppClosing() = runBlocking {
        val vm = reopen(unsavedThenNewer())
        open(vm)
        assertChoice(awaitNewer(vm))
        vm.keepMine(week)
        awaitSaved("Soup", "Salad", "Ramen")
    }

    @Test
    fun evenNewerVersionBeforeTheChoiceIsSaved_asksAgain() = runBlocking {
        val vm = unsavedThenNewer()
        save(plan(1_760_000_200, me, "mon" to "Curry", "thu" to "Ramen"))
        vm.keepMine(week)
        withTimeout(10_000) { vm.newerVersions.first { dinners(it[week]?.other) == listOf("Curry", "Salad", "Ramen") } }
        assertEquals(listOf("Curry", "Ramen"), saved())
    }

    @Test
    fun changedElsewhereWhileTheSignerAsks_bothAreKept() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        val newer = plan(1_760_000_100, me, "mon" to "Cod", "thu" to "Pizza") // before the signer is made to wait
        val approve = CompletableDeferred<Unit>()
        me.encrypting = CompletableDeferred()
        me.slow = approve
        assertTrue(add(vm, "tue", "Soup"))
        val saving = async(Dispatchers.Default) { vm.saveNow() }
        withTimeout(5_000) { me.encrypting.await() }
        save(newer)
        approve.complete(Unit)
        saving.await()
        assertEquals(listOf("Cod", "Soup", "Pizza"), saved())
        assertEquals(listOf("Cod", "Soup", "Pizza"), shown(vm))
        assertTrue("no note about signing again is left", vm.signingAgain.value.isEmpty())
        awaitClean(vm)
    }

    @Test
    fun evenNewerVersionWhileTheSignerAsks_asksAgain() = runBlocking {
        val curry = plan(1_760_000_200, me, "mon" to "Curry", "thu" to "Ramen") // before the signer is made to wait
        val vm = unsavedThenNewer()
        val approve = CompletableDeferred<Unit>()
        me.encrypting = CompletableDeferred()
        me.slow = approve
        vm.keepMine(week)
        withTimeout(5_000) { me.encrypting.await() }
        save(curry)
        approve.complete(Unit)
        withTimeout(10_000) { vm.newerVersions.first { dinners(it[week]?.other) == listOf("Curry", "Salad", "Ramen") } }
        assertEquals("what was signed must not go out", listOf("Curry", "Ramen"), saved())
    }

    @Test
    fun relaysGoQuiet_theChoiceIsStillThere() = runBlocking {
        val vm = unsavedThenNewer()
        setAll(Mode.SILENT)
        refresh(vm)
        assertChoice(awaitNewer(vm))
        assertEquals(listOf("Soup", "Salad"), shown(vm))
        vm.keepMine(week)
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        assertEquals(listOf("Pizza", "Ramen"), saved())
        setAll(Mode.ANSWERS)
        vm.retrySave(week)
        awaitSaved("Soup", "Salad", "Ramen")
    }

    /** A version unlocked before isn't unlocked again. Saving is another matter: the signer is asked every time. */
    @Test
    fun everySaveNeedsTheSigner_evenOnAVersionItAlreadyUnlocked() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        refresh(vm)
        assertEquals("unlocked once", 1, me.asked.size)
        for ((day, meal) in listOf("tue" to "Soup", "wed" to "Tacos")) {
            val before = saved()
            me.deniesSaves = true
            assertTrue(add(vm, day, meal))
            saveNow(vm)
            awaitWhy(vm, NotSaved.REFUSED)
            refresh(vm)
            assertEquals("saved without the signer", before, saved())
            me.deniesSaves = false
            me.encrypting = CompletableDeferred()
            vm.retrySave(week)
            awaitSaved(*(before + meal).toTypedArray())
            assertTrue(me.encrypting.isCompleted)
        }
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
        assertEquals(listOf("Pizza"), dinners(newer.other))
        assertFalse(newer.canKeepMine)
        vm.keepMine(week)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        vm.useOther(week)
        withTimeout(10_000) { vm.weeks.first { dinners(PlannerLogic.planOf(it[week])) == listOf("Pizza") } }
        assertTrue((vm.weeks.value[week] as PlannerWeekState.Loaded).readOnly)
        refresh(vm)
        assertTrue((vm.weeks.value[week] as PlannerWeekState.Loaded).readOnly)
        assertEquals(listOf("Pizza"), saved())
    }

    @Test
    fun unsavedEdit_andANewerLockedVersion_retryUnlocksItThenAsks() = runBlocking {
        val vm = unsavedThenNewer(lock = true)
        vm.keepMine(week) // not offered, and refused
        vm.useOther(week)
        assertFalse(add(vm, "wed", "Tacos"))
        saveNow(vm)
        delay(300)
        assertEquals(listOf("Soup", "Salad"), shown(vm))
        assertEquals(listOf("Pizza", "Ramen"), saved())
        me.locked.clear()
        vm.refresh() // only Retry asks the signer again
        delay(1_000)
        awaitLoad(vm)
        assertTrue(vm.newerVersions.value[week]!!.locked)
        vm.retry()
        withTimeout(10_000) { vm.newerVersions.first { it[week]?.locked == false } }
        assertChoice(vm.newerVersions.value[week]!!)
        assertEquals(listOf("Pizza", "Ramen"), saved())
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
        val arrive = lateRefresh(vm) // it read the week before the save
        approve.complete(Unit)
        saving.await()
        arrive()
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

    /** A week open on this phone, which then loses its connection. */
    private suspend fun openThenOffline(vararg meals: Pair<String, String> = arrayOf("mon" to "Cod")): PlannerViewModel {
        save(plan(1_760_000_000, me, *meals))
        val vm = planner()
        open(vm)
        goOffline()
        return vm
    }

    private fun later() = System.currentTimeMillis() / 1000 + 60

    @Test
    fun backOnline_bothAreKept_withoutARefresh() = runBlocking {
        val vm = openThenOffline()
        vm.resendMs = emptyList() // reconnecting has to be enough
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        save(plan(later(), me, "mon" to "Cod", "thu" to "Pizza"))
        goOnline()
        awaitSaved("Cod", "Soup", "Pizza")
        awaitClean(vm)
        assertEquals(listOf("Cod", "Soup", "Pizza"), shown(vm))
    }

    @Test
    fun relaysAreBack_retryLoadsWithoutWaitingToReconnect() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        setAll(Mode.DOWN)
        val vm = planner()
        open(vm)
        assertCantTouch(vm)
        backJustAfterATry()
        retry(vm)
        assertEquals(listOf("Cod"), shown(vm))
    }

    @Test
    fun relaysAreBack_retrySavesWithoutWaitingToReconnect() = runBlocking {
        val vm = openThenOffline()
        vm.resendMs = emptyList()
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        backJustAfterATry()
        vm.retrySave(week)
        withTimeoutOrNull(4_000) { while (vm.isDirty(week)) delay(20) }
        assertFalse("still unsaved", vm.isDirty(week))
        assertEquals(listOf("Cod", "Soup"), saved())
    }

    @Test
    fun offlineRefresh_keepsTheMeal() = runBlocking {
        val vm = openThenOffline()
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        refresh(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        awaitWhy(vm, NotSaved.UNCONFIRMED)
    }

    @Test
    fun appClosedOffline_theMealIsStillThere_andIsSentWithoutOpeningThePlanner() = runBlocking {
        val old = openThenOffline()
        assertTrue(add(old, "tue", "Soup"))
        // Closed straight away, before anything was tried.
        val vm = reopen(old)
        open(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertTrue(vm.isDirty(week))
        save(plan(later(), me, "mon" to "Cod", "thu" to "Pizza"))
        val again = reopen(vm) // nothing opens the planner this time
        goOnline()
        awaitSaved("Cod", "Soup", "Pizza")
        awaitClean(again)
        // And it's gone from the phone, so it can't come back.
        save(plan(later() + 100, me, "mon" to "Cod"))
        val last = reopen(again)
        open(last)
        assertEquals(listOf("Cod"), shown(last))
        assertFalse(last.isDirty(week))
    }

    @Test
    fun switchingAccounts_eachKeepsItsOwnUnsentChanges() = runBlocking {
        save(plan(1_760_000_000, someoneElse, "mon" to "Pasta"))
        val vm = openThenOffline()
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        signedIn = someoneElse
        bind(vm)
        goOnline()
        open(vm)
        assertEquals(listOf("Pasta"), shown(vm))
        assertFalse(vm.isDirty(week))
        assertTrue(add(vm, "wed", "Tacos"))
        saveNow(vm)
        assertEquals(listOf("Pasta", "Tacos"), saved(someoneElse))
        assertEquals("sent by the wrong account, or lost", listOf("Cod"), saved())
        signedIn = me
        bind(vm)
        awaitSaved("Cod", "Soup")
        assertEquals(listOf("Pasta", "Tacos"), saved(someoneElse))
    }

    @Test
    fun switchingAccountsWhileThePhoneIsRead_theirChangesDoNotMix() = runBlocking {
        save(plan(1_760_000_000, someoneElse, "mon" to "Pasta"))
        val old = openThenOffline()
        assertTrue(add(old, "tue", "Soup"))
        val reading = java.util.concurrent.CountDownLatch(1)
        delay(300) // it has reached the phone
        old.clear()
        goOnline()
        slowRead = reading
        val vm = planner() // starts reading me's changes
        delay(300)
        signedIn = someoneElse
        bind(vm)
        reading.countDown()
        delay(1_000)
        open(vm)
        assertEquals(listOf("Pasta"), shown(vm))
        assertFalse(vm.isDirty(week))
        delay(1_000)
        assertEquals(listOf("Pasta"), saved(someoneElse))
        assertEquals(listOf("Cod"), saved())
    }

    @Test
    fun sameMealChangedOffline_asks_inBothOrders() = runBlocking {
        for (at in listOf(1_760_000_100L, later())) {
            stored.clear(); phone.clear()
            val vm = openThenOffline()
            assertTrue(add(vm, "mon", "Soup"))
            assertTrue(add(vm, "tue", "Salad"))
            saveNow(vm)
            save(plan(at, me, "mon" to "Pizza", "thu" to "Ramen"))
            goOnline()
            assertChoice(awaitNewer(vm))
            assertEquals(listOf("Pizza", "Ramen"), saved())
            vm.keepMine(week)
            awaitSaved("Soup", "Salad", "Ramen")
            vm.clear()
        }
    }

    @Test
    fun mealClearedOffline_staysCleared_andOthersAreKept() = runBlocking {
        val vm = openThenOffline("mon" to "Cod", "tue" to "Soup")
        assertTrue(vm.clearSlot(week, "mon", "dinner"))
        assertTrue(vm.setWeekNotes(week, "Guests"))
        saveNow(vm)
        save(plan(later(), me, "mon" to "Cod", "tue" to "Soup", "thu" to "Pizza"))
        goOnline()
        awaitSaved("Soup", "Pizza")
        awaitClean(vm)
        assertEquals("Guests", PlannerLogic.planOf(vm.weeks.value[week])!!.notes)
    }

    @Test
    fun everyRelayRefuses_saysSo_andRetrySends() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        refuseEvents += urls
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        refuseEvents.clear()
        vm.retrySave(week)
        awaitSaved("Cod", "Soup")
        awaitClean(vm)
    }

    @Test
    fun oneRelayTakesIt_isSaved() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        refuseEvents += urls.drop(1)
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        awaitClean(vm)
        assertEquals(listOf("Cod", "Soup"), saved())
    }

    /** The pool sends it again on the next connection. A relay that wants a login first hasn't said no yet. */
    @Test
    fun connectionLostDuringASave_andALoginWantedAfterIt_itIsSaved() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        repo.confirmMs = 15_000
        pool.setPinnedRelays(urls.toSet())
        pool.setAuthSigner { relay, challenge ->
            me.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        val relays = DropsThenWantsLogin().also { drops = it }
        me.approvals.set(0)
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals(null, vm.unsaved.value[week])
        assertFalse(vm.isDirty(week))
        assertEquals(1, me.approvals.get())
        withTimeout(10_000) { while (relays.heard(urls) != listOf(3, 3, 3)) delay(20) }
        assertEquals(listOf("Cod", "Soup"), saved())
    }

    /** A save the app gave up on can still reach a relay later. */
    @Test
    fun anOlderVersionThatArrivesLate_changesNothingHere() = runBlocking {
        for (madeHere in listOf(false, true)) {
            synchronized(stored) { stored.clear() }
            phone.clear()
            save(plan(1_760_000_000, me, "mon" to "Cod"))
            val vm = planner()
            open(vm)
            if (madeHere) {
                assertTrue(add(vm, "thu", "Pizza"))
                saveNow(vm)
                awaitClean(vm)
            } else {
                save(plan(1_760_000_100, me, "mon" to "Cod", "thu" to "Pizza"))
                refresh(vm)
            }
            assertEquals(listOf("Cod", "Pizza"), shown(vm))
            // On relays that never had the newer one.
            synchronized(stored) { stored.clear() }
            save(plan(1_760_000_050, me, "mon" to "Cod", "tue" to "Soup"))
            refresh(vm)
            assertEquals("made here: $madeHere", listOf("Cod", "Pizza"), shown(vm))
            assertTrue(add(vm, "fri", "Tacos"))
            saveNow(vm)
            awaitClean(vm)
            assertEquals("made here: $madeHere", listOf("Cod", "Pizza", "Tacos"), saved())
            vm.clear()
        }
    }

    @Test
    fun relaysTakeItButNeverSaySo_itIsFoundThere_andNotSignedAgain() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        afterTheFirstResend()
        quietAboutSaves += urls
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        assertEquals(listOf("Cod", "Soup"), saved())
        me.encrypting = CompletableDeferred()
        val reopened = reopen(vm)
        awaitClean(reopened)
        assertFalse("signed the same thing again", me.encrypting.isCompleted)
        open(reopened)
        assertEquals(listOf("Cod", "Soup"), shown(reopened))
    }

    @Test
    fun anUnconfirmedSaveWasEditedElsewhere_thatEditIsKept_andTheSameMealIsAskedAbout() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        afterTheFirstResend()
        refuseEvents += urls
        storeAnyway += urls
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        assertTrue(add(vm, "tue", "Stew"))
        refuseEvents.clear()
        save(plan(later(), me, "mon" to "Cod", "tue" to "Soup", "thu" to "Pizza"))
        saveNow(vm)
        // Perhaps made from this phone's save, or perhaps somebody else wanted Soup too.
        assertEquals(tuesdayDinner, awaitNewer(vm).conflicts)
        vm.keepMine(week)
        awaitSaved("Cod", "Stew", "Pizza")
        awaitClean(vm)
    }

    /** "Cod" is on relays, and a save with "Soup" on Tuesday wasn't confirmed by any. Nothing is sent by itself. */
    private suspend fun soupUnconfirmed(vararg meals: Pair<String, String> = arrayOf("mon" to "Cod")): PlannerViewModel {
        save(plan(1_760_000_000, me, *meals))
        val vm = planner()
        open(vm)
        vm.resendMs = emptyList()
        afterTheFirstResend()
        refuseEvents += urls
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        return vm
    }

    @Test
    fun clearedAfterAnUnconfirmedSave_andTheSameMealAddedElsewhere_isNotRemovedWithoutAsking() = runBlocking {
        for (mine in listOf(true, false)) {
            stored.clear(); phone.clear(); refuseEvents.clear()
            val vm = soupUnconfirmed()
            assertTrue(vm.clearSlot(week, "tue", "dinner"))
            refuseEvents.clear()
            save(plan(later(), me, "mon" to "Cod", "tue" to "Soup"))
            saveNow(vm)
            val found = awaitNewer(vm)
            assertEquals(tuesdayDinner, found.conflicts)
            assertEquals(listOf("Cod"), dinners(found.mine))
            assertEquals(listOf("Cod", "Soup"), dinners(found.other))
            assertEquals(listOf("Cod", "Soup"), saved())
            if (mine) vm.keepMine(week) else vm.useOther(week)
            if (mine) awaitSaved("Cod") else awaitSaved("Cod", "Soup")
            awaitClean(vm)
            vm.clear()
        }
    }

    /** The other device's clock is behind this phone's, so its version can't have been made from the phone's save. */
    @Test
    fun clearedAfterAnUnconfirmedSave_andTheSameMealAddedElsewhereEarlier_staysWithoutAsking() = runBlocking {
        val vm = soupUnconfirmed()
        assertTrue(vm.clearSlot(week, "tue", "dinner"))
        refuseEvents.clear()
        save(plan(1_760_000_100, me, "mon" to "Cod", "tue" to "Soup"))
        saveNow(vm)
        awaitClean(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertEquals(listOf("Cod", "Soup"), saved())
        assertTrue(vm.newerVersions.value.isEmpty())
    }

    @Test
    fun changedElsewhereTwice_whileMySavesFail_theLastOfThoseIsKept() = runBlocking {
        for (friday in listOf(null, "Ramen")) {
            stored.clear(); phone.clear(); refuseEvents.clear()
            val at = if (friday == null) emptyArray<Pair<String, String>>() else arrayOf("fri" to friday)
            val vm = soupUnconfirmed("mon" to "Cod", *at)
            save(plan(1_760_000_100, me, "mon" to "Cod", "fri" to "Pizza"))
            saveNow(vm)
            assertEquals(listOf("Cod", "Soup", "Pizza"), shown(vm))
            awaitWhy(vm, NotSaved.UNCONFIRMED)
            refuseEvents.clear()
            save(plan(1_760_000_200, me, "mon" to "Cod", *at))
            saveNow(vm)
            awaitClean(vm)
            assertEquals(listOfNotNull("Cod", "Soup", friday), shown(vm))
            assertEquals(listOfNotNull("Cod", "Soup", friday), saved())
            vm.clear()
        }
    }

    /**
     * "Cod" became "Soup" here, in a save no relay confirmed. Somewhere else it became "Pizza",
     * with "Ramen" on Thursday, so the cook is asked. Also returns that save: it's the later of the two.
     */
    private suspend fun askedWithASaveOnItsWay(): Pair<PlannerViewModel, JsonObject> {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        vm.resendMs = emptyList()
        afterTheFirstResend()
        refuseEvents += urls
        assertTrue(add(vm, "mon", "Soup"))
        saveNow(vm)
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        val late = lastOffered!!
        refuseEvents.clear()
        save(plan(1_760_000_100, me, "mon" to "Pizza", "thu" to "Ramen"))
        saveNow(vm)
        assertEquals(mondayDinner, awaitNewer(vm).conflicts)
        return vm to late
    }

    private fun assertAsksSoupOrPizza(found: PlannerViewModel.NewerVersion) {
        assertEquals(mondayDinner, found.conflicts)
        assertEquals(listOf("Soup", "Ramen"), dinners(found.mine))
        assertEquals(listOf("Pizza", "Ramen"), dinners(found.other))
    }

    @Test
    fun myUnconfirmedSaveTurnsUpBeforeTheCookChooses_theChoiceAndTheirOtherMealsAreKept() = runBlocking {
        for (mine in listOf(true, false)) {
            stored.clear(); phone.clear(); refuseEvents.clear()
            val (vm, late) = askedWithASaveOnItsWay()
            store(urls[0], late)
            assertEquals(listOf("Soup"), saved())
            refresh(vm)
            assertEquals(listOf("Pizza", "Ramen"), dinners(awaitNewer(vm).other))
            if (mine) vm.keepMine(week) else vm.useOther(week)
            awaitSaved(if (mine) "Soup" else "Pizza", "Ramen")
            awaitClean(vm)
            assertEquals(listOf(if (mine) "Soup" else "Pizza", "Ramen"), shown(vm))
            vm.clear()
        }
    }

    @Test
    fun appClosedDuringAChoice_andMyUnconfirmedSaveTurnsUp_stillAsks() = runBlocking {
        for (mine in listOf(true, false)) {
            stored.clear(); phone.clear(); refuseEvents.clear()
            val (old, late) = askedWithASaveOnItsWay()
            store(urls[0], late)
            assertEquals(listOf("Soup"), saved())
            val vm = reopen(old)
            open(vm)
            assertAsksSoupOrPizza(awaitNewer(vm))
            refresh(vm)
            assertAsksSoupOrPizza(awaitNewer(vm))
            assertEquals("nothing is sent before the cook chooses", listOf("Soup"), saved())
            if (mine) vm.keepMine(week) else vm.useOther(week)
            awaitSaved(if (mine) "Soup" else "Pizza", "Ramen")
            awaitClean(vm)
            assertEquals(listOf(if (mine) "Soup" else "Pizza", "Ramen"), shown(vm))
            vm.clear()
        }
    }

    @Test
    fun appClosedTwiceDuringAChoice_stillAsks() = runBlocking {
        val (old, late) = askedWithASaveOnItsWay()
        val vm = reopen(old)
        open(vm)
        assertAsksSoupOrPizza(awaitNewer(vm))
        store(urls[0], late)
        refresh(vm)
        val again = reopen(vm)
        open(again)
        assertAsksSoupOrPizza(awaitNewer(again))
        again.useOther(week)
        awaitSaved("Pizza", "Ramen")
        awaitClean(again)
    }

    @Test
    fun onceTheCookHasChosen_aRestartDoesntAskAgain() = runBlocking {
        for (mine in listOf(true, false)) {
            stored.clear(); phone.clear(); refuseEvents.clear()
            val (old, late) = askedWithASaveOnItsWay()
            store(urls[0], late)
            // The choice isn't saved before the app closes.
            refuseEvents += urls
            if (mine) old.keepMine(week) else old.useOther(week)
            awaitWhy(old, NotSaved.UNCONFIRMED)
            delay(300) // it has reached the phone
            assertFalse("still on the phone", "askedAbout" in phone[me.pubkeyHex]!!)
            val vm = reopen(old)
            open(vm)
            assertTrue(vm.newerVersions.value.isEmpty())
            assertEquals(listOf(if (mine) "Soup" else "Pizza", "Ramen"), shown(vm))
            refuseEvents.clear()
            vm.retrySave(week)
            awaitSaved(if (mine) "Soup" else "Pizza", "Ramen")
            awaitClean(vm)
            assertTrue(vm.newerVersions.value.isEmpty())
            vm.clear()
        }
    }

    @Test
    fun appClosedDuringAChoice_andTheirVersionIsChangedAgain_asksAboutTheLatest() = runBlocking {
        val (old, _) = askedWithASaveOnItsWay()
        save(plan(later(), me, "mon" to "Stew", "fri" to "Pie"))
        val vm = reopen(old)
        open(vm)
        withTimeoutOrNull(5_000) { vm.newerVersions.first { dinners(it[week]?.other) == listOf("Stew", "Pie") } }
        val found = awaitNewer(vm)
        assertEquals(mondayDinner, found.conflicts)
        assertEquals(listOf("Soup", "Pie"), dinners(found.mine))
        assertEquals(listOf("Stew", "Pie"), dinners(found.other))
    }

    @Test
    fun appClosedDuringAChoice_andTheirVersionIsntFound_stillAsks() = runBlocking {
        val (old, _) = askedWithASaveOnItsWay()
        stored.clear()
        val vm = reopen(old)
        open(vm)
        refresh(vm)
        assertAsksSoupOrPizza(awaitNewer(vm))
        assertEquals(emptyList<String>(), saved())
    }

    @Test
    fun appClosedDuringAChoice_andThePhoneCouldNotBeRead_stillAsks() = runBlocking {
        for (mine in listOf(true, false)) {
            stored.clear(); phone.clear(); refuseEvents.clear()
            val (old, late) = askedWithASaveOnItsWay()
            delay(300) // it has reached the phone
            store(urls[0], late)
            phoneUnreadable = true
            val vm = reopen(old)
            open(vm)
            assertEquals(listOf("Soup"), shown(vm))
            assertTrue(add(vm, "wed", "Tacos"))
            phoneUnreadable = false
            refresh(vm)
            fun assertAsks(found: PlannerViewModel.NewerVersion) {
                assertEquals(mondayDinner, found.conflicts)
                assertEquals(listOf("Soup", "Tacos", "Ramen"), dinners(found.mine))
                assertEquals(listOf("Pizza", "Tacos", "Ramen"), dinners(found.other))
            }
            assertAsks(awaitNewer(vm))
            val again = reopen(vm)
            open(again)
            assertAsks(awaitNewer(again))
            if (mine) again.keepMine(week) else again.useOther(week)
            awaitSaved(if (mine) "Soup" else "Pizza", "Tacos", "Ramen")
            awaitClean(again)
            again.clear()
        }
    }

    /** Then the cook's version is what they started from, so it looks as if they had changed nothing. */
    @Test
    fun appClosedDuringAChoice_afterChangingAMealBack_andThePhoneCouldNotBeRead_stillAsks() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val old = planner()
        open(old)
        old.resendMs = emptyList()
        afterTheFirstResend()
        refuseEvents += urls
        assertTrue(add(old, "mon", "Soup"))
        saveNow(old)
        awaitWhy(old, NotSaved.UNCONFIRMED)
        assertTrue(add(old, "mon", "Cod"))
        refuseEvents.clear()
        save(plan(later(), me, "mon" to "Soup"))
        saveNow(old)
        assertEquals(mondayDinner, awaitNewer(old).conflicts)
        delay(300) // it has reached the phone
        phoneUnreadable = true
        val vm = reopen(old)
        open(vm)
        assertEquals(listOf("Soup"), shown(vm))
        assertTrue(add(vm, "wed", "Tacos"))
        phoneUnreadable = false
        refresh(vm)
        val found = awaitNewer(vm)
        assertEquals(mondayDinner, found.conflicts)
        assertEquals(setOf(listOf("Soup", "Tacos"), listOf("Cod", "Tacos")), setOf(dinners(found.mine), dinners(found.other)))
        if (dinners(found.mine).first() == "Cod") vm.keepMine(week) else vm.useOther(week)
        awaitSaved("Cod", "Tacos")
        awaitClean(vm)
    }

    @Test
    fun choiceMadeOfflineAfterARestart_isSavedOnline_andTheWeekIsntLoadedAgainAfterThat() = runBlocking {
        val (old, _) = askedWithASaveOnItsWay()
        goOffline()
        val vm = reopen(old)
        open(vm)
        assertAsksSoupOrPizza(awaitNewer(vm))
        // The load is over, without an answer. Otherwise it could still get one below.
        withTimeout(10_000) { vm.staleWeeks.first { week in it } }
        vm.keepMine(week)
        assertEquals(listOf("Pizza", "Ramen"), saved())
        goOnline()
        awaitSaved("Soup", "Ramen")
        awaitClean(vm)
        assertTrue(vm.newerVersions.value.isEmpty())
        // Moving to the week after this one loads only what isn't loaded yet.
        val late = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
        lateAnswers = late
        vm.goToWeek(Week.nextWeekId(week))
        withTimeout(5_000) { while (late.isEmpty()) delay(20) }
        assertFalse("can't be changed", week in vm.refreshingWeeks.value)
        lateAnswers = null
        late.forEach { it() }
    }

    @Test
    fun whatTheCookWasAskedAbout_unreadable_asksAgainBeforeAnythingIsSent() = runBlocking {
        val (old, _) = askedWithASaveOnItsWay()
        delay(300) // it has reached the phone
        old.clear()
        val text = Json.parseToJsonElement(phone[me.pubkeyHex]!!).jsonObject
        val kept = text["weeks"]!!.jsonArray.single().jsonObject
        assertTrue("askedAbout" in kept)
        phone[me.pubkeyHex] = JsonObject(text + ("weeks" to JsonArray(listOf(JsonObject(kept + ("askedAbout" to JsonPrimitive(5))))))).toString()
        val vm = planner()
        open(vm)
        assertAsksSoupOrPizza(awaitNewer(vm))
        assertEquals(listOf("Soup"), shown(vm))
        assertEquals(listOf("Pizza", "Ramen"), saved())
    }

    /** By the time it's back, somebody may have saved a newer version there. */
    @Test
    fun relayThatWasAwayDuringASave_isNotSentItLater() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        val away = urls[2]
        modes[away] = Mode.DOWN
        pool.reconnectAll()
        withTimeout(10_000) { while (pool.isRelayConnected(away) || !urls.take(2).all(pool::isRelayConnected)) delay(20) }
        afterTheFirstResend()
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        awaitClean(vm)
        assertEquals(listOf("Cod", "Soup"), saved())
        modes[away] = Mode.ANSWERS
        // It connects again by itself, keeping whatever was waiting for it.
        withTimeout(15_000) { while (!pool.isRelayConnected(away)) delay(20) }
        delay(500)
        assertFalse("sent when it came back", away in eventsOffered)
    }

    @Test
    fun relaysDontAnswerTheCheck_nothingIsReplaced() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        save(plan(later(), me, "mon" to "Cod", "thu" to "Pizza"))
        for (mode in listOf(Mode.SILENT, Mode.REFUSES)) {
            setAll(mode)
            assertTrue(add(vm, "tue", "Soup $mode"))
            saveNow(vm)
            awaitWhy(vm, NotSaved.UNCONFIRMED)
            assertEquals(listOf("Cod", "Pizza"), saved())
        }
        setAll(Mode.ANSWERS)
        vm.retrySave(week)
        awaitSaved("Cod", "Soup REFUSES", "Pizza")
    }

    @Test
    fun onlyOneRelayHasTheNewerVersion_itIsStillCombined() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        save(plan(later(), me, "mon" to "Cod", "thu" to "Pizza"), urls[2])
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals(listOf("Cod", "Soup", "Pizza"), saved())
        assertEquals(listOf("Cod", "Soup", "Pizza"), saved(url = urls[2]))
    }

    @Test
    fun signerDeclines_saysSo_andOnlyRetryAsksAgain() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        me.deniesSaves = true
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        vm.resendMs = List(5) { 100L }
        awaitWhy(vm, NotSaved.REFUSED)
        me.deniesSaves = false
        me.encrypting = CompletableDeferred()
        goOffline()
        goOnline()
        delay(2_500)
        assertFalse("asked again by itself", me.encrypting.isCompleted)
        vm.retrySave(week)
        awaitSaved("Cod", "Soup")
        awaitClean(vm)
    }

    @Test
    fun relaysConnectButMissTheFirstCheck_itIsSentWithoutReconnecting() = runBlocking {
        val vm = openThenOffline()
        vm.resendMs = listOf(500L, 1_000L, 2_000L, 2_000L, 2_000L)
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        save(plan(later(), me, "mon" to "Cod", "thu" to "Pizza"))
        setAll(Mode.SILENT)
        pool.reconnectAll()
        allConnected()
        delay(3_500) // the try that reconnecting sets off has had no answer
        assertTrue(vm.isDirty(week))
        assertEquals(listOf("Cod", "Pizza"), saved())
        setAll(Mode.ANSWERS)
        awaitSaved("Cod", "Soup", "Pizza")
        awaitClean(vm)
    }

    @Test
    fun sendingAgain_asksTheSignerOnlyOnce_untilTheWeekChanges() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val newer = plan(1_760_000_100, me, "mon" to "Cod", "thu" to "Pizza")
        val vm = planner()
        open(vm)
        me.approvals.set(0)
        refuseEvents += urls
        vm.resendMs = List(3) { 200L }
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        delay(3_000)
        assertTrue("sent again", eventsOffered.count { it == urls[0] } >= 4)
        goOffline()
        goOnline()
        delay(2_500)
        assertEquals("asked again about the same week", 1, me.approvals.get())
        // Something else was saved, though dated before the signed one, so the signed one would wipe it.
        save(newer)
        refuseEvents.clear()
        vm.retrySave(week)
        awaitSaved("Cod", "Soup", "Pizza")
        assertEquals(2, me.approvals.get())
    }

    @Test
    fun sendingAgain_usesWhatWasSigned() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        me.approvals.set(0)
        refuseEvents += urls
        vm.resendMs = listOf(1_500L)
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        refuseEvents.clear()
        awaitSaved("Cod", "Soup")
        awaitClean(vm)
        assertEquals(1, me.approvals.get())
        // An edit needs a new approval.
        assertTrue(add(vm, "wed", "Tacos"))
        saveNow(vm)
        assertEquals(listOf("Cod", "Soup", "Tacos"), saved())
        assertEquals(2, me.approvals.get())
    }

    @Test
    fun weekDeletedElsewhere_onlyTheCooksChangesComeBack() = runBlocking {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val vm = planner()
        open(vm)
        val deletion = raw(MealPlanEvents.createDeletionEvent(me, week, createdAt = later()))
        urls.forEach { store(it, deletion) }
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals(listOf("Soup"), saved())
        assertEquals(listOf("Soup"), shown(vm))
        val at = synchronized(stored) { stored[urls[0]]!!["${me.pubkeyHex}|$dTag"]!!.at() }
        assertTrue("relays would drop it", at > deletion.at())
        // Once is enough: the next save doesn't treat it as deleted again.
        assertTrue(add(vm, "wed", "Tacos"))
        saveNow(vm)
        assertEquals(listOf("Soup", "Tacos"), saved())
    }

    // ---- the phone's own storage ---------------------------------------------

    /**
     * Tuesday became "Soup" offline. After a restart the phone can't read that back, and the
     * cook changes [day] to [meal], which relays refuse.
     */
    private suspend fun changedWhileUnreadable(day: String, meal: String): PlannerViewModel {
        val old = openThenOffline()
        assertTrue(add(old, "tue", "Soup"))
        phoneUnreadable = true
        val vm = reopen(old)
        refuseEvents += urls
        goOnline()
        open(vm)
        assertEquals(listOf("Cod"), shown(vm))
        assertTrue(add(vm, day, meal))
        saveNow(vm)
        awaitWhy(vm, NotSaved.UNCONFIRMED)
        return vm
    }

    @Test
    fun phoneCouldNotBeReadAtFirst_changesFromBeforeAndAfterAreKept() = runBlocking {
        val vm = changedWhileUnreadable("wed", "Tacos")
        phoneUnreadable = false
        save(plan(later(), me, "mon" to "Cod", "thu" to "Pizza"))
        refresh(vm)
        // Loading can be over a few milliseconds before the week is redrawn.
        withTimeoutOrNull(2_000) { while ("Pizza" !in shown(vm)) delay(20) }
        assertEquals(listOf("Cod", "Soup", "Tacos", "Pizza"), shown(vm))
        // And after another restart, before anything is sent.
        val again = reopen(vm)
        refuseEvents.clear()
        again.retrySave(week)
        awaitSaved("Cod", "Soup", "Tacos", "Pizza")
        awaitClean(again)
    }

    @Test
    fun phoneCanBeReadAgain_theNextEditIsEnough() = runBlocking {
        val vm = changedWhileUnreadable("wed", "Tacos")
        vm.resendMs = emptyList()
        delay(3_000) // whatever connecting and loading set off is over
        phoneUnreadable = false
        assertTrue(add(vm, "fri", "Pie"))
        withTimeoutOrNull(1_500) { while ("Soup" !in shown(vm)) delay(20) }
        assertEquals(listOf("Cod", "Soup", "Tacos", "Pie"), shown(vm))
    }

    @Test
    fun phoneCanBeReadAgain_otherWeeksAreSentToo() = runBlocking {
        val other = PlannerMutations.setSlot(Schema.createEmptyMealPlan("2026-W35"), "mon", "dinner", PlannerMutations.textSlot("Soup"))
        phone[me.pubkeyHex] = UnsentPlans(listOf(UnsentPlan("2026-W35", other, null, ListVersion.NONE, emptyList()))).encode()
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        phoneUnreadable = true
        val vm = planner()
        open(vm)
        vm.resendMs = emptyList()
        delay(3_000) // whatever connecting and loading set off is over
        phoneUnreadable = false
        assertTrue(add(vm, "tue", "Stew"))
        val sent = withTimeoutOrNull(10_000) {
            while (synchronized(stored) { "${me.pubkeyHex}|mealplan-2026-W35" !in stored[urls[0]]!! }) delay(50)
            true
        }
        assertEquals(true, sent)
    }

    @Test
    fun phoneCouldNotBeReadAtFirst_sameMealChangedSince_asks() = runBlocking {
        for (keep in listOf(true, false)) {
            stored.clear(); phone.clear(); refuseEvents.clear()
            val vm = changedWhileUnreadable("tue", "Stew")
            phoneUnreadable = false
            refresh(vm)
            fun assertAsks(found: PlannerViewModel.NewerVersion) {
                assertEquals(listOf(PlanCombine.Spot("tue", "dinner")), found.conflicts)
                assertEquals(listOf("Cod", "Stew"), dinners(found.mine))
                assertEquals(listOf("Cod", "Soup"), dinners(found.other))
            }
            assertAsks(awaitNewer(vm))
            refresh(vm)
            assertAsks(awaitNewer(vm))
            val again = reopen(vm)
            open(again)
            assertAsks(awaitNewer(again))
            assertEquals(listOf("Cod", "Stew"), shown(again))
            refuseEvents.clear()
            if (keep) again.keepMine(week) else again.useOther(week)
            awaitSaved("Cod", if (keep) "Stew" else "Soup")
            awaitClean(again)
            again.clear()
        }
    }

    @Test
    fun choiceNotMadeYet_survivesThePhoneNotBeingReadAgain() = runBlocking {
        for (keep in listOf(true, false)) {
            stored.clear(); phone.clear(); refuseEvents.clear()
            val old = changedWhileUnreadable("tue", "Stew")
            phoneUnreadable = false
            refresh(old)
            assertEquals(tuesdayDinner, awaitNewer(old).conflicts)
            delay(300) // it has reached the phone
            phoneUnreadable = true
            val vm = reopen(old)
            open(vm)
            assertEquals(listOf("Cod"), shown(vm))
            assertTrue(add(vm, "wed", "Tacos"))
            phoneUnreadable = false
            refresh(vm)
            fun assertAsks(found: PlannerViewModel.NewerVersion) {
                assertEquals(tuesdayDinner, found.conflicts)
                assertEquals(listOf("Cod", "Stew", "Tacos"), dinners(found.mine))
                assertEquals(listOf("Cod", "Soup", "Tacos"), dinners(found.other))
            }
            assertAsks(awaitNewer(vm))
            // The phone has all of it, too.
            val again = reopen(vm)
            open(again)
            assertAsks(awaitNewer(again))
            refuseEvents.clear()
            if (keep) again.keepMine(week) else again.useOther(week)
            awaitSaved("Cod", if (keep) "Stew" else "Soup", "Tacos")
            awaitClean(again)
            again.clear()
        }
    }

    /**
     * "Soup" on Tuesday reached relays without the phone hearing so, and [since], if any, was
     * never sent. After a restart the phone can't read that back, and the cook clears the Soup.
     */
    private suspend fun clearedWhileUnreadable(since: String? = null): PlannerViewModel {
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        val old = planner()
        open(old)
        old.resendMs = emptyList()
        afterTheFirstResend()
        refuseEvents += urls
        storeAnyway += urls
        assertTrue(add(old, "tue", "Soup"))
        saveNow(old)
        awaitWhy(old, NotSaved.UNCONFIRMED)
        storeAnyway.clear()
        if (since != null) assertTrue(add(old, "tue", since))
        delay(300) // it has reached the phone
        phoneUnreadable = true
        val vm = reopen(old)
        open(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertTrue(vm.clearSlot(week, "tue", "dinner"))
        phoneUnreadable = false
        refresh(vm)
        return vm
    }

    @Test
    fun clearedWhileThePhoneCouldNotBeRead_staysCleared() = runBlocking {
        val vm = clearedWhileUnreadable()
        refuseEvents.clear()
        vm.retrySave(week)
        awaitSaved("Cod")
        awaitClean(vm)
        assertEquals(listOf("Cod"), shown(vm))
        assertTrue(vm.newerVersions.value.isEmpty())
    }

    @Test
    fun clearedWhileThePhoneCouldNotBeRead_andChangedBeforeThat_asks() = runBlocking {
        val vm = clearedWhileUnreadable(since = "Stew")
        val found = awaitNewer(vm)
        assertEquals(tuesdayDinner, found.conflicts)
        assertEquals(listOf("Cod"), dinners(found.mine))
        assertEquals(listOf("Cod", "Stew"), dinners(found.other))
    }

    @Test
    fun damagedChangesOnThePhone_areKeptAside_andNewOnesAreStored() = runBlocking {
        val damaged = """{"weeks":[{"id":"$week","mi"""
        phone[me.pubkeyHex] = damaged
        save(plan(1_760_000_000, me, "mon" to "Cod"))
        refuseEvents += urls
        val vm = planner()
        open(vm)
        assertTrue(add(vm, "tue", "Soup"))
        val again = reopen(vm)
        assertEquals("the damaged text is gone", 1, phone.values.count { it == damaged })
        open(again)
        assertEquals(listOf("Cod", "Soup"), shown(again))
        assertTrue(again.isDirty(week))
    }

    // ---- left by an older version of the app --------------------------------

    @Test
    fun updatedWithAMealThatNeverLeftThePhone_itIsCombinedAndSent() = runBlocking {
        onPhone += plan(1_760_000_200, me, "mon" to "Cod", "tue" to "Soup")
        save(plan(1_760_000_100, me, "mon" to "Cod", "thu" to "Pizza"))
        val vm = planner()
        open(vm)
        awaitSaved("Cod", "Soup", "Pizza")
        awaitClean(vm)
        assertEquals(listOf("Cod", "Soup", "Pizza"), shown(vm))
    }

    /** A known limit: the phone can't tell this from a meal that was saved and cleared since. */
    @Test
    fun updatedWithAMealThatNeverLeftThePhone_andALaterSaveElsewhere_theLaterOneStays() = runBlocking {
        onPhone += plan(1_760_000_100, me, "mon" to "Cod", "tue" to "Soup")
        save(plan(1_760_000_200, me, "mon" to "Cod", "thu" to "Pizza"))
        val vm = planner()
        open(vm)
        delay(1_000)
        assertEquals(listOf("Cod", "Pizza"), shown(vm))
        assertFalse(vm.isDirty(week))
        assertEquals(listOf("Cod", "Pizza"), saved())
        assertTrue(add(vm, "wed", "Tacos"))
        saveNow(vm)
        assertEquals(listOf("Cod", "Tacos", "Pizza"), saved())
    }

    @Test
    fun updated_andARelayHasWhatIsOnThePhone_nothingIsSent() = runBlocking {
        val cod = plan(1_760_000_200, me, "mon" to "Cod")
        onPhone += cod
        save(cod)
        me.encrypting = CompletableDeferred()
        val vm = planner()
        open(vm)
        delay(500)
        assertFalse(vm.isDirty(week))
        assertFalse(me.encrypting.isCompleted)
    }

    @Test
    fun updated_andTheWeekWasDeletedElsewhere_itStaysDeleted() = runBlocking {
        onPhone += plan(1_760_000_200, me, "mon" to "Cod")
        val deletion = raw(MealPlanEvents.createDeletionEvent(me, week, createdAt = 1_760_000_300))
        urls.forEach { store(it, deletion) }
        val vm = planner()
        open(vm)
        awaitClean(vm)
        assertEquals(emptyList<String>(), shown(vm))
        assertEquals(emptyList<String>(), saved())
    }

    @Test
    fun updatedAndOffline_anEditIsCombinedWithWhatRelaysHave() = runBlocking {
        onPhone += plan(1_760_000_200, me, "mon" to "Cod", "tue" to "Soup")
        save(plan(1_760_000_100, me, "mon" to "Cod", "thu" to "Pizza"))
        connect()
        goOffline()
        val vm = planner()
        open(vm)
        assertTrue(add(vm, "wed", "Tacos"))
        saveNow(vm)
        refresh(vm) // only finds the copy on the phone, which still doesn't mean a relay has it
        assertTrue(vm.isDirty(week))
        goOnline()
        awaitSaved("Cod", "Soup", "Tacos", "Pizza")
    }

    // ---- deletions by id and by address --------------------------------------

    private suspend fun request(signer: TestSigner, vararg tags: List<String>, at: Long = 1_760_000_500) =
        signer.signEvent(kind = 5, content = "", tags = tags.toList(), createdAt = at)

    @Test
    fun idOnlyDeletion_newestVersionStillLoads() = runBlocking {
        val newest = plan(1_760_000_100, me, "mon" to "Cod", "tue" to "Soup")
        save(newest)
        val vm = planner()
        events.addEvent(request(someoneElse, listOf("e", newest.id)))
        open(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        assertTrue(add(vm, "wed", "Tacos"))
        saveNow(vm)
        assertEquals(listOf("Cod", "Soup", "Tacos"), saved())
    }

    @Test
    fun idOnlyDeletion_versionSavedElsewhereIsFoundBeforeASave() = runBlocking {
        for (older in listOf(true, false)) {
            synchronized(stored) { stored.clear() }
            if (older) save(plan(1_760_000_000, me, "mon" to "Cod"))
            val vm = planner()
            open(vm)
            assertEquals(if (older) listOf("Cod") else emptyList(), shown(vm))
            val newest = plan(1_760_000_100, me, "mon" to "Cod", "tue" to "Soup")
            save(newest)
            events.addEvent(request(someoneElse, listOf("e", newest.id)))
            assertTrue(add(vm, "wed", "Tacos"))
            saveNow(vm)
            assertEquals("an older version on screen: $older", listOf("Cod", "Soup", "Tacos"), saved())
            awaitClean(vm)
            vm.clear()
        }
    }

    @Test
    fun newestIdWasSavedAsDeletedEarlier_theWeekStillLoads_andIsFoundBeforeASave() = runBlocking {
        val storage = PhoneStorage()
        val newest = plan(1_760_000_100, me, "mon" to "Cod", "tue" to "Soup")
        val later = plan(1_760_000_200, me, "mon" to "Cod", "tue" to "Soup", "thu" to "Pizza")
        storage.savedAsDeleted(newest, later)
        onPhone += plan(1_760_000_000, me, "mon" to "Cod")
        save(newest)
        val deleted = deletedEventsForTest(storage)
        assertTrue("the ids are still saved", deleted.isDeleted(newest) && deleted.isDeleted(later))
        val vm = planner(deleted)
        open(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
        save(later)
        assertTrue(add(vm, "wed", "Tacos"))
        saveNow(vm)
        assertEquals(listOf("Cod", "Soup", "Tacos", "Pizza"), saved())
    }

    /** The first start of a version that keeps unsent changes looks at the phone's copies too. */
    @Test
    fun onlyThePhoneHasIt_andItsIdWasSavedAsDeleted_itIsSent() = runBlocking {
        val mine = plan(1_760_000_200, me, "mon" to "Cod", "tue" to "Soup")
        onPhone += mine
        save(plan(1_760_000_100, me, "mon" to "Cod", "thu" to "Pizza"))
        val vm = planner(deletedEventsForTest(PhoneStorage().also { it.savedAsDeleted(mine) }))
        open(vm)
        awaitSaved("Cod", "Soup", "Pizza")
        assertEquals(listOf("Cod", "Soup", "Pizza"), shown(vm))
    }

    @Test
    fun ownDeletionByAddress_staysAfterARestart_andALaterVersionComesBack() = runBlocking {
        val storage = PhoneStorage()
        val old = plan(1_760_000_000, me, "mon" to "Cod")
        onPhone += old
        save(old)
        val first = planner(deletedEventsForTest(storage))
        // No relay has the deletion: only the phone's own record says so.
        events.addEvent(MealPlanEvents.createDeletionEvent(me, week, createdAt = 1_760_000_050))
        assertTrue(open(first) is PlannerWeekState.Empty)
        val vm = reopen(first, deletedEventsForTest(storage))
        assertTrue("came back after a restart", open(vm) is PlannerWeekState.Empty)
        save(plan(1_760_000_100, me, "mon" to "Cod", "tue" to "Soup"))
        refresh(vm)
        assertEquals(listOf("Cod", "Soup"), shown(vm))
    }

    @Test
    fun anotherAccountsDeletionByAddress_changesNothing() = runBlocking {
        val old = plan(1_760_000_000, me, "mon" to "Cod")
        save(old)
        val theirs = request(someoneElse, listOf("a", "30078:${me.pubkeyHex}:$dTag"), listOf("e", old.id))
        urls.forEach { store(it, raw(theirs)) }
        val vm = planner()
        events.addEvent(theirs)
        open(vm)
        assertEquals(listOf("Cod"), shown(vm))
        assertTrue(add(vm, "tue", "Soup"))
        saveNow(vm)
        assertEquals(listOf("Cod", "Soup"), saved())
    }
}
