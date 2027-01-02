package cooking.zap.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.Nip30
import cooking.zap.app.nostr.Nip53
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.NostrUriData
import cooking.zap.app.nostr.RelayHints
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.LiveChatMessage
import cooking.zap.app.repo.LiveStreamRepository
import cooking.zap.app.repo.MentionCandidate
import cooking.zap.app.repo.MentionSearchRepository
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.repo.RelayListRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class LiveStreamViewModel(app: Application) : AndroidViewModel(app) {

    companion object {
        private const val CHAT_PAGE_SIZE = 50
        /** How many pages with nothing to show are stepped over in one go. */
        private const val CHAT_PAGES_AT_ONCE = 20

        /** Pages asked for since the app started, on any stream's screen, so no name is used twice. */
        private val chatPagesAsked = AtomicInteger()
        private const val ZAP_SCAN_PAGE_SIZE = 1000

        /**
         * Public relays that archive kind-9735 receipts for popular streams
         * (sidecar's ZAP_ARCHIVE_RELAYS) — chat relays alone only hold
         * recent zaps.
         */
        private val ZAP_ARCHIVE_RELAYS = listOf(
            "wss://nostr21.com", "wss://relay.ditto.pub", "wss://nostr-01.yakihonne.com",
            "wss://relay.nostr.net", "wss://soloco.nl"
        )

        /**
         * Build the deduplicated chat relay list for a live stream, validating
         * `naddrRelayHints`, activity hints, and NIP-65 relays as public `wss://`
         * URLs (never admitting non-`wss://`, local/IP, or private relays).
         */
        fun resolveChatRelays(
            naddrRelayHints: List<String>,
            activityHints: List<String>,
            inboxRelays: List<String>,
            outboxRelays: List<String>,
            fallbackReadRelays: List<String>,
        ): List<String> {
            val validatedNaddr = naddrRelayHints.mapNotNull { RelayHints.sanitizeOrNull(it) }
            val validatedActivity = activityHints.mapNotNull { RelayHints.sanitizeOrNull(it) }
            val validatedInbox = inboxRelays.mapNotNull { RelayHints.sanitizeOrNull(it) }
            val validatedOutbox = outboxRelays.mapNotNull { RelayHints.sanitizeOrNull(it) }
            return (validatedNaddr + validatedActivity + validatedInbox + validatedOutbox)
                .distinct()
                .take(10)
                .ifEmpty {
                    fallbackReadRelays.mapNotNull { RelayHints.sanitizeOrNull(it) }.distinct().take(3)
                }
        }

        /** Pick the first validated public `wss://` stream relay hint from [chatRelays]. */
        fun selectStreamRelayHint(chatRelays: List<String>): String =
            chatRelays.firstNotNullOfOrNull { RelayHints.sanitizeOrNull(it) }.orEmpty()

        /**
         * Build NIP-53 kind-1311 live chat message tags with validated stream relay hints
         * and referenced author pubkeys (host, reply target, and `nostr:` mentions).
         */
        fun buildChatMessageTags(
            aTagValue: String,
            hostPubkey: String,
            text: String,
            chatRelays: List<String>,
            replyTarget: LiveChatMessage? = null,
            authorHintLookup: (String) -> String = { "" },
        ): List<List<String>> {
            val streamHint = selectStreamRelayHint(chatRelays)
            fun pTag(pubkey: String): List<String> {
                val hint = RelayHints.sanitize(authorHintLookup(pubkey)).ifEmpty { streamHint }
                return if (hint.isNotEmpty()) listOf("p", pubkey, hint) else listOf("p", pubkey)
            }

            val tags = mutableListOf(
                if (streamHint.isNotEmpty()) listOf("a", aTagValue, streamHint) else listOf("a", aTagValue),
                pTag(hostPubkey),
            )
            if (replyTarget != null) {
                val replyAuthor = replyTarget.senderPubkey.trim().takeIf { it.isNotEmpty() }
                tags.add(
                    if (replyAuthor != null) listOf("e", replyTarget.id, streamHint, "reply", replyAuthor)
                    else listOf("e", replyTarget.id, streamHint, "reply")
                )
                if (replyAuthor != null && tags.none { it.size >= 2 && it[0] == "p" && it[1] == replyAuthor }) {
                    tags.add(pTag(replyAuthor))
                }
            }
            // Auto-add p tags for nostr: mentions
            val mentionRegex = Regex("nostr:(npub1[a-z0-9]+|nprofile1[a-z0-9]+)")
            mentionRegex.findAll(text).forEach { match ->
                val data = Nip19.decodeNostrUri(match.value)
                val pubkey = when (data) {
                    is NostrUriData.ProfileRef -> data.pubkey
                    else -> null
                }
                if (pubkey != null && tags.none { it.size >= 2 && it[0] == "p" && it[1] == pubkey }) {
                    tags.add(pTag(pubkey))
                }
            }
            return tags
        }

        /**
         * Build NIP-25 / NIP-53 kind-7 reaction tags for a live chat message,
         * attaching validated stream relay hints and the referenced message author pubkey.
         */
        fun buildChatReactionTags(
            aTagValue: String,
            messageId: String,
            targetPubkey: String,
            chatRelays: List<String>,
            emoji: String = "+",
            emojiUrl: String? = null,
        ): List<List<String>> {
            val streamHint = selectStreamRelayHint(chatRelays)
            val tags = mutableListOf(
                listOf("e", messageId, streamHint, targetPubkey),
                if (streamHint.isNotEmpty()) listOf("p", targetPubkey, streamHint) else listOf("p", targetPubkey),
                if (streamHint.isNotEmpty()) listOf("a", aTagValue, streamHint) else listOf("a", aTagValue),
                listOf("k", Nip53.KIND_LIVE_CHAT_MESSAGE.toString()),
            )
            if (emojiUrl != null) {
                tags.add(listOf("emoji", emoji.removeSurrounding(":"), emojiUrl))
            }
            return tags
        }
    }

    private var liveStreamRepo: LiveStreamRepository? = null
    private var relayPool: RelayPool? = null
    private var outboxRouter: OutboxRouter? = null
    private var subManager: SubscriptionManager? = null
    private var contactRepo: ContactRepository? = null

    /** Everything that runs while the stream is on screen, from [init] to [cleanup]. */
    private var visit: Job? = null
    /** Whether the long scan for zaps was finished on an earlier visit. */
    @Volatile private var zapsScanned = false

    var hostPubkey: String = ""
        private set
    var dTag: String = ""
        private set
    private var aTagValue: String = ""
    @Volatile var chatRelays: List<String> = emptyList()
        private set
    @Volatile private var zapScanRelays: List<String> = emptyList()

    // Chat history paging (sidecar-style): newest page only on open; each
    // scroll-back pulls one more page until the in-memory cap or the stream's
    // first message is reached.
    private val _isLoadingOlder = MutableStateFlow(false)
    val isLoadingOlder: StateFlow<Boolean> = _isLoadingOlder
    private val _hasMoreChatHistory = MutableStateFlow(true)
    /** Where the next older page starts. Can be older than the oldest message on screen. */
    @Volatile private var chatHistoryReached: Long? = null
    /** The name of the latest request for a page. */
    @Volatile private var chatHistorySubId: String? = null
    val hasMoreChatHistory: StateFlow<Boolean> = _hasMoreChatHistory

    private val _activity = MutableStateFlow<Nip53.LiveActivity?>(null)
    val activity: StateFlow<Nip53.LiveActivity?> = _activity

    private val _messages = MutableStateFlow<List<LiveChatMessage>>(emptyList())
    val messages: StateFlow<List<LiveChatMessage>> = _messages

    private val _streamZapTotal = MutableStateFlow(0L)
    val streamZapTotal: StateFlow<Long> = _streamZapTotal

    private val _streamZapTotalUncertain = MutableStateFlow(false)
    val streamZapTotalUncertain: StateFlow<Boolean> = _streamZapTotalUncertain

    private val _messageText = MutableStateFlow("")
    val messageText: StateFlow<String> = _messageText

    private val _sending = MutableStateFlow(false)
    val sending: StateFlow<Boolean> = _sending

    private val _replyTarget = MutableStateFlow<LiveChatMessage?>(null)
    val replyTarget: StateFlow<LiveChatMessage?> = _replyTarget

    private var mentionSearchRepo: MentionSearchRepository? = null
    private val _mentionCandidates = MutableStateFlow<List<MentionCandidate>>(emptyList())
    val mentionCandidates: StateFlow<List<MentionCandidate>> = _mentionCandidates

    fun searchMention(query: String) { mentionSearchRepo?.search(query, viewModelScope) }
    fun clearMentionState() {
        _mentionCandidates.value = emptyList()
        mentionSearchRepo?.clear()
    }

    /** The stream comes on screen, for the first time or again after [cleanup]. */
    fun init(
        hostPubkey: String,
        dTag: String,
        liveStreamRepo: LiveStreamRepository,
        relayPool: RelayPool,
        relayListRepo: RelayListRepository,
        outboxRouter: OutboxRouter,
        subManager: SubscriptionManager,
        contactRepo: ContactRepository,
        profileRepo: ProfileRepository,
        naddrRelayHints: List<String> = emptyList()
    ) {
        val sameStream = this.hostPubkey == hostPubkey && this.dTag == dTag
        if (sameStream && visit?.isActive == true) return
        if (!sameStream) {
            chatRelays = emptyList()
            zapScanRelays = emptyList()
            zapsScanned = false
        }
        this.hostPubkey = hostPubkey
        this.dTag = dTag
        this.liveStreamRepo = liveStreamRepo
        this.relayPool = relayPool
        this.outboxRouter = outboxRouter
        this.subManager = subManager
        this.contactRepo = contactRepo
        chatHistoryReached = null
        // More can have arrived since an earlier visit than the first page has, so scrolling asks again.
        _hasMoreChatHistory.value = true
        // Known from an earlier visit, so the scroll could ask for a page before the first one is in.
        _isLoadingOlder.value = chatRelays.isNotEmpty()
        if (mentionSearchRepo == null) {
            mentionSearchRepo = MentionSearchRepository(
                profileRepo, contactRepo, relayPool, KeyRepository(getApplication())
            ).also { repo ->
                viewModelScope.launch { repo.candidates.collect { _mentionCandidates.value = it } }
            }
        }
        this.aTagValue = Nip53.aTagValue(hostPubkey, dTag)

        // Set current stream in repo
        liveStreamRepo.setCurrentStream(aTagValue)

        // Load initial activity
        _activity.value = liveStreamRepo.getActivity(aTagValue)

        val before = visit
        before?.cancel()
        val visit = SupervisorJob(viewModelScope.coroutineContext[Job])
        this.visit = visit
        val scope = viewModelScope + visit

        // Collect messages
        scope.launch {
            liveStreamRepo.currentChatMessages.collect { msgs ->
                _messages.value = msgs
            }
        }

        // Collect stream zap total
        scope.launch {
            liveStreamRepo.streamZapTotal.collect { total ->
                _streamZapTotal.value = total
            }
        }

        // Collect zap-total uncertainty (bounded relay scan may miss receipts)
        scope.launch {
            liveStreamRepo.streamZapTotalUncertain.collect { uncertain ->
                _streamZapTotalUncertain.value = uncertain
            }
        }

        // Also collect live activity updates
        scope.launch {
            liveStreamRepo.liveStreams.collect { streams ->
                val stream = streams[aTagValue]
                if (stream != null) _activity.value = stream.activity
            }
        }

        // Fetch host's relay list if not cached, then subscribe to chat
        scope.launch(Dispatchers.Default) {
            // It may still be closing a request with the same name.
            before?.join()
            if (chatRelays.isEmpty() && !relayListRepo.hasRelayList(hostPubkey)) {
                val rlSubId = "live-rl-${hostPubkey.take(8)}"
                val rlFilter = Filter(kinds = listOf(10002), authors = listOf(hostPubkey), limit = 1)
                val rlMsg = ClientMessage.req(rlSubId, rlFilter)
                try {
                    relayPool.sendToAll(rlMsg)
                    for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                        relayPool.sendToRelayOrEphemeral(url, rlMsg, skipBadCheck = true)
                    }
                    subManager.awaitEoseWithTimeout(rlSubId, timeoutMs = 4_000)
                } finally {
                    subManager.closeSubscription(rlSubId)
                }
            }

            val inboxRelays = relayListRepo.getReadRelays(hostPubkey) ?: emptyList()
            val outboxRelays = relayListRepo.getWriteRelays(hostPubkey) ?: emptyList()
            val activityHints = _activity.value?.relayHints ?: emptyList()
            // Prioritize validated relay hints (most likely to have chat), then inbox/outbox
            chatRelays = resolveChatRelays(
                naddrRelayHints = naddrRelayHints,
                activityHints = activityHints,
                inboxRelays = inboxRelays,
                outboxRelays = outboxRelays,
                fallbackReadRelays = relayPool.getReadRelayUrls(),
            )

            // Bypass pool dedup for live chat subs — the discovery sub, the
            // per-stream sub, and the history pager all receive kind 1311
            // events and must each reach EventRouter independently. Normally
            // registered by StartupCoordinator's discovery, but re-register
            // here so deep-linked streams work even when discovery is off.
            relayPool.registerDedupBypass("live-chat-")

            // Recent history first: long-running streams carry months of kind-1311,
            // and backfilling them wholesale (the old limit=200) stalls the chat for
            // seconds. Pull the newest page up front and page older history on
            // scroll (sidecar-style); the live subscription only covers now-10 so
            // relays don't replay the whole archive on connect. Flagged with
            // isLoadingOlder so the scroll sentinel can't fire a concurrent page
            // under the same subscription id.
            _isLoadingOlder.value = true
            try {
                loadChatHistory(from = null, than = null)
            } finally {
                if (visit.isActive) _isLoadingOlder.value = false
            }

            // Subscribe to chat, reactions, zaps — use writable, auto-reconnecting
            // ephemeral connections so we can both send and receive for the stream's
            // full duration without losing connectivity on transient drops.
            val chatATag = listOf(aTagValue)
            val chatFilter = Filter(
                kinds = listOf(1311),
                aTags = chatATag,
                limit = 100,
                since = System.currentTimeMillis() / 1000 - 10
            )
            val reactFilter = Filter(kinds = listOf(7), aTags = chatATag, limit = 500)
            val zapFilter = Filter(kinds = listOf(9735), aTags = chatATag, limit = 200)

            val chatSubId = "live-chat-$dTag"
            val reactSubId = "live-react-$dTag"
            val zapSubId = "live-zap-$dTag"

            // Not after [cleanup] closed them: nothing would close them again.
            synchronized(visit) {
                if (!visit.isActive) return@launch
                for (url in chatRelays) {
                    relayPool.sendToRelayOrEphemeral(url, ClientMessage.req(chatSubId, chatFilter), write = true, autoReconnect = true)
                    relayPool.sendToRelayOrEphemeral(url, ClientMessage.req(reactSubId, reactFilter), write = true, autoReconnect = true)
                    relayPool.sendToRelayOrEphemeral(url, ClientMessage.req(zapSubId, zapFilter), write = true, autoReconnect = true)
                }
            }

            // The live zap sub only sees receipts delivered while watching (plus
            // its small backfill) — a fraction of a popular stream's lifetime
            // total. Scan chat + archive relays once for a much closer number.
            // One scan is enough: the live request also brings the latest ones after coming back.
            if (!zapsScanned) scope.refreshZapTotal()
        }
    }

    /**
     * One page of older messages. [oldestShown] is the date of its oldest message that isn't by
     * an account the app blocks. [next] is where the page after it starts, or null when relays
     * have nothing older.
     */
    private class ChatPage(val oldestShown: Long?, val next: Long?)

    /**
     * One-shot kind-1311 page across the chat relays. Events route to the repo
     * through EventRouter via the shared "live-chat-" prefix (pool dedup is
     * bypassed for it; the repo dedupes the overlap). `until` is inclusive so
     * boundary-second messages aren't skipped. Null [until] fetches the newest
     * page.
     */
    private suspend fun fetchChatHistoryPage(until: Long?): ChatPage {
        val nothing = ChatPage(null, null)
        val pool = relayPool ?: return nothing
        val manager = subManager ?: return nothing
        if (chatRelays.isEmpty()) return nothing

        // Each page has its own name. A relay can answer a page late, or twice when it has only
        // just connected, and under one name that answer would end the page after it, also when
        // the stream is opened again.
        val subId = "live-chat-hist-${chatPagesAsked.incrementAndGet()}-$dTag"
        chatHistorySubId = subId
        // Read from the relays' own answers, in order, so every message is counted before the
        // page ends. A separate collector could start late or lag, count none, and end the
        // history early.
        val answers = pool.watchSubscription(subId)
        var oldestShown: Long? = null
        /** By relay, the date of each message it sent, by id. */
        val sent = HashMap<String, HashMap<String, Long>>()
        val finished = HashSet<String>()
        try {
            val filter = Filter(
                kinds = listOf(1311),
                aTags = listOf(aTagValue),
                limit = CHAT_PAGE_SIZE,
                until = until
            )
            for (url in chatRelays) {
                pool.sendToRelayOrEphemeral(url, ClientMessage.req(subId, filter), write = true, autoReconnect = true)
            }
            withTimeoutOrNull(8_000) {
                while (finished.size < chatRelays.size) {
                    val answer = answers.receive()
                    val event = answer.event
                    if (event == null) {
                        finished += answer.relayUrl
                        continue
                    }
                    if (until != null && event.created_at > until) continue
                    // Blocked accounts' messages count for how far the page reached, or a page of
                    // only theirs would look like the end.
                    sent.getOrPut(answer.relayUrl) { HashMap() }[event.id] = event.created_at
                    if (!MuteRepository.isAppBlocked(event)) {
                        oldestShown = minOf(oldestShown ?: event.created_at, event.created_at)
                    }
                }
            }
        } finally {
            pool.unwatchSubscription(subId)
            manager.closeSubscription(subId)
        }
        return ChatPage(oldestShown, nextChatPage(sent.values.map { it.values }, until, CHAT_PAGE_SIZE))
    }

    /**
     * Loads older messages, from [from] down, until there is one older than [than], the oldest
     * the app already has. The screen asks again only when it has a new oldest message, so pages
     * of only blocked accounts' messages are stepped over, and so are pages kept from an earlier
     * visit. After [CHAT_PAGES_AT_ONCE] it stops, and the next scroll carries on. On opening
     * both are null, and the first page with anything to show is enough.
     */
    private suspend fun loadChatHistory(from: Long?, than: Long?) {
        var until = from
        repeat(CHAT_PAGES_AT_ONCE) {
            val page = fetchChatHistoryPage(until)
            if (page.next == null) {
                // Not on opening: messages can still arrive, and then the scroll asks again.
                if (from != null) _hasMoreChatHistory.value = false
                return
            }
            until = page.next
            chatHistoryReached = until
            if (page.oldestShown != null && (than == null || page.oldestShown < than)) return
        }
    }

    /** Loads one older page of chat (scroll-back). Re-entrant calls are cheap no-ops. */
    fun loadOlderMessages() {
        if (_isLoadingOlder.value || !_hasMoreChatHistory.value || chatRelays.isEmpty()) return
        val repo = liveStreamRepo ?: return
        val oldest = repo.oldestChatMessageCreatedAt(aTagValue)
        val from = chatHistoryReached ?: oldest ?: return
        // The last page may still be on its way to the repo, and it reached down to [from].
        val than = minOf(oldest ?: from, from)
        val visit = visit?.takeIf { it.isActive } ?: return
        _isLoadingOlder.value = true
        (viewModelScope + visit).launch(Dispatchers.Default) {
            try {
                loadChatHistory(from, than)
                if (repo.chatMessageCount(aTagValue) >= LiveStreamRepository.MAX_CHAT_MESSAGES) {
                    _hasMoreChatHistory.value = false
                }
            } finally {
                if (visit.isActive) _isLoadingOlder.value = false
            }
        }
    }

    /**
     * One-shot kind-9735 scan across the chat relays plus zap-archive relays,
     * deduped by event id in the repository. Bounded sample: mark the total
     * uncertain (rendered "+") when relays went quiet or hit the page limit.
     */
    private fun CoroutineScope.refreshZapTotal() {
        val repo = liveStreamRepo ?: return
        val pool = relayPool ?: return
        val manager = subManager ?: return
        launch(Dispatchers.Default) {
            val relays = (chatRelays + ZAP_ARCHIVE_RELAYS).distinct().take(12)
            if (relays.isEmpty()) return@launch
            zapScanRelays = relays

            val subId = "live-zap-scan-$dTag"
            val received = java.util.concurrent.atomic.AtomicInteger(0)
            val seenIds = Collections.synchronizedSet(HashSet<String>())
            val counter = launch {
                pool.relayEvents.collect { relayEvent ->
                    if (relayEvent.subscriptionId == subId && seenIds.add(relayEvent.event.id)) {
                        received.incrementAndGet()
                    }
                }
            }
            try {
                val filter = Filter(kinds = listOf(9735), aTags = listOf(aTagValue), limit = ZAP_SCAN_PAGE_SIZE)
                for (url in relays) {
                    pool.sendToRelayOrEphemeral(url, ClientMessage.req(subId, filter))
                }
                val responded = manager.awaitEoseCount(subId, relays.size, 12_000)
                if (received.get() > 0 && (received.get() >= ZAP_SCAN_PAGE_SIZE || responded < relays.size)) {
                    repo.markZapTotalUncertain(aTagValue)
                }
                zapsScanned = responded > 0
            } finally {
                counter.cancel()
                manager.closeSubscription(subId)
            }
        }
    }

    fun updateText(text: String) {
        _messageText.value = text
    }

    fun setReplyTarget(message: LiveChatMessage) { _replyTarget.value = message }
    fun clearReplyTarget() { _replyTarget.value = null }

    fun sendMessage(signer: NostrSigner?) {
        val text = messageText.value.trim()
        if (text.isEmpty() || signer == null || sending.value) return
        val replyTarget = _replyTarget.value

        viewModelScope.launch(Dispatchers.Default) {
            _sending.value = true
            try {
                val router = outboxRouter
                val tags = buildChatMessageTags(
                    aTagValue = aTagValue,
                    hostPubkey = hostPubkey,
                    text = text,
                    chatRelays = chatRelays,
                    replyTarget = replyTarget,
                    authorHintLookup = { pk -> router?.getRelayHint(pk).orEmpty() },
                )
                val event = signer.signEvent(
                    kind = Nip53.KIND_LIVE_CHAT_MESSAGE,
                    content = text,
                    tags = tags
                )
                var sent = false
                for (url in chatRelays) {
                    if (relayPool?.sendToRelayOrEphemeral(url, ClientMessage.event(event)) == true) {
                        sent = true
                    }
                }
                if (sent) {
                    // Optimistic local update
                    liveStreamRepo?.addChatMessage(event)
                    _messageText.value = ""
                    _replyTarget.value = null
                }
            } catch (_: Exception) {
            } finally {
                _sending.value = false
            }
        }
    }

    fun sendReaction(
        messageId: String,
        targetPubkey: String,
        emoji: String,
        signer: NostrSigner?,
        resolvedEmojis: Map<String, String> = emptyMap()
    ) {
        signer ?: return
        val repo = liveStreamRepo ?: return
        val emojiUrl = if (emoji.startsWith(":") && emoji.endsWith(":")) {
            resolvedEmojis[emoji.removeSurrounding(":")]
        } else null
        // Optimistic local update
        repo.addReaction(aTagValue, messageId, signer.pubkeyHex, emoji)
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val tags = buildChatReactionTags(
                    aTagValue = aTagValue,
                    messageId = messageId,
                    targetPubkey = targetPubkey,
                    chatRelays = chatRelays,
                    emoji = emoji,
                    emojiUrl = emojiUrl,
                )
                val event = signer.signEvent(kind = 7, content = emoji, tags = tags)
                for (url in chatRelays) {
                    relayPool?.sendToRelayOrEphemeral(url, ClientMessage.event(event))
                }
            } catch (_: Exception) { }
        }
    }

    /** The stream leaves the screen, for good or until [init]. */
    fun cleanup(relayPool: RelayPool) {
        visit?.let { synchronized(it) { it.cancel() } }
        liveStreamRepo?.leaveStream(aTagValue)
        val chatSubId = "live-chat-$dTag"
        val reactSubId = "live-react-$dTag"
        val zapSubId = "live-zap-$dTag"
        val histSubId = chatHistorySubId
        val zapScanSubId = "live-zap-scan-$dTag"
        for (url in chatRelays) {
            relayPool.sendToRelay(url, ClientMessage.close(chatSubId))
            relayPool.sendToRelay(url, ClientMessage.close(reactSubId))
            relayPool.sendToRelay(url, ClientMessage.close(zapSubId))
            if (histSubId != null) relayPool.sendToRelay(url, ClientMessage.close(histSubId))
        }
        if (zapScanRelays.isNotEmpty()) {
            for (url in zapScanRelays) {
                relayPool.sendToRelay(url, ClientMessage.close(zapScanSubId))
            }
        } else {
            relayPool.sendToAll(ClientMessage.close(zapScanSubId))
        }
        // Release auto-reconnect so ephemeral relays can be evicted naturally
        relayPool.releaseEphemeralRelays(chatRelays)
        relayPool.releaseEphemeralRelays(zapScanRelays)
    }
}

/**
 * Where the next older page starts, or null when nothing older came back. [sent] has each relay's
 * dates. A relay that sent a full page may have more just below its last one, so the next page
 * starts at the newest of those. A relay with a short page has sent everything it has.
 */
internal fun nextChatPage(sent: List<Collection<Long>>, until: Long?, limit: Int): Long? {
    val oldest = sent.mapNotNull { it.minOrNull() }
    val oldestOfFull = sent.filter { it.size >= limit }.maxOfOrNull { it.min() }
    val reach = oldestOfFull ?: oldest.minOrNull() ?: return null
    if (until == null || reach < until) return reach
    // A full page within one second can't be paged through, so step over it.
    return if (oldestOfFull != null) until - 1 else null
}
