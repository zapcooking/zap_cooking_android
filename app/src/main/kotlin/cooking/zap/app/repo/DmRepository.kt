package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import android.util.LruCache
import cooking.zap.app.db.DmPersistence
import cooking.zap.app.nostr.DmConversation
import cooking.zap.app.nostr.DmMessage
import cooking.zap.app.nostr.DmReaction
import cooking.zap.app.nostr.DmZap
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.wipe
import cooking.zap.app.nostr.FlatNotificationItem
import cooking.zap.app.nostr.NotificationType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class DmRepository(
    private val context: Context? = null,
    pubkeyHex: String? = null,
    private val persistence: DmPersistence? = null
) {

    companion object {
        /** Saved for a gift wrap with nothing in it that the app takes. */
        const val UNUSABLE = "unusable"

        /**
         * Stable conversation key computed from all participant pubkeys (including the
         * local user's own pubkey). Sort + join so the same set always produces the same key.
         */
        fun conversationKey(participants: List<String>): String =
            participants.toSortedSet().joinToString(",")
    }

    @Volatile private var myPubkey: String? = pubkeyHex
    private var prefs: SharedPreferences? =
        context?.getSharedPreferences("wisp_dm_${pubkeyHex ?: "anon"}", Context.MODE_PRIVATE)
    private var lastReadDmTimestamp: Long = prefs?.getLong("last_read_dm", 0L) ?: 0L
    private var latestGiftWrapTs: Long = prefs?.getLong("latest_gwrap_ts", 0L) ?: 0L
    private val lock = Any()
    // No LRU eviction — DM conversations must never be silently dropped since there's no
    // persistence layer to recover them from, and seenEvents dedup blocks re-delivery.
    private val conversations = ConcurrentHashMap<String, MutableList<DmMessage>>()
    // Stores known participants for conversations (needed for empty group convos before first message)
    private val conversationParticipants = ConcurrentHashMap<String, List<String>>()
    private val conversationKeyCache = object : LruCache<String, ByteArray>(200) {
        override fun entryRemoved(evicted: Boolean, key: String?, oldValue: ByteArray?, newValue: ByteArray?) {
            oldValue?.wipe()
        }
    }
    // Maps giftWrapId → messageId so we can merge relay URLs on duplicate receipt
    private val seenGiftWraps = ConcurrentHashMap<String, String>()
    // giftWrapId → the message as saved, when some of its reactions or zaps are hidden
    private val hiddenExtras = ConcurrentHashMap<String, DmMessage>()
    // Messages of the member's own that no relay has yet, by message id. They aren't saved.
    private val unsent: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** The member's reaction [emoji] to the message with [rumorId], sent or tried since the app started. */
    internal class OwnReaction(val rumorId: String, val emoji: String) {
        /** Who has it: one of their relays said so. */
        val reached: MutableSet<String> = ConcurrentHashMap.newKeySet()
        @Volatile var sending = true
        /** Whether the member's own copy was sent. */
        @Volatile var copied = false
        /** When the member reacted, in seconds. The same for everyone, so it's one reaction. */
        @Volatile var createdAt = System.currentTimeMillis() / 1000
        /** By person. Trying again sends the same one, so nobody gets it twice. */
        val signed = ConcurrentHashMap<String, NostrEvent>()
    }
    private val _reactionNotSent = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    /** A reaction of the member's own reached nobody, and was taken out of the chat. */
    val reactionNotSent: SharedFlow<Unit> = _reactionNotSent
    private val ownReactions = ConcurrentHashMap<Pair<String, String>, OwnReaction>()
    // Maps rumorId → (convKey, msgId) for associating 9735 receipts with DM messages
    private val rumorIdIndex = ConcurrentHashMap<String, Pair<String, String>>()
    private val dmRelayCache = LruCache<String, List<String>>(200)

    // Gift wraps a signer app still has to open. See [GiftWrapOpener].
    data class PendingGiftWrap(val event: NostrEvent, val relayUrl: String, val openedSeal: String? = null)
    private val pendingGiftWraps = mutableListOf<PendingGiftWrap>()
    private val pendingLock = Any()

    private val _conversationList = MutableStateFlow<List<DmConversation>>(emptyList())
    val conversationList: StateFlow<List<DmConversation>> = _conversationList

    private val _hasUnreadDms = MutableStateFlow(false)
    val hasUnreadDms: StateFlow<Boolean> = _hasUnreadDms

    /** Number of gift wraps waiting to be decrypted (remote signer mode). */
    private val _pendingDecryptCount = MutableStateFlow(0)
    val pendingDecryptCount: StateFlow<Int> = _pendingDecryptCount

    /** The signer app doesn't open what is waiting without asking, so it needs the member's tap. */
    private val _needsApproval = MutableStateFlow(false)
    val needsApproval: StateFlow<Boolean> = _needsApproval

    /**
     * What the signer opened that isn't saved as a message, by gift wrap id: the content, or
     * [UNUSABLE]. Kept on the phone so the signer isn't asked for it again.
     */
    private var opened: SharedPreferences? = openedFile(pubkeyHex)
    private fun openedFile(pubkey: String?) =
        pubkey?.let { context?.getSharedPreferences("wisp_dm_opened_$it", Context.MODE_PRIVATE) }

    /** Changes with every [clear], so an answer from the signer can't end up in another account. */
    @Volatile var session = 0
        private set
    private val sessionLock = Any()

    /** Only play sounds for DMs created after this timestamp (set at subscription time). */
    @Volatile var soundEligibleAfter: Long = System.currentTimeMillis() / 1000

    @Volatile var appIsActive: Boolean = true

    private val _dmReceived = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val dmReceived: SharedFlow<Unit> = _dmReceived

    private val dmNotifItems = mutableListOf<FlatNotificationItem>()
    private val dmNotifIds = mutableSetOf<String>()
    private val _dmNotifications = MutableStateFlow<List<FlatNotificationItem>>(emptyList())
    val dmNotifications: StateFlow<List<FlatNotificationItem>> = _dmNotifications

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var seeding: Job? = null

    init {
        // Seeding queries ObjectBox — dispatch off the main thread so cold-start UI isn't blocked.
        seeding = ioScope.launch { seedFromPersistence() }
    }

    /**
     * Hydrate in-memory state from disk so we don't need to re-decrypt every gift wrap on
     * each cold start. Populates [conversations], [seenGiftWraps] and [rumorIdIndex]; the
     * existing dedup in [addPendingGiftWrap] then short-circuits relay-redelivered wraps
     * before they hit the signer.
     */
    private fun seedFromPersistence() {
        val owner = myPubkey ?: return
        val p = persistence ?: return
        seed(p.loadAll(owner))
    }

    /**
     * Conversations with an account the app blocks stay hidden, as do its reactions and zaps.
     * Nothing is removed from the phone; see [forSaving].
     */
    internal fun seed(loaded: List<Pair<String, DmMessage>>) {
        if (loaded.isEmpty()) return
        var newestSeen = 0L
        synchronized(lock) {
            for ((convKey, saved) in loaded) {
                if (seenGiftWraps.containsKey(saved.giftWrapId)) continue
                seenGiftWraps[saved.giftWrapId] = saved.id
                if ((saved.participants + saved.senderPubkey).any { MuteRepository.isAppBlocked(it) }) continue
                val msg = saved.copy(
                    reactions = saved.reactions.filterNot { MuteRepository.isAppBlocked(it.authorPubkey) },
                    zaps = saved.zaps.filterNot { MuteRepository.isAppBlocked(it.zapperPubkey) },
                )
                if (msg != saved) hiddenExtras[saved.giftWrapId] = saved
                if (msg.rumorId.isNotEmpty()) {
                    rumorIdIndex[msg.rumorId] = Pair(convKey, msg.id)
                }
                if (msg.participants.isNotEmpty()) {
                    conversationParticipants[convKey] = msg.participants
                }
                val list = conversations.getOrPut(convKey) { mutableListOf() }
                list.add(msg)
                if (msg.createdAt > latestGiftWrapTs) latestGiftWrapTs = msg.createdAt
                if (msg.createdAt > newestSeen) newestSeen = msg.createdAt
                rebuildNotifItemsLocked(convKey, msg)
            }
            for ((_, list) in conversations) list.sortBy { it.createdAt }
            val sorted = dmNotifItems.sortedByDescending { it.timestamp }
            _dmNotifications.value = if (sorted.size > 200) sorted.take(200) else sorted
        }
        if (newestSeen > lastReadDmTimestamp) _hasUnreadDms.value = true
        updateConversationList()
    }

    /** [shown] with its hidden reactions and zaps put back, so saving it again doesn't erase them. */
    internal fun forSaving(shown: DmMessage): DmMessage {
        // Nor is one of the member's own saved that reached nobody: after a start it would look sent.
        val msg = shown.copy(reactions = shown.reactions.filterNot {
            it.authorPubkey == myPubkey && ownReactions[shown.rumorId to it.emoji]?.reached?.isEmpty() == true
        })
        val saved = hiddenExtras[msg.giftWrapId] ?: return msg
        return msg.copy(
            reactions = saved.reactions.filter { MuteRepository.isAppBlocked(it.authorPubkey) } + msg.reactions,
            zaps = saved.zaps.filter { MuteRepository.isAppBlocked(it.zapperPubkey) } + msg.zaps,
        )
    }

    /**
     * Rebuild incoming-DM, reaction and zap notification items for a single persisted message.
     * Caller must hold [lock]. Used only for hydration — the live `addMessage` path inlines
     * the same logic with extra audio/haptic side-effects we want to skip on cold start.
     */
    private fun rebuildNotifItemsLocked(convKey: String, msg: DmMessage) {
        val owner = myPubkey ?: return
        if (msg.senderPubkey != owner) {
            val flatId = "dm:${msg.id}"
            if (dmNotifIds.add(flatId)) {
                val peerPubkey = msg.participants.firstOrNull() ?: convKey
                dmNotifItems.add(FlatNotificationItem(
                    id = flatId,
                    type = NotificationType.DM,
                    actorPubkey = msg.senderPubkey,
                    referencedEventId = msg.id,
                    timestamp = msg.createdAt,
                    dmContent = msg.content,
                    dmPeerPubkey = peerPubkey,
                    dmRumorId = msg.rumorId.ifEmpty { null }
                ))
            }
        } else {
            // Reactions and zaps appear in the notifications screen only for the user's own messages.
            for (reaction in msg.reactions) {
                val flatId = "dmreact:${reaction.authorPubkey}:${msg.rumorId.ifEmpty { msg.id }}"
                if (dmNotifIds.add(flatId)) {
                    val peerPubkey = if (msg.participants.size > 1) convKey
                                     else msg.participants.firstOrNull() ?: convKey
                    dmNotifItems.add(FlatNotificationItem(
                        id = flatId,
                        type = NotificationType.DM_REACTION,
                        actorPubkey = reaction.authorPubkey,
                        referencedEventId = msg.rumorId.ifEmpty { msg.id },
                        timestamp = reaction.timestamp,
                        emoji = reaction.emoji,
                        dmPeerPubkey = peerPubkey
                    ))
                }
            }
            for (zap in msg.zaps) {
                val flatId = "dmzap:${zap.zapperPubkey}:${msg.rumorId.ifEmpty { msg.id }}"
                if (dmNotifIds.add(flatId)) {
                    val peerPubkey = if (msg.participants.size > 1) convKey
                                     else msg.participants.firstOrNull() ?: convKey
                    dmNotifItems.add(FlatNotificationItem(
                        id = flatId,
                        type = NotificationType.DM_ZAP,
                        actorPubkey = zap.zapperPubkey,
                        referencedEventId = msg.rumorId.ifEmpty { msg.id },
                        timestamp = zap.timestamp,
                        zapSats = zap.sats,
                        dmPeerPubkey = peerPubkey
                    ))
                }
            }
        }
    }

    /** @param unsent no relay has it yet. It's saved with [markSent]. */
    fun addMessage(msg: DmMessage, convKey: String, unsent: Boolean = false) {
        var isNewIncoming = false
        if (unsent) this.unsent += msg.id
        synchronized(lock) {
            val existingMsgId = seenGiftWraps.get(msg.giftWrapId)
            if (existingMsgId != null) {
                if (msg.relayUrls.isNotEmpty()) {
                    mergeRelayUrlsLocked(convKey, existingMsgId, msg.relayUrls)
                }
                return
            }
            seenGiftWraps.put(msg.giftWrapId, msg.id)
            if (msg.createdAt > lastReadDmTimestamp && !unsent) {
                _hasUnreadDms.value = true
            }

            // Track incoming DMs as notification items
            val incoming = myPubkey != null && msg.senderPubkey != myPubkey
            if (incoming) {
                val flatId = "dm:${msg.id}"
                if (dmNotifIds.add(flatId)) {
                    val peerPubkey = msg.participants.firstOrNull() ?: convKey
                    dmNotifItems.add(FlatNotificationItem(
                        id = flatId,
                        type = NotificationType.DM,
                        actorPubkey = msg.senderPubkey,
                        referencedEventId = msg.id,
                        timestamp = msg.createdAt,
                        dmContent = msg.content,
                        dmPeerPubkey = peerPubkey,
                        dmRumorId = msg.rumorId.ifEmpty { null }
                    ))
                    val sorted = dmNotifItems.sortedByDescending { it.timestamp }
                    _dmNotifications.value = if (sorted.size > 200) sorted.take(200) else sorted
                }
                if (msg.createdAt >= soundEligibleAfter && appIsActive) {
                    isNewIncoming = true
                }
            }

            if (msg.participants.isNotEmpty()) {
                conversationParticipants[convKey] = msg.participants
            }
            if (msg.rumorId.isNotEmpty()) {
                rumorIdIndex[msg.rumorId] = Pair(convKey, msg.id)
            }
            val messages = conversations.get(convKey) ?: mutableListOf<DmMessage>().also {
                conversations.put(convKey, it)
            }
            messages.add(msg)
            messages.sortBy { it.createdAt }
        }
        save(msg)
        if (isNewIncoming) {
            _dmReceived.tryEmit(Unit)
        }
        updateConversationList()
    }

    private fun save(msg: DmMessage) {
        if (msg.id !in unsent) myPubkey?.let { persistence?.queueMessage(it, msg) }
    }

    /** [relayUrl] has a message that was added as unsent. */
    fun markSent(convKey: String, messageId: String, relayUrl: String) {
        val message = synchronized(lock) {
            unsent -= messageId
            mergeRelayUrlsLocked(convKey, messageId, setOf(relayUrl))
            conversations[convKey]?.firstOrNull { it.id == messageId }
        } ?: return
        save(forSaving(message))
        updateConversationList()
    }

    /** The member deletes a message of their own from the phone. A copy on a relay doesn't bring it back. */
    fun deleteOwn(convKey: String, messageId: String) {
        val message = synchronized(lock) {
            val messages = conversations[convKey] ?: return
            val message = messages.firstOrNull { it.id == messageId && it.senderPubkey == myPubkey } ?: return
            messages.remove(message)
            unsent -= messageId
            rumorIdIndex.remove(message.rumorId)
            message
        }
        opened?.edit()?.putString(message.giftWrapId, UNUSABLE)?.apply()
        myPubkey?.let { persistence?.delete(it, message.giftWrapId) }
        updateConversationList()
    }

    /**
     * The member reacts. Null when there is nothing to send: it's being sent, or it came back with the
     * message after a start. Skip who it [OwnReaction.reached] before, and call [endReaction] afterwards.
     */
    internal fun startReaction(me: String, rumorId: String, emoji: String): OwnReaction? = synchronized(lock) {
        val key = rumorId to emoji
        val earlier = ownReactions[key]
        if (earlier != null) {
            if (earlier.sending) return null
            return earlier.also { it.sending = true }
        }
        if (message(rumorId)?.reactions?.any { it.authorPubkey == me && it.emoji == emoji } == true) return null
        OwnReaction(rumorId, emoji).also { ownReactions[key] = it }
    }

    /** Whether a reaction of the member's own to [rumorId] is on its way. */
    internal fun isReacting(rumorId: String) = ownReactions.values.any { it.rumorId == rumorId && it.sending }

    /** [person] has it, so it's kept. One that was taken out of the chat is shown again. */
    internal fun reactionReached(me: String, reaction: OwnReaction, person: String) {
        val chat = synchronized(lock) {
            if (!reaction.isCurrent()) return
            reaction.reached += person
            findByRumorId(reaction.rumorId)?.first ?: return
        }
        addReaction(chat, reaction.rumorId, DmReaction(me, reaction.emoji, reaction.createdAt))
        synchronized(lock) { message(reaction.rumorId) }?.let { save(forSaving(it)) }
    }

    /** It isn't tried any more. When nobody has it, it's taken out of the chat and [reactionNotSent] says so. */
    internal fun endReaction(me: String, reaction: OwnReaction) {
        synchronized(lock) {
            if (!reaction.isCurrent()) return
            reaction.sending = false
            if (reaction.reached.isNotEmpty()) return
            takeOut(me, reaction)
        }
        _reactionNotSent.tryEmit(Unit)
        updateConversationList()
    }

    /** Not of an account that was in use before. */
    private fun OwnReaction.isCurrent() = ownReactions[rumorId to emoji] === this

    /** Must be called while holding [lock]. */
    private fun takeOut(me: String, reaction: OwnReaction) {
        val (chat, _) = findByRumorId(reaction.rumorId) ?: return
        val messages = conversations.get(chat) ?: return
        val at = messages.indexOfFirst { it.rumorId == reaction.rumorId }
        if (at < 0) return
        messages[at] = messages[at].let { m -> m.copy(reactions = m.reactions.filterNot { it.authorPubkey == me && it.emoji == reaction.emoji }) }
        // A reaction to the member's own message is in Notifications too.
        if (dmNotifItems.removeAll {
                it.type == NotificationType.DM_REACTION && it.actorPubkey == me && it.emoji == reaction.emoji && it.referencedEventId == reaction.rumorId
            }) {
            dmNotifIds.remove("dmreact:$me:${reaction.rumorId}")
            _dmNotifications.value = dmNotifItems.sortedByDescending { it.timestamp }.take(200)
        }
    }

    private fun message(rumorId: String): DmMessage? =
        rumorIdIndex[rumorId]?.let { (chat, id) -> conversations[chat]?.firstOrNull { it.id == id } }

    /** Look up which conversation/message owns a given rumorId (for associating 9735 receipts). */
    fun findByRumorId(rumorId: String): Pair<String, String>? = rumorIdIndex[rumorId]

    /** The message a receipt with this e-tag is for: its sender, id and time, without the words. */
    fun zapTarget(rumorId: String): NostrEvent? {
        val (convKey, messageId) = findByRumorId(rumorId) ?: return null
        val message = getConversation(convKey).firstOrNull { it.id == messageId || it.rumorId == rumorId } ?: return null
        return NostrEvent(rumorId, message.senderPubkey, message.createdAt, 14, emptyList(), "", "")
    }

    /**
     * Add a zap receipt to the DM message identified by [messageId] (rumorId or internal id)
     * in conversation [convKey].
     */
    fun addZap(convKey: String, messageId: String, zap: DmZap) {
        if (MuteRepository.isAppBlocked(zap.zapperPubkey)) return
        var updated: DmMessage? = null
        synchronized(lock) {
            val messages = conversations.get(convKey) ?: return
            val idx = messages.indexOfFirst { it.rumorId == messageId || it.id == messageId }
            if (idx < 0) return
            val existing = messages[idx]
            // Dedupe by zapperPubkey + timestamp
            if (existing.zaps.any { it.zapperPubkey == zap.zapperPubkey && it.timestamp == zap.timestamp }) return
            messages[idx] = existing.copy(zaps = existing.zaps + zap)
            updated = messages[idx]

            // Notify if the original message was sent by the local user
            val isMine = myPubkey != null && existing.senderPubkey == myPubkey
            if (isMine) {
                val flatId = "dmzap:${zap.zapperPubkey}:${messageId}"
                if (dmNotifIds.add(flatId)) {
                    val peerPubkey = if (existing.participants.size > 1) convKey
                                     else existing.participants.firstOrNull() ?: convKey
                    dmNotifItems.add(FlatNotificationItem(
                        id = flatId,
                        type = NotificationType.DM_ZAP,
                        actorPubkey = zap.zapperPubkey,
                        referencedEventId = messageId,
                        timestamp = zap.timestamp,
                        zapSats = zap.sats,
                        dmPeerPubkey = peerPubkey
                    ))
                    val sorted = dmNotifItems.sortedByDescending { it.timestamp }
                    _dmNotifications.value = if (sorted.size > 200) sorted.take(200) else sorted
                }
            }
        }
        updated?.let { save(forSaving(it)) }
        updateConversationList()
    }

    /**
     * Add a private DM reaction to the message with [messageId] in conversation [convKey].
     * If the original message was sent by the local user, also emits a DM_REACTION notification.
     */
    fun addReaction(convKey: String, messageId: String, reaction: DmReaction) {
        if (MuteRepository.isAppBlocked(reaction.authorPubkey)) return
        var updated: DmMessage? = null
        synchronized(lock) {
            val messages = conversations.get(convKey) ?: return
            val idx = messages.indexOfFirst { it.rumorId == messageId || it.id == messageId }
            if (idx < 0) return
            val existing = messages[idx]
            val alreadyReacted = existing.reactions.any {
                it.authorPubkey == reaction.authorPubkey && it.emoji == reaction.emoji
            }
            if (alreadyReacted) return
            messages[idx] = existing.copy(reactions = existing.reactions + reaction)
            updated = messages[idx]

            // Notify if the original message was sent by the local user
            val isMine = myPubkey != null && existing.senderPubkey == myPubkey
            if (isMine) {
                val flatId = "dmreact:${reaction.authorPubkey}:${messageId}"
                if (dmNotifIds.add(flatId)) {
                    // For 1:1 use the peer pubkey; for group use the full convKey so
                    // navigation can distinguish between single-pubkey and group routes.
                    val peerPubkey = if (existing.participants.size > 1) convKey
                                     else existing.participants.firstOrNull() ?: convKey
                    dmNotifItems.add(FlatNotificationItem(
                        id = flatId,
                        type = NotificationType.DM_REACTION,
                        actorPubkey = reaction.authorPubkey,
                        referencedEventId = messageId,
                        timestamp = reaction.timestamp,
                        emoji = reaction.emoji,
                        dmPeerPubkey = peerPubkey
                    ))
                    val sorted = dmNotifItems.sortedByDescending { it.timestamp }
                    _dmNotifications.value = if (sorted.size > 200) sorted.take(200) else sorted
                }
            }
        }
        updated?.let { save(forSaving(it)) }
        updateConversationList()
    }

    /** Must be called while holding [lock]. */
    private fun mergeRelayUrlsLocked(convKey: String, messageId: String, newUrls: Set<String>) {
        val messages = conversations.get(convKey) ?: return
        val idx = messages.indexOfFirst { it.id == messageId }
        if (idx >= 0) {
            val existing = messages[idx]
            messages[idx] = existing.copy(relayUrls = existing.relayUrls + newUrls)
        }
    }

    /**
     * Pre-create an empty conversation entry (for group DMs initiated locally before
     * any message has been sent/received).
     */
    fun initConversation(convKey: String, participants: List<String>) {
        synchronized(lock) {
            conversations.getOrPut(convKey) { mutableListOf() }
            conversationParticipants[convKey] = participants
        }
        updateConversationList()
    }

    /** Pre-register a gift wrap ID as seen so it gets deduped when received from relays. */
    fun markGiftWrapSeen(giftWrapId: String, messageId: String) {
        synchronized(lock) {
            seenGiftWraps.put(giftWrapId, messageId)
        }
    }

    fun getConversation(convKey: String): List<DmMessage> {
        return synchronized(lock) {
            conversations.get(convKey)?.toList() ?: emptyList()
        }
    }

    fun getCachedConversationKey(pubkeyHex: String): ByteArray? {
        return conversationKeyCache.get(pubkeyHex)
    }

    fun cacheConversationKey(pubkeyHex: String, key: ByteArray) {
        conversationKeyCache.put(pubkeyHex, key)
    }

    fun getLatestGiftWrapTimestamp(): Long? = if (latestGiftWrapTs > 0) latestGiftWrapTs else null

    fun updateLatestGiftWrapTimestamp(ts: Long) {
        if (ts > latestGiftWrapTs) {
            latestGiftWrapTs = ts
            prefs?.edit()?.putLong("latest_gwrap_ts", ts)?.apply()
        }
    }

    fun markDmsRead() {
        _hasUnreadDms.value = false
        // Persist the latest message timestamp so we don't show stale indicators on relaunch
        val latestTimestamp = synchronized(lock) {
            conversations.values.flatMap { it }.maxOfOrNull { it.createdAt } ?: 0L
        }
        if (latestTimestamp > lastReadDmTimestamp) {
            lastReadDmTimestamp = latestTimestamp
            prefs?.edit()?.putLong("last_read_dm", latestTimestamp)?.apply()
        }
    }

    fun cacheDmRelays(pubkey: String, urls: List<String>) {
        if (urls.isNotEmpty()) dmRelayCache.put(pubkey, urls)
    }

    fun getCachedDmRelays(pubkey: String): List<String>? = dmRelayCache.get(pubkey)

    /** Messages of the member's own were removed with their conversation, so they aren't sent any more either. */
    @Volatile var onOwnRemoved: (ids: List<String>) -> Unit = {}

    fun purgeUser(pubkey: String) {
        val own = ArrayList<String>()
        synchronized(lock) {
            // Remove all conversations that include this pubkey
            val keysToRemove = conversations.keys.filter { key -> key.split(",").contains(pubkey) }
            keysToRemove.forEach { convKey ->
                conversations.remove(convKey)?.forEach { msg ->
                    seenGiftWraps.remove(msg.giftWrapId)
                    if (msg.rumorId.isNotEmpty()) rumorIdIndex.remove(msg.rumorId)
                    if (msg.senderPubkey == myPubkey) own += msg.id
                }
                conversationParticipants.remove(convKey)
            }
            conversationKeyCache.remove(pubkey)
        }
        // Before they're deleted: an answer that comes now would save one again.
        onOwnRemoved(own)
        myPubkey?.let { persistence?.deleteConversationsWithPubkey(it, pubkey) }
        updateConversationList()
    }

    fun addPendingGiftWrap(event: NostrEvent, relayUrl: String) {
        // Already-decrypted (and persisted) wraps must skip the queue — otherwise we'd
        // re-hit the signer for every wrap on every cold start.
        if (seenGiftWraps.containsKey(event.id)) {
            if (relayUrl.isNotEmpty()) {
                synchronized(lock) {
                    val msgId = seenGiftWraps[event.id] ?: return@synchronized
                    val convKey = conversations.entries.firstOrNull { (_, msgs) ->
                        msgs.any { it.id == msgId }
                    }?.key ?: return@synchronized
                    mergeRelayUrlsLocked(convKey, msgId, setOf(relayUrl))
                }
            }
            return
        }
        if (openedBefore(event.id) != null) return
        synchronized(pendingLock) {
            // Dedup by event id
            if (pendingGiftWraps.any { it.event.id == event.id }) return
            pendingGiftWraps.add(PendingGiftWrap(event, relayUrl))
            _pendingDecryptCount.value = pendingGiftWraps.size
        }
    }

    /**
     * What the signer opened earlier, [UNUSABLE], or null if it isn't known. Earlier versions
     * saved "" for what they couldn't use, and comments were among those: opened once more.
     */
    fun openedBefore(giftWrapId: String): String? = opened?.getString(giftWrapId, null)?.takeIf { it.isNotEmpty() }

    /** The private replies among them, oldest first, and then the reactions to such replies. */
    fun openedReplies(): List<Nip17.Rumor> = opened?.all.orEmpty().values
        .mapNotNull { Nip17.rumorFromJson(it as? String ?: return@mapNotNull null) }
        .filter { it.kind in Nip17.PRIVATE_REPLY_KINDS || Nip17.isReactionToReply(it) }
        .sortedWith(compareBy({ Nip17.isReaction(it) }, { it.createdAt }))

    fun isSavedMessage(giftWrapId: String): Boolean = seenGiftWraps.containsKey(giftWrapId)

    /** The next one to open, which stays in the queue. Null when there is none. */
    fun nextPendingGiftWrap(): PendingGiftWrap? = synchronized(pendingLock) { pendingGiftWraps.firstOrNull() }

    /** Tried without success: let the others go first. */
    fun postponePendingGiftWrap(wrap: PendingGiftWrap, openedSeal: String?) = synchronized(pendingLock) {
        if (pendingGiftWraps.removeAll { it.event.id == wrap.event.id }) {
            pendingGiftWraps.add(wrap.copy(openedSeal = openedSeal))
        }
    }

    /** It's opened. [content] is kept unless it was saved as a message. Null to try again after the next start. */
    fun finishPendingGiftWrap(giftWrapId: String, content: String?) {
        if (content != null && !isSavedMessage(giftWrapId)) opened?.edit()?.putString(giftWrapId, content)?.apply()
        synchronized(pendingLock) {
            pendingGiftWraps.removeAll { it.event.id == giftWrapId }
            _pendingDecryptCount.value = pendingGiftWraps.size
        }
    }

    fun setNeedsApproval(needed: Boolean) { _needsApproval.value = needed }

    /** Until the messages saved on the phone are loaded, it isn't known which ones were opened before. */
    suspend fun awaitSaved() { seeding?.join() }

    /** Run [block] only if this is still [pubkey]'s [session], which then can't end before it's done. */
    fun ifStill(pubkey: String, session: Int, block: () -> Unit): Boolean = synchronized(sessionLock) {
        (this.session == session && myPubkey == pubkey).also { if (it) block() }
    }

    /** Call when switching accounts — clears all state and re-keys to the new pubkey. */
    fun reload(pubkeyHex: String) {
        clear()
        myPubkey = pubkeyHex
        opened = openedFile(pubkeyHex)
        prefs = context?.getSharedPreferences("wisp_dm_$pubkeyHex", Context.MODE_PRIVATE)
        lastReadDmTimestamp = prefs?.getLong("last_read_dm", 0L) ?: 0L
        latestGiftWrapTs = prefs?.getLong("latest_gwrap_ts", 0L) ?: 0L
        // Hydrate decrypted DMs for the new account so we don't re-decrypt on switch.
        seeding = ioScope.launch { seedFromPersistence() }
    }

    fun clear() {
        synchronized(sessionLock) { session++ }
        // Wipe persistence for the previous owner — clear() is invoked on logout / account
        // switch where keeping decrypted DMs around would be wrong.
        myPubkey?.let { persistence?.deleteAllForOwner(it) }
        synchronized(lock) {
            conversations.clear()
            conversationParticipants.clear()
            conversationKeyCache.evictAll()
            seenGiftWraps.clear()
            hiddenExtras.clear()
            unsent.clear()
            rumorIdIndex.clear()
            ownReactions.clear()
            dmRelayCache.evictAll()
            dmNotifItems.clear()
            dmNotifIds.clear()
        }
        synchronized(pendingLock) {
            pendingGiftWraps.clear()
            _pendingDecryptCount.value = 0
        }
        _conversationList.value = emptyList()
        _hasUnreadDms.value = false
        _needsApproval.value = false
        _dmNotifications.value = emptyList()
        // Its messages are gone from the phone, so all of it has to be opened again.
        opened?.edit()?.clear()?.apply()
        soundEligibleAfter = System.currentTimeMillis() / 1000
        latestGiftWrapTs = 0L
        prefs?.edit()?.clear()?.apply()
    }

    private fun updateConversationList() {
        val list = synchronized(lock) {
            conversations.map { (convKey, messages) ->
                val participants = conversationParticipants[convKey]
                    ?: messages.firstOrNull()?.participants
                    ?: emptyList()
                DmConversation(
                    conversationKey = convKey,
                    participants = participants,
                    messages = messages.toList(),
                    lastMessageAt = messages.maxOfOrNull { it.createdAt } ?: 0
                )
            }
        }.sortedByDescending { it.lastMessageAt }
        _conversationList.value = list
    }
}
