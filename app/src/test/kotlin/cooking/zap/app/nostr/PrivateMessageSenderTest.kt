package cooking.zap.app.nostr

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.viewmodel.EventRouter
import cooking.zap.app.viewmodel.FakeSharedPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * A private message is shown only as from the account that signed it. Every key and message
 * here is made up. Both ways of opening one, with a local key and with a signer app, follow
 * the same rules.
 */
class PrivateMessageSenderTest {
    private val me = Keys.generate()
    private val sender = Keys.generate()
    private val third = Keys.generate()
    private val Keys.Keypair.hex get() = pubkey.toHex()
    private fun signer(keys: Keys.Keypair) = LocalSigner(keys.privkey, keys.pubkey)

    /** Opens [wrap] both ways, and checks that they agree. */
    private fun open(wrap: NostrEvent, by: Keys.Keypair = me): Nip17.Rumor? = runBlocking {
        val local = Nip17.unwrapGiftWrap(by.privkey, wrap)
        val asked = Nip17.openWithSigner(signer(by), wrap, ask = false)
        assertEquals(local?.let { Nip17.Opened.Item(it) } ?: Nip17.Opened.Unusable, asked)
        local
    }

    /** The unsigned message inside, as another app would write it. A null [author] is left out. */
    private fun message(author: Any?, kind: Int = 14, content: String = "Soup at six?") = buildJsonObject {
        when (author) {
            is String -> put("pubkey", JsonPrimitive(author))
            is JsonNull -> put("pubkey", author)
        }
        put("kind", JsonPrimitive(kind))
        put("created_at", JsonPrimitive(1_700_000_000))
        put("content", JsonPrimitive(content))
        put("tags", buildJsonArray { add(buildJsonArray { add(JsonPrimitive("p")); add(JsonPrimitive(me.hex)) }) })
    }.toString()

    private fun encrypted(text: String, from: Keys.Keypair) = Nip44.encrypt(text, Nip44.getConversationKey(from.privkey, me.pubkey))

    private fun seal(message: String, kind: Int = 13) =
        NostrEvent.create(sender.privkey, sender.pubkey, kind, encrypted(message, sender))

    private fun wrap(seal: NostrEvent, kind: Int = 1059): NostrEvent {
        val throwaway = Keys.generate()
        return NostrEvent.create(throwaway.privkey, throwaway.pubkey, kind, encrypted(seal.toJson(), throwaway), listOf(listOf("p", me.hex)))
    }

    // ---- messages that open ---------------------------------------------------

    @Test fun `our own messages open, with their sender, text and tags`() = runBlocking {
        val tags = listOf(listOf("e", "a".repeat(64), "", "reply"))
        val made = listOf(
            Nip17.createGiftWrap(sender.privkey, sender.pubkey, me.pubkey, "Soup \"at\" six? 🍲", tags),
            Nip17.createGiftWrapRemote(signer(sender), me.hex, "Soup \"at\" six? 🍲", tags),
        )
        for (wrap in made) {
            val rumor = open(wrap)!!
            assertEquals(sender.hex, rumor.pubkey)
            assertEquals("Soup \"at\" six? 🍲", rumor.content)
            assertEquals(listOf(listOf("p", me.hex)) + tags, rumor.tags)
        }
    }

    @Test fun `our own copy and group messages open as before`() = runBlocking {
        val group = listOf(listOf("p", third.hex))
        for (reader in listOf(sender, me, third)) {
            val wrap = Nip17.createGiftWrap(sender.privkey, sender.pubkey, reader.pubkey, "Potluck", group, rumorPTag = me.hex)
            val rumor = open(wrap, by = reader)!!
            assertEquals(sender.hex, rumor.pubkey)
            assertEquals(listOf(sender, me, third).map { it.hex }.filter { it != reader.hex }.sorted(),
                Nip17.getConversationParticipants(rumor, reader.hex))
        }
    }

    @Test fun `every kind the app takes opens when another app made it`() {
        for (kind in listOf(14, 15, 7, 1, 1111)) {
            val rumor = open(wrap(seal(message(sender.hex, kind))))
            assertEquals("kind $kind", sender.hex, rumor?.pubkey)
            assertEquals(kind, rumor?.kind)
            assertEquals(1_700_000_000L, rumor?.createdAt)
        }
    }

    // ---- messages that don't --------------------------------------------------

    /** Messages whose sender can't be told, none of which may be shown. */
    private fun unsound(kind: Int = 14): Map<String, NostrEvent> {
        val good = seal(message(sender.hex, kind))
        val otherSignature = seal(message(sender.hex, kind, "Another one")).sig
        return mapOf(
            "another author" to wrap(seal(message(third.hex, kind))),
            "the reader as author" to wrap(seal(message(me.hex, kind))),
            "no author" to wrap(seal(message(null, kind))),
            "an empty author" to wrap(seal(message("", kind))),
            "a null author" to wrap(seal(message(JsonNull, kind))),
            "another signature" to wrap(good.copy(sig = otherSignature)),
            "no signature" to wrap(good.copy(sig = "")),
            "changed after signing" to wrap(good.copy(created_at = good.created_at - 1)),
            "changed, with a new id" to wrap(good.copy(created_at = good.created_at - 1).let {
                it.copy(id = NostrEvent.computeId(it.pubkey, it.created_at, it.kind, it.tags, it.content))
            }),
        )
    }

    @Test fun `a message opens only when its author signed it`() {
        for (kind in listOf(14, 15, 7, 1, 1111)) {
            for ((name, wrap) in unsound(kind)) assertNull("$name, kind $kind", open(wrap))
        }
    }

    @Test fun `other kinds of layers don't open`() {
        val good = message(sender.hex)
        assertNull(open(wrap(seal(good, kind = 14))))
        assertNull(open(wrap(seal(good), kind = 1058)))
        assertNull(open(wrap(seal(message(sender.hex, kind = 4)))))
    }

    // ---- what the app does with them ------------------------------------------

    private val files = HashMap<String, SharedPreferences>()
    private fun file(name: String) = files.getOrPut(name) { FakeSharedPreferences() }
    private val dir: File = createTempDirectory("private-messages").toFile()
    @After fun tearDown() { dir.deleteRecursively() }
    private val context: Context = object : ContextWrapper(null) {
        override fun getSharedPreferences(name: String, mode: Int) = file(name)
        override fun getFilesDir(): File = dir
    }

    /**
     * The parts of the router that opening a message uses. The notification list and the profile
     * lookup are left out, so a private reply that got as far as either would fail the test.
     */
    private inner class Phone {
        val dms = DmRepository(pubkeyHex = me.hex)
        val notes = MuteRepository(context).let { EventRepository(ProfileRepository(context), it) to it }
        private val router = run {
            val type = Class.forName("sun.misc.Unsafe")
            val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, EventRouter::class.java) as EventRouter
        }.apply {
            set("keyRepo", KeyRepository(file("keys")) { file(it) }.apply { saveKeypair(me) })
            set("dmRepo", dms)
            set("eventRepo", notes.first)
            set("muteRepo", notes.second)
        }

        private fun EventRouter.set(name: String, value: Any) =
            EventRouter::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)

        fun receive(wrap: NostrEvent) = runBlocking { router.processRelayEvent(wrap, "wss://inbox.example.com", "dms") }
    }

    @Test fun `only a sound message starts a conversation`() {
        val phone = Phone()
        for (kind in listOf(14, 15, 7, 1, 1111)) {
            for ((name, wrap) in unsound(kind)) {
                phone.receive(wrap)
                assertTrue("$name, kind $kind", phone.dms.conversationList.value.isEmpty())
            }
        }
        for (author in listOf(sender, third, me)) {
            val reply = Nip17.Rumor(author.hex, 1_700_000_000, 1, "Soup at six?", listOf(listOf("p", me.hex)))
            assertNull(phone.notes.first.getEvent(Nip17.computeRumorId(reply)))
        }
        phone.receive(wrap(seal(message(sender.hex))))
        assertEquals(listOf(sender.hex), phone.dms.conversationList.value.flatMap { it.participants })
    }
}
