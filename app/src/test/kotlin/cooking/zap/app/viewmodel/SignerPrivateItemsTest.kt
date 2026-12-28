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
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.GiftWrapOpener
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.ProfileRepository
import kotlinx.coroutines.runBlocking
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
    @After fun tearDown() { dir.deleteRecursively() }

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
        val events = EventRepository(ProfileRepository(context), mutes)
        val router = withoutConstructor(
            EventRouter::class.java, "keyRepo" to keys, "dmRepo" to dms, "eventRepo" to events, "muteRepo" to mutes,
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
        val items = arrayOf(
            wrap("a private reply", kind = 1, tags = listOf(listOf("e", "a".repeat(64), "", "reply"))),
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
            assertNull(p.events.getEvent(Nip17.computeRumorId(reply)))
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
