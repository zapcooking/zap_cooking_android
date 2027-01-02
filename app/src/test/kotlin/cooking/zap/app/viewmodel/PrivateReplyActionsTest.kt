package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.db.EventEntity
import cooking.zap.app.db.toNostrEvent
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.DmMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.MadeUpInvoice
import cooking.zap.app.nostr.Nip10
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.EventCopies
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.relay.relayListsFor
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.repo.CustomEmojiRepository
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.NoteReviewReplyPublisher
import cooking.zap.app.repo.NwcRpcError
import cooking.zap.app.repo.PowPreferences
import cooking.zap.app.repo.PrivatePostAccounts
import cooking.zap.app.repo.PrivateReactionPublisher
import cooking.zap.app.repo.PrivateReplyPublisher
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.repo.RelayNoteReviewReplyPublisher
import cooking.zap.app.repo.WalletProvider
import cooking.zap.app.repo.WalletTransaction
import cooking.zap.app.repo.ZapSender
import cooking.zap.app.repo.holdsPrivately
import cooking.zap.app.ui.component.ZapPrivacy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A private reply stays private, whatever the member does with it, also after a restart and
 * under another account on the same phone. The relay pool and everything that sends are the app's
 * own. All accounts, posts, relays and invoices are made up.
 */
class PrivateReplyActionsTest {
    private val publicHost = "public.example.com"
    private val inboxHost = "inbox.example.com"
    private val now = System.currentTimeMillis() / 1000 - 1000

    private val author = Keys.generate()
    private val authorHex = author.pubkey.toHex()
    private val relays = FakeRelays()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun down() {
        scope.cancel()
        relays.close()
    }

    /** A reply as the app keeps it: with the id its author gave it, and no signature. */
    private fun privateReply(to: String) = NostrEvent.createUnsigned(
        authorHex, 1, "made-up private words",
        listOf(listOf("e", "a".repeat(64), "", "root"), listOf("p", to)), now,
    )

    private fun publicPost() = NostrEvent.create(author.privkey, author.pubkey, 1, "made-up public words", emptyList(), now)

    /** What the phone's shared event store gives back. */
    private fun NostrEvent.savedAndReadAgain(): NostrEvent = EventEntity(
        eventId = id, pubkey = pubkey, createdAt = created_at, kind = kind, content = content,
        tags = Json.encodeToString(kotlinx.serialization.serializer<List<List<String>>>(), tags), sig = sig,
    ).toNostrEvent()!!

    /** The app with one account signed in. */
    private inner class Phone(
        dmRelays: Boolean = true,
        /** Whether the phone knows where the author gets private messages. */
        knowsInbox: Boolean = dmRelays,
        /** False for an account that signs in another app. */
        keyIsHere: Boolean = true,
        /** Whether the author's profile, with their Lightning address, is on the phone. */
        knowsAuthor: Boolean = true,
    ) {
        val me = Keys.generate()
        val signer: NostrSigner = LocalSigner(me.privkey, me.pubkey)
        private val files = HashMap<String, SharedPreferences>()
        private val dir = kotlin.io.path.createTempDirectory("private-actions").toFile().also { it.deleteOnExit() }
        private val app = object : Application() {
            override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = dir
        }
        val pool = relays.pool
        val profiles = ProfileRepository(app)
        val events = EventRepository(profiles).also { it.currentUserPubkey = signer.pubkeyHex }
        private val relayLists = relayListsFor()
        val outbox = OutboxRouter(pool, relayLists)
        val dms = DmRepository(pubkeyHex = signer.pubkeyHex)
        @Volatile var paymentFails = false
        @Volatile var paymentError: Exception = Exception("INSUFFICIENT_BALANCE")
        /** Invoices the wallet was asked to pay. */
        val payments = CopyOnWriteArrayList<String>()
        /** Lightning address lookups. */
        val addressLookups = CopyOnWriteArrayList<String>()
        /** Whether another account is in use by now. */
        @Volatile var switched: () -> Boolean = { false }
        private val pow = PowPreferences(app).also { it.setReactionPowEnabled(false) }
        private val prefs = InterfacePreferences(app)
        private val keys = KeyRepository(FakeSharedPreferences()) { app.getSharedPreferences(it, 0) }.apply { if (keyIsHere) saveKeypair(me) }

        /** Zap requests that reached the Lightning address server. */
        val zapRequests = CopyOnWriteArrayList<NostrEvent>()
        private val lightning = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            if (url.encodedPath != "/pay") addressLookups += url.toString()
            val body = if (url.encodedPath == "/pay") {
                zapRequests += NostrEvent.fromJson(url.queryParameter("nostr")!!)
                """{"pr":${JsonPrimitive(MadeUpInvoice.exact)}}"""
            } else """{"callback":"https://${url.host}/pay","allowsNostr":true,"minSendable":1000,"maxSendable":100000000}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()

        private val wallet = object : WalletProvider {
            override val balance = MutableStateFlow<Long?>(null)
            override val isConnected = MutableStateFlow(true)
            override val statusLog = MutableSharedFlow<String>()
            override val paymentReceived = MutableSharedFlow<Long>()
            override val transactionsChanged = MutableSharedFlow<Unit>()
            override fun hasConnection() = true
            override fun connect() {}
            override fun disconnect() {}
            override suspend fun fetchBalance(): Result<Long> = Result.success(0)
            override suspend fun payInvoice(bolt11: String): Result<String> {
                payments += bolt11
                return if (paymentFails) Result.failure(paymentError) else Result.success("paid")
            }
            override suspend fun makeInvoice(amountMsats: Long, description: String, expirySecs: Int): Result<String> =
                Result.failure(UnsupportedOperationException())
            override suspend fun listTransactions(limit: Int, offset: Int): Result<List<WalletTransaction>> = Result.success(emptyList())
        }

        val zapFailures = MutableStateFlow<List<ZapFailure>>(emptyList())
        /** An invoice card shows its error itself. */
        val cardErrors = CopyOnWriteArrayList<String>()
        /** What the member is told. Nobody closes these messages, so they all stay. */
        val zapErrors: List<String> get() = zapFailures.value.map { it.message } + cardErrors
        val zapSuccess = MutableSharedFlow<String>(replay = 8)
        private val zapping = MutableStateFlow<Set<String>>(emptySet())
        private val broadcasts = MutableSharedFlow<Int>(extraBufferCapacity = 8)
        private val reacted = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val notReacted = MutableSharedFlow<Unit>(replay = 8)

        val actions: SocialActionManager = withoutConstructor(
            SocialActionManager::class.java,
            "relayPool" to pool, "outboxRouter" to outbox, "eventRepo" to events, "dmRepo" to dms,
            "relayListRepo" to relayLists, "customEmojiRepo" to CustomEmojiRepository(app, signer.pubkeyHex),
            "powPrefs" to pow, "interfacePrefs" to prefs, "scope" to scope,
            "zapSender" to ZapSender(keys, { wallet }, pool, relayLists, lightning, prefs).also { it.signer = signer },
            "getWalletProvider" to { wallet }, "getSigner" to { signer }, "getUserPubkey" to { if (switched()) "e".repeat(64) else signer.pubkeyHex },
            "metadataFetcher" to MetadataFetcher(pool, outbox, SubscriptionManager(pool), profiles, events, scope, Dispatchers.Default),
            "_zapInProgress" to zapping, "zapInProgress" to zapping, "_zapFailures" to zapFailures, "zapFailures" to zapFailures,
            "_zapSuccess" to zapSuccess, "zapSuccess" to zapSuccess, "_reactionSent" to reacted, "reactionSent" to reacted,
            "_privateReactionNotSent" to notReacted, "privateReactionNotSent" to notReacted,
            "_broadcastResult" to broadcasts, "broadcastResult" to broadcasts,
        )

        init {
            events.keyRepo = keys
            // The app shows both as the same message.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { dms.reactionNotSent.collect { notReacted.tryEmit(Unit) } }
            if (knowsAuthor) profiles.updateFromEvent(authorProfile)
            pool.updateRelays(listOf(RelayConfig("wss://$publicHost", read = true, write = true)))
            if (dmRelays) {
                pool.updateDmRelays(listOf("wss://$inboxHost"))
            }
            if (knowsInbox) {
                dms.cacheDmRelays(authorHex, listOf("wss://$inboxHost"))
                relayLists.updateDmRelaysFromEvent(inboxList)
            }
        }

        suspend fun connected() = waitFor("the relays connect") {
            relays.connections.contains(publicHost) && pool.ensureWriteRelaysConnected() > 0
        }
    }

    private val authorProfile = NostrEvent.create(
        author.privkey, author.pubkey, 0, """{"name":"cook","lud16":"cook@lnurl.test"}""", emptyList(), now,
    )

    /** Where the author gets private messages. */
    private val inboxList = NostrEvent.create(
        author.privkey, author.pubkey, Nip51.KIND_DM_RELAYS, "", listOf(listOf("relay", "wss://$inboxHost")), now,
    )

    private suspend fun waitFor(what: String, check: suspend () -> Boolean) = try {
        withTimeout(10_000) { while (!check()) delay(20) }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("never happened: $what", e)
    }

    /** Everything a relay was told that names [reply], other than inside an encrypted wrap. */
    private fun publicTraces(reply: NostrEvent) =
        relays.published.filter { (_, e) -> e.kind != 1059 && (e.toJson().contains(reply.id) || e.toJson().contains(reply.content)) }
            .map { (host, e) -> "kind ${e.kind} on $host" } +
            relays.asked.filter { (host, text) -> host != inboxHost && text.contains(reply.id) }.map { "a request on ${it.first}" }

    private val otherAccount = Keys.generate().pubkey.toHex()

    /** Each way the reply can be on the phone. */
    private fun onThePhone(phone: Phone): Map<String, NostrEvent> {
        val reply = privateReply(phone.signer.pubkeyHex)
        return mapOf(
            "with the mark" to reply,
            "after a restart" to reply.savedAndReadAgain(),
            "for another account" to privateReply(otherAccount).savedAndReadAgain(),
        )
    }

    private fun Phone.hold(case: String, reply: NostrEvent) {
        if (case == "with the mark") {
            events.markPrivate(reply.id, signer.pubkeyHex)
            events.cacheEvent(reply)
        } else {
            events.seedFromObjectBox(listOf(reply))
        }
    }

    @Test fun `nothing public goes out for a private reply`() = runBlocking {
        for (case in listOf("with the mark", "after a restart", "for another account")) {
            relays.published.clear()
            relays.asked.clear()
            val phone = Phone()
            val reply = onThePhone(phone).getValue(case)
            phone.hold(case, reply)
            phone.connected()

            phone.actions.sendRepost(reply)
            phone.actions.broadcastEvent(reply)
            phone.actions.toggleReaction(reply, "🔥")
            phone.actions.sendZap(reply, 21_000)
            val cheffy = RelayNoteReviewReplyPublisher(phone.pool, phone.outbox, phone.events, okTimeoutMs = 100)
                .publish("made-up answer", reply, phone.signer, clientTagEnabled = false)
            assertEquals(case, NoteReviewReplyPublisher.Outcome.Failed, cheffy)

            waitFor("$case: the private reaction arrives") { relays.published.any { it.first == inboxHost && it.second.kind == 1059 } }
            waitFor("$case: the zap is asked for") { phone.zapRequests.isNotEmpty() }

            // The same things with a public post do arrive, so the relay was listening all along.
            val post = publicPost()
            phone.events.cacheEvent(post)
            phone.actions.sendRepost(post)
            phone.actions.broadcastEvent(post)
            phone.actions.toggleReaction(post, "🔥")
            for (kind in listOf(6, 1, 7)) waitFor("$case: kind $kind of the public post") {
                relays.published.any { (host, e) -> host == publicHost && e.kind == kind && e.toJson().contains(post.id) }
            }

            assertEquals(case, emptyList<String>(), publicTraces(reply))
            val zap = phone.zapRequests.first()
            assertEquals("$case: the receipt goes to inboxes only", listOf("wss://$inboxHost"), zap.tags.first { it[0] == "relays" }.drop(1))
            assertFalse("$case: the zap doesn't say who sent it", zap.pubkey == phone.signer.pubkeyHex)
        }
    }

    @Test fun `without inboxes a private reply isn't zapped at all`() = runBlocking {
        val phone = Phone(dmRelays = false)
        val reply = onThePhone(phone).getValue("after a restart")
        phone.hold("after a restart", reply)
        phone.connected()
        phone.actions.sendZap(reply, 21_000)
        waitFor("the member is told") { phone.zapErrors.isNotEmpty() }
        assertEquals(emptyList<NostrEvent>(), phone.zapRequests.toList())
        assertEquals(emptyList<String>(), publicTraces(reply))
    }

    // ---- who gets a reaction ---------------------------------------------------

    /** Also has an inbox, and is tagged in the post that was answered. */
    private val third = Keys.generate().pubkey.toHex()

    private fun wrapsFor(pubkey: String) =
        relays.published.map { it.second }.filter { e -> e.kind == 1059 && e.tags.any { it.take(2) == listOf("p", pubkey) } }.distinctBy { it.id }

    /** A saved private reply by [from] whose tags also name [third]. */
    private fun replyNamingThird(phone: Phone, from: String, vararg answered: String) = NostrEvent.createUnsigned(
        from, 1, "made-up private words",
        listOf(
            listOf("e", "b".repeat(64), "", "root", third), listOf("e", "a".repeat(64), "", "reply") + answered,
            listOf("p", third), listOf("p", authorHex), listOf("p", phone.signer.pubkeyHex),
        ), now,
    )

    @Test fun `only the other person and the member get a reaction to a private reply`() = runBlocking {
        relays.takes = { _, _ -> true }
        for (own in listOf(false, true)) {
            relays.published.clear()
            val phone = Phone()
            val me = phone.signer.pubkeyHex
            phone.dms.cacheDmRelays(third, listOf("wss://$inboxHost"))
            val reply = if (own) replyNamingThird(phone, me, authorHex) else replyNamingThird(phone, authorHex, me)
            phone.hold("with the mark", reply)
            phone.connected()
            phone.actions.toggleReaction(reply, "🔥")
            waitFor("own reply: $own, both copies") { wrapsFor(authorHex).size == 1 && wrapsFor(me).size == 1 }
            waitFor("it shows on the reply") { phone.events.getUserReactionEmoji(reply.id, me) == "🔥" }
            delay(300)
            assertEquals("own reply: $own", emptyList<NostrEvent>(), wrapsFor(third))
            assertTrue(phone.notReacted.replayCache.isEmpty())
        }
    }

    @Test fun `a reaction that has nobody certain to go to isn't sent, and the member is told`() = runBlocking {
        val phone = Phone()
        phone.dms.cacheDmRelays(third, listOf("wss://$inboxHost"))
        val me = phone.signer.pubkeyHex
        val reply = replyNamingThird(phone, me) // doesn't say who wrote the answered post
        phone.hold("with the mark", reply)
        phone.connected()
        phone.actions.toggleReaction(reply, "🔥")
        waitFor("the member is told") { phone.notReacted.replayCache.size == 1 }
        delay(300)
        assertEquals(emptyList<NostrEvent>(), relays.published.map { it.second }.filter { it.kind == 1059 })
        assertNull(phone.events.getUserReactionEmoji(reply.id, me))
    }

    // ---- when it counts as sent -------------------------------------------------

    private val secondInbox = "inbox-2.example.com"

    /** A private reply of the author on the phone, and how the author's inbox answers a reaction. */
    private inner class Reacting(vararg inboxes: String = arrayOf(inboxHost)) {
        val answers = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        val phone = Phone()
        val me = phone.signer.pubkeyHex
        val reply = replyNamingThird(phone, authorHex, me)
        val shown get() = phone.events.getUserReactionEmoji(reply.id, me)
        val told get() = phone.notReacted.replayCache.size
        /** What the phone keeps about whose private posts it has. */
        val kept = FakeSharedPreferences()
        /** Every copy for the author that a relay got. */
        val sent get() = relays.published.filter { (_, e) -> e.kind == 1059 && listOf("p", authorHex) in e.tags }

        init {
            // Without an entry here it says nothing.
            relays.takes = { host, e -> if (listOf("p", authorHex) in e.tags) answers[host] else true }
            phone.dms.cacheDmRelays(authorHex, inboxes.map { "wss://$it" })
            phone.events.privatePosts = PrivatePostAccounts(me) { kept }
            phone.hold("with the mark", reply)
            runBlocking { phone.connected() }
        }

        fun react(emoji: String = "🔥") = phone.actions.toggleReaction(reply, emoji)
    }

    @Test fun `a reaction that a relay refuses doesn't show, and reacting again sends the same one`() = runBlocking {
        with(Reacting()) {
            answers[inboxHost] = false
            react()
            waitFor("the member is told") { told == 1 }
            assertNull("it doesn't look sent", shown)
            assertEquals("nobody has it, so no copy for the member", 0, wrapsFor(me).size)
            answers[inboxHost] = true
            react()
            waitFor("it shows") { shown == "🔥" }
            waitFor("the member's copy is sent") { wrapsFor(me).size == 1 }
            react()
            delay(500)
            assertEquals("the same one, and not a third time", 2 to 1, sent.size to sent.distinct().size)
            assertEquals(1, told)
            val arrived = Nip17.unwrapGiftWrap(author.privkey, sent.first().second)!!
            assertEquals("a reaction to a post, not to a message", listOf("k", "1"), arrived.tags.first { it[0] == "k" })
            val shownId = phone.events.getUserReactionEventId(reply.id, me, "🔥")!!
            assertEquals("its copy on the phone is the same reaction", NostrEvent.computeId(me, arrived.createdAt, 7, arrived.tags, arrived.content), shownId)
            assertTrue("and is kept as this account's", shownId in kept.getStringSet("ids", null).orEmpty())
        }
    }

    @Test fun `a reaction that no relay answers only shows once a late yes comes`() = runBlocking {
        with(Reacting()) {
            phone.pool.messageSends.giveUpMs = 1_500
            react()
            waitFor("it's sent") { sent.size == 1 }
            // While it's on its way, also with another one.
            react()
            react("🍲")
            delay(500)
            assertEquals("once, and it doesn't look sent", Triple(1, null, 0), Triple(sent.size, shown, wrapsFor(me).size))
            waitFor("the member is told") { told == 1 }
            assertNull(shown)
            phone.pool.messageSends.cameBack(sent.single().second.id, "wss://$inboxHost")
            waitFor("it shows after all") { shown == "🔥" }
            waitFor("the member's copy is sent") { wrapsFor(me).size == 1 }
            react()
            delay(500)
            assertEquals(1 to 1, sent.size to told)
        }
    }

    @Test fun `a reaction that one of two relays takes is sent`() = runBlocking {
        with(Reacting(inboxHost, secondInbox)) {
            answers += mapOf(inboxHost to false, secondInbox to true)
            react()
            waitFor("it shows") { shown == "🔥" }
            waitFor("the member's copy is sent") { wrapsFor(me).size == 1 }
            delay(500)
            assertEquals(0 to setOf(inboxHost, secondInbox), told to sent.map { it.first }.toSet())
        }
    }

    @Test fun `a reaction that gets a late yes after another account came in doesn't show there`() = runBlocking {
        with(Reacting()) {
            react()
            waitFor("it's sent") { sent.size == 1 }
            // What is still followed belongs to the account before.
            phone.dms.clear()
            phone.pool.messageSends.cameBack(sent.single().second.id, "wss://$inboxHost")
            delay(500)
            assertNull(shown)
            assertEquals(0, told)
        }
    }

    @Test fun `the other person of a private reply is read from the answered post, never from the people named`() {
        val me = "1".repeat(64)
        val id = "a".repeat(64)
        fun mine(vararg tags: List<String>) = NostrEvent.createUnsigned(me, 1, "made-up", tags.toList() + listOf(listOf("p", third), listOf("p", authorHex)), now)
        val root = listOf("e", "b".repeat(64), "", "root", third)
        fun other(reply: NostrEvent) = PrivateReactionPublisher.otherPerson(reply, me)
        assertEquals(authorHex, other(mine(root, listOf("e", id, "", "reply", authorHex))))
        assertEquals("a first answer", authorHex, other(mine(listOf("e", id, "", "root", authorHex))))
        assertEquals("a comment", authorHex, other(mine(listOf("E", "b".repeat(64), "", third), listOf("e", id, "", authorHex))))
        assertEquals("someone else's reply", authorHex, other(privateReply(me)))
        assertNull("no author", other(mine(root, listOf("e", id, "", "reply"))))
        assertNull("the member again", other(mine(root, listOf("e", id, "", "reply", me))))
        assertNull("answers nothing", other(mine()))
    }

    /** The member's own private reply [id] to [answered] by [author], as saved on the phone. */
    private fun ownReply(phone: Phone, answered: String, author: String?, at: Long = now) = NostrEvent.createUnsigned(
        phone.signer.pubkeyHex, 1, "made-up private words",
        listOf(listOf("e", answered, "", "root") + listOfNotNull(author), listOf("p", third)), at,
    ).also { phone.hold("with the mark", it) }

    private suspend fun Phone.answer(reply: NostrEvent): PrivateReplyPublisher.Result? {
        val to = PrivateReplyPublisher.recipientOf(reply, signer.pubkeyHex, events) ?: return null
        return PrivateReplyPublisher.send(
            signer, pool, dms, null, events, reply, to, "made-up second words", Nip10.buildReplyTags(reply),
        )
    }

    @Test fun `an answer to the member's own private reply goes to the person that one went to`() = runBlocking {
        val phone = Phone()
        phone.dms.cacheDmRelays(third, listOf("wss://$inboxHost"))
        phone.connected()
        relays.takes = { _, event -> if (event.kind == 1059) true else null }
        val first = ownReply(phone, "a".repeat(64), authorHex)
        val second = ownReply(phone, first.id, phone.signer.pubkeyHex, now + 1)
        for (reply in listOf(first, second)) {
            relays.published.clear()
            assertEquals(1, phone.answer(reply)!!.sentCount)
            waitFor("the person gets it") { wrapsFor(authorHex).size == 1 && wrapsFor(phone.signer.pubkeyHex).size == 1 }
            delay(300)
            assertEquals("the people named don't", emptyList<NostrEvent>(), wrapsFor(third))
        }
        // The composer has only its id and author when it comes back with a draft.
        val standIn = NostrEvent(second.id, phone.signer.pubkeyHex, 0L, 1, emptyList(), "", "")
        assertEquals(authorHex, PrivateReplyPublisher.recipientOf(standIn, phone.signer.pubkeyHex, phone.events))
    }

    @Test fun `an answer that has nobody certain to go to has no recipient`() {
        val phone = Phone()
        val me = phone.signer.pubkeyHex
        fun to(reply: NostrEvent) = PrivateReplyPublisher.recipientOf(reply, me, phone.events)
        assertNull("doesn't say whose post it answers", to(ownReply(phone, "a".repeat(64), null)))
        assertNull("the reply before it isn't on the phone", to(ownReply(phone, "b".repeat(64), me)))
        val lost = ownReply(phone, "a".repeat(64), null, now + 1)
        assertNull("nor does the one before it", to(ownReply(phone, lost.id, me)))
        val public = LocalSigner(phone.me.privkey, phone.me.pubkey).let { runBlocking { it.signEvent(1, "soup", emptyList(), now) } }
        phone.events.cacheEvent(public)
        assertNull("an own public post went to nobody", to(ownReply(phone, public.id, me)))
        assertEquals("unchanged: a private note on it", me, to(public))
        assertEquals("someone else's", authorHex, to(privateReply(me)))
    }

    @Test fun `the composer keeps the text when a private answer has nobody to go to`() {
        val main = listOf("src/main/kotlin/cooking/zap/app", "app/src/main/kotlin/cooking/zap/app").map(::File).first { it.isDirectory }
        val publish = File(main, "viewmodel/ComposeViewModel.kt").readText()
            .substringAfter("if (replyTo != null && answersPrivately)").substringBefore("return publishPrivateReply(")
        val refusal = publish.substringAfter("PrivateReplyPublisher.recipientOf(replyTo, signer.pubkeyHex, eventRepo)")
        assertTrue(refusal, refusal.contains("error_private_reply_recipient") && refusal.contains("owner.refused = true") && refusal.contains("return 0"))
    }

    // ---- zaps in a private chat ------------------------------------------------

    private val messageId = "c1".repeat(32)

    /** A private chat with the author, with one message in it. */
    private fun Phone.chat(from: String = authorHex): DmMessage = DmMessage(
        id = "made-up-wrap:$now", senderPubkey = from, content = "made-up private words", createdAt = now,
        giftWrapId = "made-up-wrap", rumorId = messageId, participants = listOf(authorHex),
    ).also { dms.addMessage(it, DmRepository.conversationKey(listOf(authorHex, signer.pubkeyHex))) }

    /** Where the start of the message's id was seen, other than in our inbox. */
    private fun messageTraces(): List<String> {
        val id = messageId.take(8)
        return relays.published.filter { it.first != inboxHost && it.second.toJson().contains(id) }.map { "kind ${it.second.kind} on ${it.first}" } +
            relays.asked.filter { it.first != inboxHost && it.second.contains(id) }.map { "a request on ${it.first}" } +
            relays.closed.filter { it.first != inboxHost && it.second.contains(id) }.map { "the end of a request on ${it.first}" }
    }

    private val cantBePrivate = "This zap can't be sent privately right now. Nothing was paid."

    /** Zaps the chat's message, as the dialog showed it. */
    private fun Phone.zapMessage(isPrivate: Boolean, isAnonymous: Boolean = false, message: String = "") =
        actions.sendDmZap(authorHex, messageId, 21_000, message, isAnonymous, isPrivate)

    /** The zap ended with [error]: no payment, and nobody was told of it. */
    private suspend fun Phone.assertNothingPaid(what: String, error: String, requests: Int = 0) {
        waitFor("$what: the zap ends") { zapErrors.isNotEmpty() || zapSuccess.replayCache.isNotEmpty() }
        assertEquals(what, listOf(error), zapErrors)
        assertTrue("$what: the message shown is this one", zapFailures.value.all { it.kind == ZapFailure.Kind.REFUSED && it.kind.text == null })
        assertEquals("$what: requests, payments, done", listOf(requests, 0, 0), listOf(zapRequests.size, payments.size, zapSuccess.replayCache.size))
    }

    /** The one zap request that was sent, once the zap is reported as done. */
    private suspend fun Phone.zapped(what: String): NostrEvent {
        waitFor("$what: the zap is done, errors: ${zapErrors}") { zapSuccess.replayCache == listOf(authorHex) }
        return zapRequests.single()
    }

    private fun assertPrivate(what: String, phone: Phone, zap: NostrEvent) {
        assertEquals(what, listOf("wss://$inboxHost"), zap.tags.first { it[0] == "relays" }.drop(1))
        assertEquals(what, listOf("e", messageId), zap.tags.first { it[0] == "e" })
        assertTrue(what, zap.tags.any { it[0] == "anon" && it.size == 2 })
        assertFalse("$what: it doesn't say who sent it", zap.toJson().contains(phone.signer.pubkeyHex))
    }

    private fun assertDoesNotNameTheMessage(what: String, zap: NostrEvent) {
        assertFalse(what, zap.toJson().contains(messageId.take(8)))
        assertTrue(what, zap.tags.none { it[0] == "e" || it[0] == "a" })
        assertTrue(what, zap.tags.any { it == listOf("p", authorHex) })
    }

    @Test fun `a zap in a chat is private, for their message and for ours`() = runBlocking {
        for (from in listOf("theirs", "ours")) {
            relays.asked.clear()
            val phone = Phone()
            phone.chat(if (from == "theirs") authorHex else phone.signer.pubkeyHex)
            phone.connected()
            assertTrue(from, phone.actions.knowsPrivateZapsWork(authorHex, messageId))
            assertEquals("$from: with the message's own time", now, phone.dms.zapTarget(messageId)?.created_at)
            phone.zapMessage(isPrivate = true, message = "made-up thanks")
            assertPrivate(from, phone, phone.zapped(from))
            waitFor("$from: the inbox is asked for the receipt") { relays.asked.any { it.first == inboxHost && it.second.contains(messageId) } }
            assertEquals(from, emptyList<String>(), messageTraces())
        }
    }

    @Test fun `their inbox is looked for before a zap in a chat is sent`() = runBlocking {
        relays.events += "*" to inboxList
        val phone = Phone(knowsInbox = false)
        phone.chat()
        phone.connected()
        assertFalse(phone.actions.knowsPrivateZapsWork(authorHex, messageId))
        phone.zapMessage(isPrivate = true)
        assertPrivate("found", phone, phone.zapped("found"))
        assertEquals(emptyList<String>(), messageTraces())
    }

    @Test fun `a zap in a chat that can't be private doesn't name the message`() = runBlocking {
        val cases = mapOf<String, () -> Phone>(
            "they have no inbox" to { Phone(knowsInbox = false) },
            "we have no inbox" to { Phone(dmRelays = false, knowsInbox = true) },
            "the key is in another app" to { Phone(keyIsHere = false) },
        )
        for ((case, start) in cases) {
            val phone = start()
            phone.chat()
            phone.connected()
            assertFalse(case, phone.actions.canZapPrivately(authorHex, messageId))
            phone.zapMessage(isPrivate = false)
            val zap = phone.zapped(case)
            assertDoesNotNameTheMessage(case, zap)
            assertEquals("$case: an ordinary public zap", phone.signer.pubkeyHex, zap.pubkey)
            assertEquals(case, emptyList<String>(), messageTraces())

            // The dialog showed a private one, and by now it can't be.
            val shownPrivate = start()
            shownPrivate.chat()
            shownPrivate.zapMessage(isPrivate = true)
            shownPrivate.assertNothingPaid(case, cantBePrivate)
            assertEquals(case, emptyList<String>(), messageTraces())
            phone.pool.updateDmRelays(emptyList())
        }
    }

    @Test fun `a zap the dialog showed as public or anonymous is that, and doesn't name the message`() = runBlocking {
        for (isAnonymous in listOf(false, true)) {
            val what = if (isAnonymous) "anonymous" else "public"
            val phone = Phone()
            phone.chat()
            phone.connected()
            assertTrue("$what: a private one would work", phone.actions.canZapPrivately(authorHex, messageId))
            phone.zapMessage(isPrivate = false, isAnonymous = isAnonymous)
            val zap = phone.zapped(what)
            assertDoesNotNameTheMessage(what, zap)
            assertEquals(what, !isAnonymous, zap.toJson().contains(phone.signer.pubkeyHex))
        }
        assertEquals(emptyList<String>(), messageTraces())
    }

    @Test fun `a message that is gone gets no private zap, and no public one instead`() = runBlocking {
        val shownPrivate = Phone()
        shownPrivate.connected()
        assertFalse("the dialog of a message that isn't here has the menu", shownPrivate.actions.knowsPrivateZapsWork(authorHex, messageId))
        assertFalse(shownPrivate.actions.canZapPrivately(authorHex, messageId))
        shownPrivate.zapMessage(isPrivate = true)
        shownPrivate.assertNothingPaid("shown as private", cantBePrivate)

        val shownPublic = Phone()
        shownPublic.connected()
        shownPublic.zapMessage(isPrivate = false)
        assertDoesNotNameTheMessage("shown as public", shownPublic.zapped("shown as public"))
        assertEquals(emptyList<String>(), messageTraces())
    }

    @Test fun `a zap stops when the member switches accounts before it is paid`() = runBlocking {
        relays.events += "*" to inboxList
        // When the switch is noticed, and how many requests had reached the Lightning address server by then.
        val moments = listOf<Triple<String, (Phone) -> Boolean, Int>>(
            Triple("while their inbox is looked for", { _ -> relays.asked.any { it.second.contains("zap_dm_relay") } }, 0),
            Triple("while their address is looked up", { it.addressLookups.isNotEmpty() }, 0),
            Triple("while the invoice is made", { it.zapRequests.isNotEmpty() }, 1),
        )
        for ((moment, reached, requests) in moments) for (isPrivate in listOf(true, false)) {
            val lookup = moment.contains("inbox")
            if (lookup && !isPrivate) continue // a public one doesn't look for it
            val what = "$moment, private: $isPrivate"
            relays.asked.clear()
            val phone = Phone(knowsInbox = !lookup)
            phone.chat()
            phone.pool.updateDmRelays(listOf("wss://$inboxHost"))
            phone.connected()
            phone.switched = { reached(phone) }
            phone.zapMessage(isPrivate)
            phone.assertNothingPaid(what, "You switched accounts before this zap was sent. Nothing was paid.", requests)
            if (lookup) {
                delay(300)
                assertTrue("$what: the new account's inbox isn't asked about it", relays.asked.none { it.second.contains(messageId) })
            }
        }
    }

    @Test fun `a zap on a post, instead of an invoice or as a vote is paid by the account that tapped`() = runBlocking {
        val post = publicPost()
        val ways = mapOf<String, suspend Phone.() -> Unit>(
            "post" to { actions.sendZap(post, 21_000) },
            // Its card shows the error itself.
            "instead of an invoice" to { actions.sendZapAndReport(post, 21_000).onFailure { cardErrors += it.message.orEmpty() } },
            "vote" to { actions.sendZapPollVote(post, 0, 21_000) },
        )
        val switchedError = "You switched accounts before this zap was sent. Nothing was paid."
        for ((way, zap) in ways) {
            val same = Phone()
            same.connected()
            same.zap()
            waitFor("$way, same account: done, errors: ${same.zapErrors}") { same.zapSuccess.replayCache == listOf(post.id) }
            assertEquals("$way, same account", listOf(1, 1), listOf(same.zapRequests.size, same.payments.size))

            val profile = Phone(knowsAuthor = false)
            profile.connected()
            // Requests arrive in order: once this one has, so has every one from the zaps before.
            relays.pool.sendToReadRelays(ClientMessage.req("after-$way", Filter(kinds = listOf(9735), limit = 1)))
            waitFor("$way: the requests so far arrive") { relays.asked.any { it.second.contains("after-$way") } }
            relays.asked.clear()
            // Undispatched: the zap has started, and waits for the profile, before the switch.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { profile.zap() }
            profile.switched = { true }
            profile.profiles.updateFromEvent(authorProfile)
            profile.assertNothingPaid("$way, while the profile is looked for", switchedError)
            delay(200)
            assertTrue("$way: no receipt is asked for", relays.asked.none { it.second.contains(post.id) })

            val address = Phone()
            address.connected()
            address.switched = { address.addressLookups.isNotEmpty() }
            address.zap()
            address.assertNothingPaid("$way, while the address is looked up", switchedError)

            val invoice = Phone()
            invoice.connected()
            invoice.switched = { invoice.zapRequests.isNotEmpty() }
            invoice.zap()
            invoice.assertNothingPaid("$way, while the invoice is made", switchedError, requests = 1)
        }
    }

    @Test fun `the dialog keeps what the member picked when private zaps turn out to work`() {
        fun shown(picked: ZapPrivacy?, forced: Boolean = false, preferred: Boolean = false) =
            ZapPrivacy.of(picked, forced, preferred) to ZapPrivacy.showsMenu(picked, forced, preferred)
        assertEquals(ZapPrivacy.PUBLIC to true, shown(null))
        assertEquals("nothing picked", ZapPrivacy.PRIVATE to false, shown(null, preferred = true))
        for (picked in ZapPrivacy.entries) {
            assertEquals(picked to true, shown(picked))
            assertEquals("the menu and the choice stay", picked to true, shown(picked, preferred = true))
            assertEquals("a private reply has no choice", ZapPrivacy.PRIVATE to false, shown(picked, forced = true))
        }
    }

    @Test fun `a zap that fails doesn't name the private message or reply`() = runBlocking {
        val phone = Phone()
        phone.paymentFails = true
        phone.chat()
        val reply = onThePhone(phone).getValue("with the mark")
        phone.hold("with the mark", reply)
        phone.connected()

        phone.zapMessage(isPrivate = true)
        waitFor("the message's zap fails") { phone.zapErrors.size == 1 }
        phone.actions.sendZap(reply, 21_000)
        waitFor("the reply's zap fails") { phone.zapErrors.size == 2 }
        // Both requests have ended by then.
        waitFor("the public relay hears of the ends") { relays.closed.count { it.first == publicHost && it.second.startsWith("zap-rcpt-dm-") } >= 2 }

        assertEquals(emptyList<String>(), messageTraces())
        assertEquals(emptyList<Pair<String, String>>(), relays.closed.filter { it.first != inboxHost && it.second.contains(reply.id.take(8)) })
        assertEquals("both were private", listOf(2, 0), listOf(phone.zapRequests.size, phone.zapSuccess.replayCache.size))
    }

    @Test fun `a private zap that may have been paid still waits in the inbox, and nobody else hears of it`() = runBlocking {
        val phone = Phone()
        phone.paymentFails = true
        phone.paymentError = NwcRpcError("INTERNAL", "something broke")
        phone.chat()
        val reply = onThePhone(phone).getValue("with the mark")
        phone.hold("with the mark", reply)
        phone.connected()

        phone.zapMessage(isPrivate = true)
        waitFor("the message's zap ends") { phone.zapFailures.value.size == 1 }
        phone.actions.sendZap(reply, 21_000)
        waitFor("the reply's zap ends") { phone.zapFailures.value.size == 2 }
        delay(300)
        assertTrue("never told as failed", phone.zapFailures.value.all { it.kind == ZapFailure.Kind.MAY_HAVE_BEEN_PAID })
        for (id in listOf(messageId, reply.id)) assertTrue("the inbox is asked", relays.asked.any { it.first == inboxHost && it.second.contains(id) })
        assertEquals("no receipt request is ended", emptyList<Pair<String, String>>(), relays.closed.filter { it.second.startsWith("zap-rcpt-") })
        assertEquals(emptyList<String>(), messageTraces())
        assertEquals(emptyList<Pair<String, String>>(), relays.asked.filter { it.first != inboxHost && it.second.contains(reply.id.take(12)) })
    }

    @Test fun `a private zap on a public post that wasn't paid stops waiting for its receipt in both places`() = runBlocking {
        val phone = Phone()
        phone.paymentFails = true
        phone.connected()
        val post = publicPost()
        phone.actions.sendZap(post, 21_000, isPrivate = true)
        waitFor("the zap fails") { phone.zapFailures.value.size == 1 }
        assertTrue(phone.zapFailures.value.single().kind != ZapFailure.Kind.MAY_HAVE_BEEN_PAID)
        // Well before both end by themselves, after 30 seconds.
        withTimeout(5_000) {
            for (request in listOf("zap-rcpt-${post.id.take(12)}", "zap-rcpt-dm-")) {
                while (relays.closed.none { it.first == inboxHost && it.second.startsWith(request) }) delay(20)
            }
        }
    }

    @Test fun `opening a chat asks nobody but our inbox about its messages`() = runBlocking {
        val phone = Phone()
        val message = phone.chat()
        phone.connected()
        phone.pool.askForDmZapReceipts(listOf(message, message.copy(id = "old", rumorId = "")), openMs = 300)
        waitFor("the inbox is asked") { relays.asked.any { it.first == inboxHost && it.second.contains(messageId) } }
        waitFor("the public relay hears of the end") { relays.closed.any { it.first == publicHost && it.second.startsWith("zap-rcpt-dm-") } }
        assertEquals(emptyList<String>(), messageTraces())
        assertTrue("nor who it is with", relays.closed.none { it.second.contains(authorHex.take(8)) || it.second.contains(phone.signer.pubkeyHex.take(8)) })
    }

    @Test fun `without an inbox, opening a chat asks nobody`() = runBlocking {
        val phone = Phone(dmRelays = false)
        val message = phone.chat()
        phone.connected()
        phone.pool.askForDmZapReceipts(listOf(message), openMs = 50)
        delay(300)
        assertTrue(relays.asked.none { it.second.contains(messageId) })
    }

    @Test fun `the receipt of our own private zap in a chat is known as ours`() = runBlocking {
        val phone = Phone()
        phone.chat()
        phone.connected()
        phone.zapMessage(isPrivate = true, message = "made-up thanks")
        val zap = phone.zapped("ours")
        val service = Keys.generate()
        val receipt = NostrEvent.create(
            service.privkey, service.pubkey, 9735, "",
            listOf(listOf("p", authorHex), listOf("e", messageId), listOf("description", zap.toJson())), now + 2,
        )
        assertEquals(phone.signer.pubkeyHex to "made-up thanks", phone.events.resolveZapSender(receipt, phone.dms.zapTarget(messageId)))
        assertFalse("not without the message", phone.events.resolveZapSender(receipt).first == phone.signer.pubkeyHex)
    }

    /** The two dialogs need a phone. Pinned here: both send what the dialog showed with [SocialActionManager.sendDmZap], prefer a private zap when it can be one, and show why a zap wasn't sent. */
    @Test fun `both places that zap a chat message use the private way`() {
        val main = listOf("src/main/kotlin/cooking/zap/app", "app/src/main/kotlin/cooking/zap/app").map(::File).first { it.isDirectory }
        for ((file, name) in listOf("ui/screen/DmConversationScreen.kt" to "zapsPrivately", "Navigation.kt" to "dmZapsPrivately")) {
            val text = File(main, file).readText()
            assertEquals(file, 1, Regex("""\.sendDmZap\(target\.senderPubkey, target\.rumorId, amountMsats, message, isAnonymous, isPrivate\)""").findAll(text).count())
            assertTrue(file, text.contains("preferPrivate = $name,") && text.contains("canPrivateZap = $name,"))
        }
        // ZapFailureTest: ZapFailureDialog shows them, over every screen.
        assertFalse("the chat doesn't show zap errors a second time", Regex("zapErrors?\\b|zapFailures|zap_failed").containsMatchIn(File(main, "ui/screen/DmConversationScreen.kt").readText()))
        val router = File(main, "viewmodel/EventRouter.kt").readText()
        assertTrue("receipts in chats", router.contains("eventRepo.resolveZapSender(event, eTagId?.let(dmRepo::zapTarget))"))
        val chat = File(main, "viewmodel/DmConversationViewModel.kt").readText()
        assertTrue("the chat asks this way", chat.contains("relayPool.askForDmZapReceipts(_messages.value)"))
        assertEquals("and no other", 1, Regex("""9735""").findAll(chat.lines().filterNot { it.trim().startsWith("*") }.joinToString("\n")).count())
    }

    // ---- what counts as private ----------------------------------------------

    @Test fun `a saved reply is private without the mark, by itself and by its id`() {
        val reply = privateReply("b".repeat(64)).savedAndReadAgain()
        val reaction = NostrEvent.createUnsigned(authorHex, 7, "+", listOf(listOf("e", reply.id)), now)
        val repo = EventRepository()
        assertTrue(repo.isPrivate(reply))
        assertTrue(repo.isPrivate(reaction))
        assertTrue((null as EventRepository?).holdsPrivately(reply))
        assertFalse("not here yet", repo.isPrivate(reply.id))
        repo.seedFromObjectBox(listOf(reply))
        assertTrue(repo.isPrivate(reply.id))
        repo.clearAll()
        assertTrue("another account", repo.isPrivate(reply))
    }

    @Test fun `public posts, and unsigned things of other kinds, aren't private`() {
        val repo = EventRepository()
        val post = publicPost()
        repo.cacheEvent(post)
        assertFalse(repo.isPrivate(post))
        assertFalse(repo.isPrivate(post.id))
        // A zap in a room is aimed at a stand-in like this one.
        assertFalse(repo.isPrivate(NostrEvent.createUnsigned(authorHex, 9, "", emptyList(), now)))
    }

    /** The composer gets one of these for the post a draft answers, if the post isn't on the phone. */
    private fun standIn(id: String) = NostrEvent(id, authorHex, 0L, 1, emptyList(), "", "")

    @Test fun `a draft's answer is private only if the post it answers is`() {
        val repo = EventRepository()
        val post = publicPost()
        val reply = privateReply("b".repeat(64))
        repo.seedFromObjectBox(listOf(post, reply))
        assertFalse("a public post", repo.isPrivate(standIn(post.id)))
        assertTrue("a private reply", repo.isPrivate(standIn(reply.id)))
        assertFalse("not on this phone", repo.isPrivate(standIn("f".repeat(64))))
    }

    // ---- without a signature, from a relay --------------------------------------

    @Test fun `an unsigned copy from a relay is dropped, and the signed one still comes`() {
        val post = publicPost()
        val copies = EventCopies()
        assertEquals(EventCopies.Copy.BAD, copies.take(post.copy(sig = ""), "wss://relay.example.com", again = false))
        assertTrue(copies.take(post, "wss://relay.example.com", again = false).passOn)
    }

    @Test fun `an unsigned post inside a repost isn't kept`() {
        val post = publicPost()
        fun repostOf(event: NostrEvent) = NostrEvent.create(
            author.privkey, author.pubkey, 6, event.toJson(), listOf(listOf("e", event.id), listOf("p", event.pubkey)), now + 1,
        )
        val repo = EventRepository()
        repo.addEvent(repostOf(post.copy(sig = "")))
        assertNull(repo.getEvent(post.id))
        val other = EventRepository()
        other.addEvent(repostOf(post))
        assertNotNull(other.getEvent(post.id))
    }

    // ---- the composer ----------------------------------------------------------

    /**
     * The composer needs a phone, so its steps run on the emulator. Pinned here: publishing decides
     * by the post that is answered or quoted, before anything is signed, and not by the switch alone.
     */
    @Test fun `the composer asks again when it publishes`() {
        val main = listOf("src/main/kotlin/cooking/zap/app", "app/src/main/kotlin/cooking/zap/app").map(::File).first { it.isDirectory }
        val vm = File(main, "viewmodel/ComposeViewModel.kt").readText()
        val publish = vm.substring(vm.indexOf("private suspend fun publishNote("), vm.indexOf("private suspend fun scheduleViaApi("))
        val quote = publish.indexOf("if (quoteTo != null && eventRepo.holdsPrivately(quoteTo))")
        val answer = publish.indexOf("val answersPrivately = replyTo != null && (inputs.privateReply || eventRepo.holdsPrivately(replyTo))")
        val branch = publish.indexOf("if (replyTo != null && answersPrivately)")
        assertTrue("$quote $answer $branch", quote in 1 until answer && answer < branch)
        for (send in listOf("signer.signEvent(", "scheduleViaApi(", "powManager.submitNote(", "sendSignedNote(")) {
            assertTrue(send, publish.indexOf(send) > branch)
        }
        assertEquals("the switch alone decides nothing", 1, Regex("""inputs\.privateReply""").findAll(publish).count())
    }
}
