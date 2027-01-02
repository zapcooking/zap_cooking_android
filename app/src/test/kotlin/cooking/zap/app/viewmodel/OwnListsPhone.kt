package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.BlossomRepository
import cooking.zap.app.repo.BookmarkRepository
import cooking.zap.app.repo.BookmarkSetRepository
import cooking.zap.app.repo.CheckedDate
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.CustomEmojiRepository
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.GroupRepository
import cooking.zap.app.repo.InterestRepository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.ListRepository
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.OwnRecord
import cooking.zap.app.repo.PinRepository
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.repo.RecipeBookmarkRepository
import cooking.zap.app.repo.RelayListRepository
import cooking.zap.app.repo.RelaySetRepository
import cooking.zap.app.repo.UnsentGroceryStore
import cooking.zap.app.repo.WaitingLists
import cooking.zap.app.repo.WalletProvider
import cooking.zap.app.repo.oldRooms
import cooking.zap.app.repo.ownRecords
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** What a phone keeps while the app is closed. */
internal class PhoneStorage {
    private val files = ConcurrentHashMap<String, FakeSharedPreferences>()
    fun file(name: String) = files.getOrPut(name) { FakeSharedPreferences() }

    /** Where the app keeps files that aren't preferences. */
    val filesDir: File by lazy { kotlin.io.path.createTempDirectory("phone-files").toFile().also { it.deleteOnExit() } }

    /** The encrypted file of what waits to be sent, by account. */
    val waiting = ConcurrentHashMap<String, String>()
    /** The phone can't write that file. */
    @Volatile var isFull = false
    /** How long reading that file takes. */
    @Volatile var readMs = 0L
    /** And writing it. */
    @Volatile var writeMs = 0L
    val waitingStore = object : UnsentGroceryStore {
        override fun read(author: String): String? {
            Thread.sleep(readMs)
            return waiting[author]
        }
        override fun write(author: String, text: String?) {
            check(!isFull) { "full" }
            Thread.sleep(writeMs)
            if (text == null) waiting.remove(author) else waiting[author] = text
        }
    }

    /** Names of the files that were written, as Android has them. */
    fun saved(): List<String> = files.filterValues { it.values.isNotEmpty() }.keys.map { "$it.xml" }

    /** Another account was used on this phone. It may be removed since: this file stays. */
    fun usedBy(pubkey: String) = apply { file("wisp_prefs_$pubkey").values["onboarding_done"] = true }

    /**
     * As versions 1.10.0 and 1.10.1 would have saved the same things: checked, with their own marks.
     */
    fun asBeforeRepair() {
        for ((name, file) in files) {
            for (key in file.values.keys.filter { it.endsWith("_checked_2") || it == "unpublished_compared_2" }) {
                file.values[key.removeSuffix("_2")] = file.values.remove(key)
            }
            file.values.keys.removeAll { it.endsWith("_since_2") || it == "unpublished_guessed" || it == "rooms_to_compare" }
            if (name.startsWith("wisp_set_aside")) file.values.clear()
        }
    }

    /** As a version of the app that didn't check signatures would have saved the same things. */
    fun asEarlierVersion() {
        asBeforeRepair()
        for ((name, file) in files) file.values.keys.removeAll { key ->
            key.endsWith("_checked") || key.startsWith("ok_") || key.startsWith("p_ok_") ||
                key.startsWith("unpublished_") || key.startsWith("before_check_") || key.startsWith("signed_") ||
                // Relay lists and media servers had no date.
                (name.startsWith("wisp_prefs_") && key.endsWith("_updated"))
        }
    }

    /** As a version that checked signatures, but didn't keep the signed list itself, would have saved them. */
    fun asBeforeSignedLists() {
        for (file in files.values) file.values.keys.removeAll { it.startsWith("signed_") }
    }
}

/**
 * What the app sent in the case that's running. An event goes to several relays, and a test goes on
 * when the first one has it, so copies can still arrive after the next case has started. Only those
 * are left out. An event of an account that no case used still counts.
 */
internal class SentLists(private val relays: FakeRelays) {
    private val accounts = HashSet<String>()
    private val ids = HashSet<String>()

    fun of(kind: Int): List<NostrEvent> = relays.published.map { it.second }
        .filter { it.kind == kind && it.id !in ids && it.pubkey !in accounts }.distinctBy { it.id }

    /** The case before is over, and so are its [phones]. Their accounts aren't used again. */
    fun nextCase(phones: List<OwnListsPhone>) {
        accounts += phones.map { it.pubkey }
        ids += relays.published.map { it.second.id }
        relays.published.clear()
    }
}

/** One kind of list: its entries' tag, and what the app shows. */
internal class ListCase(val kind: Int, val tag: String, val name: String = "", val value: (Int) -> String, val shown: OwnListsPhone.() -> Set<String>) {
    fun tags(vararg n: Int) = (if (name.isEmpty()) emptyList() else listOf(listOf("d", name))) +
        (if (kind == RecipeBookmarkRepository.LIST_KIND) listOf(listOf("title", "Saved"), listOf("t", "nostrcooking")) else emptyList()) +
        n.map { listOf(tag, value(it)) }
    fun values(vararg n: Int) = n.map(value).toSet()
    override fun toString() = "kind $kind"
}

private fun id(n: Int) = n.toString().padStart(64, '0')
private fun relayUrl(n: Int) = "wss://r$n.example.com"

internal val LIST_CASES = listOf(
    ListCase(3, "p", value = ::id) { contacts.getFollowList().map { it.pubkey }.toSet() },
    ListCase(10001, "e", value = ::id) { pins.getPinnedIds() },
    ListCase(10003, "e", value = ::id) { bookmarks.getBookmarkedIds() },
    ListCase(10002, "r", value = ::relayUrl) { relayLists.getWriteRelays(pubkey).orEmpty().toSet() },
    ListCase(10006, "relay", value = ::relayUrl) { keys.getBlockedRelays().toSet() },
    ListCase(10007, "relay", value = ::relayUrl) { keys.getSearchRelays().toSet() },
    ListCase(10050, "relay", value = ::relayUrl) { keys.getDmRelays().toSet() },
    ListCase(10012, "relay", value = ::relayUrl) { relaySets.favoriteRelays.value.toSet() },
    ListCase(30000, "p", "friends", ::id) { lists.getList(pubkey, "friends")?.members.orEmpty() },
    ListCase(30002, "relay", "mine", ::relayUrl) { relaySets.getSet(pubkey, "mine")?.relays.orEmpty() },
    ListCase(30003, "e", "later", ::id) { bookmarkSets.getSet(pubkey, "later")?.eventIds.orEmpty() },
    ListCase(30015, "t", "food", { "topic$it" }) { interests.getSet("food")?.hashtags.orEmpty() },
    ListCase(30001, "a", RecipeBookmarkRepository.DEFAULT_LIST_DTAG, { "30023:${"c".repeat(64)}:dish$it" }) {
        recipes.bookmarkedCoordinates.value
    },
)

/** An object as Android would make it, without running its constructor, which needs a phone. */
@Suppress("UNCHECKED_CAST")
internal fun <T : Any> withoutConstructor(type: Class<T>, vararg fields: Pair<String, Any?>): T {
    val unsafeType = Class.forName("sun.misc.Unsafe")
    val unsafe = unsafeType.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    val made = unsafeType.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
    for ((name, value) in fields) type.getDeclaredField(name).apply { isAccessible = true }.set(made, value)
    return made
}

/**
 * The app after a start, as far as the member's own lists go: the real pool, event router,
 * repositories, [OwnLists] and the actions that sign. Make another one with the same [storage]
 * to start the app again.
 */
internal class OwnListsPhone(
    val relays: FakeRelays,
    val me: LocalSigner,
    val storage: PhoneStorage = PhoneStorage(),
    dir: File,
) : AutoCloseable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val pool get() = relays.pool
    val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = storage.file(name)
        override fun getFilesDir() = dir
        override fun getApplicationContext(): android.content.Context = this
    }
    val pubkey = me.pubkeyHex
    /** Who is signed in. Null while another account is. */
    @Volatile var signedIn: String? = pubkey
    /** Signs and unlocks for the member. */
    @Volatile var signer: NostrSigner = me

    val keys: KeyRepository = run {
        storage.file("keys").values["pubkey"] = pubkey
        KeyRepository(storage.file("keys"), storage::saved) { storage.file(it) }
    }
    val profiles = ProfileRepository(app).also { it.isOwn = { p -> p == pubkey } }
    val mutes = MuteRepository(app, pubkey)
    val events = EventRepository(profiles, mutes).also {
        it.currentUserPubkey = pubkey
        it.deletedEventsRepo = DeletedEventsRepository(app, pubkey)
    }
    val contacts = ContactRepository(app, pubkey)
    val pins = PinRepository(app, pubkey)
    val bookmarks = BookmarkRepository(app, pubkey)
    val lists = ListRepository(app, pubkey).also { it.setOwner(pubkey) }
    val bookmarkSets = BookmarkSetRepository(app, pubkey).also { it.setOwner(pubkey) }
    val relaySets = RelaySetRepository(app, pubkey).also { it.setOwner(pubkey) }
    val interests = InterestRepository(app, pubkey, events.deletedEventsRepo)
    val emoji = CustomEmojiRepository(app, pubkey)
    val groups = GroupRepository(app, pubkey)
    val relayLists = RelayListRepository(app).also { it.isOwn = { p -> p == pubkey } }
    val outbox = OutboxRouter(pool, relayLists)

    /** Its constructor opens the phone's encrypted key storage. */
    val blossom: BlossomRepository = run {
        val file = storage.file("wisp_prefs_$pubkey")
        val servers = MutableStateFlow(file.getString("blossom_servers", null)?.let { Json.decodeFromString<List<String>>(it) }.orEmpty())
        withoutConstructor(
            BlossomRepository::class.java,
            "prefs" to file, "json" to Json { ignoreUnknownKeys = true },
            "aside" to storage.file("wisp_set_aside_$pubkey"),
            "date" to CheckedDate({ file }, "blossom_servers_updated", listOf("blossom_servers")) { storage.file("wisp_set_aside_$pubkey") },
            "_servers" to servers, "servers" to servers,
        )
    }

    private val timeouts = OwnRecordReader.Timeouts(connectMs = 800, silentMs = 800, slowGraceMs = 300, downGraceMs = 100)

    val recipes: RecipeBookmarkRepository = RecipeBookmarkRepository(
        relayPool = pool, outboxRouter = outbox, eventRepo = events, subManager = SubscriptionManager(pool), scope = scope,
        userPubkeyProvider = { signedIn }, signerProvider = { signer }, ownLists = { own },
    )

    /** Runs when the app looks up the date of its saved follows: just before it asks relays about a change, and just before it sends one. */
    @Volatile var onFollowsDate: () -> Unit = {}

    /** Whether the app also handles every event by itself, apart from who asked for it. That looks up the date too. */
    @Volatile var handlesEvents = true

    val records: Map<Int, OwnRecord> = ownRecords(
        events, contacts, mutes, pins, bookmarks, blossom, keys, relayLists, relaySets, lists, bookmarkSets,
        interests, emoji, recipes, pool,
        getUserPubkey = { signedIn }, getSigner = { signer },
        useInboxList = { event, certain -> router.useInboxList(event, certain) },
    ).mapValues { (kind, r) ->
        if (kind != 3) r else OwnRecord(
            savedAt = { onFollowsDate(); r.savedAt(it) },
            r.isChecked, r.unchecked, r.use, r.confirmNone, r.signed, r.isMixed, r.isOld, r.setAside, r.beforeReplacingOld, r.forgetCheck, r.remove,
        )
    }

    val waiting = WaitingLists(storage.waitingStore)

    val own: OwnLists by lazy {
        OwnLists(
            pool, outbox, { emptyList() }, { signedIn }, records,
            mayBeAnothers = keys::mayBeAnothers, asideFile = keys::setAsideFile, oldRooms = oldRooms(groups, keys),
            onSigned = { events.cacheEvent(it) }, readTimeouts = timeouts, askOnceMs = 1_500,
            waiting = waiting, onDropped = { events.removeEvent(it) }, againMs = listOf(4_000, 30_000),
        )
    }

    /** How often the member was told that a change still waits. */
    val toldStillWaits = java.util.concurrent.atomic.AtomicInteger()

    /** What the member was told. */
    val messages = CopyOnWriteArrayList<String>()

    val router: EventRouter = withoutConstructor(
        EventRouter::class.java,
        "relayPool" to pool, "eventRepo" to events, "muteRepo" to mutes, "relayListRepo" to relayLists,
        "listRepo" to lists, "bookmarkSetRepo" to bookmarkSets, "customEmojiRepo" to emoji,
        "interestRepo" to interests, "groupRepo" to groups, "relaySetRepo" to relaySets, "keyRepo" to keys, "ownLists" to own,
        "selfDataTimestamps" to ConcurrentHashMap<String, Long>(), "getUserPubkey" to { signedIn },
        "getFeedSubId" to { "feed" }, "getRelayFeedSubId" to { "relay-feed" },
        "getIsTrendingFeed" to { false }, "getIsHashtagFeed" to { false },
    )

    private val pendingFollow = MutableStateFlow<String?>(null)
    private val followChecked = MutableStateFlow(false)

    /** Zaps under way, and what went wrong with one. */
    private val zapping = MutableStateFlow<Set<String>>(emptySet())
    private val zapFailures = MutableStateFlow<List<ZapFailure>>(emptyList())
    private val zapsSent = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val sentZaps = CopyOnWriteArrayList<String>()

    /** What the member is told about zaps. Nobody closes these messages, so they all stay. */
    val zapMessages: List<String> get() = zapFailures.value.map { it.message }
    val deletedOnPhone = MutableSharedFlow<Unit>(replay = 8)

    /** No wallet is set up. */
    private val noWallet = java.lang.reflect.Proxy.newProxyInstance(
        WalletProvider::class.java.classLoader, arrayOf(WalletProvider::class.java),
    ) { _, method, _ -> if (method.name == "hasConnection") false else error("not used here: ${method.name}") } as WalletProvider

    /** Follows, blocks, pins and zaps up to the payment, with the parts of the screens' model they use. */
    val actions: SocialActionManager = withoutConstructor(
        SocialActionManager::class.java,
        "relayPool" to pool, "eventRepo" to events, "contactRepo" to contacts, "muteRepo" to mutes, "pinRepo" to pins,
        "ownLists" to own, "scope" to scope, "getSigner" to { me as NostrSigner }, "getUserPubkey" to { signedIn },
        "_pendingFirstFollow" to pendingFollow, "pendingFirstFollow" to pendingFollow,
        "_firstFollowCheckDone" to followChecked, "firstFollowCheckDone" to followChecked,
        "_zapInProgress" to zapping, "zapInProgress" to zapping, "_zapFailures" to zapFailures, "zapFailures" to zapFailures,
        "_zapSuccess" to zapsSent, "zapSuccess" to zapsSent,
        "getWalletProvider" to { noWallet }, "deletedEventsRepo" to events.deletedEventsRepo,
        "_deletedOnPhone" to deletedOnPhone, "deletedOnPhone" to deletedOnPhone,
        "metadataFetcher" to MetadataFetcher(pool, outbox, SubscriptionManager(pool), profiles, events, scope, Dispatchers.Default),
    )

    /** Changes to people lists and bookmark sets, as from the lists screens. */
    val crud: ListCrudManager = withoutConstructor(
        ListCrudManager::class.java,
        "relayPool" to pool, "eventRepo" to events, "listRepo" to lists, "bookmarkSetRepo" to bookmarkSets, "bookmarkRepo" to bookmarks,
        "interestRepo" to interests, "ownLists" to own, "scope" to scope, "getSigner" to { signer }, "getUserPubkey" to { signedIn },
        "subManager" to SubscriptionManager(pool), "processingContext" to Dispatchers.Default,
        "metadataFetcher" to MetadataFetcher(pool, outbox, SubscriptionManager(pool), profiles, events, scope, Dispatchers.Default),
    )

    init {
        pool.clearSeenEvents() // the pool of an app that just started has seen nothing
        pool.updateBlockedUrls(keys.getBlockedRelays()) // as StartupCoordinator does
        // The same two listeners as StartupCoordinator. What the router does after the list is
        // saved needs parts that aren't here, so that may fail.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pool.relayEvents.collect { (event, url, sub) -> if (handlesEvents) runCatching { router.processRelayEvent(event, url, sub) } }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { pool.invalidEvents.collect { events.removeBadCopy(it) } }
        own.watch(scope)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { own.messages.collect { messages += it } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { own.stillWaits.collect { toldStillWaits.incrementAndGet() } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { zapsSent.collect { sentZaps += it } }
    }

    /** One relay is asked for these kinds, as at a start, and everything it sends is handled. */
    suspend fun ask(vararg kinds: Int, from: String = "wss://relay.example.com") = ask("self-data-${asks++}", kinds, from)

    /** The same for events of other people. */
    suspend fun askForEvents(vararg kinds: Int) = ask("self-notes", kinds, "wss://relay.example.com")

    private suspend fun ask(sub: String, kinds: IntArray, from: String) {
        val done = scope.async(start = CoroutineStart.UNDISPATCHED) { pool.eoseSignals.first { it == sub } }
        check(pool.sendToRelayOrEphemeral(from, ClientMessage.req(sub, Filter(kinds = kinds.toList()))))
        withTimeout(10_000) { done.await() }
        kotlinx.coroutines.delay(400) // events are handled apart from this signal
    }
    private var asks = 0

    override fun close() = scope.cancel()
}
