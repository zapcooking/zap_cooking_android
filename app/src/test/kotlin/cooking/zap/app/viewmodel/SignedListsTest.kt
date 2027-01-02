package cooking.zap.app.viewmodel

import cooking.zap.app.lazarus.LazarusLocalStores
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip04
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.FakeRelays.Mode
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.LightningAddressRemoval
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.OwnLists.Draft
import cooking.zap.app.repo.OwnLists.Result
import cooking.zap.app.repo.ProfileContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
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
 * A new version of a list or profile starts from the one the member signed, and changes one
 * thing in it. What was private stays private, and what the app doesn't know stays in there.
 *
 * Set up like [OwnListsTest]: the real pool, router and repositories, with relays in this test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SignedListsTest {
    private val ownWork = OwnWork(this)
    @get:Rule val limit: Timeout = Timeout.seconds(120)

    private val relays = FakeRelays()
    private val dir = kotlin.io.path.createTempDirectory("signed-lists").toFile()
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

    /** Opened again after the update, from a version that didn't check signatures, or one that did. */
    private fun OwnListsPhone.updated(checked: Boolean): OwnListsPhone {
        close()
        if (checked) storage.asBeforeSignedLists() else storage.asEarlierVersion()
        return phone(me, storage)
    }

    private fun fresh() {
        phones.forEach { it.close() }
        relays.all = Mode.ANSWERS
        relays.modes.clear()
        relays.events.clear()
        sentLists.nextCase(phones)
    }

    private fun have(event: NostrEvent) = event.also { relays.events += "*" to it }
    private val sentLists = SentLists(relays)
    private fun sent(kind: Int) = sentLists.of(kind)
    private suspend fun awaitSent(kind: Int, count: Int = 1): NostrEvent = withTimeout(15_000) {
        while (sent(kind).size < count) delay(20)
        sent(kind).last()
    }
    private suspend fun awaitMessage(phone: OwnListsPhone) = withTimeout(15_000) {
        while (phone.messages.isEmpty()) delay(20)
        phone.messages.toList()
    }

    private fun id(n: Int) = n.toString().padStart(64, '0')

    /** The three lists that can have private entries. The bookmark list has no name. */
    private class Sort(val kind: Int, val tag: String, val name: String?) {
        fun open(vararg more: List<String>) = listOfNotNull(name?.let { listOf("d", it) }) + more
        override fun toString() = "kind $kind"
    }
    private val people = Sort(30000, "p", "friends")
    private val set = Sort(30003, "e", "later")
    private val bookmarks = Sort(10003, "e", null)
    private val all = listOf(people, set, bookmarks)
    private fun Sort.entry(n: Int) = listOf(tag, id(n))

    private fun text(vararg tags: List<String>) = Nip51.buildPrivateContent(tags.toList())
    private suspend fun OwnListsPhone.version(
        sort: Sort, open: List<List<String>>, vararg private: List<String>, at: Long = now - 100,
    ) = me.signEvent(sort.kind, me.nip44Encrypt(text(*private), pubkey), open, at)

    private suspend fun OwnListsPhone.inside(event: NostrEvent) =
        Nip51.parsePrivateTagsGeneric(me.nip44Decrypt(event.content, pubkey))

    private fun OwnListsPhone.change(sort: Sort, n: Int, add: Boolean) = when (sort) {
        people -> if (add) crud.addToList("friends", id(n)) else crud.removeFromList("friends", id(n))
        set -> if (add) crud.addNoteToBookmarkSet("later", id(n)) else crud.removeNoteFromBookmarkSet("later", id(n))
        else -> crud.changeBookmark(id(n), add)
    }
    private fun OwnListsPhone.shown(sort: Sort) = when (sort) {
        people -> lists.getList(pubkey, "friends")?.members
        set -> bookmarkSets.getSet(pubkey, "later")?.eventIds
        else -> bookmarks.getBookmarkedIds()
    }.orEmpty()
    private fun ids(vararg n: Int) = n.map(::id).toSet()

    // ---- both sides stay apart ---------------------------------------------------------------

    @Test fun `a change touches one entry, and each side keeps the rest`() = runBlocking {
        for (sort in all) {
            fresh()
            val phone = phone()
            val open = sort.open(sort.entry(1) + "wss://hint.example.com", listOf("x", "unknown"), listOf("title", "Open name"))
            val hidden = listOf(sort.entry(2), listOf("y", "unknown too"))
            have(phone.version(sort, open, *hidden.toTypedArray()))
            phone.ask(sort.kind)
            assertEquals("$sort", ids(1, 2), phone.shown(sort))

            phone.change(sort, 3, add = true)
            val added = awaitSent(sort.kind)
            assertEquals("$sort: open", if (sort == bookmarks) open + listOf(sort.entry(3)) else open, added.tags)
            assertEquals("$sort: private", if (sort == bookmarks) hidden else hidden + listOf(sort.entry(3)), phone.inside(added))
            assertEquals("$sort", ids(1, 2, 3), phone.shown(sort))

            // Out of both sides, also after a restart.
            phone.close()
            val restarted = phone(phone.me, phone.storage)
            assertEquals("$sort, after a restart", ids(1, 2, 3), restarted.shown(sort))
            restarted.change(sort, 1, add = false)
            restarted.change(sort, 2, add = false)
            restarted.change(sort, 3, add = false)
            val removed = awaitSent(sort.kind, 4)
            assertEquals("$sort: open", open.drop(if (sort.name == null) 1 else 2).let { rest -> sort.open() + rest }, removed.tags)
            assertEquals("$sort: private", hidden.drop(1), phone.inside(removed))
        }
    }

    @Test fun `adding what is there already, on either side, changes nothing`() = runBlocking {
        for (sort in all) {
            fresh()
            val phone = phone()
            have(phone.version(sort, sort.open(sort.entry(1)), sort.entry(2)))
            phone.change(sort, 1, add = true)
            phone.change(sort, 2, add = true)
            phone.change(sort, 9, add = false)
            phone.change(sort, 3, add = true) // one that does
            awaitSent(sort.kind)
            delay(300)
            assertEquals("$sort", 1, sent(sort.kind).size)
        }
    }

    @Test fun `a list with both kinds of entries isn't called private, and a fully private one is`() = runBlocking {
        val phone = phone()
        suspend fun private(sort: Sort, vararg open: List<String>): Boolean {
            relays.events.clear()
            have(phone.version(sort, sort.open(*open), sort.entry(2), at = now - 100 + asked++))
            phone.ask(sort.kind)
            return if (sort == people) phone.lists.getList(phone.pubkey, "friends")!!.isPrivate
            else phone.bookmarkSets.getSet(phone.pubkey, "later")!!.isPrivate
        }
        for (sort in listOf(people, set)) {
            assertTrue("$sort", private(sort))
            assertFalse("$sort", private(sort, sort.entry(1)))
        }
    }
    private var asked = 0

    @Test fun `new lists start as the member chose`() = runBlocking {
        for ((kind, private) in listOf(30000 to true, 30000 to false, 30003 to true, 30003 to false)) {
            fresh()
            val phone = phone()
            if (kind == 30000) phone.crud.createList("My List", private) else phone.crud.createBookmarkSet("My List", private)
            val made = awaitSent(kind)
            val title = listOf("title", "My List")
            assertEquals("$kind", listOf(listOf("d", "my-list")) + if (private) emptyList() else listOf(title), made.tags)
            if (private) assertEquals("$kind", listOf(title), phone.inside(made)) else assertEquals("$kind", "", made.content)
            val entry = if (kind == 30000) people.entry(1) else set.entry(1)
            if (kind == 30000) phone.crud.addToList("my-list", id(1)) else phone.crud.addNoteToBookmarkSet("my-list", id(1))
            val added = awaitSent(kind, 2)
            // A people list without anybody in it counts as private.
            if (private || kind == 30000) {
                assertEquals("$kind", made.tags, added.tags)
                assertTrue("$kind", entry in phone.inside(added))
            } else {
                assertEquals("$kind", made.tags + listOf(entry), added.tags)
            }
        }
    }

    // ---- a private part that can't be read -----------------------------------------------------

    @Test fun `text the app doesn't recognise stays in the list, and nothing private is added to it`() = runBlocking {
        for (sort in listOf(people, set)) {
            fresh()
            val phone = phone()
            have(phone.me.signEvent(sort.kind, "some other form", sort.open(sort.entry(1), sort.entry(2)), now - 100))
            phone.ask(sort.kind)
            phone.change(sort, 3, add = true)
            assertEquals("$sort", listOf(OwnLists.messageFor(sort.kind, Result.NOT_LOADED)), awaitMessage(phone))
            assertEquals("$sort", emptyList<NostrEvent>(), sent(sort.kind))
            phone.change(sort, 2, add = false)
            val removed = awaitSent(sort.kind)
            assertEquals("$sort", sort.open(sort.entry(1)), removed.tags)
            assertEquals("$sort", "some other form", removed.content)
        }
        // Only that, and nobody openly: it counts as private.
        fresh()
        val phone = phone()
        have(phone.me.signEvent(30003, "some other form", set.open(), now - 100))
        phone.ask(30003)
        assertTrue(phone.bookmarkSets.getSet(phone.pubkey, "later")!!.isPrivate)
    }

    @Test fun `the bookmark list can be changed without reading its private part, which stays`() = runBlocking {
        val phone = phone()
        val locked = signer().nip44Encrypt(text(listOf("e", id(2))), signer().pubkeyHex)
        for ((n, content) in listOf(locked, "some other form").withIndex()) {
            relays.events.clear()
            sentLists.nextCase(emptyList()) // the same account goes on
            // The second is newer than the change before it.
            have(phone.me.signEvent(10003, content, listOf(listOf("e", id(1)), listOf("x", "unknown")), now - 100 + n * 150))
            phone.ask(10003)
            phone.change(bookmarks, 3, add = true)
            val sent = awaitSent(10003)
            assertEquals(listOf(listOf("e", id(1)), listOf("x", "unknown"), listOf("e", id(3))), sent.tags)
            assertEquals("unchanged", content, sent.content)
        }
    }

    @Test fun `the older form of encryption is read too`() = runBlocking {
        for (sort in all) {
            fresh()
            val keys = Keys.generate()
            val phone = phone(LocalSigner(keys.privkey, keys.pubkey))
            val content = Nip04.encrypt(text(sort.entry(2)), Nip04.computeSharedSecret(keys.privkey, keys.pubkey))
            have(phone.me.signEvent(sort.kind, content, sort.open(sort.entry(1)), now - 100))
            phone.ask(sort.kind)
            assertEquals("$sort", ids(1, 2), phone.shown(sort))
            phone.change(sort, 1, add = false)
            val sent = awaitSent(sort.kind)
            assertEquals("$sort", sort.open(), sent.tags)
            assertEquals("$sort: as it was", content, sent.content)
            phone.change(sort, 2, add = false)
            assertEquals("$sort", emptyList<Any>(), phone.inside(awaitSent(sort.kind, 2)))
        }
    }

    // ---- copies saved before the two sides were kept apart --------------------------------------

    /** The phone after the update, with a saved copy of [version] that doesn't say what was private. */
    private suspend fun updatedWith(sort: Sort, version: suspend OwnListsPhone.() -> NostrEvent, checked: Boolean): OwnListsPhone {
        val old = phone()
        val event = old.version()
        old.records.getValue(sort.kind).use(event, true)
        val shown = old.shown(sort)
        return old.updated(checked).also { assertEquals("$sort: the setup works", shown, it.shown(sort)) }
    }

    @Test fun `an old copy is read again before a change, also with the same date`() = runBlocking {
        for (sort in all) for (checked in listOf(true, false)) {
            fresh()
            lateinit var signed: NostrEvent
            val open = sort.open(sort.entry(1), listOf("x", "unknown"))
            val phone = updatedWith(sort, { version(sort, open, sort.entry(2), listOf("title", "Secret")).also { signed = it } }, checked)
            have(signed)
            phone.change(sort, 3, add = true)
            val sent = awaitSent(sort.kind)
            val which = "$sort, checked before: $checked"
            assertEquals(which, if (sort == bookmarks) open + listOf(sort.entry(3)) else open, sent.tags)
            val hidden = listOf(sort.entry(2), listOf("title", "Secret"))
            assertEquals(which, if (sort == bookmarks) hidden else hidden + listOf(sort.entry(3)), phone.inside(sent))
        }
    }

    @Test fun `nothing is signed from an old copy while the list can't be read`() = runBlocking {
        for (sort in all) for (checked in listOf(true, false)) {
            fresh()
            val phone = updatedWith(sort, { version(sort, sort.open(sort.entry(1)), sort.entry(2)) }, checked)
            relays.all = Mode.SILENT
            phone.change(sort, 3, add = true)
            assertEquals("$sort, $checked", listOf(OwnLists.messageFor(sort.kind, Result.NOT_LOADED)), awaitMessage(phone))
            assertEquals("$sort, $checked", emptyList<NostrEvent>(), sent(sort.kind))
            assertEquals("$sort, $checked", ids(1, 2), phone.shown(sort))
        }
    }

    @Test fun `when relays surely have none, all of an old copy becomes private`() = runBlocking {
        for (sort in all) for (checked in listOf(true, false)) {
            fresh()
            val which = "$sort, checked before: $checked"
            val phone = updatedWith(sort, { version(sort, sort.open(sort.entry(1)), sort.entry(2), listOf("title", "Secret")) }, checked)
            phone.change(sort, 3, add = true)
            val sent = awaitSent(sort.kind)
            assertEquals(which, if (sort == bookmarks) listOf(sort.entry(3)) else sort.open(), sent.tags)
            val expected = setOf(sort.entry(1), sort.entry(2)) +
                if (sort == bookmarks) emptySet() else setOf(sort.entry(3), listOf("title", "Secret"))
            assertEquals(which, expected, phone.inside(sent).toSet())
            assertEquals(which, ids(1, 2, 3), phone.shown(sort))
        }
    }

    @Test fun `an old copy isn't made private while one of the member's relays is missing`() = runBlocking {
        for (sort in all) for (atStart in listOf(true, false)) {
            fresh()
            val which = "$sort, at the start: $atStart"
            val phone = updatedWith(sort, { version(sort, sort.open(sort.entry(1)), sort.entry(2)) }, checked = true)
            relays.modes["relay.nostr.net"] = Mode.REFUSES
            if (atStart) phone.own.checkSaved()
            phone.change(sort, 3, add = true)
            assertEquals(which, listOf(OwnLists.messageFor(sort.kind, Result.NOT_LOADED)), awaitMessage(phone))
            assertEquals(which, emptyList<NostrEvent>(), sent(sort.kind))
            assertEquals(which, ids(1, 2), phone.shown(sort))
            // A restart doesn't make it certain.
            phone.close()
            val restarted = phone(phone.me, phone.storage)
            restarted.change(sort, 3, add = true)
            awaitMessage(restarted)
            assertEquals(which, emptyList<NostrEvent>(), sent(sort.kind))
            relays.modes.clear()
            restarted.change(sort, 3, add = true)
            assertFalse(which, sort.entry(1) in awaitSent(sort.kind).tags)
        }
    }

    /** A signer app that signs, but doesn't encrypt: it refuses, or answers with something else. */
    private class NoEncryption(private val me: LocalSigner, private val answer: ((String) -> String)?) : NostrSigner by me {
        override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String) = answer?.invoke(plaintext) ?: error("refused")
    }

    @Test fun `when encrypting fails nothing is signed, and the copy stays`() = runBlocking {
        val answers = listOf<((String) -> String)?>(null, { "" }, { it })
        for (sort in all) for ((n, answer) in answers.withIndex()) for (none in listOf(true, false)) {
            fresh()
            val which = "$sort, answer $n, relays have none: $none"
            lateinit var signed: NostrEvent
            val phone = updatedWith(sort, { version(sort, sort.open(sort.entry(1)), sort.entry(2)).also { signed = it } }, checked = true)
            if (!none) have(signed)
            phone.signer = NoEncryption(phone.me, answer)
            // The bookmark list only needs it when the private side changes.
            val remove = sort == bookmarks && !none
            phone.change(sort, if (remove) 2 else 3, add = !remove)
            delay(1_200)
            assertEquals(which, emptyList<NostrEvent>(), sent(sort.kind))
            assertEquals(which, ids(1, 2), phone.shown(sort))
            phone.signer = phone.me
            phone.change(sort, 3, add = true)
            val sent = awaitSent(sort.kind)
            assertTrue(which, sort.entry(2) in phone.inside(sent) && sort.entry(2) !in sent.tags)
        }
    }

    /** An earlier version signs an emptied private set without a private part, and remembers that it's private. */
    @Test fun `an emptied private set stays private`() = runBlocking {
        for (case in listOf("on relays", "relays have none", "emptied on another phone")) {
            fresh()
            val first = phone()
            val emptied = first.me.signEvent(30003, "", set.open(), now - 50)
            first.records.getValue(30003).use(first.version(set, set.open(), set.entry(1)), true)
            val phone = if (case == "emptied on another phone") first else {
                first.close()
                val file = first.storage.file("wisp_bookmark_sets_${first.pubkey}")
                val saved = file.values.getValue("bookmark_sets") as String
                assertTrue("the setup works", id(1) in saved && "\"isPrivate\":true" in saved)
                file.values["bookmark_sets"] = saved.replace("\"${id(1)}\"", "")
                first.updated(checked = true)
            }
            if (case != "relays have none") have(emptied)
            if (case == "emptied on another phone") phone.ask(30003) else phone.own.checkSaved()
            fun isPrivate(p: OwnListsPhone) = p.bookmarkSets.getSet(p.pubkey, "later")!!.isPrivate
            assertEquals(case, emptySet<String>(), phone.shown(set))
            assertTrue("$case: shown as private", isPrivate(phone))
            phone.close()
            val restarted = phone(phone.me, phone.storage)
            assertTrue("$case: after a restart", isPrivate(restarted))
            restarted.change(set, 3, add = true)
            val sent = awaitSent(30003)
            assertEquals(case, set.open(), sent.tags)
            assertEquals(case, listOf(set.entry(3)), restarted.inside(sent))
        }
        // A public one isn't made private by being empty.
        fresh()
        val phone = phone()
        have(phone.me.signEvent(30003, "", set.open(set.entry(1)), now - 100))
        phone.change(set, 1, add = false)
        awaitSent(30003)
        phone.change(set, 2, add = true)
        assertEquals(set.open(set.entry(2)), awaitSent(30003, 2).tags)
    }

    @Test fun `a copy that's cleared while a signer app is open isn't replaced by one entry`() = runBlocking {
        val phone = phone()
        have(phone.version(bookmarks, listOf(listOf("e", id(1))), listOf("e", id(2))))
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        var waits = false
        phone.signer = object : NostrSigner by phone.me {
            override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String): String {
                if (waits) { asked.complete(Unit); answer.await() }
                error("refused")
            }
        }
        phone.ask(10003)
        waits = true
        phone.change(bookmarks, 3, add = true)
        withTimeout(10_000) { asked.await() }
        phone.bookmarks.clear() // as "add account" does, with this one still in use
        answer.complete(Unit)
        assertEquals(listOf(OwnLists.messageFor(10003, Result.NOT_LOADED)), awaitMessage(phone))
        assertEquals(emptyList<NostrEvent>(), sent(10003))
    }

    // ---- the last check before signing -----------------------------------------------------------

    @Test fun `a version that would make a private entry public isn't signed`() = runBlocking {
        for (sort in all) {
            fresh()
            val phone = phone()
            val signed = have(phone.version(sort, sort.open(sort.entry(1)), sort.entry(2), listOf("title", "Secret")))
            phone.ask(sort.kind)
            suspend fun edit(vararg tags: List<String>, content: String = signed.content) =
                phone.own.edit(phone.me, sort.kind, sort.name.orEmpty()) { Draft(sort.open(*tags), content) }
            assertEquals("$sort", Result.STOPPED, edit(sort.entry(1), sort.entry(2)))
            assertEquals("$sort: another hint", Result.STOPPED, edit(sort.entry(1), sort.entry(2) + "wss://hint.example.com"))
            assertEquals("$sort: the title", Result.STOPPED, edit(sort.entry(1), listOf("title", "Secret")))
            assertEquals("$sort", emptyList<NostrEvent>(), sent(sort.kind))
            assertEquals("$sort: nothing new", Result.DONE, edit(sort.entry(1), sort.entry(5)))
        }
    }

    @Test fun `an entry that was on both sides already doesn't stop a change`() = runBlocking {
        for (sort in all) {
            fresh()
            val phone = phone()
            have(phone.version(sort, sort.open(sort.entry(1), sort.entry(2)), sort.entry(2)))
            phone.change(sort, 3, add = true)
            val sent = awaitSent(sort.kind)
            assertTrue("$sort", sort.entry(2) in sent.tags && sort.entry(2) in phone.inside(sent))
            phone.change(sort, 2, add = false)
            val removed = awaitSent(sort.kind, 2)
            assertFalse("$sort", sort.entry(2) in removed.tags || sort.entry(2) in phone.inside(removed))
        }
    }

    @Test fun `a private part that wasn't read can't be left out`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(30003, "some other form", set.open(set.entry(1)), now - 100))
        phone.ask(30003)
        assertEquals(Result.STOPPED, phone.own.edit(phone.me, 30003, "later") { Draft(set.open(set.entry(1), set.entry(3))) })
        assertEquals(emptyList<NostrEvent>(), sent(30003))
    }

    // ---- Data Recovery ----------------------------------------------------------------------------

    @Test fun `bookmarks brought back by Data Recovery stay private at the next change`() = runBlocking {
        val phone = phone()
        val stores = LazarusLocalStores(
            phone.contacts, phone.mutes, phone.bookmarks, phone.profiles, phone.relayLists, phone.keys, phone.events, phone.pool,
        )
        val hidden = listOf(listOf("e", id(2)), listOf("a", "30023:${id(7)}:soup"))
        val restored = have(phone.version(bookmarks, listOf(listOf("e", id(1)), listOf("x", "unknown")), *hidden.toTypedArray()))
        stores.applyRestored(restored, hidden)
        assertEquals("shown", ids(1, 2), phone.shown(bookmarks))
        phone.change(bookmarks, 3, add = true)
        val sent = awaitSent(10003)
        assertEquals(restored.tags + listOf(listOf("e", id(3))), sent.tags)
        assertEquals(hidden, phone.inside(sent))
    }

    // ---- profile -------------------------------------------------------------------------------------

    private val profile = """{"name":"me","about":"old","website":"https://example.com","clink_offer":"noffer1abc","lud16":"me@example.com","bot":false,"birthday":{"year":1990}}"""
    private val profileTags = listOf(listOf("i", "github:me", "proof"), listOf("x", "unknown"))
    private fun fields(event: NostrEvent) = Json.parseToJsonElement(event.content).jsonObject

    private fun editor(phone: OwnListsPhone): ProfileViewModel {
        fun text() = MutableStateFlow("")
        val about = text()
        val publishing = MutableStateFlow(false)
        val error = MutableStateFlow<String?>(null)
        return withoutConstructor(
            ProfileViewModel::class.java,
            "keyRepo" to phone.keys, "_name" to text(), "_about" to about, "about" to about, "_picture" to text(), "_nip05" to text(),
            "_banner" to text(), "_lud16" to text(), "_clinkOffer" to text(),
            "_publishing" to publishing, "publishing" to publishing, "_error" to error, "error" to error,
            "edited" to HashSet<Any>(), "ownLists" to phone.own,
        )
    }

    @Test fun `a changed bio keeps what the app doesn't show, also in a copy from before`() = runBlocking {
        for (old in listOf(false, true)) {
            fresh()
            val first = phone()
            have(first.me.signEvent(0, profile, profileTags, now - 100))
            first.ask(0)
            val phone = if (old) first.updated(checked = true) else first
            val form = editor(phone)
            form.loadCurrentProfile(phone.events)
            form.updateAbout("new")
            val saved = CompletableDeferred<Unit>()
            form.publishProfile(phone.events, phone.me) { saved.complete(Unit) }
            withTimeout(20_000) { saved.await() }
            val sent = awaitSent(0)
            val before = Json.parseToJsonElement(profile).jsonObject
            assertEquals("$old", before - "about", fields(sent) - "about")
            assertTrue("$old", "\"new\"" in fields(sent)["about"].toString())
            assertEquals("$old", profileTags, sent.tags)
        }
    }

    @Test fun `a new Lightning address keeps the rest of the profile`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(0, profile, profileTags, now - 100))
        // As WalletViewModel does it.
        val result = phone.own.edit(phone.me, 0) {
            ProfileContent.edited(phone.events.getSignedProfile(phone.pubkey), phone.events.getProfileData(phone.pubkey), mapOf("lud16" to "new@example.com"))
        }
        assertEquals(Result.DONE, result)
        val sent = awaitSent(0)
        assertEquals(Json.parseToJsonElement(profile).jsonObject - "lud16", fields(sent) - "lud16")
        assertEquals("\"new@example.com\"", fields(sent)["lud16"].toString())
        assertEquals(profileTags, sent.tags)
    }

    /** What happened, and how often the wallet was told. */
    private suspend fun remove(phone: OwnListsPhone, address: String, signer: NostrSigner = phone.me, answer: kotlin.Result<Unit> = kotlin.Result.success(Unit)): Pair<LightningAddressRemoval.Result, Int> {
        var told = 0
        val result = LightningAddressRemoval(phone.own, phone.events, signer).remove(address) { told++; answer }
        return result to told
    }

    @Test fun `a removed Lightning address leaves the profile, and the rest stays`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(0, """{"name":"me","website":"w","lud06":"lnurl1old","lud16":"Me@sats.example"}""", profileTags, now - 100))
        val (result, told) = remove(phone, "me@sats.example")
        assertTrue(result is LightningAddressRemoval.Result.Done)
        assertEquals(1, told)
        val sent = awaitSent(0)
        assertEquals("""{"name":"me","website":"w"}""", sent.content)
        assertEquals(profileTags, sent.tags)
    }

    @Test fun `another Lightning address in the profile stays`() = runBlocking {
        for (profile in listOf("""{"lud16":"me@other.example"}""", """{"name":"me"}""")) {
            sentLists.nextCase(phones)
            val phone = phone()
            have(phone.me.signEvent(0, profile, emptyList(), now - 100))
            val (result, told) = remove(phone, "me@sats.example")
            assertTrue(profile, result is LightningAddressRemoval.Result.Done)
            assertEquals(1, told)
            delay(300)
            assertEquals(profile, emptyList<NostrEvent>(), sent(0))
        }
    }

    @Test fun `the address isn't removed while the profile can't be read, or when the wallet says no`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(0, """{"lud16":"me@sats.example"}""", emptyList(), now - 100))
        val no = remove(phone, "me@sats.example", answer = kotlin.Result.failure(Exception("no")))
        assertEquals("no", (no.first as LightningAddressRemoval.Result.NotRemoved).message)
        sentLists.nextCase(phones)
        val other = phone()
        relays.all = Mode.SILENT
        val (result, told) = remove(other, "me@sats.example")
        assertEquals(OwnLists.messageFor(0, Result.NOT_LOADED), (result as LightningAddressRemoval.Result.NotRemoved).message)
        assertEquals(0, told)
        delay(300)
        assertEquals(emptyList<NostrEvent>(), sent(0))
    }

    @Test fun `a profile that still shows the removed address is said`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(0, """{"lud16":"me@sats.example"}""", emptyList(), now - 100))
        val refuses = object : NostrSigner by phone.me {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent = error("refused")
        }
        assertTrue(remove(phone, "me@sats.example", refuses).first is LightningAddressRemoval.Result.StillInProfile)
    }

    @Test fun `a connection lost after the wallet said yes only delays the profile`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(0, """{"name":"me","lud16":"me@sats.example"}""", emptyList(), now - 100))
        val result = LightningAddressRemoval(phone.own, phone.events, phone.me).remove("me@sats.example") {
            relays.all = Mode.DOWN
            relays.pool.reconnectAll()
            kotlin.Result.success(Unit)
        }
        assertTrue(result is LightningAddressRemoval.Result.Done)
        delay(300)
        assertEquals("nothing is out yet", emptyList<NostrEvent>(), sent(0))
        relays.all = Mode.ANSWERS
        relays.pool.connectNow()
        assertEquals("""{"name":"me"}""", awaitSent(0).content)
    }

    @Test fun `a changed Lightning address takes its older form with it`() = runBlocking {
        val signed = signer().signEvent(0, """{"name":"me","lud06":"lnurl1old","lud16":"me@example.com"}""", emptyList(), now)
        fun after(vararg changes: Pair<String, String?>) =
            Json.parseToJsonElement(ProfileContent.edited(signed, null, mapOf(*changes)).content).jsonObject.keys
        assertEquals(setOf("name", "lud16"), after("lud16" to "new@example.com"))
        assertEquals(setOf("name"), after("lud16" to ""))
        assertEquals("the same address", setOf("name", "lud06", "lud16"), after("lud16" to "me@example.com"))
        assertEquals("something else", setOf("name", "lud06", "lud16", "about"), after("about" to "new"))
    }

    @Test fun `an emptied field goes, and a changed offer leaves no older name for it`() = runBlocking {
        val signed = signer().signEvent(0, """{"name":"me","about":"old","noffer":"a","offer":"b","website":"w"}""", emptyList(), now)
        fun after(vararg changes: Pair<String, String?>) =
            Json.parseToJsonElement(ProfileContent.edited(signed, null, mapOf(*changes)).content).jsonObject.keys
        assertEquals(setOf("name", "noffer", "offer", "website"), after("about" to ""))
        assertEquals(setOf("name", "about", "website", "clink_offer"), after("clink_offer" to "c"))
        assertEquals(setOf("name", "about", "website"), after("clink_offer" to null))
        assertNull(ProfileContent.edited(null, null, mapOf("name" to "")).content.takeIf { it != "{}" })
    }

    private fun assertEdited(expected: String, before: String?, vararg changes: Pair<String, String?>) = runBlocking {
        val signed = before?.let { signer().signEvent(0, it, emptyList(), now) }
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(ProfileContent.edited(signed, null, mapOf(*changes)).content))
    }

    @Test fun `a username of its own survives a new display name`() {
        assertEdited("""{"name":"me","display_name":"New"}""", """{"name":"me","display_name":"Old"}""", "display_name" to "New")
        assertEdited("""{"name":"me"}""", """{"name":"me","display_name":"Old"}""", "display_name" to "")
    }

    @Test fun `a username that was the shown name follows it`() {
        val both = """{"name":"New","display_name":"New"}"""
        assertEdited(both, """{"name":"Old","display_name":"Old"}""", "display_name" to "New")
        assertEdited(both, """{"name":"Old"}""", "display_name" to "New")
        assertEdited(both, """{"display_name":"Old"}""", "display_name" to "New")
        assertEdited(both, null, "display_name" to "New")
        assertEdited("{}", """{"name":"Old","display_name":"Old"}""", "display_name" to "")
    }

    @Test fun `the deprecated name follows the shown one at any change, and is never added`() {
        val before = """{"name":"me","display_name":"Reminder","displayName":"Renewal"}"""
        assertEdited("""{"name":"me","display_name":"New","displayName":"New"}""", before, "display_name" to "New")
        assertEdited("""{"name":"me","display_name":"Reminder","displayName":"Reminder","about":"x"}""", before, "about" to "x")
        assertEdited("""{"name":"me"}""", before, "display_name" to "")
        assertEdited("""{"displayName":"Only","about":"x"}""", """{"displayName":"Only"}""", "about" to "x")
        assertEdited("""{"display_name":"A","about":"x"}""", """{"display_name":"A"}""", "about" to "x")
    }

    @Test fun `a rename on the edit screen keeps the username`() = runBlocking {
        val phone = phone()
        have(phone.me.signEvent(0, """{"name":"me","display_name":"Old","displayName":"Older","website":"w"}""", profileTags, now - 100))
        phone.ask(0)
        val form = editor(phone)
        form.loadCurrentProfile(phone.events)
        form.updateName("New")
        val saved = CompletableDeferred<Unit>()
        form.publishProfile(phone.events, phone.me) { saved.complete(Unit) }
        withTimeout(20_000) { saved.await() }
        val expected = """{"name":"me","display_name":"New","displayName":"New","website":"w"}"""
        assertEquals(Json.parseToJsonElement(expected).jsonObject, fields(awaitSent(0)))
    }
}
