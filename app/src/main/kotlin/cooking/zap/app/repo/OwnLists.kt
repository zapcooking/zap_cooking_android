package cooking.zap.app.repo

import android.content.SharedPreferences
import android.util.Log
import cooking.zap.app.lazarus.LazarusEncryption
import cooking.zap.app.lazarus.getContentEncryption
import cooking.zap.app.nostr.Blossom
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip30
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SimpleGroupEntry
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.OwnRecordRelays
import cooking.zap.app.relay.OwnRecords
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/**
 * One kind of the signed-in member's own records, as this phone saves it. `name` is the d-tag
 * of a list they can have several of, and empty for the kinds with only one.
 */
class OwnRecord(
    /** Date of the saved copy: 0 when it isn't known, null when nothing is saved. */
    val savedAt: (name: String) -> Long?,
    /** The saved copy came from a checked event. */
    val isChecked: (name: String) -> Boolean,
    /** Saved copies that didn't, by name. */
    val unchecked: () -> List<String>,
    /** Save a checked event by this member. `certain`: see [CheckedDate.accepts]. */
    val use: suspend (event: NostrEvent, certain: Boolean) -> Unit,
    /** Relays confirmed there is none. What's saved stays, without a date. */
    val confirmNone: (name: String) -> Unit,
    /** For lists with private entries: the one to be replaced, as the member signed it. */
    val signed: suspend (name: String) -> SignedList? = { null },
    /** What's saved is from a version that didn't keep private entries apart. */
    val isMixed: (name: String) -> Boolean = { false },
    /**
     * What's saved is from a version before 1.10.2, and wasn't read again yet. Never so for
     * lists saved by their author.
     */
    val isOld: (name: String) -> Boolean = { false },
    /** Stop using that copy, and keep it apart. */
    val setAside: (name: String) -> SetAside = { SetAside.FAILED },
    /** Before the member's own list takes the place of such a copy. False when it has to wait. */
    val beforeReplacingOld: () -> Boolean = { true },
) {
    constructor(
        date: () -> CheckedDate,
        setAside: () -> SetAside,
        isOld: () -> Boolean = { date().isOld },
        signed: suspend (name: String) -> SignedList? = { null },
        isMixed: (name: String) -> Boolean = { false },
        confirmNone: () -> Unit = { date().confirmNone() },
        use: suspend (event: NostrEvent, certain: Boolean) -> Unit,
    ) : this(
        savedAt = { date().savedAt },
        isChecked = { date().isChecked },
        unchecked = { if (date().savedAt != null && !date().isChecked) listOf("") else emptyList() },
        use = use,
        confirmNone = { confirmNone() },
        signed = signed,
        isMixed = isMixed,
        isOld = { isOld() },
        setAside = { setAside() },
    )
}

/** Rooms a version before 1.10.2 saved, for [OwnLists.compareRooms]. */
interface OldRooms {
    /** Whether [author]'s saved rooms still have to be compared with their published list. */
    fun isWaiting(author: String): Boolean
    /** Stop using the rooms that aren't in [published] and are saved for another account too. */
    fun compare(author: String, published: List<SimpleGroupEntry>): SetAside
}

/**
 * The member's own profile, follows, blocks, bookmarks, relay lists and other lists: when a
 * saved copy may be used, and how a new version is signed.
 *
 * Each of these replaces the one before it, everywhere. So a new version is only built on a
 * copy that came from an event with their signature, and that is the newest their relays have.
 * Copies saved by app versions that didn't check are read again: at the first start
 * ([checkSaved]), and otherwise just before the first change. When relays can't say for
 * certain what the newest version is, nothing is signed, and the member is told.
 */
class OwnLists(
    private val relayPool: RelayPool,
    private val outboxRouter: OutboxRouter,
    userReadRelaysProvider: () -> List<String>,
    private val getUserPubkey: () -> String?,
    private val records: Map<Int, OwnRecord>,
    /** Whether what was saved for an account before 1.10.2 has to be confirmed by its relays. */
    private val mayBeAnothers: (author: String) -> Boolean,
    /** The account's [SetAsideFile], which also has what they still have to be told. */
    private val asideFile: (author: String) -> SharedPreferences,
    private val oldRooms: OldRooms?,
    /** Keep an event the member just signed. */
    private val onSigned: (NostrEvent) -> Unit = {},
    readTimeouts: OwnRecordReader.Timeouts = OwnRecordReader.Timeouts(),
    private val askOnceMs: Long = 6_000,
) {
    enum class Result {
        DONE,
        /** Relays didn't say for certain what the newest version is. */
        NOT_LOADED,
        /** The newest version has the last possible date, so no version can come after it. */
        CANT_REPLACE,
        /** Nothing to change, not signed, or another account is in use now. */
        STOPPED,
    }

    /**
     * The new version to sign. [saved] saves it here, when it needs more than [OwnRecord.use],
     * such as the private part, which a signer app would otherwise be asked to unlock again.
     */
    class Draft(
        val tags: List<List<String>>,
        val content: String = "",
        val saved: (suspend (NostrEvent) -> Unit)? = null,
    )

    private val reader = OwnRecordReader(relayPool, readTimeouts)
    private val relays =
        OwnRecordRelays(relayPool, outboxRouter, readTimeouts, setOf(RelayConfig.MEMBERS_RELAY), userReadRelaysProvider)

    /** One change at a time for each kind, so the second builds on the first. */
    private val locks = records.mapValues { Mutex() }

    /** What relays confirmed there is none of since the app started, as "author:kind:name". */
    private val none = ConcurrentHashMap.newKeySet<String>()
    /** Date of the member's newest deletion of a named list, with the same keys. */
    private val deletedAt = ConcurrentHashMap<String, Long>()

    /**
     * Date of the member's newest version whose private part couldn't be read, with the same keys.
     * The copy saved here is older, and a change built on it would replace what's in there.
     */
    private val unreadable = ConcurrentHashMap<String, Long>()

    private val newAccounts = ConcurrentHashMap.newKeySet<String>()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** Why a change wasn't saved, for the member. */
    val messages: SharedFlow<String> = _messages

    private val _setAsideNotice = MutableStateFlow<String?>(null)
    /** What was set aside, for the member. Stays until [setAsideNoticeSeen]. */
    val setAsideNotice: StateFlow<String?> = _setAsideNotice
    /** What [setAsideNotice] is about, as in the [SetAsideFile]. */
    private var noticeIsAbout: Set<String> = emptySet()

    private fun wasSetAside(author: String, kind: Int) {
        SetAsideFile.tellLater(asideFile(author), kind.toString())
    }

    /**
     * All lists in one message, so it's shown after a round of reading is over. The ones about a
     * part of a list come after it, one at a time, unless it already said the whole list was reset.
     */
    @Synchronized
    private fun showSetAside(author: String) {
        if (!isCurrent(author)) return
        val notTold = SetAsideFile.notTold(asideFile(author))
        val lists = setAsideMessage(notTold.mapNotNull(String::toIntOrNull))
        val parts = PARTS.filter { it.name in notTold && it.kind.toString() !in notTold }
        noticeIsAbout = if (lists != null) notTold - parts.map { it.name }.toSet() else setOfNotNull(parts.firstOrNull()?.name)
        _setAsideNotice.value = lists ?: parts.firstOrNull()?.message
    }

    @Synchronized
    fun setAsideNoticeSeen() {
        val seen = noticeIsAbout
        hideSetAsideNotice()
        val author = getUserPubkey() ?: return
        SetAsideFile.told(asideFile(author), seen)
        showSetAside(author)
    }

    /** Another account is about to be used. */
    @Synchronized
    fun hideSetAsideNotice() {
        noticeIsAbout = emptySet()
        _setAsideNotice.value = null
    }

    private fun key(author: String, kind: Int, name: String) = "$author:$kind:$name"

    private fun isCurrent(author: String) = getUserPubkey() == author

    /** Save an event a relay sent, if it's one of these and newer. Checked by the caller. */
    suspend fun take(event: NostrEvent) {
        if (isCurrent(event.pubkey) && event.kind in records) use(event, certain = false)
    }

    private suspend fun use(event: NostrEvent, certain: Boolean) {
        val record = records.getValue(event.kind)
        record.use(event, certain)
        if (event.kind !in WITH_PRIVATE_PART) return
        val name = if (event.kind == Nip51.KIND_MUTE_LIST) "" else nameOf(event)
        if ((record.savedAt(name) ?: 0L) < event.created_at) {
            unreadable.merge(key(event.pubkey, event.kind, name), event.created_at, ::maxOf)
        }
    }

    /**
     * A new account surely has none of these, so its first versions need no read.
     * @param isNew false once it may have been used elsewhere, which ends what was said before.
     */
    fun startedNew(author: String, isNew: Boolean = true) {
        if (isNew) newAccounts += author else newAccounts -= author
    }

    /**
     * [author] tries again, perhaps with the connection back. The pool leaves a relay it couldn't
     * reach alone for minutes, and a read counts that as no answer, so each gets another try:
     * the saved ones, which wait longer after each failure, and the others.
     */
    fun askAgain(author: String) {
        relayPool.connectNow()
        (OwnRecordRelays.BUILT_IN + relayPool.getWriteRelayUrls() + outboxRouter.knownWriteRelays(author).orEmpty())
            .forEach(relayPool::clearCooldown)
    }

    /** The member deleted a named list. What relays still have of it isn't used again. */
    fun deleted(event: NostrEvent, kind: Int, name: String) = deleted(event.pubkey, kind, name, event.created_at)

    fun deleted(author: String, kind: Int, name: String, at: Long) {
        deletedAt.merge(key(author, kind, name), at, ::maxOf)
    }

    /**
     * Make sure the saved copy is the newest version, or that there is none.
     * @param quiet the caller tells the member itself.
     */
    suspend fun learn(author: String, kind: Int, name: String = "", quiet: Boolean = false): Boolean =
        locks.getValue(kind).withLock { isReady(author, kind, name) || load(author, kind, name) }
            .also {
                showSetAside(author)
                if (!it && !quiet && isCurrent(author)) tell(kind, Result.NOT_LOADED)
            }

    private fun isReady(author: String, kind: Int, name: String): Boolean {
        if (!isCurrent(author)) return false
        val record = records.getValue(kind)
        if ((record.savedAt(name) ?: 0L) < (unreadable[key(author, kind, name)] ?: 0L)) return false
        if (record.savedAt(name) == null) return key(author, kind, name) in none || author in newAccounts
        return record.isChecked(name)
    }

    /**
     * Sign and publish a new version. [build] is called once the saved copy is known to be the
     * newest, and gets its changes from there. Null from it means there's nothing to change.
     * It gets the list that will be replaced, for the kinds with private entries.
     *
     * @param automatic the member didn't ask for it. Then a date far ahead is never signed.
     * @param quiet the caller tells the member itself.
     * @param alsoTo relays to send it to besides the member's own.
     */
    suspend fun edit(
        signer: NostrSigner,
        kind: Int,
        name: String = "",
        automatic: Boolean = false,
        quiet: Boolean = false,
        alsoTo: List<String> = emptyList(),
        build: suspend (SignedList?) -> Draft?,
    ): Result {
        val author = signer.pubkeyHex
        val result = locks.getValue(kind).withLock {
            if (!isCurrent(author)) return@withLock Result.STOPPED
            if (!isReady(author, kind, name) && !load(author, kind, name)) {
                return@withLock if (isCurrent(author)) Result.NOT_LOADED else Result.STOPPED
            }
            val record = records.getValue(kind)
            val savedAt = record.savedAt(name)
            val base = maxOf(savedAt ?: 0L, deletedAt[key(author, kind, name)] ?: 0L)
            val now = System.currentTimeMillis() / 1000
            if (automatic && base > now + MAX_AHEAD_SECONDS) return@withLock Result.STOPPED
            if (base == Long.MAX_VALUE) return@withLock Result.CANT_REPLACE
            val (draft, event) = try {
                val replaced = record.signed(name)
                // Something is saved, but not at hand any more, as when the member adds an account
                // while a signer app is open. Without it the new version would lose the rest.
                if (replaced == null && savedAt != null && kind in KEPT_AS_SIGNED) return@withLock Result.NOT_LOADED
                val draft = build(replaced) ?: return@withLock Result.STOPPED
                if (replaced?.wouldOpen(draft) == true) {
                    Log.w(TAG, "kind $kind wasn't signed: it would make a private entry public")
                    return@withLock Result.STOPPED
                }
                // Newer than the one it replaces, even if that one is dated ahead.
                draft to signer.signEvent(kind = kind, content = draft.content, tags = draft.tags, createdAt = maxOf(now, base + 1))
            } catch (e: CancellationException) {
                throw e
            } catch (_: SignedList.PrivatePartUnread) {
                return@withLock Result.NOT_LOADED
            } catch (e: Exception) {
                Log.w(TAG, "kind $kind wasn't signed: ${e.message}")
                return@withLock Result.STOPPED
            }
            if (event.pubkey != author || !isCurrent(author)) return@withLock Result.STOPPED
            draft.saved?.invoke(event) ?: record.use(event, true)
            onSigned(event)
            val message = ClientMessage.event(event)
            relayPool.sendToWriteRelays(message)
            for (url in alsoTo) relayPool.sendToRelayOrEphemeral(url, message)
            Result.DONE
        }
        showSetAside(author)
        if (!quiet && !automatic) tell(kind, result)
        return result
    }

    private fun tell(kind: Int, result: Result) {
        messageFor(kind, result)?.let(_messages::tryEmit)
    }

    // ---- reading ------------------------------------------------------------

    /** Read one record for certain and save it. False when that isn't possible now. */
    private suspend fun load(author: String, kind: Int, name: String, atStart: Boolean = false): Boolean {
        if (!isCurrent(author)) return false
        val read = read(author, kind, name)?.takeIf { it.complete } ?: return false
        val deleted = deletedAt.merge(key(author, kind, name), read.deletedAt[name] ?: 0L, ::maxOf) ?: 0L
        // A deletion covers what was there up to its date.
        return settle(author, kind, name, read.events.firstOrNull { it.created_at > deleted }, read.allAnswered, atStart)
    }

    /** @param allAnswered none of the member's own relays is missing, which could have a newer version. */
    private suspend fun settle(author: String, kind: Int, name: String, event: NostrEvent?, allAnswered: Boolean, atStart: Boolean): Boolean {
        if (!isCurrent(author)) return false
        val record = records.getValue(kind)
        // A copy saved before 1.10.2 that has to be confirmed: its date doesn't count.
        val another = record.isOld(name) && mayBeAnothers(author)
        if (event == null && another) {
            // The two lists that say which relays to ask are read from the ones the app knows.
            // The member can't change those, so one that's gone must not hold them up for good.
            if (!allAnswered && kind != RELAY_LIST && kind != Nip51.KIND_BLOCKED_RELAYS) return false
            when (record.setAside(name)) {
                SetAside.FAILED -> return false
                SetAside.KEPT -> wasSetAside(author, kind)
                SetAside.EMPTY -> {}
            }
            none += key(author, kind, name)
            unreadable -= key(author, kind, name)
            return true
        }
        if (event == null) {
            // All of it would become private, so here "most relays have none" isn't enough.
            if (!allAnswered && record.isMixed(name)) return false
            record.confirmNone(name)
            none += key(author, kind, name)
            unreadable -= key(author, kind, name)
            return true
        }
        if (another && !record.beforeReplacingOld()) return false
        if (atStart && !allAnswered && !another) {
            // The phone has a later one, and the relay that has it too may be the missing one.
            // Believed only up to now: a false date far ahead must not keep a false copy.
            val latest = System.currentTimeMillis() / 1000 + CLOCK_SECONDS
            if ((record.savedAt(name) ?: 0L) in event.created_at + 1..latest) return false
        }
        use(event, certain = true)
        return isReady(author, kind, name)
    }

    private suspend fun read(author: String, kind: Int, name: String): OwnRecords? {
        if (kind == RELAY_LIST) return relays.readRelayList("own-", author)
        if (kind == Nip51.KIND_BLOCKED_RELAYS) return readBlocked(author)
        val (own, known) = relays.own("own-", author)
        if (!known) return null
        val counted = if (kind == Nip51.KIND_DM_RELAYS) InboxMover.counted(own) else own
        val also = relays.others() + if (kind == Nip51.KIND_DM_RELAYS) InboxMover.WHERE_LISTED else OwnRecordRelays.BUILT_IN
        if (name.isNotEmpty()) return reader.readBeforeWrite("own-$kind-", author, kind, name, counted, also)
        return reader.read("own-$kind-", author, newestOf(author, kind), counted, also)
    }

    /**
     * The blocked relay list. A wrong one may block the very relays that know better, so the
     * relays this app knows by itself are asked even then: over a connection of their own, for
     * this list and nothing else. Without an answer from them the blocks stay.
     */
    private suspend fun readBlocked(author: String): OwnRecords {
        val filter = newestOf(author, Nip51.KIND_BLOCKED_RELAYS)
        val first = reader.read(
            "own-10006-", author, filter, counted = OwnRecordRelays.BUILT_IN, also = relays.others(),
        )
        val reads = first.reads.associateByTo(LinkedHashMap()) { it.url }
        var newest = first.events.firstOrNull()
        var bad = newest == null && !first.complete && OwnRecordReader.isComplete(first.reads)
        val blocked = relayPool.getBlockedUrls().mapTo(HashSet(), RelayConfig::normalizeForCompare)
        for (url in OwnRecordRelays.BUILT_IN.filter { RelayConfig.normalizeForCompare(it) in blocked }) {
            if (newest != null && OwnRecordReader.isComplete(reads.values)) break
            val answer = relayPool.askOnce(url, filter, askOnceMs) ?: continue
            val own = answer.filter { it.kind == Nip51.KIND_BLOCKED_RELAYS && it.pubkey == author }
            val genuine = own.filter { it.verifySignature() }
            bad = bad || genuine.size < own.size
            reads[url] = OwnRecordReader.RelayRead(url, done = true, found = genuine.isNotEmpty())
            newest = (genuine + listOfNotNull(newest)).minWithOrNull(compareByDescending<NostrEvent> { it.created_at }.thenBy { it.id })
        }
        val complete = OwnRecordReader.isComplete(reads.values) && !(bad && newest == null)
        return OwnRecords(listOfNotNull(newest), complete, reads = reads.values.toList())
    }

    /** A few, so a bad copy doesn't take the place of the genuine one. */
    private fun newestOf(author: String, kind: Int) = Filter(kinds = listOf(kind), authors = listOf(author), limit = 5)

    // ---- first start ----------------------------------------------------------

    /**
     * Read again what earlier versions saved without checking it. Does nothing once that's
     * done. What can't be read now is tried again before the first change and at the next start.
     */
    suspend fun checkSaved() {
        val author = getUserPubkey() ?: return
        // First, because these may be blocking the relays the rest is read from.
        check(author, Nip51.KIND_BLOCKED_RELAYS)
        check(author, RELAY_LIST)
        val rest = records.filterValues { it.unchecked().isNotEmpty() }.keys
        if (rest.isEmpty() && oldRooms?.isWaiting(author) != true || !relays.own("own-", author).second) return showSetAside(author)
        val few = Semaphore(AT_ONCE)
        coroutineScope {
            for (kind in rest) launch { few.withPermit { check(author, kind) } }
        }
        compareRooms(author)
        showSetAside(author)
    }

    /** Whether something is left for [checkSaved]. */
    fun hasUnchecked(): Boolean {
        val author = getUserPubkey() ?: return false
        return records.values.any { it.unchecked().isNotEmpty() } || oldRooms?.isWaiting(author) == true
    }

    /**
     * Compare the rooms saved before 1.10.2 with the published list. Until that's done, the
     * member's room list isn't published.
     * @return false when that isn't possible now.
     */
    suspend fun compareRooms(author: String): Boolean = roomsLock.withLock {
        val rooms = oldRooms ?: return@withLock true
        if (!rooms.isWaiting(author)) return@withLock true
        var published: List<SimpleGroupEntry>? = null
        if (mayBeAnothers(author)) {
            if (!isCurrent(author)) return@withLock false
            val (own, known) = relays.own("own-", author)
            if (!known) return@withLock false
            val read = reader.read("own-rooms-", author, newestOf(author, Nip51.KIND_SIMPLE_GROUPS), own, relays.others() + OwnRecordRelays.BUILT_IN)
            val list = read.events.firstOrNull()
            if (!read.complete || (list == null && !read.allAnswered) || !isCurrent(author)) return@withLock false
            published = list?.let(Nip51::parseSimpleGroups)
        }
        when (rooms.compare(author, published.orEmpty())) {
            SetAside.FAILED -> return@withLock false
            SetAside.KEPT -> {
                // With a list of their own, only the rooms that aren't on it are gone.
                if (published == null) wasSetAside(author, Nip51.KIND_SIMPLE_GROUPS)
                else SetAsideFile.tellLater(asideFile(author), SetAsideFile.SOME_ROOMS)
                showSetAside(author)
            }
            SetAside.EMPTY -> {}
        }
        true
    }
    private val roomsLock = Mutex()

    private suspend fun check(author: String, kind: Int) {
        val record = records[kind] ?: return
        locks.getValue(kind).withLock {
            if (!isCurrent(author)) return
            val names = record.unchecked()
            if (names.isEmpty()) return
            if (names.size == 1) {
                load(author, kind, names[0], atStart = true)
                return
            }
            val read = reader.readAll(
                "own-$kind-", author, Filter(kinds = listOf(kind), authors = listOf(author)),
                counted = relays.own("own-", author).takeIf { it.second }?.first ?: return, also = relays.others(),
            )
            if (!read.complete) return
            for (name in names) settle(author, kind, name, read.events.firstOrNull { nameOf(it) == name }, read.allAnswered, atStart = true)
        }
    }

    companion object {
        private const val TAG = "OwnLists"
        private const val RELAY_LIST = 10002
        private const val AT_ONCE = 4
        /** The kinds with [OwnRecord.signed]. */
        private val KEPT_AS_SIGNED = setOf(Nip51.KIND_BOOKMARK_LIST, Nip51.KIND_FOLLOW_SET, Nip51.KIND_BOOKMARK_SET)
        private val WITH_PRIVATE_PART = setOf(Nip51.KIND_MUTE_LIST, Nip51.KIND_FOLLOW_SET, Nip51.KIND_BOOKMARK_SET)
        /** How far a phone's clock may be ahead for its dates to be believed. */
        private const val CLOCK_SECONDS = 600L

        private val PLURAL = linkedMapOf(
            3 to "follows", Nip51.KIND_MUTE_LIST to "blocks", Nip51.KIND_BOOKMARK_LIST to "bookmarks",
            Nip51.KIND_PIN_LIST to "pins", Nip51.KIND_INTEREST_SET to "topics", Nip51.KIND_SIMPLE_GROUPS to "chat rooms",
            Nip30.KIND_USER_EMOJI_LIST to "custom emoji", Blossom.KIND_SERVER_LIST to "media servers",
            RELAY_LIST to "relays", Nip51.KIND_DM_RELAYS to "message inboxes", Nip51.KIND_SEARCH_RELAYS to "search relays",
            Nip51.KIND_BLOCKED_RELAYS to "blocked relays", Nip51.KIND_FAVORITE_RELAYS to "favorite relays",
        )

        /** What the member reads once when lists of these kinds were set aside. Null for none. */
        fun setAsideMessage(kinds: Collection<Int>): String? {
            val names = PLURAL.filterKeys { it in kinds }.values.toList()
            if (names.isEmpty()) return null
            val all = if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " and " + names.last()
            return "We couldn't find this account's $all on its relays, so they were reset. " +
                "The copy saved on this phone may have come from another account. We set it aside."
        }

        /** What the member reads once when only blocks that aren't on their published list were set aside. */
        const val SOME_BLOCKS_MESSAGE = "Some blocks saved on this phone weren't on this account's published block list. " +
            "They may have come from another account, so they no longer apply here. Please check your blocks."

        /** The same for chat rooms that aren't on their published list. */
        const val SOME_ROOMS_MESSAGE = "Some chat rooms saved on this phone weren't on this account's published list. " +
            "They may have come from another account, so they were removed here. You can join them again."

        /** What is said when only a part of the list of this [kind] was set aside. */
        private class Part(val name: String, val kind: Int, val message: String)
        private val PARTS = listOf(
            Part(SetAsideFile.SOME_BLOCKS, Nip51.KIND_MUTE_LIST, SOME_BLOCKS_MESSAGE),
            Part(SetAsideFile.SOME_ROOMS, Nip51.KIND_SIMPLE_GROUPS, SOME_ROOMS_MESSAGE),
        )

        private const val FOLLOWS_FAILED = "Couldn't update your follows"
        private const val PROFILE_NOT_LOADED =
            "We couldn't load your current profile, so your changes weren't saved. Check your connection and try again."
        const val SUPPORT_EMAIL = "support@zap.cooking"
        private const val PROFILE_CANT_REPLACE =
            "Your changes weren't saved. Your current profile is dated far in the future, so a new version can't replace it. " +
                "Trying again won't help. Please email $SUPPORT_EMAIL."

        private fun nameOf(event: NostrEvent) = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1).orEmpty()

        /** What the member reads when a change wasn't saved. Null when there's nothing to say. */
        fun messageFor(kind: Int, result: Result): String? {
            if (result != Result.NOT_LOADED && result != Result.CANT_REPLACE) return null
            val list = when (kind) {
                3 -> return FOLLOWS_FAILED
                0 -> return if (result == Result.NOT_LOADED) PROFILE_NOT_LOADED else PROFILE_CANT_REPLACE
                RELAY_LIST, Nip51.KIND_DM_RELAYS, Nip51.KIND_SEARCH_RELAYS, Nip51.KIND_BLOCKED_RELAYS,
                Nip51.KIND_FAVORITE_RELAYS, Nip51.KIND_RELAY_SET -> "relay list"
                Nip51.KIND_MUTE_LIST -> "block list"
                Nip51.KIND_BOOKMARK_LIST, Nip51.KIND_BOOKMARK_SET -> "bookmarks"
                Nip51.KIND_PIN_LIST -> "pins"
                Nip51.KIND_INTEREST_SET -> "topics"
                Blossom.KIND_SERVER_LIST -> "media servers"
                Nip30.KIND_USER_EMOJI_LIST, Nip30.KIND_EMOJI_SET -> "custom emoji"
                else -> "list"
            }
            return "We couldn't load your current $list, so nothing was changed. Check your connection and try again."
        }
    }
}

/** The rooms in [groupRepo], compared with what the other accounts on this phone have. */
fun oldRooms(groupRepo: GroupRepository, keyRepo: KeyRepository) = object : OldRooms {
    override fun isWaiting(author: String) = groupRepo.hasOldRooms(author)
    override fun compare(author: String, published: List<SimpleGroupEntry>) =
        // When the others can't be told, the ones that are signed in are still known.
        groupRepo.compareOldRooms(
            author, published,
            keyRepo.otherAccountsUsed(author) ?: (keyRepo.getAccountList().map { it.pubkeyHex }.toSet() - author),
        )
}

/**
 * Where this phone keeps each of the member's own records.
 *
 * @param useInboxes read messages from these relays from now on.
 */
fun ownRecords(
    eventRepo: EventRepository,
    contactRepo: ContactRepository,
    muteRepo: MuteRepository,
    pinRepo: PinRepository,
    bookmarkRepo: BookmarkRepository,
    blossomRepo: BlossomRepository,
    keyRepo: KeyRepository,
    relayListRepo: RelayListRepository,
    relaySetRepo: RelaySetRepository,
    listRepo: ListRepository,
    bookmarkSetRepo: BookmarkSetRepository,
    interestRepo: InterestRepository,
    customEmojiRepo: CustomEmojiRepository,
    recipeBookmarkRepo: RecipeBookmarkRepository,
    relayPool: RelayPool,
    getUserPubkey: () -> String?,
    getSigner: () -> NostrSigner?,
    useInboxList: (event: NostrEvent, certain: Boolean) -> Unit,
): Map<Int, OwnRecord> {
    val me = { getUserPubkey().orEmpty() }
    val profiles = eventRepo.profileRepo!!

    /** Null for some other text than an encrypted part, which stays in the list as it is. */
    suspend fun decrypt(signer: NostrSigner, content: String): String? = when (getContentEncryption(content)) {
        LazarusEncryption.NIP44 -> signer.nip44Decrypt(content, signer.pubkeyHex)
        LazarusEncryption.NIP04 -> signer.nip04Decrypt(content, signer.pubkeyHex)
        else -> null
    }

    /** Calls [use] with the private part of a list, and whether that could be read. */
    suspend fun withPrivatePart(event: NostrEvent, use: (String?, Boolean) -> Unit) {
        if (event.content.isBlank()) return use(null, true)
        val signer = getSigner()?.takeIf { it.pubkeyHex == event.pubkey } ?: return use(null, false)
        val text = try {
            decrypt(signer, event.content)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return // what's saved stays: without its private part the list would lose that at the next change
        }
        if (getUserPubkey() == event.pubkey) use(text, true)
    }

    /** Null when it can't be read now. The bookmark list can be changed without: it stays in there unchanged. */
    suspend fun privateBookmarks(content: String): String? {
        val author = getUserPubkey()
        val signer = getSigner()?.takeIf { it.pubkeyHex == author && content.isNotBlank() } ?: return null
        return try {
            decrypt(signer, content)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    return mapOf(
        0 to OwnRecord(
            savedAt = { if (profiles.get(me()) != null || profiles.hasUnchecked(me())) profiles.savedAt(me()) else null },
            isChecked = { profiles.canEdit(me()) },
            unchecked = {
                if (profiles.hasUnchecked(me()) || (profiles.get(me()) != null && !profiles.canEdit(me()))) listOf("") else emptyList()
            },
            use = { event, certain -> eventRepo.useOwnProfile(event, certain) },
            confirmNone = { profiles.confirmNone(me()) },
        ),
        3 to OwnRecord({ contactRepo.date }, setAside = {
            keyRepo.isOnboardingComplete() // which goes by the saved follows for an account from long ago
            contactRepo.setAside()
        }) { event, certain -> contactRepo.updateFromEvent(event, certain) },
        Nip51.KIND_MUTE_LIST to OwnRecord(
            savedAt = { muteRepo.date.savedAt },
            isChecked = { muteRepo.date.isChecked && muteRepo.isCompared },
            unchecked = {
                val ready = muteRepo.date.isChecked && muteRepo.isCompared
                if (!ready && (muteRepo.date.savedAt != null || muteRepo.hasUnpublished)) listOf("") else emptyList()
            },
            use = { event, certain ->
                val signer = getSigner()?.takeIf { it.pubkeyHex == event.pubkey }
                if (signer != null) muteRepo.loadFromEvent(event, signer, certain) else muteRepo.loadFromEvent(event, certain)
            },
            confirmNone = { muteRepo.confirmNone() },
            isOld = { muteRepo.date.isOld || muteRepo.hasGuessed },
            setAside = { muteRepo.setAside() },
            beforeReplacingOld = { muteRepo.dropGuessed() },
        ),
        Nip51.KIND_PIN_LIST to OwnRecord({ pinRepo.date }, { pinRepo.setAside() }) { event, certain -> pinRepo.loadFromEvent(event, certain) },
        Nip51.KIND_BOOKMARK_LIST to OwnRecord(
            { bookmarkRepo.date },
            { bookmarkRepo.setAside() },
            signed = {
                val list = bookmarkRepo.signed()
                if (list != null && list.privateTags == null) privateBookmarks(list.content)?.let { bookmarkRepo.privatePartRead(list, it) }
                bookmarkRepo.signed()
            },
            isMixed = { bookmarkRepo.date.savedAt != null && bookmarkRepo.signed() == null },
            confirmNone = { bookmarkRepo.confirmNone() },
        ) { event, certain ->
            if (bookmarkRepo.date.accepts(event.created_at, certain)) {
                val text = privateBookmarks(event.content)
                if (getUserPubkey() == event.pubkey) bookmarkRepo.loadFromEvent(event, text, certain)
            }
        },
        Blossom.KIND_SERVER_LIST to OwnRecord({ blossomRepo.date }, { blossomRepo.setAside() }) { event, certain -> blossomRepo.updateFromEvent(event, certain) },
        10002 to OwnRecord({ keyRepo.relayListDate(10002) }, { keyRepo.setRelayListAside(10002) }) { event, certain ->
            relayListRepo.updateFromEvent(event, certain)
            // The pool isn't changed here: that would replace its ~150 relays with these few and
            // end what's being loaded. The saved list is used from the next start.
            keyRepo.saveRelayList(event, certain)
        },
        Nip51.KIND_DM_RELAYS to OwnRecord(
            { keyRepo.relayListDate(Nip51.KIND_DM_RELAYS) },
            setAside = {
                keyRepo.setRelayListAside(Nip51.KIND_DM_RELAYS).also { if (it != SetAside.FAILED) relayPool.updateDmRelays(emptyList()) }
            },
            // An empty one has nothing to confirm, and having no inbox can be a choice.
            isOld = { keyRepo.relayListDate(Nip51.KIND_DM_RELAYS).isOld && !keyRepo.hasEmptiedInboxes() },
        ) { event, certain ->
            useInboxList(event, certain)
        },
        Nip51.KIND_SEARCH_RELAYS to OwnRecord({ keyRepo.relayListDate(Nip51.KIND_SEARCH_RELAYS) }, { keyRepo.setRelayListAside(Nip51.KIND_SEARCH_RELAYS) }) { event, certain ->
            keyRepo.saveRelayList(event, certain)
        },
        Nip51.KIND_BLOCKED_RELAYS to OwnRecord({ keyRepo.relayListDate(Nip51.KIND_BLOCKED_RELAYS) }, {
            keyRepo.setRelayListAside(Nip51.KIND_BLOCKED_RELAYS).also { if (it != SetAside.FAILED) relayPool.updateBlockedUrls(emptyList()) }
        }) { event, certain ->
            if (keyRepo.saveRelayList(event, certain)) relayPool.updateBlockedUrls(keyRepo.getBlockedRelays())
        },
        Nip51.KIND_FAVORITE_RELAYS to OwnRecord({ relaySetRepo.favoritesDate }, { relaySetRepo.setFavoritesAside() }) { event, certain ->
            relaySetRepo.updateFavoriteRelaysFromEvent(event, certain)
        },
        Nip30.KIND_USER_EMOJI_LIST to OwnRecord({ customEmojiRepo.date }, { customEmojiRepo.setListAside() }) { event, certain -> customEmojiRepo.updateFromEvent(event, certain) },
        Nip51.KIND_FOLLOW_SET to OwnRecord(
            savedAt = { listRepo.getList(me(), it)?.createdAt },
            isChecked = { it !in listRepo.unchecked(me()) },
            unchecked = { listRepo.unchecked(me()) },
            use = { event, certain -> withPrivatePart(event) { text, complete -> listRepo.updateFromEvent(event, text, certain, complete) } },
            confirmNone = { listRepo.confirmNone(me(), it) },
            signed = { listRepo.signed(me(), it) },
            isMixed = { listRepo.getList(me(), it) != null && listRepo.signed(me(), it) == null },
        ),
        Nip51.KIND_BOOKMARK_SET to OwnRecord(
            savedAt = { bookmarkSetRepo.getSet(me(), it)?.createdAt },
            isChecked = { it !in bookmarkSetRepo.unchecked(me()) },
            unchecked = { bookmarkSetRepo.unchecked(me()) },
            use = { event, certain -> withPrivatePart(event) { text, complete -> bookmarkSetRepo.updateFromEvent(event, text, certain, complete) } },
            confirmNone = { bookmarkSetRepo.confirmNone(me(), it) },
            signed = { bookmarkSetRepo.signed(me(), it) },
            isMixed = { bookmarkSetRepo.getSet(me(), it) != null && bookmarkSetRepo.signed(me(), it) == null },
        ),
        Nip51.KIND_RELAY_SET to OwnRecord(
            savedAt = { name -> relaySetRepo.ownRelaySets.value.firstOrNull { it.dTag == name }?.createdAt },
            isChecked = { it !in relaySetRepo.unchecked(me()) },
            unchecked = { relaySetRepo.unchecked(me()) },
            use = { event, certain -> relaySetRepo.updateRelaySetFromEvent(event, certain) },
            confirmNone = { relaySetRepo.confirmNone(me(), it) },
        ),
        RecipeBookmarkRepository.LIST_KIND to recipeBookmarkRepo.ownRecord(),
        Nip51.KIND_INTEREST_SET to OwnRecord(
            savedAt = { interestRepo.getSet(it)?.createdAt },
            isChecked = { it !in interestRepo.unchecked() },
            unchecked = { interestRepo.unchecked() },
            use = { event, certain -> interestRepo.updateFromEvent(event, certain) },
            confirmNone = { interestRepo.confirmNone(it) },
            // The only named lists that aren't saved with their author.
            isOld = { it in interestRepo.unchecked() },
            setAside = { interestRepo.setAside(it) },
        ),
        Nip30.KIND_EMOJI_SET to OwnRecord(
            savedAt = { customEmojiRepo.getOwnSet(it)?.createdAt },
            isChecked = { it !in customEmojiRepo.uncheckedSets() },
            unchecked = { customEmojiRepo.uncheckedSets() },
            use = { event, certain -> customEmojiRepo.updateFromEvent(event, certain) },
            confirmNone = { customEmojiRepo.confirmNoSet(it) },
        ),
    )
}
