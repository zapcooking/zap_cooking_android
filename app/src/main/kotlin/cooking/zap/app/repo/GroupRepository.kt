package cooking.zap.app.repo

import android.content.Context
import cooking.zap.app.db.GroupPersistence
import cooking.zap.app.db.WispObjectBox
import cooking.zap.app.nostr.Nip29
import cooking.zap.app.nostr.SimpleGroupEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

data class GroupMessage(
    val id: String,
    val senderPubkey: String,
    val content: String,
    val createdAt: Long,
    val replyToId: String? = null,
    val reactions: Map<String, List<String>> = emptyMap(),  // emoji → list of reactor pubkeys
    val emojiTags: Map<String, String> = emptyMap()  // shortcode → URL from event's emoji tags
)

data class GroupPreview(
    val metadata: Nip29.GroupMetadata?,
    val members: List<String>
)

data class GroupRoom(
    val groupId: String,
    val relayUrl: String,
    val metadata: Nip29.GroupMetadata?,
    val messages: List<GroupMessage>,
    val lastMessageAt: Long,
    val admins: List<String> = emptyList(),
    val members: List<String> = emptyList(),
    val reactionEmojiUrls: Map<String, String> = emptyMap()  // shortcode → URL for custom emoji reactions
)

/**
 * Whether [me] gets an admin's buttons in [room]: only when the relay's admin list names them.
 * A room [me] created in this session shows them until that list arrives.
 */
internal fun canManageRoom(room: GroupRoom?, me: String?, createdHere: Boolean): Boolean =
    room != null && me != null && (me in room.admins || (createdHere && room.admins.isEmpty()))

class GroupRepository(private val context: Context, pubkeyHex: String? = null) {
    private var prefs = context.getSharedPreferences("group_rooms_${pubkeyHex ?: "anon"}", Context.MODE_PRIVATE)
    private var ownerPubkey: String? = pubkeyHex
    private val persistence: GroupPersistence? = if (WispObjectBox.isInitialized) GroupPersistence() else null
    private val rooms = ConcurrentHashMap<String, GroupRoom>()
    private val seenMessages = ConcurrentHashMap.newKeySet<String>()

    /**
     * Guards every compound read-modify-write of [rooms] (messages, reactions,
     * metadata, admins, members, add/remove, clear). The relay collector
     * (Dispatchers.Default) and optimistic local sends (also Default / Main) both
     * mutate `rooms[key]`, so a bare ConcurrentHashMap get-then-put can lose updates
     * (last-writer-wins) or corrupt ordering. All mutators must hold this lock so they
     * can't race each other; reads stay lock-free on the ConcurrentHashMap.
     * Critical sections are short (a list copy + trim at most).
     */
    private val roomsLock = Any()
    /**
     * Held while the account's list is changed, and while the account itself changes. Taken before
     * [roomsLock], never inside it.
     */
    private val listLock = Any()
    /** False from [clear] until [reload] has loaded an account: until then there is no list here to save or send. */
    private var loaded = true

    private val _joinedGroups = MutableStateFlow<List<GroupRoom>>(emptyList())
    val joinedGroups: StateFlow<List<GroupRoom>> = _joinedGroups

    /** Set of "relayUrl|groupId" keys for groups with notifications enabled. */
    private val _notifiedGroups = MutableStateFlow<Set<String>>(emptySet())
    val notifiedGroups: StateFlow<Set<String>> = _notifiedGroups

    /** Map of "relayUrl|groupId" → last-seen message ID. */
    private val lastSeenMessageIds = ConcurrentHashMap<String, String>()

    /** Set of "relayUrl|groupId" keys that have unread messages. */
    private val _unreadGroups = MutableStateFlow<Set<String>>(emptySet())
    val unreadGroups: StateFlow<Set<String>> = _unreadGroups

    init {
        loadPersistedGroups()
        loadNotificationState()
    }

    private fun roomKey(relayUrl: String, groupId: String) = "$relayUrl|$groupId"

    private fun loadPersistedGroups() {
        val stored = prefs.getStringSet("rooms", emptySet()) ?: emptySet()
        // The first start of 1.10.2: these are compared with the published list once.
        if (ownerPubkey != null && !prefs.contains(TO_COMPARE)) {
            prefs.edit().putStringSet(TO_COMPARE, (stored + offPhone()).toMutableSet()).apply()
        }

        // Load persisted metadata + messages from ObjectBox, keyed by "relayUrl|groupId"
        val storedRooms = if (persistence != null && ownerPubkey != null) {
            persistence.loadRooms(ownerPubkey!!).associateBy { roomKey(it.relayUrl, it.groupId) }
        } else emptyMap()

        for (entry in stored) {
            val parts = entry.split("|", limit = 2)
            if (parts.size == 2) {
                val relayUrl = parts[0]
                val groupId = parts[1]
                val key = roomKey(relayUrl, groupId)
                val persisted = storedRooms[key]

                val metadata = when {
                    persisted != null && (persisted.name != null || persisted.picture != null) ->
                        Nip29.GroupMetadata(groupId, persisted.name, persisted.picture,
                            persisted.about, persisted.settings)
                    else -> {
                        // Fall back to locally-stored name in SharedPreferences
                        val localName = prefs.getString("local_name_$key", null)
                        if (!localName.isNullOrEmpty()) {
                            Nip29.GroupMetadata(groupId, localName, null, null, persisted?.settings)
                        } else null
                    }
                }

                synchronized(roomsLock) {
                    // Seed dedup set from persisted messages so we don't re-add on relay replay
                    persisted?.messages?.forEach { seenMessages.add(it.id) }

                    rooms[key] = GroupRoom(
                        groupId = groupId,
                        relayUrl = relayUrl,
                        metadata = metadata,
                        messages = persisted?.messages ?: emptyList(),
                        lastMessageAt = persisted?.lastMessageAt ?: 0L,
                        admins = persisted?.admins ?: emptyList(),
                        members = persisted?.members ?: emptyList()
                    )
                }
            }
        }
        emit()
    }

    /** Rooms this account took off this phone without leaving them, as "relayUrl|groupId". */
    private fun offPhone(): Set<String> = prefs.getStringSet(OFF_PHONE, emptySet()) ?: emptySet()

    /** Another app may write the relay's address in the member's list a little differently. */
    private fun offPhoneAs(relayUrl: String, groupId: String): String? = offPhone().firstOrNull {
        val (relay, id) = it.split("|", limit = 2)
        id == groupId && relay.trimEnd('/').equals(relayUrl.trimEnd('/'), ignoreCase = true)
    }

    /**
     * The rooms this account took off this phone: relay, id and name. They are still on the member's
     * own list, which must neither bring them back here nor lose them.
     */
    fun roomsOffPhone(): List<Triple<String, String, String?>> = offPhone().map {
        val (relay, id) = it.split("|", limit = 2)
        Triple(relay, id, prefs.getString(OFF_PHONE_NAME + it, null))
    }

    fun isOffPhone(relayUrl: String, groupId: String): Boolean = offPhoneAs(relayUrl, groupId) != null

    /** Take a room off this phone, until the member joins it again here. */
    fun takeOffPhone(relayUrl: String, groupId: String) = whenLoaded {
        val room = getRoom(relayUrl, groupId) ?: return@whenLoaded
        val key = roomKey(relayUrl, groupId)
        // First, so a list that is made right now has the room either way.
        prefs.edit().putStringSet(OFF_PHONE, offPhone() + key).putString(OFF_PHONE_NAME + key, room.metadata?.name).apply()
        dropRoom(relayUrl, groupId)
    }

    /** Whether rooms an earlier version saved for [pubkey] still have to be compared with their published list. */
    fun hasOldRooms(pubkey: String): Boolean {
        var some = false
        ifListOf(pubkey) { some = !prefs.getStringSet(TO_COMPARE, null).isNullOrEmpty() }
        return some
    }

    private fun sameRoom(key: String): String {
        val (relay, id) = key.split("|", limit = 2).takeIf { it.size == 2 } ?: return key
        return "${relay.trimEnd('/').lowercase()}|$id"
    }

    /**
     * Take the old rooms out that aren't in [published], [pubkey]'s own list, and that one of
     * [others] has here as well. What's known of them stays on this phone, in the [SetAsideFile].
     */
    fun compareOldRooms(pubkey: String, published: List<SimpleGroupEntry>, others: Set<String>): SetAside {
        var result = SetAside.FAILED
        ifListOf(pubkey) {
            val theirs = published.mapTo(HashSet()) { sameRoom(roomKey(it.relayUrl, it.groupId)) }
            val elsewhere = others.flatMapTo(HashSet()) { other ->
                val file = context.getSharedPreferences("group_rooms_$other", Context.MODE_PRIVATE)
                (file.getStringSet("rooms", null).orEmpty() + file.getStringSet(OFF_PHONE, null).orEmpty()).map(::sameRoom)
            }
            // Without the ones they left in the meantime.
            val here = (getJoinedGroupKeys().map { (relay, id) -> roomKey(relay, id) } + offPhone()).toSet()
            val old = prefs.getStringSet(TO_COMPARE, null).orEmpty().filter { it in here }
            val another = old.filter { sameRoom(it) !in theirs && sameRoom(it) in elsewhere }
            if (another.isNotEmpty()) {
                val aside = context.getSharedPreferences(SetAsideFile.name(pubkey), Context.MODE_PRIVATE)
                if (!SetAsideFile.keep(aside, mapOf("rooms" to another.toSet()))) return@ifListOf
                for (key in another) {
                    val (relayUrl, groupId) = key.split("|", limit = 2)
                    setNotified(relayUrl, groupId, false)
                    removeGroup(relayUrl, groupId)
                }
            }
            prefs.edit().putStringSet(TO_COMPARE, mutableSetOf()).apply()
            result = if (another.isEmpty()) SetAside.EMPTY else SetAside.KEPT
        }
        return result
    }

    private fun forgetOffPhone(relayUrl: String, groupId: String) {
        val key = offPhoneAs(relayUrl, groupId) ?: return
        prefs.edit().putStringSet(OFF_PHONE, offPhone() - key).remove(OFF_PHONE_NAME + key).apply()
    }

    /** Add a room from the member's own list, unless they took it off this phone. */
    fun addFromList(relayUrl: String, groupId: String, name: String?) = whenLoaded {
        if (!isOffPhone(relayUrl, groupId)) add(relayUrl, groupId, localName = name)
    }

    /** Add a room the member joined, made or opened. It doesn't have to be compared any more. */
    fun addGroup(relayUrl: String, groupId: String, localName: String? = null) = whenLoaded {
        val key = sameRoom(roomKey(relayUrl, groupId))
        val old = prefs.getStringSet(TO_COMPARE, null).orEmpty()
        if (old.any { sameRoom(it) == key }) {
            prefs.edit().putStringSet(TO_COMPARE, old.filter { sameRoom(it) != key }.toMutableSet()).apply()
        }
        add(relayUrl, groupId, localName)
    }

    private fun add(relayUrl: String, groupId: String, localName: String?) {
        forgetOffPhone(relayUrl, groupId)
        val key = roomKey(relayUrl, groupId)
        val metadata = if (!localName.isNullOrEmpty()) {
            Nip29.GroupMetadata(groupId, localName, null, null)
        } else null
        val room = GroupRoom(groupId, relayUrl, metadata, emptyList(), 0L)
        val currentRoom = synchronized(roomsLock) {
            rooms.putIfAbsent(key, room)
            rooms[key] ?: room
        }
        persistRooms()
        if (!localName.isNullOrEmpty()) {
            prefs.edit().putString("local_name_$key", localName).apply()
        }
        ownerPubkey?.let { persistence?.upsertRoomMeta(it, currentRoom) }
        emit()
    }

    fun removeGroup(relayUrl: String, groupId: String) = whenLoaded {
        forgetOffPhone(relayUrl, groupId)
        dropRoom(relayUrl, groupId)
    }

    /** Messages of the member's own were removed with their room, so they aren't sent any more either. */
    @Volatile var onOwnRemoved: (ids: List<String>) -> Unit = {}

    private fun dropRoom(relayUrl: String, groupId: String) {
        val key = roomKey(relayUrl, groupId)
        val room = synchronized(roomsLock) { rooms.remove(key) }
        onOwnRemoved(room?.messages.orEmpty().filter { it.senderPubkey == ownerPubkey }.map { it.id })
        prefs.edit().remove("local_name_$key").apply()
        persistRooms()
        ownerPubkey?.let { persistence?.deleteRoom(it, relayUrl, groupId) }
        emit()
    }

    fun updateMetadata(relayUrl: String, groupId: String, metadata: Nip29.GroupMetadata) = whenLoaded {
        val key = roomKey(relayUrl, groupId)
        val updated = synchronized(roomsLock) {
            val existing = rooms[key] ?: GroupRoom(groupId, relayUrl, null, emptyList(), 0L)
            val mergedName = metadata.name?.takeIf { it.isNotEmpty() } ?: existing.metadata?.name
            val u = existing.copy(metadata = metadata.copy(name = mergedName))
            rooms[key] = u
            u
        }
        ownerPubkey?.let { persistence?.upsertRoomMeta(it, updated) }
        emit()
    }

    /**
     * Show an admin's edit before the relay's new record arrives. Blank fields weren't edited.
     * The settings stay as they are, also when they aren't known.
     */
    fun applyEdit(relayUrl: String, groupId: String, name: String, about: String, picture: String) {
        val key = roomKey(relayUrl, groupId)
        val updated = synchronized(roomsLock) {
            val existing = rooms[key] ?: return
            val shown = existing.metadata ?: Nip29.GroupMetadata(groupId, null, null, null)
            val u = existing.copy(metadata = shown.copy(
                name = name.trim().ifEmpty { shown.name },
                about = about.trim().ifEmpty { shown.about },
                picture = picture.trim().ifEmpty { shown.picture }
            ))
            rooms[key] = u
            u
        }
        ownerPubkey?.let { persistence?.upsertRoomMeta(it, updated) }
        emit()
    }

    fun updateAdmins(relayUrl: String, groupId: String, admins: List<String>) {
        val key = roomKey(relayUrl, groupId)
        val updated = synchronized(roomsLock) {
            val existing = rooms[key] ?: return
            val u = existing.copy(admins = admins)
            rooms[key] = u
            u
        }
        ownerPubkey?.let { persistence?.upsertRoomMeta(it, updated) }
        emit()
    }

    fun updateMembers(relayUrl: String, groupId: String, members: List<String>) {
        val key = roomKey(relayUrl, groupId)
        val updated = synchronized(roomsLock) {
            val existing = rooms[key] ?: return
            val u = existing.copy(members = members)
            rooms[key] = u
            u
        }
        ownerPubkey?.let { persistence?.upsertRoomMeta(it, updated) }
        emit()
    }

    /** @param unsent the room's relay doesn't have it yet. It's saved with [markSent]. */
    fun addMessage(relayUrl: String, groupId: String, message: GroupMessage, unsent: Boolean = false) {
        val key = roomKey(relayUrl, groupId)
        synchronized(roomsLock) {
            if (!seenMessages.add(message.id)) return
            val existing = rooms[key] ?: return
            val merged = insertByCreatedAt(existing.messages, message)
            // Bound the in-memory list (newest kept). Full history stays in ObjectBox;
            // this only caps the Compose-facing list so a high-volume room can't grow
            // memory without limit.
            val capped = if (merged.size > MAX_ROOM_MESSAGES) merged.takeLast(MAX_ROOM_MESSAGES) else merged
            rooms[key] = existing.copy(
                messages = capped,
                lastMessageAt = maxOf(existing.lastMessageAt, message.createdAt)
            )
            // Bound the dedup set: clear + reseed from the messages still retained so it
            // can't grow forever. A trimmed-then-replayed old message may re-enter once
            // before being re-trimmed — rare and harmless.
            if (seenMessages.size > MAX_SEEN_MESSAGES) {
                seenMessages.clear()
                rooms.values.forEach { r -> r.messages.forEach { seenMessages.add(it.id) } }
            }
        }
        if (!unsent) ownerPubkey?.let { persistence?.queueMessage(it, relayUrl, groupId, message) }
        // Update unread state for notified groups
        if (key in _notifiedGroups.value) {
            val lastSeen = lastSeenMessageIds[key]
            if (unsent) {
                // One that is shown again after a restart can be the last one that was seen.
                if (lastSeen == message.id && rooms[key]?.messages?.lastOrNull()?.id == lastSeen) {
                    _unreadGroups.value = _unreadGroups.value - key
                }
            } else if (lastSeen == null || lastSeen != message.id) {
                _unreadGroups.value = _unreadGroups.value + key
            }
        }
        emit()
    }

    /** The room's relay has a message that was added as unsent. */
    fun markSent(relayUrl: String, groupId: String, messageId: String) {
        val message = getRoom(relayUrl, groupId)?.messages?.firstOrNull { it.id == messageId } ?: return
        ownerPubkey?.let { persistence?.queueMessage(it, relayUrl, groupId, message) }
    }

    /** The member deletes an unsent message from the phone. */
    fun deleteUnsent(relayUrl: String, groupId: String, messageId: String) {
        val key = roomKey(relayUrl, groupId)
        synchronized(roomsLock) {
            val room = rooms[key] ?: return
            rooms[key] = room.copy(messages = room.messages.filter { it.id != messageId })
        }
        emit()
    }

    fun addReaction(relayUrl: String, groupId: String, messageId: String, reactorPubkey: String, emoji: String, emojiUrl: String? = null) {
        val key = roomKey(relayUrl, groupId)
        val changed = synchronized(roomsLock) {
            var existing = rooms[key] ?: return
            if (emojiUrl != null) {
                val shortcode = emoji.removeSurrounding(":")
                existing = existing.copy(reactionEmojiUrls = existing.reactionEmojiUrls + (shortcode to emojiUrl))
            }
            val msgIndex = existing.messages.indexOfFirst { it.id == messageId }
            if (msgIndex < 0) {
                if (emojiUrl != null) { rooms[key] = existing; true } else false
            } else {
                val msg = existing.messages[msgIndex]
                val current = msg.reactions[emoji] ?: emptyList()
                if (reactorPubkey in current) {
                    false
                } else {
                    val updatedMsg = msg.copy(reactions = msg.reactions + (emoji to (current + reactorPubkey)))
                    val updatedMessages = existing.messages.toMutableList().also { it[msgIndex] = updatedMsg }
                    rooms[key] = existing.copy(messages = updatedMessages)
                    true
                }
            }
        }
        if (changed) emit()
    }

    /**
     * Insert [message] into an already-ascending-by-createdAt list, returning a new
     * list. Replaces a full O(n log n) re-sort on every message: chat messages almost
     * always arrive newest-last, so the common path is a tail append; only out-of-order
     * arrivals walk back to find the slot. The O(n) copy is unavoidable — Compose diffs
     * an immutable snapshot.
     */
    private fun insertByCreatedAt(messages: List<GroupMessage>, message: GroupMessage): List<GroupMessage> {
        if (messages.isEmpty() || message.createdAt >= messages.last().createdAt) {
            return messages + message
        }
        val result = ArrayList<GroupMessage>(messages.size + 1)
        var inserted = false
        for (m in messages) {
            if (!inserted && message.createdAt < m.createdAt) {
                result.add(message)
                inserted = true
            }
            result.add(m)
        }
        if (!inserted) result.add(message)
        return result
    }

    fun getRoom(relayUrl: String, groupId: String): GroupRoom? = rooms[roomKey(relayUrl, groupId)]

    /** Look up the relay URL for a group by its ID alone. Returns null if not joined. */
    fun getRelayForGroup(groupId: String): String? =
        rooms.values.firstOrNull { it.groupId == groupId }?.relayUrl

    data class GroupMessageInfo(
        val content: String?,
        val groupName: String?,
        val relayUrl: String?,
        val emojiTags: Map<String, String> = emptyMap()
    )

    /** Look up a message and its room context by group ID and message ID. */
    fun findGroupMessage(groupId: String, messageId: String): GroupMessageInfo? {
        val room = rooms.values.firstOrNull { it.groupId == groupId } ?: return null
        val message = room.messages.firstOrNull { it.id == messageId }
        return GroupMessageInfo(
            content = message?.content,
            groupName = room.metadata?.name ?: groupId,
            relayUrl = room.relayUrl,
            emojiTags = message?.emojiTags ?: emptyMap()
        )
    }

    fun getJoinedGroupKeys(): List<Pair<String, String>> =
        rooms.values.map { Pair(it.relayUrl, it.groupId) }

    // --- Notification subscription & unread tracking ---

    fun isNotified(relayUrl: String, groupId: String): Boolean =
        roomKey(relayUrl, groupId) in _notifiedGroups.value

    fun setNotified(relayUrl: String, groupId: String, enabled: Boolean) = whenLoaded {
        val key = roomKey(relayUrl, groupId)
        val current = _notifiedGroups.value.toMutableSet()
        if (enabled) current.add(key) else {
            current.remove(key)
            _unreadGroups.value = _unreadGroups.value - key
        }
        _notifiedGroups.value = current
        prefs.edit().putStringSet("notified_groups", current).apply()
    }

    /** Returns the set of (relayUrl, groupId) pairs that have notifications enabled. */
    fun getNotifiedGroupKeys(): List<Pair<String, String>> {
        return _notifiedGroups.value.mapNotNull { key ->
            val parts = key.split("|", limit = 2)
            if (parts.size == 2) Pair(parts[0], parts[1]) else null
        }
    }

    fun markRead(relayUrl: String, groupId: String) {
        val key = roomKey(relayUrl, groupId)
        val room = rooms[key] ?: return
        val lastMsg = room.messages.lastOrNull() ?: return
        lastSeenMessageIds[key] = lastMsg.id
        _unreadGroups.value = _unreadGroups.value - key
        prefs.edit().putString("last_seen_$key", lastMsg.id).apply()
    }

    fun hasUnread(relayUrl: String, groupId: String): Boolean =
        roomKey(relayUrl, groupId) in _unreadGroups.value

    private fun loadNotificationState() {
        val notified = prefs.getStringSet("notified_groups", emptySet()) ?: emptySet()
        _notifiedGroups.value = notified
        // Load last-seen message IDs and compute initial unread state
        val unread = mutableSetOf<String>()
        for (key in notified) {
            val lastSeen = prefs.getString("last_seen_$key", null)
            if (lastSeen != null) lastSeenMessageIds[key] = lastSeen
            val room = rooms[key]
            if (room != null) {
                val lastMsg = room.messages.lastOrNull()
                if (lastMsg != null && lastMsg.id != lastSeen) {
                    unread.add(key)
                }
            }
        }
        _unreadGroups.value = unread
    }

    /** Empties what is in memory. What is saved stays, and nothing is saved until [reload]. */
    fun clear() = synchronized(listLock) {
        loaded = false
        synchronized(roomsLock) {
            rooms.clear()
            seenMessages.clear()
        }
        _unreadGroups.value = emptySet()
        emit()
    }

    fun reload(newPubkey: String?) = synchronized(listLock) {
        clear()
        ownerPubkey = newPubkey
        prefs = context.getSharedPreferences("group_rooms_${newPubkey ?: "anon"}", Context.MODE_PRIVATE)
        loadPersistedGroups()
        loadNotificationState()
        loaded = true
    }

    private inline fun whenLoaded(block: () -> Unit) {
        synchronized(listLock) { if (loaded) block() }
    }

    /**
     * Run [block] only if the list here is [pubkey]'s. It stays theirs until [block] is done.
     *
     * @return whether it ran.
     */
    fun ifListOf(pubkey: String, block: () -> Unit): Boolean = synchronized(listLock) {
        (loaded && ownerPubkey == pubkey).also { if (it) block() }
    }

    private fun persistRooms() {
        val entries = rooms.values.map { "${it.relayUrl}|${it.groupId}" }.toSet()
        prefs.edit().putStringSet("rooms", entries).apply()
    }

    private fun emit() {
        _joinedGroups.value = rooms.values
            .sortedByDescending { it.lastMessageAt }
            .toList()
    }

    companion object {
        private const val OFF_PHONE = "off_phone"
        /** Rooms saved before 1.10.2 that weren't compared with the member's published list yet. */
        private const val TO_COMPARE = "rooms_to_compare"
        private const val OFF_PHONE_NAME = "off_phone_name_"
        /** Max messages retained in memory per room (newest kept). Older history stays
         *  in ObjectBox and is reloaded on open; this only bounds the live Compose list. */
        private const val MAX_ROOM_MESSAGES = 1000

        /** Max message IDs in the dedup set before it is cleared and reseeded from the
         *  currently retained messages. */
        private const val MAX_SEEN_MESSAGES = 20_000
    }
}
