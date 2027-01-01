package cooking.zap.app.ui.screen

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cooking.zap.app.R
import cooking.zap.app.fresh.FreshFeedLayout
import cooking.zap.app.fresh.FreshFeedState
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.ui.component.RecipeCard
import cooking.zap.app.viewmodel.FeedType
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

// The Fresh feed's screen (behind FeatureFlags.FRESH_FEED_ENABLED): a port of
// the Fresh section of iOS `MainView.swift` and `FreshFeedComponents.swift`.
// What shows, in what order and under which keys is decided in
// `FreshFeedLayout`; this file only draws it. Free tier only: nothing here
// mentions membership, logging in or older posts (`FreshCopyTest`).

/**
 * The Fresh feed for [state]: the first-load spinner, the failure or empty
 * message, or the list.
 *
 * @param listState Fresh's own list state, kept by the caller so the scroll
 *   position survives a switch to another feed and back.
 * @param topPadding room for the translucent top bar the list scrolls under.
 * @param onRowAppeared a post row of [FreshFeedState.rows] is on screen (paging).
 * @param onVisiblePosts the visible posts, as positions in [FreshFeedState.posts].
 * @param teaser the memories teaser, or null to leave it out.
 * @param movedLine the line that the account's old feed is gone, or null. Only over what
 *   Fresh loaded, so not over the failure message.
 * @param post one post row: the feed's own item for notes, polls and articles.
 */
@Composable
internal fun FreshFeedBody(
    state: FreshFeedState,
    listState: LazyListState,
    topPadding: Dp,
    onRefresh: () -> Unit,
    onShowPending: () -> Unit,
    onDismissPill: () -> Unit,
    onRowAppeared: (rowIndex: Int) -> Unit,
    onVisiblePosts: (first: Int, last: Int) -> Unit,
    onRecipeClick: (NostrEvent) -> Unit,
    teaser: (@Composable () -> Unit)?,
    movedLine: (@Composable () -> Unit)?,
    post: @Composable (NostrEvent) -> Unit,
) {
    when (FreshFeedLayout.screen(state)) {
        FreshFeedLayout.Screen.LOADING -> {
            val loading = stringResource(R.string.fresh_loading)
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.semantics { contentDescription = loading })
            }
        }
        FreshFeedLayout.Screen.FAILURE -> FreshMessage(
            title = stringResource(R.string.fresh_failure_title),
            detail = stringResource(R.string.fresh_failure_detail),
            isRefreshing = state.isRefreshing,
            topPadding = topPadding,
            onRefresh = onRefresh,
            showRetry = true,
            teaser = teaser,
            movedLine = null,
        )
        FreshFeedLayout.Screen.EMPTY -> FreshMessage(
            title = stringResource(R.string.fresh_empty_title),
            detail = stringResource(R.string.fresh_empty_detail),
            isRefreshing = state.isRefreshing,
            topPadding = topPadding,
            onRefresh = onRefresh,
            showRetry = false,
            teaser = teaser,
            movedLine = movedLine,
        )
        FreshFeedLayout.Screen.LIST -> FreshFeedList(
            state = state,
            listState = listState,
            topPadding = topPadding,
            onRefresh = onRefresh,
            onShowPending = onShowPending,
            onDismissPill = onDismissPill,
            onRowAppeared = onRowAppeared,
            onVisiblePosts = onVisiblePosts,
            onRecipeClick = onRecipeClick,
            teaser = teaser,
            movedLine = movedLine,
            post = post,
        )
    }
}

/**
 * The empty and failure messages. Scrollable inside the pull-to-refresh box,
 * so "Pull down to …" is true; the failure also has a Retry button, which a
 * TalkBack user can reach without the pull gesture.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FreshMessage(
    title: String,
    detail: String,
    isRefreshing: Boolean,
    topPadding: Dp,
    onRefresh: () -> Unit,
    showRetry: Boolean,
    teaser: (@Composable () -> Unit)?,
    movedLine: (@Composable () -> Unit)?,
) {
    PullToRefreshBox(
        isRefreshing = isRefreshing,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(top = topPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            movedLine?.invoke()
            teaser?.invoke()
            Spacer(Modifier.height(64.dp))
            Text("🍳", fontSize = 40.sp, modifier = Modifier.clearAndSetSemantics { })
            Spacer(Modifier.height(8.dp))
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                detail,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            if (showRetry) {
                Spacer(Modifier.height(16.dp))
                Button(onClick = onRefresh) { Text(stringResource(R.string.btn_retry)) }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FreshFeedList(
    state: FreshFeedState,
    listState: LazyListState,
    topPadding: Dp,
    onRefresh: () -> Unit,
    onShowPending: () -> Unit,
    onDismissPill: () -> Unit,
    onRowAppeared: (rowIndex: Int) -> Unit,
    onVisiblePosts: (first: Int, last: Int) -> Unit,
    onRecipeClick: (NostrEvent) -> Unit,
    teaser: (@Composable () -> Unit)?,
    movedLine: (@Composable () -> Unit)?,
    post: @Composable (NostrEvent) -> Unit,
) {
    val showTeaser = teaser != null
    val showMovedLine = movedLine != null
    val items = remember(state.rows, state.isPaging, state.finishLine, state.recipePicks, showTeaser, showMovedLine) {
        FreshFeedLayout.items(state, showTeaser, showMovedLine)
    }

    // Paging and engagement, from what is on screen. The list's indexes also
    // count the teaser and the divider, so they are translated first. Keyed
    // on the list's size too: a page that lands while the reader sits at the
    // end asks again without a scroll.
    val currentItems by rememberUpdatedState(items)
    val currentRows by rememberUpdatedState(state.rows)
    val currentOnRowAppeared by rememberUpdatedState(onRowAppeared)
    val currentOnVisiblePosts by rememberUpdatedState(onVisiblePosts)
    LaunchedEffect(listState) {
        snapshotFlow {
            val visible = listState.layoutInfo.visibleItemsInfo
            if (visible.isEmpty()) null else Triple(visible.first().index, visible.last().index, currentItems.size)
        }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { (first, last, _) ->
                FreshFeedLayout.lastVisibleRowIndex(currentItems, first, last)?.let { currentOnRowAppeared(it) }
                FreshFeedLayout.visiblePostRange(currentItems, currentRows, first, last)
                    ?.let { (from, to) -> currentOnVisiblePosts(from, to) }
            }
    }

    // The pill's tap: the posts are asked for, and the list goes to the top
    // only once the state holds them (no fixed delay). The effect runs after
    // the composition that has the new rows, so index 0 is the newest post.
    // A drag in between means the reader took over: no jump later.
    var scrollWhenShown by remember { mutableStateOf(false) }
    LaunchedEffect(scrollWhenShown, state.pendingNewCount, state.posts) {
        if (scrollWhenShown && FreshFeedLayout.pendingShown(state)) {
            listState.scrollToItem(0)
            scrollWhenShown = false
        }
    }
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(isDragged) {
        if (isDragged) scrollWhenShown = false
    }

    PullToRefreshBox(
        isRefreshing = state.isRefreshing,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize(),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = topPadding),
        ) {
            items(items = items, key = { it.key }, contentType = { it.contentType }) { item ->
                when (item) {
                    FreshFeedLayout.Item.MovedLine -> movedLine?.invoke()
                    FreshFeedLayout.Item.Teaser -> teaser?.invoke()
                    is FreshFeedLayout.Item.Post -> post(item.event)
                    is FreshFeedLayout.Item.Divider -> FreshNewSinceDivider(item.newCount)
                    FreshFeedLayout.Item.Paging -> Box(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                    FreshFeedLayout.Item.CaughtUp -> FreshCaughtUpCard()
                    is FreshFeedLayout.Item.RecipeRow -> FreshRecipeRow(item.recipes, onRecipeClick)
                }
            }
        }

        // Live posts wait here; the list never moves on its own.
        FreshNewPostsPill(
            visible = state.showsPendingPill,
            count = state.pendingNewCount,
            isScrolling = listState.isScrollInProgress,
            onClick = {
                scrollWhenShown = true
                onShowPending()
            },
            onDismiss = onDismissPill,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = topPadding + 8.dp),
        )
    }
}

/** Why [from], OnlyFood or Trending, opened Fresh, with a visible Close button. [onShown] once it is drawn. */
@Composable
internal fun FreshMovedLine(from: FeedType, onShown: () -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    LaunchedEffect(Unit) { onShown() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(if (from == FeedType.TRENDING) R.string.feed_trending_moved else R.string.feed_onlyfood_moved),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).padding(vertical = 12.dp),
        )
        IconButton(onClick = onClose) {
            Icon(
                Icons.Default.Close,
                contentDescription = stringResource(R.string.cd_close),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * "N new since your last visit": a hairline either side of a small label,
 * before the first post the reader already saw. Read out as one phrase.
 */
@Composable
internal fun FreshNewSinceDivider(newCount: Int, modifier: Modifier = Modifier) {
    val label = pluralStringResource(R.plurals.fresh_new_since_last_visit, newCount, newCount)
    val line = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .clearAndSetSemantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        HorizontalDivider(modifier = Modifier.weight(1f), thickness = 1.dp, color = line)
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
        )
        HorizontalDivider(modifier = Modifier.weight(1f), thickness = 1.dp, color = line)
    }
}

/** The end of the window: what the reader has seen is everything new. Its title is a heading. */
@Composable
internal fun FreshCaughtUpCard(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 16.dp)
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                RoundedCornerShape(16.dp),
            )
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            Icons.Default.CheckCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(28.dp),
        )
        Text(
            stringResource(R.string.fresh_caught_up_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            stringResource(R.string.fresh_caught_up_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Recipe posters in a horizontal row, after the caught-up card. Each tile is
 * the app's [RecipeCard], as on the Recipes grid. "Recipes" is a heading.
 */
@Composable
internal fun FreshRecipeRow(
    recipes: List<NostrEvent>,
    onRecipeClick: (NostrEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth().padding(vertical = 16.dp)) {
        Text(
            stringResource(R.string.fresh_recipes_heading),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .semantics { heading() },
        )
        Spacer(Modifier.height(10.dp))
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(items = recipes, key = { FreshFeedLayout.recipeTileKey(it) }) { event ->
                val recipe = remember(event) { RecipeParser.parse(event) }
                RecipeCard(
                    recipe = recipe,
                    onClick = { onRecipeClick(event) },
                    modifier = Modifier.width(FreshFeedLayout.RECIPE_TILE_WIDTH_DP.dp),
                )
            }
        }
    }
}

/**
 * "N new posts": the look and motion of the other feeds' new-notes button,
 * with three differences. It shows at the top of the list too, since the
 * posts wait for the tap. It ignores "Hide forever", which would leave them
 * no way in. And it has a visible Close button, a separate action for
 * TalkBack, where the other button hides behind a long press.
 */
@Composable
internal fun FreshNewPostsPill(
    visible: Boolean,
    count: Int,
    isScrolling: Boolean,
    onClick: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pillAlpha by animateFloatAsState(
        targetValue = if (isScrolling) 0.3f else 1f,
        animationSpec = tween(durationMillis = if (isScrolling) 150 else 400),
        label = "freshPillAlpha",
    )
    // The count drops to zero as the pill leaves: keep the last one while it slides out.
    val lastCount = remember { intArrayOf(count) }
    if (count > 0) lastCount[0] = count
    val shownCount = lastCount[0]

    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically { -it },
        exit = slideOutVertically { -it },
        modifier = modifier.graphicsLayer { alpha = pillAlpha },
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            shadowElevation = 4.dp,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier
                        .clickable(role = Role.Button, onClick = onClick)
                        .padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Default.KeyboardArrowUp,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        pluralStringResource(R.plurals.fresh_new_posts, shownCount, shownCount),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.cd_close),
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}
