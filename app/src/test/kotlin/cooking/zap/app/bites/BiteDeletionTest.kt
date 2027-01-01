package cooking.zap.app.bites

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerRejectedException
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.ui.screen.BitePageState
import cooking.zap.app.ui.screen.bitePageState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The website's tests for deleting a Bite, on made-up relays, clips and accounts. */
class BiteDeletionTest {
    private val now = 1_800_000_000L
    private val ana = Keys.generate()
    private val ben = Keys.generate()
    private val me = LocalSigner(ana.privkey, ana.pubkey)
    private val anaHex = me.pubkeyHex
    private val same = "https://v.example/same.mp4"
    private val hint = "wss://hint.example"
    private var made = 0

    private fun event(kind: Int, at: Long, tags: List<List<String>>, by: Keys.Keypair = ana) =
        NostrEvent.create(by.privkey, by.pubkey, kind, "", tags, at)

    private fun clip(d: String? = null, at: Long? = null, kind: Int = 34236, url: String? = null, by: Keys.Keypair = ana): NostrEvent {
        val n = ++made
        return event(kind, at ?: (now - n), buildList {
            if (kind == 34236) add(listOf("d", d ?: "clip-$n"))
            add(listOf("imeta", "url ${url ?: "https://v.example/$n.mp4"}", "m video/mp4"))
            add(listOf("t", "foodstr"))
        }, by)
    }

    /** Every relay answers with all of these, whatever was asked. */
    private fun holding(vararg held: NostrEvent) = BiteRelays { _, _, _ -> BiteRelays.Answer(held.toList()) }
    private val dead = BiteRelays { _, _, _ -> error("made-up failure") }
    private val nobody = BiteSender { _, _, _ -> emptyList() }

    private fun deletion(relays: BiteRelays = holding(), sender: BiteSender = nobody, signMs: Long = 5_000) =
        BiteDeletion(relays, sender, { now }, graceMs = 20, lookMs = 200, signMs = signMs)

    private fun NostrEvent.named(tag: String) = tags.filter { it[0] == tag }.map { it[1] }
    private fun request(events: List<NostrEvent>) =
        event(5, BiteDeletion.dateFor(events, now), BiteDeletion.deletionTags(events))

    private suspend fun BiteDeletion.delete(
        clip: NostrEvent, signer: NostrSigner? = me, account: () -> String? = { anaHex }, signed: NostrEvent? = null,
    ) = delete(BiteDeletion.Doomed(listOf(clip), 0), anaHex, signer, account, emptyList(), signed)

    // What it names

    @Test fun `the address and every version of a clip are named`() = runBlocking {
        val new = clip("x", now - 10)
        val old = clip("x", now - 90)
        val doomed = deletion(holding(old, clip("y"))).findCopies(new, emptyList())
        assertEquals(0, doomed.others)
        val request = request(doomed.events)
        assertEquals(listOf("34236:$anaHex:x"), request.named("a"))
        assertEquals(setOf(new.id, old.id), request.named("e").toSet())
        assertEquals(listOf("34236"), request.named("k"))
    }

    @Test fun `copies of the same video are named, with all their versions`() = runBlocking {
        val clip = clip("first", url = same)
        val short = clip(kind = 22, url = same)
        val second = clip("second", now - 50, url = same)
        val secondNow = clip("second", now - 5, url = "https://v.example/new.mp4")
        val doomed = deletion(holding(short, second, secondNow)).findCopies(clip, emptyList())
        assertEquals(2, doomed.others)
        val request = request(doomed.events)
        assertEquals(setOf("34236:$anaHex:first", "34236:$anaHex:second"), request.named("a").toSet())
        assertEquals(setOf(clip.id, short.id, second.id, secondNow.id), request.named("e").toSet())
        assertEquals(setOf("22", "34236"), request.named("k").toSet())
    }

    @Test fun `a kind 22 clip alone is named by its id`() = runBlocking {
        val clip = clip(kind = 22)
        val request = request(deletion().findCopies(clip, emptyList()).events)
        assertEquals(emptyList<String>(), request.named("a"))
        assertEquals(listOf(clip.id), request.named("e"))
        assertEquals(listOf("22"), request.named("k"))
    }

    @Test fun `another creator's post and an ordinary note are never named`() = runBlocking {
        val mine = clip(url = same)
        val note = event(1, now, listOf(listOf("imeta", "url $same", "m video/mp4")))
        val doomed = deletion(holding(clip(url = same, by = ben), note)).findCopies(mine, emptyList())
        assertEquals(BiteDeletion.Doomed(listOf(mine), 0), doomed)
    }

    @Test fun `a failed search goes on with the clip itself`() = runBlocking {
        val mine = clip()
        assertEquals(BiteDeletion.Doomed(listOf(mine), 0), deletion(dead).findCopies(mine, emptyList()))
    }

    @Test fun `a clip dated a few minutes ahead is covered, one dated a year ahead only by its id`() {
        val ahead = clip("ahead", now + 240)
        val byAddress = request(listOf(ahead)).let { it.copy(tags = it.tags.filter { tag -> tag[0] == "a" }) }
        assertTrue(BiteRules.isDeletedBy(byAddress, ahead))
        val far = clip("far", now + 365 * 86_400)
        val request = request(listOf(clip("near"), far))
        assertEquals(now, request.created_at)
        assertTrue(BiteRules.isDeletedBy(request, far))
    }

    @Test fun `three other relays at most are asked, and none on a private address`() {
        val many = listOf("ws://plain.example", "wss://192.168.1.4", "wss://nos.lol/", "$hint/") + (1..30).map { "wss://h$it.example" }
        val ours = BitesFeed.SOURCES.map { it.url }
        assertEquals(ours + listOf(hint, "wss://h1.example", "wss://h2.example"), BiteDeletion.relaysFor(many))
        assertTrue(ours.containsAll(BiteDeletion.CONFIRM))
    }

    // Sending

    @Test fun `it's deleted once one relay has it, and says if not all do`() = runBlocking {
        val all = deletion(sender = { _, confirm, _ -> confirm }).delete(clip())
        assertTrue((all as BiteDeletion.Result.Deleted).everywhere)
        val one = deletion(sender = { _, confirm, _ -> confirm.take(1) }).delete(clip())
        assertFalse((one as BiteDeletion.Result.Deleted).everywhere)
    }

    @Test fun `the other relays are sent it too`() = runBlocking {
        var others = emptyList<String>()
        deletion(sender = { _, confirm, also -> others = also; confirm })
            .delete(BiteDeletion.Doomed(listOf(clip()), 0), anaHex, me, { anaHex }, listOf(hint))
        assertEquals(listOf("wss://nostr.wine", "wss://relay.divine.video", hint), others)
    }

    @Test fun `a lost answer is looked for before saying it isn't confirmed`() = runBlocking {
        val sent = CopyOnWriteArrayList<NostrEvent>()
        val asked = CopyOnWriteArrayList<String>()
        val relays = BiteRelays { url, _, _ ->
            asked += url
            BiteRelays.Answer(if (url == "wss://nos.lol") sent.toList() else emptyList())
        }
        val result = deletion(relays, { event, _, _ -> sent += event; emptyList() }).delete(clip())
        assertEquals(BiteDeletion.Result.Deleted(sent.single(), everywhere = false), result)
        assertEquals(BiteDeletion.CONFIRM.toSet(), asked.toSet())
    }

    @Test fun `trying again sends the same request without signing again`() = runBlocking {
        val sent = ArrayList<NostrEvent>()
        val deletion = deletion(sender = { event, _, _ -> sent += event; emptyList() })
        val clip = clip()
        val first = deletion.delete(clip) as BiteDeletion.Result.Unconfirmed
        assertEquals(first, deletion.delete(clip, signer = null, signed = first.request))
        assertEquals(listOf(first.request, first.request), sent)
    }

    /** Signs like [me], with [then] done to the result. */
    private fun signer(then: suspend (NostrEvent) -> NostrEvent) = object : NostrSigner by me {
        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long) =
            then(me.signEvent(kind, content, tags, createdAt))
    }

    @Test fun `nothing is sent when it isn't signed as asked`() = runBlocking {
        val sent = ArrayList<NostrEvent>()
        val deletion = deletion(sender = { event, confirm, _ -> sent += event; confirm }, signMs = 200)
        val other = LocalSigner(ben.privkey, ben.pubkey)
        val bad = mapOf(
            "refused" to signer { throw SignerRejectedException("no") },
            "silent" to signer { awaitCancellation() },
            "another account" to other,
            "forged" to signer { it.copy(sig = "00".repeat(64)) },
            "something else" to signer { me.signEvent(5, "", listOf(listOf("e", "ab".repeat(32))), it.created_at) },
            "no signer" to null,
        )
        for ((name, signer) in bad) assertEquals(name, BiteDeletion.Result.NotSigned, deletion.delete(clip(), signer))
        assertEquals("someone else's clip", BiteDeletion.Result.NotSigned, deletion.delete(clip(by = ben)))
        assertEquals(emptyList<NostrEvent>(), sent)
    }

    @Test fun `nothing is sent once the account has changed, before or while signing`() = runBlocking {
        val sent = ArrayList<NostrEvent>()
        val deletion = deletion(sender = { event, confirm, _ -> sent += event; confirm })
        assertEquals(BiteDeletion.Result.Stopped, deletion.delete(clip(), account = { "someone" }))
        var account = anaHex
        val switches = signer { account = "someone"; it }
        assertEquals(BiteDeletion.Result.Stopped, deletion.delete(clip(), switches, { account }))
        assertEquals(emptyList<NostrEvent>(), sent)
    }

    // Opening a clip by its link

    @Test fun `a clip its creator deleted is taken down, by address or by id`() = runBlocking {
        val clip = clip("x")
        for (tag in listOf(listOf("a", "34236:$anaHex:x"), listOf("e", clip.id))) {
            val pages = deletion(holding(event(5, now, listOf(tag)))).watch(clip, emptyList()).toList()
            assertEquals(listOf(BitePage.CHECKING, BitePage.DELETED), pages)
        }
    }

    @Test fun `someone else's request, or one from before this version, does nothing`() = runBlocking {
        val clip = clip("x", now - 10)
        val address = listOf("a", "34236:$anaHex:x")
        val relays = holding(event(5, now, listOf(address, listOf("e", clip.id)), by = ben), event(5, now - 999, listOf(address)))
        assertEquals(listOf(BitePage.CHECKING, BitePage.SHOWN), deletion(relays).watch(clip, emptyList()).toList())
    }

    @Test fun `a link says the cook's own clip is deleted, and nothing else is`() {
        val clip = clip("x")
        val short = clip(kind = 22)
        val request = request(listOf(clip, short))
        for (link in listOf("34236:$anaHex:x", clip.id, short.id)) assertTrue(link, BiteRules.names(request, link))
        for (link in listOf("34236:$anaHex:y", "34236:${clip(by = ben).pubkey}:x", "34236", clip().id)) {
            assertFalse(link, BiteRules.names(request, link))
        }
        val byBen = event(5, now, listOf(listOf("a", "34236:$anaHex:x")), by = ben)
        assertFalse(BiteRules.names(byBen, "34236:$anaHex:x"))
    }

    @Test fun `once deleted, a clip stays deleted on its page, and a newer version still opens`() {
        val old = clip("x", now - 90)
        val new = clip("x", now - 10)
        val link = "34236:$anaHex:x"
        fun page(clip: NostrEvent?, gone: String? = null, shown: String? = null) = bitePageState(clip, link, gone, shown, emptyList()).page
        assertEquals(BitePage.CHECKING, page(old))
        assertEquals(BitePage.SHOWN, page(old, shown = old.id))
        assertEquals(BitePage.DELETED, page(old, gone = old.id, shown = old.id))
        assertEquals("not found again", BitePage.DELETED, page(null, gone = old.id))
        assertEquals(BitePage.CHECKING, page(new, gone = old.id, shown = old.id))
        assertEquals(BitePage.SHOWN, page(new, gone = old.id, shown = new.id))
        assertEquals("not a Bite, or still loading", BitePage.SHOWN, page(null))
    }

    @Test fun `the cook's own deletion shows at once, also when the clip can't be found`() {
        val clip = clip("x")
        val mine = listOf(request(listOf(clip)))
        for (found in listOf(clip, null)) {
            assertEquals(BitePageState(BitePage.DELETED, byYou = true), bitePageState(found, "34236:$anaHex:x", null, clip.id, mine))
        }
    }

    @Test fun `the relays in a clip's link are kept for deleting it`() {
        val id = clip(kind = 22).id
        BitesWiring.openedByLink(id, listOf(hint))
        BitesWiring.openedByLink(id, emptyList())
        assertEquals(listOf(hint), BitesWiring.relaysInLink(id))
        assertEquals(emptyList<String>(), BitesWiring.relaysInLink(clip().id))
    }

    @Test fun `a clip is found on the relay its link names, however slow the others are`() = runBlocking {
        val clip = clip(kind = 22)
        val relays = BiteRelays { url, _, _ -> if (url == hint) BiteRelays.Answer(listOf(clip(), clip)) else awaitCancellation() }
        assertEquals(BiteDeletion.Found(clip, hint), withTimeout(5_000) { deletion(relays).findClip(clip.id, listOf(hint)) })
    }

    @Test fun `no relay has it, or it isn't a clip`() = runBlocking {
        val note = event(1, now, emptyList())
        assertEquals(null, deletion(holding(clip())).findClip(clip().id, emptyList()))
        assertEquals(null, deletion(holding(note)).findClip(note.id, emptyList()))
        assertEquals(null, deletion(dead).findClip(note.id, emptyList()))
    }

    @Test fun `the clip shows when no relay answers`() = runBlocking {
        assertEquals(listOf(BitePage.CHECKING, BitePage.SHOWN), deletion(dead).watch(clip(), emptyList()).toList())
    }

    @Test fun `silent relays don't hold the clip back, and a late answer still takes it down`() = runBlocking {
        val clip = clip("x")
        val late = CompletableDeferred<BiteRelays.Answer>()
        val relays = BiteRelays { url, _, _ -> if (url == hint) late.await() else awaitCancellation() }
        val page = MutableStateFlow(BitePage.CHECKING)
        val watching = launch { deletion(relays).watch(clip, listOf(hint)).collect { page.value = it } }
        withTimeout(5_000) { page.first { it == BitePage.SHOWN } }
        late.complete(BiteRelays.Answer(listOf(event(5, now, listOf(listOf("e", clip.id))))))
        withTimeout(5_000) { watching.join() }
        assertEquals(BitePage.DELETED, page.value)
    }

    @Test fun `only its creator's requests are asked for`() = runBlocking {
        val asked = CopyOnWriteArrayList<Filter>()
        val clip = clip()
        deletion({ _, filters, _ -> asked += filters; BiteRelays.Answer(emptyList()) }).watch(clip, emptyList()).toList()
        assertTrue(asked.isNotEmpty() && asked.all { it.kinds == listOf(5) && it.authors == listOf(anaHex) })
    }

    // On the app's real relay pool

    @Test fun `a request reaches the relays, and only a yes counts`() = runBlocking {
        FakeRelays().use { relays ->
            relays.takes = { host, _ -> host == "nos.lol" }
            relays.modes["relay.primal.net"] = FakeRelays.Mode.DOWN
            val request = request(listOf(clip()))
            val sender = PoolBiteSender(relays.pool, connectMs = 1_000, answerMs = 3_000)
            val took = withTimeout(20_000) { sender.send(request, BiteDeletion.CONFIRM, listOf(hint)) }
            assertEquals(listOf("wss://nos.lol"), took)
            withTimeout(5_000) {
                while (relays.published.map { it.first }.toSet() != setOf("nos.lol", "relay.nostr.net", "hint.example")) delay(20)
            }
            assertTrue(relays.published.all { it.second.id == request.id })
        }
    }

    @Test fun `a no that only wants a login first isn't the relay's answer`() = runBlocking {
        FakeRelays().use { relays ->
            val url = "wss://nos.lol"
            relays.asksOnWrite += "nos.lol"
            relays.takes = { _, _ -> true }
            relays.pool.setAuthSigner { relay, challenge -> me.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge))) }
            relays.pool.setPinnedRelays(setOf(url))
            relays.pool.updateRelays(listOf(RelayConfig(url)))
            withTimeout(20_000) {
                while (!relays.pool.isRelayConnected(url)) delay(20)
                relays.pool.sendToRelay(url, ClientMessage.event(event(1, now, emptyList())))
                while (!relays.pool.isLoginAccepted(url)) delay(20)
            }
            val request = request(listOf(clip()))
            relays.dropsAfter = { sent -> sent.id == request.id && relays.published.count { it.second.id == sent.id } == 1 }
            val took = withTimeout(40_000) { PoolBiteSender(relays.pool, answerMs = 30_000).send(request, listOf(url), emptyList()) }
            assertEquals("refused once, on the new connection", 1, relays.refused.count { it.second.id == request.id })
            assertEquals(listOf(url), took)
        }
    }

    @Test fun `on the real pool a creator deletes a clip and its copy, and the link then says so`() = runBlocking {
        FakeRelays().use { relays ->
            val clip = clip("x", System.currentTimeMillis() / 1000 - 100, url = same)
            val copy = clip(kind = 22, at = clip.created_at - 5, url = same)
            relays.events += listOf("nos.lol" to clip, "nostr.wine" to copy)
            relays.takes = { _, _ -> true }
            val deletion = BiteDeletion(PoolBiteRelays(relays.pool, retry = true), PoolBiteSender(relays.pool))
            withTimeout(40_000) {
                val doomed = deletion.findCopies(clip, emptyList())
                assertEquals(1, doomed.others)
                val result = deletion.delete(doomed, anaHex, me, { anaHex }, emptyList())
                assertTrue((result as BiteDeletion.Result.Deleted).everywhere)
                for (each in listOf(clip, copy)) assertEquals(BitePage.DELETED, deletion.watch(each, emptyList()).toList().last())
            }
        }
    }
}
