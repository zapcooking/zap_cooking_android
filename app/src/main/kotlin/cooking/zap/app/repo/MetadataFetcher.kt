package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrUriData
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.SubscriptionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext

/**
 * Handles batched fetching of profiles, reply counts, zap counts, and quoted events.
 * Extracted from FeedViewModel to reduce its size.
 */
class MetadataFetcher(
    private val relayPool: RelayPool,
    private val outboxRouter: OutboxRouter,
    private val subManager: SubscriptionManager,
    private val profileRepo: ProfileRepository,
    private val eventRepo: EventRepository,
    private val scope: CoroutineScope,
    private val processingContext: CoroutineContext
) {
    // Batched profile fetching
    private val pendingProfilePubkeys = mutableSetOf<String>()
    private val pendingProfileRelayHints = mutableMapOf<String, List<String>>()
    private val inFlightProfiles = mutableSetOf<String>() // currently being fetched, prevents re-queueing
    private var profileBatchJob: Job? = null
    private var metaBatchCounter = 0
    private val profileAttempts = mutableMapOf<String, Int>()

    // Batched reply count fetching
    private val pendingReplyCountIds = mutableSetOf<String>()
    private var replyCountBatchJob: Job? = null
    private var replyCountBatchCounter = 0

    // Batched zap count fetching
    private val pendingZapCountIds = mutableSetOf<String>()
    private var zapCountBatchJob: Job? = null
    private var zapCountBatchCounter = 0

    // Quoted event fetching
    private val scannedQuoteEvents = mutableSetOf<String>()
    private val failedQuoteFetches = mutableMapOf<String, Long>() // eventId -> timestamp of failure
    private val nostrNoteUriRegex = Regex("""nostr:(note1|nevent1|naddr1)[a-z0-9]+""")
    private val validHexId = Regex("""^[0-9a-f]{64}$""")

    // Pubkeys that have been attempted MAX times and never found — stop fetching from feeds.
    // Only cleared on account switch. Profile page bypasses this via forceProfileFetch().
    private val exhaustedProfiles = mutableSetOf<String>()

    companion object {
        private const val MAX_PROFILE_ATTEMPTS = 2
        private const val QUOTE_RETRY_MS = 30_000L // retry failed quotes after 30s

        /** diVine's own relay — holds its addressable videos (NIP-71 3423x). */
        private const val DIVINE_RELAY = "wss://relay.divine.video"

        /**
         * How long the relays a link names get to answer once another relay is done. Under the
         * 8 seconds that screens and cards wait, so that a card's second try isn't turned away.
         */
        private const val HINT_WAIT_MS = 7_000L
    }

    // Batched quote fetching (unified queue for inline + on-demand)
    private val pendingOnDemandQuotes = mutableSetOf<String>()
    private val inFlightQuotes = mutableSetOf<String>() // currently being fetched, prevents re-queueing
    private val pendingRelayHints = mutableMapOf<String, List<String>>()
    private var onDemandQuoteBatchJob: Job? = null
    private var onDemandQuoteBatchCounter = 0

    // Addressable event fetching
    private val inFlightAddressables = mutableSetOf<String>()
    private var addressableBatchCounter = 0

    // Poll vote fetching for quoted polls
    private val fetchedPollVotes = mutableSetOf<String>()
    private var pollVoteBatchCounter = 0

    // Zap poll vote fetching for quoted zap polls
    private val fetchedZapPollVotes = mutableSetOf<String>()
    private var zapPollVoteBatchCounter = 0

    /** Returns URLs of the top relays by author coverage for quote lookups. Set by FeedViewModel. */
    var quoteRelayProvider: (() -> List<String>)? = null

    fun clear() {
        profileBatchJob?.cancel()
        replyCountBatchJob?.cancel()
        zapCountBatchJob?.cancel()
        onDemandQuoteBatchJob?.cancel()
        synchronized(pendingProfilePubkeys) {
            pendingProfilePubkeys.clear()
            pendingProfileRelayHints.clear()
            inFlightProfiles.clear()
        }
        synchronized(pendingReplyCountIds) { pendingReplyCountIds.clear() }
        synchronized(pendingZapCountIds) { pendingZapCountIds.clear() }
        synchronized(pendingOnDemandQuotes) {
            pendingOnDemandQuotes.clear()
            inFlightQuotes.clear()
            pendingRelayHints.clear()
        }
        profileAttempts.clear()
        exhaustedProfiles.clear()
        scannedQuoteEvents.clear()
        failedQuoteFetches.clear()
        synchronized(fetchedPollVotes) { fetchedPollVotes.clear() }
        synchronized(fetchedZapPollVotes) { fetchedZapPollVotes.clear() }
        metaBatchCounter = 0
        replyCountBatchCounter = 0
        zapCountBatchCounter = 0
        onDemandQuoteBatchCounter = 0
    }

    fun queueProfileFetch(pubkey: String) = addToPendingProfiles(pubkey)

    /**
     * Force-fetch a profile even if it was previously exhausted. Used by profile pages
     * where the user explicitly navigated to a profile and expects to see data.
     */
    fun forceProfileFetch(pubkey: String) {
        synchronized(pendingProfilePubkeys) {
            if (profileRepo.has(pubkey)) return
            exhaustedProfiles.remove(pubkey)
            profileAttempts.remove(pubkey)
        }
        addToPendingProfiles(pubkey)
    }

    fun addToPendingProfiles(pubkey: String, relayHints: List<String> = emptyList()) {
        synchronized(pendingProfilePubkeys) {
            if (profileRepo.has(pubkey)) return
            if (pubkey in exhaustedProfiles) return
            if (pubkey in inFlightProfiles) return
            val attempts = profileAttempts[pubkey] ?: 0
            if (attempts >= MAX_PROFILE_ATTEMPTS) {
                exhaustedProfiles.add(pubkey)
                return
            }
            if (pubkey in pendingProfilePubkeys) return
            pendingProfilePubkeys.add(pubkey)
            if (relayHints.isNotEmpty()) pendingProfileRelayHints[pubkey] = relayHints
            val shouldFlushNow = pendingProfilePubkeys.size >= 200
            if (shouldFlushNow) {
                profileBatchJob?.cancel()
                flushProfileBatch()
            } else if (profileBatchJob == null || profileBatchJob?.isActive != true) {
                profileBatchJob = scope.launch(processingContext) {
                    delay(100)
                    synchronized(pendingProfilePubkeys) { flushProfileBatch() }
                }
            }
        }
    }

    fun addToPendingReplyCounts(eventId: String) {
        synchronized(pendingReplyCountIds) {
            pendingReplyCountIds.add(eventId)
            val shouldFlushNow = pendingReplyCountIds.size >= 150
            if (shouldFlushNow) {
                replyCountBatchJob?.cancel()
                flushReplyCountBatch()
            } else if (replyCountBatchJob == null || replyCountBatchJob?.isActive != true) {
                replyCountBatchJob = scope.launch(processingContext) {
                    delay(500)
                    synchronized(pendingReplyCountIds) { flushReplyCountBatch() }
                }
            }
        }
    }

    fun addToPendingZapCounts(eventId: String) {
        synchronized(pendingZapCountIds) {
            pendingZapCountIds.add(eventId)
            val shouldFlushNow = pendingZapCountIds.size >= 150
            if (shouldFlushNow) {
                zapCountBatchJob?.cancel()
                flushZapCountBatch()
            } else if (zapCountBatchJob == null || zapCountBatchJob?.isActive != true) {
                zapCountBatchJob = scope.launch(processingContext) {
                    delay(500)
                    synchronized(pendingZapCountIds) { flushZapCountBatch() }
                }
            }
        }
    }

    fun requestQuotedEvent(eventId: String, relayHints: List<String> = emptyList()) {
        synchronized(pendingOnDemandQuotes) {
            if (eventRepo.getEvent(eventId) != null) return
            // Deleted on this phone, or by somebody who is muted. No public relay has it.
            if (eventRepo.isPrivate(eventId)) return
            if (eventId in inFlightQuotes) return
            val failedAt = failedQuoteFetches[eventId]
            if (failedAt != null && System.currentTimeMillis() - failedAt < QUOTE_RETRY_MS) return
            if (eventId in pendingOnDemandQuotes) return
            // Clear old failure so this attempt is fresh
            if (failedAt != null) failedQuoteFetches.remove(eventId)
            pendingOnDemandQuotes.add(eventId)
            if (relayHints.isNotEmpty()) {
                pendingRelayHints[eventId] = relayHints
            }
            val shouldFlushNow = pendingOnDemandQuotes.size >= 200
            if (shouldFlushNow) {
                onDemandQuoteBatchJob?.cancel()
                flushOnDemandQuoteBatch()
            } else if (onDemandQuoteBatchJob == null || onDemandQuoteBatchJob?.isActive != true) {
                onDemandQuoteBatchJob = scope.launch(processingContext) {
                    delay(300)
                    synchronized(pendingOnDemandQuotes) { flushOnDemandQuoteBatch() }
                }
            }
        }
    }

    /**
     * Fetch an event expected to live on our own write/read relays.
     * Sends a single-event REQ directly — no batching or ephemeral connections needed.
     */
    fun requestOwnEvent(eventId: String) {
        if (eventRepo.getEvent(eventId) != null || eventRepo.isPrivate(eventId)) return
        val subId = "own-${onDemandQuoteBatchCounter++}"
        val msg = ClientMessage.req(subId, Filter(ids = listOf(eventId)))
        relayPool.sendToWriteRelays(msg)
        relayPool.sendToReadRelays(msg)
        scope.launch {
            subManager.awaitEoseWithTimeout(subId, timeoutMs = 5_000)
            subManager.closeSubscription(subId)
        }
    }

    /**
     * Fetch kind 1018 poll responses for a quoted poll event.
     * Sends a REQ to top relays so the PollSection can render results.
     */
    fun requestPollVotes(pollEventId: String) {
        synchronized(fetchedPollVotes) {
            if (!fetchedPollVotes.add(pollEventId)) return
        }
        val subId = "qpoll-${pollVoteBatchCounter++}"
        val filter = Filter(kinds = listOf(cooking.zap.app.nostr.Nip88.KIND_POLL_RESPONSE), eTags = listOf(pollEventId))
        val msg = ClientMessage.req(subId, filter)
        relayPool.sendToAllRelays(msg)
        // Also try poll-specified relays
        val pollEvent = eventRepo.getEvent(pollEventId)
        if (pollEvent != null) {
            val sentUrls = relayPool.getReadRelayUrls().toSet() + relayPool.getWriteRelayUrls().toSet()
            for (url in cooking.zap.app.nostr.Nip88.cappedPollRelays(pollEvent)) {
                if (url !in sentUrls) relayPool.sendToRelayOrEphemeral(url, msg)
            }
        }
        scope.launch {
            subManager.awaitEoseWithTimeout(subId, timeoutMs = 8_000)
            subManager.closeSubscription(subId)
        }
    }

    /**
     * Fetch kind 9735 zap receipts for a quoted zap poll event.
     * Sends a REQ to top relays so the ZapPollSection can render results.
     */
    fun requestZapPollVotes(pollEventId: String) {
        synchronized(fetchedZapPollVotes) {
            if (!fetchedZapPollVotes.add(pollEventId)) return
        }
        val subId = "qzpoll-${zapPollVoteBatchCounter++}"
        val filter = Filter(kinds = listOf(9735), eTags = listOf(pollEventId))
        val msg = ClientMessage.req(subId, filter)
        relayPool.sendToAllRelays(msg)
        // Also try poll-specified relays
        val pollEvent = eventRepo.getEvent(pollEventId)
        if (pollEvent != null) {
            val sentUrls = relayPool.getReadRelayUrls().toSet() + relayPool.getWriteRelayUrls().toSet()
            for (url in cooking.zap.app.nostr.Nip69.cappedZapPollRelays(pollEvent)) {
                if (url !in sentUrls) relayPool.sendToRelayOrEphemeral(url, msg)
            }
        }
        scope.launch {
            subManager.awaitEoseWithTimeout(subId, timeoutMs = 8_000)
            subManager.closeSubscription(subId)
        }
    }

    fun requestAddressableEvent(kind: Int, author: String, dTag: String, relayHints: List<String> = emptyList()) {
        // A request that asked other relays, or that a reconnect dropped, doesn't stand in for this one.
        val coordKey = "${relayPool.reconnectGeneration}:$kind:$author:$dTag:$relayHints"
        synchronized(pendingOnDemandQuotes) {
            if (coordKey in inFlightAddressables) return
            inFlightAddressables.add(coordKey)
        }
        val subId = "addr-${addressableBatchCounter++}"
        // Addressable video (NIP-71 34235/34236): query both kinds of the
        // family — some clients mislabel the kind when they build naddrs
        // (same defense as iOS VideoCache).
        val kinds = if (Nip71.isAddressableVideoKind(kind)) {
            listOf(Nip71.KIND_ADDRESSABLE_VIDEO, Nip71.KIND_ADDRESSABLE_SHORT_VIDEO)
        } else {
            listOf(kind)
        }
        val filter = Filter(kinds = kinds, authors = listOf(author), dTags = listOf(dTag), limit = 1)
        val msg = ClientMessage.req(subId, filter)
        val answers = relayPool.watchSubscription(subId)
        val asked = System.nanoTime()

        val topRelays = quoteRelayProvider?.invoke() ?: emptyList()
        // Hints first: the naddr/q-tag relay is the one place the event is
        // known to live (the cross-client plan's fetch ladder starts there).
        val targetUrls = (relayHints + topRelays).distinct()
        // The relays the link names that will get the request and haven't answered it.
        val hinted = mutableSetOf<String>()
        if (targetUrls.isNotEmpty()) {
            for (url in targetUrls) {
                if (relayPool.askRelay(url, subId, listOf(filter)) && url in relayHints) hinted += url
            }
        } else {
            relayPool.sendToTopRelays(msg, maxRelays = 10)
        }

        scope.launch(processingContext) {
            try {
                awaitAddressable(answers, hinted, asked, onDone = { relayPool.closeExceptOn(subId, hinted) }) {
                    it.kind in kinds && it.pubkey == author &&
                        it.tags.any { tag -> tag.size >= 2 && tag[0] == "d" && tag[1] == dTag }
                }
            } finally {
                relayPool.unwatchSubscription(subId)
                subManager.closeSubscription(subId)
                synchronized(pendingOnDemandQuotes) {
                    inFlightAddressables.remove(coordKey)
                }
            }
        }
    }

    /**
     * Waits for a genuine event [wanted] accepts, or for one relay to say it's done and every relay in
     * [hinted] to answer: a link's relay is often still connecting when the others are done.
     * [onDone] runs when the first one is done and only [hinted] is still waited for.
     */
    private suspend fun awaitAddressable(
        answers: ReceiveChannel<RelayPool.RelayAnswer>,
        hinted: MutableSet<String>,
        askedNanos: Long,
        onDone: () -> Unit,
        wanted: (NostrEvent) -> Boolean,
    ) {
        withTimeoutOrNull(15_000) {
            var done = false
            while (!done || hinted.isNotEmpty()) {
                val answer = if (done) {
                    val left = HINT_WAIT_MS - (System.nanoTime() - askedNanos) / 1_000_000
                    withTimeoutOrNull(left) { answers.receive() } ?: break
                } else {
                    answers.receive()
                }
                val event = answer.event
                if (event != null) {
                    // Only a genuine one ends the wait.
                    if (wanted(event) && event.verifySignature()) break
                    continue
                }
                hinted -= answer.relayUrl
                if (!done && !answer.refused) {
                    done = true
                    if (hinted.isNotEmpty()) onDone()
                }
            }
        }
    }

    /**
     * Second-pass addressable fetch after [requestAddressableEvent] came back
     * empty: adds `wss://relay.divine.video` for NIP-71 addressable video
     * (diVine's own relay — the one place a cold-cache video is guaranteed to
     * live; its coordinate is usually absent from general relays). Never damus,
     * never nostr.band. Distinct in-flight key so an empty first pass doesn't
     * block this retry.
     */
    fun retryAddressableEvent(kind: Int, author: String, dTag: String, relayHints: List<String> = emptyList()) {
        val coordKey = "retry-$kind:$author:$dTag"
        synchronized(pendingOnDemandQuotes) {
            if (coordKey in inFlightAddressables) return
            inFlightAddressables.add(coordKey)
        }
        val subId = "addr-retry-${addressableBatchCounter++}"
        val kinds = if (Nip71.isAddressableVideoKind(kind)) {
            listOf(Nip71.KIND_ADDRESSABLE_VIDEO, Nip71.KIND_ADDRESSABLE_SHORT_VIDEO)
        } else {
            listOf(kind)
        }
        val filter = Filter(kinds = kinds, authors = listOf(author), dTags = listOf(dTag), limit = 1)
        val msg = ClientMessage.req(subId, filter)

        val targetUrls = LinkedHashSet<String>()
        relayHints.forEach { targetUrls.add(it) }
        quoteRelayProvider?.invoke()?.forEach { targetUrls.add(it) }
        if (Nip71.isAddressableVideoKind(kind)) targetUrls.add(DIVINE_RELAY)

        if (targetUrls.isEmpty()) {
            relayPool.sendToTopRelays(msg, maxRelays = 10)
        } else {
            for (url in targetUrls) {
                relayPool.sendToRelayOrEphemeral(url, msg)
            }
        }

        scope.launch(processingContext) {
            subManager.awaitEoseWithTimeout(subId, 10_000)
            subManager.closeSubscription(subId)
            synchronized(pendingOnDemandQuotes) {
                inFlightAddressables.remove(coordKey)
            }
        }
    }

    fun fetchQuotedEvents(event: cooking.zap.app.nostr.NostrEvent) {
        event.tags.filter { it.size >= 2 && it[0] == "q" }
            .forEach { tag ->
                val value = tag[1].lowercase()
                val hints = mutableListOf<String>()
                if (tag.size >= 3 && tag[2].startsWith("wss://")) hints.add(tag[2])
                // NIP-18 lets a `q` name an addressable event by coordinate
                // ("34236:pubkey:d"), not just an event id — route those to
                // the addressable fetch path (benchmark 2's quote).
                val coordinate = Nip71.parseCoordinate(value)
                if (coordinate != null) {
                    requestAddressableEvent(
                        coordinate.kind, coordinate.pubkey, coordinate.dTag, hints
                    )
                } else if (validHexId.matches(value)) {
                    requestQuotedEvent(value, hints)
                }
            }
        for (match in nostrNoteUriRegex.findAll(event.content)) {
            val decoded = Nip19.decodeNostrUri(match.value)
            when (decoded) {
                is NostrUriData.NoteRef -> requestQuotedEvent(decoded.eventId, decoded.relays)
                is NostrUriData.AddressRef -> {
                    val kind = decoded.kind ?: continue
                    val author = decoded.author ?: continue
                    requestAddressableEvent(kind, author, decoded.dTag, decoded.relays)
                }
                else -> {}
            }
        }
    }

    fun sweepMissingProfiles() {
        val currentFeed = eventRepo.feed.value
        for (event in currentFeed) {
            if (eventRepo.getProfileData(event.pubkey) == null) {
                addToPendingProfiles(event.pubkey)
            }
            for (reposter in eventRepo.getReposterPubkeys(event.id).take(5)) {
                if (eventRepo.getProfileData(reposter) == null) {
                    addToPendingProfiles(reposter)
                }
            }
            if ((event.kind == 1 || event.kind == 30023) && event.id !in scannedQuoteEvents) {
                scannedQuoteEvents.add(event.id)
                fetchQuotedEvents(event)
            }
        }
        // Prevent unbounded growth
        if (scannedQuoteEvents.size > 5000) scannedQuoteEvents.clear()
    }

    /** Must be called while holding pendingProfilePubkeys lock */
    private fun flushProfileBatch() {
        if (pendingProfilePubkeys.isEmpty()) return
        val subId = "meta-batch-${metaBatchCounter++}"
        val pubkeys = pendingProfilePubkeys.toList()
        val relayHints = pendingProfileRelayHints.toMap()
        pendingProfilePubkeys.clear()
        pendingProfileRelayHints.clear()
        inFlightProfiles.addAll(pubkeys)

        pubkeys.forEach { profileAttempts[it] = (profileAttempts[it] ?: 0) + 1 }

        val maxAttempt = pubkeys.maxOf { profileAttempts[it] ?: 1 }
        if (maxAttempt <= 1) {
            outboxRouter.requestProfiles(subId, pubkeys)
        } else {
            // Retry: send to top 10 relays instead of all — most profiles are on major relays
            val filter = Filter(kinds = listOf(0, 30315), authors = pubkeys, limit = pubkeys.size * 2)
            relayPool.sendToTopRelays(ClientMessage.req(subId, filter), maxRelays = 10)
        }

        // Also send to any relay hints from nprofile references
        val hintUrls = relayHints.values.flatten().distinct()
        if (hintUrls.isNotEmpty()) {
            val hintPubkeys = relayHints.keys.toList()
            val filter = Filter(kinds = listOf(0, 30315), authors = hintPubkeys, limit = hintPubkeys.size * 2)
            val msg = ClientMessage.req(subId, filter)
            for (url in hintUrls) {
                relayPool.sendToRelayOrEphemeral(url, msg)
            }
        }

        scope.launch(processingContext) {
            subManager.awaitEoseWithTimeout(subId)
            subManager.closeSubscription(subId)
            synchronized(pendingProfilePubkeys) {
                inFlightProfiles.removeAll(pubkeys.toSet())
            }
        }
    }

    private fun flushReplyCountBatch() {
        if (pendingReplyCountIds.isEmpty()) return
        val subId = "reply-count-${replyCountBatchCounter++}"
        val eventIds = pendingReplyCountIds.toList()
        pendingReplyCountIds.clear()
        // Kind 1111 (NIP-22 comments) tags its parent via an `e` tag, so a
        // comment-on-comment reply counts toward the parent's reply count.
        val filter = Filter(kinds = listOf(1, Nip22.KIND_COMMENT), eTags = eventIds)
        relayPool.sendToReadRelays(ClientMessage.req(subId, filter))
        scope.launch {
            subManager.awaitEoseWithTimeout(subId)
            subManager.closeSubscription(subId)
        }
    }

    /** Must be called while holding pendingOnDemandQuotes lock */
    private fun flushOnDemandQuoteBatch() {
        if (pendingOnDemandQuotes.isEmpty()) return
        val batch = pendingOnDemandQuotes.toList()
        val hints = pendingRelayHints.toMap()
        pendingOnDemandQuotes.clear()
        pendingRelayHints.clear()
        inFlightQuotes.addAll(batch)

        val subId = "quote-${onDemandQuoteBatchCounter++}"
        val msg = ClientMessage.req(subId, Filter(ids = batch))

        // Send to top relays by coverage (most likely to have the quoted events)
        // plus any relay hints. Falls back to sendToAll if no scored relays available.
        val topRelays = quoteRelayProvider?.invoke() ?: emptyList()
        val hintUrls = hints.values.flatten().toSet()
        val targetUrls = (topRelays + hintUrls).distinct()

        if (targetUrls.isNotEmpty()) {
            for (url in targetUrls) {
                relayPool.sendToRelayOrEphemeral(url, msg)
            }
        } else {
            relayPool.sendToTopRelays(msg, maxRelays = 10)
        }

        scope.launch {
            subManager.awaitEoseWithTimeout(subId)
            subManager.closeSubscription(subId)
            synchronized(pendingOnDemandQuotes) {
                inFlightQuotes.removeAll(batch.toSet())
            }
            // Mark unfound events as temporarily failed (will retry after QUOTE_RETRY_MS)
            val now = System.currentTimeMillis()
            for (id in batch) {
                if (eventRepo.getEvent(id) == null) {
                    failedQuoteFetches[id] = now
                }
            }
            // Prevent unbounded growth — evict oldest entries
            if (failedQuoteFetches.size > 2000) {
                val cutoff = now - QUOTE_RETRY_MS * 2
                failedQuoteFetches.entries.removeAll { it.value < cutoff }
            }
        }
    }

    private fun flushZapCountBatch() {
        if (pendingZapCountIds.isEmpty()) return
        val subId = "zap-count-${zapCountBatchCounter++}"
        val eventIds = pendingZapCountIds.toList()
        pendingZapCountIds.clear()
        val filter = Filter(kinds = listOf(9735), eTags = eventIds)
        relayPool.sendToReadRelays(ClientMessage.req(subId, filter))
        scope.launch {
            subManager.awaitEoseWithTimeout(subId)
            subManager.closeSubscription(subId)
        }
    }
}
