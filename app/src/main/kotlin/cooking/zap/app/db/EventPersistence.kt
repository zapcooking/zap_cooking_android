package cooking.zap.app.db

import android.util.Log
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.MuteRepository
import io.objectbox.Box
import io.objectbox.query.QueryBuilder.StringOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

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

class EventPersistence(
    var currentUserPubkey: String?,
    /** Told the cutoff, in seconds, just before [prune] deletes everything older. */
    private val onPrune: (Long) -> Unit = {},
) {
    private val box: Box<EventEntity> = WispObjectBox.store.boxFor(EventEntity::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeChannel = Channel<NostrEvent>(Channel.BUFFERED)

    init {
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

    fun shouldPersist(event: NostrEvent): Boolean {
        // Always persist user's own events
        if (event.pubkey == currentUserPubkey) return true
        // Persist notes (kind 1), profiles (kind 0), reactions (kind 7), zap receipts (kind 9735)
        return event.kind in PERSISTED_KINDS
    }

    /**
     * Event ids are unique in the box, and one that is already there makes the whole
     * batch fail. Leave those out, so the new ones are still stored.
     */
    private fun write(events: List<NostrEvent>) {
        WispObjectBox.store.runInTx {
            val new = events.associateBy { it.id }
            val stored = box.query(EventEntity_.eventId.oneOf(new.keys.toTypedArray())).build()
                .use { query -> query.find().mapTo(HashSet()) { it.eventId } }
            box.put(new.values.filter { it.id !in stored }.map { it.toEntity() })
        }
    }

    /** Like [persistEvent], but returns once they are stored. Not for the main thread. */
    fun persistNow(events: List<NostrEvent>) {
        val now = System.currentTimeMillis() / 1000
        // The same future-date rule as EventRepository.cacheEvent.
        val keep = events.filter { shouldPersist(it) && it.created_at <= now + 30 }
        if (keep.isNotEmpty()) write(keep)
    }

    fun persistEvent(event: NostrEvent) {
        if (!shouldPersist(event)) return
        writeChannel.trySend(event)
    }

    fun seedCache(limit: Int = 2000): List<NostrEvent> {
        return try {
            val entities = box.query()
                .order(EventEntity_.createdAt, io.objectbox.query.QueryBuilder.DESCENDING)
                .build()
                .use { it.find(0, limit.toLong()) }
            entities.mapNotNull { it.toNostrEvent() }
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
            entities.mapNotNull { it.toNostrEvent() }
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
            entities.mapNotNull { it.toNostrEvent() }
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
        return try {
            box.query(EventEntity_.eventId.equal(eventId))
                .build()
                .use { it.findFirst() }
                ?.toNostrEvent()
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
            entities.mapNotNull { it.toNostrEvent() }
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
                .mapNotNull { it.toNostrEvent() }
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
                .mapNotNull { it.toNostrEvent() }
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
                .mapNotNull { it.toNostrEvent() }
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
            entities.mapNotNull { it.toNostrEvent() }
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
            entities.mapNotNull { it.toNostrEvent() }
        } catch (e: Exception) {
            Log.w("EventPersistence", "getZapReceipts failed: ${e.message}")
            emptyList()
        }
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
        // 1111 is NIP-22 comments (replies scoped to an external item or event).
        private val PERSISTED_KINDS = setOf(0, 1, 6, 7, 9735, 20, 21, 22, 1068, 6969, 30004, 30023, 1111)
    }
}
