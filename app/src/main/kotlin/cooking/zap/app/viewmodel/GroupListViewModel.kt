package cooking.zap.app.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip29
import cooking.zap.app.nostr.Nip30
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SimpleGroupEntry
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.RoomAnswer
import cooking.zap.app.relay.RoomChanges
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.GroupMessage
import cooking.zap.app.repo.GroupPreview
import cooking.zap.app.repo.GroupRepository
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.GroupRoom
import cooking.zap.app.repo.NotificationRepository
import cooking.zap.app.repo.canManageRoom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class GroupListViewModel(app: Application) : AndroidViewModel(app) {

    private var groupRepo: GroupRepository? = null
    private var ownLists: OwnLists? = null
    private var relayPool: RelayPool? = null
    private var eventRepo: EventRepository? = null
    private var notifRepo: NotificationRepository? = null
    private var myPubkey: String? = null

    /** Groups that currently have an open relay connection and active subscriptions. */
    private val subscribedGroups = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Relays a change was sent to, with how many still wait for an answer, and those to close after that. */
    private val relaysInUse = HashMap<String, Int>()
    private val relaysToClose = HashSet<String>()
    private val relayLock = Any()

    /** "relay|group" of rooms created in this session, see [canManage]. */
    private val createdGroups = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Newest-wins guard for the replaceable group state (39000/39001/39002). Keyed by
     *  "relay|group|kind" → created_at of the last applied event, so a delayed/older replay
     *  can't clobber a fresher members/admins/metadata list. */
    private val replaceableStateAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Short-lived cache of preview data (metadata + members) for groups not yet joined locally.
     *  Populated by GroupInviteCard fetches on the feed so that tapping through to GroupRoomScreen
     *  gets a cache hit instead of a second relay round-trip (which often times out). */
    private val previewCache = java.util.concurrent.ConcurrentHashMap<String, GroupPreview>()

    data class DiscoveredGroup(
        val relayUrl: String,
        val metadata: Nip29.GroupMetadata,
        val members: List<String> = emptyList()
    )

    private val _discoveredGroups = MutableStateFlow<List<DiscoveredGroup>>(emptyList())
    val discoveredGroups: StateFlow<List<DiscoveredGroup>> = _discoveredGroups

    private val _discoveryLoading = MutableStateFlow(false)
    val discoveryLoading: StateFlow<Boolean> = _discoveryLoading
    private var discoverGen = 0

    private val _roomChanges = MutableStateFlow<List<RoomChange>>(emptyList())
    /** Changes under way, and those that didn't go through, until a page has shown them: see [dismissChange]. */
    val roomChanges: StateFlow<List<RoomChange>> = _roomChanges

    private val _inviteCodes = MutableStateFlow<Map<String, String>>(emptyMap())
    /** "relay|group" to the newest invite code the relay has accepted. */
    val inviteCodes: StateFlow<Map<String, String>> = _inviteCodes

    /** Changes for the account that is logged in. Ended when it changes, together with what they'd do here. */
    private val changing by lazy {
        CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]) + Dispatchers.Default)
    }
    private val changeLock = Any()
    internal var roomChangesOn: (RelayPool) -> RoomChanges = { RoomChanges(it) }

    val groups: StateFlow<List<GroupRoom>>
        get() = groupRepo?.joinedGroups ?: MutableStateFlow(emptyList())

    /** Clears all refs so init() can run again after an account switch. */
    fun reset() {
        synchronized(changeLock) {
            changing.coroutineContext.cancelChildren()
            _roomChanges.value = emptyList()
            _inviteCodes.value = emptyMap()
        }
        subscribedGroups.clear()
        synchronized(relayLock) { relaysToClose.clear() }
        replaceableStateAt.clear()
        createdGroups.clear()
        previewCache.clear()
        groupRepo = null
        ownLists = null
        relayPool = null
        eventRepo = null
        notifRepo = null
        myPubkey = null
    }

    val unreadGroups: StateFlow<Set<String>>
        get() = groupRepo?.unreadGroups ?: MutableStateFlow(emptySet())

    val notifiedGroups: StateFlow<Set<String>>
        get() = groupRepo?.notifiedGroups ?: MutableStateFlow(emptySet())

    fun init(repository: GroupRepository, pool: RelayPool, evRepo: EventRepository? = null,
             nRepo: NotificationRepository? = null, pubkey: String? = null, ownLists: OwnLists? = null) {
        if (groupRepo != null) return
        this.ownLists = ownLists
        groupRepo = repository
        relayPool = pool
        eventRepo = evRepo
        notifRepo = nRepo
        myPubkey = pubkey
        collectRelayEvents()
        collectAuthCompleted()
        // Auto-subscribe to groups with notifications enabled so messages arrive in the background
        for ((relayUrl, groupId) in repository.getNotifiedGroupKeys()) {
            subscribeToGroup(relayUrl, groupId)
        }
    }

    /** When NIP-42 AUTH completes for a relay we have groups on, re-fire the group
     *  subscriptions — the relay likely closed them with "auth-required:" and they won't
     *  deliver events until we re-send the REQs post-auth. */
    private fun collectAuthCompleted() {
        val pool = relayPool ?: return
        viewModelScope.launch(Dispatchers.Default) {
            pool.authCompleted.collect { relayUrl ->
                val repo = groupRepo ?: return@collect
                val groupsOnRelay = repo.getJoinedGroupKeys().filter { it.first == relayUrl }
                if (groupsOnRelay.isEmpty()) return@collect
                Log.d("GroupListVM", "[authCompleted] re-firing subs for ${groupsOnRelay.size} groups on $relayUrl")
                for ((url, groupId) in groupsOnRelay) {
                    sendGroupReqs(url, groupId)
                }
            }
        }
    }

    /** Whether [pubkey] gets the admin's buttons in [room], see [canManageRoom]. */
    fun canManage(room: GroupRoom?, pubkey: String?): Boolean =
        canManageRoom(room, pubkey, room != null && "${room.relayUrl}|${room.groupId}" in createdGroups)

    /** Whether this group currently has an active session subscription (e.g. an open room beneath
     *  the detail screen). Lets a caller avoid tearing down a subscription another screen owns. */
    fun isGroupSubscribed(relayUrl: String, groupId: String): Boolean =
        subscribedGroups.contains("$relayUrl|$groupId")

    fun subscribeToGroup(relayUrl: String, groupId: String) {
        val pool = relayPool ?: return
        val key = "$relayUrl|$groupId"
        if (!subscribedGroups.add(key)) return  // already subscribed this session
        Log.d("GroupListVM", "[subscribe] relay=$relayUrl group=$groupId")
        pool.ensureGroupRelay(relayUrl)
        sendGroupReqs(relayUrl, groupId)
    }

    /** Re-subscribe to all groups with notifications enabled after a relay reconnect.
     *  Clears the subscribedGroups guard so subscriptions are re-sent fresh. */
    fun resubscribeNotifiedGroups() {
        val repo = groupRepo ?: return
        val notified = repo.getNotifiedGroupKeys()
        if (notified.isEmpty()) return
        // Clear the guard so subscribeToGroup() will re-send REQs
        for ((relayUrl, groupId) in notified) {
            subscribedGroups.remove("$relayUrl|$groupId")
        }
        Log.d("GroupListVM", "[resubscribe] re-subscribing ${notified.size} notified groups after reconnect")
        for ((relayUrl, groupId) in notified) {
            subscribeToGroup(relayUrl, groupId)
        }
    }

    /** Send all 6 group subscription REQs without touching the subscribedGroups guard.
     *  Always fetches the last N messages/reactions/zaps (no since timestamp).
     *  Metadata, admins, and members are replaceable — always fetched fresh. */
    private fun sendGroupReqs(relayUrl: String, groupId: String) {
        val pool = relayPool ?: return
        pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(
            subscriptionId = subId("msg", groupId),
            filter = Filter(kinds = listOf(Nip29.KIND_CHAT_MESSAGE), hTags = listOf(groupId),
                limit = 100)
        ), skipBadCheck = true)
        pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(
            subscriptionId = subId("meta", groupId),
            filter = Filter(kinds = listOf(Nip29.KIND_GROUP_METADATA), dTags = listOf(groupId))
        ), skipBadCheck = true)
        pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(
            subscriptionId = subId("admins", groupId),
            filter = Filter(kinds = listOf(Nip29.KIND_GROUP_ADMINS), dTags = listOf(groupId))
        ), skipBadCheck = true)
        pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(
            subscriptionId = subId("members", groupId),
            filter = Filter(kinds = listOf(Nip29.KIND_GROUP_MEMBERS), dTags = listOf(groupId))
        ), skipBadCheck = true)
        pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(
            subscriptionId = subId("react", groupId),
            filter = Filter(kinds = listOf(7), hTags = listOf(groupId),
                limit = 500)
        ), skipBadCheck = true)
        pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(
            subscriptionId = subId("zap", groupId),
            filter = Filter(kinds = listOf(9735), hTags = listOf(groupId),
                limit = 200)
        ), skipBadCheck = true)
    }

    /**
     * Force a refresh of the replaceable group state — kind 39000 (metadata), 39001 (admins) and
     * 39002 (members) — for a room that's being opened. Unlike [subscribeToGroup] this bypasses the
     * [subscribedGroups] once-per-session guard, so admin tools see users who joined *after* the
     * first subscribe (the relay regenerates 39002 on every membership change). Re-sending the REQs
     * under their existing sub ids makes the relay re-deliver the latest events and leaves the
     * subscriptions open, so further joins/leaves keep updating the list live while the room is open.
     */
    fun refreshGroupReplaceableState(relayUrl: String, groupId: String) {
        val pool = relayPool ?: return
        synchronized(relayLock) { relaysToClose.remove(relayUrl) }
        pool.ensureGroupRelay(relayUrl)
        askForState(pool, relayUrl, groupId)
    }

    private fun askForState(pool: RelayPool, relayUrl: String, groupId: String) {
        pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(
            subscriptionId = subId("meta", groupId),
            filter = Filter(kinds = listOf(Nip29.KIND_GROUP_METADATA), dTags = listOf(groupId))
        ), skipBadCheck = true)
        pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(
            subscriptionId = subId("admins", groupId),
            filter = Filter(kinds = listOf(Nip29.KIND_GROUP_ADMINS), dTags = listOf(groupId))
        ), skipBadCheck = true)
        pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(
            subscriptionId = subId("members", groupId),
            filter = Filter(kinds = listOf(Nip29.KIND_GROUP_MEMBERS), dTags = listOf(groupId))
        ), skipBadCheck = true)
    }

    /** Newest-wins gate for a replaceable group event. Returns false (skip) when [createdAt] is
     *  older than the last applied event for this (relay, group, kind); equal/newer is applied. */
    private fun isFreshReplaceable(relayUrl: String, groupId: String, kind: Int, createdAt: Long): Boolean {
        val k = "$relayUrl|$groupId|$kind"
        val prev = replaceableStateAt[k]
        if (prev != null && createdAt < prev) return false
        replaceableStateAt[k] = maxOf(prev ?: 0L, createdAt)
        return true
    }

    /** Toggle notification subscription for a group. When enabled, the relay connection stays open. */
    fun setGroupNotified(relayUrl: String, groupId: String, enabled: Boolean) {
        val repo = groupRepo ?: return
        repo.setNotified(relayUrl, groupId, enabled)
        if (enabled) {
            subscribeToGroup(relayUrl, groupId)
        }
        // When disabling, don't unsubscribe — the user might still be viewing the room.
        // The connection will be cleaned up when they leave the room screen.
    }

    fun isGroupNotified(relayUrl: String, groupId: String): Boolean =
        groupRepo?.isNotified(relayUrl, groupId) ?: false

    fun markGroupRead(relayUrl: String, groupId: String) {
        groupRepo?.markRead(relayUrl, groupId)
    }

    /** Close subscriptions for a room and disconnect its relay if no other rooms use it.
     *  If the group has notifications enabled, the connection is kept alive. */
    fun unsubscribeFromGroup(relayUrl: String, groupId: String) {
        val key = "$relayUrl|$groupId"
        // If this group has notifications enabled, keep the subscription alive
        if (groupRepo?.isNotified(relayUrl, groupId) == true) {
            Log.d("GroupListVM", "[unsubscribe] skipped — notifications enabled relay=$relayUrl group=$groupId")
            return
        }
        subscribedGroups.remove(key)
        val pool = relayPool ?: return
        Log.d("GroupListVM", "[unsubscribe] relay=$relayUrl group=$groupId")
        listOf("msg", "meta", "admins", "members", "react", "zap").forEach { type ->
            pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.close(subId(type, groupId)), skipBadCheck = true)
        }
        closeRelay(pool, relayUrl)
    }

    private fun collectRelayEvents() {
        val pool = relayPool ?: return
        viewModelScope.launch(Dispatchers.Default) {
            pool.relayEvents.collect { relayEvent ->
                val subId = relayEvent.subscriptionId
                // Pass zap receipts from group relays through to EventRepository
                if (subId.startsWith("zap-rcpt-grp-")) {
                    eventRepo?.addEvent(relayEvent.event)
                    return@collect
                }
                if (!subId.startsWith(SUB_PREFIX)) return@collect
                val event = relayEvent.event
                val repo = groupRepo ?: return@collect
                val relayUrl = relayEvent.relayUrl

                when (event.kind) {
                    Nip29.KIND_CHAT_MESSAGE -> {
                        val groupId = event.tags.firstOrNull { it.size >= 2 && it[0] == "h" }?.get(1)
                            ?: return@collect
                        repo.getRoom(relayUrl, groupId) ?: return@collect
                        // q tag is the NIP-29 convention for replies; e "reply" marker as fallback
                        val replyToId = event.tags.firstOrNull { it.size >= 2 && it[0] == "q" }?.get(1)
                            ?: event.tags.firstOrNull { it.size >= 4 && it[0] == "e" && it[3] == "reply" }?.get(1)
                            ?: event.tags.lastOrNull { it.size >= 2 && it[0] == "e" }?.get(1)
                        repo.addMessage(relayUrl, groupId, GroupMessage(
                            id = event.id,
                            senderPubkey = event.pubkey,
                            content = event.content,
                            createdAt = event.created_at,
                            replyToId = replyToId,
                            emojiTags = Nip30.parseEmojiTags(event)
                        ))
                        // After it's in the room, so one that is being shown again right now isn't left as unsent.
                        pool.messageSends.cameBack(event.id, relayUrl)
                        // Route reply notifications: if this is a reply (q-tag) to one of our
                        // messages, feed it to NotificationRepository so it shows in notifications.
                        val pk = myPubkey
                        val nr = notifRepo
                        if (pk != null && nr != null && event.pubkey != pk && replyToId != null) {
                            val hasPTag = event.tags.any { it.size >= 2 && it[0] == "p" && it[1] == pk }
                            if (hasPTag) {
                                nr.addGroupChatReply(event, pk, replyToId, groupId)
                            }
                        }
                    }
                    7 -> {
                        val messageId = event.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.get(1)
                            ?: return@collect
                        val groupId = event.tags.firstOrNull { it.size >= 2 && it[0] == "h" }?.get(1)
                            ?: return@collect
                        repo.getRoom(relayUrl, groupId) ?: return@collect
                        val emoji = event.content.ifEmpty { "+" }
                        // Extract URL for custom emoji reactions (e.g. content=":partying:", tag=["emoji","partying","https://..."])
                        val emojiUrl = if (emoji.startsWith(":") && emoji.endsWith(":")) {
                            val shortcode = emoji.removeSurrounding(":")
                            event.tags.firstOrNull { it.size >= 3 && it[0] == "emoji" && it[1] == shortcode }?.get(2)
                        } else null
                        repo.addReaction(relayUrl, groupId, messageId, event.pubkey, emoji, emojiUrl)
                    }
                    Nip29.KIND_GROUP_METADATA -> {
                        Log.d("GroupListVM", "[raw 39000 metadata] relay=$relayUrl ${event.toJson()}")
                        val metadata = Nip29.parseGroupMetadata(event) ?: return@collect
                        repo.getRoom(relayUrl, metadata.groupId) ?: return@collect
                        if (!isFreshReplaceable(relayUrl, metadata.groupId, event.kind, event.created_at)) return@collect
                        repo.updateMetadata(relayUrl, metadata.groupId, metadata)
                    }
                    Nip29.KIND_GROUP_ADMINS -> {
                        Log.d("GroupListVM", "[raw 39001 admins] relay=$relayUrl ${event.toJson()}")
                        val groupId = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)
                            ?: return@collect
                        repo.getRoom(relayUrl, groupId) ?: return@collect
                        if (!isFreshReplaceable(relayUrl, groupId, event.kind, event.created_at)) return@collect
                        repo.updateAdmins(relayUrl, groupId, Nip29.parseGroupAdminPubkeys(event))
                    }
                    Nip29.KIND_GROUP_MEMBERS -> {
                        Log.d("GroupListVM", "[raw 39002 members] relay=$relayUrl ${event.toJson()}")
                        val groupId = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)
                            ?: return@collect
                        repo.getRoom(relayUrl, groupId) ?: return@collect
                        if (!isFreshReplaceable(relayUrl, groupId, event.kind, event.created_at)) return@collect
                        repo.updateMembers(relayUrl, groupId, Nip29.parseGroupMembers(event))
                    }
                    9735 -> {
                        // Zap receipt — route through EventRepository for zap tracking
                        eventRepo?.addEvent(event)
                    }
                }
            }
        }
    }

    /** Apply any cached preview metadata/members to a freshly-added room. */
    private fun applyCachedPreview(relayUrl: String, groupId: String) {
        val repo = groupRepo ?: return
        val cacheKey = "$relayUrl|$groupId"
        val cached = previewCache.remove(cacheKey) ?: return
        cached.metadata?.let { repo.updateMetadata(relayUrl, groupId, it) }
        if (cached.members.isNotEmpty()) repo.updateMembers(relayUrl, groupId, cached.members)
    }

    /**
     * Silently register a group the user already belongs to on the relay (joined via another
     * client). Adds the room locally and subscribes — no kind-9021 join request is sent.
     *
     * @return false for a room they took off this phone. That one waits until they tap Join, which
     * an account without a [signer] can't, so there opening its page is enough.
     */
    fun silentJoin(relayUrl: String, groupId: String, signer: NostrSigner? = null): Boolean {
        val repo = groupRepo ?: return false
        val normalizedUrl = relayUrl.lowercase().trimEnd('/')
        if (signer != null && repo.isOffPhone(normalizedUrl, groupId)) return false
        repo.addGroup(normalizedUrl, groupId)
        applyCachedPreview(normalizedUrl, groupId)
        subscribeToGroup(normalizedUrl, groupId)
        publishGroupList(signer)
        return true
    }

    /** Ask to be let in. The room is added once the relay said yes, or its own record has us as a member. */
    fun joinGroup(relayUrl: String, groupId: String, signer: NostrSigner?, inviteCode: String? = null) {
        val s = signer ?: return // We can't say who is asking.
        val normalizedUrl = relayUrl.lowercase().trimEnd('/')
        change(
            normalizedUrl, groupId, RoomChange.Action.JOIN, s, Nip29.KIND_JOIN_REQUEST,
            listOfNotNull(inviteCode?.takeIf { it.isNotEmpty() }?.let { listOf("code", it) }),
            wasMade = { it.hasMember(s.pubkeyHex) },
            tryAgain = { joinGroup(normalizedUrl, groupId, s, inviteCode) },
        ) { _, repo -> commitJoin(repo, normalizedUrl, groupId, s) }
    }

    /**
     * Send one change to a room. [done] runs only once the relay said yes, or its own record shows that
     * the change was made ([wasMade], null when that can't be told). Until then [roomChanges] has it as
     * under way, and the same change can't be asked for twice.
     *
     * @param sureAfterNo whether [wasMade] can also show that the relay said no to something already so.
     */
    private fun change(
        relayUrl: String,
        groupId: String,
        action: RoomChange.Action,
        signer: NostrSigner?,
        kind: Int,
        tags: List<List<String>> = emptyList(),
        target: String? = null,
        waitMs: Long = 0,
        sureAfterNo: Boolean = true,
        wasMade: suspend (Records) -> Boolean?,
        tryAgain: () -> Unit,
        done: (RelayPool, GroupRepository) -> Unit,
    ) {
        val pool = relayPool ?: return
        val repo = groupRepo ?: return
        val change = RoomChange(relayUrl, groupId, action, target, tryAgain = tryAgain)
        synchronized(changeLock) {
            if (_roomChanges.value.any { it.isSame(change) && it.state == RoomChange.State.UnderWay }) return
            _roomChanges.value = _roomChanges.value.filterNot { it.isSame(change) } + change
            // Held from here on: the page may close before the change is on its way.
            holdRelay(relayUrl)
            changing.launch {
                delay(waitMs)
                val changes = roomChangesOn(pool)
                val logins = RoomChanges.Logins()
                val joining = action == RoomChange.Action.JOIN
                val answer = if (signer == null) RoomAnswer.NotSigned
                    else changes.send(relayUrl, groupId, signer, kind, tags, waitForLogin = joining, logins = logins)
                val records = Records(changes, logins, relayUrl, groupId, signer?.pubkeyHex.orEmpty())
                val problem = when (answer) {
                    RoomAnswer.Accepted -> null
                    RoomAnswer.NotSent -> RoomChange.State.NotSent
                    RoomAnswer.NotSigned -> RoomChange.State.NotSigned
                    // It also says no to what is already so, such as leaving a room you left before.
                    is RoomAnswer.Refused -> RoomChange.State.Refused(answer.reason).takeIf {
                        // Its words for someone who is a member already (NIP-29).
                        !(joining && answer.reason.startsWith("duplicate:", ignoreCase = true)) &&
                            (!sureAfterNo || wasMade(records) != true)
                    }
                    RoomAnswer.Unanswered -> when (wasMade(records)) {
                        true -> null
                        false -> RoomChange.State.NotMade
                        null -> RoomChange.State.Unknown
                    }
                }
                val job = currentCoroutineContext()[Job]
                synchronized(changeLock) {
                    // The account changed meanwhile: what's here now is another member's.
                    if (job?.isActive == false) return@launch
                    // Nor when the list here isn't that of the member who asked, see [GroupRepository.ifListOf].
                    val isDone = problem == null && signer != null && repo.ifListOf(signer.pubkeyHex) { done(pool, repo) }
                    _roomChanges.value = _roomChanges.value.filterNot { it.isSame(change) } +
                        listOfNotNull(problem?.let { change.copy(state = it) })
                    // Nothing else may need its connection. It closes once this change lets go of it.
                    if (joining && !isDone && repo.getJoinedGroupKeys().none { it.first == relayUrl }) closeRelay(pool, relayUrl)
                }
            }.invokeOnCompletion { releaseRelay(pool, relayUrl) }
        }
    }

    /** What the relay has on one room, asked by the member who is logged in. */
    private class Records(
        private val changes: RoomChanges, private val logins: RoomChanges.Logins,
        private val relayUrl: String, private val groupId: String, private val me: String,
    ) {
        /** Null when the relay doesn't say. */
        suspend fun of(kind: Int) = changes.record(relayUrl, groupId, kind, me, logins)

        /** Null when the relay doesn't say, or has no list. */
        suspend fun hasMember(who: String): Boolean? = of(Nip29.KIND_GROUP_MEMBERS)?.event?.let { who in Nip29.parseGroupMembers(it) }
    }

    /**
     * Take a room off this phone after leaving it didn't go through. Nothing is sent: the relay
     * may still count us as a member, and the room stays on the member's own list.
     */
    fun removeFromPhone(change: RoomChange) {
        synchronized(changeLock) {
            val now = _roomChanges.value.firstOrNull { it.isSame(change) } ?: return
            if (now.action != RoomChange.Action.LEAVE || now.state == RoomChange.State.UnderWay) return
            _roomChanges.value = _roomChanges.value.filterNot {
                it.relayUrl == now.relayUrl && it.groupId == now.groupId && it.state != RoomChange.State.UnderWay
            }
            takeOffPhone(now.relayUrl, now.groupId)
        }
    }

    private fun takeOffPhone(relayUrl: String, groupId: String) {
        groupRepo?.setNotified(relayUrl, groupId, false) // Or its connection would stay open.
        groupRepo?.takeOffPhone(relayUrl, groupId)
        unsubscribeFromGroup(relayUrl, groupId)
    }

    /** A page has shown how [change] went. */
    fun dismissChange(change: RoomChange) {
        synchronized(changeLock) {
            _roomChanges.value = _roomChanges.value.filterNot { it.isSame(change) && it.state != RoomChange.State.UnderWay }
        }
    }

    private fun holdRelay(relayUrl: String) {
        synchronized(relayLock) { relaysInUse[relayUrl] = (relaysInUse[relayUrl] ?: 0) + 1 }
    }

    private fun releaseRelay(pool: RelayPool, relayUrl: String) {
        synchronized(relayLock) {
            val left = (relaysInUse[relayUrl] ?: 1) - 1
            if (left > 0) { relaysInUse[relayUrl] = left; return }
            relaysInUse.remove(relayUrl)
            if (relaysToClose.remove(relayUrl)) closeRelay(pool, relayUrl)
        }
    }

    /** Close the connection to a relay without open rooms, once nothing waits for its answer. */
    private fun closeRelay(pool: RelayPool, relayUrl: String) {
        synchronized(relayLock) {
            if (subscribedGroups.any { it.startsWith("$relayUrl|") }) return
            if (relayUrl in relaysInUse) relaysToClose.add(relayUrl) else pool.removeGroupRelay(relayUrl)
        }
    }

    /** Shared post-accept path: add the group locally, subscribe, publish kind 10009. */
    private fun commitJoin(repo: GroupRepository, relayUrl: String, groupId: String, signer: NostrSigner?) {
        repo.addGroup(relayUrl, groupId)
        applyCachedPreview(relayUrl, groupId)
        subscribeToGroup(relayUrl, groupId)
        publishGroupList(signer)
        // Re-request all subscriptions after a short delay — private relays close the initial
        // REQs with "restricted: not a member" and only respond after the join is processed.
        viewModelScope.launch(Dispatchers.Default) {
            kotlinx.coroutines.delay(2_000)
            sendGroupReqs(relayUrl, groupId)
        }
    }

    /**
     * Create a chat room with a deterministic posture. Rooms are ALWAYS `closed` — joining is
     * invite/approval-based on this relay (kind 9009 invite codes), never auto-join — so we never
     * emit an `open` tag. The public/private choice picks between two fixed flag sets:
     *
     *  - Public  → `public`, `closed`, `unrestricted`, `visible` (discoverable + readable preview;
     *              join still requires an invite/approval)
     *  - Private → `private`, `closed`, `restricted`, `hidden`   (invite-only, unlisted, read-gated)
     *
     * The explicit 9002 makes the posture deterministic rather than inherited from the relay default
     * (which is private + closed). It is sent on every create **for [LocalSigner] only**: a NIP-55
     * [RemoteSigner] would issue a second create-time signing request, which trips the documented
     * infinite loop in the signer bridge after "Always allow" is granted. For a remote signer we skip
     * the forced 9002 and let the room inherit the relay default posture (private + closed); the name
     * is still stored locally for immediate display.
     *
     * A signer is required: READ_ONLY accounts (no [signer]) cannot create and we return early before
     * mutating any local state, so we never leave a phantom local room the relay doesn't know about.
     */
    fun createGroup(
        relayUrl: String,
        name: String,
        signer: NostrSigner?,
        about: String = "",
        isPrivate: Boolean = false
    ) {
        val s = signer ?: return
        create(relayUrl.lowercase().trimEnd('/'), Nip29.generateGroupId(), name.trim(), about.trim(), isPrivate, s)
    }

    /** Trying again uses the same [groupId], so that it can't make a second room. */
    private fun create(
        relayUrl: String, groupId: String, name: String, about: String, isPrivate: Boolean, signer: NostrSigner,
    ): Unit = change(
        relayUrl, groupId, RoomChange.Action.CREATE, signer, Nip29.KIND_CREATE_GROUP,
        wasMade = { it.of(Nip29.KIND_GROUP_METADATA)?.let { record -> record.event != null } },
        tryAgain = { create(relayUrl, groupId, name, about, isPrivate, signer) },
    ) { _, repo ->
        createdGroups.add("$relayUrl|$groupId")
        // Shown until the relay's own record arrives, which also says who can find, read and join it.
        repo.addGroup(relayUrl, groupId, localName = name.ifEmpty { null })
        repo.applyEdit(relayUrl, groupId, name, about, "")
        subscribeToGroup(relayUrl, groupId)
        publishGroupList(signer)
        // Only for local signers: a remote signer's second signing op would trip the bridge
        // infinite-loop, so it falls back to the relay default. The pause gives the relay time to
        // process 9007 and mark us as admin: it rejects edits from non-admins.
        if (signer is LocalSigner) saveNewDetails(relayUrl, groupId, name, about, isPrivate, signer, waitMs = 1_500)
    }

    /** The full posture of a new room, explicitly. Never "open": rooms are closed. */
    private fun saveNewDetails(
        relayUrl: String, groupId: String, name: String, about: String, isPrivate: Boolean, signer: NostrSigner, waitMs: Long = 0,
    ): Unit = change(
        relayUrl, groupId, RoomChange.Action.DETAILS_OF_NEW, signer, Nip29.KIND_EDIT_METADATA,
        detailTags(name, about) + listOf(
            listOf(if (isPrivate) "private" else "public"),
            listOf("closed"),
            listOf(if (isPrivate) "restricted" else "unrestricted"),
            listOf(if (isPrivate) "hidden" else "visible"),
        ),
        waitMs = waitMs,
        wasMade = { records ->
            hasDetails(records, name, about)
                ?.let { same -> same.settings?.isPrivate == isPrivate && same.matches }
        },
        tryAgain = { saveNewDetails(relayUrl, groupId, name, about, isPrivate, signer) },
    ) { pool, _ -> askForState(pool, relayUrl, groupId) }

    private fun detailTags(name: String, about: String, picture: String = "") = listOf(
        listOf("name", name.trim()), listOf("about", about.trim()), listOf("picture", picture.trim()),
    ).filter { it[1].isNotEmpty() }

    private class Details(val matches: Boolean, val settings: Nip29.GroupSettings?)

    /** Whether the relay's record has these details. Blank ones weren't sent. Null when it doesn't say. */
    private suspend fun hasDetails(records: Records, name: String, about: String, picture: String = ""): Details? {
        val now = records.of(Nip29.KIND_GROUP_METADATA)?.event
            ?.let { Nip29.parseGroupMetadata(it) } ?: return null
        val sent = listOf(name to now.name, about to now.about, picture to now.picture)
        return Details(sent.all { (ours, theirs) -> ours.isBlank() || ours.trim() == theirs }, now.settings)
    }

    /** Admin action: update group name/about/picture on the relay (kind 9002). Single signing operation. */
    fun updateMetadataOnRelay(
        relayUrl: String,
        groupId: String,
        name: String,
        about: String,
        picture: String = "",
        signer: NostrSigner?
    ) {
        // Only what the dialog edits. The relay leaves every setting an edit doesn't name as it is,
        // and the phone may not know them.
        change(
            relayUrl, groupId, RoomChange.Action.EDIT, signer, Nip29.KIND_EDIT_METADATA,
            detailTags(name, about, picture),
            wasMade = { hasDetails(it, name, about, picture)?.matches },
            tryAgain = { updateMetadataOnRelay(relayUrl, groupId, name, about, picture, signer) },
        ) { pool, repo ->
            repo.applyEdit(relayUrl, groupId, name, about, picture)
            if (name.isNotBlank() && repo.getRoom(relayUrl, groupId) != null) {
                repo.addGroup(relayUrl, groupId, localName = name.trim())
            }
            askForState(pool, relayUrl, groupId)
        }
    }

    /** Admin action: make a new invite code (kind 9009). [inviteCodes] has it once the relay accepted it. */
    fun createInvite(relayUrl: String, groupId: String, signer: NostrSigner?) {
        val code = Nip29.generateInviteCode()
        change(
            relayUrl, groupId, RoomChange.Action.INVITE, signer, Nip29.KIND_CREATE_INVITE,
            listOf(listOf("code", code)),
            wasMade = { null }, // The relay doesn't show its codes.
            tryAgain = { createInvite(relayUrl, groupId, signer) },
        ) { _, _ -> _inviteCodes.value += "$relayUrl|$groupId" to code }
    }

    /** The page that showed the code is closed. A code may work only once, so it isn't offered again. */
    fun forgetInviteCode(relayUrl: String, groupId: String) {
        synchronized(changeLock) { _inviteCodes.value -= "$relayUrl|$groupId" }
    }

    /** Admin action: assign one or more roles to a user, or none to add them as a member (kind 9000). */
    fun putUser(
        relayUrl: String,
        groupId: String,
        targetPubkey: String,
        roles: List<String>,
        signer: NostrSigner?
    ) {
        val cleanedRoles = roles.map { it.trim() }.filter { it.isNotEmpty() }
        change(
            relayUrl, groupId, RoomChange.Action.ROLE, signer, Nip29.KIND_PUT_USER,
            listOf(listOf("p", targetPubkey) + cleanedRoles),
            target = targetPubkey,
            wasMade = { hasRole(it, targetPubkey, cleanedRoles) },
            tryAgain = { putUser(relayUrl, groupId, targetPubkey, roles, signer) },
        ) { pool, repo ->
            repo.getRoom(relayUrl, groupId)?.let { room ->
                if (cleanedRoles.isNotEmpty() && targetPubkey !in room.admins) {
                    repo.updateAdmins(relayUrl, groupId, room.admins + targetPubkey)
                }
                if (room.members.isNotEmpty() && targetPubkey !in room.members) {
                    repo.updateMembers(relayUrl, groupId, room.members + targetPubkey)
                }
            }
            askForState(pool, relayUrl, groupId)
        }
    }

    private suspend fun hasRole(records: Records, who: String, roles: List<String>): Boolean? {
        val admins = records.of(Nip29.KIND_GROUP_ADMINS)?.event ?: return null
        val theirs = Nip29.parseGroupAdmins(admins).firstOrNull { it.pubkey == who }?.roles
        return when {
            roles.isEmpty() -> if (theirs != null) false else records.hasMember(who)
            // Our relay keeps the first role only.
            theirs != null && roles.first() in theirs -> true
            // It lists admins and moderators. A role it doesn't list may still have been given.
            theirs != null || roles.first() in LISTED_ROLES -> false
            else -> null
        }
    }

    /** Not on the relay's member list, or the relay has neither a list nor the group. Null when it doesn't say. */
    private suspend fun hasLeft(records: Records, me: String): Boolean? {
        val list = records.of(Nip29.KIND_GROUP_MEMBERS) ?: return null
        if (list.event != null) return me !in Nip29.parseGroupMembers(list.event)
        val group = records.of(Nip29.KIND_GROUP_METADATA) ?: return null
        return if (group.event == null) true else null
    }

    /** Leave a group (kind 9022). It stays on the phone until the relay says we're out. */
    fun leaveGroup(relayUrl: String, groupId: String, signer: NostrSigner?) {
        // An account that can't sign has nothing to ask the relay.
        if (signer == null) return takeOffPhone(relayUrl, groupId)
        change(
            relayUrl, groupId, RoomChange.Action.LEAVE, signer, Nip29.KIND_LEAVE_REQUEST,
            wasMade = { hasLeft(it, signer.pubkeyHex) },
            tryAgain = { leaveGroup(relayUrl, groupId, signer) },
        ) { _, _ -> forgetRoom(relayUrl, groupId, signer) }
    }

    /** Admin action: delete a group (kind 9008). It stays on the phone until the relay says it's gone. */
    fun deleteGroup(relayUrl: String, groupId: String, signer: NostrSigner?) {
        change(
            relayUrl, groupId, RoomChange.Action.DELETE, signer, Nip29.KIND_DELETE_GROUP,
            sureAfterNo = false, // It said no, and a missing record doesn't make that a yes.
            wasMade = { it.of(Nip29.KIND_GROUP_METADATA)?.let { record -> record.event == null } },
            tryAgain = { deleteGroup(relayUrl, groupId, signer) },
        ) { _, _ -> forgetRoom(relayUrl, groupId, signer) }
    }

    /** Remove a room we left or deleted from the phone and from the member's own list. */
    private fun forgetRoom(relayUrl: String, groupId: String, signer: NostrSigner?) {
        val wasOnList = groupRepo?.let { it.getRoom(relayUrl, groupId) != null || it.isOffPhone(relayUrl, groupId) } == true
        // Or its connection would stay open, now and after every start.
        groupRepo?.setNotified(relayUrl, groupId, false)
        groupRepo?.removeGroup(relayUrl, groupId)
        unsubscribeFromGroup(relayUrl, groupId)
        publishGroupList(signer, leftOne = wasOnList)
    }

    /** Admin action: remove a user from the group (kind 9001). */
    fun removeUser(
        relayUrl: String,
        groupId: String,
        targetPubkey: String,
        signer: NostrSigner?
    ) {
        change(
            relayUrl, groupId, RoomChange.Action.REMOVE, signer, kind = 9001,
            tags = listOf(listOf("p", targetPubkey)),
            target = targetPubkey,
            wasMade = { it.hasMember(targetPubkey)?.not() },
            tryAgain = { removeUser(relayUrl, groupId, targetPubkey, signer) },
        ) { pool, repo ->
            repo.getRoom(relayUrl, groupId)?.let { room ->
                repo.updateMembers(relayUrl, groupId, room.members.filter { it != targetPubkey })
            }
            askForState(pool, relayUrl, groupId)
        }
    }

    /** One-shot preview fetch (metadata + members) for rooms not yet joined. Returns cached data immediately if available. */
    suspend fun fetchGroupPreview(relayUrl: String, groupId: String): GroupPreview {
        groupRepo?.getRoom(relayUrl, groupId)?.let { room ->
            if (room.metadata != null || room.members.isNotEmpty()) {
                Log.d("GroupListVM", "[preview] cache hit (joined) relay=$relayUrl group=$groupId name=${room.metadata?.name}")
                return GroupPreview(room.metadata, room.members)
            }
        }
        val cacheKey = "$relayUrl|$groupId"
        previewCache[cacheKey]?.let { cached ->
            if (cached.metadata != null || cached.members.isNotEmpty()) {
                Log.d("GroupListVM", "[preview] cache hit (preview) relay=$relayUrl group=$groupId members=${cached.members.size}")
                return cached
            }
        }
        if (relayUrl.isEmpty() || groupId.isEmpty()) {
            Log.w("GroupListVM", "[preview] called with empty relay or group — ignoring")
            return GroupPreview(null, emptyList())
        }
        val pool = relayPool ?: run {
            Log.w("GroupListVM", "[preview] relayPool is null — init() not called yet for relay=$relayUrl group=$groupId")
            return GroupPreview(null, emptyList())
        }
        val metaSubId = "grp-preview-meta-$groupId"
        val membersSubId = "grp-preview-members-$groupId"

        val metaDeferred = CompletableDeferred<Nip29.GroupMetadata?>()
        val membersDeferred = CompletableDeferred<List<String>>()

        Log.d("GroupListVM", "[preview] starting fetch relay=$relayUrl group=$groupId")
        return coroutineScope {
            // Subscribe BEFORE sending REQs — relayEvents has no replay, so events
            // arriving before collect() is active would be silently missed.
            val collectorReady = CompletableDeferred<Unit>()
            val collectJob = launch(Dispatchers.Default) {
                pool.relayEvents
                    .onSubscription { collectorReady.complete(Unit) }
                    .collect { ev ->
                        when {
                            ev.subscriptionId == metaSubId && ev.event.kind == Nip29.KIND_GROUP_METADATA -> {
                                val parsed = Nip29.parseGroupMetadata(ev.event)
                                Log.d("GroupListVM", "[preview] got metadata name=${parsed?.name} from ${ev.relayUrl}")
                                metaDeferred.complete(parsed)
                            }
                            ev.subscriptionId == membersSubId && ev.event.kind == Nip29.KIND_GROUP_MEMBERS -> {
                                val members = Nip29.parseGroupMembers(ev.event)
                                Log.d("GroupListVM", "[preview] got members count=${members.size} from ${ev.relayUrl}")
                                membersDeferred.complete(members)
                            }
                        }
                    }
            }

            // Wait until the collector is actually subscribed, then send REQs
            collectorReady.await()
            val sentMeta = pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(
                subscriptionId = metaSubId,
                filter = Filter(kinds = listOf(Nip29.KIND_GROUP_METADATA), dTags = listOf(groupId))
            ), skipBadCheck = true)
            val sentMembers = pool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(
                subscriptionId = membersSubId,
                filter = Filter(kinds = listOf(Nip29.KIND_GROUP_MEMBERS), dTags = listOf(groupId))
            ), skipBadCheck = true)
            Log.d("GroupListVM", "[preview] REQs sent sentMeta=$sentMeta sentMembers=$sentMembers relay=$relayUrl")

            val metadata = withTimeoutOrNull(5_000) { metaDeferred.await() }
            Log.d("GroupListVM", "[preview] metadata result=${metadata?.name} (${if (metadata == null) "timed out" else "ok"})")
            val members = withTimeoutOrNull(1_000) { membersDeferred.await() } ?: emptyList()
            Log.d("GroupListVM", "[preview] members result=${members.size}")

            collectJob.cancel()
            val preview = GroupPreview(metadata, members)
            if (metadata != null || members.isNotEmpty()) previewCache[cacheKey] = preview
            preview
        }
    }

    /**
     * Discover public chat rooms from known group relays.
     * Fetches kind 39000 (metadata) and 39002 (members), deduplicates, and ranks by member count.
     */
    fun discoverGroups() {
        val pool = relayPool ?: return
        if (_discoveryLoading.value) return
        _discoveryLoading.value = true
        _discoveredGroups.value = emptyList()

        discoverGen++
        val gen = discoverGen
        val metaSubId = "grp-discover-meta-$gen"
        val membersSubId = "grp-discover-members-$gen"
        pool.registerDedupBypass(metaSubId)
        pool.registerDedupBypass(membersSubId)
        val groupRelays = Nip29.DEFAULT_GROUP_RELAYS +
            (groupRepo?.getJoinedGroupKeys()?.map { it.first }?.distinct() ?: emptyList())
        val relayUrls = groupRelays.distinct()

        viewModelScope.launch(Dispatchers.Default) {
            val metadataMap = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Nip29.GroupMetadata>>() // key -> (relayUrl, metadata)
            val membersMap = java.util.concurrent.ConcurrentHashMap<String, List<String>>() // groupId -> members

            val collectorReady = CompletableDeferred<Unit>()
            val collectJob = launch {
                pool.relayEvents
                    .onSubscription { collectorReady.complete(Unit) }
                    .collect { ev ->
                        when {
                            ev.subscriptionId == metaSubId && ev.event.kind == Nip29.KIND_GROUP_METADATA -> {
                                val meta = Nip29.parseGroupMetadata(ev.event) ?: return@collect
                                val key = "${ev.relayUrl}|${meta.groupId}"
                                metadataMap.putIfAbsent(key, Pair(ev.relayUrl, meta))
                            }
                            ev.subscriptionId == membersSubId && ev.event.kind == Nip29.KIND_GROUP_MEMBERS -> {
                                val groupId = ev.event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: return@collect
                                val members = Nip29.parseGroupMembers(ev.event)
                                val key = "${ev.relayUrl}|$groupId"
                                membersMap[key] = members
                            }
                        }
                    }
            }

            collectorReady.await()

            val metaFilter = Filter(kinds = listOf(Nip29.KIND_GROUP_METADATA), limit = 200)
            val membersFilter = Filter(kinds = listOf(Nip29.KIND_GROUP_MEMBERS), limit = 200)
            for (url in relayUrls) {
                pool.sendToRelayOrEphemeral(url, ClientMessage.req(metaSubId, metaFilter), skipBadCheck = true)
                pool.sendToRelayOrEphemeral(url, ClientMessage.req(membersSubId, membersFilter), skipBadCheck = true)
            }

            // Wait for responses, emitting intermediate results
            val deadline = System.currentTimeMillis() + 8_000
            while (System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(500)
                emitDiscoveredGroups(metadataMap, membersMap)
            }

            collectJob.cancel()
            for (url in relayUrls) {
                pool.sendToRelayOrEphemeral(url, ClientMessage.close(metaSubId), skipBadCheck = true)
                pool.sendToRelayOrEphemeral(url, ClientMessage.close(membersSubId), skipBadCheck = true)
            }

            emitDiscoveredGroups(metadataMap, membersMap)
            _discoveryLoading.value = false
        }
    }

    private fun emitDiscoveredGroups(
        metadataMap: Map<String, Pair<String, Nip29.GroupMetadata>>,
        membersMap: Map<String, List<String>>
    ) {
        val joinedKeys = groupRepo?.getJoinedGroupKeys()
            ?.map { "${it.first}|${it.second}" }?.toSet() ?: emptySet()

        val groups = metadataMap.entries
            .filter { it.key !in joinedKeys }
            .map { (key, pair) ->
                val members = membersMap[key] ?: emptyList()
                DiscoveredGroup(pair.first, pair.second, members)
            }
            .sortedByDescending { it.members.size }

        _discoveredGroups.value = groups
    }

    /**
     * Publish the user's current group list as a kind 10009 replaceable event.
     * Builds entries from GroupRepository's joined groups. Only [signer]'s own list is sent, and an
     * empty one only when they just left their last group ([leftOne]).
     */
    private fun publishGroupList(signer: NostrSigner?, leftOne: Boolean = false) {
        val s = signer ?: return
        val repo = groupRepo ?: return
        val pool = relayPool ?: return
        if (repo.hasOldRooms(s.pubkeyHex)) {
            // Rooms saved before 1.10.2 are compared with the published list first. Until then
            // nothing is sent; a later change, or one after the next start, sends the whole list.
            val lists = ownLists ?: return
            viewModelScope.launch(Dispatchers.Default) {
                if (lists.compareRooms(s.pubkeyHex) && groupRepo === repo) publishGroupList(signer, leftOne)
            }
            return
        }
        var entries = emptyList<SimpleGroupEntry>()
        val isTheirs = repo.ifListOf(s.pubkeyHex) {
            entries = repo.getJoinedGroupKeys().map { (relayUrl, groupId) ->
                val room = repo.getRoom(relayUrl, groupId)
                SimpleGroupEntry(groupId, relayUrl, room?.metadata?.name)
            } + repo.roomsOffPhone().map { (relayUrl, groupId, name) -> SimpleGroupEntry(groupId, relayUrl, name) }
        }
        if (!isTheirs || (entries.isEmpty() && !leftOne)) return
        val tags = Nip51.buildSimpleGroupsTags(entries)
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val event = s.signEvent(
                    kind = Nip51.KIND_SIMPLE_GROUPS,
                    content = "",
                    tags = tags
                )
                val msg = ClientMessage.event(event)
                pool.sendToWriteRelays(msg)
                for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                    pool.sendToRelayOrEphemeral(url, msg)
                }
            } catch (_: Exception) { }
        }
    }

    private fun subId(type: String, groupId: String) = "$SUB_PREFIX$type-$groupId"

    companion object {
        private const val SUB_PREFIX = "grp-"
        private val LISTED_ROLES = setOf("admin", "moderator")
    }
}
