package cooking.zap.app.viewmodel

import android.content.Context
import android.content.ContextWrapper
import cooking.zap.app.nostr.DmMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.GiftWrapOpener
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.NotificationRepository
import cooking.zap.app.repo.ProfileRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

/** Private messages received by an account that uses a signer app. Every key and message is made up. */
class SignerPrivateItemsTest {
    private val me = Keys.generate()
    private val ann = Keys.generate()
    private val ben = Keys.generate()
    private val Keys.Keypair.hex get() = pubkey.toHex()

    private val dir: File = createTempDirectory("signer-items").toFile()
    private val relays = FakeRelays()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun tearDown() {
        scope.cancel()
        relays.close()
        dir.deleteRecursively()
    }

    /** Opens without asking only when [allows] says so. A tap is answered with [approves]. */
    private inner class SignerApp(val keys: Keys.Keypair = me) : NostrSigner by LocalSigner(keys.privkey, keys.pubkey) {
        private val local = LocalSigner(keys.privkey, keys.pubkey)
        var allows: (String) -> Boolean = { false }
        var approves: () -> Boolean = { true }
        var asked = 0
        var broken = false
        val given = mutableListOf<String>()

        override suspend fun nip44DecryptSilently(ciphertext: String, peerPubkeyHex: String): String? {
            if (!allows(ciphertext)) return null
            if (broken) return "Could not decrypt the message" // what Amber 7.2.0 answers
            given += ciphertext
            return local.nip44Decrypt(ciphertext, peerPubkeyHex)
        }

        override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String): String {
            nip44DecryptSilently(ciphertext, peerPubkeyHex)?.let { return it }
            asked++
            if (!approves()) throw SignerCancelledException("closed")
            given += ciphertext
            return local.nip44Decrypt(ciphertext, peerPubkeyHex)
        }
    }

    /** The app after a start. Another one with the same [storage] is the next start. */
    private inner class Phone(val storage: PhoneStorage = PhoneStorage(), signIn: KeyRepository.() -> Unit = { savePubkeyOnly(me.hex, "signer.app") }) {
        private val context: Context = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int) = storage.file(name)
            override fun getFilesDir(): File = dir
        }
        val keys = KeyRepository(storage.file("keys")) { storage.file(it) }.apply(signIn)
        val dms = DmRepository(context, me.hex)
        val mutes = MuteRepository(context)
        private val profiles = ProfileRepository(context)
        val deleted = DeletedEventsRepository(context, me.hex)
        val events = EventRepository(profiles, mutes).also {
            it.currentUserPubkey = me.hex
            it.deletedEventsRepo = deleted
        }
        val notifications = NotificationRepository(context, me.hex, mutes, events)
        val router = withoutConstructor(
            EventRouter::class.java, "keyRepo" to keys, "dmRepo" to dms, "eventRepo" to events, "muteRepo" to mutes,
            "notifRepo" to notifications, "getUserPubkey" to { me.hex },
            "metadataFetcher" to MetadataFetcher(relays.pool, relays.outboxRouter(), SubscriptionManager(relays.pool), profiles, events, scope, Dispatchers.Default),
        )
        val opener = GiftWrapOpener(dms, router::showOpenedBySigner)

        fun receive(vararg wraps: NostrEvent) = runBlocking { for (w in wraps) router.processRelayEvent(w, "wss://inbox.example.com", "dms") }
        fun open(signer: NostrSigner) = runBlocking { opener.openAllowed(signer) }
        fun tap(signer: NostrSigner) = runBlocking { opener.openAsking(signer) }
        val waiting get() = dms.pendingDecryptCount.value
        val messages: List<DmMessage> get() = dms.conversationList.value.flatMap { it.messages }
        val texts get() = messages.map { it.content }.sorted()
    }

    private fun wrap(
        text: String, from: Keys.Keypair = ann, to: Keys.Keypair = me, kind: Int = 14, tags: List<List<String>> = emptyList(), at: Long = 1_700_000_000,
    ) = runBlocking { Nip17.createGiftWrap(from.privkey, from.pubkey, to.pubkey, text, tags, rumorKind = kind, createdAt = at) }

    private fun reaction(emoji: String, to: String, kind: String) =
        wrap(emoji, kind = 7, tags = listOf(listOf("e", to), listOf("k", kind)))

    @Test fun `what the signer allows opens without asking`() {
        val phone = Phone()
        val signer = SignerApp().apply { allows = { true } }
        phone.receive(wrap("one"), wrap("two"), wrap("three", from = ben), wrap("mine", from = me))
        assertEquals(4, phone.waiting)
        phone.open(signer)
        assertEquals(listOf("mine", "one", "three", "two"), phone.texts)
        assertEquals(0, signer.asked)
        assertEquals(0, phone.waiting)
        assertFalse(phone.dms.needsApproval.value)
    }

    @Test fun `a message the member deleted doesn't come back from a relay`() {
        val mine = wrap("mine", from = me)
        for ((how, signIn) in listOf<Pair<String, KeyRepository.() -> Unit>>(
            "signer app" to { savePubkeyOnly(me.hex, "signer.app") }, "key on the phone" to { saveKeypair(me) },
        )) {
            val phone = Phone(signIn = signIn)
            val signer = SignerApp().apply { allows = { true } }
            fun Phone.gets() = receive(mine, wrap("theirs")).also { open(signer) }
            phone.gets()
            assertEquals(how, listOf("mine", "theirs"), phone.texts)
            // Of both, only the member's own one goes.
            for (chat in phone.dms.conversationList.value) chat.messages.toList().forEach { phone.dms.deleteOwn(chat.conversationKey, it.id) }
            assertEquals("$how, deleted", listOf("theirs"), phone.texts)
            val restarted = Phone(phone.storage, signIn)
            restarted.gets()
            assertEquals("$how, after a start", listOf("theirs"), restarted.texts)
        }
    }

    @Test fun `without that permission the signer is never asked before a tap`() {
        val phone = Phone()
        val signer = SignerApp()
        phone.receive(*Array(6) { wrap("message $it") })
        repeat(3) { phone.open(signer) }
        assertEquals(0, signer.asked)
        assertTrue(phone.messages.isEmpty())
        assertEquals(6, phone.waiting)
        assertTrue(phone.dms.needsApproval.value)
    }

    @Test fun `a tap opens one item when the signer keeps asking`() {
        val phone = Phone()
        val signer = SignerApp()
        phone.receive(wrap("one"), wrap("two"), wrap("three"))
        phone.tap(signer)
        assertEquals(2, signer.asked) // its two layers
        assertEquals(1, phone.messages.size)
        assertEquals(2, phone.waiting)
        assertTrue(phone.dms.needsApproval.value)
        phone.tap(signer)
        phone.tap(signer)
        assertEquals(listOf("one", "three", "two"), phone.texts)
        assertFalse(phone.dms.needsApproval.value)
    }

    @Test fun `a tap opens everything once the signer allows it for good`() {
        val phone = Phone()
        val signer = SignerApp().apply { approves = { allows = { true }; true } }
        phone.receive(*Array(5) { wrap("message $it") })
        phone.tap(signer)
        assertEquals(1, signer.asked)
        assertEquals(5, phone.messages.size)
        assertEquals(0, phone.waiting)
    }

    @Test fun `nothing is lost when the signer is closed`() {
        val phone = Phone()
        val signer = SignerApp().apply { approves = { false } }
        phone.receive(wrap("one"))
        phone.tap(signer)
        assertEquals(1, phone.waiting)
        assertTrue(phone.dms.needsApproval.value)
        // Closed at the second layer: the first isn't asked for again.
        signer.approves = { signer.given.isEmpty() }
        phone.tap(signer)
        assertEquals(1, signer.given.size)
        assertEquals(1, phone.waiting)
        signer.approves = { true }
        phone.tap(signer)
        assertEquals(listOf("one"), phone.texts)
        assertEquals(signer.given.size, signer.given.toSet().size)
    }

    @Test fun `an item the signer can't open doesn't hold up the others`() {
        val phone = Phone()
        val stuck = List(4) { wrap("stuck $it") }
        val signer = SignerApp().apply { allows = { text -> stuck.none { it.content == text } } }
        phone.receive(*stuck.toTypedArray(), wrap("one"), wrap("two"))
        repeat(2) { phone.open(signer) }
        assertEquals(listOf("one", "two"), phone.texts)
        assertEquals(4, phone.waiting)
    }

    @Test fun `private replies and their reactions are no messages, and are opened once`() {
        val storage = PhoneStorage()
        val phone = Phone(storage)
        val signer = SignerApp().apply { allows = { true } }
        val post = "a".repeat(64)
        val items = arrayOf(
            wrap("a private reply", kind = 1, tags = listOf(listOf("e", post, "", "root"), listOf("p", me.hex))),
            reaction("🍲", "b".repeat(64), "1"),
        )
        phone.receive(*items)
        phone.open(signer)
        assertEquals(0, phone.waiting)
        val opened = signer.given.size

        val restarted = Phone(storage)
        restarted.receive(*items)
        assertEquals(0, restarted.waiting)
        restarted.open(signer)
        assertEquals(opened, signer.given.size)
        for (p in listOf(phone, restarted)) {
            assertTrue(p.dms.conversationList.value.isEmpty())
            val reply = Nip17.rumorFromJson(p.dms.openedBefore(items[0].id)!!)!!
            assertEquals("a private reply", reply.content)
            val id = Nip17.computeRumorId(reply)
            assertEquals("under its post", "a private reply", p.events.getEvent(id)?.content)
            assertEquals(1, p.events.getReplyCount(post))
            assertTrue("and never as a public one", p.events.isPrivate(id))
        }
    }

    /** What another app sends when somebody answers a comment privately. */
    private fun privateComment(answered: String, from: Keys.Keypair = ann, text: String = "made-up private comment") = wrap(
        text, from, kind = 1111,
        tags = listOf(
            listOf("E", "a".repeat(64), "", ben.hex), listOf("K", "1"), listOf("P", ben.hex),
            listOf("e", answered, "", me.hex), listOf("k", "1111"), listOf("p", me.hex),
        ),
    )

    private fun NostrEvent.rumorId() = Nip17.computeRumorId(Nip17.unwrapGiftWrap(me.privkey, this)!!)

    @Test fun `a private answer to a comment shows under it, in both ways to sign in`() {
        val comment = "c".repeat(64)
        for (keyIsHere in listOf(false, true)) {
            val phone = if (keyIsHere) Phone { saveKeypair(me) } else Phone()
            val signer = SignerApp().apply { allows = { true } }
            val answer = privateComment(comment)
            val own = privateComment(comment, from = me, text = "sent on another phone")
            phone.receive(answer, own, reaction("🍲", own.rumorId(), "1111"))
            phone.open(signer)
            for (id in listOf(answer.rumorId(), own.rumorId())) {
                assertEquals("its own kind", 1111, phone.events.getEvent(id)?.kind)
                assertTrue(phone.events.isPrivate(id))
            }
            assertEquals("both are counted", 2, phone.events.getReplyCount(comment))
            assertEquals("in the thread", setOf(answer.rumorId(), own.rumorId()),
                phone.events.getCachedCommentsRootedOn("a".repeat(64)).map { it.id }.toSet())
            // Notifications put their list together in the background.
            runBlocking { withTimeout(5_000) { phone.notifications.flatNotifications.first { it.isNotEmpty() } } }
            assertEquals("the member's own isn't news", listOf(answer.rumorId()),
                phone.notifications.flatNotifications.value.mapNotNull { it.replyEventId })
            assertTrue(phone.notifications.flatNotifications.value.single { it.replyEventId != null }.isPrivateReply)
            assertEquals("a reaction to it isn't a message", 1, phone.events.getReactionCount(own.rumorId()))
            assertTrue("and none is in a chat", phone.dms.conversationList.value.isEmpty())
            assertTrue("or in the feed", phone.events.feed.value.isEmpty())
        }
    }

    @Test fun `ZC-SEC-127 a mention is in Notifications only with a good signature`() {
        val phone = Phone()
        fun mention(text: String) =
            NostrEvent.create(ann.privkey, ann.pubkey, 1, text, listOf(listOf("p", me.hex)), 1_700_000_000)
        for (request in listOf("notif", "notif-quotes-qtag", "engage-1")) {
            val real = mention("real, by $request")
            val bad = mention("bad, by $request").withSignature("0".repeat(128))
            runBlocking {
                for (event in listOf(bad, real.withSignature("0".repeat(128)), real)) {
                    phone.router.processRelayEvent(event, "wss://relay.example.com", request)
                }
            }
        }
        // They are put together in the background.
        val shown = runBlocking {
            withTimeout(5_000) { phone.notifications.flatNotifications.first { it.size >= 3 } }
        }
        assertEquals(3, shown.size)
        assertTrue(shown.all { phone.events.getEvent(it.referencedEventId)?.content.orEmpty().startsWith("real") })
    }

    @Test fun `a private comment is private without the mark, whatever asks`() {
        val answer = Nip17.unwrapGiftWrap(me.privkey, privateComment("c".repeat(64)))!!
        val saved = NostrEvent(Nip17.computeRumorId(answer), answer.pubkey, answer.createdAt, 1111, answer.tags, answer.content, "")
        val restarted = Phone()
        restarted.events.seedFromObjectBox(listOf(saved))
        assertTrue(restarted.events.isPrivate(saved))
        assertTrue(restarted.events.isPrivate(saved.id))
        assertEquals(emptyList<String>(), restarted.events.withoutPrivate(listOf(saved.id)))
        assertFalse("a signed one is public", restarted.events.isPrivate(saved.copy(id = "d".repeat(64), sig = "e".repeat(128))))
    }

    @Test fun `a private comment deleted here or from someone blocked stays away`() {
        val phone = Phone { saveKeypair(me) }
        val gone = privateComment("c".repeat(64))
        val blocked = privateComment("c".repeat(64), from = ben)
        phone.deleted.markDeletedHere(gone.rumorId())
        phone.mutes.blockUser(ben.hex)
        phone.receive(gone, blocked)
        assertNull(phone.events.getEvent(gone.rumorId()))
        assertNull(phone.events.getEvent(blocked.rumorId()))
        assertEquals(0, phone.events.getReplyCount("c".repeat(64)))
        assertTrue(phone.notifications.flatNotifications.value.isEmpty())
    }

    @Test fun `a comment an earlier version couldn't use is opened once more, and kept`() {
        val storage = PhoneStorage()
        val answer = privateComment("c".repeat(64))
        storage.file("wisp_dm_opened_${me.hex}").edit().putString(answer.id, "").commit()
        val phone = Phone(storage)
        val signer = SignerApp().apply { allows = { true } }
        phone.receive(answer)
        phone.open(signer)
        assertEquals(1111, phone.events.getEvent(answer.rumorId())?.kind)
        val opened = signer.given.size
        val restarted = Phone(storage)
        restarted.router.showSavedPrivateReplies()
        restarted.receive(answer)
        restarted.open(signer)
        assertEquals("shown again after a restart", 1111, restarted.events.getEvent(answer.rumorId())?.kind)
        assertEquals(opened, signer.given.size)
    }

    @Test fun `private replies saved on the phone show without the relay`() {
        val storage = PhoneStorage()
        val phone = Phone(storage)
        val signer = SignerApp().apply { allows = { true } }
        val post = "a".repeat(64)
        fun reply(text: String, from: Keys.Keypair = ann) =
            wrap(text, from, kind = 1, tags = listOf(listOf("e", post, "", "root"), listOf("p", me.hex)))
        fun NostrEvent.id() = Nip17.computeRumorId(Nip17.unwrapGiftWrap(me.privkey, this)!!)
        val shown = reply("made-up reply")
        val gone = reply("deleted here")
        val muted = reply("from someone muted since", from = ben)
        val items = arrayOf(reaction("🍲", shown.id(), "1"), shown, gone, muted, wrap("a message"))
        phone.receive(*items)
        phone.open(signer)
        assertEquals("the reaction came first", 0, phone.events.getReactionCount(shown.id()))
        val opened = signer.given.size
        phone.deleted.markDeletedHere(gone.id())
        phone.mutes.blockUser(ben.hex)

        val restarted = Phone(storage)
        repeat(2) { restarted.router.showSavedPrivateReplies() }
        assertEquals("made-up reply", restarted.events.getEvent(shown.id())?.content)
        assertTrue(restarted.events.isPrivate(shown.id()))
        assertEquals("counted once", 1, restarted.events.getReplyCount(post))
        assertEquals(1, restarted.events.getReactionCount(shown.id()))
        assertNull(restarted.events.getEvent(gone.id()))
        assertNull(restarted.events.getEvent(muted.id()))
        assertEquals("the signer isn't asked", opened, signer.given.size)
        assertTrue("messages have their own place", restarted.messages.isEmpty())
    }

    @Test fun `saved private replies stay with their account`() {
        val storage = PhoneStorage()
        val phone = Phone(storage)
        val signer = SignerApp().apply { allows = { true } }
        val reply = wrap("made-up reply", kind = 1, tags = listOf(listOf("e", "a".repeat(64), "", "root"), listOf("p", me.hex)))
        phone.receive(reply)
        phone.open(signer)
        val id = Nip17.computeRumorId(Nip17.unwrapGiftWrap(me.privkey, reply)!!)
        for (other in listOf(
            Phone(storage) { savePubkeyReadOnly(me.hex) },
            Phone(storage) { savePubkeyOnly(ben.hex, "signer.app") },
            Phone(storage) { savePubkeyOnly(me.hex, "signer.app") }.also { it.dms.reload(ben.hex) },
        )) {
            other.router.showSavedPrivateReplies()
            assertNull(other.events.getEvent(id))
        }
    }

    @Test fun `a reaction that came before its message shows after the next start`() {
        val storage = PhoneStorage()
        val phone = Phone(storage)
        val signer = SignerApp().apply { allows = { true } }
        val message = wrap("Soup at six?")
        val rumorId = Nip17.computeRumorId(Nip17.unwrapGiftWrap(me.privkey, message)!!)
        val heart = reaction("❤️", rumorId, "14")
        phone.receive(heart, message)
        phone.open(signer)
        assertTrue(phone.messages.single().reactions.isEmpty())
        val opened = signer.given.size

        val restarted = Phone(storage)
        restarted.dms.seed(phone.dms.conversationList.value.flatMap { c -> c.messages.map { c.conversationKey to it } })
        restarted.receive(heart, message)
        assertEquals(0, restarted.waiting)
        assertEquals(listOf("❤️"), restarted.messages.single().reactions.map { it.emoji })
        assertEquals(opened, signer.given.size)
    }

    @Test fun `saved messages that arrive before they are loaded aren't opened again`() {
        val first = Phone()
        val signer = SignerApp().apply { allows = { true } }
        val message = wrap("one")
        first.receive(message)
        first.open(signer)
        val opened = signer.given.size

        val restarted = Phone(first.storage)
        restarted.receive(message)
        assertEquals(1, restarted.waiting)
        restarted.dms.seed(first.dms.conversationList.value.flatMap { c -> c.messages.map { c.conversationKey to it } })
        restarted.open(signer)
        assertEquals(opened, signer.given.size)
        assertEquals(0, restarted.waiting)
        assertEquals(listOf("one"), restarted.texts)
    }

    @Test fun `one that can never be used isn't opened again`() {
        val storage = PhoneStorage()
        val phone = Phone(storage)
        val signer = SignerApp().apply { allows = { true } }
        val unsound = wrap("not a kind the app takes", kind = 4)
        phone.receive(unsound)
        phone.open(signer)
        assertEquals(0, phone.waiting)
        assertTrue(phone.messages.isEmpty())
        val opened = signer.given.size
        Phone(storage).apply { receive(unsound); open(signer) }
        assertEquals(opened, signer.given.size)
    }

    @Test fun `one the signer couldn't open is tried again after the next start`() {
        val storage = PhoneStorage()
        val phone = Phone(storage)
        val signer = SignerApp().apply { allows = { true }; broken = true }
        val message = wrap("one")
        phone.receive(message)
        phone.open(signer)
        assertEquals(0, phone.waiting)
        signer.broken = false
        val restarted = Phone(storage)
        restarted.receive(message)
        restarted.open(signer)
        assertEquals(listOf("one"), restarted.texts)
    }

    @Test fun `one that can't be shown doesn't hold up the others`() = runBlocking {
        for (tapped in listOf(false, true)) {
            val storage = PhoneStorage()
            val phone = Phone(storage)
            val signer = SignerApp().apply { allows = { !tapped }; approves = { allows = { true }; true } }
            val items = arrayOf(wrap("bad"), wrap("good"))
            val opener = GiftWrapOpener(phone.dms) { rumor, wrap, relay ->
                check(rumor.content != "bad")
                phone.router.showOpenedBySigner(rumor, wrap, relay)
            }
            phone.receive(*items)
            if (tapped) opener.openAsking(signer) else opener.openAllowed(signer)
            assertEquals(listOf("good"), phone.texts)
            assertEquals(0, phone.waiting)
            assertFalse(opener.opening.value || phone.dms.needsApproval.value)
            assertNull("not kept as opened", phone.dms.openedBefore(items[0].id))

            val restarted = Phone(storage)
            restarted.receive(items[0])
            restarted.open(signer)
            assertTrue("tried again after the next start", "bad" in restarted.texts)
        }
    }

    @Test fun `an answer after an account switch is dropped`() {
        val phone = Phone()
        val signer = SignerApp().apply {
            allows = { true }
        }
        phone.receive(wrap("for me"))
        signer.allows = { phone.dms.reload(ben.hex); true }
        phone.open(signer)
        assertTrue(phone.messages.isEmpty())
        assertFalse(phone.dms.needsApproval.value)
        assertTrue(phone.storage.file("wisp_dm_opened_${ben.hex}").values.isEmpty())
        assertTrue(phone.storage.file("wisp_dm_opened_${me.hex}").values.isEmpty())
    }

    @Test fun `after switching back everything opens again`() {
        val phone = Phone()
        val signer = SignerApp().apply { allows = { true } }
        val items = arrayOf(wrap("one"), reaction("❤️", "b".repeat(64), "14"))
        phone.receive(*items)
        phone.open(signer)
        phone.dms.reload(ben.hex)
        assertTrue(phone.messages.isEmpty())
        phone.dms.reload(me.hex)
        phone.receive(*items)
        assertEquals(2, phone.waiting)
        phone.open(signer)
        assertEquals(listOf("one"), phone.texts)
    }

    @Test fun `only a signer account's own items wait`() {
        val phone = Phone()
        phone.receive(wrap("for Ben", from = ann, to = ben))
        assertEquals(0, phone.waiting)
        val readOnly = Phone { savePubkeyReadOnly(me.hex) }
        readOnly.receive(wrap("one"))
        assertEquals(0, readOnly.waiting)
    }

    @Test fun `with the key on the phone messages open at once, as before`() {
        val phone = Phone { saveKeypair(me) }
        phone.receive(wrap("one"))
        assertEquals(0, phone.waiting)
        assertEquals(listOf("one"), phone.texts)
    }

    @Test fun `a blocked cook's message stays hidden and isn't opened again`() {
        val phone = Phone()
        phone.mutes.blockUser(ann.hex)
        val signer = SignerApp().apply { allows = { true } }
        val message = wrap("one")
        phone.receive(message)
        phone.open(signer)
        phone.receive(message)
        assertTrue(phone.messages.isEmpty())
        assertEquals(0, phone.waiting)
    }

    @Test fun `opened items read back as they were`() {
        val rumor = Nip17.Rumor(ann.hex, 1_700_000_000, 7, "a \"quote\" 🍲\n", listOf(listOf("e", "x", "", "reply"), listOf("k", "14")))
        assertEquals(rumor, Nip17.rumorFromJson(Nip17.rumorToJson(rumor)))
        assertNull(Nip17.rumorFromJson(""))
    }
}
