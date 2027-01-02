package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip09
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.nostr.SignerRejectedException
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.FakeRelays.Mode
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.OwnLists.Draft
import cooking.zap.app.repo.OwnLists.Result
import cooking.zap.app.repo.ReplacedList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Changes to the member's own lists that no relay has when the app is closed, over the app's real
 * relay pool, repositories and [OwnLists]. They go out later as the same signed event, and never
 * over a version another device published in the meantime.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WaitingListsTest {
    private val ownWork = OwnWork(this)
    @get:Rule val limit: Timeout = Timeout.seconds(120)

    private val relays = FakeRelays()
    private val dir = kotlin.io.path.createTempDirectory("waiting-lists").toFile()
    private val phones = ArrayList<OwnListsPhone>()
    private val now = System.currentTimeMillis() / 1000
    private val monday = now - 200_000
    private val tuesday = now - 100_000

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
        connect()
    }

    @After fun tearDown() {
        phones.forEach { it.close() }
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private fun connect() = runBlocking {
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } }
    }

    private fun signer() = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private fun phone(me: LocalSigner = signer(), storage: PhoneStorage = PhoneStorage()) =
        OwnListsPhone(relays, me, storage, dir).also { phones += it; ownWork.of("OwnListsPhone", it.scope) }

    /** The app is closed, and opened with or without a connection. What it still had to send is gone. */
    private fun OwnListsPhone.restarted(online: Boolean = true): OwnListsPhone {
        close()
        relays.all = if (online) Mode.ANSWERS else Mode.DOWN
        relays.appRestarted()
        relays.published.clear()
        if (online) connect() else relays.pool.updateRelays(RelayConfig.DEFAULTS)
        return phone(me, storage)
    }

    /** The connection is gone, and the app stays open. */
    private suspend fun goOffline() {
        relays.all = Mode.DOWN
        relays.pool.forceReconnectAll()
        withTimeout(5_000) { relays.pool.connectedCount.first { it == 0 } }
    }

    private fun have(event: NostrEvent) = event.also { relays.events += "*" to it }

    private suspend fun OwnListsPhone.change(case: ListCase, vararg n: Int, automatic: Boolean = false) =
        assertEquals("$case", Result.DONE, own.edit(me, case.kind, case.name, automatic = automatic) { Draft(case.tags(*n)) })

    /** The list of Monday is on relays and on the phone, which then loses its connection. */
    private suspend fun offlineSinceMonday(
        case: ListCase, me: LocalSigner = signer(), storage: PhoneStorage = PhoneStorage(),
    ): Pair<OwnListsPhone, NostrEvent> {
        val phone = phone(me, storage)
        val first = have(me.signEvent(case.kind, "", case.tags(1, 2), monday))
        phone.ask(case.kind)
        assertEquals("$case", case.values(1, 2), case.shown(phone))
        goOffline()
        return phone to first
    }

    private suspend fun OwnListsPhone.waitingEvents(): List<NostrEvent> {
        waiting.ready(pubkey)
        return waiting.of(pubkey).map { it.event }
    }

    private suspend fun until(what: String, condition: suspend () -> Boolean) = try {
        withTimeout(15_000) { while (!condition()) delay(20) }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("never: $what. Sent: ${relays.published.map { it.first to it.second.id.take(6) }}, refused: ${relays.refused.map { it.first }}", e)
    }.also { println("ok: $what") }

    private fun sentIds(case: ListCase) = relays.published.map { it.second }.filter { it.kind == case.kind }.map { it.id }.toSet()

    /** An event that was sent would be there by now. */
    private suspend fun assertNothingSent(case: ListCase) {
        delay(300)
        assertEquals("$case", emptySet<String>(), sentIds(case))
    }

    private fun eachCase(cases: List<ListCase> = LIST_CASES, test: suspend (ListCase) -> Unit) = runBlocking {
        for (case in cases) {
            relays.all = Mode.ANSWERS
            relays.takes = { _, _ -> null }
            relays.events.clear()
            relays.appRestarted()
            relays.published.clear()
            connect()
            test(case)
            phones.forEach { it.close() }
        }
    }

    private val follows = LIST_CASES.first { it.kind == 3 }
    private val friends = LIST_CASES.first { it.kind == 30000 }
    private val hashtags = LIST_CASES.first { it.kind == 30015 }
    /** Not "Saved", which can't be deleted. */
    private val cookbook = ListCase(30001, "a", "cakes", LIST_CASES.first { it.kind == 30001 }.value) {
        recipes.lists.value.firstOrNull { it.dTag == "cakes" }?.coordinates.orEmpty().toSet()
    }

    // ---- sent later -------------------------------------------------------------

    @Test fun `what no relay has goes out after the app was closed, as the same event, until one has it`() = eachCase { case ->
        val (phone, _) = offlineSinceMonday(case)
        phone.change(case, 1, 2, 3)
        val event = phone.waitingEvents().single()

        var opened = phone.restarted(online = false)
        opened.own.sendWaiting()
        assertEquals("$case: no connection", listOf(event), opened.waitingEvents())

        // Nobody answers, so it isn't known to be there.
        opened = opened.restarted()
        opened.own.sendWaiting()
        until("$case sent") { event.id in sentIds(case) }
        assertEquals("$case", setOf(event.id), sentIds(case))
        assertEquals("$case", case.values(1, 2, 3), case.shown(opened))
        assertEquals("$case", listOf(event), opened.waitingEvents())

        relays.takes = { _, _ -> true }
        opened = opened.restarted()
        opened.own.sendWaiting()
        until("$case accepted") { opened.waitingEvents().isEmpty() }

        opened = opened.restarted()
        opened.own.sendWaiting()
        assertNothingSent(case)
        assertNull("$case", opened.own.replacedNotice.value)
    }

    @Test fun `a refusal keeps it, and a relay that turns out to have it ends it`() = runBlocking {
        relays.takes = { _, _ -> false }
        val phone = phone()
        have(phone.me.signEvent(3, "", follows.tags(1), monday))
        phone.ask(3)
        phone.change(follows, 1, 2)
        val event = phone.waitingEvents().single()
        until("refused") { event.id in sentIds(follows) }
        delay(300)
        assertEquals(listOf(event), phone.waitingEvents())

        // One took it just before the app was closed.
        have(event)
        val opened = phone.restarted()
        opened.own.sendWaiting()
        until("found") { opened.waitingEvents().isEmpty() }
        assertNothingSent(follows)
        assertNull(opened.own.replacedNotice.value)
    }

    @Test fun `a late yes ends it`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(3, "", follows.tags(1), monday))
        phone.ask(3)
        relays.takes = { _, _ -> Thread.sleep(1_500); true }
        phone.change(follows, 1, 2)
        assertEquals(1, phone.waitingEvents().size)
        until("late yes") { phone.waitingEvents().isEmpty() }
    }

    @Test fun `two changes in a row keep the version the first was made from`() = eachCase(listOf(follows, friends)) { case ->
        val (phone, monday) = offlineSinceMonday(case)
        phone.change(case, 1, 2, 3)
        val first = phone.waitingEvents().single()
        // The second one is made after the app was closed, still without a connection.
        var opened = phone.restarted(online = false)
        opened.change(case, 1, 2, 3, 4)
        val second = opened.waiting.of(opened.pubkey).single()
        assertEquals("$case", monday.id, second.base?.id)
        assertEquals("$case", listOf(first.id), second.earlier)

        opened = opened.restarted()
        opened.own.sendWaiting()
        until("$case sent") { second.event.id in sentIds(case) }
        assertEquals("$case: only the newest", setOf(second.event.id), sentIds(case))

        // A relay had the first one after all.
        have(first)
        opened = opened.restarted()
        opened.own.sendWaiting()
        until("$case sent again") { second.event.id in sentIds(case) }
        assertNull("$case", opened.own.replacedNotice.value)
    }

    @Test fun `a first version goes out when relays surely have none`() = runBlocking {
        val phone = phone()
        assertTrue(phone.own.learn(phone.pubkey, 3))
        goOffline()
        phone.change(follows, 5)
        val event = phone.waitingEvents().single()
        val opened = phone.restarted()
        opened.own.sendWaiting()
        until("sent") { event.id in sentIds(follows) }
    }

    // ---- while the app stays open (issue #573) --------------------------------------

    private suspend fun backOnline() {
        relays.all = Mode.ANSWERS
        relays.modes.clear()
        relays.published.clear()
        relays.pool.connectNow()
        withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } }
    }
    /** A relay that connects while the others haven't answered yet can make them get the same event twice. */
    private fun hostsWith(event: NostrEvent) = relays.published.filter { it.second.id == event.id }.map { it.first }.distinct().sorted()
    private fun times(event: NostrEvent, host: String) = relays.published.count { it.first == host && it.second.id == event.id }
    private val defaults = RelayConfig.DEFAULTS.map { it.url.removePrefix("wss://") }.sorted()

    @Test fun `a change without a connection goes out when it's back, to each relay`() = eachCase { case ->
        relays.takes = { _, _ -> true }
        val (phone, _) = offlineSinceMonday(case)
        phone.change(case, 1, 2, 3)
        val event = phone.waitingEvents().single()
        backOnline()
        until("$case accepted") { phone.waitingEvents().isEmpty() && hostsWith(event).containsAll(defaults) }
        assertEquals("$case", setOf(event.id), sentIds(case))
        assertEquals("$case", case.values(1, 2, 3), case.shown(phone))
        assertNull("$case", phone.own.replacedNotice.value)
    }

    @Test fun `it doesn't undo what another device changed in the meantime`() = eachCase { case ->
        val (phone, _) = offlineSinceMonday(case)
        phone.change(case, 1, 3)
        phone.change(case, 1, 3, 4)
        have(phone.me.signEvent(case.kind, "", case.tags(1, 2, 9), tuesday))
        backOnline()
        until("$case told") { phone.own.replacedNotice.value != null }
        assertNothingSent(case)
        assertEquals("$case", case.values(1, 2, 9), case.shown(phone))
        assertEquals("$case", emptyList<NostrEvent>(), phone.waitingEvents())

        // Not later either, and the next change is made from that version.
        goOffline()
        backOnline()
        assertNothingSent(case)
        phone.ask(case.kind)
        phone.change(case, 1, 2, 9, 7)
        until("$case next") { sentIds(case).size == 1 }
    }

    @Test fun `one the relays were given just before the connection was lost is compared too`() = eachCase(listOf(follows, friends)) { case ->
        val phone = phone()
        have(phone.me.signEvent(case.kind, "", case.tags(1, 2), monday))
        phone.ask(case.kind)
        phone.change(case, 1, 3)
        val event = phone.waitingEvents().single()
        until("$case given") { hostsWith(event).size == defaults.size }
        goOffline()
        have(phone.me.signEvent(case.kind, "", case.tags(1, 2, 9), tuesday))
        backOnline()
        until("$case told") { phone.own.replacedNotice.value != null }
        assertNothingSent(case)
        assertEquals("$case", case.values(1, 2, 9), case.shown(phone))
    }

    @Test fun `once one relay has it, the ones that weren't connected get it as well`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(3, "", follows.tags(1), monday))
        phone.ask(3)
        goOffline()
        for (host in defaults.drop(1)) relays.modes[host] = Mode.DOWN
        relays.all = Mode.ANSWERS
        relays.pool.connectNow()
        withTimeout(10_000) { relays.pool.connectedCount.first { it > 0 } }
        relays.takes = { _, _ -> true }
        phone.change(follows, 1, 2)
        until("one has it") { phone.waitingEvents().isEmpty() }
        val event = relays.published.single { it.second.kind == 3 }.second
        backOnline()
        until("the others too") { hostsWith(event) == defaults.drop(1) }
    }

    @Test fun `a relay that connects before another one said yes gets it after that`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(3, "", follows.tags(1), monday))
        phone.ask(3)
        goOffline()
        val late = defaults.last()
        relays.modes[late] = Mode.DOWN
        relays.all = Mode.ANSWERS
        relays.pool.connectNow()
        withTimeout(10_000) { relays.pool.connectedCount.first { it >= defaults.size - 1 } }
        // They don't say what they have, so only their yes tells that they have it.
        relays.all = Mode.SILENT
        relays.takes = { host, _ -> if (host != late) Thread.sleep(3_000); true }
        phone.change(follows, 1, 2)
        val event = phone.waitingEvents().single()
        relays.modes[late] = Mode.SILENT
        relays.pool.connectNow()
        withTimeout(10_000) { relays.pool.connectedCount.first { it >= defaults.size } }
        delay(500)
        assertTrue("not yet", late !in hostsWith(event))
        until("the last one") { times(event, late) == 1 }
        assertEquals(emptyList<NostrEvent>(), phone.waitingEvents())
    }

    @Test fun `a relay that missed it isn't given it over another device's change when no other relay took it`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(3, "", follows.tags(1, 2), monday))
        phone.ask(3)
        goOffline()
        for (host in defaults.drop(1)) relays.modes[host] = Mode.DOWN
        relays.all = Mode.ANSWERS
        relays.takes = { _, _ -> false }
        relays.pool.connectNow()
        withTimeout(10_000) { relays.pool.connectedCount.first { it > 0 } }
        phone.change(follows, 1, 3)
        until("refused") { sentIds(follows).size == 1 }
        for (host in defaults.drop(1)) relays.events += host to phone.me.signEvent(3, "", follows.tags(1, 2, 9), tuesday)
        backOnline()
        until("told") { phone.own.replacedNotice.value != null }
        assertNothingSent(follows)
        assertEquals(follows.values(1, 2, 9), follows.shown(phone))
    }

    @Test fun `a relay that stays away doesn't hold it up for long`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        val event = phone.waitingEvents().single()
        relays.modes[defaults.last()] = Mode.DOWN
        relays.all = Mode.ANSWERS
        val start = System.nanoTime()
        relays.pool.connectNow()
        until("sent") { hostsWith(event).size == defaults.size - 1 }
        val ms = (System.nanoTime() - start) / 1_000_000
        println("sent after $ms ms")
        assertTrue("$ms ms", ms < 4_000)

        // Once there, it gets it too, once.
        relays.takes = { _, _ -> true }
        backOnline()
        until("the last one") { defaults.last() in hostsWith(event) }
        delay(500)
        assertEquals(1, times(event, defaults.last()))
    }

    @Test fun `a relay that wants a login after the connection was lost gets it once that's done`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(3, "", follows.tags(1), monday))
        phone.ask(3)
        phone.change(follows, 1, 2)
        val event = phone.waitingEvents().single()
        until("given") { hostsWith(event).size == defaults.size }
        goOffline()
        val host = defaults.first()
        relays.asksOnWrite += host
        relays.pool.autoApproveRelayAuth("wss://$host")
        relays.pool.setAuthSigner { url, challenge -> phone.me.signEvent(22242, "", listOf(listOf("relay", url), listOf("challenge", challenge))) }
        backOnline()
        until("logged in, and given again") { hostsWith(event) == defaults }
        assertEquals(setOf(event.id), relays.refused.map { it.second.id }.toSet())
    }

    @Test fun `a login that is done before the relays were compared doesn't send it yet`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(3, "", follows.tags(1, 2), monday))
        phone.ask(3)
        phone.change(follows, 1, 3)
        val event = phone.waitingEvents().single()
        until("given") { hostsWith(event).size == defaults.size }
        goOffline()
        val host = defaults.first()
        relays.asksOnWrite += host
        relays.loginAnswer = null
        relays.pool.autoApproveRelayAuth("wss://$host")
        relays.pool.setAuthSigner { url, challenge -> phone.me.signEvent(22242, "", listOf(listOf("relay", url), listOf("challenge", challenge))) }
        backOnline()
        until("refused, and the login never ends") { relays.refused.any { it.second.id == event.id } && relays.logins.isNotEmpty() }
        goOffline()

        // This time that relay asks for the login first.
        have(phone.me.signEvent(3, "", follows.tags(1, 2, 9), tuesday))
        relays.loginAnswer = true
        relays.wantsLogin += host
        relays.logins.clear()
        whileComparing(follows) {
            until("logged in") { relays.logins.isNotEmpty() }
            assertNothingSent(follows)
        }
        until("told") { phone.own.replacedNotice.value != null }
        assertNothingSent(follows)
        assertEquals(follows.values(1, 2, 9), follows.shown(phone))
    }

    // ---- the connection is lost after relays were asked ---------------------------

    private fun comparisons() = relays.requests.map { it.second }.filter { it.startsWith("own-3-") }.distinct().size

    /** Every relay is asked, and [then] runs after they answered, just before the change is sent. */
    private suspend fun OwnListsPhone.comparedAndThen(then: suspend () -> Unit) {
        relays.requests.clear()
        // Only the comparison looks at the date now. Otherwise the first relay's copy can set this off
        // while the others are still answering.
        handlesEvents = false
        val askedAt = AtomicLong()
        val sendsAfterMs = AtomicLong(-1)
        var rounds = 0
        val answeredInTime = whileComparing(follows) {
            askedAt.set(System.nanoTime())
            // They were asked, so the next look at the date is the one before it's sent.
            onFollowsDate = {
                onFollowsDate = {}
                val ms = (System.nanoTime() - askedAt.get()) / 1_000_000
                rounds = comparisons()
                runBlocking { then() }
                sendsAfterMs.set(ms)
            }
        }
        until("compared, and then that") { sendsAfterMs.get() >= 0 }
        // Without enough answers the first round ends before that look, and then it's the next one's.
        assertTrue("the app gave up on the first round before every relay answered", answeredInTime)
        assertEquals("it took more than one round", 1, rounds)
        assertTrue("the first round wasn't complete: ${sendsAfterMs.get()} ms", sendsAfterMs.get() < 3_000)
    }

    private suspend fun connectedTo(host: String) =
        until("$host is back") { relays.pool.connectionTo("wss://$host") != null }

    /** [host] loses its connection, and is back. */
    private suspend fun reconnect(host: String) {
        val before = relays.pool.connectionTo("wss://$host")
        relays.drop(host)
        until("$host is lost") { relays.pool.connectionTo("wss://$host") !== before }
        relays.pool.connectNow()
        connectedTo(host)
    }

    @Test fun `when the connection is lost after relays were asked, they are asked again before it's sent`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 3)
        phone.comparedAndThen {
            goOffline()
            have(phone.me.signEvent(3, "", follows.tags(1, 2, 9), tuesday))
            backOnline()
            defaults.forEach { connectedTo(it) }
        }
        until("told") { phone.own.replacedNotice.value != null }
        assertNothingSent(follows)
        assertEquals(follows.values(1, 2, 9), follows.shown(phone))
        assertTrue("${comparisons()}", comparisons() >= 2)
    }

    @Test fun `it goes out after they were asked again, when nothing changed`() = runBlocking {
        relays.takes = { _, _ -> true }
        val (before, _) = offlineSinceMonday(follows)
        before.change(follows, 1, 3)
        // No relay has it in its queue any more, so none starts another comparison when it connects.
        val phone = before.restarted(online = false)
        val event = phone.waitingEvents().single()
        var backAt = 0L
        phone.comparedAndThen {
            goOffline()
            backOnline()
            defaults.forEach { connectedTo(it) }
            backAt = System.nanoTime()
        }
        until("taken") { phone.waitingEvents().isEmpty() && hostsWith(event) == defaults }
        assertTrue("${comparisons()}", comparisons() >= 2)
        // Not only at the next try, which is after 4 seconds here.
        val ms = (System.nanoTime() - backAt) / 1_000_000
        assertTrue("$ms ms", ms < 3_000)
    }

    @Test fun `a relay with another connection than it was asked on isn't given it, now or by itself later`() = runBlocking {
        val me = signer()
        val message = ClientMessage.event(me.signEvent(3, "", follows.tags(1), monday))
        val losses = relays.pool.lossesSoFar
        val asked = relays.pool.connectionsSince(losses)
        assertEquals(defaults.size, asked.size)
        val (one, others) = defaults.first() to defaults.drop(1)
        reconnect(one)
        assertEquals(others.size, relays.pool.connectionsSince(losses).size)

        relays.pool.holdBack = { true }
        assertEquals(RelayPool.Given.ASK_AGAIN, relays.pool.sendToAsked(message, emptyList(), asked))
        until("the others") { relays.published.map { it.first }.sorted() == others }
        reconnect(one)
        delay(300)
        assertEquals(others, relays.published.map { it.first }.sorted())

        relays.pool.sendHeld(message)
        until("held until then") { relays.published.any { it.first == one } }

        relays.published.clear()
        assertEquals(RelayPool.Given.ASK_AGAIN, relays.pool.sendToAsked(message, emptyList(), emptySet()))
        goOffline()
        assertEquals(RelayPool.Given.WAITS, relays.pool.sendToAsked(message, emptyList(), asked))
        assertEquals(emptyList<String>(), relays.published.map { it.first })
    }

    @Test fun `when one relay lost its connection only that one is asked again first, and keeps another device's change`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 3)
        val event = phone.waitingEvents().single()
        val one = defaults.last()
        phone.comparedAndThen {
            reconnect(one)
            relays.events += one to phone.me.signEvent(3, "", follows.tags(1, 2, 9), tuesday)
        }
        until("the others were given it") { hostsWith(event) == defaults - one }
        until("told") { phone.own.replacedNotice.value != null }
        delay(300)
        assertEquals(defaults - one, hostsWith(event))
        assertEquals(follows.values(1, 2, 9), follows.shown(phone))
    }

    /**
     * The app was closed with a change to [friends], and sends it once the relays were compared. The last
     * relay has a new connection by then, so it's passed over. [then] runs when the others were given it.
     */
    private suspend fun passingOverTheLast(then: suspend (OwnListsPhone, NostrEvent) -> Unit): Pair<OwnListsPhone, NostrEvent> {
        val (before, _) = offlineSinceMonday(friends)
        before.change(friends, 1, 2, 3)
        // No relay has it in its queue any more.
        val phone = before.restarted(online = false)
        val event = phone.waitingEvents().single()
        val done = AtomicBoolean()
        relays.beforeGiven(firstGiven, event.id) { runBlocking { reconnect(lastGiven) } }
        relays.beforeGiven(lastGiven, event.id) {
            runBlocking { then(phone, event) }
            done.set(true)
        }
        whileComparing(friends) {}
        until("given to the others") { done.get() }
        return phone to event
    }
    private val firstGiven = RelayConfig.DEFAULTS.first().url.removePrefix("wss://")
    private val lastGiven = RelayConfig.DEFAULTS.last().url.removePrefix("wss://")

    @Test fun `a relay that was passed over gets it when another one accepts it meanwhile`() = runBlocking {
        relays.takes = { _, _ -> true }
        val (_, event) = passingOverTheLast { phone, _ ->
            until("accepted") { phone.waitingEvents().isEmpty() }
            // What the app does with that answer is over too.
            delay(300)
        }
        until("the last one too") { hostsWith(event) == defaults }
    }

    /** The list is deleted while the change to it is given to the relays. */
    private suspend fun deletedWhileGiven(isAccepted: Boolean) {
        relays.takes = { _, e -> if (e.kind == 5 || isAccepted) true else null }
        val (phone, event) = passingOverTheLast { phone, _ ->
            if (isAccepted) until("accepted") { phone.waitingEvents().isEmpty() }
            phone.crud.deleteList(friends.name)
            until("deleted") { phone.waitingEvents().isEmpty() && friends.shown(phone).isEmpty() }
            until("the deletion is sent") { relays.published.any { it.first == lastGiven && it.second.kind == 5 } }
        }
        delay(300)
        reconnect(lastGiven)
        delay(500)
        assertEquals(0, times(event, lastGiven))
        assertEquals(emptySet<String>(), friends.shown(phone))
    }

    @Test fun `a relay that was passed over doesn't get a list that was deleted meanwhile`() =
        runBlocking { deletedWhileGiven(isAccepted = false) }

    @Test fun `nor when another one accepted it before it was deleted`() =
        runBlocking { deletedWhileGiven(isAccepted = true) }

    /** How often relays got [event] after a deletion, whether by themselves or when they connect again. */
    private suspend fun timesAfterDeletion(event: NostrEvent): Int {
        delay(300)
        defaults.forEach { reconnect(it) }
        delay(400)
        return defaults.sumOf { host ->
            relays.published.filter { it.first == host }.dropWhile { it.second.kind != 5 }.count { it.second.id == event.id }
        }
    }

    @Test fun `once it's deleted, no relay that is still to come gets it`() = runBlocking {
        for (one in listOf(firstGiven, lastGiven)) {
            relays.takes = { _, e -> if (e.kind == 5) true else null }
            val (before, _) = offlineSinceMonday(friends)
            before.change(friends, 1, 2, 3)
            val phone = before.restarted(online = false)
            val event = phone.waitingEvents().single()
            val done = AtomicBoolean()
            relays.beforeGiven(one, event.id) {
                phone.crud.deleteList(friends.name)
                runBlocking { until("deleted") { friends.shown(phone).isEmpty() && relays.published.count { it.second.kind == 5 } == defaults.size } }
                done.set(true)
            }
            whileComparing(friends) {}
            until("$one's turn") { done.get() }
            assertEquals(one, if (one == firstGiven) 0 else defaults.size - 1, hostsWith(event).size)
            assertEquals(one, 0, timesAfterDeletion(event))
            assertEquals(one, emptyList<NostrEvent>(), phone.waitingEvents())
            phone.close()
            relays.events.clear()
            relays.published.clear()
            relays.takes = { _, _ -> null }
            relays.appRestarted()
            connect()
        }
    }

    /** The app is done giving the change to relays while the deletion goes to the last one, which was passed over. */
    @Test fun `a deletion that is being sent counts for a relay that was passed over`() = runBlocking {
        relays.takes = { _, e -> if (e.kind == 5) true else null }
        val (before, _) = offlineSinceMonday(friends)
        before.change(friends, 1, 2, 3)
        val phone = before.restarted(online = false)
        val event = phone.waitingEvents().single()
        val isDeleting = AtomicBoolean()
        val isOver = AtomicBoolean()
        relays.beforeGiven(firstGiven, event.id) {
            runBlocking { reconnect(lastGiven) }
            relays.onGiven(lastGiven) { given ->
                if (given.kind == 5) {
                    isDeleting.set(true)
                    // The change is out of the app's hands once it stopped waiting for the other relays.
                    val end = System.nanoTime() + 2_000_000_000
                    while (phone.own.isHandingOut() && System.nanoTime() < end) Thread.sleep(1)
                    isOver.set(!phone.own.isHandingOut())
                }
            }
            phone.crud.deleteList(friends.name)
            runBlocking { until("deletion on its way") { isDeleting.get() } }
        }
        whileComparing(friends) {}
        until("over") { isOver.get() && friends.shown(phone).isEmpty() }
        assertEquals(0, timesAfterDeletion(event))
        assertEquals(emptyList<NostrEvent>(), phone.waitingEvents())
    }

    private fun OwnLists.isHandingOut() =
        (OwnLists::class.java.getDeclaredField("handingOut").apply { isAccessible = true }.get(this) as Map<*, *>).isNotEmpty()

    private val whyNot = listOf(
        SignerRejectedException("declined"), SignerCancelledException("closed the signer app"), IllegalStateException("the signer app failed"),
    )

    /** The member does [action], and it isn't signed because of [reason]. The app mustn't crash. */
    private suspend fun OwnListsPhone.cantSign(reason: Exception, action: () -> Unit) {
        val asked = AtomicLong()
        signer = object : NostrSigner by me {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
                asked.incrementAndGet()
                throw reason
            }
        }
        val crashes = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes += e }
        try {
            action()
            until("asked to sign") { asked.get() == 1L }
            delay(300)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(handler)
            signer = me
        }
        assertEquals("the app would crash: ${reason.message}", emptyList<Throwable>(), crashes)
    }

    @Test fun `a list whose deletion isn't signed stays, with the change that waits`() = runBlocking {
        val (phone, _) = offlineSinceMonday(friends)
        phone.change(friends, 1, 2, 3)
        val event = phone.waitingEvents().single()
        for (reason in whyNot) {
            phone.cantSign(reason) { phone.crud.deleteList(friends.name) }
            assertEquals(reason.message, friends.values(1, 2, 3), friends.shown(phone))
            assertEquals(reason.message, listOf(event), phone.waitingEvents())
        }
        relays.takes = { _, _ -> true }
        backOnline()
        until("sent") { hostsWith(event) == defaults }
        assertTrue(relays.published.none { it.second.kind == 5 })
    }

    @Test fun `a hashtag set whose deletion isn't signed stays, also after a restart, and can still be changed`() = runBlocking {
        for (reason in whyNot) for (afterRestart in listOf(false, true)) {
            val case = "${reason.message}, restarted: $afterRestart"
            relays.takes = { _, _ -> true }
            val before = phone()
            have(before.me.signEvent(hashtags.kind, "", hashtags.tags(1, 2), monday))
            before.ask(hashtags.kind)
            assertEquals(case, hashtags.values(1, 2), hashtags.shown(before))
            before.cantSign(reason) { before.crud.deleteInterestSet(hashtags.name) }
            assertEquals(case, hashtags.values(1, 2), hashtags.shown(before))

            val phone = if (afterRestart) before.restarted() else before
            assertEquals(case, hashtags.values(1, 2), hashtags.shown(phone))
            phone.ask(hashtags.kind)
            // The second one is added to what the first one made.
            for (n in 3..4) {
                phone.crud.followHashtag("topic$n", hashtags.name)
                until("$case: $n is there") { "topic$n" in hashtags.shown(phone) }
            }
            until("$case: sent") { relays.published.any { (_, e) -> e.kind == hashtags.kind && hashtags.tags(1, 2, 3, 4).all { it in e.tags } } }
            assertEquals(case, hashtags.values(1, 2, 3, 4), hashtags.shown(phone))
            assertTrue(case, relays.published.none { it.second.kind == 5 })
            val opened = phone.restarted()
            assertEquals("$case, opened again", hashtags.values(1, 2, 3, 4), hashtags.shown(opened))
            opened.close()
            relays.events.clear()
            relays.appRestarted()
            connect()
        }
    }

    @Test fun `a hashtag set that is deleted stays away, also when a relay still has it`() = runBlocking {
        relays.takes = { _, _ -> true }
        val phone = phone()
        have(phone.me.signEvent(hashtags.kind, "", hashtags.tags(1, 2), monday))
        phone.ask(hashtags.kind)
        assertEquals(hashtags.values(1, 2), hashtags.shown(phone))
        phone.crud.deleteInterestSet(hashtags.name)
        until("deleted") { hashtags.shown(phone).isEmpty() && relays.published.any { it.second.kind == 5 } }
        // Relays have the set, and none knows that it was deleted.
        delay(300)
        relays.events.removeIf { it.second.kind == 5 }
        phone.ask(hashtags.kind)
        assertEquals(emptySet<String>(), hashtags.shown(phone))
        val opened = phone.restarted()
        opened.ask(hashtags.kind)
        assertEquals("opened again", emptySet<String>(), hashtags.shown(opened))
    }

    @Test fun `a recipe collection stays as it is when a change to it, or its deletion, isn't signed`() = runBlocking {
        relays.takes = { _, _ -> true }
        val phone = phone()
        have(phone.me.signEvent(cookbook.kind, "", cookbook.tags(1, 2), monday))
        phone.ask(cookbook.kind)
        assertEquals(cookbook.values(1, 2), cookbook.shown(phone))
        val screen = CookbookViewModel()
        CookbookViewModel::class.java.getDeclaredField("bookmarkRepo").apply { isAccessible = true }.set(screen, phone.recipes)
        val actions = listOf<Pair<String, () -> Unit>>(
            "rename" to { screen.renameList(cookbook.name, "Pies") },
            "description" to { screen.setDescription(cookbook.name, "For Sundays") },
            "cover" to { screen.setCover(cookbook.name, cookbook.value(2)) },
            "delete" to { screen.deleteList(cookbook.name) },
        )
        val before = phone.recipes.lists.value
        for (reason in whyNot) for ((what, action) in actions) {
            phone.cantSign(reason, action)
            assertEquals("$what, ${reason.message}", before, phone.recipes.lists.value)
        }
        assertEquals(emptyList<Int>(), relays.published.map { it.second.kind })
        assertEquals(emptyList<NostrEvent>(), phone.waitingEvents())
        assertEquals(emptyList<String>(), phone.messages)

        // The same actions work once they are signed.
        fun collection() = phone.recipes.lists.value.firstOrNull { it.dTag == cookbook.name }
        actions.forEach { (what, action) ->
            action()
            until(what) {
                when (what) {
                    "rename" -> collection()?.title == "Pies"
                    "description" -> collection()?.summary == "For Sundays"
                    "cover" -> collection()?.coverCoord == cookbook.value(2)
                    else -> collection() == null
                }
            }
        }
        until("the deletion is sent") { relays.published.any { it.second.kind == 5 } }
    }

    @Test fun `on a connection that keeps dropping relays aren't asked over and over, and it stays unsent`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 3)
        val event = phone.waitingEvents().single()
        // Lost and back again after every time relays were asked.
        relays.requests.clear()
        var seen = 0
        phone.onFollowsDate = {
            if (comparisons() > seen) {
                seen = comparisons()
                runBlocking {
                    goOffline()
                    relays.all = Mode.ANSWERS
                    relays.pool.connectNow()
                    defaults.forEach { connectedTo(it) }
                }
            }
        }
        relays.all = Mode.ANSWERS
        relays.pool.connectNow()
        delay(12_000)
        val asked = comparisons()
        println("asked $asked times")
        // Five times right away, and then every 4 seconds here.
        assertTrue("$asked", asked in 5..8)
        assertNothingSent(follows)
        assertEquals(listOf(event), phone.waitingEvents())

        // The connection holds now, so the next try sends it.
        phone.onFollowsDate = {}
        until("sent") { hostsWith(event) == defaults }
    }

    @Test fun `a second change takes the place of one that is held back`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        // Connected, but nobody says what they have.
        relays.all = Mode.SILENT
        relays.pool.connectNow()
        withTimeout(10_000) { relays.pool.connectedCount.first { it >= defaults.size } }
        delay(300)
        phone.change(follows, 1, 2, 3, 4)
        val second = phone.waitingEvents().single()
        relays.all = Mode.DOWN
        goOffline()
        relays.all = Mode.SILENT
        relays.pool.connectNow()
        withTimeout(10_000) { relays.pool.connectedCount.first { it >= defaults.size } }
        assertNothingSent(follows)
        relays.all = Mode.ANSWERS
        until("sent") { hostsWith(second) == defaults }
        assertEquals(setOf(second.id), sentIds(follows))
    }

    @Test fun `one that was refused is tried again after the connection was lost`() = runBlocking {
        relays.takes = { _, _ -> false }
        val phone = phone()
        have(phone.me.signEvent(3, "", follows.tags(1), monday))
        phone.ask(3)
        phone.change(follows, 1, 2)
        val event = phone.waitingEvents().single()
        until("refused") { hostsWith(event) == defaults }
        delay(300)
        goOffline()
        relays.takes = { _, _ -> true }
        backOnline()
        until("taken") { phone.waitingEvents().isEmpty() }
        assertEquals(defaults, hostsWith(event))
    }

    /** Every relay loses its connection, and all are back. For a moment there is none. */
    private suspend fun allLostAndBack(meanwhile: suspend () -> Unit) {
        relays.all = Mode.DOWN
        // The last one is where [OwnListsPhone.ask] asks.
        (defaults + "relay.example.com").forEach(relays::drop)
        withTimeout(10_000) { relays.pool.connectedCount.first { it == 0 } }
        meanwhile()
        backOnline()
    }

    /**
     * The app is still giving one list to the relays when all connections are lost and back, so it can't
     * see that there was none for a moment. Another list, which they refused before that, goes out again.
     */
    @Test fun `what was refused is tried again after a lost connection the app was too busy to see`() = runBlocking {
        for (case in listOf("new account", "account with lists", "changed on another device")) {
            val isNew = case == "new account"
            relays.takes = { _, e -> if (e.kind == 3) false else null }
            val phone = phone()
            if (isNew) phone.own.startedNew(phone.pubkey) else {
                have(phone.me.signEvent(3, "", follows.tags(1, 2), monday))
                have(phone.me.signEvent(30000, "", friends.tags(1, 2), monday))
                phone.ask(3, 30000)
            }
            phone.change(friends, 1, 2, 3)
            val busyWith = phone.waitingEvents().single()
            until("$case: sent") { hostsWith(busyWith) == defaults }
            goOffline()
            val isBusy = AtomicBoolean()
            val goOn = CountDownLatch(1)
            relays.beforeGiven(lastGiven, busyWith.id) {
                isBusy.set(true)
                goOn.await(60, TimeUnit.SECONDS)
            }
            try {
                backOnline()
                until("$case: busy") { isBusy.get() }
                phone.change(follows, 1, 2, 3)
                val refused = phone.waitingEvents().single { it.kind == 3 }
                until("$case: refused") { hostsWith(refused) == defaults }
                delay(500)
                assertEquals(case, 1, times(refused, lastGiven))

                var asked = 0
                allLostAndBack {
                    asked = relays.asks(3)
                    if (case == "changed on another device") have(phone.me.signEvent(3, "", follows.tags(1, 2, 9), tuesday))
                }
                goOn.countDown()
                if (case == "changed on another device") {
                    until("$case: theirs stays") { follows.shown(phone) == follows.values(1, 2, 9) }
                    assertNothingSent(follows)
                } else {
                    until("$case: sent again") { hostsWith(refused) == defaults }
                    // Relays are asked first, unless nobody else can have changed anything.
                    assertEquals(case, !isNew, relays.asks(3) > asked)
                }
            } finally {
                goOn.countDown()
            }
            phone.close()
            relays.events.clear()
            relays.appRestarted()
            connect()
        }
    }

    @Test fun `a new account doesn't wait for an answer`() = runBlocking {
        val phone = phone()
        phone.own.startedNew(phone.pubkey)
        goOffline()
        phone.change(follows, 5)
        val event = phone.waitingEvents().single()
        relays.all = Mode.SILENT
        relays.pool.connectNow()
        until("sent") { hostsWith(event) == defaults }

        // Nor for the next try, after they refused it.
        goOffline()
        relays.takes = { _, _ -> false }
        relays.all = Mode.SILENT
        relays.pool.connectNow()
        until("refused") { defaults.all { times(event, it) >= 2 } }
        delay(500)
        goOffline()
        relays.published.clear()
        relays.all = Mode.SILENT
        relays.pool.connectNow()
        until("sent again") { hostsWith(event) == defaults }
    }

    @Test fun `it waits while another account is in use`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        val event = phone.waitingEvents().single()
        phone.signedIn = signer().pubkeyHex
        phone.own.accountChanges()
        backOnline()
        assertNothingSent(follows)
        phone.signedIn = phone.pubkey
        phone.own.accountChanges()
        phone.own.sendWaiting()
        until("sent") { event.id in sentIds(follows) }
    }

    // ---- saying that it waits (issue #593). Here the first retry comes after 4 seconds -----------

    /** The connection is back, but only with the first relay, which isn't enough to compare. */
    private suspend fun oneRelayBack() {
        defaults.drop(1).forEach { relays.modes[it] = Mode.DOWN }
        relays.all = Mode.ANSWERS
        relays.published.clear()
        relays.pool.connectNow()
        withTimeout(10_000) { relays.pool.connectedCount.first { it > 0 } }
    }

    @Test fun `it's said once that a change still waits, until everything was sent`() = runBlocking {
        relays.takes = { _, _ -> true }
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        delay(6_000)
        assertEquals("no connection", 0, phone.toldStillWaits.get())
        oneRelayBack()
        delay(3_000)
        assertEquals("not at once", 0, phone.toldStillWaits.get())
        until("told") { phone.toldStillWaits.get() == 1 }
        assertNothingSent(follows)

        // Not for more changes either.
        phone.change(follows, 1, 2, 3, 4)
        phone.change(follows, 1, 2, 3, 4, 5)
        delay(10_000)
        assertEquals(1, phone.toldStillWaits.get())
        assertTrue(phone.waitingEvents().isNotEmpty())

        goOffline()
        backOnline()
        until("sent") { phone.waitingEvents().isEmpty() }
        assertEquals(1, phone.toldStillWaits.get())

        // The next one that has to wait is news again.
        goOffline()
        phone.change(follows, 1, 2)
        oneRelayBack()
        until("told again") { phone.toldStillWaits.get() == 2 }
        assertNull(phone.own.replacedNotice.value)
    }

    @Test fun `nothing is said when enough relays are back in time`() = runBlocking {
        relays.takes = { _, _ -> true }
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        oneRelayBack()
        delay(1_000)
        backOnline()
        until("sent") { phone.waitingEvents().isEmpty() }
        delay(6_000)
        assertEquals(0, phone.toldStillWaits.get())
    }

    @Test fun `it isn't said without a connection, or when the first retry sends it`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        val opened = phone.restarted(online = false)
        opened.change(follows, 1, 2, 3, 4)
        delay(6_000)
        assertEquals("no connection", 0, opened.toldStillWaits.get())

        // They only say what they have from the first retry on. Nobody says yes to what is sent then.
        relays.all = Mode.SILENT
        connect()
        opened.own.sendWaiting()
        assertNothingSent(follows)
        relays.all = Mode.ANSWERS
        until("sent") { opened.waitingEvents().single().id in sentIds(follows) }
        delay(2_000)
        assertEquals("sent after all", 0, opened.toldStillWaits.get())
    }

    @Test fun `it isn't said about what the app did by itself, and a later change gets its own time`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3, automatic = true)
        oneRelayBack()
        delay(9_000)
        assertEquals("by itself", 0, phone.toldStillWaits.get())
        // By now the first one waits half a minute for its next try.
        phone.change(follows, 1, 2, 3, 4)
        delay(2_000)
        assertEquals("at once", 0, phone.toldStillWaits.get())
        until("told") { phone.toldStillWaits.get() == 1 }
    }

    @Test fun `a change made during the retry, or just before it, gets its own time`() = runBlocking {
        for (duringRetry in listOf(true, false)) {
            val (phone, _) = offlineSinceMonday(follows)
            have(phone.me.signEvent(30000, "", friends.tags(1, 2), monday))
            relays.all = Mode.ANSWERS
            connect()
            phone.ask(30000)
            goOffline()
            // These two wait, but there is nothing to say about what the app did by itself.
            phone.change(follows, 1, 2, 3, automatic = true)
            phone.change(friends, 1, 2, 3, automatic = true)
            oneRelayBack()
            delay(3_000)
            val asked = relays.asks(3)
            if (duringRetry) until("the retry has started") { relays.asks(3) > asked }
            phone.change(friends, 1, 2, 3, 4)
            delay(2_500)
            assertEquals("during: $duringRetry, too early", 0, phone.toldStillWaits.get())
            until("told") { phone.toldStillWaits.get() == 1 }
            phone.close()
            relays.modes.clear()
            relays.all = Mode.ANSWERS
            relays.events.clear()
            relays.appRestarted()
            connect()
        }
    }

    @Test fun `in another app it isn't said until the member is back, and that counts as the one time`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        oneRelayBack()
        relays.pool.inBackground = true
        // By now both tries of the app are over, and the next one is half a minute away.
        delay(12_000)
        assertEquals("away", 0, phone.toldStillWaits.get())
        relays.pool.inBackground = false
        delay(5_000)
        assertEquals("back", 1, phone.toldStillWaits.get())
        relays.pool.inBackground = true
        relays.pool.inBackground = false
        delay(3_000)
        assertEquals(1, phone.toldStillWaits.get())
    }

    @Test fun `it isn't said to a member who is back when it can be sent by then`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        val opened = phone.restarted(online = false)
        relays.all = Mode.SILENT
        connect()
        opened.own.sendWaiting()
        relays.pool.inBackground = true
        // By now both tries of the app are over, and the next one is half a minute away.
        delay(12_000)
        assertNothingSent(follows)
        relays.all = Mode.ANSWERS
        relays.pool.inBackground = false
        until("sent") { opened.waitingEvents().single().id in sentIds(follows) }
        delay(2_000)
        assertEquals(0, opened.toldStillWaits.get())
    }

    /** After half a minute away, every relay is connected anew as the member comes back. */
    @Test fun `it isn't said to a member who is back when the new connections send it`() = runBlocking {
        for (whileAsking in listOf(false, true)) {
            val (phone, _) = offlineSinceMonday(follows)
            phone.change(follows, 1, 2, 3)
            val opened = phone.restarted(online = false)
            relays.all = Mode.SILENT
            connect()
            opened.own.sendWaiting()
            relays.pool.inBackground = true
            // By now both tries of the app are over, and the next one is half a minute away.
            delay(12_000)
            assertNothingSent(follows)
            relays.all = Mode.ANSWERS
            if (whileAsking) relays.silentKind = 3
            val asked = relays.asks(3)
            relays.pool.inBackground = false
            if (whileAsking) {
                until("asked") { relays.asks(3) > asked }
                relays.silentKind = null
            }
            relays.pool.forceReconnectAll()
            until("sent") { opened.waitingEvents().single().id in sentIds(follows) }
            delay(2_000)
            assertEquals("while asking: $whileAsking", 0, opened.toldStillWaits.get())
            opened.close()
            relays.events.clear()
            relays.appRestarted()
            connect()
        }
    }

    @Test fun `it's said to a member who is back when the new connections can't send it either`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        oneRelayBack()
        relays.pool.inBackground = true
        delay(12_000)
        assertEquals("away", 0, phone.toldStillWaits.get())
        relays.pool.inBackground = false
        relays.pool.forceReconnectAll()
        until("told") { phone.toldStillWaits.get() == 1 }
        delay(3_000)
        assertEquals(1, phone.toldStillWaits.get())
        assertNothingSent(follows)
    }

    @Test fun `it isn't said when a relay comes back during the retry and gets it right after`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        val opened = phone.restarted(online = false)
        val event = opened.waitingEvents().single()
        relays.all = Mode.SILENT
        connect()
        opened.own.sendWaiting()
        assertNothingSent(follows)
        // The retry after 4 seconds passes the last relay over, as it has a new connection by then.
        val isBack = AtomicBoolean()
        relays.beforeGiven(firstGiven, event.id) {
            runBlocking { reconnect(lastGiven) }
            isBack.set(true)
        }
        relays.all = Mode.ANSWERS
        until("the last relay is back") { isBack.get() }
        until("sent to it too") { times(event, lastGiven) > 0 }
        delay(2_000)
        assertEquals(0, opened.toldStillWaits.get())
    }

    @Test fun `it isn't said to another account`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        oneRelayBack()
        phone.signedIn = signer().pubkeyHex
        phone.own.accountChanges()
        delay(8_000)
        assertEquals(0, phone.toldStillWaits.get())
        phone.signedIn = phone.pubkey
        phone.own.accountChanges()
        phone.own.sendWaiting()
        until("told") { phone.toldStillWaits.get() == 1 }
    }

    @Test fun `it isn't said about a change that another device's version took the place of`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 3)
        have(phone.me.signEvent(3, "", follows.tags(1, 2, 9), tuesday))
        oneRelayBack()
        delay(1_000)
        backOnline()
        until("dialog") { phone.own.replacedNotice.value != null }
        delay(6_000)
        assertEquals(0, phone.toldStillWaits.get())
    }

    // ---- changed somewhere else ---------------------------------------------------

    @Test fun `a version from another device stays, also when this phone's is newer`() = eachCase { case ->
        val (phone, _) = offlineSinceMonday(case)
        phone.change(case, 1, 3)
        have(phone.me.signEvent(case.kind, "", case.tags(1, 2, 9), tuesday))

        var opened = phone.restarted()
        opened.own.sendWaiting()
        assertNothingSent(case)
        assertEquals("$case", emptyList<NostrEvent>(), opened.waitingEvents())
        assertEquals("$case", case.values(1, 2, 9), case.shown(opened))
        val told = opened.own.replacedNotice.value
        assertTrue("$case: $told", told!!.contains("changed somewhere else, so the changes you made on this phone weren't saved."))

        if (case.kind == 30001) assertTrue("$case: $told", told.startsWith("Your list \"Saved\" was "))
        if (case.kind == 30000) assertTrue("$case: $told", told.startsWith("Your list \"friends\" was "))

        // It's told until OK is tapped.
        opened = opened.restarted(online = false)
        opened.own.sendWaiting()
        assertEquals("$case", told, opened.own.replacedNotice.value)
        opened.own.replacedNoticeSeen()
        assertNull("$case", opened.own.replacedNotice.value)
        opened = opened.restarted()
        opened.own.sendWaiting()
        assertNull("$case", opened.own.replacedNotice.value)
        if (case.kind != 30001) assertEquals("$case: after a restart", case.values(1, 2, 9), case.shown(opened))

        // And the next change is made from that version.
        opened.ask(case.kind)
        opened.change(case, 1, 2, 9, 3)
        until("$case next") { sentIds(case).size == 1 }
    }

    @Test fun `a later version from another device stays too`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 3)
        have(phone.me.signEvent(3, "", follows.tags(1, 2, 9), now + 500))
        val opened = phone.restarted()
        opened.ask(3)
        opened.own.sendWaiting()
        assertNothingSent(follows)
        assertEquals(follows.values(1, 2, 9), follows.shown(opened))
        assertTrue(opened.own.replacedNotice.value!!.startsWith("Your follows were changed"))
    }

    @Test fun `a change after the app was opened again is made from the version that stays`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 3)
        // Another one without a connection doesn't go out by itself when that is back.
        val offline = phone.restarted(online = false)
        offline.change(follows, 1, 3, 4)
        have(phone.me.signEvent(3, "", follows.tags(1, 2, 9), tuesday))
        relays.all = Mode.ANSWERS
        relays.pool.connectNow()
        until("told") { offline.own.replacedNotice.value != null }
        assertNothingSent(follows)

        offline.actions.toggleFollow(follows.value(7))
        until("sent") { sentIds(follows).size == 1 }
        assertEquals(follows.values(1, 2, 9, 7), follows.shown(offline))
    }

    @Test fun `a change made before the waiting one was compared is made from the version that stays`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 3)
        have(phone.me.signEvent(3, "", follows.tags(1, 2, 9), tuesday))
        val opened = phone.restarted(online = false)
        relays.all = Mode.SILENT
        connect()
        opened.own.sendWaiting()
        assertEquals(follows.values(1, 3), follows.shown(opened))

        relays.all = Mode.ANSWERS
        opened.actions.toggleFollow(follows.value(7))
        until("sent") { sentIds(follows).isNotEmpty() }
        assertEquals(follows.values(1, 2, 9, 7), follows.shown(opened))
        assertEquals(1, sentIds(follows).size)
        assertTrue(opened.own.replacedNotice.value!!.startsWith("Your follows were changed"))
    }

    @Test fun `a list that was deleted somewhere else isn't sent`() = eachCase(LIST_CASES.filter { it.name.isNotEmpty() }) { case ->
        val (phone, _) = offlineSinceMonday(case)
        phone.change(case, 1, 2, 3)
        have(phone.me.signEvent(5, "", Nip09.buildAddressableDeletionTags(case.kind, phone.pubkey, case.name), tuesday))
        val opened = phone.restarted()
        opened.own.sendWaiting()
        assertNothingSent(case)
        assertEquals("$case", emptyList<NostrEvent>(), opened.waitingEvents())
        assertEquals("$case", emptySet<String>(), case.shown(opened))
        assertTrue("$case", opened.own.replacedNotice.value!!.contains("was deleted somewhere else"))
    }

    @Test fun `a list the member deletes here doesn't go out any more`() = runBlocking {
        val (phone, _) = offlineSinceMonday(friends)
        phone.change(friends, 1, 2, 3)
        phone.crud.deleteList("friends")
        until("gone") { phone.waitingEvents().isEmpty() }
        val opened = phone.restarted()
        opened.own.sendWaiting()
        assertNothingSent(friends)
        assertNull(opened.own.replacedNotice.value)
    }

    @Test fun `a list deleted here right after the app was opened doesn't come back`() = runBlocking {
        for (relaysHaveIt in listOf(false, true)) {
            val (phone, _) = offlineSinceMonday(friends)
            phone.change(friends, 1, 2, 3)
            phone.storage.readMs = 500
            val opened = phone.restarted(online = false)
            opened.crud.deleteList("friends")
            until("deleted") { opened.lists.getList(opened.pubkey, "friends") == null && opened.waitingEvents().isEmpty() }
            if (relaysHaveIt) have(phone.me.signEvent(5, "", Nip09.buildAddressableDeletionTags(30000, phone.pubkey, "friends"), now))
            backOnline()
            opened.own.sendWaiting()
            assertNothingSent(friends)
            assertEquals("$relaysHaveIt", emptySet<String>(), friends.shown(opened))
            assertNull("$relaysHaveIt", opened.own.replacedNotice.value)
            opened.close()
        }
    }

    /** Does [meanwhile] once the relays were asked what they have of [case], before they answer. */
    /** Relays don't answer until [meanwhile] is over. Returns whether the app was still waiting for all of them then. */
    private suspend fun whileComparing(case: ListCase, meanwhile: suspend () -> Unit): Boolean {
        relays.silentKind = case.kind
        relays.asked.clear()
        relays.closed.clear()
        backOnline()
        until("$case asked") { defaults.all { relays.asks(case.kind, it) > 0 } }
        meanwhile()
        relays.silentKind = null
        val isWaiting = relays.closed.none { it.second.startsWith("own-${case.kind}-") }
        defaults.forEach { relays.answerOpen(it, "own-${case.kind}-") }
        return isWaiting
    }

    @Test fun `a list the member deletes while it's compared doesn't come back`() = eachCase(listOf(friends, cookbook)) { case ->
        relays.appliesDeletions = true
        for (afterRestart in listOf(false, true)) {
            val (before, _) = offlineSinceMonday(case)
            before.change(case, 1, 2, 3)
            val event = before.waitingEvents().single()
            val phone = if (afterRestart) before.restarted(online = false) else before
            relays.takes = { _, e -> e.kind == 5 }
            whileComparing(case) {
                assertEquals("$case", listOf(event), phone.waitingEvents())
                if (case.kind == 30000) phone.crud.deleteList(case.name) else assertTrue(phone.recipes.deleteList(case.name))
                until("$case deleted") { phone.waitingEvents().isEmpty() && case.shown(phone).isEmpty() }
            }
            delay(1_000)
            assertNothingSent(case)
            assertEquals("$case, $afterRestart", emptySet<String>(), case.shown(phone))
            assertNull("$case, $afterRestart", phone.own.replacedNotice.value)

            // Nor when the app is opened the next time.
            val opened = phone.restarted()
            opened.ask(case.kind)
            opened.own.sendWaiting()
            assertNothingSent(case)
            assertEquals("$case, $afterRestart: opened again", emptySet<String>(), case.shown(opened))
            opened.close()
            relays.events.clear()
            relays.takes = { _, _ -> null }
            relays.appRestarted()
            connect()
        }
    }

    @Test fun `a list deleted while its own private part is read doesn't go out`() = runBlocking {
        val (phone, _) = offlineSinceMonday(friends)
        val me = phone.me
        val reads = java.util.concurrent.atomic.AtomicInteger()
        var declines = true
        phone.signer = object : NostrSigner by me {
            override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String): String {
                if (declines) error("declined")
                reads.incrementAndGet()
                delay(1_500)
                return me.nip44Decrypt(ciphertext, peerPubkeyHex)
            }
        }
        val private = me.nip44Encrypt(Nip51.buildPrivateContent(listOf(listOf("p", friends.value(9)))), me.pubkeyHex)
        assertEquals(Result.DONE, phone.own.edit(me, 30000, "friends") { Draft(friends.tags(1, 2, 3), private) })
        // The signer app opens it only once the relays were asked, so it's shown from there.
        whileComparing(friends) { declines = false }
        until("read") { reads.get() > 0 }
        phone.crud.deleteList("friends")
        until("deleted") { phone.waitingEvents().isEmpty() }
        delay(2_500)
        assertNothingSent(friends)
        assertEquals(emptySet<String>(), friends.shown(phone))
    }

    @Test fun `a list deleted while another device's version is read isn't shown again`() = runBlocking {
        for (isNew in listOf(false, true)) {
            val phone = if (isNew) phone().also { assertTrue(it.own.learn(it.pubkey, 30000, "friends")); goOffline() } else offlineSinceMonday(friends).first
            phone.change(friends, 1, 2, 3)
            val me = phone.me
            val private = me.nip44Encrypt(Nip51.buildPrivateContent(listOf(listOf("p", friends.value(9)))), me.pubkeyHex)
            have(me.signEvent(30000, private, listOf(listOf("d", "friends")), tuesday))
            val reads = java.util.concurrent.atomic.AtomicInteger()
            phone.signer = object : NostrSigner by me {
                override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String): String {
                    reads.incrementAndGet()
                    delay(1_500)
                    return me.nip44Decrypt(ciphertext, peerPubkeyHex)
                }
            }
            backOnline()
            until("read") { reads.get() > 0 }
            phone.crud.deleteList("friends")
            until("deleted") { phone.waitingEvents().isEmpty() }
            delay(2_500)
            assertNothingSent(friends)
            assertEquals("$isNew", emptySet<String>(), friends.shown(phone))
            assertNull("$isNew", phone.own.replacedNotice.value)

            // A relay that still has it changes nothing, and a signer app isn't asked about it.
            val before = reads.get()
            have(me.signEvent(30000, private, listOf(listOf("d", "friends")), tuesday - 60))
            phone.ask(30000)
            assertEquals("$isNew", before, reads.get())
            assertEquals("$isNew", emptySet<String>(), friends.shown(phone))
            phone.close()
        }
    }

    @Test fun `nothing is said about what the app did by itself, or when both are the same`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 3, automatic = true)
        have(phone.me.signEvent(3, "", follows.tags(1, 2, 9), tuesday))
        var opened = phone.restarted()
        opened.own.sendWaiting()
        assertEquals(emptyList<NostrEvent>(), opened.waitingEvents())
        assertNull(opened.own.replacedNotice.value)

        goOffline()
        opened.change(follows, 1, 4)
        have(phone.me.signEvent(3, "", follows.tags(1, 4), tuesday + 5))
        opened = opened.restarted()
        opened.own.sendWaiting()
        assertEquals(emptyList<NostrEvent>(), opened.waitingEvents())
        assertNull(opened.own.replacedNotice.value)
        assertNothingSent(follows)
    }

    @Test fun `a profile changed on another device stays as it is`() = runBlocking {
        fun about(text: String) = """{"name":"me","about":"$text"}"""
        val phone = phone()
        have(phone.me.signEvent(0, about("monday"), emptyList(), monday))
        phone.ask(0)
        goOffline()
        assertEquals(Result.DONE, phone.own.edit(phone.me, 0) { Draft(emptyList(), about("wednesday")) })
        have(phone.me.signEvent(0, about("tuesday"), emptyList(), tuesday))
        val opened = phone.restarted()
        opened.own.sendWaiting()
        delay(300)
        assertEquals(emptyList<String>(), relays.published.map { it.second.content })
        assertEquals("tuesday", opened.profiles.get(opened.pubkey)?.about)
        assertTrue(opened.own.replacedNotice.value!!.startsWith("Your profile was changed"))
    }

    // ---- while it can't be told ---------------------------------------------------

    @Test fun `while relays don't say what they have it waits`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        val event = phone.waitingEvents().single()
        val opened = phone.restarted(online = false)
        relays.all = Mode.SILENT
        connect()
        opened.own.sendWaiting()
        assertNothingSent(follows)
        assertEquals(follows.values(1, 2, 3), follows.shown(opened))

        // The connection stayed, so this is tried again by itself.
        relays.all = Mode.ANSWERS
        until("sent") { event.id in sentIds(follows) }
    }

    @Test fun `one relay with the version it was made from isn't enough while the others are missing`() = runBlocking {
        // The phone knows which relays the account saves to, so only this list is in doubt.
        val me = signer()
        have(me.signEvent(10002, "", RelayConfig.DEFAULTS.map { listOf("r", it.url) }, monday))
        val before = phone(me)
        before.ask(10002)
        before.close()
        val (phone, first) = offlineSinceMonday(follows, me, before.storage)
        phone.change(follows, 1, 2, 3)
        relays.events.clear()
        relays.events += "nos.lol" to first
        for (host in listOf("relay.primal.net", "relay.nostr.net")) {
            relays.events += host to phone.me.signEvent(3, "", follows.tags(1, 2, 9), tuesday)
            relays.modes[host] = Mode.SILENT
        }
        val opened = phone.restarted(online = false)
        relays.all = Mode.ANSWERS
        connect()
        opened.own.sendWaiting()
        assertNothingSent(follows)
        assertEquals(1, opened.waitingEvents().size)
        assertNull(opened.own.replacedNotice.value)
    }

    @Test fun `it goes out over an older version than it was made from, once no relay is missing`() = eachCase { case ->
        val (phone, _) = offlineSinceMonday(case)
        phone.change(case, 1, 2, 3)
        val event = phone.waitingEvents().single()
        // Only the relay that doesn't answer has Monday's.
        relays.events.clear()
        have(phone.me.signEvent(case.kind, "", case.tags(8), monday - 50))
        var opened = phone.restarted(online = false)
        relays.all = Mode.ANSWERS
        relays.modes["relay.nostr.net"] = Mode.SILENT
        connect()
        opened.own.sendWaiting()
        assertNothingSent(case)
        assertEquals("$case", 1, opened.waitingEvents().size)
        assertEquals("$case", case.values(1, 2, 3), case.shown(opened))

        relays.modes.clear()
        opened = opened.restarted()
        opened.own.sendWaiting()
        until("$case sent") { event.id in sentIds(case) }
        assertEquals("$case", setOf(event.id), sentIds(case))
        assertEquals("$case", case.values(1, 2, 3), case.shown(opened))
        assertNull("$case", opened.own.replacedNotice.value)
    }

    @Test fun `a list from years ago on a relay the member moved to doesn't take the place of this one`() = runBlocking {
        val phone = phone()
        val me = phone.me
        have(me.signEvent(10002, "", listOf(listOf("r", "wss://new.example.com")), monday))
        phone.ask(10002)
        relays.events += "new.example.com" to me.signEvent(3, "", follows.tags(1), monday - 90_000_000)
        relays.events += "old.example.com" to me.signEvent(3, "", follows.tags(1, 2, 3, 4, 5, 6, 7), monday)
        phone.ask(3, from = "wss://old.example.com")
        goOffline()
        phone.change(follows, 1, 2, 3, 4, 5, 6, 7, 8)
        val event = phone.waitingEvents().single()

        val opened = phone.restarted()
        opened.own.sendWaiting()
        until("sent") { event.id in sentIds(follows) }
        assertEquals(follows.values(1, 2, 3, 4, 5, 6, 7, 8), follows.shown(opened))
        assertNull(opened.own.replacedNotice.value)

        // And the next change is made from all of them.
        opened.actions.toggleFollow(follows.value(9))
        until("next") { sentIds(follows).size == 2 }
        assertEquals(follows.values(1, 2, 3, 4, 5, 6, 7, 8, 9), follows.shown(opened))
    }

    @Test fun `a version whose private part can't be read doesn't take the place of this one yet`() = runBlocking {
        val phone = phone()
        val me = phone.me
        suspend fun private(vararg n: Int, at: Long) = me.signEvent(
            30000, me.nip44Encrypt(Nip51.buildPrivateContent(n.map { listOf("p", friends.value(it)) }), me.pubkeyHex), listOf(listOf("d", "friends")), at,
        )
        have(private(1, 2, at = monday))
        phone.ask(30000)
        goOffline()
        phone.crud.addToList("friends", friends.value(3))
        until("changed") { phone.waitingEvents().isNotEmpty() }
        until("shown") { friends.shown(phone) == friends.values(1, 2, 3) }
        have(private(1, 9, at = tuesday))

        var opened = phone.restarted(online = false)
        opened.signer = object : NostrSigner by me { override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String): String = error("declined") }
        relays.all = Mode.ANSWERS
        connect()
        opened.own.sendWaiting()
        assertEquals(friends.values(1, 2, 3), friends.shown(opened))
        assertEquals(1, opened.waitingEvents().size)
        assertNothingSent(friends)

        opened = opened.restarted()
        opened.own.sendWaiting()
        assertEquals(friends.values(1, 9), friends.shown(opened))
        assertEquals(emptyList<NostrEvent>(), opened.waitingEvents())
        assertNothingSent(friends)
    }

    // ---- accounts and storage -------------------------------------------------------

    @Test fun `nothing is sent or shown while another account is in use, and it's gone once this one is removed`() = runBlocking {
        val (phone, _) = offlineSinceMonday(follows)
        phone.change(follows, 1, 2, 3)
        val event = phone.waitingEvents().single()
        val opened = phone.restarted(online = false)
        opened.signedIn = signer().pubkeyHex
        relays.all = Mode.ANSWERS
        connect()
        opened.own.sendWaiting()
        assertNothingSent(follows)
        assertEquals(1, opened.waitingEvents().size)

        opened.own.accountChanges()
        opened.signedIn = opened.pubkey
        opened.own.sendWaiting()
        until("sent") { event.id in sentIds(follows) }

        opened.own.forget(opened.pubkey)
        until("erased") { opened.storage.waiting.isEmpty() }
        val again = opened.restarted()
        again.own.sendWaiting()
        assertNothingSent(follows)
    }

    @Test fun `what was sent without an answer is sent again when its account comes back`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(3, "", follows.tags(1), monday))
        phone.ask(3)
        phone.change(follows, 1, 2)
        val event = phone.waitingEvents().single()
        until("sent") { event.id in sentIds(follows) }
        delay(300)
        relays.published.clear()

        // Still the same account: the relay pool takes care of it.
        phone.own.sendWaiting()
        assertNothingSent(follows)

        phone.signedIn = signer().pubkeyHex
        phone.own.accountChanges()
        phone.own.sendWaiting()
        assertNothingSent(follows)

        phone.signedIn = phone.pubkey
        phone.own.accountChanges()
        phone.own.sendWaiting()
        until("sent again") { event.id in sentIds(follows) }
        assertEquals(setOf(event.id), sentIds(follows))
    }

    @Test fun `a phone that can't keep it still sends it`() = runBlocking {
        val phone = phone()
        phone.storage.isFull = true
        have(phone.me.signEvent(3, "", follows.tags(1), monday))
        phone.ask(3)
        phone.change(follows, 1, 2)
        until("sent") { sentIds(follows).size == 1 }
        assertEquals(emptyMap<String, String>(), phone.storage.waiting.toMap())
    }

    @Test fun `a file that can't be read is left alone`() = runBlocking {
        val storage = PhoneStorage()
        val me = signer()
        storage.waiting[me.pubkeyHex] = "not ours"
        val phone = phone(me, storage)
        have(me.signEvent(3, "", follows.tags(1), monday))
        phone.ask(3)
        phone.change(follows, 1, 2)
        until("sent") { sentIds(follows).size == 1 }
        assertEquals("not ours", storage.waiting[me.pubkeyHex])
    }

    @Test fun `several lists at once are all kept`() = runBlocking {
        val phone = phone()
        // The blocked ones are the relays this account saves to, so those two can't go together here.
        val kinds = LIST_CASES.filter { it.kind != 30001 && it.kind != 10006 }
        for (case in kinds) have(phone.me.signEvent(case.kind, "", case.tags(1), monday))
        phone.ask(*kinds.map { it.kind }.toIntArray())
        goOffline()
        kinds.map { async(Dispatchers.Default) { phone.change(it, 1, 2) } }.awaitAll()
        val events = phone.waitingEvents().map { it.id }.toSet()
        assertEquals(kinds.size, events.size)
        val opened = phone.restarted()
        opened.own.sendWaiting()
        until("all sent") { relays.published.map { it.second.id }.toSet() == events }
    }

    // ---- what the member reads --------------------------------------------------------

    @Test fun `what is said`() {
        fun list(kind: Int, title: String = "", deleted: Boolean = false) = ReplacedList(kind, title, title, deleted)
        fun said(vararg lists: ReplacedList): List<String> {
            var left = lists.toList()
            return generateSequence {
                val next = OwnLists.nextReplaced(left)
                left = left - next.toSet()
                OwnLists.replacedMessage(next)
            }.toList()
        }
        val rest = "changed somewhere else, so the changes you made on this phone weren't saved. If you still want them, please make them again."
        assertEquals(listOf("Your follows were $rest"), said(list(3)))
        assertEquals(listOf("Your profile was $rest"), said(list(0)))
        assertEquals(listOf("Your list \"Bakers\" was $rest"), said(list(30000, "Bakers")))
        assertEquals(listOf("Your profile, follows and bookmarks were $rest"), said(list(10003), list(0), list(3)))
        assertEquals(
            listOf("Your list \"Bakers\" was deleted somewhere else, so the changes you made on this phone weren't saved."),
            said(list(30000, "Bakers", deleted = true)),
        )
        assertEquals(
            listOf("Your follows were $rest", "Your list \"Bakers\" was $rest", "Your list \"Soups\" was $rest"),
            said(list(30000, "Bakers"), list(3), list(30001, "Soups")),
        )
        assertEquals(emptyList<String>(), said())
    }
}
