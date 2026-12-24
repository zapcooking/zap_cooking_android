package cooking.zap.app.repo

import android.app.Application
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip04
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.FakeRelays.Mode
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.viewmodel.FakeSharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * A mute list is one event with everything on it, shared with the member's other apps, so
 * publishing an incomplete one unblocks people without anyone noticing. Runs the real mute
 * list, publisher and relay pool against relays in this test.
 */
class MuteListPublisherTest {
    @get:Rule val limit: Timeout = Timeout.seconds(60)

    private val me = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val other = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val ann = "a".repeat(64)
    private val bob = "b".repeat(64)
    private val cat = "c".repeat(64)
    private val thread = "e".repeat(64)

    private val files = HashMap<String, FakeSharedPreferences>()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
    }
    private val relays = FakeRelays()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        relays.takes = { _, _ -> true }
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
    }

    @After fun tearDown() {
        scope.cancel()
        relays.close()
    }

    /** One open copy of the app. */
    private inner class Copy(var signer: NostrSigner = me) {
        val mutes = MuteRepository(app, signer.pubkeyHex)
        private val publisher = MuteListPublisher(
            relays.pool, relays.outboxRouter(signer.pubkeyHex),
            userReadRelaysProvider = { emptyList() },
            scope = scope,
            readTimeouts = OwnRecordReader.Timeouts(connectMs = 500, silentMs = 500, slowGraceMs = 200, downGraceMs = 100),
            confirmMs = 700,
            retryMs = emptyList(),
        )

        fun start() = publisher.start(mutes, signer)
        suspend fun publish() { start()?.join() }
    }

    /** The app was closed and opened again. */
    private fun restart(): Copy {
        files.replaceAll { _, file -> file.copy() }
        return Copy()
    }

    private suspend fun list(
        private: List<List<String>> = emptyList(),
        public: List<List<String>> = emptyList(),
        at: Long = 1_700_000_000,
        by: LocalSigner = me,
        content: String? = null,
    ) = by.signEvent(
        Nip51.KIND_MUTE_LIST,
        content ?: by.nip44Encrypt(Nip51.buildPrivateContent(private), by.pubkeyHex), public, at,
    )

    private fun NostrEvent.onRelays(host: String = "*") = also { relays.events += host to it }

    private fun published() = relays.published.map { it.second }.filter { it.kind == Nip51.KIND_MUTE_LIST }.distinctBy { it.id }

    /** The list that other apps see now. */
    private fun newest() = relays.events.map { it.second }.filter { it.kind == Nip51.KIND_MUTE_LIST && it.pubkey == me.pubkeyHex }
        .maxBy { it.created_at }

    private suspend fun NostrEvent.private() = Nip51.parsePrivateTagsGeneric(me.nip44Decrypt(content, me.pubkeyHex))

    private fun p(pubkey: String) = listOf("p", pubkey)

    // ---- nothing else is lost -----------------------------------------------

    @Test fun `the first block on a new phone keeps everything on the list`() = runBlocking {
        val private = listOf(
            p(ann), listOf("word", "spam"), listOf("e", thread), listOf("t", "ads"),
            listOf("p", bob, "wss://relay.example.com", "a name"), listOf("something-new", "1", "2"),
        )
        val public = listOf(listOf("t", "public"), listOf("alt", "my mutes"))
        list(private, public).onRelays()
        val copy = Copy()
        copy.mutes.blockUser(cat)
        assertTrue("blocked at once", copy.mutes.isBlocked(cat))
        copy.publish()
        val sent = published().single()
        assertTrue(sent.verifySignature())
        assertEquals(private + listOf(p(cat)), sent.private())
        assertEquals(public, sent.tags)
        assertEquals(setOf(ann, bob, cat), copy.mutes.blockedPubkeys.value)
        assertEquals(setOf("spam"), copy.mutes.getMutedWords())
        assertEquals(setOf("ads", "public"), copy.mutes.getMutedHashtags())
        assertTrue(copy.mutes.isThreadMuted(thread))
    }

    /** `[["p", ann], ["odd", 5, null], "text"]`: other apps' entries needn't be lists of text. */
    @Test fun `entries that aren't lists of text stay too`() = runBlocking {
        val plain = """[["p","$ann"],["odd",5,null],"text"]"""
        list(content = me.nip44Encrypt(plain, me.pubkeyHex)).onRelays()
        val copy = Copy()
        copy.mutes.blockUser(bob)
        copy.publish()
        assertEquals(
            """[["p","$ann"],["odd",5,null],"text",["p","$bob"]]""",
            me.nip44Decrypt(published().single().content, me.pubkeyHex),
        )
    }

    @Test fun `a list in the older encryption is read, and kept`() = runBlocking {
        val keys = Keys.generate()
        val old = LocalSigner(keys.privkey, keys.pubkey)
        val plain = Nip51.buildPrivateContent(listOf(p(ann)))
        val content = Nip04.encrypt(plain, Nip04.computeSharedSecret(keys.privkey, keys.pubkey))
        list(content = content, by = old).onRelays()
        val copy = Copy(old)
        copy.mutes.blockUser(bob)
        copy.publish()
        val sent = published().single()
        assertEquals(listOf(p(ann), p(bob)), Nip51.parsePrivateTagsGeneric(old.nip44Decrypt(sent.content, old.pubkeyHex)))
    }

    @Test fun `unblocking takes away that account only, also a public entry`() = runBlocking {
        list(listOf(p(ann), p(bob)), listOf(p(bob), p(cat))).onRelays()
        val copy = Copy()
        copy.mutes.unblockUser(bob)
        copy.publish()
        assertEquals(listOf(p(ann)), published().single().private())
        assertEquals(listOf(p(cat)), published().single().tags)
        assertEquals(setOf(ann, cat), copy.mutes.getBlockedPubkeys())
    }

    @Test fun `every relay that is connected is asked for a newer list`() = runBlocking {
        list(listOf(p(ann))).onRelays()
        list(listOf(p(ann), p(bob)), at = 1_700_000_500).onRelays("relay.nostr.net")
        val copy = Copy()
        copy.mutes.blockUser(cat)
        copy.publish()
        assertEquals(listOf(p(ann), p(bob), p(cat)), published().single().private())
    }

    // ---- two copies of the app ----------------------------------------------

    @Test fun `two open copies share one list`() = runBlocking {
        list(listOf(p(ann))).onRelays()
        val first = Copy()
        val second = Copy()
        val seen = async(Dispatchers.Default) { second.mutes.blockedPubkeys.first { bob in it } }
        first.mutes.blockUser(bob)
        withTimeout(5_000) { seen.await() }
        assertTrue(second.mutes.isBlocked(bob))
        first.publish()
        second.mutes.blockUser(cat)
        second.publish()
        assertEquals(setOf(p(ann), p(bob), p(cat)), newest().private().toSet())
        assertEquals(setOf(ann, bob, cat), first.mutes.getBlockedPubkeys())
    }

    @Test fun `two copies that publish at the same time keep both changes`() = runBlocking {
        list(listOf(p(ann))).onRelays()
        val first = Copy()
        val second = Copy()
        first.mutes.blockUser(bob)
        val one = first.start()
        second.mutes.addMutedWord("Spam")
        val two = second.start()
        listOfNotNull(one, two).joinAll()
        assertEquals(setOf(p(ann), p(bob), listOf("word", "spam")), newest().private().toSet())
    }

    // ---- switching accounts -------------------------------------------------

    @Test fun `switching accounts keeps each account's list and changes apart`() = runBlocking {
        val copy = Copy()
        copy.mutes.blockUser(ann)
        copy.mutes.clear()
        copy.mutes.reload(other.pubkeyHex)
        copy.signer = other
        assertFalse(copy.mutes.isBlocked(ann))
        copy.mutes.blockUser(bob)
        copy.publish()
        val sent = published().single()
        assertEquals(other.pubkeyHex, sent.pubkey)
        assertEquals(listOf(p(bob)), Nip51.parsePrivateTagsGeneric(other.nip44Decrypt(sent.content, other.pubkeyHex)))

        copy.mutes.clear()
        copy.mutes.reload(me.pubkeyHex)
        assertEquals(setOf(ann), copy.mutes.blockedPubkeys.value)
        copy.publish() // still with the other account's signer
        assertEquals(listOf(sent), published())
        copy.signer = me
        copy.publish()
        assertEquals(listOf(p(ann)), newest().private())
    }

    @Test fun `another account's list is never used`() = runBlocking {
        val copy = Copy()
        copy.mutes.blockUser(ann)
        copy.mutes.loadFromEvent(list(public = listOf(p(bob)), by = other, content = ""), other)
        assertEquals(setOf(ann), copy.mutes.getBlockedPubkeys())
    }

    @Test fun `removing an account from the phone removes its list`() = runBlocking {
        val copy = Copy()
        copy.mutes.blockUser(ann)
        copy.mutes.clear()
        copy.mutes.forget(me.pubkeyHex)
        assertEquals(emptySet<String>(), Copy().mutes.getBlockedPubkeys())
        assertEquals(emptySet<String>(), restart().mutes.getBlockedPubkeys())
    }

    // ---- a list that can't be read ------------------------------------------

    @Test fun `a list that can't be decrypted is never replaced`() = runBlocking {
        list(listOf(p(ann))).onRelays()
        val copy = Copy()
        copy.mutes.loadFromEvent(newest(), me)
        val unreadable = listOf(
            other.nip44Encrypt(Nip51.buildPrivateContent(listOf(p(cat))), other.pubkeyHex),
            me.nip44Encrypt("not a list", me.pubkeyHex),
            "not encrypted",
        )
        unreadable.forEachIndexed { i, content ->
            val event = list(content = content, public = listOf(listOf("t", "ads")), at = 1_700_000_100L + i).onRelays()
            copy.mutes.loadFromEvent(event, me)
            copy.mutes.blockUser(bob)
            copy.publish()
        }
        assertEquals(emptyList<Any>(), published())
        assertEquals("the saved list stays", setOf(ann, bob), copy.mutes.getBlockedPubkeys())
        assertEquals("its public entries count", setOf("ads"), copy.mutes.getMutedHashtags())

        // Once there's a list that can be read, the block goes on it, also after a restart.
        list(listOf(p(ann), p(cat)), at = 1_700_000_200).onRelays()
        restart().publish()
        assertEquals(listOf(p(ann), p(cat), p(bob)), published().single().private())
    }

    @Test fun `a watch-only account shows public entries, and the rest once there is a signer`() = runBlocking {
        val event = list(listOf(p(ann)), listOf(p(bob))).onRelays()
        val copy = Copy()
        copy.mutes.loadFromEvent(event)
        assertEquals(setOf(bob), copy.mutes.getBlockedPubkeys())
        copy.publish()
        assertEquals(setOf(ann, bob), copy.mutes.getBlockedPubkeys())
        assertEquals("nothing had changed", emptyList<Any>(), published())
    }

    // ---- relays that don't answer -------------------------------------------

    @Test fun `without an answer nothing is published, and the block waits through a restart`() = runBlocking {
        list(listOf(p(ann))).onRelays()
        var copy = Copy()
        copy.mutes.blockUser(bob)
        for (mode in listOf(Mode.SILENT, Mode.REFUSES)) {
            relays.all = mode
            copy.publish()
            copy = restart()
            assertTrue(copy.mutes.isBlocked(bob))
        }
        assertEquals(emptyList<Any>(), published())
        relays.all = Mode.ANSWERS
        copy.publish()
        assertEquals(listOf(p(ann), p(bob)), published().single().private())
    }

    @Test fun `one answer out of three doesn't mean there is no list`() = runBlocking {
        relays.modes["nos.lol"] = Mode.SILENT
        relays.modes["relay.primal.net"] = Mode.SILENT
        val copy = Copy()
        copy.mutes.blockUser(ann)
        copy.publish()
        assertEquals(emptyList<Any>(), published())
    }

    @Test fun `a new list is started when the relays say there is none`() = runBlocking {
        val copy = Copy()
        copy.mutes.blockUser(ann)
        copy.mutes.muteThread(thread)
        copy.publish()
        assertEquals(setOf(p(ann), listOf("e", thread)), published().single().private().toSet())
    }

    @Test fun `a list no relay takes stays waiting`() = runBlocking {
        relays.takes = { _, _ -> false }
        val copy = Copy()
        copy.mutes.blockUser(ann)
        copy.publish()
        assertEquals(1, published().size)
        relays.takes = { _, _ -> true }
        restart().publish()
        assertEquals(listOf(p(ann)), newest().private())
    }

    @Test fun `someone who declines to sign keeps the block, and isn't asked again until later`() = runBlocking {
        var asked = 0
        val declines = object : NostrSigner by me {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
                asked++
                throw SignerCancelledException("no")
            }
        }
        val copy = Copy(declines)
        copy.mutes.blockUser(ann)
        copy.publish()
        assertEquals(1, asked)
        assertTrue(copy.mutes.isBlocked(ann))
        copy.signer = me
        copy.publish()
        assertEquals(listOf(p(ann)), newest().private())
    }

    // ---- waiting changes, and older lists -----------------------------------

    @Test fun `a waiting change stays when a newer list arrives, also after a restart`() = runBlocking {
        Copy().mutes.loadFromEvent(list(listOf(p(ann))), me)
        val copy = Copy()
        copy.mutes.unblockUser(ann)
        copy.mutes.blockUser(bob)
        val newer = list(listOf(p(ann), p(cat)), at = 1_700_000_500).onRelays()
        val restarted = restart()
        restarted.mutes.loadFromEvent(newer, me)
        assertEquals(setOf(bob, cat), restarted.mutes.getBlockedPubkeys())
        restarted.publish()
        assertEquals(listOf(p(cat), p(bob)), published().single().private())
    }

    @Test fun `an older list can't replace the one just published`() = runBlocking {
        list(listOf(p(ann))).onRelays()
        val copy = Copy()
        copy.mutes.blockUser(bob)
        copy.publish()
        val older = list(listOf(p(cat)), at = published().single().created_at - 1)
        for (mutes in listOf(copy.mutes, restart().mutes)) {
            mutes.loadFromEvent(older, me)
            assertEquals(setOf(ann, bob), mutes.getBlockedPubkeys())
        }
    }

    @Test fun `the new list is dated after one from an app whose clock is ahead`() = runBlocking {
        val ahead = list(listOf(p(ann)), at = System.currentTimeMillis() / 1000 + 500).onRelays()
        val copy = Copy()
        copy.mutes.blockUser(bob)
        copy.publish()
        assertEquals(ahead.created_at + 1, published().single().created_at)
    }

    @Test fun `a block taken back before it was published publishes nothing`() = runBlocking {
        list(listOf(p(ann))).onRelays()
        val copy = Copy()
        copy.mutes.blockUser(bob)
        copy.mutes.unblockUser(bob)
        copy.publish()
        delay(100)
        assertEquals(emptyList<Any>(), published())
        assertEquals(setOf(ann), copy.mutes.getBlockedPubkeys())
    }

    // ---- lists saved by older versions of the app ---------------------------

    @Test fun `what an older version saved only on this phone is published with the next change`() = runBlocking {
        val event = list(listOf(p(ann))).onRelays()
        val saved = mutableSetOf(ann, bob)
        app.getSharedPreferences("wisp_mutes_${me.pubkeyHex}", 0).edit()
            .putStringSet("blocked_pubkeys", saved).putLong("mute_updated", event.created_at).apply()
        val copy = Copy()
        assertEquals(setOf(ann, bob), copy.mutes.getBlockedPubkeys())
        copy.mutes.addMutedWord("spam")
        copy.publish()
        assertEquals(setOf(p(ann), p(bob), listOf("word", "spam")), published().single().private().toSet())
    }
}
