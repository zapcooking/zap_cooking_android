package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.report.ReportedPosts
import java.io.File
import kotlin.concurrent.thread

/**
 * Which posts their authors deleted. Only the author of a post can delete it: a request by anyone
 * else is kept too, since the post may not have arrived yet, but it changes nothing.
 *
 * @param reported what was reported on this phone. Answered here too, so what skips deleted posts skips these.
 * @param ownAccounts the accounts on this phone.
 * @param isFollowed whether the member follows someone, see [DeletionSigners].
 */
class DeletedEventsRepository(
    private val context: Context,
    private var pubkeyHex: String? = null,
    val reported: ReportedPosts? = null,
    private val ownAccounts: () -> Set<String> = { emptySet() },
    private val isFollowed: (String) -> Boolean = { false },
) {
    private var prefs: SharedPreferences =
        context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)

    private var signers = signersOf(pubkeyHex)
    /**
     * What earlier versions saved: ids of deleted posts, without who asked. They stay as
     * they are and count only for posts by accounts on this phone, so that what a member deleted
     * stays deleted.
     */
    private var oldIds: Set<String> = emptySet()
    // coord -> the created_at of the newest deletion seen for it. Per NIP-09 a
    // deletion only voids events with created_at <= that time, so a newer
    // replaceable event for the same address legitimately revives it (e.g. a
    // re-create from the web or another device). Callers that want the old
    // permanent-tombstone behavior simply omit the timestamp (defaults to MAX).
    private var deletedAddresses = HashMap<String, Long>()
    // Private replies removed from this phone. No relay heard about it, so this is the only record,
    // and it stays when another account is opened.
    @Volatile private var deletedHere: Set<String> = emptySet()

    init {
        loadFromPrefs()
    }

    /** [signer] asked for the posts [ids] to be deleted. */
    fun markDeleted(ids: Collection<String>, signer: String) = signers.add(ids, signer)

    /**
     * Whether the author of [event] deleted it by its id, or it was removed from or reported on this
     * phone. For an addressable event see [isEventDeleted].
     */
    fun isDeleted(event: NostrEvent): Boolean =
        signers.has(event.id, event.pubkey) || (event.id in oldIds && isOwnAccount(event.pubkey)) ||
            isDeletedHere(event.id) || reported?.isHidden(event.id) == true

    /** [isDeleted], and also any edit of a post reported on this phone. */
    fun isDeletedOrReported(event: NostrEvent): Boolean =
        isDeleted(event) || reported?.isHidden(event) == true

    /** Whether this account asked for it, for when there is only an id. */
    fun isDeletedByMe(eventId: String): Boolean = pubkeyHex?.let { signers.has(eventId, it) } == true

    /** Remember a private reply as deleted. Its id must not go to a relay later on either. */
    @Synchronized
    fun markDeletedHere(eventId: String) {
        deletedHere = deletedHere + eventId
        prefs.edit().putStringSet(KEY_DELETED_HERE, deletedHere).apply()
    }

    fun isDeletedHere(eventId: String): Boolean = eventId in deletedHere

    private fun isOwnAccount(pubkey: String) = pubkey == pubkeyHex || pubkey in ownAccounts()

    /**
     * Hands over the ids saved by older versions, with the accounts on this phone, once.
     * [remove] takes other people's posts with these ids out of the database: they were hidden
     * so far, and without this they would all come back at once. One that is still on a relay
     * can come back later.
     */
    fun removeOldOnce(remove: (ids: Set<String>, except: Set<String>) -> Boolean) {
        if (oldIds.isEmpty() || prefs.getBoolean(OLD_REMOVED, false)) return
        if (remove(oldIds, ownAccounts() + listOfNotNull(pubkeyHex))) prefs.edit().putBoolean(OLD_REMOVED, true).apply()
    }

    /**
     * Mark an addressable event coordinate as deleted as of [deletedAt] (the
     * deletion event's created_at). Keeps the newest deletion time seen. Coord
     * format: "kind:pubkey:dTag". Omit [deletedAt] to tombstone permanently.
     */
    fun markDeletedAddress(coord: String, deletedAt: Long = Long.MAX_VALUE) {
        val prev = deletedAddresses[coord]
        if (prev == null || deletedAt > prev) {
            deletedAddresses[coord] = deletedAt
            saveAddressesToPrefs()
        }
    }

    fun markDeletedAddress(kind: Int, pubkey: String, dTag: String, deletedAt: Long = Long.MAX_VALUE) =
        markDeletedAddress(addressCoord(kind, pubkey, dTag), deletedAt)

    /** Lift a tombstone — used when an addressable event is deliberately
     *  (re)published locally for the same coordinate, superseding a prior delete. */
    fun unmarkDeletedAddress(coord: String) {
        if (deletedAddresses.remove(coord) != null) saveAddressesToPrefs()
    }

    fun unmarkDeletedAddress(kind: Int, pubkey: String, dTag: String) =
        unmarkDeletedAddress(addressCoord(kind, pubkey, dTag))

    fun isAddressDeleted(coord: String): Boolean = deletedAddresses.containsKey(coord)

    fun isAddressDeleted(kind: Int, pubkey: String, dTag: String): Boolean =
        deletedAddresses.containsKey(addressCoord(kind, pubkey, dTag))

    /**
     * The created_at of the newest deletion recorded for [coord], or null if the
     * coordinate has never been deleted. Compare an inbound event's created_at
     * against this: suppress only when `event.created_at <= deletionTime`.
     */
    fun deletionTimeForAddress(coord: String): Long? = deletedAddresses[coord]

    fun deletionTimeForAddress(kind: Int, pubkey: String, dTag: String): Long? =
        deletedAddresses[addressCoord(kind, pubkey, dTag)]

    /** Check whether an event should be treated as deleted. For addressable events (30000-39999),
     *  derive the coord from the event's own d-tag and honor the deletion timestamp. */
    fun isEventDeleted(event: NostrEvent): Boolean {
        if (isDeletedOrReported(event)) return true
        return isDeletedByAddress(event)
    }

    /**
     * Whether its author deleted the address of [event], an addressable event, at or after its
     * date. Used for grocery lists and planned weeks, whose deletions name the address.
     */
    fun isDeletedByAddress(event: NostrEvent): Boolean {
        if (event.kind !in 30000..39999) return false
        val dTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: ""
        val deletionTime = deletedAddresses[addressCoord(event.kind, event.pubkey, dTag)]
        return deletionTime != null && event.created_at <= deletionTime
    }

    /** Another account is used now. What was saved for the one before stays. */
    fun reload(pubkeyHex: String?) {
        this.pubkeyHex = pubkeyHex
        prefs = context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
        signers = signersOf(pubkeyHex)
        loadFromPrefs()
    }

    private fun signersOf(pubkeyHex: String?) = DeletionSigners(
        File(context.filesDir, prefsName(pubkeyHex) + ".txt"), isOwn = ::isOwnAccount, isFollowed = isFollowed,
    )

    private fun saveAddressesToPrefs() {
        prefs.edit()
            .putStringSet("deleted_event_address_times", encodeAddressTimes(deletedAddresses))
            .apply()
    }

    private fun loadFromPrefs() {
        oldIds = prefs.getStringSet("deleted_event_ids", null)?.toHashSet().orEmpty()
        deletedHere = prefs.getStringSet(KEY_DELETED_HERE, null)?.toSet().orEmpty()
        thread(name = "deletion-requests") { signers.load() }
        val timed = prefs.getStringSet("deleted_event_address_times", null)
        deletedAddresses = if (timed != null) {
            decodeAddressTimes(timed)
        } else {
            // Legacy migration: the old format was a bare coord set with no
            // timestamp — treat those as permanent tombstones (MAX).
            migrateLegacyAddresses(prefs.getStringSet("deleted_event_addresses", null))
        }
    }

    companion object {
        private const val KEY_DELETED_HERE = "deleted_here_ids"
        private const val OLD_REMOVED = "old_ids_removed"

        fun addressCoord(kind: Int, pubkey: String, dTag: String): String = "$kind:$pubkey:$dTag"

        /**
         * Serialize the coord→deletion-time map to a flat string set for
         * SharedPreferences. Each entry is `"<deletedAt>:<coord>"`; the timestamp
         * is a decimal Long (never contains ':'), so [decodeAddressTimes] can
         * recover the coord by splitting on the first ':' even though the coord
         * itself ("kind:pubkey:dTag") contains colons.
         */
        fun encodeAddressTimes(addresses: Map<String, Long>): Set<String> =
            addresses.entries.mapTo(HashSet()) { "${it.value}:${it.key}" }

        /** Inverse of [encodeAddressTimes]. Malformed entries are skipped. */
        fun decodeAddressTimes(entries: Set<String>): HashMap<String, Long> {
            val map = HashMap<String, Long>()
            for (entry in entries) {
                val sep = entry.indexOf(':')
                if (sep <= 0) continue
                val ts = entry.substring(0, sep).toLongOrNull() ?: continue
                map[entry.substring(sep + 1)] = ts
            }
            return map
        }

        /** Migrate the legacy bare-coord set (no timestamps) to permanent tombstones. */
        fun migrateLegacyAddresses(legacy: Set<String>?): HashMap<String, Long> =
            HashMap(legacy?.associateWith { Long.MAX_VALUE } ?: emptyMap())

        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_deleted_events_$pubkeyHex" else "wisp_deleted_events"
    }
}
