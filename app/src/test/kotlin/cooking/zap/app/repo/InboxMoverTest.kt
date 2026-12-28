package cooking.zap.app.repo

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.FakeRelays.Mode
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.OwnRecordRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.InboxMover.Need
import cooking.zap.app.repo.InboxMover.Notice
import cooking.zap.app.repo.InboxMover.Problem
import cooking.zap.app.repo.InboxMover.SeenList
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The inbox list says where everyone else sends this cook's private messages, so a wrong edit
 * loses messages silently. Runs the real mover and relay pool against relays in this test.
 */
class InboxMoverTest {
    @get:Rule val limit: Timeout = Timeout.seconds(60)

    private val keys = Keys.generate()
    private val me = LocalSigner(keys.privkey, keys.pubkey)
    /** A signer app, which may ask the cook to approve each request. */
    private class SignerApp(private val inner: NostrSigner, var declines: Boolean = false) : NostrSigner by inner {
        var asked = 0
        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
            asked++
            if (declines) throw SignerCancelledException("no")
            return inner.signEvent(kind, content, tags, createdAt)
        }
    }

    private val relays = FakeRelays()
    private var signedIn = me.pubkeyHex
    private var local = emptyList<String>()
    /** The newest list the phone has seen. */
    private var seen: SeenList? = null
    /** [local] came from a list whose signature was checked. An earlier version saved it without. */
    private var checked = true
    private var emptied = false
    private val saved = ArrayList<NostrEvent>()
    private val mover = mover(knownRelaysOf = me.pubkeyHex)

    private fun mover(knownRelaysOf: String?) = InboxMover(
        relays.pool, relays.outboxRouter(knownRelaysOf),
        userReadRelaysProvider = { emptyList() },
        getUserPubkey = { signedIn },
        localRelays = { local },
        listSeen = { seen.takeIf { checked } },
        onSaved = { saved += it; local = Nip51.parseRelaySet(it); seen = SeenList(local, it.created_at); checked = true },
        onDeclined = { local = it },
        readTimeouts = OwnRecordReader.Timeouts(connectMs = 500, silentMs = 500, slowGraceMs = 200, downGraceMs = 100),
        confirmMs = 700,
        retryMs = emptyList(),
        isChecked = { checked },
        wasEmptied = { emptied },
    )

    init {
        relays.takes = { _, _ -> true }
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
    }

    @After fun tearDown() = relays.close()

    private val closed = RelayConfig.CLOSED_INBOX_RELAY
    private val ours = RelayConfig.INBOX_RELAY
    private val other = "wss://inbox.example.com"
    private val oursHost = ours.removePrefix("wss://")
    private fun relay(url: String) = listOf("relay", url)

    private suspend fun has(vararg tags: List<String>, on: String = "*", at: Long = 1_700_000_000) =
        me.signEvent(Nip51.KIND_DM_RELAYS, "", tags.toList(), at).also { relays.events += on to it }

    private fun lists() = relays.published.filter { it.second.kind == Nip51.KIND_DM_RELAYS }

    /** Saving is done once one relay has the list. The others get it at about the same time. */
    private suspend fun awaitListOn(hosts: List<String>) {
        withTimeoutOrNull(5_000) { while (!lists().map { it.first }.containsAll(hosts)) delay(10) }
        assertEquals("didn't get the list", emptyList<String>(), hosts - lists().map { it.first }.toSet())
    }

    // ---- no list ------------------------------------------------------------

    @Test fun `an account without a list gets our relay`() = runBlocking {
        mover.check(me)
        assertEquals(listOf(relay(ours)), saved.single().tags)
        awaitListOn(RelayConfig.DEFAULTS.map { it.url.removePrefix("wss://") }) // the cook's own relays
    }

    @Test fun `relays that don't answer never mean there is no list`() = runBlocking {
        for (mode in listOf(Mode.SILENT, Mode.REFUSES)) {
            relays.all = mode
            mover.check(me)
        }
        assertEquals(emptyList<Any>(), lists())
        assertEquals(emptyList<Any>(), saved)
    }

    @Test fun `one answer out of three isn't enough`() = runBlocking {
        relays.modes["nos.lol"] = Mode.SILENT
        relays.modes["relay.primal.net"] = Mode.SILENT
        mover.check(me)
        assertEquals(emptyList<Any>(), lists())
    }

    /** On a new phone. Their list may be on relays that only their relay list names. */
    @Test fun `not knowing which relays are theirs never means there is no list`() = runBlocking {
        relays.silentKind = 10002
        mover(knownRelaysOf = null).check(me)
        assertEquals(emptyList<Any>(), lists())
    }

    @Test fun `a list from another app is kept, and used here`() = runBlocking {
        val theirs = has(relay(other))
        mover.check(me)
        assertEquals(emptyList<Any>(), lists())
        assertEquals(listOf(theirs), saved)
    }

    @Test fun `a list the cook emptied stays empty`() = runBlocking {
        has()
        mover.check(me)
        assertEquals(emptyList<Any>(), lists())
    }

    @Test fun `our relay isn't given to anyone while it's down`() = runBlocking {
        relays.modes[oursHost] = Mode.DOWN
        mover.check(me)
        assertEquals(emptyList<Any>(), lists())
        assertEquals(emptyList<String>(), local)
    }

    @Test fun `someone who declines the new list isn't asked at the next start`() = runBlocking {
        val app = SignerApp(me, declines = true)
        repeat(3) { mover.check(app) }
        assertEquals(1, app.asked)
        assertEquals("nor for a login to test our relay", emptyList<Any>(), relays.published)
        assertEquals("read here, as before", listOf(ours), local)
    }

    @Test fun `an account whose list was emptied on another phone isn't given a new one`() = runBlocking {
        seen = SeenList(listOf(closed), 1_700_000_000)
        mover.check(me)
        assertEquals(emptyList<Any>(), lists())
    }

    // ---- moving -------------------------------------------------------------

    @Test fun `someone with only the closed inbox is moved, and the rest of the list stays`() = runBlocking {
        val old = has(listOf("alt", "mine"), relay(closed), at = System.currentTimeMillis() / 1000 + 500)
        local = listOf(closed)
        mover.check(me)
        val list = saved.single()
        assertEquals(listOf(listOf("alt", "mine"), relay(ours)), list.tags)
        assertTrue("newer than the old one", list.created_at > old.created_at)
        assertTrue(list.verifySignature())
        // The test message went only to our relay, for this cook, with an end date.
        val (host, test) = relays.published.single { it.second.kind == 1059 }
        assertEquals(oursHost, host)
        // Our website looks it up on purplepag.es, and may have saved the old one there.
        awaitListOn(listOf("purplepag.es"))
        assertTrue(test.tags.any { it == listOf("p", me.pubkeyHex) } && test.tags.any { it[0] == "expiration" })
    }

    private fun staysPut(oursIs: Mode) = runBlocking {
        has(relay(closed))
        local = listOf(closed)
        relays.modes[oursHost] = oursIs
        mover.check(me)
        assertEquals(emptyList<Any>(), lists())
        assertEquals(listOf(closed), local)
    }

    @Test fun `nothing changes while our relay is down`() = staysPut(Mode.DOWN)

    @Test fun `trying again works as soon as our relay is back`() = runBlocking {
        has(relay(closed))
        local = listOf(closed)
        relays.modes[oursHost] = Mode.DOWN
        mover.moveNow(me)
        assertEquals(Notice.Offer(others = false, Problem.RELAY_FAILED), mover.notice.value)
        relays.modes.remove(oursHost)
        mover.moveNow(me)
        assertEquals(Notice.Moved, mover.notice.value)
        assertEquals(listOf(relay(ours)), saved.single().tags)
    }

    /** Our relay repeats one challenge per connection, which the pool ignores. */
    @Test fun `trying again asks for the login again after it was declined`() = runBlocking {
        has(relay(closed))
        local = listOf(closed)
        relays.wantsLogin += oursHost
        var asked = 0
        var declines = true
        relays.pool.setAuthSigner { relay, challenge ->
            asked++
            if (declines) throw SignerCancelledException("no")
            me.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        mover.moveNow(me)
        assertEquals(Notice.Offer(others = false, Problem.RELAY_FAILED), mover.notice.value)
        assertEquals(1, asked)
        declines = false
        mover.moveNow(me)
        assertEquals(Notice.Moved, mover.notice.value)
        assertEquals(2, asked)
    }

    /** It takes messages, but never gives any back. */
    @Test fun `nothing changes until our relay gives a message back`() = staysPut(Mode.SILENT)

    @Test fun `nothing changes when too few relays answered to know the list`() = runBlocking {
        has(relay(closed))
        local = listOf(closed)
        RelayConfig.DEFAULTS.drop(1).forEach { relays.modes[it.url.removePrefix("wss://")] = Mode.SILENT }
        mover.moveNow(me)
        assertEquals(emptyList<Any>(), lists())
        assertEquals(Notice.Offer(others = false, Problem.LIST_UNKNOWN), mover.notice.value)
    }

    @Test fun `it isn't saved until a public relay has it`() = runBlocking {
        has(relay(closed))
        local = listOf(closed)
        relays.takes = { host, _ -> host == oursHost || host == "auth.nostr1.com" }
        mover.moveNow(me)
        assertEquals(emptyList<Any>(), saved)
        assertEquals(listOf(closed), local)
        assertEquals(Notice.Offer(others = false, Problem.NOT_SAVED), mover.notice.value)
        assertTrue("our relay would hide that the move failed", lists().none { it.first == oursHost })
    }

    @Test fun `a newer list from another app wins over what this phone remembers`() = runBlocking {
        has(relay(closed), at = 1_700_000_000)
        for ((at, host) in listOf("nos.lol", "purplepag.es").withIndex()) {
            val newer = has(relay(other), on = host, at = 1_700_000_100L + at)
            local = listOf(closed)
            mover.check(me)
            assertEquals(emptyList<Any>(), lists())
            assertEquals(newer, saved.last())
        }
    }

    /** The relay with the newer list doesn't answer, and the others still have the old one. */
    @Test fun `an older list never replaces one this phone has seen`() = runBlocking {
        has(relay(closed), at = 1_700_000_000)
        local = listOf(other, closed)
        seen = SeenList(local, 1_700_000_100)
        mover.check(me)
        assertEquals(Notice.Hidden, mover.notice.value)
        mover.moveNow(me)
        assertEquals(Notice.Offer(others = false, Problem.LIST_UNKNOWN), mover.notice.value)
        assertEquals(emptyList<Any>(), lists())
        assertEquals(listOf(other, closed), local)
    }

    @Test fun `a list only this phone still has keeps its other inboxes, and is replaced by a newer one`() = runBlocking {
        local = listOf(other, closed)
        val before = System.currentTimeMillis() / 1000 + 500
        seen = SeenList(local, before)
        mover.check(me)
        assertEquals(Notice.Offer(others = true), mover.notice.value)
        mover.moveNow(me)
        assertEquals(listOf(relay(other), relay(ours)), saved.single().tags)
        assertTrue(saved.single().created_at > before)
    }

    /** While another account was in use, the phone saw a newer list from this one. No relay has any now. */
    @Test fun `an inbox seen while using another account is kept`() = runBlocking {
        local = listOf(closed)
        seen = SeenList(listOf(closed, other), 1_700_000_100)
        mover.check(me)
        assertEquals(emptyList<Any>(), lists())
        assertEquals(Notice.Offer(others = true), mover.notice.value)
        mover.moveNow(me)
        assertEquals(listOf(relay(ours), relay(other)), saved.single().tags)
    }

    @Test fun `an inbox added in settings but not published is kept`() = runBlocking {
        local = listOf(closed, other)
        seen = SeenList(listOf(closed), 1_700_000_100)
        mover.check(me)
        assertEquals(emptyList<Any>(), lists())
        assertEquals(Notice.Offer(others = true), mover.notice.value)
    }

    // ---- lists an earlier version saved without checking them ------------------

    @Test fun `an unchecked list never keeps the published one from being moved`() = runBlocking {
        checked = false
        for (at in listOf(1_600_000_000L, 1_900_000_000L)) {
            relays.events.clear()
            relays.published.clear()
            saved.clear()
            checked = false
            has(relay(closed), at = 1_700_000_000)
            local = listOf(other)
            seen = SeenList(local, at)
            mover.check(me)
            assertEquals(listOf(relay(ours)), saved.single().tags)
        }
    }

    @Test fun `an unchecked list with only the closed inbox is replaced, but not signed`() = runBlocking {
        checked = false
        local = listOf(closed)
        seen = SeenList(local, System.currentTimeMillis() / 1000 + 5_000)
        mover.check(me)
        assertEquals(listOf(relay(ours)), saved.single().tags)
        assertTrue("dated now, not after the unchecked one", saved.single().created_at < System.currentTimeMillis() / 1000 + 1_000)
    }

    @Test fun `other inboxes in an unchecked list stay in use, and aren't signed or offered`() = runBlocking {
        checked = false
        local = listOf(closed, other)
        seen = SeenList(local, 1_700_000_100)
        mover.check(me)
        assertEquals(Notice.Hidden, mover.notice.value)
        mover.moveNow(me)
        assertEquals(Notice.Offer(others = false, Problem.LIST_UNKNOWN), mover.notice.value)
        assertEquals(emptyList<Any>(), lists())
        assertEquals(listOf(closed, other), local)
    }

    @Test fun `a list emptied in an earlier version isn't filled again`() = runBlocking {
        checked = false
        emptied = true
        repeat(2) { mover.check(me) }
        assertEquals(emptyList<Any>(), lists())
    }

    @Test fun `a checked list isn't read again at the next start`() = runBlocking {
        local = listOf(other)
        mover.check(me)
        assertEquals(0, relays.asks(Nip51.KIND_DM_RELAYS))
        checked = false
        mover.check(me)
        assertTrue(relays.asks(Nip51.KIND_DM_RELAYS) > 0)
    }

    // ---- which relays are theirs ------------------------------------------------

    /** The general relay list decides who can say "there is none". */
    @Test fun `nothing is signed while the general list can't be read, however that fails`() = runBlocking {
        for (mode in listOf(Mode.SILENT, Mode.REFUSES, Mode.DOWN)) {
            for (url in OwnRecordRelays.BUILT_IN) relays.modes[url.removePrefix("wss://")] = mode
            mover(knownRelaysOf = null).check(me)
            assertEquals("$mode", emptyList<Any>(), lists())
        }
    }

    @Test fun `a new member without a general list gets an inbox`() = runBlocking {
        mover(knownRelaysOf = null).check(me)
        assertEquals(listOf(relay(ours)), saved.single().tags)
    }

    @Test fun `a list on a relay that doesn't count still wins`() = runBlocking {
        val theirs = has(relay(other), on = "purplepag.es")
        mover.check(me)
        assertEquals(listOf(theirs), saved)
        assertEquals(emptyList<Any>(), lists())
    }

    @Test fun `a list dated far ahead is never followed by one dated after it`() = runBlocking {
        has(relay(closed), at = Long.MAX_VALUE)
        local = listOf(closed)
        mover.moveNow(me)
        assertEquals(Notice.Offer(others = false, Problem.LIST_UNKNOWN), mover.notice.value)
        assertEquals(emptyList<Any>(), lists())
    }

    // ---- asking first -------------------------------------------------------

    @Test fun `someone who adds another inbox during the check is asked too`() = runBlocking {
        has(relay(closed))
        local = listOf(closed)
        val both = me.signEvent(Nip51.KIND_DM_RELAYS, "", listOf(relay(other), relay(closed)), 1_700_000_100)
        relays.takes = { _, event ->
            if (event.kind == 1059) relays.events += "*" to both
            true
        }
        mover.check(me)
        assertEquals(emptyList<Any>(), lists())
        assertEquals(Notice.Offer(others = true), mover.notice.value)
    }

    @Test fun `someone with other inboxes is asked, and keeps them`() = runBlocking {
        has(relay(other), relay(closed))
        local = listOf(other, closed)
        mover.check(me)
        assertEquals(Notice.Offer(others = true), mover.notice.value)
        assertEquals(emptyList<Any>(), lists())
        mover.moveNow(me)
        assertEquals(listOf(relay(other), relay(ours)), saved.single().tags)
        assertEquals(Notice.Moved, mover.notice.value)
    }

    @Test fun `a signer app is asked for nothing until the cook presses the button`() = runBlocking {
        has(relay(closed))
        local = listOf(closed)
        val app = SignerApp(me, declines = true)
        mover.check(app)
        assertEquals(0, app.asked)
        assertEquals(Notice.Offer(others = false), mover.notice.value)
        mover.moveNow(app)
        assertEquals(Notice.Offer(others = false, Problem.NOT_SIGNED), mover.notice.value)
        assertEquals(listOf(closed), local)
        app.declines = false
        mover.moveNow(app)
        assertEquals(listOf(relay(ours)), saved.single().tags)
    }

    @Test fun `an account that isn't signed in any more is left alone`() = runBlocking {
        has(relay(closed))
        local = listOf(closed)
        signedIn = Keys.generate().pubkey.toHex()
        mover.check(me)
        mover.moveNow(me)
        mover.check(null)
        assertEquals(emptyList<Any>(), relays.published)
    }

    @Test fun `nothing is published if the account changes while the signer app is open`() = runBlocking {
        has(relay(closed))
        local = listOf(closed)
        val app = object : NostrSigner by me {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long) =
                me.signEvent(kind, content, tags, createdAt).also { signedIn = Keys.generate().pubkey.toHex() }
        }
        mover.moveNow(app)
        assertEquals(emptyList<Any>(), lists())
        assertEquals(emptyList<Any>(), saved)
    }

    // ---- the list itself ----------------------------------------------------

    @Test fun `what each list needs`() {
        fun need(vararg urls: String, published: Boolean = true) = InboxMover.needOf(urls.map(::relay), published)
        assertEquals(Need.NEW_LIST, need(published = false))
        assertEquals(Need.NOTHING, need())
        assertEquals(Need.NOTHING, need(ours))
        assertEquals(Need.MOVE, need("WSS://Auth.nostr1.com:443/"))
        assertEquals(Need.MOVE_BUT_ASK, need(closed, ours))
    }

    @Test fun `our relay is never listed twice`() {
        assertEquals(listOf(relay(ours)), InboxMover.movedTags(listOf(relay(ours), relay(closed))))
        assertEquals(listOf(relay(ours)), InboxMover.movedTags(listOf(relay(closed), relay("$closed/"))))
    }
}
