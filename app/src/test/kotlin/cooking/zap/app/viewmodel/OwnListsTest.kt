package cooking.zap.app.viewmodel

import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip02
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.FakeRelays.Mode
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.OwnRecordRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.AccountSigner
import cooking.zap.app.repo.ExistingProfile
import cooking.zap.app.repo.InboxMover
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.OwnLists.Draft
import cooking.zap.app.repo.OwnLists.Result
import cooking.zap.app.repo.RecipeBookmarkRepository
import cooking.zap.app.repo.RecipePublisher
import cooking.zap.app.repo.RecipeVersions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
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

/**
 * What the app saves, shows as theirs or signs again must come from an event they signed, and a
 * new version must be built on their newest one.
 *
 * Runs the real relay pool, event router and repositories against relays in this test, with
 * keys made for the run.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnListsTest {
    private val ownWork = OwnWork(this)
    @get:Rule val limit: Timeout = Timeout.seconds(120)

    private val relays = FakeRelays()
    private val dir = kotlin.io.path.createTempDirectory("own-lists").toFile()
    private val phones = ArrayList<OwnListsPhone>()
    private val now = System.currentTimeMillis() / 1000

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        connected()
    }

    private fun connected() = runBlocking {
        withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } }
    }

    @After fun tearDown() {
        phones.forEach { it.close() }
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private fun signer() = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private fun phone(me: LocalSigner = signer(), storage: PhoneStorage = PhoneStorage()) =
        OwnListsPhone(relays, me, storage, dir).also { phones += it; ownWork.of("OwnListsPhone", it.scope) }

    /** The app is closed and opened again. */
    private fun OwnListsPhone.restarted(): OwnListsPhone = close().let { phone(me, storage) }

    /** Opened again after the update to the version that checks. */
    private fun OwnListsPhone.updated(): OwnListsPhone {
        close()
        storage.asEarlierVersion()
        return phone(me, storage)
    }

    /** Right id, wrong signature: what a relay can make without the key. */
    private fun forged(by: String, kind: Int, tags: List<List<String>>, at: Long, content: String = "") =
        NostrEvent.createUnsigned(by, kind, content, tags, at).withSignature("0".repeat(128))

    private fun have(event: NostrEvent, on: String = "*") = event.also { relays.events += on to it }

    private val sentLists = SentLists(relays)
    private fun sent(kind: Int) = sentLists.of(kind)
    private suspend fun awaitSent(kind: Int, count: Int = 1): NostrEvent = withTimeout(15_000) {
        while (sent(kind).size < count) delay(20)
        sent(kind).last()
    }

    // ---- every list, the same rules -------------------------------------------

    /** One kind of list: its entries' tag, and what the app shows. */
    private class Case(val kind: Int, val tag: String, val name: String = "", val value: (Int) -> String, val shown: OwnListsPhone.() -> Set<String>) {
        fun tags(vararg n: Int) = (if (name.isEmpty()) emptyList() else listOf(listOf("d", name))) +
            (if (kind == RecipeBookmarkRepository.LIST_KIND) listOf(listOf("title", "Saved")) else emptyList()) +
            n.map { listOf(tag, value(it)) }
        fun values(vararg n: Int) = n.map(value).toSet()
        override fun toString() = "kind $kind"
    }

    private fun id(n: Int) = n.toString().padStart(64, '0')
    private fun relayUrl(n: Int) = "wss://r$n.example.com"

    private val cases = listOf(
        Case(3, "p", value = ::id) { contacts.getFollowList().map { it.pubkey }.toSet() },
        Case(10001, "e", value = ::id) { pins.getPinnedIds() },
        Case(10003, "e", value = ::id) { bookmarks.getBookmarkedIds() },
        Case(10002, "r", value = ::relayUrl) { relayLists.getWriteRelays(pubkey).orEmpty().toSet() },
        Case(10006, "relay", value = ::relayUrl) { keys.getBlockedRelays().toSet() },
        Case(10007, "relay", value = ::relayUrl) { keys.getSearchRelays().toSet() },
        Case(10050, "relay", value = ::relayUrl) { keys.getDmRelays().toSet() },
        Case(10012, "relay", value = ::relayUrl) { relaySets.favoriteRelays.value.toSet() },
        Case(30000, "p", "friends", ::id) { lists.getList(pubkey, "friends")?.members.orEmpty() },
        Case(30002, "relay", "mine", ::relayUrl) { relaySets.getSet(pubkey, "mine")?.relays.orEmpty() },
        Case(30003, "e", "later", ::id) { bookmarkSets.getSet(pubkey, "later")?.eventIds.orEmpty() },
        Case(30015, "t", "food", { "topic$it" }) { interests.getSet("food")?.hashtags.orEmpty() },
        Case(30001, "a", RecipeBookmarkRepository.DEFAULT_LIST_DTAG, { "30023:${"c".repeat(64)}:dish$it" }) {
            recipes.bookmarkedCoordinates.value
        },
    )

    private fun eachCase(cases: List<Case> = this.cases, test: suspend (Case) -> Unit) = runBlocking {
        for (case in cases) {
            relays.all = Mode.ANSWERS
            relays.modes.clear()
            relays.events.clear()
            sentLists.nextCase(phones)
            relays.asked.clear()
            relays.pool.updateBlockedUrls(emptyList())
            relays.pool.updateRelays(RelayConfig.DEFAULTS)
            connected()
            test(case)
            phones.forEach { it.close() }
        }
    }

    @Test fun `a false version from a relay is never used, shown or built on`() = eachCase { case ->
        val phone = phone()
        have(phone.me.signEvent(case.kind, "", case.tags(1, 2), now - 100))
        phone.ask(case.kind)
        assertEquals("$case: the setup works", case.values(1, 2), case.shown(phone))
        // Later, from the same relay: one without a real signature, and someone else's.
        have(forged(phone.pubkey, case.kind, case.tags(8), now - 50))
        have(signer().signEvent(case.kind, "", case.tags(9), now - 40))
        phone.ask(case.kind)
        assertEquals("$case", case.values(1, 2), case.shown(phone))
        val result = phone.own.edit(phone.me, case.kind, case.name) {
            assertEquals("$case, at the edit", case.values(1, 2), case.shown(phone))
            Draft(case.tags(1, 2, 3))
        }
        assertEquals("$case", Result.DONE, result)
        assertEquals("$case", case.values(1, 2, 3), case.shown(phone))
        assertTrue("$case", awaitSent(case.kind).verifySignature())
        assertEquals("$case, after a restart", if (case.kind == 30001) emptySet<String>() else case.values(1, 2, 3), case.shown(phone.restarted()))
    }

    /** Everything but recipe lists, which aren't saved on the phone. */
    private val savedCases = cases.filter { it.kind != 30001 }

    /** The phone after the update, with a list [n] that an earlier version saved. */
    private suspend fun updatedWith(case: Case, vararg n: Int, at: Long = now - 100, me: LocalSigner = signer()): OwnListsPhone {
        val old = phone(me)
        old.records.getValue(case.kind).use(forged(me.pubkeyHex, case.kind, case.tags(*n), at), true)
        return old.updated().also { assertEquals("$case: the setup works", case.values(*n), case.shown(it)) }
    }

    @Test fun `what an earlier version saved is replaced by the member's own list at the first start`() = eachCase(savedCases) { case ->
        val phone = updatedWith(case, 7, 8) // dated later than the genuine one
        have(phone.me.signEvent(case.kind, "", case.tags(1, 2), now - 1_000))
        phone.own.checkSaved()
        assertEquals("$case", case.values(1, 2), case.shown(phone))
        val restarted = phone.restarted()
        assertEquals("$case, after a restart", case.values(1, 2), case.shown(restarted))
        relays.asked.clear()
        restarted.own.checkSaved()
        assertEquals("$case is read once", 0, relays.asks(case.kind))
        assertEquals("$case: nothing is signed by itself", emptyList<NostrEvent>(), sent(case.kind))
    }

    @Test fun `while relays don't answer nothing is signed, and the next start tries again`() = eachCase(savedCases) { case ->
        val phone = updatedWith(case, 7, 8)
        have(phone.me.signEvent(case.kind, "", case.tags(1, 2), now - 1_000))
        for (mode in listOf(Mode.SILENT, Mode.REFUSES, Mode.DOWN)) {
            relays.all = mode
            if (mode == Mode.DOWN) relays.pool.reconnectAll()
            phone.own.checkSaved()
            assertEquals("$case, $mode", case.values(7, 8), case.shown(phone))
            val result = phone.own.edit(phone.me, case.kind, case.name) { error("built on a list that wasn't checked") }
            assertEquals("$case, $mode", Result.NOT_LOADED, result)
        }
        assertEquals("$case", emptyList<NostrEvent>(), sent(case.kind))
        withTimeout(5_000) { while (phone.messages.size < 3) delay(20) }
        assertEquals(setOf(OwnLists.messageFor(case.kind, Result.NOT_LOADED)), phone.messages.toSet())

        relays.all = Mode.ANSWERS
        relays.pool.reconnectAll()
        connected()
        val restarted = phone.restarted()
        restarted.own.checkSaved()
        assertEquals("$case", case.values(1, 2), case.shown(restarted))
    }

    /** [SignedListsTest] has this for the lists with private entries. */
    @Test fun `when relays surely have none, what was saved stays and can be changed`() = eachCase(savedCases.filter { it.kind !in setOf(10003, 30000, 30003) }) { case ->
        val phone = updatedWith(case, 7, 8)
        phone.own.checkSaved()
        assertEquals("$case", case.values(7, 8), case.shown(phone))
        assertEquals("$case", emptyList<NostrEvent>(), sent(case.kind))
        val result = phone.own.edit(phone.me, case.kind, case.name) {
            assertEquals("$case", case.values(7, 8), case.shown(phone))
            Draft(case.tags(7, 8, 9))
        }
        assertEquals("$case", Result.DONE, result)
        assertTrue("$case: dated now", awaitSent(case.kind).created_at in now..now + 100)
        assertEquals("$case", case.values(7, 8, 9), case.shown(phone))
    }

    @Test fun `a new version follows the one it replaces, unless nothing can`() = eachCase { case ->
        val phone = phone()
        suspend fun edit(automatic: Boolean = false) =
            phone.own.edit(phone.me, case.kind, case.name, automatic = automatic) { Draft(case.tags(1)) }
        have(phone.me.signEvent(case.kind, "", case.tags(1, 2), now + 5_000))
        phone.ask(case.kind)
        assertEquals("$case", Result.DONE, edit(automatic = true))
        assertEquals("$case", now + 5_001, awaitSent(case.kind).created_at)

        val far = now + 40L * 24 * 3600
        have(phone.me.signEvent(case.kind, "", case.tags(1, 3), far))
        phone.ask(case.kind)
        assertEquals("$case: not by itself", Result.STOPPED, edit(automatic = true))
        assertEquals("$case: the member may", Result.DONE, edit())
        assertEquals("$case", far + 1, awaitSent(case.kind, 2).created_at)

        have(phone.me.signEvent(case.kind, "", case.tags(1, 4), Long.MAX_VALUE))
        phone.ask(case.kind)
        assertEquals("$case", case.values(1, 4), case.shown(phone))
        assertEquals("$case", Result.CANT_REPLACE, edit())
        assertEquals("$case", 2, sent(case.kind).size)
    }

    // ---- choosing between answers ------------------------------------------------

    private val follows = cases.first { it.kind == 3 }

    @Test fun `a bad newer copy in the same answer doesn't hide the genuine one`() = runBlocking {
        val phone = updatedWith(follows, 7)
        val real = have(phone.me.signEvent(3, "", follows.tags(1, 2), now - 1_000))
        have(forged(phone.pubkey, 3, follows.tags(8), now - 10))
        have(real.copy(tags = follows.tags(9))) // the genuine id and signature, other content
        phone.own.checkSaved()
        assertEquals(follows.values(1, 2), follows.shown(phone))
    }

    @Test fun `only bad copies never mean there is none`() = runBlocking {
        val phone = phone()
        have(forged(phone.pubkey, 3, follows.tags(8), now - 10))
        assertEquals(Result.NOT_LOADED, phone.own.edit(phone.me, 3) { Draft(follows.tags(1)) })
        assertEquals(emptyList<NostrEvent>(), sent(3))
    }

    @Test fun `someone else's list in the answer is not the member's`() = runBlocking {
        val phone = phone()
        relays.ignoresAuthors = true
        have(signer().signEvent(3, "", follows.tags(8), now - 10))
        phone.ask(3)
        assertEquals(emptySet<String>(), follows.shown(phone))
        val result = phone.own.edit(phone.me, 3) {
            assertEquals("not built on", emptySet<String>(), follows.shown(phone))
            Draft(follows.tags(1))
        }
        assertEquals(Result.DONE, result)
        assertEquals(follows.values(1), follows.shown(phone))
    }

    @Test fun `a list that arrives at the start doesn't replace a later one that isn't checked yet`() = runBlocking {
        val phone = updatedWith(follows, 7, 8, at = now - 100)
        val old = have(phone.me.signEvent(3, "", follows.tags(1), now - 1_000), on = "relay.example.com")
        phone.ask(3)
        assertEquals("one relay may be behind", follows.values(7, 8), follows.shown(phone))
        have(old)
        phone.own.checkSaved()
        assertEquals("they all have this one", follows.values(1), follows.shown(phone))
    }

    @Test fun `at the start an older answer waits while a relay is missing`() = runBlocking {
        for (savedAt in listOf(now - 100, now + 90_000)) {
            relays.events.clear()
            relays.modes.clear()
            val phone = updatedWith(follows, 7, 8, at = savedAt)
            have(phone.me.signEvent(3, "", follows.tags(1), now - 1_000))
            relays.modes["relay.nostr.net"] = Mode.SILENT
            phone.own.checkSaved()
            if (savedAt < now) {
                assertEquals("that relay may have the later one", follows.values(7, 8), follows.shown(phone))
                relays.modes.clear()
                phone.own.checkSaved()
            }
            assertEquals("a date far ahead isn't believed", follows.values(1), follows.shown(phone))
        }
    }

    @Test fun `nothing is signed for an account that isn't in use any more`() = runBlocking {
        val phone = updatedWith(follows, 7)
        have(phone.me.signEvent(3, "", follows.tags(1), now - 1_000))
        RelayConfig.DEFAULTS.forEach { relays.lateMs[it.url.removePrefix("wss://")] = 500 }
        val edit = async(Dispatchers.Default) { phone.own.edit(phone.me, 3) { Draft(follows.tags(1, 2)) } }
        delay(200)
        phone.signedIn = signer().pubkeyHex
        assertEquals(Result.STOPPED, edit.await())
        assertEquals(emptyList<NostrEvent>(), sent(3))
        assertEquals(follows.values(7), follows.shown(phone))
    }

    @Test fun `nothing is sent when the account changes while a signer app is open`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(3, "", follows.tags(1), now - 1_000))
        val result = phone.own.edit(phone.me, 3) {
            phone.signedIn = signer().pubkeyHex
            Draft(follows.tags(1, 2))
        }
        assertEquals(Result.STOPPED, result)
        delay(300)
        assertEquals(emptyList<NostrEvent>(), sent(3))
        assertEquals(follows.values(1), follows.shown(phone))
    }

    @Test fun `two changes at once are both kept`() = runBlocking {
        val phone = updatedWith(follows, 7)
        have(phone.me.signEvent(3, "", follows.tags(1), now - 1_000))
        phone.actions.followAll(setOf(id(2)))
        phone.actions.followAll(setOf(id(3)))
        val last = awaitSent(3, 2)
        assertEquals(follows.values(1, 2, 3), last.tags.map { it[1] }.toSet())
    }

    /** Sign-up gives new accounts relays Fresh reads. Nobody else's list may change for that. */
    @Test fun `signing in keeps an existing relay list as it is, also when Fresh reads none of it`() = runBlocking {
        val phone = phone()
        val list = listOf(listOf("r", relayUrl(1)), listOf("r", relayUrl(2), "write"), listOf("r", relayUrl(3), "read"))
        have(phone.me.signEvent(10002, "", list, now - 100))
        phone.ask(10002)
        phone.own.checkSaved()
        assertEquals(list, cooking.zap.app.nostr.Nip65.buildRelayTags(phone.keys.getRelays()))
        assertEquals(emptyList<NostrEvent>(), sent(10002))
    }

    @Test fun `a new account signs its first list without waiting for relays`() = runBlocking {
        val phone = phone()
        phone.own.startedNew(phone.pubkey)
        RelayConfig.DEFAULTS.drop(1).forEach { relays.modes[it.url.removePrefix("wss://")] = Mode.SILENT }
        assertEquals(Result.DONE, phone.own.edit(phone.me, 3) { Draft(follows.tags(1)) })
        assertEquals(0, relays.asks(3))
    }

    @Test fun `an account that isn't new any more keeps the follows it got elsewhere`() = runBlocking {
        val phone = phone()
        phone.own.startedNew(phone.pubkey)
        have(phone.me.signEvent(3, "", follows.tags(1, 2, 3), now - 100))
        phone.own.startedNew(phone.pubkey, isNew = false)
        val result = phone.own.edit(phone.me, 3) {
            Draft(Nip02.buildFollowTags(Nip02.addFollow(phone.contacts.getFollowList(), id(5))))
        }
        assertEquals(Result.DONE, result)
        assertEquals(follows.values(1, 2, 3, 5), awaitSent(3).tags.map { it[1] }.toSet())
    }

    // ---- sign-up's profile step for an account that may have been used --------------

    private val signUpRelays = listOf(listOf("r", relayUrl(8)), listOf("r", relayUrl(9)))
    private fun OwnListsPhone.existing() = ExistingProfile(own, events, keys, me)
    private fun content(event: NostrEvent) = Json.parseToJsonElement(event.content).jsonObject.mapValues { it.value.jsonPrimitive.content }

    @Test fun `an interrupted sign-up only adds to what the account has`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(10002, "", listOf(listOf("r", "wss://nos.lol")), now - 100))
        have(phone.me.signEvent(0, """{"name":"old","about":"cook","lud16":"me@example.com","website":"w"}""", emptyList(), now - 100))
        val existing = phone.existing()
        assertNull(existing.load(signUpRelays))
        assertTrue(existing.hasLightningAddress())
        assertNull(existing.add(mapOf("name" to "new", "about" to "", "picture" to null)))
        assertEquals(mapOf("name" to "new", "about" to "cook", "lud16" to "me@example.com", "website" to "w"), content(awaitSent(0)))
        assertEquals(emptyList<NostrEvent>(), sent(10002))
    }

    @Test fun `an interrupted sign-up that published nothing still gets its relays and profile`() = runBlocking {
        val phone = phone()
        // Sign-up had saved its relays, and then the app closed.
        phone.keys.saveRelays(listOf(RelayConfig(relayUrl(7))))
        val existing = phone.existing()
        assertNull(existing.load(signUpRelays))
        assertEquals(signUpRelays, awaitSent(10002).tags)
        assertFalse(existing.hasLightningAddress())
        assertNull(existing.add(mapOf("name" to "me", "lud16" to "me@example.com")))
        assertEquals(mapOf("name" to "me", "lud16" to "me@example.com"), content(awaitSent(0)))
    }

    @Test fun `nothing is published while relays don't answer, and Continue works once they do`() = runBlocking {
        val phone = phone()
        relays.pool.updateRelays(emptyList())
        relays.all = Mode.DOWN
        assertEquals(OwnLists.messageFor(10002, Result.NOT_LOADED), phone.existing().load(signUpRelays))
        delay(300)
        assertEquals(emptyList<NostrEvent>(), sent(10002) + sent(0))
        relays.all = Mode.ANSWERS
        assertNull(phone.existing().load(signUpRelays))
    }

    @Test fun `Continue works at once after an outage, with sign-up's relays saved`() = runBlocking {
        val phone = phone()
        // Sign-up comes before the app starts to save what relays send, which would help here.
        phone.scope.coroutineContext.job.children.forEach { it.cancelAndJoin() }
        val urls = (1..8).map(::relayUrl)
        val list = urls.map { listOf("r", it) }
        have(phone.me.signEvent(10002, "", list, now - 100))
        have(phone.me.signEvent(0, """{"name":"old"}""", emptyList(), now - 100))
        fun saved() = relays.pool.updateRelays((urls + RelayConfig.MEMBERS_RELAY).map { RelayConfig(it) })
        relays.all = Mode.DOWN
        saved()
        assertEquals(OwnLists.messageFor(10002, Result.NOT_LOADED), phone.existing().load(list))
        delay(4_000) // their second try, after 3 seconds, fails too, and the next is 6 seconds later
        relays.all = Mode.ANSWERS
        saved()
        assertNull(phone.existing().load(list))
        assertEquals("old", phone.events.getProfileToShow(phone.pubkey)?.name)
    }

    @Test fun `relays still connecting from the last Continue are waited for`() = runBlocking {
        val phone = phone()
        relays.pool.updateRelays(emptyList())
        relays.connectMs = 1_200 // later than one read waits, sooner than two
        assertEquals(OwnLists.messageFor(10002, Result.NOT_LOADED), phone.existing().load(signUpRelays))
        relays.connectMs = 0 // for the relays it gets now; the others are still on their way
        assertNull(phone.existing().load(signUpRelays))
    }

    @Test fun `a profile that can't be read keeps the step from going on`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(10002, "", RelayConfig.DEFAULTS.map { listOf("r", it.url) }, now - 100))
        relays.silentKind = 0
        assertEquals(OwnLists.messageFor(0, Result.NOT_LOADED), phone.existing().load(signUpRelays))
    }

    @Test fun `either form of a Lightning address counts as having one`() = runBlocking {
        for ((profile, has) in listOf(
            """{"lud16":"me@example.com"}""" to true, """{"lud06":"lnurl1old"}""" to true,
            """{"name":"me","lud16":""}""" to false, """{"lud16":null}""" to false,
        )) {
            relays.events.clear()
            sentLists.nextCase(phones)
            val phone = phone()
            have(phone.me.signEvent(0, profile, emptyList(), now - 100))
            assertNull(phone.existing().load(signUpRelays))
            assertEquals(profile, has, phone.existing().hasLightningAddress())
        }
    }

    // ---- follows ----------------------------------------------------------------

    @Test fun `following someone keeps everyone the member follows`() = runBlocking {
        val phone = updatedWith(follows, 7, 8) // a false list an earlier version took
        have(phone.me.signEvent(3, "", follows.tags(1, 2), now - 1_000))
        phone.actions.toggleFollow(id(5))
        assertEquals(follows.values(1, 2, 5), awaitSent(3).tags.map { it[1] }.toSet())
    }

    @Test fun `the first follow isn't offered as a new list while relays are silent`() = runBlocking {
        val phone = phone()
        relays.all = Mode.SILENT
        phone.actions.toggleFollow(id(5))
        withTimeout(15_000) { while (phone.messages.isEmpty()) delay(20) }
        assertEquals(listOf("Couldn't update your follows"), phone.messages)
        withTimeout(5_000) { phone.actions.pendingFirstFollow.first { it == null } }
        assertFalse(phone.actions.firstFollowCheckDone.value)
        assertEquals(emptyList<NostrEvent>(), sent(3))
    }

    // ---- blocks -------------------------------------------------------------------

    private suspend fun muteList(me: LocalSigner, vararg n: Int, at: Long) = me.signEvent(
        10000, me.nip44Encrypt(Nip51.buildPrivateContent(n.map { listOf("p", id(it)) }), me.pubkeyHex), emptyList(), at,
    )
    private suspend fun privateIn(event: NostrEvent, me: LocalSigner) = me.nip44Decrypt(event.content, me.pubkeyHex)
    private suspend fun blocksIn(event: NostrEvent, me: LocalSigner) =
        Nip51.parsePrivateTagsGeneric(privateIn(event, me)).filter { it[0] == "p" }.map { it[1] }.toSet()

    @Test fun `a false block list doesn't undo blocks, here or in the next signed one`() = runBlocking {
        for (content in listOf("", "junk")) {
            relays.events.clear()
            sentLists.nextCase(phones)
            val phone = phone()
            have(muteList(phone.me, 1, 2, at = now - 100))
            phone.ask(10000)
            assertEquals(setOf(id(1), id(2)), phone.mutes.getBlockedPubkeys())
            have(forged(phone.pubkey, 10000, emptyList(), now - 50, content))
            phone.ask(10000)
            assertEquals(setOf(id(1), id(2)), phone.mutes.getBlockedPubkeys())
            phone.mutes.blockUser(id(3))
            phone.actions.updateMutedWords()
            assertEquals(setOf(id(1), id(2), id(3)), blocksIn(awaitSent(10000), phone.me))
        }
    }

    /** Validly signed, but its private part can't be read, so what's in it isn't known. */
    @Test fun `a block list that can't be read isn't built on`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(10000, "junk", emptyList(), now - 100))
        phone.mutes.blockUser(id(3))
        phone.actions.updateMutedWords()
        withTimeout(15_000) { while (phone.messages.isEmpty()) delay(20) }
        assertTrue("it works here", phone.mutes.isBlocked(id(3)))
        assertEquals(emptyList<NostrEvent>(), sent(10000))
    }

    @Test fun `blocks and unblocks work at once, and wait for the published list`() = runBlocking {
        val before = phone()
        before.records.getValue(10000).use(muteList(before.me, 1, 2, at = now - 100), true)
        val phone = before.updated()
        have(muteList(phone.me, 1, 2, 4, at = now - 1_000)) // 4 was blocked elsewhere
        relays.all = Mode.SILENT
        phone.mutes.blockUser(id(3))
        phone.mutes.unblockUser(id(1))
        phone.actions.updateMutedWords()
        assertEquals(setOf(id(2), id(3)), phone.mutes.getBlockedPubkeys())
        withTimeout(15_000) { while (phone.messages.isEmpty()) delay(20) }
        assertEquals(emptyList<NostrEvent>(), sent(10000))

        // The app is closed. At the next start the list arrives, then what waited is published.
        relays.all = Mode.ANSWERS
        val restarted = phone.restarted()
        assertEquals(setOf(id(2), id(3)), restarted.mutes.getBlockedPubkeys())
        restarted.ask(10000)
        assertFalse("not brought back by the list", restarted.mutes.isBlocked(id(1)))
        assertTrue("not dropped by the list", restarted.mutes.isBlocked(id(3)))
        restarted.own.checkSaved()
        restarted.actions.publishWaitingMutes()
        assertEquals(setOf(id(2), id(3), id(4)), blocksIn(awaitSent(10000), phone.me))
        assertFalse(restarted.mutes.hasUnpublished)
        restarted.actions.publishWaitingMutes()
        delay(300)
        assertEquals("once", 1, sent(10000).size)
    }

    @Test fun `a block keeps everything else on the list as it was`() = runBlocking {
        // Entries needn't be ones this app knows, or lists of text.
        val private = """["p","${id(1)}","wss://relay.example.com","a name"],["word","spam"],["odd",5,null],"text",["e","${id(9)}"],["t","ads"]"""
        val public = listOf(listOf("p", id(2)), listOf("t", "public"), listOf("alt", "my mutes"))
        for (update in listOf(false, true)) {
            relays.events.clear()
            relays.published.clear()
            var phone = phone()
            have(phone.me.signEvent(10000, phone.me.nip44Encrypt("[$private]", phone.pubkey), public, now - 100))
            phone.ask(10000)
            if (update) {
                // Saved by a version that kept only what it knew: read again first.
                phone.close()
                phone.storage.asBeforeSignedLists()
                phone = phone(phone.me, phone.storage)
            }
            assertEquals(setOf(id(1), id(2)), phone.mutes.getBlockedPubkeys())
            assertEquals(setOf("spam"), phone.mutes.getMutedWords())
            assertEquals(setOf("ads", "public"), phone.mutes.getMutedHashtags())
            assertTrue(phone.mutes.isThreadMuted(id(9)))
            phone.mutes.blockUser(id(3))
            phone.actions.updateMutedWords()
            val sent = awaitSent(10000)
            assertEquals("after an update: $update", """[$private,["p","${id(3)}"]]""", privateIn(sent, phone.me))
            assertEquals("after an update: $update", public, sent.tags)
            // The next one is made from that, also after a restart.
            val restarted = phone.restarted()
            restarted.mutes.unblockUser(id(3))
            restarted.actions.updateMutedWords()
            val next = awaitSent(10000, 2)
            assertEquals("[$private]", privateIn(next, phone.me))
            assertEquals(public, next.tags)
        }
    }

    @Test fun `unblocking takes that account off both parts of the list`() = runBlocking {
        val phone = phone()
        val content = Nip51.buildPrivateContent(listOf(listOf("p", id(1)), listOf("p", id(2))))
        have(phone.me.signEvent(10000, phone.me.nip44Encrypt(content, phone.pubkey), listOf(listOf("p", id(2)), listOf("p", id(3))), now - 100))
        phone.ask(10000)
        phone.mutes.unblockUser(id(2))
        phone.actions.updateMutedWords()
        val sent = awaitSent(10000)
        assertEquals(setOf(id(1)), blocksIn(sent, phone.me))
        assertEquals(listOf(listOf("p", id(3))), sent.tags)
    }

    @Test fun `a block taken back before it was published publishes nothing`() = runBlocking {
        val phone = phone()
        have(muteList(phone.me, 1, at = now - 100))
        phone.ask(10000)
        phone.own.checkSaved() // compared with the published list, as it usually is
        phone.mutes.blockUser(id(2))
        phone.mutes.unblockUser(id(2))
        phone.actions.publishWaitingMutes()
        assertFalse(phone.mutes.hasUnpublished)
        assertEquals(emptyList<NostrEvent>(), sent(10000))
        assertEquals(setOf(id(1)), phone.mutes.getBlockedPubkeys())
        // Blocked on another device later on.
        have(muteList(phone.me, 1, 2, at = now - 50))
        phone.ask(10000)
        assertEquals(setOf(id(1), id(2)), phone.mutes.getBlockedPubkeys())
    }

    @Test fun `a word muted twice doesn't come back after another device removed it`() = runBlocking {
        val phone = phone()
        suspend fun words(vararg words: String, at: Long) = phone.me.signEvent(10000, "", words.map { listOf("word", it) }, at)
        have(words("spam", "ads", at = now - 100))
        phone.ask(10000)
        phone.own.checkSaved() // compared with the published list, as it usually is
        phone.mutes.addMutedWord("spam")
        phone.actions.publishWaitingMutes()
        assertFalse(phone.mutes.hasUnpublished)
        assertEquals(emptyList<NostrEvent>(), sent(10000))
        have(words("ads", at = now - 50))
        phone.ask(10000)
        assertEquals(setOf("ads"), phone.mutes.getMutedWords())
        assertEquals("after a restart", setOf("ads"), phone.restarted().mutes.getMutedWords())
    }

    @Test fun `a muted word counts in any letter case, and is removed however it was written`() = runBlocking {
        val kept = """["word","Ads"],["p","${id(1)}"],["odd",5,null]"""
        val public = listOf(listOf("word", "sPam"), listOf("word", "Raw Liver"), listOf("alt", "my mutes"))
        val phone = phone()
        have(phone.me.signEvent(10000, phone.me.nip44Encrypt("""[["word","Spam"],["word","SPAM"],$kept]""", phone.pubkey), public, now - 100))
        phone.ask(10000)
        assertEquals(setOf("Spam", "SPAM", "sPam", "Ads", "Raw Liver"), phone.mutes.getMutedWords())
        for (text in listOf("made-up spam", "SPAM!", "no ads", "raw liver", "RAW LIVER")) assertTrue(text, phone.mutes.containsMutedWord(text))
        assertFalse(phone.mutes.containsMutedWord("Soup"))
        phone.mutes.removeMutedWord("Spam")
        phone.actions.updateMutedWords()
        val sent = awaitSent(10000)
        assertEquals("[$kept]", privateIn(sent, phone.me))
        assertEquals(public.drop(1), sent.tags)
        assertFalse(phone.mutes.containsMutedWord("made-up spam"))
        assertEquals("after a restart", setOf("Ads", "Raw Liver"), phone.restarted().mutes.getMutedWords())
    }

    @Test fun `a word removed here doesn't come back with capitals from the published list`() = runBlocking {
        val phone = phone()
        // The published list isn't here yet.
        phone.mutes.addMutedWord("spam")
        phone.mutes.removeMutedWord("spam")
        have(phone.me.signEvent(10000, "", listOf(listOf("word", "Spam"), listOf("word", "Ads")), now - 100))
        phone.own.checkSaved()
        assertEquals(setOf("Ads"), phone.mutes.getMutedWords())
        phone.actions.publishWaitingMutes()
        assertEquals(listOf(listOf("word", "Ads")), awaitSent(10000).tags)
        // Muted again later on.
        phone.mutes.addMutedWord("spam")
        assertTrue(phone.mutes.containsMutedWord("SPAM"))
    }

    @Test fun `muting a word that is there with capitals publishes nothing`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(10000, "", listOf(listOf("word", "Spam")), now - 100))
        phone.ask(10000)
        phone.own.checkSaved() // compared with the published list, as it usually is
        phone.mutes.addMutedWord("spam")
        phone.actions.publishWaitingMutes()
        assertFalse(phone.mutes.hasUnpublished)
        assertEquals(emptyList<NostrEvent>(), sent(10000))
        assertEquals(setOf("Spam"), phone.mutes.getMutedWords())
    }

    // ---- profile ---------------------------------------------------------------------

    private fun profile(about: String, address: String) = """{"name":"me","about":"$about","lud16":"$address"}"""

    /** The real edit screen's model, without the phone's encrypted key storage it opens when built. */
    private fun editor(phone: OwnListsPhone): ProfileViewModel {
        val (name, about, address) = List(3) { MutableStateFlow("") }
        val publishing = MutableStateFlow(false)
        val error = MutableStateFlow<String?>(null)
        fun text() = MutableStateFlow("")
        return withoutConstructor(
            ProfileViewModel::class.java,
            "keyRepo" to phone.keys, "_name" to name, "_about" to about, "about" to about, "_picture" to text(), "_nip05" to text(),
            "_banner" to text(), "_lud16" to address, "_clinkOffer" to text(),
            "_publishing" to publishing, "publishing" to publishing, "_error" to error, "error" to error,
            "edited" to HashSet<Any>(), "ownLists" to phone.own,
        )
    }

    /** Saves the form. Returns the reason it couldn't. */
    private suspend fun ProfileViewModel.save(phone: OwnListsPhone): String? {
        val saved = CompletableDeferred<Unit>()
        publishProfile(phone.events, phone.me) { saved.complete(Unit) }
        withTimeout(20_000) { publishing.first { !it } }
        return error.value.also { assertEquals(it == null, saved.isCompleted) }
    }

    @Test fun `a changed bio never signs a false Lightning address`() = runBlocking {
        for (update in listOf(false, true)) {
            relays.events.clear()
            sentLists.nextCase(phones)
            val first = phone()
            val real = first.me.signEvent(0, profile("old", "real@example.com"), emptyList(), now - 1_000)
            val false0 = forged(first.pubkey, 0, emptyList(), now - 100, profile("old", "other@example.com"))
            val phone = if (update) {
                first.records.getValue(0).use(false0, true) // what an earlier version took
                first.updated()
            } else first
            have(real)
            have(false0)
            phone.ask(0)
            val form = editor(phone)
            form.loadCurrentProfile(phone.events)
            form.updateAbout("new")
            assertNull(form.save(phone))
            val sent = awaitSent(0)
            assertTrue(sent.content, "real@example.com" in sent.content && "\"new\"" in sent.content)
        }
    }

    @Test fun `a profile that can't be read isn't replaced, and the form keeps what was typed`() = runBlocking {
        val first = phone()
        first.records.getValue(0).use(forged(first.pubkey, 0, emptyList(), now - 100, profile("old", "other@example.com")), true)
        val phone = first.updated()
        assertNull("no address from it", phone.events.getProfileToShow(phone.pubkey)?.lud16)
        relays.all = Mode.SILENT
        val form = editor(phone)
        form.loadCurrentProfile(phone.events)
        assertEquals("old", form.about.value)
        form.updateAbout("new")
        assertEquals(OwnLists.messageFor(0, Result.NOT_LOADED), form.save(phone))
        assertEquals("new", form.about.value)
        assertEquals(emptyList<NostrEvent>(), sent(0))

        // Relays surely have none: it can be saved, but never with that address.
        relays.all = Mode.ANSWERS
        assertNull(form.save(phone))
        assertFalse("other@example.com" in awaitSent(0).content)
    }

    @Test fun `a profile with the last possible date says so`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(0, profile("old", "real@example.com"), emptyList(), Long.MAX_VALUE))
        val form = editor(phone)
        form.updateAbout("new")
        assertEquals(OwnLists.messageFor(0, Result.CANT_REPLACE), form.save(phone))
        assertEquals(emptyList<NostrEvent>(), sent(0))
    }

    @Test fun `someone's Lightning address comes only from a profile they signed`() = runBlocking {
        val cook = signer()
        val phone = phone()
        val address = { p: OwnListsPhone -> p.events.getProfileData(cook.pubkeyHex)?.lud16 }
        have(cook.signEvent(0, profile("cook", "real@example.com"), emptyList(), now - 1_000))
        phone.askForEvents(0)
        assertEquals("real@example.com", address(phone))
        have(forged(cook.pubkeyHex, 0, emptyList(), now - 100, profile("cook", "other@example.com")))
        phone.askForEvents(0)
        assertEquals("real@example.com", address(phone))
        assertEquals("real@example.com", address(phone.restarted()))
        // Saved by an earlier version: not used until it has been checked.
        val updated = phone.updated()
        assertNull(address(updated))
        updated.askForEvents(0)
        assertEquals("real@example.com", address(updated))
    }

    // ---- blocked relays ------------------------------------------------------------------

    private val builtIn = OwnRecordRelays.BUILT_IN
    private fun blockedTags(urls: List<String>) = urls.map { listOf("relay", it) }

    /** After the update, with every relay the app knows blocked by a false list. */
    private suspend fun updatedWithAllBlocked(): OwnListsPhone {
        val old = phone()
        old.records.getValue(10006).use(forged(old.pubkey, 10006, blockedTags(builtIn), now - 100), true)
        return old.updated().also { assertEquals(builtIn.toSet(), relays.pool.getBlockedUrls()) }
    }

    @Test fun `a false blocked list doesn't silence the relays the app knows`() = runBlocking {
        val phone = phone()
        have(forged(phone.pubkey, 10006, blockedTags(builtIn), now - 100))
        phone.ask(10006)
        assertEquals(emptySet<String>(), relays.pool.getBlockedUrls())
        assertEquals(emptyList<String>(), phone.restarted().keys.getBlockedRelays())
    }

    @Test fun `a genuine blocked list still blocks its relays`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(10006, "", blockedTags(listOf("wss://unwanted.example.com")), now - 100))
        phone.ask(10006)
        assertEquals(setOf("wss://unwanted.example.com"), relays.pool.getBlockedUrls())
        assertFalse(relays.pool.sendToRelayOrEphemeral("wss://unwanted.example.com", """["REQ","x",{"kinds":[1]}]"""))
    }

    @Test fun `relays blocked by a false saved list are asked for the genuine one, and nothing else`() = runBlocking {
        val phone = updatedWithAllBlocked()
        have(phone.me.signEvent(10006, "", blockedTags(listOf("wss://unwanted.example.com")), now - 1_000))
        relays.asked.clear()
        phone.own.checkSaved()
        assertEquals(setOf("wss://unwanted.example.com"), relays.pool.getBlockedUrls())
        val hosts = builtIn.map { it.removePrefix("wss://") }
        val early = relays.asked.filter { it.first in hosts }.takeWhile { "10006" in it.second }
        assertTrue("asked for that first", early.isNotEmpty())
        assertEquals("nothing was sent to them", emptyList<Any>(), relays.published)
        relays.asked.clear()
        phone.restarted().own.checkSaved()
        assertEquals("once", 0, relays.asks(10006))
    }

    @Test fun `without a published blocked list the blocks stay`() = runBlocking {
        val phone = updatedWithAllBlocked()
        phone.own.checkSaved()
        assertEquals(builtIn.toSet(), relays.pool.getBlockedUrls())
        assertTrue("only for that list", relays.asked.all { "10006" in it.second })
    }

    // ---- recipe lists ---------------------------------------------------------------------

    private val saved = RecipeBookmarkRepository.DEFAULT_LIST_DTAG
    private val cook = signer()
    private fun coord(d: String) = "30023:${cook.pubkeyHex}:$d"
    private suspend fun recipe(d: String) = cook.signEvent(
        30023, "## Ingredients\n- pasta\n\n## Directions\n1. Boil.",
        listOf(listOf("d", d), listOf("title", d), listOf("t", "zapcooking")), now - 5_000,
    )
    private suspend fun recipeList(me: LocalSigner, vararg d: String, at: Long, name: String = saved) =
        me.signEvent(30001, "", listOf(listOf("d", name), listOf("title", "Saved"), listOf("t", "zapcooking")) + d.map { listOf("a", coord(it)) }, at)
    private fun coordsIn(event: NostrEvent) = event.tags.filter { it[0] == "a" }.map { it[1] }.toSet()

    @Test fun `saving a recipe keeps the ones that are there`() = runBlocking {
        val phone = phone()
        have(recipeList(phone.me, "soup", "bread", at = now - 1_000))
        assertTrue(phone.recipes.toggle(recipe("pasta")))
        assertEquals(setOf("soup", "bread", "pasta").map(::coord).toSet(), coordsIn(awaitSent(30001)))
    }

    /** One relay that says "none" used to be enough. */
    @Test fun `saving a recipe waits for enough relays to know there is no list`() = runBlocking {
        val phone = phone()
        RelayConfig.DEFAULTS.drop(1).forEach { relays.modes[it.url.removePrefix("wss://")] = Mode.SILENT }
        have(recipeList(phone.me, "soup", at = now - 1_000), on = "relay.nostr.net")
        val told = async(start = CoroutineStart.UNDISPATCHED) { phone.recipes.writeErrors.first() }
        assertFalse(phone.recipes.toggle(recipe("pasta")))
        assertEquals(RecipeBookmarkRepository.WRITE_UNCONFIRMED_MESSAGE, withTimeout(5_000) { told.await() })
        assertNull("a new collection either", phone.recipes.createList("Weeknight", recipe("pasta")))
        assertNull(phone.recipes.addCoordinates(setOf(coord("pasta")), automatic = true))
        assertEquals(emptyList<NostrEvent>(), sent(30001))
    }

    @Test fun `a new collection with the name of an existing one adds to it`() = runBlocking {
        val phone = phone()
        have(recipeList(phone.me, "soup", at = now - 1_000, name = "weeknight"))
        assertEquals("weeknight", phone.recipes.createList("Weeknight", recipe("pasta")))
        assertEquals(setOf(coord("soup"), coord("pasta")), coordsIn(awaitSent(30001)))
    }

    @Test fun `a list of another kind with that name keeps what's in it`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(30001, "note", listOf(listOf("d", "weeknight"), listOf("e", id(1))), now - 1_000))
        phone.recipes.createList("Weeknight", recipe("pasta"))
        val sent = awaitSent(30001)
        assertTrue(listOf("e", id(1)) in sent.tags)
        assertEquals("note", sent.content)
    }

    @Test fun `a deleted collection can be made again, without its old recipes`() = runBlocking {
        val phone = phone()
        have(recipeList(phone.me, "soup", at = now - 1_000, name = "weeknight"))
        phone.ask(30001)
        assertTrue(phone.recipes.deleteList("weeknight"))
        awaitSent(5)
        // This relay never took the deletion.
        val restarted = phone.restarted()
        assertEquals("weeknight", restarted.recipes.createList("Weeknight", recipe("pasta")))
        assertEquals(setOf(coord("pasta")), coordsIn(awaitSent(30001)))
    }

    @Test fun `moving old bookmarks over never signs a date far ahead`() = runBlocking {
        val phone = phone()
        have(recipeList(phone.me, "soup", at = now + 40L * 24 * 3600))
        assertNull(phone.recipes.addCoordinates(setOf(coord("pasta")), automatic = true))
        assertEquals(emptyList<NostrEvent>(), sent(30001))
    }

    /** Only one relay answers, which isn't enough to know there is no list. */
    private fun mostRelaysSilent() =
        RelayConfig.DEFAULTS.drop(1).forEach { relays.modes[it.url.removePrefix("wss://")] = Mode.SILENT }

    /** Runs the move of old bookmarks to the end, as at a start. Returns whether it is marked as done. */
    private suspend fun OwnListsPhone.moveOldBookmarks(): Boolean {
        val screens = withoutConstructor(
            FeedViewModel::class.java,
            "bookmarkRepo" to bookmarks, "recipeBookmarkRepo" to recipes, "processingDispatcher" to Dispatchers.Default,
            "accountSigner" to AccountSigner(relays.pool) {}.also { it.set(me) },
        )
        AndroidViewModel::class.java.getDeclaredField("application").apply { isAccessible = true }.set(screens, app)
        ViewModel::class.java.getDeclaredField("impl").apply { isAccessible = true }.let { it.set(screens, it.get(object : ViewModel() {})) }
        ownWork.of(screens)
        screens.migrateRecipeBookmarksIfNeeded()
        withTimeout(60_000) { screens.viewModelScope.coroutineContext.job.children.forEach { it.join() } }
        return storage.file("wisp_recipe_bookmark_migration_$pubkey").getBoolean("recipe_bookmarks_migrated_v1", false)
    }

    @Test fun `old bookmarks are moved again at the next start when relays didn't confirm`() = runBlocking {
        val phone = phone()
        val pasta = recipe("pasta")
        phone.events.cacheEvent(pasta)
        have(phone.me.signEvent(10003, "", listOf(listOf("e", pasta.id)), now - 1_000))
        phone.ask(10003)
        assertEquals(setOf(pasta.id), phone.bookmarks.getBookmarkedIds())

        mostRelaysSilent()
        val told = async(start = CoroutineStart.UNDISPATCHED) { phone.recipes.writeErrors.first() }
        assertFalse(phone.moveOldBookmarks())
        assertEquals(emptyList<NostrEvent>(), sent(30001))
        assertFalse("the member didn't ask for it", told.isCompleted)
        told.cancelAndJoin()

        relays.modes.clear()
        val restarted = phone.restarted()
        restarted.events.cacheEvent(pasta)
        assertTrue(restarted.moveOldBookmarks())
        assertEquals(setOf(coord("pasta")), coordsIn(awaitSent(30001)))
    }

    /** Saves an imported recipe to My Kitchen, up to what the screen is told. */
    @Suppress("UNCHECKED_CAST")
    private suspend fun OwnListsPhone.saveImported(): SousChefViewModel.PublishState.Published {
        val screen = ownWork.of(SousChefViewModel())
        val imported = RecipeParser.parse(cook.signEvent(
            30023, "## Ingredients\n- pasta\n\n## Directions\n1. Boil.",
            listOf(listOf("d", "imported"), listOf("title", "Imported"), listOf("image", "https://made-up.example/a.jpg"), listOf("t", "zapcooking")),
            now - 5_000,
        ))
        (SousChefViewModel::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(screen)
            as MutableStateFlow<SousChefViewModel.State>).value = SousChefViewModel.State.Preview(imported)
        val offline = OkHttpClient.Builder().addInterceptor { throw java.io.IOException("made up") }.build()
        screen.saveToCookbook(RecipePublisher(pool, events, blossom, RecipeVersions(pool, outbox, events, { emptyList() }), offline), recipes, me, clientTagEnabled = false)
        val end = withTimeout(60_000) {
            screen.publishState.first { it is SousChefViewModel.PublishState.Published || it is SousChefViewModel.PublishState.Error }
        }
        return end as SousChefViewModel.PublishState.Published
    }

    @Test fun `an imported recipe isn't called saved when relays didn't confirm the list`() = runBlocking {
        val phone = phone()
        mostRelaysSilent()
        val told = async(start = CoroutineStart.UNDISPATCHED) { phone.recipes.writeErrors.first() }
        assertFalse(phone.saveImported().savedToCookbook)
        assertEquals(RecipeBookmarkRepository.WRITE_UNCONFIRMED_MESSAGE, withTimeout(5_000) { told.await() })
        assertEquals(emptyList<NostrEvent>(), sent(30001))
    }

    @Test fun `an imported recipe that was saved says so`() = runBlocking {
        val phone = phone()
        val published = phone.saveImported()
        assertTrue(published.savedToCookbook)
        assertEquals(setOf("30023:${published.author}:${published.dTag}"), coordsIn(awaitSent(30001)))
    }

    // ---- lists with a private part -----------------------------------------------------------

    @Test fun `a list whose private part can't be read isn't used or built on`() = runBlocking {
        for (kind in listOf(30000, 30003)) {
            relays.events.clear()
            val case = cases.first { it.kind == kind }
            val phone = phone()
            have(phone.me.signEvent(kind, "", case.tags(1, 2), now - 100))
            phone.ask(kind)
            // Real encryption, for someone else.
            val locked = signer().let { it.nip44Encrypt("[]", signer().pubkeyHex) }
            have(phone.me.signEvent(kind, locked, listOf(listOf("d", case.name)), now - 50))
            phone.ask(kind)
            assertEquals("$case", case.values(1, 2), case.shown(phone))
        }
    }

    /** Adds entry [n] the way the app's screens do. */
    private fun OwnListsPhone.add(kind: Int, n: Int) = when (kind) {
        10000 -> { mutes.blockUser(id(n)); actions.updateMutedWords() }
        30000 -> crud.addToList("friends", id(n))
        else -> crud.addNoteToBookmarkSet("later", id(n))
    }

    @Test fun `a private list that can't be read is never replaced or published openly`() = runBlocking {
        for ((kind, tag, name) in listOf(Triple(10000, "p", null), Triple(30000, "p", "friends"), Triple(30003, "e", "later"))) {
            for (savedBefore in listOf(true, false)) {
                relays.events.clear()
                sentLists.nextCase(phones)
                val phone = phone()
                val which = "$kind, saved before: $savedBefore"
                val open = listOfNotNull(name?.let { listOf("d", it) })
                suspend fun version(vararg n: Int, at: Long, readable: Boolean = true) = phone.me.signEvent(
                    kind, phone.me.nip44Encrypt(
                        n.joinToString(",", "[", "]") { """["$tag","${id(it)}"]""" },
                        if (readable) phone.pubkey else signer().pubkeyHex,
                    ), open, at,
                )
                if (savedBefore) {
                    have(version(1, at = now - 100))
                    phone.ask(kind)
                }
                have(version(1, 2, at = now - 50, readable = false))
                phone.ask(kind)
                phone.add(kind, 3)
                // Before any relay has answered. The blocks read earlier stay too.
                val blocked = if (savedBefore) setOf(id(1), id(3)) else setOf(id(3))
                if (kind == 10000) assertEquals("$which: hidden at once", blocked, phone.mutes.getBlockedPubkeys())
                withTimeout(15_000) { while (phone.messages.isEmpty()) delay(20) }
                assertEquals(which, listOf(OwnLists.messageFor(kind, Result.NOT_LOADED)), phone.messages)
                assertEquals(which, emptyList<NostrEvent>(), sent(kind))
                if (kind == 10000) assertEquals("$which: still hidden", blocked, phone.mutes.getBlockedPubkeys())

                // Now it can be read, as when the signer app answers again.
                have(version(1, 2, at = now - 40))
                phone.ask(kind)
                phone.add(kind, 4)
                val sent = awaitSent(kind)
                assertEquals("$which: nothing openly", open, sent.tags.filterNot { it[0] == "client" })
                val inside = Nip51.parsePrivateTagsGeneric(phone.me.nip44Decrypt(sent.content, phone.pubkey)).filter { it[0] == tag }.map { it[1] }.toSet()
                assertEquals(which, if (kind == 10000) setOf(id(1), id(2), id(3), id(4)) else setOf(id(1), id(2), id(4)), inside)
            }
        }
    }

    // ---- copies of one event ---------------------------------------------------------------------

    @Test fun `a bad copy that comes first doesn't keep the genuine event out`() = runBlocking {
        val author = signer()
        for (kind in listOf(1, 0, 30023)) {
            val phone = phone()
            val tags = if (kind == 30023) listOf(listOf("d", "x")) else emptyList()
            val real = author.signEvent(kind, """{"name":"cook"}""", tags, now - 100)
            val badSignature = real.withSignature("0".repeat(128))
            val otherContent = real.copy(content = """{"name":"not them"}""")
            relays.events.clear()
            have(otherContent) // with the genuine signature
            phone.askForEvents(kind)
            assertNull("$kind", phone.events.getEvent(real.id))
            have(badSignature)
            phone.askForEvents(kind)
            assertTrue("$kind", phone.events.getEvent(real.id).let { it == null || it.content == real.content })
            relays.events.clear()
            have(real)
            phone.askForEvents(kind)
            assertEquals("$kind", real, phone.events.getEvent(real.id))
            // And a bad copy after it changes nothing.
            relays.events.clear()
            have(badSignature)
            phone.askForEvents(kind)
            assertNotNull("$kind", phone.events.getEvent(real.id))
            assertEquals("$kind", real, phone.events.getEvent(real.id))
        }
    }

    // ---- the private message inbox, as at a start ------------------------------------------------

    /** As FeedViewModel makes it. */
    private fun mover(phone: OwnListsPhone) = InboxMover(
        relays.pool, phone.outbox, { emptyList() }, { phone.signedIn }, { phone.keys.getDmRelays() },
        listSeen = { who ->
            phone.relayLists.getDmUpdatedAt(who)?.takeIf { phone.relayLists.isDmListChecked(who) }?.let {
                InboxMover.SeenList(phone.relayLists.getDmRelays(who).orEmpty(), it)
            }
        },
        onSaved = { phone.router.useInboxList(it) },
        onDeclined = { phone.router.useInboxes(it) },
        readTimeouts = OwnRecordReader.Timeouts(connectMs = 500, silentMs = 500, slowGraceMs = 200, downGraceMs = 100),
        confirmMs = 1_500, retryMs = emptyList(),
        isChecked = { phone.keys.relayListDate(10050).isChecked },
        isFromEvent = { phone.keys.relayListDate(10050).isFromEvent },
        wasEmptied = { phone.keys.hasEmptiedInboxes() },
    )
    private fun inboxTags(vararg urls: String) = urls.map { listOf("relay", it) }

    /** An earlier version saved [urls] as the inbox list. */
    private suspend fun updatedWithInboxes(vararg urls: String): OwnListsPhone {
        val old = phone()
        old.records.getValue(10050).use(forged(old.pubkey, 10050, inboxTags(*urls), now - 100), true)
        return old.updated().also { assertEquals(urls.toList(), it.keys.getDmRelays()) }
    }

    @Test fun `relays having no inbox list doesn't make a saved one theirs`() = runBlocking {
        relays.takes = { _, _ -> true }
        connected()
        val phone = updatedWithInboxes(RelayConfig.CLOSED_INBOX_RELAY, "wss://other.example.com")
        val mover = mover(phone)
        phone.own.checkSaved()
        assertTrue("the setup works", phone.keys.relayListDate(10050).isChecked)
        repeat(2) { mover.check(phone.me) }
        assertEquals("not offered", InboxMover.Notice.Hidden, mover.notice.value)
        mover.moveNow(phone.me)
        assertEquals("not signed", emptyList<Any>(), sent(10050))
        assertEquals("still in use here", listOf(RelayConfig.CLOSED_INBOX_RELAY, "wss://other.example.com"), phone.keys.getDmRelays())
    }

    @Test fun `someone with only the closed inbox saved gets ours, also after the first check`() = runBlocking {
        relays.takes = { _, _ -> true }
        connected()
        val phone = updatedWithInboxes(RelayConfig.CLOSED_INBOX_RELAY)
        phone.own.checkSaved()
        mover(phone).check(phone.me)
        assertEquals(inboxTags(RelayConfig.INBOX_RELAY), awaitSent(10050).tags)
        assertEquals(listOf(RelayConfig.INBOX_RELAY), phone.keys.getDmRelays())
    }

    @Test fun `an inbox list they published is still offered the move after the first check`() = runBlocking {
        relays.takes = { _, _ -> true }
        connected()
        val phone = updatedWithInboxes(RelayConfig.CLOSED_INBOX_RELAY, "wss://false.example.com")
        have(phone.me.signEvent(10050, "", inboxTags(RelayConfig.CLOSED_INBOX_RELAY, "wss://other.example.com"), now - 1_000))
        phone.own.checkSaved()
        val mover = mover(phone)
        mover.check(phone.me)
        assertEquals(InboxMover.Notice.Offer(others = true), mover.notice.value)
        mover.moveNow(phone.me)
        assertEquals(inboxTags(RelayConfig.INBOX_RELAY, "wss://other.example.com"), awaitSent(10050).tags)
    }

    // ---- zaps ------------------------------------------------------------------------------------

    @Test fun `a second zap can't start while the first is looking for the address`() = runBlocking {
        val cook = signer()
        val note = cook.signEvent(1, "soup", emptyList(), now - 100)
        val onItsWay = "This zap is already on its way"
        // Each way to zap, and what it's marked with while it's under way.
        val zaps = mapOf<String, Pair<String, OwnListsPhone.() -> Unit>>(
            "post" to (note.id to { actions.sendZap(note, 1_000) }),
            "profile" to (note.pubkey to { actions.sendZapToPubkey(note.pubkey, 1_000) }),
            "poll" to (note.id to { actions.sendZapPollVote(note, 0, 1_000) }),
        )
        for ((which, zap) in zaps) {
            relays.events.clear()
            val phone = phone()
            zap.second(phone)
            assertEquals("$which: shown at once", setOf(zap.first), phone.actions.zapInProgress.value)
            zap.second(phone)
            if (which == "post") assertTrue(phone.actions.sendZapAndReport(note, 1_000).isFailure)
            withTimeout(5_000) { while (phone.zapMessages.isEmpty()) delay(20) }
            assertEquals("$which: the second one says why", listOf(onItsWay), phone.zapMessages.toList())
            have(cook.signEvent(0, """{"name":"cook"}""", emptyList(), now - 100))
            phone.askForEvents(0)
            withTimeout(10_000) { phone.actions.zapInProgress.first { it.isEmpty() } }
            delay(300)
            assertEquals("$which: one zap", listOf(onItsWay, "This user has no lightning address"), phone.zapMessages.toList())
            // And the button works again.
            zap.second(phone)
            withTimeout(5_000) { while (phone.zapMessages.size < 3) delay(20) }
            phone.close()
        }
    }

    @Test fun `after a look-up that times out or is cancelled the member can zap again`() = runBlocking {
        val note = signer().signEvent(1, "soup", emptyList(), now - 100) // nobody has this cook's profile
        val phone = phone()
        val zaps = listOf<OwnListsPhone.() -> Unit>(
            { actions.sendZap(note, 1_000) },
            { actions.sendZapToPubkey(note.pubkey, 1_000) },
            { actions.sendZapPollVote(note, 0, 1_000) },
        )
        suspend fun ended() = withTimeout(10_000) { phone.actions.zapInProgress.first { it.isEmpty() } }
        for ((n, zap) in zaps.withIndex()) {
            zap(phone)
            assertEquals("$n", 1, phone.actions.zapInProgress.value.size)
            ended() // no answer in time
            withTimeout(5_000) { while (phone.zapMessages.size <= n) delay(20) }
        }
        assertTrue("${phone.zapMessages}", phone.zapMessages.all { it.startsWith("We couldn't load this person's Lightning address") })
        // "Zap instead", when its card goes away during the look-up.
        val card = launch(Dispatchers.Default) { phone.actions.sendZapAndReport(note, 1_000) }
        withTimeout(5_000) { phone.actions.zapInProgress.first { note.id in it } }
        card.cancelAndJoin()
        assertEquals(emptySet<String>(), phone.actions.zapInProgress.value)
        zaps[0](phone)
        assertEquals("it starts again", setOf(note.id), phone.actions.zapInProgress.value)
        ended()
        assertEquals(4, phone.zapMessages.size)
    }

    // ---- logging out -----------------------------------------------------------------------------

    @Test fun `logging out erases that account's block list, and switching keeps it`() = runBlocking {
        val phone = phone()
        val file = phone.storage.file("wisp_mutes_${phone.pubkey}")
        val other = phone.storage.file("wisp_mutes_${id(5)}").also { it.edit().putStringSet("blocked_pubkeys", setOf(id(6))).apply() }
        phone.mutes.blockUser(id(3))
        // Switching to another account and back.
        phone.mutes.clear()
        phone.mutes.reload(id(5))
        assertEquals(setOf(id(6)), phone.mutes.getBlockedPubkeys())
        phone.mutes.clear()
        phone.mutes.reload(phone.pubkey)
        assertEquals(setOf(id(3)), phone.mutes.getBlockedPubkeys())
        assertTrue("still waits to be published", phone.mutes.hasUnpublished)
        // Logging out, in the order the app does it.
        phone.mutes.clear()
        phone.keys.removeActiveAccount()
        assertEquals(emptyMap<String, Any>(), file.values.toMap())
        // A list that was still being read when they logged out.
        phone.mutes.loadFromEvent(phone.me.signEvent(10000, "", listOf(listOf("p", id(4))), now - 100), certain = true)
        assertEquals(emptyMap<String, Any>(), file.values.toMap())
        assertEquals("the other account's stays", setOf(id(6)), other.getStringSet("blocked_pubkeys", null))
    }
}
