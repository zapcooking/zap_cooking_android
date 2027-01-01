package cooking.zap.app.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cooking.zap.app.R
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.ui.component.ActionBar
import cooking.zap.app.ui.component.CollapsedRepliesRow
import cooking.zap.app.ui.component.FullScreenVideoState
import cooking.zap.app.ui.component.NoteActions
import cooking.zap.app.ui.component.PostCard
import cooking.zap.app.ui.component.LocalReporter
import cooking.zap.app.ui.component.ReportOverflowMenu
import cooking.zap.app.ui.component.ReportedNotice
import cooking.zap.app.report.ReportTarget
import cooking.zap.app.report.isIn
import cooking.zap.app.ui.component.InlineVideoPlayerWithFullscreen
import cooking.zap.app.ui.component.MediaMeta
import cooking.zap.app.ui.component.ProfilePicture
import cooking.zap.app.ui.component.VideoCardContent
import cooking.zap.app.ui.component.formatDuration
import cooking.zap.app.ui.component.threadConnector
import cooking.zap.app.ui.component.threadIndentDp
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toNpub
import cooking.zap.app.viewmodel.VideoViewModel
import cooking.zap.app.viewmodel.thread.ThreadItem

/**
 * Full-screen reader for a NIP-71 addressable video (diVine shorts, kinds
 * 34235/34236; also 21/22 naddrs carrying a d tag). Skeleton mirrors
 * [ArticleScreen]: top bar, player header, title + hashtags + byline, the
 * shared action bar, then the threaded comment list.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun VideoScreen(
    viewModel: VideoViewModel,
    eventRepo: EventRepository,
    onBack: () -> Unit,
    onProfileClick: (String) -> Unit = {},
    onHashtagClick: ((String) -> Unit)? = null,
    onReply: (NostrEvent) -> Unit = {},
    onReact: (NostrEvent, String) -> Unit = { _, _ -> },
    onRepost: (NostrEvent) -> Unit = {},
    onQuote: (NostrEvent) -> Unit = {},
    onZap: (NostrEvent) -> Unit = {},
    onZapInstant: (NostrEvent) -> Unit = {},
    onAddToList: (String) -> Unit = {},
    noteActions: NoteActions? = null,
    zapAnimatingIds: Set<String> = emptySet(),
    zapInProgressIds: Set<String> = emptySet(),
    listedIds: Set<String> = emptySet(),
    userPubkey: String? = null,
    resolvedEmojis: Map<String, String> = emptyMap(),
    unicodeEmojis: List<String> = emptyList(),
    onOpenEmojiLibrary: (() -> Unit)? = null,
    /** For a Bite: its recipe, once found, and the feed it belongs to. */
    onViewRecipe: (() -> Unit)? = null,
    onMoreBites: (() -> Unit)? = null,
    /** For the cook's own Bite. */
    onDelete: (() -> Unit)? = null,
) {
    val video by viewModel.video.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val title by viewModel.title.collectAsState()
    val metadata by viewModel.metadata.collectAsState()
    val publishedAt by viewModel.publishedAt.collectAsState()
    val hashtags by viewModel.hashtags.collectAsState()
    val comments by viewModel.comments.collectAsState()
    val isCommentsLoading by viewModel.isCommentsLoading.collectAsState()

    val reactionVersion by eventRepo.reactionVersion.collectAsState()
    val replyCountVersion by eventRepo.replyCountVersion.collectAsState()
    val zapVersion by eventRepo.zapVersion.collectAsState()
    val repostVersion by eventRepo.repostVersion.collectAsState()
    val profileVersion by eventRepo.profileVersion.collectAsState()
    val hiddenHere by LocalReporter.current.reported.hidden.collectAsState()
    val isReported = video?.isIn(hiddenHere) == true

    val authorPubkey = video?.pubkey
    val profile = remember(authorPubkey, profileVersion) { authorPubkey?.let { eventRepo.getProfileData(it) } }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = title?.takeUnless { isReported } ?: "Video",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    video?.let { ReportOverflowMenu(ReportTarget.of(it)) }
                    if (onDelete != null) {
                        IconButton(onClick = onDelete) {
                            Icon(Icons.Outlined.Delete, contentDescription = stringResource(R.string.btn_delete))
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        when {
            isReported -> ReportedNotice(Modifier.padding(padding))
            isLoading -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            }
            video == null -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Video not found",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            else -> {
                val videoEvent = video!!
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                ) {
                    // Player header
                    item(key = "player") {
                        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                            val meta = metadata
                            if (meta != null) {
                                InlineVideoPlayerWithFullscreen(
                                    meta = MediaMeta(
                                        url = meta.primary.url,
                                        mime = meta.primary.mimeType,
                                        dimension = meta.primary.dim,
                                        thumbhash = meta.primary.thumbhash,
                                        blurhash = meta.primary.blurhash
                                    ),
                                    onFullScreen = { positionMs ->
                                        FullScreenVideoState.enter(meta.primary.url, positionMs)
                                    }
                                )
                            } else {
                                // No playable imeta — show the card body (poster or
                                // placeholder) so the reader never renders blank.
                                VideoCardContent(event = videoEvent, profile = profile)
                            }

                            if (metadata?.contentWarning != null) {
                                Text(
                                    text = metadata?.contentWarning ?: "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp)
                                )
                            }
                            Spacer(Modifier.height(16.dp))
                        }
                    }

                    // Title + byline + hashtags
                    item(key = "header") {
                        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                            Text(
                                text = title ?: "Video",
                                style = MaterialTheme.typography.headlineMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )

                            Spacer(Modifier.height(12.dp))

                            if (authorPubkey != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.weight(1f)
                                            .clickable { onProfileClick(authorPubkey) }
                                    ) {
                                        ProfilePicture(url = profile?.picture, size = 32)
                                        Spacer(Modifier.width(8.dp))
                                        Column {
                                            val displayName = profile?.displayString
                                                ?: authorPubkey.toNpub().let {
                                                    "${it.take(12)}...${it.takeLast(4)}"
                                                }
                                            Text(
                                                text = displayName,
                                                style = MaterialTheme.typography.titleSmall,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                            if (publishedAt != null) {
                                                Text(
                                                    text = formatVideoDate(publishedAt!!),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                    if (metadata?.duration != null) {
                                        Text(
                                            text = formatDuration(metadata?.duration),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }

                            if (hashtags.isNotEmpty()) {
                                Spacer(Modifier.height(12.dp))
                                FlowRow {
                                    hashtags.forEach { tag ->
                                        SuggestionChip(
                                            onClick = { onHashtagClick?.invoke(tag) },
                                            label = { Text(tag) },
                                            modifier = Modifier.padding(end = 6.dp)
                                        )
                                    }
                                }
                            }

                            Spacer(Modifier.height(16.dp))
                        }
                    }

                    if (onViewRecipe != null || onMoreBites != null) {
                        item(key = "bite-links") {
                            FlowRow(modifier = Modifier.padding(horizontal = 16.dp)) {
                                if (onViewRecipe != null) {
                                    Button(onClick = onViewRecipe, modifier = Modifier.padding(end = 8.dp)) {
                                        Text(stringResource(R.string.bites_view_recipe))
                                    }
                                }
                                if (onMoreBites != null) {
                                    OutlinedButton(onClick = onMoreBites) {
                                        Text(stringResource(R.string.bites_more_bites))
                                    }
                                }
                            }
                        }
                    }

                    // Action bar
                    if (video != null) {
                        item(key = "action-bar") {
                            val likeCount = remember(reactionVersion, videoEvent.id) {
                                eventRepo.getReactionCount(videoEvent.id)
                            }
                            val replyCount = comments.size
                            val zapSats = remember(zapVersion, videoEvent.id) {
                                eventRepo.getZapSats(videoEvent.id)
                            }
                            val userEmojis = remember(reactionVersion, videoEvent.id, userPubkey) {
                                userPubkey?.let { eventRepo.getUserReactionEmojis(videoEvent.id, it) }
                                    ?: emptySet()
                            }
                            val repostCount = remember(repostVersion, videoEvent.id) {
                                eventRepo.getRepostCount(videoEvent.id)
                            }
                            val hasUserReposted = remember(repostVersion, videoEvent.id) {
                                eventRepo.hasUserReposted(videoEvent.id)
                            }
                            val hasUserZapped = remember(zapVersion, videoEvent.id) {
                                eventRepo.hasUserZapped(videoEvent.id)
                            }
                            val eventReactionEmojiUrls = remember(reactionVersion, videoEvent.id) {
                                eventRepo.getReactionEmojiUrls(videoEvent.id)
                            }

                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                            ActionBar(
                                onReply = { onReply(videoEvent) },
                                mayRepost = { !eventRepo.staysInPantry(videoEvent) },
                                onReact = { emoji -> onReact(videoEvent, emoji) },
                                userReactionEmojis = userEmojis,
                                onRepost = { onRepost(videoEvent) },
                                onQuote = { onQuote(videoEvent) },
                                hasUserReposted = hasUserReposted,
                                onZap = { onZap(videoEvent) },
                                hasUserZapped = hasUserZapped,
                                onAddToList = { onAddToList(videoEvent.id) },
                                isInList = videoEvent.id in listedIds,
                                likeCount = likeCount,
                                repostCount = repostCount,
                                replyCount = replyCount,
                                zapSats = zapSats,
                                isZapAnimating = videoEvent.id in zapAnimatingIds,
                                isZapInProgress = videoEvent.id in zapInProgressIds,
                                reactionEmojiUrls = eventReactionEmojiUrls,
                                resolvedEmojis = resolvedEmojis,
                                unicodeEmojis = unicodeEmojis,
                                onOpenEmojiLibrary = onOpenEmojiLibrary,
                                modifier = Modifier.padding(horizontal = 8.dp)
                            )
                        }
                    }

                    // Comments header
                    item(key = "comments-header") {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = "Comments",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (comments.isNotEmpty()) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "(${comments.size})",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (isCommentsLoading && comments.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(8.dp)
                                )
                            }
                        }
                    }

                    // Comment items
                    items(items = comments, key = { "comment_${it.key}" }, contentType = { "comment" }) { item ->
                        if (item !is ThreadItem.Post) {
                            if (item is ThreadItem.CollapsedReplies) {
                                CollapsedRepliesRow(
                                    item = item,
                                    onExpand = { viewModel.expandBranch(item.anchor.id) },
                                    modifier = Modifier.animateItem()
                                )
                            }
                        } else {
                            val event = item.event
                            val commentProfile = remember(profileVersion, event.pubkey) { eventRepo.getProfileData(event.pubkey) }
                            val commentLikeCount = remember(reactionVersion, event.id) { eventRepo.getReactionCount(event.id) }
                            val commentReplyCount = remember(replyCountVersion, event.id) { eventRepo.getReplyCount(event.id) }
                            val commentZapSats = remember(zapVersion, event.id) { eventRepo.getZapSats(event.id) }
                            val commentUserEmojis = remember(reactionVersion, event.id, userPubkey) {
                                userPubkey?.let { eventRepo.getUserReactionEmojis(event.id, it) } ?: emptySet()
                            }
                            val commentRepostCount = remember(repostVersion, event.id) { eventRepo.getRepostCount(event.id) }
                            val commentHasUserReposted = remember(repostVersion, event.id) { eventRepo.hasUserReposted(event.id) }
                            val commentHasUserZapped = remember(zapVersion, event.id) { eventRepo.hasUserZapped(event.id) }
                            val commentReactionEmojiUrls = remember(reactionVersion, event.id) { eventRepo.getReactionEmojiUrls(event.id) }
                            val indent = threadIndentDp(item.depth)
                            val lineColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            PostCard(
                                event = event,
                                profile = commentProfile,
                                onReply = { onReply(event) },
                                onProfileClick = { onProfileClick(event.pubkey) },
                                onNavigateToProfile = onProfileClick,
                                onNoteClick = {},
                                onReact = { emoji -> onReact(event, emoji) },
                                userReactionEmojis = commentUserEmojis,
                                onRepost = { onRepost(event) },
                                onQuote = { onQuote(event) },
                                hasUserReposted = commentHasUserReposted,
                                repostCount = commentRepostCount,
                                onZap = { onZap(event) },
                                hasUserZapped = commentHasUserZapped,
                                likeCount = commentLikeCount,
                                replyCount = commentReplyCount,
                                zapSats = commentZapSats,
                                isZapAnimating = event.id in zapAnimatingIds,
                                isZapInProgress = event.id in zapInProgressIds,
                                eventRepo = eventRepo,
                                reactionEmojiUrls = commentReactionEmojiUrls,
                                resolvedEmojis = resolvedEmojis,
                                unicodeEmojis = unicodeEmojis,
                                onOpenEmojiLibrary = onOpenEmojiLibrary,
                                isOwnEvent = event.pubkey == userPubkey,
                                onAddToList = { onAddToList(event.id) },
                                isInList = event.id in listedIds,
                                noteActions = noteActions,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .animateItem()
                                    .threadConnector(
                                        show = item.depth > 0,
                                        indent = indent,
                                        lineColor = lineColor,
                                        dashedTop = item.connectorStartsMidAir
                                    )
                                    .padding(start = indent)
                            )
                        }
                    }

                    item(key = "footer") { Spacer(Modifier.height(32.dp)) }
                }
            }
        }
    }
}

private fun formatVideoDate(epoch: Long): String =
    java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.US)
        .format(java.util.Date(epoch * 1000))
