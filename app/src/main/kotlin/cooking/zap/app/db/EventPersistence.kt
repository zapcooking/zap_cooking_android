package cooking.zap.app.db

import android.content.SharedPreferences
import android.util.Log
import cooking.zap.app.nostr.Nip10
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.PrivatePostAccounts
import cooking.zap.app.repo.UnsavedPosts
import cooking.zap.app.repo.isUnsignedPrivate
import io.objectbox.Box
import io.objectbox.query.QueryBuilder.StringOrder
import io.objectbox.query.QueryCondition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.Collectors

private val json = Json { ignoreUnknownKeys = true }

/**
 * Every read of a saved event goes through here. Null for one that can't be read, and for one
 * by an account the app blocks for everyone, which may have been saved before the block.
 */
internal fun EventEntity.toNostrEvent(): NostrEvent? {
    if (MuteRepository.isAppBlocked(pubkey)) return null
    return try {
        val parsedTags: List<List<String>> = json.decodeFromString(tags)
        NostrEvent(
            id = eventId,
            pubkey = pubkey,
            created_at = createdAt,
            kind = kind,
            content = content,
            tags = parsedTags,
            sig = sig
        )
    } catch (e: Exception) {
        Log.w("EventPersistence", "Failed to deserialize event $eventId: ${e.message}")
        null
    }
}

/**
 * The events saved on this phone. Only sound ones ([isSound]) are saved. What was
 * already here at the update is checked once ([checkSaved]). Until that is done, every read leaves
 * out what isn't sound.
 *
 * @param privatePosts whose private replies and reactions may be shown. Without it: only the ones the member wrote.
 * @param onPrune told the cutoff, in seconds, just before [prune] deletes everything older.
 * @param prefs remembers that [checkSaved] is done. The database is shared by all accounts, and so is this.
 */
class EventPersistence(
    var currentUserPubkey: String?,
    private val privatePosts: PrivatePostAccounts? = null,
    private val onPrune: (Long) -> Unit = {},
    private val prefs: SharedPreferences? = null,
) {
    @Volatile private var isChecked = prefs?.getBoolean(CHECKED, false) == true
    private val box: Box<EventEntity> = WispObjectBox.store.boxFor(EventEntity::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeChannel = Channel<NostrEvent>(Channel.BUFFERED)
    /** Removed while a copy may still wait in [writeChannel]. */
    private val removed = ConcurrentHashMap.newKeySet<String>()

    /** Set by the app. Decides which posts aren't saved, and holds them: every read below includes them. */
    @Volatile var unsaved: UnsavedPosts? = null

    init {
        privatePosts?.giveOlderOnce(::privatePostsSavedBefore) // here, so nothing is read before it
        // Batched write-behind loop: collects events over a 200ms window then bulk-writes
        scope.launch {
            val batch = mutableListOf<NostrEvent>()
            for (event in writeChannel) {
                batch.add(event)
                // Drain any queued events without waiting
                while (true) {
                    val next = writeChannel.tryReceive().getOrNull() ?: break
                    batch.add(next)
                }
                // Short settle window to collect more concurrent inserts
                if (batch.size < 50) {
                    delay(200)
                    while (true) {
                        val next = writeChannel.tryReceive().getOrNull() ?: break
                        batch.add(next)
                    }
                }
                try {
                    write(batch)
                } catch (e: Exception) {
                    Log.w("EventPersistence", "Batch write failed: ${e.message}")
                }
                batch.clear()
            }
        }
    }

    /**
     * For [PrivatePostAccounts.giveOlderOnce]: whichever account they belong to, each with the author
     * of the post it answers if that one is saved. That may be a private one of any account too.
     * Only one with the content its id stands for, which a private one always has.
     */
    private fun privatePostsSavedBefore(before: Long): List<Pair<NostrEvent, String?>> = box.query(
        EventEntity_.kind.oneOf(Nip17.PRIVATE_POST_KINDS.toIntArray())
            .and(EventEntity_.sig.equal(""))
            .and(EventEntity_.insertedAt.less(before))
    ).build().use { it.find() }.mapNotNull { it.toNostrEvent() }.filter(::hasOwnId).map { post ->
        val answered = if (post.kind == 7) post.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.get(1) else Nip10.getReplyTarget(post)
        post to answered?.let { id -> box.query(EventEntity_.eventId.equal(id)).build().use { it.findFirst() }?.toNostrEvent()?.takeIf(::hasOwnId)?.pubkey }
    }

    /** Whether a private reply or reaction is saved under this id, whichever account it belongs to. */
    fun isUnsignedPrivate(eventId: String): Boolean = try {
        box.query(EventEntity_.eventId.equal(eventId)).build().use { it.findFirst() }
            ?.let { it.sig.isEmpty() && it.kind in Nip17.PRIVATE_POST_KINDS } == true
    } catch (e: Exception) {
        false
    }

    fun shouldPersist(event: NostrEvent): Boolean {
        // Always persist user's own events
        if (event.pubkey == currentUserPubkey) return true
        // Persist notes (kind 1), profiles (kind 0), reactions (kind 7), zap receipts (kind 9735)
        return event.kind in PERSISTED_KINDS
    }

    /**
     * Event ids are unique in the box, and one that is already there makes the whole
     * batch fail. Leave those out, so the new ones are still stored. A copy that isn't sound and
     * that an earlier version saved makes room for the genuine one, also one without a signature
     * ([isReplacedBy]).
     */
    private fun write(events: List<NostrEvent>) {
        val new = events.filter(::isSound).associateBy { it.id }
        if (new.isEmpty()) return
        WispObjectBox.store.runInTx {
            val rows = box.query(EventEntity_.eventId.oneOf(new.keys.toTypedArray())).build().use { it.find() }
            val bad = rows.filter { row ->
                (!isChecked && isBad(row)) || row.toNostrEvent()?.let { isReplacedBy(it, new.getValue(it.id)) } == true
            }
            box.remove(bad)
            val stored = (rows - bad.toSet()).mapTo(HashSet()) { it.eventId }
            box.put(new.values.filter { it.id !in stored && it.id !in removed }.map { it.toEntity() })
        }
    }

    /** Like [persistEvent], but returns once they are stored, except those that [unsaved] holds. Not for the main thread. */
    fun persistNow(events: List<NostrEvent>) {
        val now = System.currentTimeMillis() / 1000
        // The same future-date rule as EventRepository.cacheEvent.
        val keep = events.filter { shouldPersist(it) && it.created_at <= now + 30 && unsaved?.holdBack(it) != true }
        if (keep.isNotEmpty()) write(keep)
    }

    /** False for one that can't be read or is by a blocked account: those are never shown. */
    private fun isBad(row: EventEntity) = row.toNostrEvent()?.let { !isSound(it) } == true

    /**
     * What was read from the database, for the open account. Every read below goes through here:
     * the box is shared by all accounts on this phone, and a private reply is only for the ones
     * that sent or received it. In parallel while signatures are checked, for the first start
     * after the update.
     */
    private fun List<EventEntity>.events(): List<NostrEvent> {
        val sound = if (isChecked) mapNotNull { it.toNostrEvent() }
        else parallelStream().map<NostrEvent?> { row -> row.toNostrEvent()?.takeIf(::isSound) }
            .collect(Collectors.toList()).filterNotNull()
        return sound.filter { event ->
            privatePosts?.mayShow(event) ?: (!event.isUnsignedPrivate() || event.pubkey == currentUserPubkey)
        }
    }

    /**
     * Removes what earlier versions saved and isn't sound, once. Takes a while with a full
     * database, so call it in the background. If the app closes before the end, the next start
     * begins again.
     */
    fun checkSaved() {
        if (isChecked) return
        try {
            val ids = box.query().build().use { it.findIds() }
            var removed = 0
            for (some in ids.asList().chunked(500)) {
                val bad = box.get(some).filter(::isBad)
                box.remove(bad)
                removed += bad.size
            }
            isChecked = true
            prefs?.edit()?.putBoolean(CHECKED, true)?.apply()
            Log.d("EventPersistence", "Checked ${ids.size} saved events, removed $removed")
        } catch (e: Exception) {
            Log.w("EventPersistence", "checkSaved failed: ${e.message}")
        }
    }

    fun persistEvent(event: NostrEvent) {
        if (!shouldPersist(event)) return
        removed.remove(event.id)
        if (unsaved?.holdBack(event) == true) return
        writeChannel.trySend(event)
    }

    /** Save one that [unsaved] held back. Waits for its turn: nothing sends it again. */
    fun saveHeldBack(event: NostrEvent) {
        scope.launch { writeChannel.send(event) }
    }

    private fun List<NostrEvent>.withUnsaved(limit: Int, belongs: (NostrEvent) -> Boolean): List<NostrEvent> =
        unsaved?.addTo(this, limit, belongs) ?: this

    /**
     * Take one event out, for every account on this phone. Another account that receives it later
     * saves it again.
     */
    fun removeEvent(eventId: String) {
        unsaved?.remove(eventId)
        removed.add(eventId) // first: a write that is under way ends before the removal below starts
        try {
            WispObjectBox.store.runInTx {
                box.query(EventEntity_.eventId.equal(eventId)).build().use { it.remove() }
            }
        } catch (e: Exception) {
            Log.w("EventPersistence", "removeEvent failed: ${e.message}")
        }
    }

    fun seedCache(limit: Int = 2000): List<NostrEvent> {
        return try {
            val entities = box.query()
                .order(EventEntity_.createdAt, io.objectbox.query.QueryBuilder.DESCENDING)
                .build()
                .use { it.find(0, limit.toLong()) }
            entities.events().withUnsaved(limit) { true }
        } catch (e: Exception) {
            Log.w("EventPersistence", "seedCache failed: ${e.message}")
            emptyList()
        }
    }

    fun searchProfiles(query: String, limit: Int = 500): List<NostrEvent> {
        if (query.isBlank()) return emptyList()
        return try {
            val entities = box.query(
                EventEntity_.kind.equal(0)
                    .and(EventEntity_.content.contains(query, StringOrder.CASE_INSENSITIVE))
            )
                .order(EventEntity_.createdAt, io.objectbox.query.QueryBuilder.DESCENDING)
                .build()
                .use { it.find(0, limit.toLong()) }
            entities.events()
        } catch (e: Exception) {
            Log.w("EventPersistence", "searchProfiles failed: ${e.message}")
            emptyList()
        }
    }

    fun searchNotes(query: String, limit: Int = 50): List<NostrEvent> {
        if (query.isBlank()) return emptyList()
        return try {
            val entities = box.query(
                EventEntity_.kind.equal(1)
                    .and(EventEntity_.content.contains(query, StringOrder.CASE_INSENSITIVE))
            )
                .order(EventEntity_.createdAt, io.objectbox.query.QueryBuilder.DESCENDING)
                .build()
                .use { it.find(0, limit.toLong()) }
            entities.events()
                .withUnsaved(limit) { it.kind == 1 && it.content.contains(query, ignoreCase = true) }
        } catch (e: Exception) {
            Log.w("EventPersistence", "searchNotes failed: ${e.message}")
            emptyList()
        }
    }

    fun hasEvent(eventId: String): Boolean {
        return try {
            box.query(EventEntity_.eventId.equal(eventId))
                .build()
                .use { it.count() > 0 }
        } catch (e: Exception) {
            false
        }
    }

    fun getEvent(eventId: String): NostrEvent? {
        unsaved?.get(eventId)?.let { return it }
        return try {
            box.query(EventEntity_.eventId.equal(eventId))
                .build()
                .use { it.findFirst() }
                ?.let { listOf(it).events().firstOrNull() }
        } catch (e: Exception) {
            null
        }
    }

    fun getEventsByAuthorAndKind(pubkey: String, kind: Int, limit: Int = 100): List<NostrEvent> {
        return try {
            val entities = box.query(
                EventEntity_.pubkey.equal(pubkey)
                    .and(EventEntity_.kind.equal(kind))
            )
                .order(EventEntity_.createdAt, io.objectbox.query.QueryBuilder.DESCENDING)
                .build()
                .use { it.find(0, limit.toLong()) }
            entities.events().withUnsaved(limit) { it.kind == kind && it.pubkey == pubkey }
        } catch (e: Exception) {
            Log.w("EventPersistence", "getEventsByAuthorAndKind failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * All persisted events of a [kind], newest first, bounded by [limit]. Cheap
     * — `kind` is `@Index`. Used by recipe search to filter the FULL persisted
     * catalog (kind 30023) rather than only the recipes in the grid window.
     */
    fun getEventsByKind(kind: Int, limit: Int = 1000): List<NostrEvent> {
        return try {
            box.query(EventEntity_.kind.equal(kind))
                .order(EventEntity_.createdAt, io.objectbox.query.QueryBuilder.DESCENDING)
                .build()
                .use { it.find(0, limit.toLong()) }
                .events()
                .withUnsaved(limit) { it.kind == kind }
        } catch (e: Exception) {
            Log.w("EventPersistence", "getEventsByKind failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * Persisted events of a [kind] whose serialized tags carry an uppercase `E`
     * naming [rootId], newest first, bounded by [limit]. Matching on the root
     * inside the query — kind is `@Index`, the needle narrows the rest — so an
     * old thread isn't missed just because newer comments pushed it out of a
     * global newest-N kind scan. Event ids are lowercase hex, so the
     * no-spaces JSON serialization makes `"E","<id>"` a stable needle; callers
     * re-verify with the parsed tag (a substring match can't distinguish a
     * real root-scope tag from an exotic lookalike).
     */
    fun getEventsByKindAndRootETag(kind: Int, rootId: String, limit: Int = 500): List<NostrEvent> {
        if (rootId.isEmpty()) return emptyList()
        return try {
            box.query(
                EventEntity_.kind.equal(kind)
                    .and(EventEntity_.tags.contains("\"E\",\"$rootId\""))
            )
                .order(EventEntity_.createdAt, io.objectbox.query.QueryBuilder.DESCENDING)
                .build()
                .use { it.find(0, limit.toLong()) }
                .events()
                .withUnsaved(limit) { event -> event.kind == kind && event.tags.any { it.size >= 2 && it[0] == "E" && it[1] == rootId } }
        } catch (e: Exception) {
            Log.w("EventPersistence", "getEventsByKindAndRootETag failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * All persisted events across several [kinds], newest first, bounded by [limit].
     * Cheap — `kind` is `@Index`. Used by the OnlyFood cache-first paint to pull
     * persisted kind 1/6/1068 events for the food feed.
     */
    fun getEventsByKinds(kinds: IntArray, limit: Int = 500): List<NostrEvent> {
        if (kinds.isEmpty()) return emptyList()
        return try {
            box.query(EventEntity_.kind.oneOf(kinds))
                .order(EventEntity_.createdAt, io.objectbox.query.QueryBuilder.DESCENDING)
                .build()
                .use { it.find(0, limit.toLong()) }
                .events()
                .withUnsaved(limit) { it.kind in kinds }
        } catch (e: Exception) {
            Log.w("EventPersistence", "getEventsByKinds failed: ${e.message}")
            emptyList()
        }
    }

    /** Query recent notification-relevant events (kinds 1, 6, 7, 9735) for seeding NotificationRepository. */
    fun getRecentNotificationEvents(limit: Int = 500): List<NostrEvent> {
        return try {
            val entities = box.query(
                EventEntity_.kind.oneOf(intArrayOf(1, 6, 7, 9735))
            )
                .order(EventEntity_.createdAt, io.objectbox.query.QueryBuilder.DESCENDING)
                .build()
                .use { it.find(0, limit.toLong()) }
            entities.events().withUnsaved(limit) { it.kind == 1 || it.kind == 6 }
        } catch (e: Exception) {
            Log.w("EventPersistence", "getRecentNotificationEvents failed: ${e.message}")
            emptyList()
        }
    }

    /** Query all zap receipt events (kind 9735) from ObjectBox. */
    fun getZapReceipts(limit: Int = 500): List<NostrEvent> {
        return try {
            val entities = box.query(EventEntity_.kind.equal(9735))
                .order(EventEntity_.createdAt, io.objectbox.query.QueryBuilder.DESCENDING)
                .build()
                .use { it.find(0, limit.toLong()) }
            entities.events()
        } catch (e: Exception) {
            Log.w("EventPersistence", "getZapReceipts failed: ${e.message}")
            emptyList()
        }
    }

    /** Removes signed posts with these [ids], except those by [except]. True when it worked. */
    fun removePosts(ids: Set<String>, except: Set<String>): Boolean = try {
        // An unsigned post is a private reply or reaction, which no relay can send again.
        for (some in ids.chunked(500)) {
            val signed: QueryCondition<EventEntity> =
                EventEntity_.eventId.oneOf(some.toTypedArray()).and(EventEntity_.sig.notEqual(""))
            val others = except.fold(signed) { all, author -> all.and(EventEntity_.pubkey.notEqual(author)) }
            box.query(others).build().use { it.remove() }
        }
        true
    } catch (e: Exception) {
        Log.w("EventPersistence", "removePosts failed: ${e.message}")
        false
    }

    /**
     * Prune old events to keep the database size bounded.
     * Never prunes the current user's own events.
     */
    fun prune(maxEvents: Long = 50_000, maxAgeDays: Int = 90) {
        try {
            val count = box.count()
            if (count <= maxEvents) return

            val cutoff = System.currentTimeMillis() / 1000 - maxAgeDays * 86400L
            onPrune(cutoff)
            val query = if (currentUserPubkey != null) {
                box.query(
                    EventEntity_.createdAt.less(cutoff)
                        .and(EventEntity_.pubkey.notEqual(currentUserPubkey))
                ).build()
            } else {
                box.query(EventEntity_.createdAt.less(cutoff)).build()
            }
            val removed = query.use { it.remove() }
            Log.d("EventPersistence", "Pruned $removed old events (total was $count)")
        } catch (e: Exception) {
            Log.w("EventPersistence", "prune failed: ${e.message}")
        }
    }

    private fun NostrEvent.toEntity(): EventEntity {
        val tagsJson = json.encodeToString(tags)
        return EventEntity(
            eventId = id,
            pubkey = pubkey,
            createdAt = created_at,
            kind = kind,
            content = content,
            tags = tagsJson,
            sig = sig
        )
    }

    companion object {
        /** Its name says which check was done, for when there is a stricter one. */
        private const val CHECKED = "saved_events_checked_1"

        // 1111 is NIP-22 comments (replies scoped to an external item or event).
        private val PERSISTED_KINDS = setOf(0, 1, 6, 7, 9735, 20, 21, 22, 1068, 6969, 30004, 30023, 1111)
    }
}
