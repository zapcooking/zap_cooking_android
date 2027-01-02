package cooking.zap.app.viewmodel

import android.app.Application
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.madebyevan.thumbhash.ThumbHash
import cooking.zap.app.api.ScheduleEventResult
import cooking.zap.app.api.ScheduleFailure
import cooking.zap.app.api.ScheduleRelays
import cooking.zap.app.api.ScheduleSignResult
import cooking.zap.app.media.MediaNotCleanException
import cooking.zap.app.media.uploadErrorText
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.Nip10
import cooking.zap.app.nostr.Nip13
import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.Nip30
import cooking.zap.app.nostr.Nip89
import cooking.zap.app.nostr.Nip18
import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.Nip68
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.Nip69
import cooking.zap.app.nostr.Nip88
import cooking.zap.app.nostr.OnlyFoodCompose
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.nostr.RelayHints
import cooking.zap.app.nostr.toHex
import cooking.zap.app.nostr.toNpub
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.BlossomRepository
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.PrivateReplyPublisher
import cooking.zap.app.repo.holdsPrivately
import cooking.zap.app.repo.MentionCandidate
import cooking.zap.app.repo.MentionSearchRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.repo.RelayListRepository
import cooking.zap.app.repo.WaitingDrafts
import cooking.zap.app.FeatureFlags
import cooking.zap.app.R
import cooking.zap.app.ui.util.GifToMp4Converter
import cooking.zap.app.ui.util.MediaCompressor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val NOSTR_URI_REGEX = Regex("nostr:(npub1[a-z0-9]{58}|nprofile1[a-z0-9]+|note1[a-z0-9]{58}|nevent1[a-z0-9]+)")
// Matches bare bech32 IDs not already preceded by "nostr:" or embedded in a URL
private val BARE_BECH32_REGEX = Regex("(?<!nostr:)(?<![a-z0-9/.:#])((note1|nevent1|npub1|nprofile1|naddr1)[a-z0-9]{10,})")
private val HASHTAG_REGEX = Regex("(?:^|(?<=\\s))#([\\p{L}\\p{M}0-9_]+)")

/** What the member is told about a post that was kept. */
internal fun keptPostText(post: cooking.zap.app.repo.KeptPost): Int = when {
    post.state != cooking.zap.app.repo.KeptPost.State.NOT_CONFIRMED -> R.string.post_kept_not_sent
    post.privateReply -> R.string.private_reply_kept_not_confirmed
    else -> R.string.post_kept_not_confirmed
}

/** Tracks an inserted @mention as a range in the compose text, mapped to its pubkey. */
data class Mention(val start: Int, val end: Int, val pubkey: String)

/**
 * Build the inner event kind and reply tag set persisted inside a NIP-37 draft.
 * Preserves validated `wss://` root/reply relay hints and author pubkeys (for both
 * NIP-22 comments and NIP-10 replies), never leaking private relays.
 */
internal fun buildDraftReplyTags(
    replyTo: NostrEvent,
    replyHint: String = "",
    rootRelayHint: String = "",
    rootAuthorPubkey: String? = null,
    recipeComments: Boolean = FeatureFlags.RECIPE_COMMENTS_ENABLED,
): Pair<Int, List<List<String>>> {
    val commentTags = buildCommentTags(replyTo, replyHint, rootRelayHint, recipeComments)
    if (commentTags != null) return Nip22.KIND_COMMENT to commentTags
    return 1 to Nip10.buildReplyTags(replyTo, replyHint, rootRelayHint, rootAuthorPubkey)
}

/**
 * Tags for a public reply that goes out as a comment (kind 1111): one to a comment, or to a
 * recipe once [recipeComments] is on. Null for every other reply.
 */
internal fun buildCommentTags(
    replyTo: NostrEvent,
    replyHint: String,
    rootRelayHint: String,
    recipeComments: Boolean = FeatureFlags.RECIPE_COMMENTS_ENABLED,
): List<List<String>>? =
    Nip22.buildReplyTags(replyTo, replyHint, rootRelayHint)
        ?: if (recipeComments) Nip22.buildRecipeCommentTags(replyTo, replyHint) else null

/**
 * Whether a [draft] of a comment is saved and sent as one again, now that the post it [answered]
 * is known. A comment on an ordinary article names it as one on a recipe does.
 */
internal fun staysComment(
    draft: Nip37.Draft,
    answered: NostrEvent?,
    recipeComments: Boolean = FeatureFlags.RECIPE_COMMENTS_ENABLED,
): Boolean = draft.kind != Nip22.KIND_COMMENT ||
    (answered != null && buildCommentTags(answered, "", "", recipeComments) != null)

/**
 * Whether a comment with these [tags] ends up under a recipe. [find] looks up the event at an
 * address. Something that isn't on the phone counts as a recipe: that only means waiting for a
 * relay to accept the comment, which is the same either way.
 */
internal fun isUnderRecipe(
    replyTo: NostrEvent,
    tags: List<List<String>>,
    find: (Int, String, String) -> NostrEvent?,
): Boolean {
    if (!Nip22.isComment(replyTo)) return true
    val address = tags.firstOrNull { it[0] == "A" }?.get(1)?.split(":", limit = 3) ?: return false
    if (address.size != 3 || address[0] != RecipeParser.RECIPE_KIND.toString()) return false
    return find(RecipeParser.RECIPE_KIND, address[1], address[2])?.let(RecipeParser::isRecipe) ?: true
}

/**
 * Whether [event] only stands in for the post a saved draft answers. Its author is then what the
 * draft's tags say, which has to be looked up before a private answer goes out. A recipe is named
 * by its author, so that one is known.
 */
internal fun isStandIn(event: NostrEvent): Boolean =
    event.created_at == 0L && event.kind != RecipeParser.RECIPE_KIND

/** The post with this [id], from the phone or else from a relay. Null when nobody has it. */
internal suspend fun findAnswered(
    id: String,
    events: EventRepository?,
    relayPool: RelayPool,
    hint: String = "",
    reader: cooking.zap.app.relay.PostReader = cooking.zap.app.relay.PostReader(relayPool),
): NostrEvent? {
    fun NostrEvent.isIt() = this.id == id && created_at != 0L &&
        NostrEvent.computeId(pubkey, created_at, kind, tags, content) == id
    events?.getEvent(id)?.takeIf { it.isIt() }?.let { return it }
    // No public relay has this one.
    if (events?.isPrivate(id) == true) return null
    val relays = (listOf(hint) + relayPool.getReadRelayUrls()).filter { it.isNotBlank() }.distinctBy { it.trimEnd('/') }
    val filters = listOf(cooking.zap.app.nostr.Filter(ids = listOf(id), limit = 1))
    val sub = "quote-answered-${id.take(12)}"
    val found = kotlinx.coroutines.CompletableDeferred<NostrEvent>()
    return try {
        kotlinx.coroutines.coroutineScope {
            val reading = launch {
                reader.read(sub, relays, filters, retry = true) { if (it.isIt()) found.complete(it) }
            }
            reading.invokeOnCompletion { found.cancel() }
            try {
                found.await().also { reading.cancel() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                ensureActive()
                null
            }
        }
    } finally {
        relayPool.closeOnAllRelays(sub)
    }
}

/**
 * Compute all recipient pubkeys whose NIP-65 read (inbox) relays should receive
 * a published note: the reply target author, the thread root author (NIP-10 or
 * NIP-22), the quoted event author, and any mentioned pubkeys.
 */
internal fun computeInboxPubkeys(
    replyTo: NostrEvent?,
    rootAuthor: String?,
    quoteTo: NostrEvent?,
    mentionedPubkeys: Collection<String>,
): Set<String> = buildSet {
    replyTo?.pubkey?.takeIf { it.isNotBlank() }?.let { add(it) }
    rootAuthor?.takeIf { it.isNotBlank() }?.let { add(it) }
    quoteTo?.pubkey?.takeIf { it.isNotBlank() }?.let { add(it) }
    for (pk in mentionedPubkeys) {
        if (pk.isNotBlank()) add(pk)
    }
}

/**
 * Discard-on-dispose decision for the composer: should emptying the editor and leaving discard
 * the restored draft (clear the fast-path cache + tombstone the relay copy)?
 *
 * True only when the user emptied the exact top-level draft that was restored into this session.
 * Deliberately narrow so it never destroys a draft the user didn't see:
 *  - [isTopLevel] false (a reply/quote composer) → never discard; a blank reply composer may sit
 *    over an unrelated cached top-level draft the user never opened.
 *  - [currentDraftId] null → nothing was restored this session, so there's nothing to discard.
 *  - [currentDraftId] != [restoredDraftId] → the editor isn't showing the auto-restored draft
 *    (e.g. one opened from the Drafts list); leave it alone.
 *
 * [restoredDraftId] is tracked explicitly by restoreLatestDraft for BOTH restore paths. Comparing
 * against the fast-path cache id instead missed relay-restored drafts (the slow path never fills
 * the cache), so emptying one never discarded it and it kept coming back.
 *  - [textIsBlank] false → the user still has content; the non-blank auto-save path owns that.
 *  - [mediaIsEmpty] false → attachments remain; the draft isn't empty just because the prose is.
 */
internal fun shouldDiscardOnDispose(
    isTopLevel: Boolean,
    currentDraftId: String?,
    restoredDraftId: String?,
    textIsBlank: Boolean,
    mediaIsEmpty: Boolean
): Boolean =
    isTopLevel &&
        textIsBlank &&
        mediaIsEmpty &&
        currentDraftId != null &&
        currentDraftId == restoredDraftId

/**
 * Auto-save gate for the composer: should leaving the editor (re)persist the draft?
 *
 * False only when the editor still holds exactly what was last persisted for [currentDraftId]
 * (restored, or already saved this session) — backing out of an untouched restored draft must
 * not republish it or flash "Draft saved". A new draft ([currentDraftId] null) always saves, as
 * does a draft id with no baseline yet.
 *
 * [content] and [lastPersistedContent] are [draftFingerprint]s, not bare text: a draft is its
 * prose AND its attachment slots, so an attachment or alt-text edit with unchanged prose still saves.
 */
internal fun shouldSaveDraft(
    content: String,
    currentDraftId: String?,
    lastPersistedContent: String?
): Boolean =
    currentDraftId == null || content != lastPersistedContent

/** What a settling publish does to the editor. See [publishCompletionAction]. */
internal enum class PublishCompletion {
    /** Same composer session as the publish: reset the editor, as a successful post always has. */
    RESET_EDITOR,
    /** Session moved on, but the editor holds the published draft's coordinate (a reopened
     *  composer restored it): drop the coordinate so a later save mints a fresh id. Text stays. */
    DETACH_DRAFT,
    /** Session moved on to unrelated work: don't touch it. */
    LEAVE_EDITOR
}

/**
 * Editor side of a publish completing. The published draft itself is always tombstoned (by its
 * owned id, whatever session is current); this decides only what happens to the editor now.
 *
 * The composer ViewModel is shared and the undo countdown outlives the screen, so by the time a
 * publish settles the user may have reopened the composer (new session) and be writing something
 * else — that editor, its text and its draft are not the publish's to clear.
 */
internal fun publishCompletionAction(
    sessionMatches: Boolean,
    ownedDraftId: String?,
    currentDraftId: String?
): PublishCompletion = when {
    sessionMatches -> PublishCompletion.RESET_EDITOR
    ownedDraftId != null && currentDraftId == ownedDraftId -> PublishCompletion.DETACH_DRAFT
    else -> PublishCompletion.LEAVE_EDITOR
}

/**
 * Is a publish of this composer's content still in flight? True while the undo countdown runs
 * ([countdownActive] / [pendingPublishQueued]) and while the publish itself is underway
 * ([publishing] — also covers a no-timer publish awaiting relays, and PoW hand-off).
 *
 * The auto-save on leave must not persist or toast a draft then: the post is about to go out,
 * and "Draft saved" for it is a lie. The save is deferred instead, and only happens if the
 * publish doesn't (Undo, or a failure) — see ComposeViewModel.settleDeferredDraftSave.
 */
internal fun isPublishPending(
    publishing: Boolean,
    countdownActive: Boolean,
    pendingPublishQueued: Boolean
): Boolean = publishing || countdownActive || pendingPublishQueued

/**
 * What [shouldSaveDraft] compares: the saved prose plus each attachment slot's URL and alt, in
 * order. Metadata (mime/dim/thumbhash) is left out — it's derived, and a late metadata fill isn't
 * an edit. The private reply switch is in it: turning only that is an edit too.
 */
internal fun draftFingerprint(
    text: String,
    media: List<cooking.zap.app.ui.component.ComposerMedia>,
    privateReply: Boolean = false,
): String = buildString {
    if (privateReply) append('\u0002')
    append(text)
    for (m in media) {
        append('\u0000').append(m.url).append('\u0001').append(m.alt.orEmpty())
    }
}

/** Per-event outcome for the slow-path draft restore. See [draftRestoreVerdict]. */
internal sealed class DraftRestoreVerdict {
    /** An older copy of a coordinate we've already seen a newer version of — ignore. */
    object SkipStale : DraftRestoreVerdict()
    /** The deletion registry tombstones this coordinate as of a time >= this copy — deleted. */
    object RegistryDeleted : DraftRestoreVerdict()
    /** Empty replacement = a NIP-37 deletion of this coordinate. */
    object Tombstone : DraftRestoreVerdict()
    /** Decrypts fine but can't be continued as a fresh top-level note (blank / reply / quote). */
    object SkipUnrestorable : DraftRestoreVerdict()
    /** A restorable draft and the newest good copy of its coordinate so far. */
    object Candidate : DraftRestoreVerdict()
}

/**
 * Pre-decrypt gate: the verdict when it's determinable WITHOUT decrypting — an older copy
 * ([SkipStale]) or a coordinate the deletion registry already tombstones as of a time at or
 * after this copy ([RegistryDeleted]). Returns null when a decrypt is actually needed.
 *
 * Split out from [draftRestoreVerdict] so the collect loop can short-circuit before the signer
 * call: on RemoteSigner every nip44Decrypt is an Amber IPC round trip, and paying it for a coord
 * we can already rule out is both slow and a spurious background signer prompt.
 */
internal fun draftRestoreSkipsBeforeDecrypt(
    wrapperCreatedAt: Long,
    newestSeenForCoord: Long?,
    registryDeletionTime: Long?
): DraftRestoreVerdict? = when {
    newestSeenForCoord != null && wrapperCreatedAt < newestSeenForCoord -> DraftRestoreVerdict.SkipStale
    registryDeletionTime != null && wrapperCreatedAt <= registryDeletionTime -> DraftRestoreVerdict.RegistryDeleted
    else -> null
}

/**
 * Full per-event verdict for slow-path restore. [wrapperCreatedAt] MUST be the wrapper (kind
 * 31234) event's created_at — the clock NIP-09 deletion and replaceable "newest wins" both key
 * on — not [Nip37.Draft.createdAt] (the inner draft's timestamp, which can differ). The pre-decrypt
 * cases ([draftRestoreSkipsBeforeDecrypt]) still apply; past those, an empty decrypt is a
 * [Tombstone], a blank/reply/quote draft is [SkipUnrestorable], and anything else is a [Candidate].
 */
internal fun draftRestoreVerdict(
    wrapperCreatedAt: Long,
    newestSeenForCoord: Long?,
    registryDeletionTime: Long?,
    decryptedBlank: Boolean,
    contentBlank: Boolean,
    isReplyOrQuote: Boolean
): DraftRestoreVerdict {
    draftRestoreSkipsBeforeDecrypt(wrapperCreatedAt, newestSeenForCoord, registryDeletionTime)?.let { return it }
    if (decryptedBlank) return DraftRestoreVerdict.Tombstone
    if (contentBlank || isReplyOrQuote) return DraftRestoreVerdict.SkipUnrestorable
    return DraftRestoreVerdict.Candidate
}

/**
 * Fast-path (local cache) drop gate: drop the cached draft and fall through to the slow path when
 * the deletion registry has ANY tombstone for the cached coordinate.
 *
 * Accepted risk — the fast path is deliberately timestamp-blind: it doesn't know the cached
 * draft's created_at, so it can't distinguish "deleted and still deleted" from "deleted elsewhere,
 * then re-edited on THIS device to a newer created_at." In the rare cross-device-delete +
 * continued-same-coord-editing case it drops the instant cache and degrades to a slow-path
 * restore, which DOES compare created_at against the deletion time and correctly revives the newer
 * edit (ts > deletionTime). We accept that one slower relay round trip rather than make the fast
 * path timestamp-aware (which would need the cached copy's created_at persisted and reasoned about
 * here). Our own deletes tombstone permanently and saveDraft mints a fresh draftId after a delete,
 * so a cached coord is never legitimately revived under the same id from local actions.
 */
internal fun restoreFastPathShouldDrop(cachedId: String?, registryDeletionTime: Long?): Boolean =
    cachedId != null && registryDeletionTime != null

/**
 * Restore gate: is [dTag] the draft of a publish that's still pending? Never auto-restore it —
 * both restore paths skip it. A composer reopened mid-countdown would otherwise show the post
 * that's about to go out; once the publish settled, that text would stay in the editor and be
 * re-saved under a fresh id, bringing the published post back as a draft.
 *
 * Skip, don't drop: the fast path leaves the cache alone (Undo keeps the draft, and the next
 * open restores it normally). A fresh post that was never saved owns no draft (null) and skips
 * nothing.
 */
internal fun restoreSkipsPendingPublishDraft(dTag: String?, pendingPublishDraftId: String?): Boolean =
    dTag != null && dTag == pendingPublishDraftId

private fun restoreMentionsFromState(state: SavedStateHandle): List<Mention> {
    val raw = state.get<Array<String>>("draft_mentions") ?: return emptyList()
    return parseMentions(raw.asList())
}

private fun parseMentions(raw: List<String>): List<Mention> {
    return raw.mapNotNull { entry ->
        val parts = entry.split(',', limit = 3)
        if (parts.size != 3) return@mapNotNull null
        val start = parts[0].toIntOrNull() ?: return@mapNotNull null
        val end = parts[1].toIntOrNull() ?: return@mapNotNull null
        Mention(start, end, parts[2])
    }
}

class ComposeViewModel internal constructor(
    app: Application,
    private val savedStateHandle: SavedStateHandle,
    private val keyRepo: KeyRepository,
    val blossomRepo: BlossomRepository,
    keptStore: cooking.zap.app.repo.UnsentGroceryStore,
    confirmMs: Long = 10_000,
    /** The app's texts. */
    private val words: (Int, String?) -> String,
) : AndroidViewModel(app) {
    private fun words(id: Int): String = words(id, null)

    constructor(app: Application, savedStateHandle: SavedStateHandle) : this(app, savedStateHandle, KeyRepository(app))

    private constructor(app: Application, savedStateHandle: SavedStateHandle, keyRepo: KeyRepository) : this(
        app, savedStateHandle, keyRepo, BlossomRepository(app, keyRepo.getPubkeyHex()),
        cooking.zap.app.repo.EncryptedUnsentGroceryStore(app, "wisp_kept_posts"),
        words = { id, detail -> if (detail == null) app.getString(id) else app.getString(id, detail) },
    )

    private val interfacePrefs = InterfacePreferences(app)

    /** Published posts that no relay is known to have yet. */
    val keptPosts = cooking.zap.app.repo.KeptPosts(keptStore, viewModelScope, confirmMs).also {
        it.onConfirmed = { owner, post, sentNow -> viewModelScope.launch { postConfirmed(owner, post, sentNow) } }
    }

    // Local, instant last-draft cache so a fresh composer can restore immediately without a
    // relay round-trip (which is too slow/racy right after saving). Survives clear() and cold
    // starts; keyed by author pubkey so accounts don't cross-restore each other's drafts.
    private val lastDraftCache = cooking.zap.app.repo.LastDraftCache(app)

    /** Every draft, encrypted, until a relay has it. */
    private val waitingDrafts = WaitingDrafts(app, keyRepo)

    // Emits when a draft is saved so the UI can drop an orange "Draft saved" pill (iOS parity).
    private val _draftSaved = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val draftSaved: SharedFlow<Unit> = _draftSaved

    fun reloadBlossomRepo() {
        blossomRepo.reload(keyRepo.getPubkeyHex())
    }

    /** What the text answers or quotes. Restored with the text, see [AnsweredPost]. */
    internal val answered = AnsweredPost(savedStateHandle)

    private val _content = MutableStateFlow(
        TextFieldValue(savedStateHandle.get<String>("draft_content") ?: "")
    )
    val content: StateFlow<TextFieldValue> = _content

    private val _publishing = MutableStateFlow(false)
    val publishing: StateFlow<Boolean> = _publishing

    /** Id of the most recently published reply. The thread screen consumes this on
     *  return to scroll to the new reply, since chronological sibling ordering can
     *  place it far below the fold. Not set for PoW-mined or private replies. */
    private var lastPublishedReplyId: String? = null

    /** Outlives the composer, so opening the saved draft and trying again finds it too. */
    private var unsentComment: UnsentComment? = null

    // Set only by tests.
    internal var recipeComments = FeatureFlags.RECIPE_COMMENTS_ENABLED
    internal var recipeCommentTimeoutMs = RECIPE_COMMENT_TIMEOUT_MS
    internal var recipeCommentNotSent = { words(R.string.recipe_comment_not_sent) }

    fun consumeLastPublishedReplyId(): String? {
        val id = lastPublishedReplyId
        lastPublishedReplyId = null
        return id
    }

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _uploadProgress = MutableStateFlow<String?>(null)
    val uploadProgress: StateFlow<String?> = _uploadProgress

    private val _uploadedUrls = MutableStateFlow<List<String>>(emptyList())
    val uploadedUrls: StateFlow<List<String>> = _uploadedUrls

    private val _countdownSeconds = MutableStateFlow<Int?>(null)
    val countdownSeconds: StateFlow<Int?> = _countdownSeconds

    private val _countdownTotalSeconds = MutableStateFlow<Int>(10)
    val countdownTotalSeconds: StateFlow<Int> = _countdownTotalSeconds

    private val _countdownStartedAt = MutableStateFlow<Long?>(null)
    val countdownStartedAt: StateFlow<Long?> = _countdownStartedAt

    private val _mentionQuery = MutableStateFlow<String?>(null)
    val mentionQuery: StateFlow<String?> = _mentionQuery

    private val _mentionCandidates = MutableStateFlow<List<MentionCandidate>>(emptyList())
    val mentionCandidates: StateFlow<List<MentionCandidate>> = _mentionCandidates

    private val _mentions = MutableStateFlow<List<Mention>>(restoreMentionsFromState(savedStateHandle))
    val mentions: StateFlow<List<Mention>> = _mentions

    private val _hashtags = MutableStateFlow<List<String>>(emptyList())
    val hashtags: StateFlow<List<String>> = _hashtags

    /** The food-tag suggestion row shows when the
     *  composer was opened from Fresh (parity with iOS's
     *  `suggestedHashtags`). The note text stays the single source of truth
     *  for which tags are selected. */
    private val _foodTagSuggestions = MutableStateFlow(false)
    val foodTagSuggestions: StateFlow<Boolean> = _foodTagSuggestions

    fun setFoodTagSuggestions(enabled: Boolean) {
        _foodTagSuggestions.value = enabled
    }

    /** Selected → remove every `#tag` token from the body. Unselected →
     *  append it, unless the note is already at the tag limit (no-op;
     *  the pill is disabled in the row, this is the guard behind it). Goes
     *  through [setContent] so the derived hashtags and `t` tags
     *  re-derive. Returns false only for that no-op. */
    fun toggleFoodTag(tag: String): Boolean {
        val text = _content.value.text
        if (isFoodTagSelected(tag)) {
            // Each tag taken out is its own edit: a mention between two of them stays a mention.
            val removals = OnlyFoodCompose.removals(tag, content = text)
            val next = OnlyFoodCompose.removing(tag, content = text)
            setContent(TextFieldValue(next, TextRange(next.length)), removals.map { Edit(it.first, it.last + 1, 0) })
        } else {
            if (foodTagsAtCap) return false
            val next = OnlyFoodCompose.appending(tag, content = text)
            updateContent(TextFieldValue(next, TextRange(next.length)))
        }
        return true
    }

    fun isFoodTagSelected(tag: String): Boolean =
        _hashtags.value.any { it.equals(tag, ignoreCase = true) }

    /** The count Fresh makes of this body's tags. */
    val foodTagCount: Int
        get() = OnlyFoodCompose.tagCount(_content.value.text, _hashtags.value)

    val foodTagsAtCap: Boolean
        get() = OnlyFoodCompose.atCap(_content.value.text, _hashtags.value)

    val foodTagsOverCap: Boolean
        get() = OnlyFoodCompose.overCap(_content.value.text, _hashtags.value)

    private val _explicit = MutableStateFlow(false)
    val explicit: StateFlow<Boolean> = _explicit

    fun toggleExplicit() {
        _explicit.value = !_explicit.value
    }

    private val _privateReply = MutableStateFlow(answered.isPrivate)
    val privateReply: StateFlow<Boolean> = _privateReply

    // Locked = the user is replying to a private reply, so the new reply must also be private
    // (sending publicly would attach an e-tag to the rumor id on public relays, leaking metadata).
    private val _privateReplyLocked = MutableStateFlow(answered.privateAnswerTo(answered.replyTo) != null)
    val privateReplyLocked: StateFlow<Boolean> = _privateReplyLocked

    fun togglePrivateReply() {
        if (_privateReplyLocked.value) return
        // A private reply cannot be scheduled: turning it on clears a set schedule.
        applyScheduleOptions(scheduleOptions().withPrivateReply(!_privateReply.value))
    }

    /**
     * True, and says so, when the post that the text answers or quotes didn't come back with it.
     * Called when the composer opens as well: leaving it doesn't save the text then.
     */
    fun refusesWithoutPost(replyTo: NostrEvent?, quoteTo: NostrEvent?): Boolean {
        if (!answered.isMissing(replyTo, quoteTo)) return false
        _error.value = words(R.string.error_answered_post_missing)
        return true
    }

    private fun setPrivateReply(on: Boolean) {
        _privateReply.value = on
        answered.isPrivate = on
    }

    /**
     * What a draft of an answer to [post] has to say, or null when [post] is public. Asked while the
     * phone still has [post]. What an opened draft said stays, also when the phone never had it.
     */
    private fun privateAnswerTo(post: NostrEvent, me: String): Nip37.PrivateAnswer? =
        answered.privateAnswerTo(post) ?: if (eventRepo.holdsPrivately(post)) {
            Nip37.PrivateAnswer(PrivateReplyPublisher.recipientOf(post, me, eventRepo))
        } else {
            null
        }

    /** Called by ComposeScreen when the screen mounts with [replyTo]; auto-enables
     *  + locks the private toggle if [replyTo] is itself a private reply we received. */
    fun configureForReply(replyTo: NostrEvent?) {
        // A restored post keeps its own setting.
        val isReplyingToPrivate = replyTo != null &&
            (keptPrivateLock || answered.privateAnswerTo(replyTo) != null || eventRepo.holdsPrivately(replyTo))
        _privateReplyLocked.value = isReplyingToPrivate
        if (isReplyingToPrivate) applyScheduleOptions(scheduleOptions().withPrivateReply(true))
    }

    private val _powEnabled = MutableStateFlow(false)
    val powEnabled: StateFlow<Boolean> = _powEnabled

    fun initPowState(enabled: Boolean) {
        applyScheduleOptions(scheduleOptions().initPow(enabled))
    }

    fun togglePow(powPrefs: cooking.zap.app.repo.PowPreferences) {
        // No-op while a schedule is on: mining and scheduling do not mix.
        val before = scheduleOptions()
        val after = before.togglePow()
        if (after == before) return
        applyScheduleOptions(after)
        powPrefs.setNotePowEnabled(after.powEnabled)
    }

    /** The user's PoW choice from before a schedule was turned on; restored when it is cleared. */
    private var powBeforeSchedule: Boolean? = null

    /** The mutually constraining options as one value; rules live in [ScheduleOptions]. */
    private fun scheduleOptions() = ScheduleOptions(
        scheduleEnabled = _scheduleEnabled.value,
        scheduleTimestamp = _scheduleTimestamp.value,
        powEnabled = _powEnabled.value,
        powBeforeSchedule = powBeforeSchedule,
        privateReply = _privateReply.value,
    )

    private fun applyScheduleOptions(options: ScheduleOptions) {
        _scheduleEnabled.value = options.scheduleEnabled
        _scheduleTimestamp.value = options.scheduleTimestamp
        _powEnabled.value = options.powEnabled
        powBeforeSchedule = options.powBeforeSchedule
        setPrivateReply(options.privateReply)
    }

    private val _galleryMode = MutableStateFlow(false)
    val galleryMode: StateFlow<Boolean> = _galleryMode

    /** Tracks whether the current gallery upload contains a video (to prevent mixing). */
    private val _galleryHasVideo = MutableStateFlow(false)

    /** Tracks uploaded media metadata for imeta tags and gallery orientation detection.
     *  Keyed by URL so a slot's metadata follows it through a reorder for free.
     *  Null mime only occurs for restored attachments whose draft/cache copy
     *  predates the metadata (treated as unknown, never as non-image). */
    private val _uploadedMediaMeta = mutableMapOf<String, UploadedMediaMeta>()

    private data class UploadedMediaMeta(
        val mimeType: String?,
        val dimensions: Pair<Int, Int>? = null,
        val thumbhash: String? = null
    )

    /** Image description (NIP-92 imeta `alt`) per uploaded image URL
     *  (alt-text handoff §3). Blank/absent means undescribed — no `alt`
     *  slot is emitted for that image. */
    private val _altTexts = MutableStateFlow<Map<String, String>>(emptyMap())
    val altTexts: StateFlow<Map<String, String>> = _altTexts

    private val _altGeneration = MutableStateFlow<cooking.zap.app.ui.component.AltTextGeneration?>(null)
    val altGeneration: StateFlow<cooking.zap.app.ui.component.AltTextGeneration?> = _altGeneration

    private val zapCookingApi = cooking.zap.app.api.ZapCookingApi()

    /**
     * Set (or clear, when blank-after-trim) the alt text for [url]. The
     * trimmed, [ALT_TEXT_MAX_CHARS]-capped value is what gets stored and
     * later emitted.
     */
    fun setAltText(url: String, rawAlt: String) {
        val sanitized = cooking.zap.app.ui.component.sanitizeAltText(rawAlt)
        _altTexts.value = if (sanitized == null) _altTexts.value - url else _altTexts.value + (url to sanitized)
        persistUploadsToState()
    }

    /**
     * "Generate with AI (Cook+)" (alt-text handoff §4): fetch the uploaded
     * image, downscale, and ask Cheffy to describe it. The result lands in
     * [altGeneration] for the editor to place in its editable field — never
     * published sight-unseen.
     */
    fun generateAltText(url: String, signer: NostrSigner?) {
        if (signer == null) return
        if (_altGeneration.value?.running == true) return
        _altGeneration.value = cooking.zap.app.ui.component.AltTextGeneration(url, running = true)
        viewModelScope.launch {
            val base64 = cooking.zap.app.cheffy.AltTextImagePrep.fetchAsBase64(url)
            val result = if (base64 == null) {
                cooking.zap.app.api.AltTextResult.ImageUnreadable
            } else {
                zapCookingApi.requestAltText(base64, signer)
            }
            _altGeneration.value = cooking.zap.app.ui.component.AltTextGeneration(url, running = false, result = result)
        }
    }

    /** The editor acknowledges the delivered generation result. */
    fun consumeAltGeneration() {
        _altGeneration.value = null
    }

    private val _mediaMetaVersion = MutableStateFlow(0)

    /**
     * The draft's attachment slots, in publish order. The editor text never
     * contains an attachment URL; this ordered list is the only ordering that
     * exists, and [composeNoteContent] bridges the two at publish/preview time.
     * The version counter covers late metadata fills (a pasted-link fetch that
     * finishes after the URL was already slotted).
     */
    val composerMedia: StateFlow<List<cooking.zap.app.ui.component.ComposerMedia>> =
        combine(_uploadedUrls, _altTexts, _mediaMetaVersion) { _, _, _ -> mediaSnapshot() }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Bare URLs alone on their line in the editor — offered, never
     * auto-converted, as attachment slots. Duplicates surface too (each
     * attach consumes one pasted occurrence); a URL inside a sentence is
     * authored prose and gets no offer. Attached URLs vanish from here
     * because their pasted line is removed from the text, not by filtering.
     */
    val attachableUrlCandidates: StateFlow<List<String>> =
        _content.map { content ->
            cooking.zap.app.ui.component.bareUrlLines(content.text)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Synchronous slot list for publish/save: those paths must read the exact
     * state produced by the upload/reorder that preceded them, not a
     * dispatcher-lagged copy of the flow above.
     */
    private fun mediaSnapshot(): List<cooking.zap.app.ui.component.ComposerMedia> =
        _uploadedUrls.value.map { url ->
            val meta = _uploadedMediaMeta[url]
            cooking.zap.app.ui.component.ComposerMedia(
                url = url,
                alt = _altTexts.value[url],
                isVideo = meta?.mimeType?.startsWith("video/") == true,
                mimeType = meta?.mimeType,
                dimensions = meta?.dimensions?.let { "${it.first}x${it.second}" },
                thumbhash = meta?.thumbhash
            )
        }

    /**
     * Reorder an attachment slot (thumbnail steppers): remove/insert splice
     * against the one authoritative array. Alt and metadata are keyed by URL,
     * not index, so they follow the moved image for free — and an alt editor
     * open during the splice is unaffected (the dialog writes by URL too).
     */
    fun moveMedia(from: Int, to: Int) {
        _uploadedUrls.value =
            cooking.zap.app.ui.component.moveItem(_uploadedUrls.value, from, to)
        persistUploadsToState()
    }

    /**
     * Convert a pasted bare URL into an attachment slot: the pasted
     * occurrence leaves the editor text, and the URL joins the ordered
     * slots. The same URL may occupy more than one slot — pasting a link
     * twice puts it in the note twice, exactly as the text era did; imeta
     * is deduped per URL at publish. Metadata is fetched in the background
     * (shared across duplicate slots); the slot publishes fine without it.
     */
    fun attachUrl(url: String) {
        // Only ever converts a pasted occurrence that is still in the text.
        // The offers flow updates a frame behind a fast double-tap; without
        // this guard the second tap would add a slot with nothing to consume.
        if (cooking.zap.app.ui.component.bareUrlOccurrenceRange(_content.value.text, url) == null) return
        // Record the slot before touching the text so composerMedia observers
        // never see a slot without its (placeholder) metadata entry.
        _uploadedMediaMeta[url] = _uploadedMediaMeta[url] ?: UploadedMediaMeta(mimeType = null)
        _uploadedUrls.value = _uploadedUrls.value + url
        persistUploadsToState()

        // Remove the pasted occurrence, shifting/dropping tracked mention
        // ranges exactly like a user edit of the same region would.
        val value = _content.value
        val oldText = value.text
        val newText = cooking.zap.app.ui.component.removeBareUrlOccurrence(oldText, url)
        if (newText != oldText) {
            var removalStart = 0
            while (removalStart < newText.length && newText[removalStart] == oldText[removalStart]) removalStart++
            val removedLen = oldText.length - newText.length
            _mentions.value = _mentions.value.mapNotNull { m ->
                when {
                    m.start >= removalStart + removedLen ->
                        m.copy(start = m.start - removedLen, end = m.end - removedLen)
                    m.end <= removalStart -> m
                    else -> null // range intersects the removed text — drop
                }
            }
            saveMentionsToState()
            val newSel = TextRange(
                minOf(value.selection.start, newText.length),
                minOf(value.selection.end, newText.length)
            )
            _content.value = TextFieldValue(newText, newSel)
            savedStateHandle["draft_content"] = newText
        }

        viewModelScope.launch { fetchRemoteMediaMeta(url) }
    }

    /**
     * Best-effort metadata for a pasted-link slot: fetch the bytes (capped —
     * a chunked or lying Content-Length must never stream unbounded), derive
     * mime/dimensions/thumbhash with the same helpers the upload pipeline
     * uses. A failure leaves the slot with unknown metadata — the URL still
     * publishes; only imeta richness and the alt chip are lost.
     */
    private suspend fun fetchRemoteMediaMeta(url: String) {
        val meta = try {
            withContext(Dispatchers.IO) {
                val client = cooking.zap.app.relay.HttpClientFactory.createHttpClient(readTimeoutSeconds = 20)
                val request = okhttp3.Request.Builder().url(url).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val body = response.body ?: return@use null
                    val headerMime = body.contentType()?.let { "${it.type}/${it.subtype}" }
                    // Read at most MAX+1 bytes ourselves: contentLength() is
                    // absent for chunked responses and untrustworthy anyway.
                    var overflow = false
                    val bytes = body.byteStream().use { input ->
                        val buffer = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(64 * 1024)
                        while (!overflow) {
                            val read = input.read(chunk)
                            if (read < 0) break
                            buffer.write(chunk, 0, read)
                            if (buffer.size() > MAX_REMOTE_META_BYTES) overflow = true
                        }
                        buffer.toByteArray()
                    }
                    if (overflow) {
                        return@use headerMime?.let { UploadedMediaMeta(mimeType = it) }
                    }
                    val mime = headerMime ?: mimeFromMediaUrl(url)
                    val dims = extractDimensionsFromBytes(bytes, mime)
                    val thumb = if (mime.startsWith("image/")) createThumbhash(bytes) else null
                    UploadedMediaMeta(mimeType = mime, dimensions = dims, thumbhash = thumb)
                }
            }
        } catch (_: Exception) {
            null
        }
        if (meta != null && url in _uploadedUrls.value) {
            _uploadedMediaMeta[url] = meta
            _mediaMetaVersion.value += 1
            persistUploadsToState()
        }
    }

    /**
     * Mirror the attachment slots into SavedStateHandle so process death
     * doesn't drop them — with URLs out of the editor text, `draft_content`
     * alone no longer carries them.
     */
    private fun persistUploadsToState() {
        // The FULL slots — mime, dimensions, thumbhash included, via the
        // same codec the last-draft cache uses. URLs+alt alone lost the
        // metadata on process death: restored gallery videos mis-flagged,
        // the alt chip hid behind unknown mime, and published imeta lost
        // its dim/m slots.
        savedStateHandle["draft_media"] =
            cooking.zap.app.ui.component.encodeMediaForCache(mediaSnapshot())
    }

    init {
        cooking.zap.app.ui.component.decodeMediaFromCache(
            savedStateHandle.get<String>("draft_media")
        ).takeIf { it.isNotEmpty() }?.let { media ->
            applyRestoredMedia(media)
        }
    }

    companion object {
        const val MAX_GALLERY_IMAGES = 21

        /** Upper bound for pasted-link metadata downloads (larger files keep
         *  just their Content-Type; the URL publishes either way). */
        const val MAX_REMOTE_META_BYTES = 32L * 1024 * 1024
    }

    fun toggleGalleryMode() {
        _galleryMode.value = !_galleryMode.value
        if (_galleryMode.value) _pollEnabled.value = false
    }

    private val _pollEnabled = MutableStateFlow(false)
    val pollEnabled: StateFlow<Boolean> = _pollEnabled

    private val _pollOptions = MutableStateFlow(listOf("", ""))
    val pollOptions: StateFlow<List<String>> = _pollOptions

    private val _pollType = MutableStateFlow(Nip88.PollType.SINGLECHOICE)
    val pollType: StateFlow<Nip88.PollType> = _pollType

    private val _isZapPoll = MutableStateFlow(false)
    val isZapPoll: StateFlow<Boolean> = _isZapPoll

    private val _zapPollMinSats = MutableStateFlow<Long?>(null)
    val zapPollMinSats: StateFlow<Long?> = _zapPollMinSats

    private val _zapPollMaxSats = MutableStateFlow<Long?>(null)
    val zapPollMaxSats: StateFlow<Long?> = _zapPollMaxSats

    private val _zapPollConsensus = MutableStateFlow<Int?>(null)
    val zapPollConsensus: StateFlow<Int?> = _zapPollConsensus

    private val _scheduleEnabled = MutableStateFlow(false)
    val scheduleEnabled: StateFlow<Boolean> = _scheduleEnabled

    private val _scheduleTimestamp = MutableStateFlow<Long?>(null)
    val scheduleTimestamp: StateFlow<Long?> = _scheduleTimestamp

    /** Turns the schedule on or off. Turning it on is refused while private reply is on; PoW is parked while it is on. */
    fun toggleSchedule() {
        applyScheduleOptions(scheduleOptions().toggleSchedule())
    }

    fun setScheduleTimestamp(epochSeconds: Long) {
        applyScheduleOptions(scheduleOptions().withTimestamp(epochSeconds))
    }

    fun togglePoll() {
        _pollEnabled.value = !_pollEnabled.value
        if (_pollEnabled.value) _galleryMode.value = false
    }

    fun updatePollOption(index: Int, text: String) {
        val options = _pollOptions.value.toMutableList()
        if (index in options.indices) {
            options[index] = text
            _pollOptions.value = options
        }
    }

    fun addPollOption() {
        if (_pollOptions.value.size < 10) {
            _pollOptions.value = _pollOptions.value + ""
        }
    }

    fun removePollOption(index: Int) {
        if (_pollOptions.value.size > 2 && index in _pollOptions.value.indices) {
            _pollOptions.value = _pollOptions.value.toMutableList().apply { removeAt(index) }
        }
    }

    fun togglePollType() {
        _pollType.value = if (_pollType.value == Nip88.PollType.SINGLECHOICE)
            Nip88.PollType.MULTIPLECHOICE else Nip88.PollType.SINGLECHOICE
    }

    fun toggleZapPoll() {
        _isZapPoll.value = !_isZapPoll.value
        if (_isZapPoll.value) {
            _pollType.value = Nip88.PollType.SINGLECHOICE
        }
    }

    fun setZapPollMinSats(value: Long?) { _zapPollMinSats.value = value }
    fun setZapPollMaxSats(value: Long?) { _zapPollMaxSats.value = value }
    fun setZapPollConsensus(value: Int?) { _zapPollConsensus.value = value?.coerceIn(0, 100) }

    private var mentionStartIndex: Int = -1
    private var countdownJob: Job? = null
    private var pendingPublish: (() -> Unit)? = null
    private var pendingOwner: PublishOwner? = null

    /**
     * Editor-session token. Bumped by everything that starts a new editor session — [clear]
     * (every fresh/reply/quote composer entry point) and the Drafts-list [loadDraft] — never by
     * restoreLatestDraft's internals. A publish captures it, so on completion it can tell whether
     * the editor is still the one that queued it.
     */
    private var composeSession = 0L

    /** Who a publish belongs to, captured when it's queued — never re-read at completion. */
    private class PublishOwner(
        val draftId: String?,
        val session: Long,
        val pubkey: String,
        val keptId: String,
        /** The editor held a kept post, which this try took the place of. */
        val wasKept: Boolean,
        val progress: cooking.zap.app.repo.PostProgress,
    ) {
        /** The post was turned down before anything was signed or sent, and the composer says why. */
        var refused = false
    }

    /**
     * Everything publishNote builds the event from besides the text, snapshotted when the post is
     * queued. Reading the live fields at completion let a reopened composer's clear() rewrite a
     * pending post: a private reply went out public, a gallery post lost its media, a scheduled
     * post published immediately, a poll became a plain note, the content warning was dropped.
     */
    private class PublishInputs(
        val explicit: Boolean,
        val privateReply: Boolean,
        /** What the opened draft said about the private post it answers. */
        val privateAnswer: Nip37.PrivateAnswer?,
        val hashtags: List<String>,
        val galleryMode: Boolean,
        val uploadedUrls: List<String>,
        val mediaMeta: Map<String, UploadedMediaMeta>,
        val altTexts: Map<String, String>,
        val pollEnabled: Boolean,
        val pollOptions: List<String>,
        val pollType: Nip88.PollType,
        val isZapPoll: Boolean,
        val zapPollMinSats: Long?,
        val zapPollMaxSats: Long?,
        val zapPollConsensus: Int?,
        val scheduleEnabled: Boolean,
        val scheduleTimestamp: Long?,
        val powEnabled: Boolean
    )

    private fun snapshotPublishInputs(replyTo: NostrEvent?) = PublishInputs(
        explicit = _explicit.value,
        privateReply = _privateReply.value || answered.privateAnswerTo(replyTo) != null,
        privateAnswer = answered.privateAnswerTo(replyTo),
        hashtags = _hashtags.value,
        galleryMode = _galleryMode.value,
        uploadedUrls = _uploadedUrls.value,
        mediaMeta = _uploadedMediaMeta.toMap(),
        altTexts = _altTexts.value,
        pollEnabled = _pollEnabled.value,
        pollOptions = _pollOptions.value,
        pollType = _pollType.value,
        isZapPoll = _isZapPoll.value,
        zapPollMinSats = _zapPollMinSats.value,
        zapPollMaxSats = _zapPollMaxSats.value,
        zapPollConsensus = _zapPollConsensus.value,
        scheduleEnabled = _scheduleEnabled.value,
        scheduleTimestamp = _scheduleTimestamp.value,
        powEnabled = _powEnabled.value
    )

    /** The pending publish's owned draft id, while one is pending; see
     *  [restoreSkipsPendingPublishDraft]. Cleared when the publish settles. Volatile: the slow
     *  restore path reads it from Dispatchers.Default. */
    @Volatile
    private var pendingPublishDraftId: String? = null

    /** The pending publish settled: it went out ([published]), or it didn't (Undo, failure). */
    private fun publishSettled(published: Boolean) {
        pendingPublishDraftId = null
        settleDeferredDraftSave(published)
    }

    /**
     * A draft save that arrived while a publish was pending (the user backed out during the undo
     * countdown / an in-flight publish). Snapshotted at that moment — the editor may be cleared
     * by a reopened composer before the publish settles — and persisted only if the publish
     * doesn't happen. Deliberately survives [clear]: every composer entry point calls clear(),
     * and a reopened composer still shows the countdown's Undo.
     */
    private class DeferredDraftSave(
        val relayPool: RelayPool,
        val replyTo: NostrEvent?,
        val quoteTo: NostrEvent?,
        val signer: NostrSigner,
        val text: String,
        val media: List<cooking.zap.app.ui.component.ComposerMedia>,
        val privateReply: Boolean,
        val privateAnswer: Nip37.PrivateAnswer?,
        val fingerprint: String,
        val draftId: String?,
        /** [composeSession] when deferred — identifies the editor the snapshot came from. */
        val session: Long,
        val outboxRouter: OutboxRouter? = null,
    )

    private var deferredDraftSave: DeferredDraftSave? = null

    private fun publishPending(): Boolean = isPublishPending(
        publishing = _publishing.value,
        countdownActive = countdownJob?.isActive == true,
        pendingPublishQueued = pendingPublish != null
    )

    /**
     * The pending publish settled. [published] true → the post went out; drop the deferred save
     * (publishing tombstones the draft). False (Undo, no relays, exception) → persist the
     * deferred snapshot, so text the user backed out of isn't lost. Its "Draft saved" is honest.
     */
    private fun settleDeferredDraftSave(published: Boolean) {
        val d = deferredDraftSave ?: return
        deferredDraftSave = null
        if (published) return
        val signer = d.signer
        val reusable = reusableDraftId(d.draftId, signer)
        // Same session = the very editor the snapshot was taken from, untouched since (a save is
        // only deferred from the composer's onDispose, and dispose doesn't start a session).
        // Identity, not content: a new session that happens to hold equal text is still new.
        val sameSession = d.session == composeSession
        // A new session may hold an older copy of the same coordinate (opened from the Drafts
        // list mid-countdown). Never write the snapshot over a different editor's coordinate —
        // give it its own id then.
        val draftId = if (!sameSession && reusable != null && reusable == currentDraftId) {
            Nip37.newDraftId()
        } else {
            reusable ?: Nip37.newDraftId()
        }
        if (sameSession) {
            // Nothing cleared the editor: it's the same draft, now persisted.
            currentDraftId = draftId
            lastPersistedContent = d.fingerprint
        }
        persistDraft(draftId, d.text, d.media, d.privateReply, d.privateAnswer, d.replyTo, d.quoteTo, d.signer, d.relayPool, d.outboxRouter)
    }

    private var restoredReplyRelayHint: String = ""
    private var restoredRootRelayHint: String = ""
    private var restoredRootAuthorPubkey: String? = null

    private data class ResolvedReplyHints(
        val replyHint: String,
        val rootHint: String,
        val rootAuthor: String?,
    )

    private fun resolveReplyHints(
        replyTo: NostrEvent,
        outboxRouter: OutboxRouter?,
    ): ResolvedReplyHints {
        val replyHint = outboxRouter?.getRelayHint(replyTo.pubkey, replyTo.id)
            ?.takeIf { it.isNotEmpty() }
            ?: RelayHints.sanitize(restoredReplyRelayHint)

        if (Nip22.isComment(replyTo)) {
            val rootAuthor = Nip10.getRootAuthor(replyTo)
                ?: Nip22.rootEventId(replyTo)?.let { eventRepo?.getEvent(it)?.pubkey }
                ?: restoredRootAuthorPubkey
            val rootHint = when (val rootRef = Nip22.eventRoot(replyTo)) {
                is Nip22.EventRootRef.ById -> {
                    outboxRouter?.getRelayHint(rootAuthor.orEmpty(), rootRef.id)
                        ?.takeIf { it.isNotEmpty() }
                        ?: RelayHints.sanitize(restoredRootRelayHint)
                }
                is Nip22.EventRootRef.Addressable -> {
                    outboxRouter?.getRelayHint(rootRef.pubkey)
                        ?.takeIf { it.isNotEmpty() }
                        ?: RelayHints.sanitize(restoredRootRelayHint)
                }
                null -> ""
            }
            return ResolvedReplyHints(replyHint, rootHint, rootAuthor)
        }

        val rootId = Nip10.getRootId(replyTo)?.takeIf { it != replyTo.id }
        val rootAuthor = if (rootId != null) {
            Nip10.getRootAuthor(replyTo)
                ?: eventRepo?.getEvent(rootId)?.pubkey
                ?: restoredRootAuthorPubkey
        } else {
            null
        }
        val rootHint = if (rootId != null) {
            outboxRouter?.getRelayHint(rootAuthor.orEmpty(), rootId)
                ?.takeIf { it.isNotEmpty() }
                ?: RelayHints.sanitize(restoredRootRelayHint)
        } else {
            ""
        }
        return ResolvedReplyHints(replyHint, rootHint, rootAuthor)
    }

    private var mentionSearchRepo: MentionSearchRepository? = null
    private var eventRepo: EventRepository? = null
    private var dmRepo: DmRepository? = null
    private var relayListRepo: RelayListRepository? = null
    private var initialized = false

    var currentDraftId: String? = null
        private set(value) {
            field = value
            syncRestoredDraft()
        }

    private val _restoredDraft = MutableStateFlow(false)

    /** True while the editor shows the draft restoreLatestDraft auto-loaded — drives the
     *  "Continuing your last draft · Discard" row. */
    val restoredDraft: StateFlow<Boolean> = _restoredDraft

    private fun syncRestoredDraft() {
        _restoredDraft.value = editorKeptId != null || restoredDraftId != null && currentDraftId == restoredDraftId
    }

    fun init(
        profileRepo: ProfileRepository,
        contactRepo: ContactRepository,
        relayPool: RelayPool,
        eventRepo: EventRepository? = null,
        eventPersistence: cooking.zap.app.db.EventPersistence? = null,
        dmRepo: DmRepository? = null,
        relayListRepo: RelayListRepository? = null
    ) {
        if (initialized) return
        initialized = true
        this.eventRepo = eventRepo
        this.dmRepo = dmRepo
        this.relayListRepo = relayListRepo
        mentionSearchRepo = MentionSearchRepository(profileRepo, contactRepo, relayPool, keyRepo).also {
            it.eventPersistence = eventPersistence
        }
        // Forward candidates from search repo
        viewModelScope.launch {
            mentionSearchRepo!!.candidates.collect { _mentionCandidates.value = it }
        }
        // From the start, so an answer that comes at once, or late, isn't missed.
        viewModelScope.launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            relayPool.publishResults.collect { if (it.accepted) keptPosts.confirmed(it.eventId) }
        }
        // The member's profile shows the post: a relay has it, though its answer was lost.
        viewModelScope.launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            relayPool.relayEvents.collect { keptPosts.confirmed(it.event.id) }
        }
    }

    fun uploadMedia(uris: List<Uri>, contentResolver: ContentResolver, signer: NostrSigner? = null) {
        _error.value = null // An earlier refusal isn't about these.
        viewModelScope.launch {
            val total = uris.size
            for ((index, uri) in uris.withIndex()) {
                // Gallery mode limits: 1 video max, 21 images max, no mixing
                if (_galleryMode.value) {
                    val mime = contentResolver.getType(uri) ?: ""
                    // GIFs are transcoded to MP4 during upload, so treat them as video for gallery constraints.
                    val isVideo = mime.startsWith("video/") || mime == "image/gif"
                    val currentUrls = _uploadedUrls.value
                    if (isVideo && currentUrls.isNotEmpty()) {
                        _error.value = "Video gallery posts can only contain one video"
                        break
                    }
                    if (isVideo && total > 1) {
                        _error.value = "Video gallery posts can only contain one video"
                        break
                    }
                    if (!isVideo && _galleryHasVideo.value) {
                        _error.value = "Cannot mix images and videos in a gallery post"
                        break
                    }
                    if (!isVideo && currentUrls.size >= MAX_GALLERY_IMAGES) {
                        _error.value = "Gallery posts can contain up to $MAX_GALLERY_IMAGES images"
                        break
                    }
                }
                try {
                    _uploadProgress.value = if (total > 1) "Uploading ${index + 1}/$total..." else "Uploading..."
                    val (rawBytes, rawMime, rawExt) = readFileFromUri(contentResolver, uri)
                    processAndUploadBytes(rawBytes, rawMime, rawExt, signer)
                } catch (e: MediaNotCleanException) {
                    // Keep going: the others can still be uploaded.
                    _error.value = uploadErrorText(getApplication(), e)
                } catch (e: Exception) {
                    _error.value = uploadErrorText(getApplication(), e)
                    break
                }
            }
            _uploadProgress.value = null
        }
    }

    /**
     * Attach a picked GIF (a gifs.nostr.build result) by URL — the GIF's
     * media host is the publisher, so nothing is downloaded, transcoded, or
     * re-uploaded (frontend PR #827 / Sidecar parity; the old Giphy pipeline
     * fetched and re-hosted every pick). The GIF's own title seeds the slot's
     * alt text and its API-reported dimensions seed `dim`; both flow into the
     * NIP-92 imeta at publish through the shared slot machinery keyed by URL.
     */
    fun attachGif(url: String, width: Double, height: Double, title: String) {
        val sanitized = cooking.zap.app.ui.component.sanitizeAltText(title)
        if (sanitized != null) {
            _altTexts.value = _altTexts.value + (url to sanitized)
        }
        _uploadedMediaMeta[url] = UploadedMediaMeta(
            mimeType = mimeFromMediaUrl(url),
            dimensions = if (width > 0 && height > 0) width.toInt() to height.toInt() else null
        )
        _uploadedUrls.value = _uploadedUrls.value + url
        persistUploadsToState()
    }

    private fun mimeFromMediaUrl(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        return when (path.substringAfterLast('.', "").lowercase()) {
            "webp" -> "image/webp"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "mp4" -> "video/mp4"
            else -> "image/gif"
        }
    }

    /** Shared tail of the upload pipeline: transcode/compress, upload to Blossom,
     * and append the URL as an attachment slot (never into the editor text). */
    private suspend fun processAndUploadBytes(
        rawBytes: ByteArray,
        rawMime: String,
        rawExt: String,
        signer: NostrSigner?
    ) {
        // Transcode/compress/hash are CPU-heavy — keep them off viewModelScope's Main dispatcher.
        val (media, dims, thumbhash) = withContext(Dispatchers.Default) {
            val processed = when {
                rawMime == "image/gif" -> GifToMp4Converter.convert(rawBytes, getApplication())
                rawMime.startsWith("image/") -> MediaCompressor.compressForContent(rawBytes, rawMime).asTriple()
                else -> Triple(rawBytes, rawMime, rawExt)
            }
            val (pBytes, pMime, _) = processed
            // Re-extract dimensions from post-pipeline bytes so dim tags match what's uploaded.
            Triple(
                processed,
                extractDimensionsFromBytes(pBytes, pMime),
                if (pMime.startsWith("image/")) createThumbhash(pBytes) else null
            )
        }
        val (bytes, mime, ext) = media
        val url = blossomRepo.uploadMedia(bytes, mime, ext, signer)
        // Record meta BEFORE emitting the URL so composerMedia observers never
        // see a slot without its metadata.
        _uploadedMediaMeta[url] = UploadedMediaMeta(
            mimeType = mime,
            dimensions = dims,
            thumbhash = thumbhash
        )
        _uploadedUrls.value = _uploadedUrls.value + url
        persistUploadsToState()
        if (_galleryMode.value && mime.startsWith("video/")) {
            _galleryHasVideo.value = true
        }
        // The URL lives in the media slots, never in the editor text — an
        // upload finishing mid-sentence can't land inside the thought being
        // typed. composeNoteContent() appends it at publish.
    }

    /**
     * True when [url] is an uploaded image (alt text applies — GIFs that
     * transcode to video are excluded). Reads the upload metadata map;
     * recomposition is driven by the accompanying uploadedUrls changes.
     */
    fun isImageUpload(url: String): Boolean =
        _uploadedMediaMeta[url]?.mimeType?.startsWith("image/") == true

    fun removeMediaUrl(url: String) {
        // One slot at a time — duplicate slots of the same URL each need
        // their own remove. Meta and alt are shared per URL and live as long
        // as any occurrence remains.
        _uploadedUrls.value = _uploadedUrls.value.toMutableList().apply { remove(url) }
        if (url !in _uploadedUrls.value) {
            _uploadedMediaMeta.remove(url)
            _altTexts.value = _altTexts.value - url
            // Reset video flag if all media removed
            if (_uploadedUrls.value.isEmpty()) _galleryHasVideo.value = false
        }
        persistUploadsToState()
    }

    fun updateContent(value: TextFieldValue) {
        val (editStart, oldEnd, newEnd) = diffRange(_content.value.text, value.text)
        setContent(value, if (editStart < 0) emptyList() else listOf(Edit(editStart, oldEnd, newEnd - editStart)))
    }

    /** One change to the text: [start] until [end] of the old text became [newLength] characters. */
    private class Edit(val start: Int, val end: Int, val newLength: Int)

    /** [value] is the current text after [edits], which don't overlap each other. */
    private fun setContent(value: TextFieldValue, edits: List<Edit>) {
        // Shift/drop tracked mention ranges.
        if (edits.isNotEmpty()) {
            _mentions.value = _mentions.value.mapNotNull { m ->
                // An edit overlaps the mention range — user is breaking it; drop
                if (edits.any { it.end > m.start && it.start < m.end }) return@mapNotNull null
                val delta = edits.filter { it.end <= m.start }.sumOf { it.newLength - (it.end - it.start) }
                m.copy(start = m.start + delta, end = m.end + delta)
            }
            saveMentionsToState()
        }

        // Auto-prefix bare bech32 IDs with nostr:
        val prefixed = prefixBareBech32(value)
        _content.value = prefixed
        savedStateHandle["draft_content"] = prefixed.text
        detectMentionQuery(prefixed)
        detectHashtags(prefixed.text)
    }

    /** Returns (editStart, oldEnd, newEnd) for the minimal edit between [old] and [new].
     *  editStart is the first differing index; oldEnd/newEnd are the exclusive ends of the
     *  changed regions in [old] and [new] respectively. Returns (-1,-1,-1) if strings are equal. */
    private fun diffRange(old: String, new: String): Triple<Int, Int, Int> {
        if (old == new) return Triple(-1, -1, -1)
        val maxPrefix = minOf(old.length, new.length)
        var prefix = 0
        while (prefix < maxPrefix && old[prefix] == new[prefix]) prefix++
        var suffix = 0
        val maxSuffix = minOf(old.length - prefix, new.length - prefix)
        while (suffix < maxSuffix && old[old.length - 1 - suffix] == new[new.length - 1 - suffix]) suffix++
        return Triple(prefix, old.length - suffix, new.length - suffix)
    }

    private fun prefixBareBech32(value: TextFieldValue): TextFieldValue {
        val text = value.text
        val match = BARE_BECH32_REGEX.find(text) ?: return value
        // Validate it's actually a decodable bech32 before prefixing
        val bare = match.groupValues[1]
        val valid = try {
            Nip19.decodeNostrUri("nostr:$bare") != null
        } catch (_: Exception) { false }
        if (!valid) return value

        val newText = text.substring(0, match.range.first) + "nostr:" + text.substring(match.range.first)
        val cursorShift = if (value.selection.start > match.range.first) 6 else 0
        return TextFieldValue(newText, TextRange(value.selection.start + cursorShift))
    }

    private fun detectMentionQuery(value: TextFieldValue) {
        val text = value.text
        val cursor = value.selection.start

        if (cursor == 0 || text.isEmpty()) {
            clearMentionState()
            return
        }

        // Walk backwards from cursor to find @ trigger
        var atIndex = -1
        for (i in (cursor - 1) downTo 0) {
            val c = text[i]
            if (c == '@') {
                // Valid trigger: at start of text or preceded by whitespace/newline
                if (i == 0 || text[i - 1].isWhitespace()) {
                    atIndex = i
                }
                break
            }
            if (c.isWhitespace()) break
        }

        if (atIndex == -1) {
            clearMentionState()
            return
        }

        mentionStartIndex = atIndex
        val query = text.substring(atIndex + 1, cursor)
        _mentionQuery.value = query
        mentionSearchRepo?.search(query, viewModelScope)
    }

    private fun detectHashtags(text: String) {
        _hashtags.value = HASHTAG_REGEX.findAll(text)
            .map { it.groupValues[1].lowercase() }
            .distinct()
            .toList()
    }

    private fun clearMentionState() {
        _mentionQuery.value = null
        mentionStartIndex = -1
        mentionSearchRepo?.clear()
    }

    fun selectMention(candidate: MentionCandidate) {
        val value = _content.value
        val text = value.text
        val cursor = value.selection.start

        if (mentionStartIndex < 0 || mentionStartIndex > text.length) {
            clearMentionState()
            return
        }

        val displayName = sanitizeMentionDisplay(candidate)
        val insert = "@$displayName"
        val before = text.substring(0, mentionStartIndex)
        val after = if (cursor < text.length) text.substring(cursor) else ""
        val newText = before + insert + after
        val newCursor = before.length + insert.length

        // The replaced range is [mentionStartIndex, cursor); new content has length `insert.length` there.
        val replacedLen = cursor - mentionStartIndex
        val lenDelta = insert.length - replacedLen
        val shifted = _mentions.value.mapNotNull { m ->
            when {
                m.end <= mentionStartIndex -> m
                m.start >= cursor -> m.copy(start = m.start + lenDelta, end = m.end + lenDelta)
                else -> null // range overlaps replaced @query — drop (shouldn't normally happen)
            }
        }
        val newMention = Mention(before.length, before.length + insert.length, candidate.profile.pubkey)
        _mentions.value = shifted + newMention
        saveMentionsToState()

        _content.value = TextFieldValue(newText, TextRange(newCursor))
        savedStateHandle["draft_content"] = newText
        clearMentionState()
    }

    private fun sanitizeMentionDisplay(candidate: MentionCandidate): String {
        val raw = candidate.profile.displayName?.takeIf { it.isNotBlank() }
            ?: candidate.profile.name?.takeIf { it.isNotBlank() }
            ?: return candidate.profile.pubkey.toNpub().let { "${it.take(12)}...${it.takeLast(4)}" }
        // Strip whitespace and leading @ so the mention remains a single token and mention detection
        // can't re-trigger on a name that itself contains spaces.
        return raw.trim().removePrefix("@").replace(Regex("\\s+"), "_")
    }


    fun publish(
        relayPool: RelayPool,
        replyTo: NostrEvent? = null,
        quoteTo: NostrEvent? = null,
        onSuccess: () -> Unit = {},
        outboxRouter: OutboxRouter? = null,
        signer: NostrSigner? = null,
        onNotePublished: (() -> Unit)? = null,
        powManager: PowManager? = null,
        powPrefs: cooking.zap.app.repo.PowPreferences? = null,
        resolvedEmojis: Map<String, String> = emptyMap()
    ) {
        val rawText = _content.value.text
        val (materialized, _) = materializeMentions(rawText, _mentions.value)
        val prose = materialized.trim()
        val media = mediaSnapshot()
        // Non-gallery wire content is prose + the attachment slots' URLs, joined
        // by composeNoteContent — the same function Preview renders, so the
        // review window previews the note that will go out. Gallery keeps its
        // caption-only content (media rides in the kind's tags).
        val text = if (_galleryMode.value) prose else
            cooking.zap.app.ui.component.composeNoteContent(prose, media)

        // Media-only notes publish as bare URLs; an empty editor with no
        // attachments is still an error.
        if (prose.isBlank() && media.isEmpty() && !_galleryMode.value) {
            _error.value = words(R.string.error_post_empty)
            return
        }
        if (_galleryMode.value && _uploadedUrls.value.isEmpty()) {
            _error.value = "Gallery post requires at least one uploaded image or video"
            return
        }
        if (refusesWithoutPost(replyTo, quoteTo)) return

        val s = signer
        if (s == null) {
            _error.value = words(R.string.error_not_logged_in)
            return
        }

        if (_scheduleEnabled.value) {
            val ts = _scheduleTimestamp.value
            if (ts == null) {
                _error.value = words(R.string.error_schedule_date_required)
                return
            }
            // The lead-time check itself runs where the event is signed
            // (ZapCookingApi.signForSchedule), not here.
            if (privateReplyBlockedBySchedule(_privateReply.value, true, ts)) {
                _error.value = words(R.string.schedule_error_private_reply)
                return
            }
        }

        val interfacePrefs = InterfacePreferences(getApplication())
        val isReply = replyTo != null
        val useTimer = interfacePrefs.isPostUndoTimerEnabled() && (!isReply || interfacePrefs.isPostUndoTimerForReplies())
        val timerSeconds = interfacePrefs.getPostUndoTimerSeconds()

        // Ownership is fixed NOW: the draft and editor session this post came from. The countdown
        // outlives the screen, so completion must not read currentDraftId/session afresh.
        // From here until a relay has it, the text is also on the phone.
        val kept = snapshotKept(replyTo, quoteTo)
        val owner = PublishOwner(
            draftId = currentDraftId, session = composeSession,
            pubkey = s.pubkeyHex, keptId = kept.id, wasKept = editorKeptId != null,
            progress = keptPosts.keep(s.pubkeyHex, kept, replaces = editorKeptId),
        )
        editorKeptId = null
        val inputs = snapshotPublishInputs(replyTo)
        pendingPublishDraftId = owner.draftId

        _publishing.value = true
        // A scheduled post skips the undo countdown; see [useUndoCountdown].
        if (!useUndoCountdown(useTimer, timerSeconds, scheduled = _scheduleEnabled.value)) {
            launchPublish(owner, inputs, text, s, relayPool, replyTo, quoteTo, outboxRouter, onSuccess, onNotePublished, powManager, powPrefs, resolvedEmojis)
            return
        }
        startCountdown(owner, inputs, text, s, relayPool, replyTo, quoteTo, outboxRouter, onSuccess, onNotePublished, powManager, powPrefs, resolvedEmojis, timerSeconds)
    }

    private fun launchPublish(
        owner: PublishOwner,
        inputs: PublishInputs,
        content: String,
        signer: NostrSigner,
        relayPool: RelayPool,
        replyTo: NostrEvent?,
        quoteTo: NostrEvent?,
        outboxRouter: OutboxRouter?,
        onSuccess: () -> Unit,
        onNotePublished: (() -> Unit)?,
        powManager: PowManager?,
        powPrefs: cooking.zap.app.repo.PowPreferences?,
        resolvedEmojis: Map<String, String>
    ) {
        viewModelScope.launch {
            try {
                owner.progress.kept()
                val sentCount = publishNote(owner, inputs, content, signer, relayPool, replyTo, quoteTo, outboxRouter, powManager, powPrefs, resolvedEmojis)
                if (sentCount == 0) {
                    postNotPublished(owner)
                    return@launch
                }
                publishSettled(published = true)
                onNotePublished?.invoke()
                // onSuccess navigates (the composer pops itself). Only the session that queued
                // the post may do that — after a back-out the callback's screen is gone, and the
                // pop would close whatever is on top now (or, on a root tab, empty the back stack).
                if (owner.session == composeSession) onSuccess()
            } catch (e: Exception) {
                _error.value = words(R.string.error_publish_failed, e.message ?: "Unknown error")
                _publishing.value = false
                postNotPublished(owner)
            }
        }
    }

    private fun startCountdown(
        owner: PublishOwner,
        inputs: PublishInputs,
        content: String,
        signer: NostrSigner,
        relayPool: RelayPool,
        replyTo: NostrEvent?,
        quoteTo: NostrEvent?,
        outboxRouter: OutboxRouter?,
        onSuccess: () -> Unit,
        onNotePublished: (() -> Unit)? = null,
        powManager: PowManager? = null,
        powPrefs: cooking.zap.app.repo.PowPreferences? = null,
        resolvedEmojis: Map<String, String> = emptyMap(),
        seconds: Int = 10
    ) {
        countdownJob?.cancel()
        // A post still counting down is given up for this one.
        pendingOwner?.progress?.notSent()
        pendingOwner = owner
        pendingPublish = {
            pendingOwner = null
            launchPublish(owner, inputs, content, signer, relayPool, replyTo, quoteTo, outboxRouter, onSuccess, onNotePublished, powManager, powPrefs, resolvedEmojis)
        }
        _countdownSeconds.value = seconds
        _countdownTotalSeconds.value = seconds
        _countdownStartedAt.value = System.currentTimeMillis()
        countdownJob = viewModelScope.launch {
            for (i in (seconds - 1) downTo 1) {
                delay(1000)
                _countdownSeconds.value = i
            }
            delay(1000)
            _countdownSeconds.value = null
            _countdownStartedAt.value = null
            pendingPublish?.invoke()
            pendingPublish = null
        }
    }

    fun cancelPublish() {
        countdownJob?.cancel()
        countdownJob = null
        pendingPublish = null
        _countdownSeconds.value = null
        _countdownStartedAt.value = null
        _publishing.value = false
        // Undo can be tapped after the composer that queued the post was disposed: every entry
        // point clears the editor, but a reopened composer still shows the countdown's Undo. If
        // the user backed out mid-countdown, their text lives only in the deferred save — keep it.
        // A post that was kept before stays kept instead.
        pendingOwner?.let {
            if (it.wasKept) deferredDraftSave = null
            handBack(it)
        }
        pendingOwner = null
        publishSettled(published = false)
    }

    fun publishNow() {
        countdownJob?.cancel()
        countdownJob = null
        _countdownSeconds.value = null
        _countdownStartedAt.value = null
        pendingPublish?.invoke()
        pendingPublish = null
    }

    /** Publishes a note and stores the event ID. Returns the number of relays sent to (0 = failure, -1 = handed to PowManager). */
    private suspend fun publishNote(
        owner: PublishOwner,
        inputs: PublishInputs,
        content: String,
        signer: NostrSigner,
        relayPool: RelayPool,
        replyTo: NostrEvent?,
        quoteTo: NostrEvent? = null,
        outboxRouter: OutboxRouter? = null,
        powManager: PowManager? = null,
        powPrefs: cooking.zap.app.repo.PowPreferences? = null,
        resolvedEmojis: Map<String, String> = emptyMap()
    ): Int {
        if (quoteTo != null && eventRepo.holdsPrivately(quoteTo)) {
            _error.value = words(R.string.error_private_reply_quoted)
            _publishing.value = false
            owner.refused = true
            return 0
        }
        // Decided here as well as in [configureForReply]: an answer to a private reply is private.
        val answersPrivately = replyTo != null && (inputs.privateReply || eventRepo.holdsPrivately(replyTo))
        val tags = mutableListOf<List<String>>()
        if (inputs.explicit) {
            tags.add(listOf("content-warning", ""))
        }
        // NIP-22: a reply to a kind-1111 comment must itself be kind 1111,
        // carrying the parent's root scope (E/A/I + K + P) forward verbatim —
        // NIP-22 forbids answering a comment with a kind-1. So is a reply to a
        // recipe, which is where the website looks for it (#291). Every other reply —
        // the default — stays kind 1 with NIP-10 tags, for maximum cross-client
        // visibility; buildReplyTags refuses (returns null) on an unscoped
        // comment parent, which falls back to kind 1 too.
        //
        // Private replies branch out before the kind decision: the gift-wrapped
        // rumor is kind 1 by construction (PrivateReplyPublisher hardcodes it
        // and the recipient's client renders it as one), so it keeps NIP-10
        // tags — NIP-22 E/K/e/k/p tags on a kind-1 rumor would contradict the
        // rumor's own kind.
        var replyingToComment = false
        var resolvedReplyRootAuthor: String? = null
        if (replyTo != null) {
            val hints = resolveReplyHints(replyTo, outboxRouter)
            resolvedReplyRootAuthor = hints.rootAuthor
            if (answersPrivately) {
                tags.addAll(Nip10.buildReplyTags(replyTo, hints.replyHint, hints.rootHint, hints.rootAuthor))
            } else {
                val commentTags = buildCommentTags(replyTo, hints.replyHint, hints.rootHint, recipeComments)
                if (commentTags != null) {
                    tags.addAll(commentTags)
                    replyingToComment = true
                } else {
                    tags.addAll(Nip10.buildReplyTags(replyTo, hints.replyHint, hints.rootHint, hints.rootAuthor))
                }
            }
        }

        val (mentionedPubkeys, _) = extractNostrRefs(content)
        val existingPubkeys = tags.filter { it.size >= 2 && it[0] == "p" }.map { it[1] }.toSet()
        for (pubkey in mentionedPubkeys) {
            if (pubkey !in existingPubkeys) {
                val mentionHint = outboxRouter?.getRelayHint(pubkey) ?: ""
                tags.add(if (mentionHint.isNotEmpty()) listOf("p", pubkey, mentionHint) else listOf("p", pubkey))
            }
        }

        // NIP-17 private reply: gift-wrap to the recipient's DM relays instead of publishing
        // publicly. The compose UI hides the toggle in gallery/poll/schedule/quote modes, so we
        // branch before those tag-building paths and emit just the reply + mentions + hashtags
        // + emojis inside the encrypted rumor.
        if (replyTo != null && answersPrivately) {
            // Backstop: a private reply is sent immediately by construction, so one that
            // still carries a schedule is refused outright, however that state was reached.
            if (privateReplyBlockedBySchedule(true, inputs.scheduleEnabled, inputs.scheduleTimestamp)) {
                _error.value = words(R.string.schedule_error_private_reply)
                _publishing.value = false
                owner.refused = true
                return 0
            }
            // For an answer to a private post its draft says who gets it. No relay is asked for that post.
            val fromDraft = inputs.privateAnswer
            if (fromDraft == null && !knowsAuthor(owner, replyTo, relayPool)) {
                _publishing.value = false
                owner.refused = true
                return 0
            }
            val recipient = if (fromDraft != null) fromDraft.recipient
                else PrivateReplyPublisher.recipientOf(replyTo, signer.pubkeyHex, eventRepo)
            if (recipient == null) {
                _error.value = words(R.string.error_private_reply_recipient)
                _publishing.value = false
                owner.refused = true
                return 0
            }
            for (hashtag in inputs.hashtags) tags.add(listOf("t", hashtag))
            tags.addAll(Nip30.buildEmojiTagsForContent(content, resolvedEmojis))
            if (interfacePrefs.isClientTagEnabled()) tags.add(Nip89.clientTag())
            return publishPrivateReply(owner, inputs, content, replyTo, recipient, tags, signer, relayPool, powPrefs)
        }

        val finalContent = if (quoteTo != null) {
            val quoteHint = outboxRouter?.getRelayHint(quoteTo.pubkey, quoteTo.id) ?: ""
            val existingPTags = tags.filter { it.size >= 2 && it[0] == "p" }.map { it[1] }.toSet()
            for (quoteTag in Nip18.buildQuoteTags(quoteTo, quoteHint)) {
                if (quoteTag.size >= 2 && quoteTag[0] == "p" && quoteTag[1] in existingPTags) continue
                tags.add(quoteTag)
            }
            val relayHints = if (quoteHint.isNotEmpty()) listOf(quoteHint) else emptyList()
            Nip18.appendNoteUri(content, quoteTo.id, relayHints, quoteTo.pubkey)
        } else {
            content
        }

        for (hashtag in inputs.hashtags) {
            tags.add(listOf("t", hashtag))
        }

        // Build poll tags if poll is enabled
        val eventKind: Int
        if (inputs.galleryMode) {
            val urls = inputs.uploadedUrls
            if (urls.isEmpty()) {
                _error.value = "Gallery post requires at least one uploaded image or video"
                _publishing.value = false
                owner.refused = true
                return 0
            }
            // Detect if media is video or image based on URL extension
            val videoExts = setOf("mp4", "webm", "mov", "avi", "mkv", "m4v")
            val isVideo = urls.any { url ->
                val ext = url.substringAfterLast('.').lowercase().substringBefore('?')
                ext in videoExts
            }
            if (isVideo) {
                val videoUrl = urls.first()
                val meta = inputs.mediaMeta[videoUrl]
                val dims = meta?.dimensions
                val dimStr = dims?.let { "${it.first}x${it.second}" }
                val isVertical = dims != null && dims.second > dims.first
                val videoMeta = listOf(Nip71.VideoMeta(url = videoUrl, mimeType = meta?.mimeType, dim = dimStr))
                tags.addAll(Nip71.buildVideoTags(title = null, media = videoMeta, hashtags = inputs.hashtags))
                eventKind = if (isVertical) Nip71.KIND_VIDEO_VERTICAL else Nip71.KIND_VIDEO_HORIZONTAL
            } else {
                val altTexts = inputs.altTexts
                // One imeta per URL — duplicate slots (same link attached
                // twice) publish the URL twice in content but a single tag.
                val imetaEntries = urls.map { url ->
                    val meta = inputs.mediaMeta[url]
                    val dimStr = meta?.dimensions?.let { "${it.first}x${it.second}" }
                    Nip68.ImetaEntry(
                        url = url,
                        mimeType = meta?.mimeType,
                        thumbhash = meta?.thumbhash,
                        dim = dimStr,
                        alt = altTexts[url]
                    )
                }.distinctBy { it.url }
                tags.addAll(Nip68.buildPictureTags(title = null, media = imetaEntries, hashtags = inputs.hashtags))
                eventKind = Nip68.KIND_PICTURE
            }
        } else if (inputs.pollEnabled) {
            val nonBlankOptions = inputs.pollOptions
                .filter { it.isNotBlank() }
            if (nonBlankOptions.size < 2) {
                _error.value = words(R.string.error_poll_options)
                _publishing.value = false
                owner.refused = true
                return 0
            }
            val pollRelays = relayPool.getWriteRelayUrls()
            if (inputs.isZapPoll) {
                val zapPollOptions = nonBlankOptions.mapIndexed { i, label ->
                    Nip69.ZapPollOption(i, label.trim())
                }
                tags.addAll(Nip69.buildZapPollTags(
                    options = zapPollOptions,
                    valueMinimum = inputs.zapPollMinSats,
                    valueMaximum = inputs.zapPollMaxSats,
                    consensusThreshold = inputs.zapPollConsensus,
                    relayUrls = pollRelays
                ))
                eventKind = Nip69.KIND_ZAP_POLL
            } else {
                val nip88Options = nonBlankOptions.mapIndexed { i, label ->
                    Nip88.PollOption(i.toString(), label.trim())
                }
                tags.addAll(Nip88.buildPollTags(nip88Options, inputs.pollType, relayUrls = pollRelays))
                eventKind = Nip88.KIND_POLL
            }
        } else {
            eventKind = if (replyingToComment) Nip22.KIND_COMMENT else 1
        }

        if (!inputs.galleryMode) {
            val altTexts = inputs.altTexts
            // Unknown mime (an attachment restored from a draft/cache copy that
            // predates its metadata) is included with null slots rather than
            // dropped — the alt would otherwise silently vanish at publish.
            val imageEntries = inputs.uploadedUrls.mapNotNull { url ->
                val meta = inputs.mediaMeta[url]
                if (meta?.mimeType?.startsWith("image/") == false) return@mapNotNull null
                Nip68.ImetaEntry(
                    url = url,
                    mimeType = meta?.mimeType,
                    thumbhash = meta?.thumbhash,
                    dim = meta?.dimensions?.let { "${it.first}x${it.second}" },
                    alt = altTexts[url]
                )
            }.distinctBy { it.url }
            if (imageEntries.isNotEmpty()) {
                tags.addAll(Nip68.buildPictureTags(title = null, media = imageEntries))
            }
        }

        // Add emoji tags for any :shortcode: references in the content
        tags.addAll(Nip30.buildEmojiTagsForContent(content, resolvedEmojis))

        if (interfacePrefs.isClientTagEnabled()) {
            tags.add(Nip89.clientTag())
        }

        // Scheduled post: sign once with created_at = the publish time and hand the signed
        // event to the Zap Cooking scheduler API. It never touches a relay from here, is
        // never mined (PoW is off while a schedule is set), and on any failure the composer
        // stays open with the text intact.
        if (inputs.scheduleEnabled) {
            val scheduledAt = inputs.scheduleTimestamp
            if (scheduledAt == null) {
                // Never fall through to an immediate publish of a post the user meant to schedule.
                _error.value = words(R.string.error_schedule_date_required)
                _publishing.value = false
                owner.refused = true
                return 0
            }
            val failure = scheduleViaApi(signer, eventKind, finalContent, tags, scheduledAt)
            if (failure != null) {
                _error.value = words(scheduleFailureMessageRes(failure))
                _publishing.value = false
                owner.refused = true
                return 0
            }
            // Say what happened: scheduled, and for when. The composer closes on success,
            // so without this a scheduled post would look exactly like one that was posted.
            val app = getApplication<Application>()
            val whenText = formatScheduledTime(scheduledAt, java.time.ZoneId.systemDefault(), java.util.Locale.getDefault())
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(
                    app, app.getString(R.string.compose_post_scheduled, whenText), android.widget.Toast.LENGTH_LONG
                ).show()
            }
            // The scheduler has it, so there is no relay to wait for.
            keptPosts.drop(owner.pubkey, owner.keptId)
            owner.draftId?.let { deleteDraftById(it, relayPool, signer) }
            releaseEditor(owner) {
                applyScheduleOptions(scheduleOptions().scheduleOff())
            }
            return 1
        }

        // Pubkeys whose inbox relays should also receive this note: the reply target,
        // thread root author, quoted event author, and anyone mentioned in the content.
        // Dedup happens inside OutboxRouter.publishToInbox.
        val inboxPubkeys = computeInboxPubkeys(
            replyTo = replyTo,
            rootAuthor = resolvedReplyRootAuthor,
            quoteTo = quoteTo,
            mentionedPubkeys = mentionedPubkeys,
        )

        val recipeComment = recipeComments && replyTo != null && eventKind == Nip22.KIND_COMMENT &&
            isUnderRecipe(replyTo, tags) { kind, author, dTag -> eventRepo?.findAddressableEvent(kind, author, dTag) }

        // The same post again, when a relay may have it already. Not one the member deleted since. Nor
        // one with less proof of work than they want now: a relay may have turned it down for that.
        fun canGoAgain(event: NostrEvent) = keptPosts.canGoAgain(event) &&
            deletedEventsRepo?.isDeleted(event) != true &&
            (!inputs.powEnabled || (Nip13.getCommittedDifficulty(event) ?: -1) >= (powPrefs?.getNoteDifficulty() ?: 0))
        val again = owner.progress.again?.takeIf { it.kind == eventKind && canGoAgain(it) }

        // Hand off to PowManager for background mining if PoW enabled. Not a recipe comment: the
        // composer stays open until a relay has it, so it's mined here, below.
        if (inputs.powEnabled && powManager != null && !recipeComment && again == null) {
            powManager.submitNote(
                signer = signer,
                content = finalContent,
                tags = tags,
                kind = eventKind,
                inboxPubkeys = inboxPubkeys,
                onPublished = {
                    if (replyTo != null) {
                        eventRepo?.addReplyCount(replyTo.id, "pow-pending")
                        val rootId = Nip10.getRootId(replyTo)
                        if (rootId != null && rootId != replyTo.id) {
                            eventRepo?.addReplyCount(rootId, "pow-pending")
                        }
                    }
                },
                progress = owner.progress,
            )
            releaseEditor(owner)
            return -1
        }

        val unsent = again ?: unsentComment
            ?.takeIf { recipeComment && it.isSame(signer.pubkeyHex, finalContent, tags) && canGoAgain(it.event) }?.event
        val event = when {
            unsent != null -> unsent
            recipeComment && inputs.powEnabled && powManager != null ->
                powManager.signMined(signer, finalContent, tags, eventKind)
            else -> signer.signEvent(kind = eventKind, content = finalContent, tags = tags)
        }
        if (event == null) {
            // The cook stopped the mining. The text stays.
            _publishing.value = false
            owner.refused = true
            return 0
        }
        if (recipeComment) unsentComment = UnsentComment(event, tags)
        android.util.Log.d("GALLERY", "[ComposeVM] publishNote kind=$eventKind id=${event.id.take(12)} content='${finalContent.take(50)}' tags=${tags.size} galleryMode=${inputs.galleryMode} uploadedUrls=${inputs.uploadedUrls.size}")
        val msg = ClientMessage.event(event)
        val send = {
            if (outboxRouter != null && inboxPubkeys.isNotEmpty()) {
                outboxRouter.publishToInbox(msg, inboxPubkeys)
            } else {
                relayPool.sendToWriteRelays(msg)
            }
        }
        val sentCount = if (recipeComment) {
            sendRecipeComment(
                event = event,
                eventRepo = eventRepo,
                results = relayPool.publishResults,
                send = send,
                reconnect = { relayPool.ensureWriteRelaysConnected() },
                trackPublish = relayPool::trackPublish,
                progress = owner.progress,
                queued = relayPool.followQueued(msg),
                timeoutMs = recipeCommentTimeoutMs,
            )
        } else {
            sendSignedNote(
                event = event,
                eventRepo = eventRepo,
                send = send,
                reconnect = { relayPool.ensureWriteRelaysConnected() },
                trackPublish = relayPool::trackPublish,
                progress = owner.progress,
                queued = relayPool.followQueued(msg),
            )
        }
        if (sentCount == 0) {
            _error.value = if (recipeComment) recipeCommentNotSent()
                else words(R.string.error_no_relays_connected)
            _publishing.value = false
            return 0
        }
        if (replyTo != null) {
            // Increment on direct parent so the PostCard showing replyTo updates
            eventRepo?.addReplyCount(replyTo.id, event.id)
            // Also increment on root so the thread root PostCard updates
            val rootId = Nip10.getRootId(replyTo)
            if (rootId != null && rootId != replyTo.id) {
                eventRepo?.addReplyCount(rootId, event.id)
            }
            lastPublishedReplyId = event.id
            if (recipeComment) unsentComment = null
        }
        releaseEditor(owner)
        return sentCount
    }

    /**
     * Sign [kind]/[content]/[tags] for [publishAt] and schedule it. Returns null on success,
     * or why it failed. The 3-minute lead check and the "signer returned exactly what was
     * asked" check both live in [cooking.zap.app.api.ZapCookingApi.signForSchedule].
     *
     * `relays` is the account's own NIP-65 write relays in list order, through
     * [ScheduleRelays.pick]; the field is omitted when none qualify. A fresh
     * [KeyRepository] is read here because this ViewModel's own instance is bound to the
     * account that was active when it was created.
     */
    private suspend fun scheduleViaApi(
        signer: NostrSigner,
        kind: Int,
        content: String,
        tags: List<List<String>>,
        publishAt: Long,
    ): ScheduleFailure? {
        val event = when (val signed = zapCookingApi.signForSchedule(signer, kind, content, tags, publishAt)) {
            is ScheduleSignResult.Failed -> return signed.failure
            is ScheduleSignResult.Signed -> signed.event
        }
        val writeRelays = withContext(Dispatchers.IO) {
            KeyRepository(getApplication()).getRelays().filter { it.write }.map { it.url }
        }
        return when (val result = zapCookingApi.scheduleEvent(signer, event, ScheduleRelays.pick(writeRelays))) {
            is ScheduleEventResult.Scheduled -> null
            is ScheduleEventResult.Failed -> result.failure
        }
    }

    /** A private answer goes to one person only, so who wrote the post is made certain first. */
    private suspend fun knowsAuthor(owner: PublishOwner, replyTo: NostrEvent, relayPool: RelayPool): Boolean {
        if (!isStandIn(replyTo)) return true
        val found = findAnswered(replyTo.id, eventRepo, relayPool, RelayHints.sanitize(restoredReplyRelayHint))
        if (found == null) {
            _error.value = words(R.string.error_answered_post_missing)
            return false
        }
        if (found.pubkey == replyTo.pubkey) return true
        if (owner.session == composeSession) answered.replyTo = found
        _error.value = words(R.string.error_answered_someone_else)
        return false
    }

    private suspend fun publishPrivateReply(
        owner: PublishOwner,
        inputs: PublishInputs,
        content: String,
        replyTo: NostrEvent,
        recipient: String,
        replyTags: List<List<String>>,
        signer: NostrSigner,
        relayPool: RelayPool,
        powPrefs: cooking.zap.app.repo.PowPreferences? = null
    ): Int {
        val dmRepoLocal = dmRepo
        if (dmRepoLocal == null) {
            _error.value = words(R.string.error_publish_failed, "DM repo unavailable")
            _publishing.value = false
            return 0
        }

        val difficulty = if (inputs.powEnabled && powPrefs != null) powPrefs.getNoteDifficulty() else 0

        val result = try {
            PrivateReplyPublisher.send(
                signer = signer,
                relayPool = relayPool,
                dmRepo = dmRepoLocal,
                relayListRepo = relayListRepo,
                eventRepo = eventRepo,
                replyTo = replyTo,
                recipient = recipient,
                content = content,
                baseTags = replyTags,
                targetDifficulty = difficulty,
                progress = owner.progress,
            )
        } catch (e: Exception) {
            _error.value = words(R.string.error_publish_failed, e.message ?: "wrap failed")
            _publishing.value = false
            return 0
        }

        if (result.sentCount == 0) {
            _error.value = words(R.string.error_no_relays_connected)
            _publishing.value = false
            return 0
        }

        releaseEditor(owner) {
            setPrivateReply(false)
        }

        return result.sentCount
    }

    private fun saveMentionsToState() {
        savedStateHandle["draft_mentions"] = _mentions.value.map { "${it.start},${it.end},${it.pubkey}" }.toTypedArray()
    }

    /** Builds the publish-ready content by splicing tracked mention ranges into nostr:nprofile URIs.
     *  Stale ranges (beyond text length) are skipped defensively. */
    private fun materializeMentions(text: String, mentions: List<Mention>): Pair<String, Set<String>> {
        if (mentions.isEmpty()) return text to emptySet()
        val sorted = mentions.filter { it.start in 0..text.length && it.end in it.start..text.length }
            .sortedByDescending { it.start }
        var out = text
        val pubkeys = mutableSetOf<String>()
        for (m in sorted) {
            val uri = "nostr:" + Nip19.nprofileEncode(m.pubkey)
            out = out.substring(0, m.start) + uri + out.substring(m.end)
            pubkeys.add(m.pubkey)
        }
        return out to pubkeys
    }

    private fun extractNostrRefs(content: String): Pair<Set<String>, Set<String>> {
        val pubkeys = mutableSetOf<String>()
        val eventIds = mutableSetOf<String>()
        for (match in NOSTR_URI_REGEX.findAll(content)) {
            val bech32 = match.groupValues[1]
            try {
                when (val data = Nip19.decodeNostrUri("nostr:$bech32")) {
                    is cooking.zap.app.nostr.NostrUriData.ProfileRef -> pubkeys.add(data.pubkey)
                    is cooking.zap.app.nostr.NostrUriData.NoteRef -> eventIds.add(data.eventId)
                    is cooking.zap.app.nostr.NostrUriData.AddressRef -> {}
                    null -> {}
                }
            } catch (_: Exception) {}
        }
        return pubkeys to eventIds
    }

    private fun readFileFromUri(
        contentResolver: ContentResolver,
        uri: Uri
    ): Triple<ByteArray, String, String> {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw Exception("Cannot read file")
        val mimeType = contentResolver.getType(uri) ?: "application/octet-stream"
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: "bin"
        return Triple(bytes, mimeType, ext)
    }

    private fun extractDimensionsFromBytes(bytes: ByteArray, mime: String): Pair<Int, Int>? {
        return try {
            if (mime.startsWith("video/")) {
                val tmp = java.io.File.createTempFile("dims_", ".mp4", getApplication<Application>().cacheDir)
                try {
                    tmp.writeBytes(bytes)
                    val retriever = android.media.MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(tmp.absolutePath)
                        val w = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
                        val h = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                        if (w != null && h != null && w > 0 && h > 0) w to h else null
                    } finally {
                        retriever.release()
                    }
                } finally {
                    tmp.delete()
                }
            } else if (mime.startsWith("image/")) {
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
            } else null
        } catch (_: Exception) { null }
    }

    private fun createThumbhash(bytes: ByteArray): String? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val srcWidth = bounds.outWidth
            val srcHeight = bounds.outHeight
            if (srcWidth <= 0 || srcHeight <= 0) return null

            val sampleSize = calculateThumbhashSampleSize(srcWidth, srcHeight)
            val bitmap = BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sampleSize }
            ) ?: return null

            val scaled = if (bitmap.width <= 100 && bitmap.height <= 100) bitmap else {
                val scale = minOf(100f / bitmap.width, 100f / bitmap.height)
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            }

            try {
                val pixels = IntArray(scaled.width * scaled.height)
                scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
                val rgba = ByteArray(pixels.size * 4)
                for (i in pixels.indices) {
                    val pixel = pixels[i]
                    val px = i * 4
                    rgba[px] = ((pixel shr 16) and 0xFF).toByte()
                    rgba[px + 1] = ((pixel shr 8) and 0xFF).toByte()
                    rgba[px + 2] = (pixel and 0xFF).toByte()
                    rgba[px + 3] = ((pixel ushr 24) and 0xFF).toByte()
                }
                Base64.encodeToString(
                    ThumbHash.rgbaToThumbHash(scaled.width, scaled.height, rgba),
                    Base64.NO_WRAP
                )
            } finally {
                if (scaled !== bitmap) bitmap.recycle()
                scaled.recycle()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun calculateThumbhashSampleSize(width: Int, height: Int): Int {
        var sampleSize = 1
        while (width / (sampleSize * 2) >= 100 || height / (sampleSize * 2) >= 100) {
            sampleSize *= 2
        }
        return sampleSize
    }

    /** Open [draft] from the Drafts list — a new editor session. */
    fun loadDraft(draft: Nip37.Draft) {
        composeSession++
        editorKeptId = null
        keptPrivateLock = false
        // Drafts are opened from the Drafts screen, not a feed —
        // drop any compose-context flag a previous composer session left.
        _foodTagSuggestions.value = false
        applyLoadedDraft(draft)
    }

    /** Put [draft] in the editor. The slow restore path calls this directly: a restore fills the
     *  session it runs in rather than starting a new one. */
    private fun applyLoadedDraft(draft: Nip37.Draft) {
        currentDraftId = draft.dTag
        // A draft picked from the Drafts list is not an auto-restore; the slow restore path
        // re-marks it right after calling this.
        restoredDraftId = null
        val replyCtx = Nip37.extractReplyTargetContext(draft)
        restoredReplyRelayHint = replyCtx?.replyRelayHint.orEmpty()
        restoredRootRelayHint = replyCtx?.rootRelayHint.orEmpty()
        restoredRootAuthorPubkey = replyCtx?.rootAuthorPubkey
        // Earlier versions didn't save whether an answer was private. On then, which the member can
        // turn off. When the post it answers is private, [configureForReply] locks it on. Off for a
        // draft that isn't an answer: the switch may still be on from what was open before.
        // A draft that says the post was private is locked on, also when the phone doesn't have it.
        answered.markPrivate(replyCtx?.eventId, draft.privateAnswer)
        val answersPrivatePost = draft.privateAnswer != null
        applyScheduleOptions(
            scheduleOptions().withPrivateReply(answersPrivatePost || (replyCtx != null && (draft.privateReply ?: true))),
        )
        _privateReplyLocked.value = answersPrivatePost
        // The draft's imeta records ARE the attachment slots (one per
        // attachment, in order — undescribed included, since a draft is
        // private bookkeeping).
        val media = cooking.zap.app.ui.component.parseAttachmentTags(draft.tags)
        // Migration: drafts saved when URLs lived in the text carry them as
        // boundary lines — strip exactly those (a URL inside a sentence is
        // authored prose and survives) or publishing would append them twice.
        val text = cooking.zap.app.ui.component.stripAttachmentUrlLines(
            draft.content,
            media.map { it.url }.toSet()
        )
        _content.value = TextFieldValue(text, TextRange(text.length))
        savedStateHandle["draft_content"] = text
        applyRestoredMedia(media)
        lastPersistedContent = currentDraftFingerprint()
    }

    /** Rebuilds the attachment slots (order, metadata, descriptions) after a
     *  draft or cache restore. Metadata written before the URL list so
     *  composerMedia observers never see a slot without its metadata. */
    private fun applyRestoredMedia(media: List<cooking.zap.app.ui.component.ComposerMedia>) {
        _uploadedMediaMeta.clear()
        for (m in media) {
            _uploadedMediaMeta[m.url] = UploadedMediaMeta(
                mimeType = m.mimeType,
                dimensions = m.dimensions?.let { dim ->
                    val parts = dim.split('x')
                    val w = parts.getOrNull(0)?.toIntOrNull()
                    val h = parts.getOrNull(1)?.toIntOrNull()
                    if (w != null && h != null) w to h else null
                },
                thumbhash = m.thumbhash
            )
        }
        _uploadedUrls.value = media.map { it.url }
        // Sanitize on restore too — draft/cache copies are persisted input.
        _altTexts.value = media.mapNotNull { m ->
            m.alt?.let { alt ->
                cooking.zap.app.ui.component.sanitizeAltText(alt)?.let { m.url to it }
            }
        }.toMap()
        _galleryHasVideo.value = media.any { it.isVideo }
        persistUploadsToState()
    }

    // Guards against firing more than one restore fetch per fresh composer open.
    private var restoringDraft = false

    // The draft id restoreLatestDraft auto-loaded into this session (fast or slow path) — null
    // when nothing was auto-restored. Drafts opened from the Drafts list are deliberate picks and
    // never set it. See [shouldDiscardOnDispose].
    private var restoredDraftId: String? = null
        set(value) {
            field = value
            syncRestoredDraft()
        }

    // [draftFingerprint] of what was last persisted (restored or saved) under [currentDraftId];
    // null when there's no baseline. See [shouldSaveDraft].
    private var lastPersistedContent: String? = null

    /** The editor's current [draftFingerprint], computed exactly as [saveDraft] computes it. */
    private fun currentDraftFingerprint(): String {
        val (materialized, _) = materializeMentions(_content.value.text, _mentions.value)
        return draftFingerprint(materialized.trim(), mediaSnapshot(), _privateReply.value)
    }

    // Local deletion registry, so publishing a draft tombstones its coordinate on-device (parity
    // with DraftsViewModel.deleteDraft). Attached from the COMPOSE route; null in tests.
    private var deletedEventsRepo: DeletedEventsRepository? = null

    fun attachDeletedEventsRepo(repo: DeletedEventsRepository) {
        deletedEventsRepo = repo
    }

    /**
     * iOS-parity "continue where you left off": when a fresh top-level composer opens
     * (empty editor, no draft already loaded), pull the author's most recent NIP-37 draft
     * from relays and load it so they can keep writing. Best-effort and time-boxed; a
     * just-published draft is stored empty on relays, so it is naturally skipped. Never
     * clobbers text the user has already begun typing during the fetch window.
     */
    fun restoreLatestDraft(
        relayPool: RelayPool,
        signer: NostrSigner?,
        deletedEventsRepo: DeletedEventsRepository? = null
    ) {
        if (signer == null) return
        if (restoringDraft || currentDraftId != null || editorKeptId != null || _content.value.text.isNotBlank()) return
        restoringDraft = true

        // Fast path: restore the local last-draft cache instantly (covers the common
        // close-then-reopen case and cold starts without waiting on relays).
        val cached = lastDraftCache.getContent(signer.pubkeyHex)
        val cachedIdForPending = lastDraftCache.getId(signer.pubkeyHex)
        // The cached draft is the one a pending publish is about to post: not restorable, but
        // keep the cache (Undo needs it) — fall through to the slow path, which skips it too.
        if (!cached.isNullOrBlank() && !onItsWay(signer.pubkeyHex, cachedIdForPending)) {
            val cachedId = cachedIdForPending
            val cachedDeletionTime = cachedId?.let {
                deletedEventsRepo?.deletionTimeForAddress(Nip37.KIND_DRAFT, signer.pubkeyHex, it)
            }
            if (restoreFastPathShouldDrop(cachedId, cachedDeletionTime)) {
                // The coord was deleted (here or on another device). Drop the stale cache and fall
                // through to the slow path, which compares created_at against the deletion time.
                lastDraftCache.clear(signer.pubkeyHex)
            } else {
                currentDraftId = cachedId
                restoredDraftId = cachedId
                _content.value = TextFieldValue(cached, TextRange(cached.length))
                savedStateHandle["draft_content"] = cached
                // The cache's media copy rehydrates the attachment slots — old
                // caches (URL-in-text era) have none, and their text keeps the
                // URLs, so they still publish unchanged.
                applyRestoredMedia(
                    cooking.zap.app.ui.component.decodeMediaFromCache(
                        lastDraftCache.getMedia(signer.pubkeyHex)
                    )
                )
                lastPersistedContent = currentDraftFingerprint()
                restoringDraft = false
                return
            }
        }

        // Slow path (e.g. draft created on another device): time-boxed relay fetch.
        val subId = "compose_latest_draft_${System.currentTimeMillis()}"
        val filter = Filter(
            kinds = listOf(Nip37.KIND_DRAFT),
            authors = listOf(signer.pubkeyHex),
            limit = Nip37.DRAFTS_LIMIT
        )

        viewModelScope.launch(Dispatchers.Default) {
            // Newest wrapper created_at seen per coordinate (dTag), so a lagging relay's older copy
            // can't resurrect a draft that a newer copy superseded or emptied. Parity with
            // DraftsViewModel.loadDrafts — but, unlike the drafts LIST, this "continue where you
            // left off" restore ALSO consults the deletion registry: we never auto-load a draft the
            // user deleted, even though loadDrafts deliberately still lists kind-5-deleted drafts
            // (iOS-Wisp parity). Recorded, intentional asymmetry between the two draft paths.
            val newestPerCoord = HashMap<String, Long>()
            var best: Nip37.Draft? = null
            var bestTs = Long.MIN_VALUE
            var bestCoord: String? = null

            // Applies a verdict's bookkeeping: advance the per-coord marker (except for a stale
            // copy) and keep/drop the running best. A newest copy of a coord that isn't a restorable
            // draft (tombstone / registry-deleted / reply-quote) supersedes a prior candidate for
            // that same coord.
            fun applyVerdict(verdict: DraftRestoreVerdict, dTag: String, ts: Long, draft: Nip37.Draft?) {
                if (verdict is DraftRestoreVerdict.SkipStale) return
                newestPerCoord[dTag] = maxOf(newestPerCoord[dTag] ?: Long.MIN_VALUE, ts)
                if (verdict is DraftRestoreVerdict.Candidate && draft != null) {
                    if (best == null || ts > bestTs) {
                        best = draft; bestTs = ts; bestCoord = dTag
                    }
                } else if (bestCoord == dTag) {
                    best = null; bestTs = Long.MIN_VALUE; bestCoord = null
                }
            }

            var sentToAll = false
            try {
                val req = ClientMessage.req(subId, filter)
                relayPool.ensureWriteRelaysConnected(2_000)
                withTimeoutOrNull(2_000) {
                    // Asked only once this is listening, or a quick relay's answer is missed.
                    relayPool.events.onSubscription {
                        if (relayPool.sendToWriteRelays(req) == 0) {
                            sentToAll = true
                            relayPool.sendToAllRelays(req)
                        }
                    }.collect { event ->
                        if (event.kind != Nip37.KIND_DRAFT) return@collect
                        if (event.pubkey != signer.pubkeyHex) return@collect
                        val dTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: return@collect
                        if (onItsWay(signer.pubkeyHex, dTag)) return@collect
                        val ts = event.created_at
                        val newestSeen = newestPerCoord[dTag]
                        val regTime = deletedEventsRepo?.deletionTimeForAddress(
                            Nip37.KIND_DRAFT, signer.pubkeyHex, dTag
                        )

                        // Short-circuit BEFORE decrypting: never pay a nip44Decrypt (an Amber IPC on
                        // RemoteSigner) for a coord we can already rule out — an older copy, or one
                        // the registry tombstones as of a time >= this copy.
                        val early = draftRestoreSkipsBeforeDecrypt(ts, newestSeen, regTime)
                        if (early is DraftRestoreVerdict.SkipStale) return@collect
                        // A bad copy must not count as the newest version, or as a delete.
                        if (!event.verifySignature()) return@collect
                        early?.let { verdict ->
                            applyVerdict(verdict, dTag, ts, null)
                            return@collect
                        }

                        // A deleted draft is an empty string, with nothing to decrypt.
                        val decrypted = try {
                            if (event.content.isBlank()) "" else signer.nip44Decrypt(event.content, signer.pubkeyHex)
                        } catch (_: Exception) {
                            // Decrypt failed — skip WITHOUT advancing the marker so a valid older
                            // copy from another relay can still win (parity with loadDrafts).
                            return@collect
                        }
                        if (decrypted.isBlank()) {
                            applyVerdict(DraftRestoreVerdict.Tombstone, dTag, ts, null)
                            return@collect
                        }
                        val draft = Nip37.parseDraft(event, decrypted) ?: return@collect
                        // An article draft would be saved back, or discarded, as a note.
                        if (!draft.isEditable(recipeComments)) {
                            applyVerdict(DraftRestoreVerdict.SkipUnrestorable, dTag, ts, null)
                            return@collect
                        }
                        // Skip reply/quote drafts: their context (NIP-10 "e"/NIP-18 "q" tags) isn't
                        // restored by loadDraft, so loading one into a fresh top-level composer would
                        // post a reply/quote as a root note.
                        val isReplyOrQuote = draft.tags.any { it.isNotEmpty() && (it[0] == "e" || it[0] == "q") }
                        val verdict = draftRestoreVerdict(
                            wrapperCreatedAt = ts,
                            newestSeenForCoord = newestSeen,
                            registryDeletionTime = regTime,
                            decryptedBlank = false,
                            contentBlank = draft.content.isBlank(),
                            isReplyOrQuote = isReplyOrQuote
                        )
                        applyVerdict(verdict, dTag, ts, draft)
                    }
                }
            } finally {
                // Close on the same relay set the REQ went to, so a fallback subscription on
                // non-write relays doesn't keep streaming after we're done.
                val close = ClientMessage.close(subId)
                if (sentToAll) relayPool.sendToAllRelays(close) else relayPool.sendToWriteRelays(close)
                // Always clear the guard — even on cancellation/exception — so future restores
                // aren't permanently blocked for this ViewModel instance.
                restoringDraft = false
                val chosen = best
                val chosenCoord = bestCoord
                val chosenTs = bestTs
                // NonCancellable so the load still runs if the scope is winding down; guarded so
                // it never clobbers text the user began typing during the fetch window.
                withContext(NonCancellable + Dispatchers.Main) {
                    if (chosen != null && currentDraftId == null && editorKeptId == null && _content.value.text.isBlank()) {
                        // Defensive final re-check: a kind-5 for this coord may have landed in the
                        // registry (via EventRepository) during the fetch window. Cheap map lookup,
                        // no signer IPC.
                        val regTime = chosenCoord?.let {
                            deletedEventsRepo?.deletionTimeForAddress(Nip37.KIND_DRAFT, signer.pubkeyHex, it)
                        }
                        if ((regTime == null || chosenTs > regTime) &&
                            !onItsWay(signer.pubkeyHex, chosenCoord)
                        ) {
                            applyLoadedDraft(chosen)
                            restoredDraftId = chosen.dTag
                        }
                    }
                }
            }
        }
    }

    fun saveDraft(
        relayPool: RelayPool,
        replyTo: NostrEvent?,
        signer: NostrSigner?,
        quoteTo: NostrEvent? = null,
        outboxRouter: OutboxRouter? = null,
    ) {
        // Materialize @mentions into nostr:nprofile URIs so the draft is restorable as a standalone text.
        val (materialized, _) = materializeMentions(_content.value.text, _mentions.value)
        val text = materialized.trim()
        val media = mediaSnapshot()
        // A media-only draft (empty caption) is worth saving too — the slots
        // carry the note now that URLs no longer live in the text.
        if ((text.isBlank() && media.isEmpty()) || signer == null) return
        // It would be saved as an ordinary note, which the next new post opens with.
        if (answered.isMissing(replyTo, quoteTo)) return
        // A kept post stays on this phone: saving a draft would ask the signer again.
        editorKeptId?.let { id ->
            keptPosts.takeBack(signer.pubkeyHex, id) { snapshotKept(replyTo, quoteTo) }
            return
        }
        // Untouched since it was restored/saved — nothing to persist, and no "Draft saved".
        val privateReply = _privateReply.value
        val privateAnswer = replyTo?.let { privateAnswerTo(it, signer.pubkeyHex) }
        val fingerprint = draftFingerprint(text, media, privateReply)
        if (!shouldSaveDraft(fingerprint, currentDraftId, lastPersistedContent)) return
        // A publish of this content is pending (backed out during the undo countdown, or while
        // it's in flight): no cache write, no relay publish, no "Draft saved". Keep a snapshot in
        // case the publish doesn't happen — settleDeferredDraftSave persists it then.
        if (publishPending()) {
            deferredDraftSave = DeferredDraftSave(
                relayPool, replyTo, quoteTo, signer, text, media, privateReply, privateAnswer, fingerprint, currentDraftId, composeSession, outboxRouter
            )
            return
        }

        val draftId = reusableDraftId(currentDraftId, signer) ?: Nip37.newDraftId()
        currentDraftId = draftId
        lastPersistedContent = fingerprint
        persistDraft(draftId, text, media, privateReply, privateAnswer, replyTo, quoteTo, signer, relayPool, outboxRouter)
    }

    /**
     * [draftId] if it may be written again. A tombstoned coordinate (already published, or
     * deleted from the Drafts list — which still lists such drafts) is never written again: the
     * tombstone is permanent, so a draft saved under it could never be restored.
     */
    private fun reusableDraftId(draftId: String?, signer: NostrSigner): String? = draftId?.takeIf {
        deletedEventsRepo?.deletionTimeForAddress(Nip37.KIND_DRAFT, signer.pubkeyHex, it) == null
    }

    /** Writes a draft: the local last-draft cache (top-level only) and the encrypted NIP-37
     *  event, which waits on the phone until a relay has it. "Draft saved" once either is kept. */
    private fun persistDraft(
        draftId: String,
        text: String,
        media: List<cooking.zap.app.ui.component.ComposerMedia>,
        privateReply: Boolean,
        privateAnswer: Nip37.PrivateAnswer?,
        replyTo: NostrEvent?,
        quoteTo: NostrEvent?,
        signer: NostrSigner,
        relayPool: RelayPool,
        outboxRouter: OutboxRouter? = null,
    ) {
        // The local last-draft cache backs top-level "continue where you left off". Only populate
        // it for top-level composers — reply/quote drafts carry context that restoreLatestDraft
        // can't rehydrate, so caching one would let it be restored (and posted) as a root note.
        val isTopLevel = replyTo == null && quoteTo == null
        if (isTopLevel) {
            lastDraftCache.save(signer.pubkeyHex, text, draftId, cooking.zap.app.ui.component.encodeMediaForCache(media))
            _draftSaved.tryEmit(Unit)
        }

        // Snapshot restored/outbox reply hints synchronously before leaving the screen may call clear().
        val resolvedReplyHints = replyTo?.let { resolveReplyHints(it, outboxRouter) }
        // As publishing decides it. Null for a draft that isn't an answer.
        val answersPrivately = replyTo?.let { privateReply || privateAnswer != null || eventRepo.holdsPrivately(it) }

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            try {
                val innerTags = mutableListOf<List<String>>()
                var innerKind = 1
                if (replyTo != null && resolvedReplyHints != null) {
                    val (draftKind, replyTags) = buildDraftReplyTags(
                        replyTo = replyTo,
                        replyHint = resolvedReplyHints.replyHint,
                        rootRelayHint = resolvedReplyHints.rootHint,
                        rootAuthorPubkey = resolvedReplyHints.rootAuthor,
                        recipeComments = recipeComments,
                    )
                    innerKind = draftKind
                    innerTags.addAll(replyTags)
                }
                // Every attachment as a private imeta record, in slot order —
                // undescribed ones carry just url/m/dim/thumbhash (no `alt`
                // slot), keeping the draft restorable. The published note
                // still emits imeta per its own rules at publish time.
                // sanitizeAltText on the way out too: every re-entry path
                // re-sanitizes, so a stored description can't bypass the cap.
                for (m in media) {
                    val parts = mutableListOf("imeta", "url ${m.url}")
                    m.mimeType?.let { parts.add("m $it") }
                    m.dimensions?.let { parts.add("dim $it") }
                    m.thumbhash?.let { parts.add("thumbhash $it") }
                    m.alt?.let { cooking.zap.app.ui.component.sanitizeAltText(it) }?.let { parts.add("alt $it") }
                    innerTags.add(parts)
                }
                val innerJson = Nip37.serializeDraftContent(
                    pubkeyHex = signer.pubkeyHex,
                    innerKind = innerKind,
                    content = text,
                    tags = innerTags,
                    privateReply = answersPrivately,
                    privateAnswer = privateAnswer,
                )
                val encrypted = signer.nip44Encrypt(innerJson, signer.pubkeyHex)
                val wrapperTags = Nip37.buildDraftTags(draftId, innerKind)
                val event = signer.signEvent(
                    kind = Nip37.KIND_DRAFT,
                    content = encrypted,
                    tags = wrapperTags
                )
                val kept = waitingDrafts.keep(event) { reusableDraftId(draftId, signer) == null }
                if (kept == WaitingDrafts.Kept.DELETED) return@launch
                if (kept == WaitingDrafts.Kept.YES && !isTopLevel) _draftSaved.tryEmit(Unit)
                waitingDrafts.send(relayPool, event, kept == WaitingDrafts.Kept.YES)
            } catch (_: Exception) {
                // Best effort
            }
        }
    }

    /**
     * Called from the composer's onDispose when the editor is blank: if the user emptied the
     * exact top-level draft restored into this session, discard it. Clearing the local fast-path
     * cache is the required behavior (it's what stops the phantom draft from reappearing); the
     * relay-side empty NIP-37 replacement is best-effort. Both are handled by delegating to
     * [deleteCurrentDraft], which clears the cache synchronously *before* launching the
     * background replacement publish — so a signer/relay failure on that publish (e.g. Amber
     * after navigation) can never prevent the cache clear. No-op unless [shouldDiscardOnDispose]
     * holds, so a blank reply/quote composer or an un-restored composer leaves the cache intact.
     */
    fun discardRestoredDraftIfEmptied(
        relayPool: RelayPool,
        replyTo: NostrEvent?,
        signer: NostrSigner?,
        quoteTo: NostrEvent? = null
    ) {
        if (signer == null) return
        editorKeptId?.let { id ->
            editorKeptId = null
            keptPosts.drop(signer.pubkeyHex, id)
            deleteCurrentDraft(relayPool, signer)
            return
        }
        val isTopLevel = replyTo == null && quoteTo == null
        if (!shouldDiscardOnDispose(
                isTopLevel = isTopLevel,
                currentDraftId = currentDraftId,
                restoredDraftId = restoredDraftId,
                textIsBlank = _content.value.text.isBlank(),
                mediaIsEmpty = _uploadedUrls.value.isEmpty()
            )
        ) return
        deleteCurrentDraft(relayPool, signer)
    }

    /**
     * "Discard" on the restored-draft row: throw away the auto-restored draft and leave the user
     * on a blank composer to start a new post. Same teardown as publishing it (cache clear, local
     * tombstone, best-effort empty replacement), minus the publish. No "Draft saved" — the
     * editor is empty, and the id is gone, so onDispose has nothing to save or discard.
     */
    fun discardRestoredDraft(relayPool: RelayPool, signer: NostrSigner?) {
        if (signer == null || !_restoredDraft.value) return
        deleteCurrentDraft(relayPool, signer)
        editorKeptId?.let { id ->
            keptPosts.drop(signer.pubkeyHex, id)
            // Also its poll, schedule and other options.
            val pow = powBeforeSchedule ?: _powEnabled.value
            val foodTags = _foodTagSuggestions.value
            clear()
            initPowState(pow)
            _foodTagSuggestions.value = foodTags
            return
        }
        _content.value = TextFieldValue()
        _mentions.value = emptyList()
        clearMentionState()
        savedStateHandle.remove<String>("draft_content")
        savedStateHandle.remove<Array<String>>("draft_mentions")
        _uploadedUrls.value = emptyList()
        _uploadedMediaMeta.clear()
        _altTexts.value = emptyMap()
        _galleryHasVideo.value = false
        persistUploadsToState()
        _error.value = null
    }

    /**
     * A post left the composer. The editor is reset only if it's still the session that queued the
     * post; see [publishCompletionAction]. Its text is still in [keptPosts], and the draft it was
     * written from still exists, until a relay has the post: [postConfirmed].
     * [resetSessionExtras] clears path-specific editor state (schedule, private reply) on reset.
     */
    private fun releaseEditor(owner: PublishOwner, resetSessionExtras: () -> Unit = {}) {
        when (publishCompletionAction(owner.session == composeSession, owner.draftId, currentDraftId)) {
            PublishCompletion.RESET_EDITOR -> {
                currentDraftId = null
                restoredDraftId = null
                lastPersistedContent = null
                clearEditorText()
                resetSessionExtras()
            }
            PublishCompletion.DETACH_DRAFT -> {
                currentDraftId = null
                restoredDraftId = null
                lastPersistedContent = null
            }
            PublishCompletion.LEAVE_EDITOR -> Unit
        }
        // Not per-session: there is one publish in flight at a time, and it just finished.
        _publishing.value = false
    }

    /** The kept post the editor shows, restored or just not published. */
    private var editorKeptId: String? = null
        set(value) {
            field = value
            syncRestoredDraft()
        }

    /** The restored post answers a private reply. */
    private var keptPrivateLock = false

    /** Who is signed in, for the draft of a post that a relay turns out to have. */
    private var draftSigner: NostrSigner? = null
    private var draftRelays: RelayPool? = null

    /** Tell the member what became of this account's posts. */
    fun showKeptPosts(signer: NostrSigner?, relayPool: RelayPool, deletedEventsRepo: DeletedEventsRepository) {
        draftSigner = signer
        draftRelays = relayPool
        attachDeletedEventsRepo(deletedEventsRepo)
        keptPosts.show(signer?.pubkeyHex)
    }

    /** Not offered as a draft: its post is on its way, or is kept with newer text. */
    private fun onItsWay(pubkey: String, draftId: String?): Boolean =
        restoreSkipsPendingPublishDraft(draftId, pendingPublishDraftId) || keptPosts.holdsDraft(pubkey, draftId)

    /** What the editor holds, to be kept until a relay has it. */
    private fun snapshotKept(replyTo: NostrEvent?, quoteTo: NostrEvent?) = cooking.zap.app.repo.KeptPost(
        text = _content.value.text,
        mentions = _mentions.value.map { "${it.start},${it.end},${it.pubkey}" },
        media = cooking.zap.app.ui.component.encodeMediaForCache(mediaSnapshot()),
        replyTo = replyTo?.toJson(),
        quoteTo = quoteTo?.toJson(),
        replyRelayHint = restoredReplyRelayHint,
        rootRelayHint = restoredRootRelayHint,
        rootAuthor = restoredRootAuthorPubkey,
        draftId = currentDraftId,
        explicit = _explicit.value,
        privateReply = _privateReply.value,
        privateReplyLocked = _privateReplyLocked.value,
        privateRecipient = answered.privateAnswerTo(replyTo)?.recipient,
        gallery = _galleryMode.value,
        poll = _pollEnabled.value,
        pollOptions = _pollOptions.value,
        pollMultipleChoice = _pollType.value == Nip88.PollType.MULTIPLECHOICE,
        zapPoll = _isZapPoll.value,
        zapPollMinSats = _zapPollMinSats.value,
        zapPollMaxSats = _zapPollMaxSats.value,
        zapPollConsensus = _zapPollConsensus.value,
        scheduled = _scheduleEnabled.value,
        scheduledAt = _scheduleTimestamp.value,
    )

    /**
     * Put a kept post back in a composer that was just opened, or the newer text of the draft that was
     * opened in it. Returns it, for the event it answers or quotes. Null when there is none.
     */
    suspend fun restoreKept(signer: NostrSigner?, replyTo: NostrEvent?, quoteTo: NostrEvent?): cooking.zap.app.repo.KeptPost? {
        if (signer == null) return null
        keptPosts.ready(signer.pubkeyHex)
        if (editorKeptId != null) return null
        val draftId = currentDraftId
        val post = if (draftId != null) {
            if (currentDraftFingerprint() != lastPersistedContent) return null
            keptPosts.ofDraft(signer.pubkeyHex, draftId)
        } else {
            if (_content.value.text.isNotBlank() || _uploadedUrls.value.isNotEmpty()) return null
            keptPosts.forComposer(signer.pubkeyHex, replyTo?.id, quoteTo?.id)
        } ?: return null

        currentDraftId = post.draftId
        restoredDraftId = null
        restoredReplyRelayHint = post.replyRelayHint
        restoredRootRelayHint = post.rootRelayHint
        restoredRootAuthorPubkey = post.rootAuthor
        _content.value = TextFieldValue(post.text, TextRange(post.text.length))
        savedStateHandle["draft_content"] = post.text
        _mentions.value = parseMentions(post.mentions)
        saveMentionsToState()
        detectHashtags(post.text)
        applyRestoredMedia(cooking.zap.app.ui.component.decodeMediaFromCache(post.media))
        _explicit.value = post.explicit
        _galleryMode.value = post.gallery
        _pollEnabled.value = post.poll
        _pollOptions.value = post.pollOptions.ifEmpty { listOf("", "") }
        _pollType.value = if (post.pollMultipleChoice) Nip88.PollType.MULTIPLECHOICE else Nip88.PollType.SINGLECHOICE
        _isZapPoll.value = post.zapPoll
        _zapPollMinSats.value = post.zapPollMinSats
        _zapPollMaxSats.value = post.zapPollMaxSats
        _zapPollConsensus.value = post.zapPollConsensus
        keptPrivateLock = post.privateReplyLocked
        val kept = post.replyEvent()?.takeIf { post.privateReplyLocked && (post.privateRecipient != null || isStandIn(it)) }
        answered.markPrivate(kept?.id, Nip37.PrivateAnswer(post.privateRecipient))
        _privateReplyLocked.value = post.privateReplyLocked
        applyScheduleOptions(scheduleOptions().withPrivateReply(post.privateReply))
        if (post.scheduled) {
            val on = scheduleOptions().scheduleOn()
            applyScheduleOptions(post.scheduledAt?.let(on::withTimestamp) ?: on)
        }
        lastPersistedContent = currentDraftFingerprint()
        editorKeptId = post.id
        return post
    }

    /** No relay was given the post. The member is told, unless the composer still shows it with the reason. */
    private fun postNotPublished(owner: PublishOwner) {
        pendingPublishDraftId = null
        val leftComposer = deferredDraftSave != null
        // It has the same text, but saving it would ask the signer again.
        deferredDraftSave = null
        if (owner.refused && owner.session == composeSession && !leftComposer) {
            handBack(owner)
            return
        }
        owner.progress.notSent()
        if (owner.session == composeSession) editorKeptId = owner.keptId
    }

    /** The editor has the post again, and the member knows. */
    private fun handBack(owner: PublishOwner) {
        if (!owner.wasKept) {
            keptPosts.drop(owner.pubkey, owner.keptId)
            return
        }
        keptPosts.takeBack(owner.pubkey, owner.keptId)
        if (owner.session == composeSession) editorKeptId = owner.keptId
    }

    /** A relay has [post], maybe much later. It isn't kept any more, and the draft it came from can go. */
    private fun postConfirmed(owner: String, post: cooking.zap.app.repo.KeptPost, sentNow: Boolean) {
        if (editorKeptId == post.id) {
            editorKeptId = null
            // The composer shows a post that is published. What the member changed in it stays.
            if (currentDraftFingerprint() == lastPersistedContent) clearEditorText()
            lastPersistedContent = null
        }
        val draftId = post.draftId ?: return
        if (currentDraftId == draftId) {
            currentDraftId = null
            restoredDraftId = null
            lastPersistedContent = null
        }
        val signer = draftSigner?.takeIf { it.pubkeyHex == owner }
        val relays = draftRelays
        if (sentNow && signer != null && relays != null) {
            deleteDraftById(draftId, relays, signer)
        } else {
            // Don't ask the signer for something the member did a while ago.
            lastDraftCache.clearIfId(owner, draftId)
            waitingDrafts.removeText(owner, draftId)
            if (signer != null) deletedEventsRepo?.markDeletedAddress(Nip37.KIND_DRAFT, owner, draftId)
        }
    }

    private fun clearEditorText() {
        _content.value = TextFieldValue()
        _mentions.value = emptyList()
        savedStateHandle.remove<String>("draft_content")
        savedStateHandle.remove<Array<String>>("draft_mentions")
        _uploadedUrls.value = emptyList()
        _uploadedMediaMeta.clear()
        _altTexts.value = emptyMap()
        persistUploadsToState()
        _error.value = null
    }

    /** Delete the draft the editor currently holds (the discard paths) and detach the editor
     *  from it. See [deleteDraftById]. */
    fun deleteCurrentDraft(relayPool: RelayPool, signer: NostrSigner?) {
        val dTag = currentDraftId ?: return
        if (signer == null) return
        currentDraftId = null
        restoredDraftId = null
        lastPersistedContent = null
        deleteDraftById(dTag, relayPool, signer)
    }

    /**
     * Delete draft [dTag]: clear the local fast-path cache if it points at it, tombstone the
     * coordinate locally, and publish a best-effort empty NIP-37 replacement. Doesn't touch the
     * editor.
     */
    private fun deleteDraftById(dTag: String, relayPool: RelayPool, signer: NostrSigner) {
        forgetDraftLocally(dTag, signer)
        blankDraftOnRelays(dTag, relayPool, signer)
    }

    private fun forgetDraftLocally(dTag: String, signer: NostrSigner) {
        // Drop the local last-draft cache only when it points at the draft we're deleting — an
        // unrelated top-level draft cached under this account must survive publishing from a
        // reply/quote (or already-cleared) composer.
        lastDraftCache.clearIfId(signer.pubkeyHex, dTag)
        // Tombstone the coordinate locally BEFORE the best-effort empty replacement: if that
        // replacement fails to sign/send, or loses a same-second race against a pending auto-save
        // (lowest id wins a created_at tie), the relay copy still holds the published text — and
        // restoreLatestDraft's slow path would resurrect it. The registry check there wins over
        // any relay copy. Permanent (Long.MAX_VALUE), same as DraftsViewModel.deleteDraft;
        // saveDraft mints a fresh id rather than reuse a tombstoned one.
        deletedEventsRepo?.markDeletedAddress(Nip37.KIND_DRAFT, signer.pubkeyHex, dTag)
    }

    private fun blankDraftOnRelays(dTag: String, relayPool: RelayPool, signer: NostrSigner) {
        val app = getApplication<Application>()
        // Here and not in [forgetDraftLocally]: until the post is out, this may be the only copy.
        waitingDrafts.remove(signer.pubkeyHex, dTag)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            // Surface signer failures instead of swallowing them: a rejection retries once via the
            // silent path, a user-dismissed cancel gives up, and either way a final failure toasts
            // (the relay draft would otherwise survive silently). The cache clear above already
            // happened, so a failure here never blocks the required local discard.
            val event = DraftDeleteSigning.blankOrNull(signer, dTag)
            if (event == null) {
                DraftDeleteSigning.toastFailed(app)
                return@launch
            }
            // It waits like a draft does: a relay may have the text already.
            val kept = waitingDrafts.keep(event)
            waitingDrafts.send(relayPool, event, kept == WaitingDrafts.Kept.YES)
        }
    }

    fun clear() {
        composeSession++
        editorKeptId = null
        keptPrivateLock = false
        answered.markPrivate(null, null)
        currentDraftId = null
        restoredDraftId = null
        restoredReplyRelayHint = ""
        restoredRootRelayHint = ""
        restoredRootAuthorPubkey = null
        lastPersistedContent = null
        restoringDraft = false
        _content.value = TextFieldValue()
        _mentions.value = emptyList()
        savedStateHandle.remove<String>("draft_content")
        savedStateHandle.remove<Array<String>>("draft_mentions")
        _error.value = null
        _uploadedUrls.value = emptyList()
        _uploadProgress.value = null
        _explicit.value = false
        _hashtags.value = emptyList()
        _foodTagSuggestions.value = false
        _powEnabled.value = false
        powBeforeSchedule = null
        setPrivateReply(false)
        _privateReplyLocked.value = false
        _galleryMode.value = false
        _galleryHasVideo.value = false
        _uploadedMediaMeta.clear()
        _altTexts.value = emptyMap()
        _pollEnabled.value = false
        _pollOptions.value = listOf("", "")
        _pollType.value = Nip88.PollType.SINGLECHOICE
        _isZapPoll.value = false
        _zapPollMinSats.value = null
        _zapPollMaxSats.value = null
        _zapPollConsensus.value = null
        _scheduleEnabled.value = false
        _scheduleTimestamp.value = null
        clearMentionState()
    }
}
