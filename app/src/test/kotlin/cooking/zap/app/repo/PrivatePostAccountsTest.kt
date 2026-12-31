package cooking.zap.app.repo

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.viewmodel.EventRouter
import cooking.zap.app.viewmodel.FakeSharedPreferences
import cooking.zap.app.viewmodel.withoutConstructor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Two accounts on one phone share the saved posts. A private reply is shown only to the ones that
 * sent or received it, and stays private to all. All accounts and words are made up.
 */
class PrivatePostAccountsTest {
    private val files = HashMap<String, FakeSharedPreferences>()
    private val openFile: (String) -> SharedPreferences = { files.getOrPut(it) { FakeSharedPreferences() } }
    private val now = System.currentTimeMillis() / 1000 - 1000

    private val friend = Keys.generate()
    private val anna = Keys.generate()
    private val ben = Keys.generate()
    private val annaHex = anna.pubkey.toHex()
    private val benHex = ben.pubkey.toHex()

    /** [to] is named in the tags, and so may be others who never got it. */
    private fun privateReply(from: Keys.Keypair, kind: Int = 1, words: String = "made-up private words") = NostrEvent.createUnsigned(
        from.pubkey.toHex(), kind, words, listOf(listOf("e", "a".repeat(64), "", "root"), listOf("p", annaHex), listOf("p", benHex)), now,
    )

    private fun publicPost() = NostrEvent.create(friend.privkey, friend.pubkey, 1, "made-up public words", emptyList(), now)

    private fun accounts(open: String?) = PrivatePostAccounts(open, openFile)

    private fun repository(posts: PrivatePostAccounts, open: String) = EventRepository().also {
        it.privatePosts = posts
        it.currentUserPubkey = open
    }

    @Test fun `a private reply is shown to who sent it and who received it`() {
        val received = privateReply(friend)
        val sent = privateReply(anna)
        val reaction = privateReply(friend, kind = 7, words = "+")
        val posts = accounts(annaHex)
        assertTrue("sent", posts.mayShow(sent))
        assertFalse("nobody noted who received it", posts.mayShow(received))
        posts.add(received.id, annaHex)
        posts.add(reaction.id, annaHex)
        assertTrue(posts.mayShow(received) && posts.mayShow(reaction))

        posts.reload(benHex)
        for (event in listOf(sent, received, reaction)) assertFalse("another account", posts.mayShow(event))
        assertTrue("public", posts.mayShow(publicPost()))
        posts.reload(null)
        for (event in listOf(sent, received, reaction)) assertFalse("nobody is signed in", posts.mayShow(event))
        assertTrue(posts.mayShow(publicPost()))

        posts.reload(annaHex)
        for (event in listOf(sent, received, reaction)) assertTrue("back again", posts.mayShow(event))
        assertTrue("after a restart", accounts(annaHex).mayShow(received))
    }

    @Test fun `one that both accounts received is shown to both`() {
        val received = privateReply(friend)
        val posts = accounts(annaHex)
        posts.add(received.id, annaHex)
        posts.reload(benHex)
        posts.add(received.id, benHex)
        assertTrue(posts.mayShow(received))
        assertTrue(accounts(annaHex).mayShow(received))
    }

    @Test fun `one that was on its way at a switch goes to the account that had it`() {
        val received = privateReply(friend)
        val posts = accounts(benHex)
        posts.add(received.id, annaHex)
        assertFalse(posts.mayShow(received))
        assertTrue(accounts(annaHex).mayShow(received))
    }

    @Test fun `the inbox sends all of them at every start, and that writes nothing new`() {
        val received = privateReply(friend)
        accounts(annaHex).add(received.id, annaHex)
        val writes = files.values.sumOf { it.edits }
        accounts(annaHex).add(received.id, annaHex)
        assertEquals(writes, files.values.sumOf { it.edits })
    }

    /** A link can open the app a second time, beside the first. */
    @Test fun `two open copies of the app keep each other's entries`() {
        val received = List(3) { privateReply(friend, words = "made-up words $it") }
        val (first, second) = accounts(annaHex) to accounts(annaHex)
        first.add(received[0].id, annaHex)
        second.add(received[1].id, annaHex)
        first.add(received[2].id, annaHex)
        val restarted = accounts(annaHex)
        for (event in received) assertTrue(restarted.mayShow(event))
    }

    // ---- saved by an earlier version ---------------------------------------------

    private fun naming(vararg people: String, kind: Int = 1) = NostrEvent.createUnsigned(
        friend.pubkey.toHex(), kind, "made-up words ${files.size} ${people.size}", people.map { listOf("p", it) }, now,
    )

    @Test fun `at the update each older one goes to the account it was sent to`() {
        val toAnna = privateReply(friend) // names both accounts
        val reaction = privateReply(friend, kind = 7, words = "+")
        val toBen = naming(benHex)
        val twice = naming(benHex, benHex, kind = 7)
        val unclear = naming(annaHex, benHex)
        val nobody = naming()
        // Ben's is open, and Anna may even be logged out.
        val posts = accounts(benHex)
        posts.giveOlderOnce { listOf(toAnna to annaHex, reaction to annaHex, toBen to null, twice to null, unclear to null, nobody to null) }
        fun shown(accounts: PrivatePostAccounts) =
            listOf(toAnna, reaction, toBen, twice, unclear, nobody).map(accounts::mayShow)
        assertEquals("at once", listOf(false, false, true, true, false, false), shown(posts))
        assertEquals("after a restart", listOf(false, false, true, true, false, false), shown(accounts(benHex)))
        assertEquals(listOf(true, true, false, false, false, false), shown(accounts(annaHex)))
    }

    @Test fun `it happens only once`() {
        val later = privateReply(friend)
        accounts(benHex).giveOlderOnce { emptyList() }
        accounts(annaHex).giveOlderOnce { throw AssertionError("asked again") }
        assertFalse(accounts(annaHex).mayShow(later))
    }

    @Test fun `an interrupted run starts again, without what arrived since`() {
        val older = privateReply(friend)
        val asked = ArrayList<Long>()
        accounts(annaHex).giveOlderOnce { asked += it; throw IllegalStateException("made up") }
        assertFalse(accounts(annaHex).mayShow(older))
        Thread.sleep(1_100) // times are in seconds
        accounts(annaHex).giveOlderOnce { asked += it; listOf(older to annaHex) }
        assertEquals("the time of the first try", listOf(asked[0], asked[0]), asked)
        assertTrue(asked[0] > now)
        assertTrue(accounts(annaHex).mayShow(older))
    }

    @Test fun `saved posts of another account stay out, and stay private`() {
        val received = privateReply(friend)
        val sent = privateReply(anna)
        val post = publicPost()
        val posts = accounts(annaHex).apply { add(received.id, annaHex) }
        fun held(open: String) = repository(posts, open).run {
            seedFromObjectBox(listOf(received, sent, post))
            for (event in listOf(received, sent)) assertTrue("098: private to every account", isPrivate(event))
            listOf(received, sent, post).map { getEvent(it.id) != null }
        }
        assertEquals(listOf(true, true, true), held(annaHex))
        posts.reload(benHex)
        assertEquals(listOf(false, false, true), held(benHex))
    }

    @Test fun `one that is sent while the member switches doesn't show up in the other account`() {
        val reply = privateReply(anna)
        val reaction = NostrEvent.createUnsigned(annaHex, 7, "+", listOf(listOf("e", reply.id), listOf("p", annaHex)), now)
        val events = repository(accounts(benHex), benHex)
        events.markPrivate(reply.id, annaHex)
        events.cacheEvent(reply)
        events.markPrivate(reaction.id, annaHex)
        events.addEvent(reaction)
        assertNull(events.getEvent(reply.id))
        assertEquals("the reaction isn't counted", 0, events.getReactionCount(reply.id))
        assertTrue(events.isPrivate(reply.id) && events.isPrivate(reaction.id))
        // Where it belongs, it is.
        val own = repository(accounts(annaHex), annaHex)
        own.cacheEvent(reply)
        own.addEvent(reaction)
        assertNotNull(own.getEvent(reply.id))
        assertEquals(1, own.getReactionCount(reply.id))
    }

    /** A saved reply from before this version comes back for the account whose inbox has it. */
    @Test fun `the inbox brings an old one back, for its own account only`() = runBlocking {
        val app = object : Application() {
            override fun getSharedPreferences(name: String, mode: Int) = openFile(name)
            override fun getApplicationContext(): Context = this
        }
        val tags = listOf(listOf("e", "a".repeat(64), "", "root"), listOf("p", annaHex), listOf("p", benHex))
        val wrap = Nip17.createGiftWrap(
            friend.privkey, friend.pubkey, anna.pubkey, "made-up private words", tags, rumorKind = 1, createdAt = now,
        )
        val saved = privateReply(friend)

        for ((account, shown) in listOf(ben to false, anna to true)) {
            val open = account.pubkey.toHex()
            val posts = accounts(open)
            val events = repository(posts, open)
            events.seedFromObjectBox(listOf(saved))
            assertNull("an old one, at the start", events.getEvent(saved.id))
            val router: EventRouter = withoutConstructor(
                EventRouter::class.java,
                "eventRepo" to events, "dmRepo" to DmRepository(), "muteRepo" to MuteRepository(app, open),
                "keyRepo" to KeyRepository(FakeSharedPreferences()) { openFile("$open-$it") }.apply { saveKeypair(account) },
            )
            // What comes after it is shown needs parts that aren't here, so that may fail.
            runCatching { router.processRelayEvent(wrap, "wss://inbox.example.com", "dms") }
            assertEquals(shown, events.getEvent(saved.id) != null)
            assertEquals("after a restart", shown, accounts(open).mayShow(saved))
        }
    }

    /** The box needs a phone, see EventPersistenceTest. Pinned here: no read skips the check, and the app sets it up. */
    @Test fun `every read of saved posts asks whose they are`() {
        val main = listOf("src/main/kotlin/cooking/zap/app", "app/src/main/kotlin/cooking/zap/app").map(::File).first { it.isDirectory }
        val read = Regex("""\btoNostrEvent\(\)""")
        val uses = main.walkTopDown().filter { it.extension == "kt" }
            .flatMap { file -> file.readLines().filter { read.containsMatchIn(it) }.map { file.name to it.trim() } }.toList()
        assertEquals(
            listOf(
                "EventPersistence.kt" to "internal fun EventEntity.toNostrEvent(): NostrEvent? {",
                // These four show nothing. The first two find out, once, whose the older ones are.
                "EventPersistence.kt" to ").build().use { it.find() }.mapNotNull { it.toNostrEvent() }.filter(::hasOwnId).map { post ->",
                "EventPersistence.kt" to "post to answered?.let { id -> box.query(EventEntity_.eventId.equal(id)).build().use { it.findFirst() }?.toNostrEvent()?.takeIf(::hasOwnId)?.pubkey }",
                // Whether a saved copy is genuine, or makes way for one that is.
                "EventPersistence.kt" to "(!isChecked && isBad(row)) || row.toNostrEvent()?.let { isReplacedBy(it, new.getValue(it.id)) } == true",
                "EventPersistence.kt" to "private fun isBad(row: EventEntity) = row.toNostrEvent()?.let { !isSound(it) } == true",
                // `events()`, which every read that shows something goes through. It asks right after.
                "EventPersistence.kt" to "val sound = if (isChecked) mapNotNull { it.toNostrEvent() }",
                "EventPersistence.kt" to "else parallelStream().map<NostrEvent?> { row -> row.toNostrEvent()?.takeIf(::isSound) }",
            ),
            uses,
        )
        val box = File(main, "db/EventPersistence.kt").readText()
        assertTrue(box.substringAfter("List<EventEntity>.events()").substringBefore("\n    }\n").contains("return sound.filter { event ->\n            privatePosts?.mayShow(event) ?:"))
        assertTrue("older ones first", box.substringAfter("    init {\n").trimStart().startsWith("privatePosts?.giveOlderOnce(::privatePostsSavedBefore)"))
        val app = File(main, "viewmodel/FeedViewModel.kt").readText()
        assertTrue(app.contains("EventPersistence(pubkeyHex, privatePosts, ") && app.contains("it.privatePosts = privatePosts"))
        val start = File(main, "viewmodel/StartupCoordinator.kt").readText()
        val switch = start.substring(start.indexOf("fun reloadForNewAccount() {"))
        assertTrue(switch.indexOf("eventRepo.privatePosts?.reload(newPubkey)") in 1 until switch.indexOf("eventRepo.clearAll()"))
    }
}
