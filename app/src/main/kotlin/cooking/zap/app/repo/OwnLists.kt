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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    /** What's saved isn't the newest after all: the next certain version takes its place, also an older one. */
    val forgetCheck: (name: String) -> Unit = {},
    /** The list was deleted, so it goes from this phone too. Only for lists with a name. */
    val remove: (name: String) -> Unit = {},
) {
    constructor(
        date: () -> CheckedDate,
        setAside: () -> SetAside,
        isOld: () -> Boolean = { date().isOld },
        signed: suspend (name: String) -> SignedList? = { null },
        isMixed: (name: String) -> Boolean = { false },
        confirmNone: () -> Unit = { date().confirmNone() },
        forgetCheck: () -> Unit = { date().forgetCheck() },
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
        forgetCheck = { forgetCheck() },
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
 *
 * A new version waits in [waiting] until a relay has it. When the connection was lost or the app was
 * closed before that, or there was no connection, it's only sent if the relays still have the version
 * it was made from ([sendWaiting]). Once one relay has it, the others can have it too. Its date says
 * nothing about that: a list changed on a phone without a connection is newer than what another
 * device published in the meantime, and would undo it.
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
    private val waiting: WaitingLists,
    /** Forget an event that was signed here and won't be published. */
    private val onDropped: (eventId: String) -> Unit = {},
    readTimeouts: OwnRecordReader.Timeouts = OwnRecordReader.Timeouts(),
    private val askOnceMs: Long = 6_000,
    /** When to compare again what relays didn't say enough about, while the connection stays. */
    private val againMs: List<Long> = listOf(30_000, 120_000, 600_000),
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

    private val _stillWaits = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** There is a connection, and a change by the member still waits after another try. Once, until none of them waits. */
    val stillWaits: SharedFlow<Unit> = _stillWaits
    /**
     * What already waited before the last try. The member isn't told yet while another try is under
     * way or due, without a connection, or in another app, where they couldn't read it.
     */
    private val late = ConcurrentHashMap.newKeySet<String>()
    /** Accounts that were told so. */
    private val toldWaits = ConcurrentHashMap.newKeySet<String>()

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

    @Synchronized
    private fun hideSetAsideNotice() {
        noticeIsAbout = emptySet()
        _setAsideNotice.value = null
    }

    private val _replacedNotice = MutableStateFlow<String?>(null)
    /** Changes that weren't sent, for the member. Stays until [replacedNoticeSeen], also after a restart. */
    val replacedNotice: StateFlow<String?> = _replacedNotice
    private var replacedShown: List<ReplacedList> = emptyList()

    @Synchronized
    private fun showReplaced(author: String) {
        if (!isCurrent(author)) return
        replacedShown = nextReplaced(waiting.replaced(author))
        _replacedNotice.value = replacedMessage(replacedShown)
    }

    @Synchronized
    fun replacedNoticeSeen() {
        val author = getUserPubkey() ?: return
        waiting.told(author, replacedShown)
        showReplaced(author)
    }

    /** Another account is about to be used. What waits for this one is checked again when it's back. */
    @Synchronized
    fun accountChanges() {
        hideSetAsideNotice()
        replacedShown = emptyList()
        _replacedNotice.value = null
        sentAt.clear()
    }

    /** Erase what waits for an account that is removed from the phone. */
    fun forget(author: String) {
        toldWaits -= author
        waiting.forget(author)
    }

    /** What the member changed that no relay is known to have, for [signOutMessage]. */
    suspend fun unsent(author: String): List<WaitingList> {
        waiting.ready(author)
        return waiting.of(author).filter { it.byMember }
    }

    private fun key(author: String, kind: Int, name: String) = "$author:$kind:$name"

    private fun isCurrent(author: String) = getUserPubkey() == author

    /** Save an event a relay sent, if it's one of these and newer. Checked by the caller. */
    suspend fun take(event: NostrEvent) {
        if (isCurrent(event.pubkey) && event.kind in records) use(event, certain = false)
    }

    private suspend fun use(event: NostrEvent, certain: Boolean) {
        val record = records.getValue(event.kind)
        val name = nameOf(event, event.kind)
        fun isDeleted() = event.created_at <= (deletedAt[key(event.pubkey, event.kind, name)] ?: 0L)
        if (isDeleted()) return
        record.use(event, certain)
        // Deleted while its private part was read: that must not show it again.
        if (isDeleted()) {
            if (record.savedAt(name) == event.created_at) record.remove(name)
            return
        }
        if (record.savedAt(name) == event.created_at) waiting.has(event, name, certain)
        if (event.kind !in WITH_PRIVATE_PART) return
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
    suspend fun deleted(event: NostrEvent, kind: Int, name: String) = deleted(event.pubkey, kind, name, event.created_at)

    suspend fun deleted(author: String, kind: Int, name: String, at: Long) {
        deletedAt.merge(key(author, kind, name), at, ::maxOf)
        // A change from before the app was closed would come back with what's still being read.
        waiting.ready(author)
        waiting.deleted(author, kind, name, at)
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
     * @param byMember false when nothing in it is the member's own change, so there is nothing to
     *   tell them if it can't be sent later.
     */
    suspend fun edit(
        signer: NostrSigner,
        kind: Int,
        name: String = "",
        automatic: Boolean = false,
        quiet: Boolean = false,
        alsoTo: List<String> = emptyList(),
        byMember: Boolean = !automatic,
        build: suspend (SignedList?) -> Draft?,
    ): Result {
        val author = signer.pubkeyHex
        waiting.ready(author)
        val result = locks.getValue(kind).withLock {
            if (!isCurrent(author)) return@withLock Result.STOPPED
            // One from before the app was closed: this change is made from whichever version stays.
            settle(author, kind, name, rightAway = false)
            if (!isReady(author, kind, name) && !load(author, kind, name)) {
                return@withLock if (isCurrent(author)) Result.NOT_LOADED else Result.STOPPED
            }
            val record = records.getValue(kind)
            val savedAt = record.savedAt(name)
            val base = maxOf(savedAt ?: 0L, deletedAt[key(author, kind, name)] ?: 0L)
            val now = System.currentTimeMillis() / 1000
            if (automatic && base > now + MAX_AHEAD_SECONDS) return@withLock Result.STOPPED
            if (base == Long.MAX_VALUE) return@withLock Result.CANT_REPLACE
            var title: String? = null
            val (draft, event) = try {
                val replaced = record.signed(name)
                title = titleIn(replaced?.privateTags.orEmpty())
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
            val before = waiting.find(author, kind, name)
            val list = WaitingList(
                event, name,
                title = titleIn(event.tags) ?: title ?: name,
                base = if (before != null) before.base else savedAt?.takeIf { it > 0 }?.let { waiting.version(author, kind, name, it) },
                deletedAt = before?.deletedAt ?: deletedAt[key(author, kind, name)] ?: 0L,
                earlier = before?.let { it.earlier + it.event.id }.orEmpty(),
                alsoTo = (before?.alsoTo.orEmpty() + alsoTo).distinct(),
                byMember = byMember || before?.byMember == true,
            )
            // Nobody checks that one once this one waits.
            if (before != null) relayPool.takeBack(ClientMessage.event(before.event))
            if (waiting.of(author).none { it.byMember }) toldWaits -= author
            // Before it's sent, as the app may be closed right after that.
            waiting.keep(list)
            draft.saved?.invoke(event) ?: record.use(event, true)
            onSigned(event)
            // When the one before still has to be compared with the relays, so has this one.
            if (before == null || isSentNow(before.event.id)) send(list) else again.trySend(Unit)
            Result.DONE
        }
        showReplaced(author)
        showSetAside(author)
        if (!quiet && !automatic) tell(kind, result)
        return result
    }

    // ---- what no relay has yet ------------------------------------------------

    /** What was given to the relay pool in the account in use, by event id, with [RelayPool.timesOffline] at that time. */
    private val sentAt = ConcurrentHashMap<String, Long>()

    /** Whether it was given to the relay pool since there is a connection. Once all are lost, it has to be sent again. */
    private fun isSentNow(eventId: String) = sentAt[eventId] == relayPool.timesOffline

    private val isOnline get() = relayPool.onlineSince.value != null

    private fun send(list: WaitingList) {
        sentAt[list.event.id] = relayPool.timesOffline
        val message = ClientMessage.event(list.event)
        relayPool.sendToWriteRelays(message)
        for (url in list.alsoTo) relayPool.sendToRelayOrEphemeral(url, message)
    }

    /**
     * Like [send], after relays were asked, and only to those that are still connected as they were then.
     * One that lost its connection may know of a newer version by now, so it's asked again first.
     */
    private fun sendToAsked(list: WaitingList, asked: Set<Any>) {
        val event = list.event
        val message = ClientMessage.event(event)
        fun stillWaits() = waiting.find(event.pubkey, event.kind, list.name)?.event?.id == event.id
        handingOut[event.id] = false
        if (!stillWaits()) {
            handingOut -= event.id
            return
        }
        // One that a relay accepted meanwhile doesn't wait any more, but the others still get it.
        fun isWanted() = stillWaits() || handingOut[event.id] == true && !isDeleted(event, list.name)
        // Before it's sent: a relay that connects now takes it out again.
        sentAt[event.id] = relayPool.timesOffline
        val given = relayPool.sendToAsked(message, list.alsoTo, asked, ::isWanted)
        if (given != RelayPool.Given.SENT) sentAt -= event.id
        if (given == RelayPool.Given.ASK_AGAIN) compareSoon()
        // In this order: [confirmed] notes the answer before the list stops waiting.
        val waits = stillWaits()
        val isAccepted = handingOut.remove(event.id) == true
        if (waits && !isAccepted) return
        // The relays that were passed over queued it after that answer, or after it was deleted, so
        // nothing else gives it to them or takes it back.
        if (isAccepted && isNewest(event, list.name)) relayPool.sendHeld(message) else relayPool.takeBack(message)
    }

    /** Whether [event] is still the list of the account in use: not deleted, and no newer one took its place. */
    private fun isNewest(event: NostrEvent, name: String): Boolean =
        isCurrent(event.pubkey) &&
            !isDeleted(event, name) &&
            (records.getValue(event.kind).savedAt(name) ?: 0L) <= event.created_at

    private fun isDeleted(event: NostrEvent, name: String): Boolean =
        (deletedAt[key(event.pubkey, event.kind, name)] ?: 0L) >= event.created_at

    /** What is being given to one relay after the other right now, by event id, and whether one accepted it already. */
    private val handingOut = ConcurrentHashMap<String, Boolean>()

    /** When relays were asked about a change that waits, by event id. */
    private val askedAt = ConcurrentHashMap<String, List<Long>>()

    /**
     * Whether relays may be asked about this change right away. On a connection that keeps dropping they
     * would be asked over and over, so after a few times it waits for [againMs].
     */
    private fun mayAskNow(eventId: String): Boolean {
        val since = System.nanoTime() / 1_000_000 - QUICK_MS
        askedAt.values.removeAll { it.last() < since }
        return askedAt[eventId].orEmpty().count { it >= since } < MAX_QUICK
    }

    private fun asks(eventId: String) {
        askedAt.merge(eventId, listOf(System.nanoTime() / 1_000_000)) { old, new -> (old + new).takeLast(MAX_QUICK) }
    }

    /** A relay connected, and something waits that it can't be given yet. */
    private val held = Channel<Unit>(Channel.CONFLATED)
    /** Whether a comparison is asked for in [held] that hasn't started yet. */
    private val isDue = AtomicBoolean()
    /** How many comparisons are under way. */
    private val comparing = AtomicInteger()

    private fun compareSoon() {
        if (isDue.compareAndSet(false, true)) held.trySend(Unit)
    }

    /** A change that no relay has is compared again before a relay that just connected gets it. */
    private fun holdBack(eventId: String): Boolean {
        val author = waiting.ownerOf(eventId) ?: return false
        if (author in newAccounts) return false
        sentAt -= eventId
        compareSoon()
        return true
    }

    /** A relay has it, so there's nothing left that the others could undo with it. */
    private fun confirmed(eventId: String) {
        handingOut.computeIfPresent(eventId) { _, _ -> true }
        waiting.confirmed(eventId)?.let { relayPool.sendHeld(ClientMessage.event(it.event)) }
    }

    /** Something still waits after it was compared. */
    private val again = Channel<Unit>(Channel.CONFLATED)

    /** Learn which versions relays have, and send what waits whenever the connection is back. */
    fun watch(scope: CoroutineScope) {
        val work = scope + Dispatchers.Default
        relayPool.holdBack = ::holdBack
        work.launch(start = CoroutineStart.UNDISPATCHED) { relayPool.publishResults.collect { if (it.accepted) confirmed(it.eventId) } }
        work.launch(start = CoroutineStart.UNDISPATCHED) { relayPool.relayEvents.collect { confirmed(it.event.id) } }
        // Also when all connections were lost and back while this was still comparing.
        work.launch { relayPool.onlineSince.collect { if (it != null) sendWaiting() } }
        work.launch { for (unused in held) sendWaiting(wasDue = true) }
        work.launch { relayPool.inBackgroundChanges.collect { if (!it) backInFront() } }
        // All relays were connected anew, as when the member comes back after a while.
        work.launch { relayPool.reconnects.drop(1).collect { if (late.isNotEmpty()) compareSoon() } }
        work.launch {
            for (unused in again) {
                var round = 0
                while (round < againMs.size) {
                    val since = waitingOnline()
                    if (round == 0) delay(againMs[0])
                    else if (withTimeoutOrNull(againMs[round]) { again.receive() } != null) {
                        // A new change, or a new connection, doesn't wait as long as the earlier ones by now.
                        round = 0
                        continue
                    }
                    if (!hasWaiting()) break
                    compareWaiting(since = since)
                    round++
                }
            }
        }
    }

    /** Send what no relay has since the connection was lost or the app was closed, as far as that undoes nothing from another device. */
    suspend fun sendWaiting() = sendWaiting(wasDue = false)

    private suspend fun sendWaiting(wasDue: Boolean) {
        compareWaiting(rightAway = true, wasDue = wasDue)
        if (hasWaiting()) again.trySend(Unit)
    }

    /**
     * @param wasDue this is the one that [compareSoon] asked for.
     * @param since what waited before this try: a change that is made during it isn't late yet.
     */
    private suspend fun compareWaiting(rightAway: Boolean = false, wasDue: Boolean = false, since: Set<String> = emptySet()) {
        comparing.incrementAndGet()
        // In this order, so that there is no moment in between when nothing seems to be coming.
        if (wasDue) isDue.set(false)
        late += since
        val reconnects = relayPool.reconnects.value
        try {
            compareAll(rightAway)
        } finally {
            comparing.decrementAndGet()
        }
        // When all relays were connected anew meanwhile, answers may have been lost with the old
        // connections. What waits is compared once more after that.
        if (relayPool.reconnectGeneration == reconnects) tellStillWaiting()
    }

    private suspend fun compareAll(rightAway: Boolean) {
        val author = getUserPubkey() ?: return
        waiting.ready(author)
        showReplaced(author)
        // These two say which relays the others are compared with.
        val lists = waiting.of(author).sortedBy { it.event.kind != Nip51.KIND_BLOCKED_RELAYS && it.event.kind != RELAY_LIST }
        for (list in lists) {
            val kind = list.event.kind
            locks[kind]?.withLock { settle(author, kind, list.name, rightAway) }
        }
        showReplaced(author)
    }

    /** What the member changed and no relay has, while there is a connection. */
    private fun waitingOnline(): Set<String> {
        val author = getUserPubkey()?.takeIf { isOnline } ?: return emptySet()
        return waiting.of(author).filter { it.byMember && !isSentNow(it.event.id) }.map { key(author, it.event.kind, it.name) }.toSet()
    }

    /** Tell the member about what is [late] and still waits, unless the next try may send it in a moment. */
    private fun tellStillWaiting() {
        if (comparing.get() > 0 || isDue.get() || !isOnline) return
        val author = getUserPubkey() ?: return
        val stillWaits = waitingOnline().any { it in late }
        if (stillWaits && relayPool.inBackground) return
        late.clear()
        if (!stillWaits || _stillWaits.subscriptionCount.value == 0) return
        if (toldWaits.add(author)) _stillWaits.tryEmit(Unit)
    }

    /** What was late while they were away is tried once more, and they are told if it still waits. */
    private suspend fun backInFront() {
        if (late.isNotEmpty()) compareWaiting()
    }

    private fun hasWaiting(): Boolean = getUserPubkey()?.let(waiting::of).orEmpty().any { !isSentNow(it.event.id) }

    /**
     * Compare a list that waits with what relays have, unless it was sent on this connection. It's sent when
     * they have the version it was made from, or only older ones, as after a move to a relay that was
     * left behind. Any other version stays, also when this one is newer. While that can't be told,
     * it keeps waiting.
     */
    private suspend fun settle(author: String, kind: Int, name: String, rightAway: Boolean) {
        val list = waiting.find(author, kind, name) ?: return
        val event = list.event
        if (isSentNow(event.id)) return
        // Nobody else can have changed anything yet.
        if (author in newAccounts) return send(list)
        val record = records.getValue(kind)
        // Recipe lists aren't saved on the phone. Without this, the next change would be made from
        // an older version while this one waits.
        if ((record.savedAt(name) ?: 0L) < event.created_at) use(event, certain = false)
        if (!isOnline || rightAway && !mayAskNow(event.id)) return
        asks(event.id)
        val read = read(author, kind, name)?.takeIf { it.complete } ?: return
        // The member can delete the list while it's read, here and below.
        fun stillWaits() = isCurrent(author) && waiting.find(author, kind, name)?.event?.id == event.id
        if (!stillWaits()) return
        val deleted = read.deletedAt[name] ?: 0L
        val newest = read.events.firstOrNull { it.created_at > deleted }
        val baseAt = list.base?.at ?: 0L
        // A deletion from before that version, or that was known when it was made, isn't news.
        val isDeleted = newest == null && deleted > list.deletedAt && deleted >= baseAt
        // The relay that had the version it was made from may be the missing one.
        if (!isDeleted && !read.allAnswered && (newest?.created_at ?: 0L) < baseAt) return
        if (newest?.id == event.id || (newest == null && !isDeleted) ||
            (newest != null && (newest.created_at < baseAt || newest.id in list.earlier || list.base?.isOf(newest) == true))
        ) {
            // Lists that aren't saved on the phone are shown again from here.
            if ((record.savedAt(name) ?: 0L) < event.created_at) use(event, certain = true)
            if (!stillWaits()) return
            if (newest?.id == event.id) confirmed(event.id) else sendToAsked(list, read.connections)
            return
        }
        relayPool.takeBack(ClientMessage.event(event))
        for (id in list.earlier + event.id) onDropped(id)
        if (newest == null) {
            deletedAt.merge(key(author, kind, name), deleted, ::maxOf)
            record.remove(name)
            none += key(author, kind, name)
        } else {
            record.forgetCheck(name)
            use(newest, certain = true)
            // Its private part can't be read now. Until then this phone can't do without its own.
            if (!stillWaits() || !isReady(author, kind, name)) return
        }
        val isSame = newest != null && newest.tags == event.tags && newest.content == event.content
        waiting.drop(list, ReplacedList(kind, name, list.title, deleted = newest == null).takeIf { list.byMember && !isSame })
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
        return OwnRecords(listOfNotNull(newest), complete, reads = reads.values.toList(), connections = first.connections)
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
        /** How often relays are asked about one change in [QUICK_MS] before it waits longer. */
        private const val MAX_QUICK = 5
        private const val QUICK_MS = 60_000L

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
            return "We couldn't find this account's ${joined(names)} on its relays, so they were reset. " +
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

        /** What to tell at once: every list there is only one of, or one list with a name. */
        internal fun nextReplaced(lists: List<ReplacedList>): List<ReplacedList> {
            val (single, named) = lists.partition { !it.deleted && (it.kind == 0 || it.kind in PLURAL) }
            return single.ifEmpty { named.take(1) }
        }

        /** What the member reads when changes weren't sent. Null for none. Takes what [nextReplaced] returns. */
        internal fun replacedMessage(lists: List<ReplacedList>): String? {
            val first = lists.firstOrNull() ?: return null
            if (first.deleted) {
                return "Your list \"${first.title}\" was deleted somewhere else, so the changes you made on this phone weren't saved."
            }
            val kinds = lists.map { it.kind }
            val names = (listOfNotNull("profile".takeIf { 0 in kinds }) + PLURAL.filterKeys { it in kinds }.values)
                .ifEmpty { listOf("list \"${first.title}\"") }
            val one = names.size == 1 && first.kind !in PLURAL
            return "Your ${joined(names)} ${if (one) "was" else "were"} changed somewhere else, so the changes you made on this phone " +
                "weren't saved. If you still want them, please make them again."
        }

        /** What signing out would delete from the phone. Null when that's nothing. */
        internal fun signOutMessage(messages: Int, lists: List<WaitingList>): String? {
            val kinds = lists.map { it.event.kind }
            val names = listOfNotNull("profile".takeIf { 0 in kinds }) + PLURAL.filterKeys { it in kinds }.values +
                lists.filter { it.event.kind != 0 && it.event.kind !in PLURAL }.map { "list \"${it.title}\"" }
            val unsent = if (messages == 1) "1 unsent message" else "$messages unsent messages"
            return when {
                messages == 0 && names.isEmpty() -> null
                names.isEmpty() -> "You have $unsent. Signing out deletes ${if (messages == 1) "it" else "them"} from this phone."
                messages == 0 -> "You have unsent changes to your ${joined(names)}. Signing out deletes those changes from this phone."
                else -> "You have $unsent, and unsent changes to your ${joined(names)}. Signing out deletes " +
                    "${if (messages == 1) "that message and those changes" else "those messages and changes"} from this phone."
            }
        }

        private fun joined(names: List<String>) =
            if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " and " + names.last()

        private fun titleIn(tags: List<List<String>>) =
            (tags.firstOrNull { it.size >= 2 && it[0] == "title" } ?: tags.firstOrNull { it.size >= 2 && it[0] == "name" })
                ?.get(1)?.takeIf { it.isNotBlank() }

        /** Empty for the kinds there is only one of, whatever such an event says. */
        private fun nameOf(event: NostrEvent, kind: Int) = if (kind in 30_000..39_999) nameOf(event) else ""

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
            forgetCheck = { profiles.forgetCheck(me()) },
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
            forgetCheck = { muteRepo.date.forgetCheck() },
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
        10002 to OwnRecord({ keyRepo.relayListDate(10002) }, { keyRepo.setRelayListAside(10002) }, forgetCheck = {
            relayListRepo.forgetCheck(me(), 10002)
            keyRepo.relayListDate(10002).forgetCheck()
        }) { event, certain ->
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
            forgetCheck = {
                relayListRepo.forgetCheck(me(), Nip51.KIND_DM_RELAYS)
                keyRepo.relayListDate(Nip51.KIND_DM_RELAYS).forgetCheck()
            },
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
            forgetCheck = { listRepo.forgetCheck(it) },
            remove = { listRepo.removeList(me(), it) },
        ),
        Nip51.KIND_BOOKMARK_SET to OwnRecord(
            savedAt = { bookmarkSetRepo.getSet(me(), it)?.createdAt },
            isChecked = { it !in bookmarkSetRepo.unchecked(me()) },
            unchecked = { bookmarkSetRepo.unchecked(me()) },
            use = { event, certain -> withPrivatePart(event) { text, complete -> bookmarkSetRepo.updateFromEvent(event, text, certain, complete) } },
            confirmNone = { bookmarkSetRepo.confirmNone(me(), it) },
            signed = { bookmarkSetRepo.signed(me(), it) },
            isMixed = { bookmarkSetRepo.getSet(me(), it) != null && bookmarkSetRepo.signed(me(), it) == null },
            forgetCheck = { bookmarkSetRepo.forgetCheck(it) },
            remove = { bookmarkSetRepo.removeSet(me(), it) },
        ),
        Nip51.KIND_RELAY_SET to OwnRecord(
            savedAt = { name -> relaySetRepo.ownRelaySets.value.firstOrNull { it.dTag == name }?.createdAt },
            isChecked = { it !in relaySetRepo.unchecked(me()) },
            unchecked = { relaySetRepo.unchecked(me()) },
            use = { event, certain -> relaySetRepo.updateRelaySetFromEvent(event, certain) },
            confirmNone = { relaySetRepo.confirmNone(me(), it) },
            forgetCheck = { relaySetRepo.forgetCheck(it) },
            remove = { relaySetRepo.removeRelaySet(it) },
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
            forgetCheck = { interestRepo.forgetCheck(it) },
            remove = { interestRepo.removeSet(it) },
        ),
        Nip30.KIND_EMOJI_SET to OwnRecord(
            savedAt = { customEmojiRepo.getOwnSet(it)?.createdAt },
            isChecked = { it !in customEmojiRepo.uncheckedSets() },
            unchecked = { customEmojiRepo.uncheckedSets() },
            use = { event, certain -> customEmojiRepo.updateFromEvent(event, certain) },
            confirmNone = { customEmojiRepo.confirmNoSet(it) },
            forgetCheck = { customEmojiRepo.forgetSetCheck(it) },
            remove = { customEmojiRepo.removeOwnSet(it) },
        ),
    )
}
