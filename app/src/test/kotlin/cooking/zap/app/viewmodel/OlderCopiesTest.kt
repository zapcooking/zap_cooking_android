package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.Blossom
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.Nip65
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.FakeRelays.Mode
import cooking.zap.app.relay.OwnRecordReader.RelayRead
import cooking.zap.app.relay.OwnRecords
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.OwnLists.Draft
import cooking.zap.app.repo.OwnLists.Result
import cooking.zap.app.repo.RecipeBookmarkRepository
import cooking.zap.app.repo.SetAsideFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Lists saved by versions before 1.10.2, after the update. Each is read again once, and on a phone
 * with several accounts it's only used when the account's own relays have it.
 *
 * Set up like [OwnListsTest]: the real pool, router and repositories, with relays in this test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OlderCopiesTest {
    private val ownWork = OwnWork(this)
    @get:Rule val limit: Timeout = Timeout.seconds(180)

    private val relays = FakeRelays()
    private val dir = kotlin.io.path.createTempDirectory("older-copies").toFile()
    private val phones = ArrayList<OwnListsPhone>()
    private val now = System.currentTimeMillis() / 1000
    private val other = "e".repeat(64)

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
        fresh()
    }

    @After fun tearDown() {
        phones.forEach { it.close() }
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private fun fresh() {
        phones.forEach { it.close() }
        relays.all = Mode.ANSWERS
        relays.modes.clear()
        relays.events.clear()
        sentLists.nextCase(phones)
        relays.asked.clear()
        relays.pool.updateBlockedUrls(emptyList())
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        connected()
    }

    private fun connected() = runBlocking {
        withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } }
    }

    private fun signer() = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private fun phone(me: LocalSigner = signer(), storage: PhoneStorage = PhoneStorage()) =
        OwnListsPhone(relays, me, storage, dir).also { phones += it; ownWork.of("OwnListsPhone", it.scope) }
    private fun OwnListsPhone.restarted(): OwnListsPhone = close().let { phone(me, storage) }

    private fun have(event: NostrEvent, on: String = "*") = event.also { relays.events += on to it }
    private val sentLists = SentLists(relays)
    private fun sent(kind: Int) = sentLists.of(kind)
    private suspend fun awaitSent(kind: Int, count: Int = 1): NostrEvent = withTimeout(15_000) {
        while (sent(kind).size < count) delay(20)
        sent(kind).last()
    }

    private fun id(n: Int) = n.toString().padStart(64, '0')
    private fun url(n: Int) = "wss://r$n.example.com"

    /** One kind of list: its entries' tag, what the app has here, and what that is without a list. */
    private class Case(
        val kind: Int, val tag: String, val name: String = "", val value: (Int) -> String,
        val empty: Set<String> = emptySet(), val here: OwnListsPhone.() -> Set<String>,
    ) {
        fun tags(vararg n: Int) = (if (name.isEmpty()) emptyList() else listOf(listOf("d", name))) + n.map { listOf(tag, value(it)) }
        fun values(vararg n: Int) = n.map(value).toSet()
        override fun toString() = "kind $kind"
    }

    private val follows = Case(3, "p", value = ::id) { contacts.getFollowList().map { it.pubkey }.toSet() }
    private val relayList = Case(10002, "r", value = ::url, empty = RelayConfig.DEFAULTS.map { it.url }.toSet()) {
        keys.getRelays().map { it.url }.toSet()
    }
    /** The lists that aren't saved with their author. */
    private val shared = listOf(
        follows, relayList,
        Case(10001, "e", value = ::id) { pins.getPinnedIds() },
        Case(10003, "e", value = ::id) { bookmarks.getBookmarkedIds() },
        Case(10006, "relay", value = ::url) { keys.getBlockedRelays().toSet() },
        Case(10007, "relay", value = ::url) { keys.getSearchRelays().toSet() },
        Case(10050, "relay", value = ::url) { keys.getDmRelays().toSet() },
        Case(10012, "relay", value = ::url) { relaySets.favoriteRelays.value.toSet() },
        Case(30015, "t", "food", { "topic$it" }) { interests.getSet("food")?.hashtags.orEmpty() },
        Case(10063, "server", value = { "https://s$it.example.com" }, empty = setOf(Blossom.DEFAULT_SERVER)) { blossom.servers.value.toSet() },
    )
    /** The ones that are. */
    private val byAuthor = listOf(
        Case(30000, "p", "friends", ::id) { lists.getList(pubkey, "friends")?.members.orEmpty() },
        Case(30002, "relay", "mine", ::url) { relaySets.getSet(pubkey, "mine")?.relays.orEmpty() },
        Case(30003, "e", "later", ::id) { bookmarkSets.getSet(pubkey, "later")?.eventIds.orEmpty() },
    )

    private fun each(cases: List<Case>, test: suspend (Case) -> Unit) = runBlocking {
        for (case in cases) {
            fresh()
            test(case)
        }
    }

    /**
     * The phone after the update. The version before had [n] here as this account's checked list,
     * dated [at].
     */
    private suspend fun updated(case: Case, vararg n: Int, at: Long = now - 100, others: Boolean = true, me: LocalSigner = signer()): OwnListsPhone {
        val old = phone(me)
        old.records.getValue(case.kind).use(me.signEvent(case.kind, "", case.tags(*n), at), true)
        old.close()
        // These two are also saved by their author, and that copy is used as it is. Here the
        // account signed the list itself, so it would be known there.
        if (case.kind == 10002 || case.kind == 10050) old.storage.file("wisp_relay_lists").values.clear()
        old.storage.asBeforeRepair()
        if (others) old.storage.usedBy(other)
        return phone(me, old.storage).also {
            assertEquals("$case: the setup works", case.values(*n), case.here(it))
            assertTrue("$case: the setup works", it.own.hasUnchecked())
        }
    }

    private val OwnListsPhone.aside get() = storage.file(SetAsideFile.name(pubkey)).values

    // ---- the account's own list is on its relays --------------------------------------------------

    @Test fun `the account's own list is used, whichever is newer`() = each(shared + byAuthor) { case ->
        for (at in listOf(now - 100, now - 5_000)) {
            relays.events.clear()
            val phone = updated(case, 7, 8, at = at)
            have(phone.me.signEvent(case.kind, "", case.tags(1, 2), now - 1_000))
            phone.own.checkSaved()
            assertEquals("$case, saved at $at", case.values(1, 2), case.here(phone))
            assertTrue("$case: kept apart", phone.aside.values.any { case.value(7) in it.toString() })
            assertNull("$case: nothing to tell", phone.own.setAsideNotice.value)
            assertFalse("$case", phone.own.hasUnchecked())
            val restarted = phone.restarted()
            assertEquals("$case, after a restart", case.values(1, 2), case.here(restarted))
            relays.asked.clear()
            restarted.own.checkSaved()
            assertEquals("$case is read once", 0, relays.asks(case.kind))
            assertEquals("$case: nothing is signed by itself", emptyList<NostrEvent>(), sent(case.kind))
            phones.forEach { it.close() }
        }
    }

    @Test fun `a follow right after the update is added to the account's own list`() = runBlocking {
        val phone = updated(follows, 7, 8)
        have(phone.me.signEvent(3, "", follows.tags(1, 2), now - 1_000))
        phone.actions.toggleFollow(id(5))
        assertEquals(follows.values(1, 2, 5), awaitSent(3).tags.map { it[1] }.toSet())
    }

    @Test fun `while relays don't answer nothing is published or set aside`() = each(shared + byAuthor) { case ->
        val phone = updated(case, 7, 8)
        relays.all = Mode.SILENT
        phone.own.checkSaved()
        val result = phone.own.edit(phone.me, case.kind, case.name) { error("built on a copy that wasn't checked") }
        assertEquals("$case", Result.NOT_LOADED, result)
        assertEquals("$case", emptyList<NostrEvent>(), sent(case.kind))
        assertEquals("$case", case.values(7, 8), case.here(phone))
        assertTrue("$case: asked again later", phone.own.hasUnchecked())
    }

    @Test fun `a saved copy with a later date wins only when there was one account`() = runBlocking {
        for (others in listOf(true, false)) {
            fresh()
            val phone = updated(follows, 7, 8, others = others)
            have(phone.me.signEvent(3, "", follows.tags(1, 2), now - 1_000))
            relays.modes["relay.nostr.net"] = Mode.SILENT
            phone.own.checkSaved()
            assertEquals("others: $others", if (others) follows.values(1, 2) else follows.values(7, 8), follows.here(phone))
        }
    }

    // ---- none of the account's relays has one -------------------------------------------------------

    @Test fun `with several accounts a list no relay has is set aside, and a new one starts empty`() = each(shared) { case ->
        val phone = updated(case, 7, 8)
        phone.own.checkSaved()
        assertEquals("$case", case.empty, case.here(phone))
        assertTrue("$case: kept apart", phone.aside.values.any { case.value(7) in it.toString() && case.value(8) in it.toString() })
        val told = OwnLists.setAsideMessage(listOf(case.kind))
        assertTrue("$case has a name", told != null)
        assertEquals("$case", told, phone.own.setAsideNotice.value)
        assertEquals("$case: nothing is signed by itself", emptyList<NostrEvent>(), sent(case.kind))
        val result = phone.own.edit(phone.me, case.kind, case.name) {
            assertEquals("$case", case.empty, case.here(phone))
            Draft(case.tags(9))
        }
        assertEquals("$case", Result.DONE, result)
        assertEquals("$case", case.tags(9), awaitSent(case.kind).tags)
        val restarted = phone.restarted()
        restarted.own.checkSaved()
        assertEquals("$case, after a restart", case.values(9), case.here(restarted))
    }

    @Test fun `lists that are saved with their author stay`() = each(byAuthor) { case ->
        val phone = updated(case, 7, 8)
        phone.own.checkSaved()
        assertEquals("$case", case.values(7, 8), case.here(phone))
        assertNull("$case", phone.own.setAsideNotice.value)
    }

    @Test fun `with one account ever, a list no relay has stays`() = each(shared) { case ->
        val phone = updated(case, 7, 8, others = false)
        phone.own.checkSaved()
        assertEquals("$case", case.values(7, 8), case.here(phone))
        assertNull("$case", phone.own.setAsideNotice.value)
        assertFalse("$case", phone.own.hasUnchecked())
    }

    @Test fun `an account that was removed still counts as one`() = runBlocking {
        for (file in listOf("wisp_prefs_$other", "group_rooms_$other")) {
            fresh()
            val before = updated(follows, 7, 8, others = false)
            before.close()
            before.storage.file(file).values["x"] = true
            val phone = phone(before.me, before.storage)
            phone.own.checkSaved()
            assertEquals(file, emptySet<String>(), follows.here(phone))
        }
    }

    @Test fun `a list isn't set aside while one of the account's relays is missing`() = each(shared) { case ->
        // Which relays to ask is read from the ones the app knows, where most are enough.
        val most = case.kind == 10002 || case.kind == 10006
        val phone = updated(case, 7, 8)
        for (mode in listOf(Mode.SILENT, Mode.REFUSES, Mode.DOWN)) {
            relays.modes["relay.nostr.net"] = mode
            if (mode == Mode.DOWN) relays.pool.reconnectAll()
            phone.own.checkSaved()
            assertEquals("$case, $mode", if (most) case.empty else case.values(7, 8), case.here(phone))
            if (most) return@each
            assertNull("$case, $mode", phone.own.setAsideNotice.value)
            assertEquals("$case, $mode", Result.NOT_LOADED, phone.own.edit(phone.me, case.kind, case.name) { error("not checked") })
        }
        relays.modes.clear()
        relays.pool.reconnectAll()
        connected()
        phone.own.checkSaved()
        assertEquals("$case: once it answers", case.empty, case.here(phone))
    }

    @Test fun `a relay that never takes these lists isn't waited for`() = runBlocking {
        fun answered(vararg reads: RelayRead) = OwnRecords(emptyList(), complete = true, reads = reads.toList()).allAnswered
        val done = RelayRead("wss://nos.lol", done = true)
        assertTrue(answered(done, RelayRead("wss://purplepag.es"), RelayRead("wss://nostr.wine/")))
        assertFalse(answered(done, RelayRead("wss://relay.example.com")))

        val phone = updated(follows, 7, 8)
        val listed = RelayConfig.DEFAULTS.map { it.url } + "wss://purplepag.es"
        have(phone.me.signEvent(10002, "", listed.map { listOf("r", it) }, now - 1_000))
        relays.modes["purplepag.es"] = Mode.REFUSES
        phone.own.checkSaved()
        assertEquals(emptySet<String>(), follows.here(phone))
    }

    @Test fun `only the account's own relays can say there is none`() = runBlocking {
        val me = signer()
        val before = updated(relayList, 7, me = me) // relays that aren't on the published list
        before.records.getValue(3).use(me.signEvent(3, "", follows.tags(7, 8), now - 100), true)
        before.close()
        before.storage.asBeforeRepair()
        before.storage.file("wisp_relay_lists").values.clear()
        val phone = phone(me, before.storage)
        assertEquals(follows.values(7, 8), follows.here(phone))
        have(me.signEvent(10002, "", listOf(listOf("r", "wss://own.example.com")), now - 1_000))
        have(me.signEvent(3, "", follows.tags(1), now - 1_000), on = "own.example.com")
        relays.modes["own.example.com"] = Mode.SILENT
        phone.own.checkSaved()
        assertEquals("theirs is known", setOf("wss://own.example.com"), relayList.here(phone))
        assertEquals("the others don't count", follows.values(7, 8), follows.here(phone))
        relays.modes.clear()
        phone.own.checkSaved()
        assertEquals(follows.values(1), follows.here(phone))
    }

    /** With the same steps as the relay screen: check the list, change it here, publish it. */
    @Test fun `without a relay that's gone, following works again`() = runBlocking {
        for (published in listOf(true, false)) {
            fresh()
            val phone = updated(follows, 7, 8)
            val gone = if (published) "wss://gone.example.com" else "wss://relay.nostr.net"
            if (published) have(phone.me.signEvent(10002, "", (RelayConfig.DEFAULTS.map { it.url } + gone).map { listOf("r", it) }, now - 1_000))
            relays.modes[gone.removePrefix("wss://")] = Mode.DOWN
            if (!published) relays.pool.reconnectAll()
            phone.own.checkSaved()
            assertEquals("published: $published", Result.NOT_LOADED, phone.own.edit(phone.me, 3) { error("not checked") })

            assertTrue(phone.own.learn(phone.pubkey, 10002))
            assertTrue("shown on that screen", gone in relayList.here(phone))
            phone.keys.saveRelays(phone.keys.getRelays().filter { it.url != gone })
            assertEquals(Result.DONE, phone.own.edit(phone.me, 10002) { Draft(Nip65.buildRelayTags(phone.keys.getRelays())) })

            // The saved copy still shows someone here, so this isn't a first follow.
            phone.actions.toggleFollow(id(5))
            assertEquals("published: $published", follows.values(5), awaitSent(3).tags.map { it[1] }.toSet())
            assertEquals("published: $published", follows.values(5), follows.here(phone))
            assertEquals(OwnLists.setAsideMessage(listOf(3)), withTimeout(5_000) { phone.own.setAsideNotice.first { it != null } })
        }
    }

    // ---- what's kept ----------------------------------------------------------------------------------

    @Test fun `the copy is still there after switching accounts`() = runBlocking {
        val phone = updated(follows, 7, 8)
        phone.own.checkSaved()
        val kept = phone.aside.toMap()
        phone.contacts.clear()
        phone.contacts.reload(other)
        phone.contacts.clear()
        phone.contacts.reload(phone.pubkey)
        assertEquals(emptySet<String>(), follows.here(phone))
        assertEquals(kept, phone.aside.toMap())
        assertTrue(id(7) in phone.aside.getValue("follows").toString())
    }

    @Test fun `closing the app in the middle loses nothing and keeps one copy`() = each(shared.filter { it.name.isEmpty() && it.kind != 10063 }) { case ->
        for (own in listOf(true, false)) {
            relays.events.clear()
            val first = updated(case, 7, 8)
            val date = mapOf(
                3 to first.contacts.date, 10001 to first.pins.date, 10003 to first.bookmarks.date, 10012 to first.relaySets.favoritesDate,
            )[case.kind] ?: first.keys.relayListDate(case.kind)
            assertTrue(date.keepAside()) // Closed right after this.
            val phone = first.restarted()
            assertEquals("$case", case.values(7, 8), case.here(phone))
            if (own) have(phone.me.signEvent(case.kind, "", case.tags(1), now - 1_000))
            phone.own.checkSaved()
            assertEquals("$case", if (own) case.values(1) else case.empty, case.here(phone))
            assertTrue("$case: kept", phone.aside.values.any { case.value(7) in it.toString() })
            assertEquals("$case: one copy", emptyList<String>(), phone.aside.keys.filter { ' ' in it })
            phones.forEach { it.close() }
        }
    }

    @Test fun `what an earlier update kept of named lists stays next to the newer copy`() = each(byAuthor) { case ->
        val before = updated(case, 7, 8)
        before.close()
        val (name, key) = mapOf(
            30000 to ("wisp_lists" to "follow_sets"), 30002 to ("wisp_relay_sets" to "relay_sets"),
            30003 to ("wisp_bookmark_sets" to "bookmark_sets"),
        ).getValue(case.kind)
        val file = before.storage.file("${name}_${before.pubkey}")
        assertTrue("$case: the setup works", key in file.values)
        file.values["before_check_$key"] = "from 1.9.2"
        val phone = phone(before.me, before.storage)
        have(phone.me.signEvent(case.kind, "", case.tags(1), now - 1_000))
        phone.own.checkSaved()
        assertEquals("$case", case.values(1), case.here(phone))
        assertEquals("$case", "from 1.9.2", file.values["before_check_$key"])
        assertTrue("$case", case.value(7) in phone.aside.getValue(key).toString())
    }

    @Test fun `a second copy is kept next to the first`() {
        val file = FakeSharedPreferences()
        assertTrue(SetAsideFile.keep(file, mapOf("follows" to "a", "date" to 1L)))
        assertTrue(SetAsideFile.keep(file, mapOf("follows" to "b", "date" to 1L)))
        assertTrue(SetAsideFile.keep(file, mapOf("follows" to "b", "date" to null)))
        assertEquals(mapOf<String, Any?>("follows" to "a", "follows 2" to "b", "date" to 1L), file.values)
    }

    // ---- blocks -----------------------------------------------------------------------------------------

    private suspend fun muteList(me: LocalSigner, vararg n: Int, at: Long) = me.signEvent(
        10000, me.nip44Encrypt(Nip51.buildPrivateContent(n.map { listOf("p", id(it)) }), me.pubkeyHex), emptyList(), at,
    )
    private suspend fun blocksIn(event: NostrEvent, me: LocalSigner) =
        Nip51.parsePrivateTagsGeneric(me.nip44Decrypt(event.content, me.pubkeyHex)).filter { it[0] == "p" }.map { it[1] }.toSet()
    private fun ids(vararg n: Int) = n.map(::id).toSet()

    /** 7 and 8 were saved by the version before. 3 was blocked here, and isn't published yet. */
    private suspend fun updatedWithBlocks(checked: Boolean, others: Boolean = true): OwnListsPhone {
        val old = phone()
        old.records.getValue(10000).use(muteList(old.me, 7, 8, at = now - 100), true)
        old.mutes.blockUser(id(3))
        old.close()
        if (checked) old.storage.asBeforeRepair() else old.storage.asEarlierVersion()
        if (others) old.storage.usedBy(other)
        return phone(old.me, old.storage).also { assertEquals("the setup works", ids(3, 7, 8), it.mutes.getBlockedPubkeys()) }
    }

    @Test fun `blocks from here stay when the rest of the list is set aside`() = runBlocking {
        val phone = updatedWithBlocks(checked = true)
        phone.own.checkSaved()
        assertEquals(ids(3), phone.mutes.getBlockedPubkeys())
        assertTrue(id(7) in phone.aside.getValue("blocked_pubkeys").toString())
        assertEquals(OwnLists.setAsideMessage(listOf(10000)), phone.own.setAsideNotice.value)
        phone.actions.publishWaitingMutes()
        assertEquals(ids(3), blocksIn(awaitSent(10000), phone.me))
        assertEquals(ids(3), phone.restarted().mutes.getBlockedPubkeys())
    }

    @Test fun `blocks from here are added to the account's own list`() = runBlocking {
        val phone = updatedWithBlocks(checked = true)
        have(muteList(phone.me, 1, at = now - 5_000))
        phone.own.checkSaved()
        phone.actions.publishWaitingMutes()
        assertEquals(ids(1, 3), blocksIn(awaitSent(10000), phone.me))
        assertEquals(ids(1, 3), phone.mutes.getBlockedPubkeys())
    }

    /** 1.9 didn't save which blocks were its own, so none of them can be told apart. */
    @Test fun `blocks from a version that didn't tell them apart are added only with one account`() = runBlocking {
        for (others in listOf(true, false)) {
            fresh()
            val phone = updatedWithBlocks(checked = false, others = others)
            have(muteList(phone.me, 1, at = now - 1_000))
            phone.own.checkSaved()
            assertEquals("others: $others", if (others) ids(1) else ids(1, 3, 7, 8), phone.mutes.getBlockedPubkeys())
            if (others) assertTrue(id(7) in phone.aside.getValue("blocked_pubkeys").toString())
        }
    }

    @Test fun `blocks that aren't on the published list are set aside with one message`() = runBlocking {
        val phone = updatedWithBlocks(checked = false)
        have(muteList(phone.me, 1, 7, at = now - 1_000))
        phone.own.checkSaved()
        assertEquals(ids(1, 7), phone.mutes.getBlockedPubkeys())
        assertEquals(
            "Some blocks saved on this phone weren't on this account's published block list. " +
                "They may have come from another account, so they no longer apply here. Please check your blocks.",
            phone.own.setAsideNotice.value,
        )
        phone.own.hideSetAsideNotice() // Another account is opened.
        val again = phone.restarted()
        assertNull(again.own.setAsideNotice.value)
        again.own.checkSaved()
        assertEquals("not read yet, so it's shown again", OwnLists.SOME_BLOCKS_MESSAGE, again.own.setAsideNotice.value)
        again.own.setAsideNoticeSeen()
        assertNull(again.own.setAsideNotice.value)
        val restarted = again.restarted()
        restarted.own.checkSaved()
        assertNull("only once", restarted.own.setAsideNotice.value)
        assertEquals(ids(1, 7), restarted.mutes.getBlockedPubkeys())
    }

    @Test fun `without a block set aside there is no message about some of them`() = runBlocking {
        // All of them are on the published list.
        val listed = updatedWithBlocks(checked = false)
        have(muteList(listed.me, 1, 3, 7, 8, at = now - 1_000))
        listed.own.checkSaved()
        assertEquals(ids(1, 3, 7, 8), listed.mutes.getBlockedPubkeys())
        assertNull(listed.own.setAsideNotice.value)

        // One account ever, so they all stay.
        fresh()
        val alone = updatedWithBlocks(checked = false, others = false)
        have(muteList(alone.me, 1, at = now - 1_000))
        alone.own.checkSaved()
        assertEquals(ids(1, 3, 7, 8), alone.mutes.getBlockedPubkeys())
        assertNull(alone.own.setAsideNotice.value)

        // No published list, which has a message of its own.
        fresh()
        val none = updatedWithBlocks(checked = false)
        none.own.checkSaved()
        assertEquals(emptySet<String>(), none.mutes.getBlockedPubkeys())
        assertEquals(OwnLists.setAsideMessage(listOf(10000)), none.own.setAsideNotice.value)
        none.own.setAsideNoticeSeen()
        assertNull(none.own.setAsideNotice.value)
    }

    @Test fun `the message about blocks also comes when the list could only be unlocked later`() = runBlocking {
        val phone = updatedWithBlocks(checked = false)
        have(muteList(phone.me, 1, at = now - 1_000))
        phone.signer = object : NostrSigner by phone.me {
            override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String): String = error("not now")
        }
        phone.own.checkSaved()
        assertEquals("nothing changed yet", ids(3, 7, 8), phone.mutes.getBlockedPubkeys())
        assertNull(phone.own.setAsideNotice.value)
        val restarted = phone.restarted()
        restarted.own.checkSaved()
        assertEquals(ids(1), restarted.mutes.getBlockedPubkeys())
        assertEquals(OwnLists.SOME_BLOCKS_MESSAGE, restarted.own.setAsideNotice.value)
    }

    @Test fun `two messages come one after the other, and only what was read is done`() = runBlocking {
        val phone = phone()
        phone.aside["not_told"] = setOf("3", SetAsideFile.SOME_BLOCKS)
        phone.own.checkSaved()
        assertEquals(OwnLists.setAsideMessage(listOf(3)), phone.own.setAsideNotice.value)
        phone.aside["not_told"] = setOf("3", "10001", SetAsideFile.SOME_BLOCKS) // while the first is on screen
        phone.own.setAsideNoticeSeen()
        assertEquals(OwnLists.setAsideMessage(listOf(10001)), phone.own.setAsideNotice.value)
        phone.own.setAsideNoticeSeen()
        assertEquals(OwnLists.SOME_BLOCKS_MESSAGE, phone.own.setAsideNotice.value)
        phone.own.setAsideNoticeSeen()
        assertNull(phone.own.setAsideNotice.value)

        // The message about all blocks already says it.
        phone.aside["not_told"] = setOf("10000", SetAsideFile.SOME_BLOCKS)
        phone.own.checkSaved()
        assertEquals(OwnLists.setAsideMessage(listOf(10000)), phone.own.setAsideNotice.value)
        phone.own.setAsideNoticeSeen()
        assertNull(phone.own.setAsideNotice.value)
    }

    @Test fun `logging out also erases the blocks that were set aside`() = runBlocking {
        val phone = updatedWithBlocks(checked = true)
        phone.own.checkSaved()
        phone.aside["follows"] = "stays"
        phone.mutes.clear()
        phone.keys.removeActiveAccount()
        assertFalse(phone.aside.values.any { id(7) in it.toString() })
        assertEquals("stays", phone.aside["follows"])
    }

    // ---- recipe bookmarks --------------------------------------------------------------------------------

    @Test fun `saved recipes aren't kept on the phone, so there is nothing to repair`() = runBlocking {
        val phone = phone()
        val dish = "30023:${"c".repeat(64)}:soup"
        val list = RecipeBookmarkRepository.DEFAULT_LIST_DTAG
        have(phone.me.signEvent(30001, "", listOf(listOf("d", list), listOf("title", "Saved"), listOf("a", dish)), now - 100))
        phone.ask(30001)
        assertEquals(setOf(dish), phone.recipes.bookmarkedCoordinates.value)
        assertEquals(emptySet<String>(), phone.restarted().recipes.bookmarkedCoordinates.value)
    }

    // ---- chat rooms ----------------------------------------------------------------------------------------

    private val host = "wss://rooms.example.com"

    /** Soup is only here. Stew and pie are saved for a second account too. */
    private fun withRooms(others: Boolean = true): OwnListsPhone {
        val old = phone()
        for (room in listOf("soup", "stew", "pie")) old.groups.addGroup(host, room, localName = room)
        old.close()
        old.storage.asBeforeRepair()
        if (others) old.storage.file("group_rooms_$other").values["rooms"] = setOf("wss://Rooms.example.com/|stew", "$host|pie")
        return phone(old.me, old.storage)
    }
    private val OwnListsPhone.rooms get() = groups.getJoinedGroupKeys().map { it.second }.toSet()
    private suspend fun haveRooms(phone: OwnListsPhone, vararg rooms: String) =
        have(phone.me.signEvent(10009, "", rooms.map { listOf("group", it, host) }, now - 1_000))

    @Test fun `rooms saved for two accounts are set aside when they aren't on the published list`() = runBlocking {
        for (published in listOf(true, false)) {
            fresh()
            val phone = withRooms()
            if (published) haveRooms(phone, "pie")
            phone.own.checkSaved()
            assertEquals("published: $published", if (published) setOf("soup", "pie") else setOf("soup"), phone.rooms)
            assertTrue("stew" in phone.aside.getValue("rooms").toString())
            val message = if (published) OwnLists.SOME_ROOMS_MESSAGE else OwnLists.setAsideMessage(listOf(10009))
            assertEquals("published: $published", message, phone.own.setAsideNotice.value)
            phone.own.setAsideNoticeSeen()
            assertNull("only once", phone.own.setAsideNotice.value)
            assertFalse(phone.own.hasUnchecked())
            assertEquals("after a restart", phone.rooms, phone.restarted().rooms)
        }
    }

    @Test fun `the messages about some blocks and some rooms come one after the other`() = runBlocking {
        val phone = updated(follows)
        phone.aside["not_told"] = setOf("3", SetAsideFile.SOME_BLOCKS, SetAsideFile.SOME_ROOMS)
        phone.own.checkSaved()
        for (message in listOf(OwnLists.setAsideMessage(listOf(3)), OwnLists.SOME_BLOCKS_MESSAGE, OwnLists.SOME_ROOMS_MESSAGE)) {
            assertEquals(message, phone.own.setAsideNotice.value)
            phone.own.setAsideNoticeSeen()
        }
        assertNull(phone.own.setAsideNotice.value)
    }

    @Test fun `with one account ever, all rooms stay`() = runBlocking {
        val phone = withRooms(others = false)
        phone.own.checkSaved()
        assertEquals(setOf("soup", "stew", "pie"), phone.rooms)
        assertNull(phone.own.setAsideNotice.value)
    }

    @Test fun `a room they join or open now stays, and one that only arrives on a list is still compared`() = runBlocking {
        val phone = withRooms()
        phone.groups.addGroup(host, "stew")
        phone.groups.addFromList(host, "pie", "Pie")
        phone.own.checkSaved()
        assertEquals(setOf("soup", "stew"), phone.rooms)
    }

    @Test fun `the room list waits until the rooms were compared`() = runBlocking {
        val phone = withRooms()
        haveRooms(phone, "pie")
        val vm = ownWork.of(GroupListViewModel(phone.app))
        vm.init(phone.groups, relays.pool, pubkey = phone.pubkey, ownLists = phone.own)
        relays.all = Mode.SILENT
        assertTrue(vm.silentJoin(host, "bread", phone.me))
        delay(4_000)
        assertEquals("nothing is sent", emptyList<NostrEvent>(), sent(10009))
        assertEquals("nothing is lost", setOf("soup", "stew", "pie", "bread"), phone.rooms)
        relays.all = Mode.ANSWERS
        assertTrue(vm.silentJoin(host, "tea", phone.me))
        val list = awaitSent(10009).tags.filter { it[0] == "group" }.map { it[1] }.toSet()
        assertEquals(setOf("soup", "pie", "bread", "tea"), list)
        vm.reset()
    }

    // ---- what the member reads --------------------------------------------------------------------------------

    @Test fun `the message names every list, once, and names no account`() = runBlocking {
        assertEquals(
            "We couldn't find this account's follows on its relays, so they were reset. " +
                "The copy saved on this phone may have come from another account. We set it aside.",
            OwnLists.setAsideMessage(listOf(3)),
        )
        assertTrue("follows and bookmarks on" in OwnLists.setAsideMessage(listOf(10003, 3)).orEmpty())
        assertTrue("follows, bookmarks and chat rooms on" in OwnLists.setAsideMessage(listOf(10009, 10003, 3)).orEmpty())
        assertNull(OwnLists.setAsideMessage(emptyList()))

        val first = updated(follows, 7, 8)
        first.own.checkSaved()
        val message = OwnLists.setAsideMessage(listOf(3))
        assertEquals(message, first.own.setAsideNotice.value)
        first.own.hideSetAsideNotice() // Another account is opened.
        assertNull(first.own.setAsideNotice.value)
        val phone = first.restarted()
        assertNull(phone.own.setAsideNotice.value)
        phone.own.checkSaved()
        assertEquals("not read yet, so it's shown again", message, phone.own.setAsideNotice.value)
        phone.own.setAsideNoticeSeen()
        assertNull(phone.own.setAsideNotice.value)
        val restarted = phone.restarted()
        restarted.own.checkSaved()
        assertNull("only once", restarted.own.setAsideNotice.value)
    }

    @Test fun `an empty copy goes without a word`() = runBlocking {
        val phone = updated(follows)
        phone.own.checkSaved()
        assertNull(phone.own.setAsideNotice.value)
        assertFalse(phone.own.hasUnchecked())
    }
}
