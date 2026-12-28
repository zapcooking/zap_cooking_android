package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.CustomEmoji
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip02
import cooking.zap.app.nostr.Nip13
import cooking.zap.app.nostr.Nip25
import cooking.zap.app.nostr.Nip89
import cooking.zap.app.nostr.Nip30
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.Nip18
import cooking.zap.app.nostr.Nip09
import cooking.zap.app.nostr.Nip57
import cooking.zap.app.nostr.Nip88
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.NotificationRepository
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.OwnLists.Draft
import cooking.zap.app.repo.PrivateReactionPublisher
import cooking.zap.app.repo.RelayListRepository
import cooking.zap.app.repo.WalletProvider
import cooking.zap.app.repo.PinRepository
import cooking.zap.app.repo.CustomEmojiRepository
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.PowPreferences
import cooking.zap.app.repo.ZapRefusedException
import cooking.zap.app.repo.ZapSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Handles user-initiated social actions: follow/block, reactions, reposts, zaps, pins, mutes.
 * Extracted from FeedViewModel to reduce its size.
 */
class SocialActionManager(
    private val relayPool: RelayPool,
    private val outboxRouter: OutboxRouter,
    private val eventRepo: EventRepository,
    private val contactRepo: ContactRepository,
    private val muteRepo: MuteRepository,
    private val notifRepo: NotificationRepository,
    private val dmRepo: DmRepository,
    private val pinRepo: PinRepository,
    private val deletedEventsRepo: DeletedEventsRepository,
    private val getWalletProvider: () -> WalletProvider,
    private val customEmojiRepo: CustomEmojiRepository,
    private val zapSender: ZapSender,
    private val powPrefs: PowPreferences,
    private val interfacePrefs: InterfacePreferences,
    private val relayListRepo: RelayListRepository,
    private val ownLists: OwnLists,
    private val metadataFetcher: MetadataFetcher,
    private val scope: CoroutineScope,
    private val getSigner: () -> NostrSigner?,
    private val getUserPubkey: () -> String?
) {
    private val _zapInProgress = MutableStateFlow<Set<String>>(emptySet())
    val zapInProgress: StateFlow<Set<String>> = _zapInProgress

    /**
     * Marks a zap to [id] as under way, before the address is looked for, which can take a few
     * seconds. False when one already is: a second one would be paid too.
     */
    private fun beginZap(id: String): Boolean {
        while (true) {
            val before = _zapInProgress.value
            if (id in before) return false
            if (_zapInProgress.compareAndSet(before, before + id)) return true
        }
    }

    /** [beginZap], or false after telling the member why this one isn't sent. */
    private fun beginZapOrTell(id: String): Boolean = beginZap(id).also { if (!it) _zapError.tryEmit(ZAP_ON_ITS_WAY) }

    /** Runs a zap that [beginZap] allowed. */
    private suspend fun <T> zapping(id: String, zap: suspend () -> T): T = try {
        zap()
    } finally {
        _zapInProgress.update { it - id }
    }

    private val _zapSuccess = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val zapSuccess: SharedFlow<String> = _zapSuccess

    private val _zapError = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val zapError: SharedFlow<String> = _zapError

    /**
     * Relays that accepted a re-broadcast, emitted per [broadcastEvent] call.
     * 0 means nothing was reachable — the user needs to know that as much as
     * they need to know it worked.
     */
    private val _broadcastResult = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    val broadcastResult: SharedFlow<Int> = _broadcastResult

    private val _reactionSent = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val reactionSent: SharedFlow<Unit> = _reactionSent

    // Non-null while the first-follow confirmation dialog is visible (holds the target pubkey).
    private val _pendingFirstFollow = MutableStateFlow<String?>(null)
    val pendingFirstFollow: StateFlow<String?> = _pendingFirstFollow

    // False while we are still checking relays; true once the check confirms no existing list.
    private val _firstFollowCheckDone = MutableStateFlow(false)
    val firstFollowCheckDone: StateFlow<Boolean> = _firstFollowCheckDone

    private var followCheckJob: Job? = null

    fun toggleFollow(pubkey: String) {
        val s = getSigner() ?: return
        val follow = !contactRepo.isFollowing(pubkey)

        if (follow && contactRepo.getFollowList().isEmpty()) {
            // Show the dialog immediately so the follow is blocked, then check relays in background.
            _pendingFirstFollow.value = pubkey
            _firstFollowCheckDone.value = false

            followCheckJob?.cancel()
            followCheckJob = scope.launch {
                val known = ownLists.learn(s.pubkeyHex, FOLLOWS)
                if (_pendingFirstFollow.value == null) return@launch // user already dismissed
                if (known && contactRepo.getFollowList().isEmpty()) {
                    // Confirmed no existing list — let user decide.
                    _firstFollowCheckDone.value = true
                    return@launch
                }
                _pendingFirstFollow.value = null
                _firstFollowCheckDone.value = false
                // Relays have an existing follow list — add and publish silently.
                if (known) changeFollows(s) { Nip02.addFollow(it, pubkey) }
            }
            return
        }

        scope.launch {
            changeFollows(s) { if (follow) Nip02.addFollow(it, pubkey) else Nip02.removeFollow(it, pubkey) }
        }
    }

    private suspend fun changeFollows(s: NostrSigner, change: (List<Nip02.FollowEntry>) -> List<Nip02.FollowEntry>) {
        ownLists.edit(s, FOLLOWS) {
            val now = contactRepo.getFollowList()
            val changed = change(now)
            if (changed == now) null else Draft(Nip02.buildFollowTags(changed))
        }
    }

    fun confirmFirstFollow() {
        val pubkey = _pendingFirstFollow.value ?: return
        dismissFirstFollow()
        val s = getSigner() ?: return
        scope.launch { changeFollows(s) { Nip02.addFollow(it, pubkey) } }
    }

    fun dismissFirstFollow() {
        _pendingFirstFollow.value = null
        _firstFollowCheckDone.value = false
        followCheckJob?.cancel()
        followCheckJob = null
    }

    fun followAll(pubkeys: Set<String>) {
        val s = getSigner() ?: return
        scope.launch {
            changeFollows(s) { now ->
                val followed = now.mapTo(HashSet()) { it.pubkey }
                pubkeys.filter { it !in followed }.fold(now) { list, pk -> Nip02.addFollow(list, pk) }
            }
        }
    }

    fun blockUser(pubkey: String) {
        muteRepo.blockUser(pubkey)
        eventRepo.purgeUser(pubkey)
        notifRepo.purgeUser(pubkey)
        dmRepo.purgeUser(pubkey)
        publishMuteList()
    }

    fun unblockUser(pubkey: String) {
        muteRepo.unblockUser(pubkey)
        publishMuteList()
    }

    fun muteThread(rootEventId: String) {
        muteRepo.muteThread(rootEventId)
        notifRepo.purgeThread(rootEventId)
        eventRepo.purgeThread(rootEventId)
    }

    fun updateMutedWords() {
        publishMuteList()
    }

    /** The change already works on this phone. It's published once the published list is known. */
    private fun publishMuteList() {
        val s = getSigner() ?: return
        scope.launch { publishMuteList(s, automatic = false) }
    }

    /** Blocks and unblocks made while the published list wasn't known. */
    suspend fun publishWaitingMutes() {
        val s = getSigner() ?: return
        if (muteRepo.hasUnpublished) publishMuteList(s, automatic = true)
    }

    private suspend fun publishMuteList(s: NostrSigner, automatic: Boolean) {
        ownLists.edit(s, Nip51.KIND_MUTE_LIST, automatic = automatic) {
            // Threads and hashtags ride along: a list restored from relay
            // history may hold mutes this app can't create, and dropping them
            // on rebuild would undo the restore on the next edit.
            val list = muteRepo.current()
            val privateJson = Nip51.buildMuteListContent(list.pubkeys, list.words, list.threads, list.hashtags)
            Draft(tags = emptyList(), content = s.nip44Encrypt(privateJson, s.pubkeyHex)) { muteRepo.published(it, list) }
        }
    }

    fun sendRepost(event: NostrEvent) {
        // TODO: reposts of non-kind-1 events should be kind 16, not kind 6. NIP-18
        // scopes kind 6 to kind-1 text notes and defines kind 16 (generic repost)
        // for everything else, carrying the original's kind in a `k` tag. We already
        // emit that `k` tag (Nip18.buildRepostTags) but always sign as kind 6, so a
        // repost of a kind-1111 comment (or a 30023 article, a kind-20 picture) is
        // technically malformed. Switching kinds changes which clients surface the
        // repost — a behavioral change that wants a survey of other clients first,
        // not a drive-by correctness edit.
        val s = getSigner() ?: return
        scope.launch {
            try {
                val hint = outboxRouter.getRelayHint(event.pubkey, event.id)
                val tags = Nip18.buildRepostTags(event, hint).toMutableList()
                if (interfacePrefs.isClientTagEnabled()) {
                    tags.add(Nip89.clientTag())
                }
                val repostEvent = s.signEvent(kind = 6, content = event.toJson(), tags = tags)
                val msg = ClientMessage.event(repostEvent)
                outboxRouter.publishToInbox(msg, event.pubkey)
                eventRepo.markUserRepost(event.id)
                eventRepo.addEvent(repostEvent)
            } catch (_: Exception) {}
        }
    }

    /** Re-publish an already-signed event to relays so it propagates more widely. */
    fun broadcastEvent(event: NostrEvent) {
        scope.launch {
            try {
                val msg = ClientMessage.event(event)
                // sendToAllRelays covers read + write in a single pass, so send
                // once to avoid delivering the same EVENT to write relays twice.
                // Only if nothing was connected do we reconnect write relays and retry.
                var sent = relayPool.sendToAllRelays(msg)
                if (sent == 0 && relayPool.ensureWriteRelaysConnected() > 0) {
                    sent = relayPool.sendToAllRelays(msg)
                }
                _broadcastResult.tryEmit(sent)
            } catch (_: Exception) {
                _broadcastResult.tryEmit(0)
            }
        }
    }

    fun sendReaction(event: NostrEvent, content: String = "+") {
        toggleReaction(event, content)
    }

    fun toggleReaction(event: NostrEvent, emoji: String) {
        val s = getSigner() ?: return
        val myPubkey = s.pubkeyHex

        // NIP-17 private replies are reacted to with a gift-wrapped kind-7 rumor so
        // the target rumor id never lands on a public relay. v1 is add-only: if the
        // user has already reacted with this emoji we no-op rather than publishing a
        // gift-wrapped NIP-09 deletion (gift-wrapped deletion is a future enhancement).
        if (eventRepo.isPrivate(event.id)) {
            val existingEmoji = eventRepo.getUserReactionEmoji(event.id, myPubkey)
            if (existingEmoji != null) return
            val shortcodeMatch = Nip30.shortcodeRegex.matchEntire(emoji)
            val emojiUrl = if (shortcodeMatch != null) {
                val shortcode = shortcodeMatch.groupValues[1]
                customEmojiRepo.resolvedEmojis.value[shortcode]
            } else null
            scope.launch {
                try {
                    PrivateReactionPublisher.send(
                        signer = s,
                        relayPool = relayPool,
                        dmRepo = dmRepo,
                        relayListRepo = relayListRepo,
                        eventRepo = eventRepo,
                        targetEvent = event,
                        emoji = emoji,
                        emojiUrl = emojiUrl
                    )
                    _reactionSent.tryEmit(Unit)
                    customEmojiRepo.recordEmojiUsage(emoji)
                } catch (_: Exception) {}
            }
            return
        }

        val existingEventId = eventRepo.getUserReactionEventId(event.id, myPubkey, emoji)

        scope.launch {
            try {
                if (existingEventId != null) {
                    val tags = Nip09.buildDeletionTags(existingEventId, 7)
                    val deletionEvent = s.signEvent(kind = 5, content = "", tags = tags)
                    relayPool.sendToWriteRelays(ClientMessage.event(deletionEvent))
                    eventRepo.removeReaction(event.id, myPubkey, emoji)
                } else {
                    val hint = outboxRouter.getRelayHint(event.pubkey, event.id)
                    val shortcodeMatch = Nip30.shortcodeRegex.matchEntire(emoji)
                    var tags: List<List<String>> = if (shortcodeMatch != null) {
                        val shortcode = shortcodeMatch.groupValues[1]
                        val url = customEmojiRepo.resolvedEmojis.value[shortcode]
                        if (url != null) {
                            Nip25.buildReactionTagsWithEmoji(
                                event, CustomEmoji(shortcode, url), hint
                            )
                        } else {
                            Nip25.buildReactionTags(event, hint)
                        }
                    } else {
                        Nip25.buildReactionTags(event, hint)
                    }

                    if (interfacePrefs.isClientTagEnabled()) {
                        tags = tags + listOf(Nip89.clientTag())
                    }

                    val createdAt: Long
                    if (powPrefs.isReactionPowEnabled()) {
                        val pinned = System.currentTimeMillis() / 1000
                        val result = withContext(Dispatchers.Default) {
                            Nip13.mine(
                                pubkeyHex = myPubkey,
                                kind = 7,
                                content = emoji,
                                tags = tags,
                                targetDifficulty = powPrefs.getReactionDifficulty(),
                                createdAt = pinned
                            )
                        }
                        tags = result.tags
                        createdAt = result.createdAt
                    } else {
                        createdAt = System.currentTimeMillis() / 1000
                    }

                    val reactionEvent = s.signEvent(kind = 7, content = emoji, tags = tags, createdAt = createdAt)
                    val msg = ClientMessage.event(reactionEvent)
                    outboxRouter.publishToInbox(msg, event.pubkey)
                    eventRepo.addEvent(reactionEvent)
                    _reactionSent.tryEmit(Unit)
                    customEmojiRepo.recordEmojiUsage(emoji)
                }
            } catch (_: Exception) {}
        }
    }

    fun togglePin(eventId: String) {
        val s = getSigner() ?: return
        val pin = !pinRepo.isPinned(eventId)
        scope.launch {
            ownLists.edit(s, Nip51.KIND_PIN_LIST) {
                val now = pinRepo.getPinnedIds()
                val ids = if (pin) now + eventId else now - eventId
                if (ids == now) return@edit null
                Draft(Nip51.buildPinListTags(ids, relayHints = eventRepo.getRelayHintsForEvents(ids)))
            }
        }
    }

    /**
     * Where to pay [pubkey]. Only from a profile whose signature was checked, so one that isn't
     * here is asked for first: anyone could have written the address in an unchecked one.
     */
    private suspend fun lightningAddress(pubkey: String): Result<String> {
        if (eventRepo.getProfileData(pubkey) == null) {
            metadataFetcher.forceProfileFetch(pubkey)
            withTimeoutOrNull(PROFILE_WAIT_MS) {
                while (eventRepo.getProfileData(pubkey) == null) delay(50)
            }
        }
        val profile = eventRepo.getProfileData(pubkey) ?: return Result.failure(Exception(NO_PROFILE_FOR_ZAP))
        val address = profile.lud16?.takeIf { it.isNotBlank() }
            ?: return Result.failure(ZapRefusedException("This user has no lightning address"))
        return Result.success(address)
    }

    /** [lightningAddress], or null after telling the member why there is none. */
    private suspend fun lightningAddressOrTell(pubkey: String): String? =
        lightningAddress(pubkey).onFailure { _zapError.tryEmit(it.message.orEmpty()) }.getOrNull()

    fun deleteEvent(eventId: String, kind: Int) {
        val s = getSigner() ?: return
        scope.launch {
            try {
                val tags = Nip09.buildDeletionTags(eventId, kind)
                val deletionEvent = s.signEvent(kind = 5, content = "", tags = tags)
                relayPool.sendToWriteRelays(ClientMessage.event(deletionEvent))
                deletedEventsRepo.markDeleted(eventId)
                eventRepo.removeEvent(eventId)
            } catch (_: Exception) {}
        }
    }

    /**
     * Opens a subscription for zap receipts (kind 9735) targeting [eventId].
     * Kept open for 30s to catch the receipt whenever the LNURL provider publishes it.
     * Returns the subscription ID so the caller can close it early on failure.
     */
    fun subscribeZapReceipt(eventId: String): String {
        val subId = "zap-rcpt-${eventId.take(12)}"
        val filter = Filter(kinds = listOf(9735), eTags = listOf(eventId))
        relayPool.sendToReadRelays(ClientMessage.req(subId, filter))
        scope.launch {
            kotlinx.coroutines.delay(30_000)
            relayPool.closeOnAllRelays(subId)
        }
        return subId
    }

    /**
     * @param eventATag For parameterized replaceable events (e.g. kind 30311 live activities),
     *   pass the "a" tag value ("30311:pubkey:dTag"). Per NIP-57 the zap request must use an
     *   "a" tag instead of "e" so the receipt is associated with the addressable event.
     */
    fun sendZap(event: NostrEvent, amountMsats: Long, message: String = "", isAnonymous: Boolean = false, isPrivate: Boolean = false, extraRelayHints: List<String> = emptyList(), recipientOverride: String? = null, eventATag: String? = null) {
        // NIP-17 private reply targets must use DIP-03. The synthetic event's id is the
        // rumor id and its created_at is the rumor timestamp — both feed the existing
        // ephemeral derivation cleanly. Force the flag even if the caller forgot it so a
        // public-zap fallback can never leak the rumor id on public relays.
        @Suppress("NAME_SHADOWING")
        val isPrivate = isPrivate || eventRepo.isPrivate(event.id)
        val recipientPubkey = recipientOverride ?: event.pubkey
        // Reconnect wallet if credentials exist but not connected
        val wallet = getWalletProvider()
        if (wallet.hasConnection() && !wallet.isConnected.value) {
            wallet.connect()
        }
        if (!beginZapOrTell(event.id)) return
        scope.launch {
            zapping(event.id) {
                val lud16 = lightningAddressOrTell(recipientPubkey) ?: return@zapping null
                runZap(event, amountMsats, message, isAnonymous, isPrivate, extraRelayHints, recipientPubkey, lud16, eventATag)
            }?.fold(
                onSuccess = { recordZapSent(event, amountMsats, message, isAnonymous, isPrivate) },
                onFailure = { e -> _zapError.tryEmit(e.message ?: "Zap failed") }
            )
        }
    }

    /**
     * [sendZap] for a caller that owns the zap's result — the invoice card's
     * "Zap instead". Same path, but the outcome is returned here instead of
     * raised on [zapError], so the card can show it inline. A zap that went
     * out is recorded like any other.
     */
    suspend fun sendZapAndReport(event: NostrEvent, amountMsats: Long): Result<Unit> {
        if (!beginZap(event.id)) return Result.failure(Exception(ZAP_ON_ITS_WAY))
        // [zapping] ends what [beginZap] started. In two parts, since only the payment outlives the card.
        val lud16 = zapping(event.id) { lightningAddress(event.pubkey) }.getOrElse { return Result.failure(it) }
        val wallet = getWalletProvider()
        // A race backstop: the card only offers this once a wallet is configured.
        if (!wallet.hasConnection()) {
            return Result.failure(Exception("Wallet not connected"))
        }
        if (!wallet.isConnected.value) {
            wallet.connect()
        }
        // NIP-17 private reply targets stay private — see [sendZap].
        val isPrivate = eventRepo.isPrivate(event.id)
        if (!beginZap(event.id)) return Result.failure(Exception(ZAP_ON_ITS_WAY))
        // On this scope, not the caller's: a zap in flight must outlive the card that asked for it.
        return scope.async {
            zapping(event.id) {
                runZap(event, amountMsats, message = "", isAnonymous = false, isPrivate = isPrivate, extraRelayHints = emptyList(), recipientPubkey = event.pubkey, lud16 = lud16, eventATag = null)
            }.fold(
                onSuccess = {
                    recordZapSent(event, amountMsats, message = "", isAnonymous = false, isPrivate = isPrivate)
                    Result.success(Unit)
                },
                onFailure = { Result.failure(it) }
            )
        }.await()
    }

    /** A zap that went out: counted on the note at once, and announced like any other. */
    private fun recordZapSent(event: NostrEvent, amountMsats: Long, message: String, isAnonymous: Boolean, isPrivate: Boolean) {
        val myPubkey = if (isAnonymous) "" else (getUserPubkey() ?: "")
        eventRepo.addOptimisticZap(event.id, myPubkey, amountMsats / 1000, message, isPrivate)
        _zapSuccess.tryEmit(event.id)
    }

    /**
     * One zap, receipt subscription through wallet payment, inside [zapping]. The subscriptions it
     * opens are closed when the zap fails; a payment that was sent but whose
     * answer was lost reports success so no caller asks for it twice.
     */
    private suspend fun runZap(
        event: NostrEvent,
        amountMsats: Long,
        message: String,
        isAnonymous: Boolean,
        isPrivate: Boolean,
        extraRelayHints: List<String>,
        recipientPubkey: String,
        lud16: String,
        eventATag: String?
    ): Result<Unit> {
        // Open receipt subscription BEFORE paying so we catch the 9735
        // even if the LNURL provider publishes it before NWC confirms
        val receiptSubId = if (eventATag != null) {
            // Addressable event — receipt will have an "a" tag, not "e"
            val subId = "zap-rcpt-${event.id.take(12)}"
            val filter = Filter(kinds = listOf(9735), aTags = listOf(eventATag))
            relayPool.sendToReadRelays(ClientMessage.req(subId, filter))
            scope.launch {
                kotlinx.coroutines.delay(30_000)
                relayPool.closeOnAllRelays(subId)
            }
            subId
        } else {
            subscribeZapReceipt(event.id)
        }
        // For private zaps, also subscribe on our DM relays — that's where
        // the LNURL will publish the receipt (per ZapSender's `relays` tag).
        // Subscriptions over DM relays go through NIP-42 AUTH automatically
        // via the relay's existing auth handshake.
        if (isPrivate && relayPool.hasDmRelays()) {
            val dmFilter = if (eventATag != null) {
                Filter(kinds = listOf(9735), aTags = listOf(eventATag))
            } else {
                Filter(kinds = listOf(9735), eTags = listOf(event.id))
            }
            relayPool.sendToDmRelays(ClientMessage.req("zap-rcpt-dm-${event.id.take(12)}", dmFilter))
        }
        // Also subscribe for receipt on extra relay hints (e.g. live stream chat relays)
        if (extraRelayHints.isNotEmpty()) {
            val hintFilter = if (eventATag != null) {
                Filter(kinds = listOf(9735), aTags = listOf(eventATag))
            } else {
                Filter(kinds = listOf(9735), eTags = listOf(event.id))
            }
            val hintSubId = "zap-rcpt-hint-${event.id.take(12)}"
            for (url in extraRelayHints) {
                relayPool.sendToRelayOrEphemeral(url, ClientMessage.req(hintSubId, hintFilter))
            }
            scope.launch {
                kotlinx.coroutines.delay(30_000)
                relayPool.closeOnAllRelays(hintSubId)
            }
        }
        // For addressable events (e.g. live streams), use "a" tag instead of "e" tag
        // per NIP-57 so the receipt is properly associated with the event.
        val zapExtraTags = if (eventATag != null) listOf(listOf("a", eventATag)) else emptyList()
        val result = zapSender.sendZap(
            recipientLud16 = lud16,
            recipientPubkey = recipientPubkey,
            eventId = if (eventATag != null) null else event.id,
            amountMsats = amountMsats,
            message = message,
            isAnonymous = isAnonymous,
            isPrivate = isPrivate,
            extraTags = zapExtraTags,
            extraRelayHints = extraRelayHints,
            eventCreatedAt = event.created_at
        )
        return result.fold(
            onSuccess = { Result.success(Unit) },
            onFailure = { e ->
                if (isPaymentInFlight(e)) {
                    // Payment was sent but we lost the connection before confirmation.
                    // Treat as success to avoid prompting the user to pay again.
                    Result.success(Unit)
                } else {
                    // Close receipt subscription on failure
                    relayPool.closeOnAllRelays(receiptSubId)
                    if (isPrivate) relayPool.closeOnAllRelays("zap-rcpt-dm-${event.id.take(12)}")
                    Result.failure(e)
                }
            }
        )
    }

    fun sendZapToPubkey(
        pubkey: String,
        amountMsats: Long,
        message: String = "",
        isAnonymous: Boolean = false,
        rumorId: String? = null
    ) {
        val wallet = getWalletProvider()
        if (wallet.hasConnection() && !wallet.isConnected.value) wallet.connect()
        if (!beginZapOrTell(pubkey)) return
        scope.launch {
            zapping(pubkey) {
                val lud16 = lightningAddressOrTell(pubkey) ?: return@zapping null
                zapSender.sendZap(
                    recipientLud16 = lud16,
                    recipientPubkey = pubkey,
                    eventId = rumorId,
                    amountMsats = amountMsats,
                    message = message,
                    isAnonymous = isAnonymous,
                    isPrivate = false
                )
            }?.fold(
                onSuccess = { _zapSuccess.tryEmit(pubkey) },
                onFailure = { e ->
                    if (isPaymentInFlight(e)) {
                        _zapSuccess.tryEmit(pubkey)
                    } else {
                        _zapError.tryEmit(e.message ?: "Zap failed")
                    }
                }
            )
        }
    }

    /**
     * Returns true if the exception indicates the payment request was sent
     * but we lost the wallet response (e.g. connection drop, cancellation).
     * In this case the payment is likely in-flight and we should NOT show
     * an error to avoid prompting the user to pay again.
     */
    private fun isPaymentInFlight(e: Throwable): Boolean {
        // CancellationException means the coroutine/connection was cancelled
        // after the pay request was already dispatched to the wallet.
        if (e is kotlinx.coroutines.CancellationException) return true
        // Wallet-returned errors (INSUFFICIENT_BALANCE, etc.) are plain Exceptions
        // with the error code in the message — those are real failures.
        return false
    }

    fun publishPollVote(pollEventId: String, optionIds: List<String>) {
        val s = getSigner() ?: return
        scope.launch {
            try {
                val tags = Nip88.buildResponseTags(pollEventId, optionIds).toMutableList()
                if (interfacePrefs.isClientTagEnabled()) {
                    tags.add(Nip89.clientTag())
                }
                val event = s.signEvent(kind = Nip88.KIND_POLL_RESPONSE, content = "", tags = tags)
                val msg = ClientMessage.event(event)
                // Send to our write relays
                relayPool.sendToWriteRelays(msg)
                // Also send to the poll's specified relays per NIP-88
                val pollEvent = eventRepo.getEvent(pollEventId)
                if (pollEvent != null) {
                    for (url in Nip88.cappedPollRelays(pollEvent)) {
                        relayPool.sendToRelayOrEphemeral(url, msg)
                    }
                }
                // Optimistically add to eventRepo so UI updates immediately
                eventRepo.addEvent(event)
            } catch (_: Exception) {}
        }
    }

    fun sendZapPollVote(
        pollEvent: NostrEvent,
        optionIndex: Int,
        amountMsats: Long,
        message: String = "",
        isAnonymous: Boolean = false
    ) {
        val wallet = getWalletProvider()
        if (wallet.hasConnection() && !wallet.isConnected.value) {
            wallet.connect()
        }
        if (!beginZapOrTell(pollEvent.id)) return
        scope.launch {
            var receiptSubId = ""
            zapping(pollEvent.id) {
                val lud16 = lightningAddressOrTell(pollEvent.pubkey) ?: return@zapping null
                receiptSubId = subscribeZapReceipt(pollEvent.id)
                val pollOptionTag = listOf("poll_option", optionIndex.toString())
                zapSender.sendZap(
                    recipientLud16 = lud16,
                    recipientPubkey = pollEvent.pubkey,
                    eventId = pollEvent.id,
                    amountMsats = amountMsats,
                    message = message,
                    isAnonymous = isAnonymous,
                    extraTags = listOf(pollOptionTag)
                )
            }?.fold(
                onSuccess = {
                    _zapSuccess.tryEmit(pollEvent.id)
                },
                onFailure = { e ->
                    if (isPaymentInFlight(e)) {
                        _zapSuccess.tryEmit(pollEvent.id)
                    } else {
                        _zapError.tryEmit(e.message ?: "Zap poll vote failed")
                        relayPool.closeOnAllRelays(receiptSubId)
                    }
                }
            )
        }
    }

    private companion object {
        const val FOLLOWS = 3
        const val PROFILE_WAIT_MS = 5_000L
        const val ZAP_ON_ITS_WAY = "This zap is already on its way"
        const val NO_PROFILE_FOR_ZAP =
            "We couldn't load this person's Lightning address, so you can't zap them right now. Check your connection and try again."
    }
}
