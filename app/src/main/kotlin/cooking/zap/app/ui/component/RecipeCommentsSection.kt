package cooking.zap.app.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import cooking.zap.app.R
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.viewmodel.FeedViewModel
import cooking.zap.app.viewmodel.RecipeCommentsViewModel
import cooking.zap.app.viewmodel.RecipeCommentsViewModel.Status
import cooking.zap.app.viewmodel.thread.RecipeComments
import cooking.zap.app.viewmodel.thread.ThreadItem

/** What [recipeComments] needs to draw the thread under a recipe. */
class RecipeCommentsSection(
    val state: RecipeCommentsViewModel.State,
    val onRetry: () -> Unit,
    val row: @Composable (ThreadItem.Post) -> Unit,
) {
    val count: Int get() = state.comments.size
}

/** Loads the comments of the recipe on this screen and wires their post actions. */
@Composable
fun rememberRecipeCommentsSection(
    feedViewModel: FeedViewModel,
    author: String,
    dTag: String,
    zapAnimatingIds: Set<String>,
    onReply: (NostrEvent) -> Unit,
    onQuote: (NostrEvent) -> Unit,
    onZap: (NostrEvent) -> Unit,
    onAddToList: (String) -> Unit,
    onArticleClick: (Int, String, String) -> Unit,
    navigate: (String) -> Unit,
): RecipeCommentsSection {
    val viewModel: RecipeCommentsViewModel = viewModel()
    LaunchedEffect(viewModel) {
        viewModel.open(
            author = author,
            dTag = dTag,
            pool = feedViewModel.relayPool,
            eventRepo = feedViewModel.eventRepo,
            mutes = feedViewModel.muteRepo,
            blockList = feedViewModel.commentBlockList,
            // Where comments are sent: the recipe author's relays and the commenter's own,
            // and the relays recipes are read from.
            relays = {
                (feedViewModel.relayListRepo.getReadRelays(author).orEmpty() +
                    feedViewModel.recipeRepo.readRelays() +
                    feedViewModel.relayPool.getWriteRelayUrls())
                    .map { it.trim().trimEnd('/') }.distinct()
            },
            deletedByMe = feedViewModel.deletedEventsRepo::isDeletedByMe,
        )
    }
    val state by viewModel.state.collectAsState()

    val zapInstant: (NostrEvent) -> Unit = { event ->
        val prefs = feedViewModel.interfacePrefs
        if (prefs.isQuickZapEnabled()) {
            feedViewModel.sendZap(event, prefs.getQuickZapAmountSats() * 1000L, prefs.getQuickZapMessage(), false, false)
        } else {
            onZap(event)
        }
    }
    val actions = NoteActions(
        onReply = onReply,
        onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
        onRepost = { event -> feedViewModel.sendRepost(event) },
        onQuote = onQuote,
        onZap = onZap,
        onZapInstant = zapInstant,
        onProfileClick = { navigate("profile/$it") },
        onNoteClick = { navigate("thread/$it") },
        onAddToList = onAddToList,
        onFollowAuthor = { feedViewModel.toggleFollow(it) },
        onBlockAuthor = { feedViewModel.blockUser(it) },
        onPin = { feedViewModel.togglePin(it) },
        onDelete = { id, kind -> feedViewModel.deleteEvent(id, kind) },
        onBroadcast = { feedViewModel.broadcastEvent(it) },
        isFollowing = { feedViewModel.contactRepo.isFollowing(it) },
        userPubkey = feedViewModel.getUserPubkey(),
        nip05Repo = feedViewModel.nip05Repo,
        onHashtagClick = { navigate("hashtag/${java.net.URLEncoder.encode(it, "UTF-8")}") },
        onArticleClick = onArticleClick,
        onPayInvoice = { feedViewModel.payInvoice(it) },
        onZapInstead = feedViewModel.zapInsteadAction,
        resolvedEmojisProvider = { feedViewModel.customEmojiRepo.resolvedEmojis.value },
        unicodeEmojisProvider = { feedViewModel.customEmojiRepo.sortedUnicodeEmojis.value },
    )
    return RecipeCommentsSection(state, viewModel::retry) { item ->
        RecipeCommentRow(item, feedViewModel, actions, zapAnimatingIds)
    }
}

/** The "Comments" heading, then the comments, or why there are none. [onWrite] is null for someone who can't sign. */
fun LazyListScope.recipeComments(section: RecipeCommentsSection, onWrite: (() -> Unit)?) {
    val comments = section.state.comments
    item(key = "comments-header") {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            Text(
                text = if (comments.isEmpty()) stringResource(R.string.recipe_comments_title)
                    else stringResource(R.string.recipe_comments_title_count, comments.size),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
            )
            if (onWrite != null) {
                Surface(
                    onClick = onWrite,
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.recipe_comments_write),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            // Comments already showing say enough, also when a refresh failed.
            if (comments.isEmpty()) when (section.state.status) {
                Status.LOADING -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
                Status.LOADED -> CommentsMessage(
                    stringResource(
                        if (onWrite != null) R.string.recipe_comments_none else R.string.recipe_comments_none_read_only
                    )
                )
                Status.FAILED -> {
                    CommentsMessage(stringResource(R.string.recipe_comments_not_loaded))
                    TextButton(onClick = section.onRetry, modifier = Modifier.padding(horizontal = 4.dp)) {
                        Text(stringResource(R.string.recipe_comments_try_again))
                    }
                }
            }
        }
    }
    items(items = comments, key = { "comment-${it.key}" }, contentType = { "comment" }) { section.row(it) }
}

@Composable
private fun CommentsMessage(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun RecipeCommentRow(
    item: ThreadItem.Post,
    feedViewModel: FeedViewModel,
    actions: NoteActions,
    zapAnimatingIds: Set<String>,
) {
    val event = item.event
    val repo = feedViewModel.eventRepo
    val me = actions.userPubkey

    // Read so the row draws again when they change.
    val profiles by repo.profileVersion.collectAsState()
    val reactions by repo.reactionVersion.collectAsState()
    val zaps by repo.zapVersion.collectAsState()
    val reposts by repo.repostVersion.collectAsState()
    val follows by feedViewModel.contactRepo.followList.collectAsState()
    val zapInProgress by feedViewModel.zapInProgress.collectAsState()
    val listed by feedViewModel.bookmarkSetRepo.allListedEventIds.collectAsState()
    val bookmarked by feedViewModel.bookmarkRepo.bookmarkedIds.collectAsState()
    val pinned by feedViewModel.pinRepo.pinnedIds.collectAsState()
    val resolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
    val unicodeEmojis by feedViewModel.customEmojiRepo.sortedUnicodeEmojis.collectAsState()

    val indent = threadIndentDp(item.depth, cap = RecipeComments.MAX_INDENT)
    PostCard(
        event = event,
        profile = profiles.let { repo.getProfileData(event.pubkey) },
        onReply = { actions.onReply(event) },
        onProfileClick = { actions.onProfileClick(event.pubkey) },
        onNavigateToProfile = actions.onProfileClick,
        onReact = { emoji -> actions.onReact(event, emoji) },
        userReactionEmojis = reactions.let { me?.let { repo.getUserReactionEmojis(event.id, it) } ?: emptySet() },
        onRepost = { actions.onRepost(event) },
        onQuote = { actions.onQuote(event) },
        hasUserReposted = reposts.let { repo.hasUserReposted(event.id) },
        repostCount = reposts.let { repo.getRepostCount(event.id) },
        onZap = { actions.onZap(event) },
        hasUserZapped = zaps.let { repo.hasUserZapped(event.id) },
        likeCount = reactions.let { repo.getReactionCount(event.id) },
        replyCount = item.descendantCount,
        zapSats = zaps.let { repo.getZapSats(event.id) },
        isZapAnimating = event.id in zapAnimatingIds,
        isZapInProgress = event.id in zapInProgress,
        eventRepo = repo,
        onFollowAuthor = { actions.onFollowAuthor(event.pubkey) },
        onBlockAuthor = { actions.onBlockAuthor(event.pubkey) },
        isFollowingAuthor = follows.let { actions.isFollowing(event.pubkey) },
        isOwnEvent = event.pubkey == me,
        nip05Repo = actions.nip05Repo,
        onAddToList = { actions.onAddToList(event.id) },
        isInList = event.id in listed || event.id in bookmarked,
        onPin = { actions.onPin(event.id) },
        isPinned = event.id in pinned,
        onDelete = { actions.onDelete(event.id, event.kind) },
        onQuotedNoteClick = actions.onNoteClick,
        onArticleClick = actions.onArticleClick,
        noteActions = actions,
        reactionEmojiUrls = reactions.let { repo.getReactionEmojiUrls(event.id) },
        resolvedEmojis = resolvedEmojis,
        unicodeEmojis = unicodeEmojis,
        inRecipeThread = true,
        modifier = Modifier
            .threadConnector(
                show = item.depth > 0,
                indent = indent,
                lineColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                dashedTop = item.connectorStartsMidAir,
            )
            .padding(start = indent),
    )
}
