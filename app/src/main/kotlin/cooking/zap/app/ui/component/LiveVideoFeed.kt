package cooking.zap.app.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Sensors
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.LiveStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The Live Video feed body: every NIP-53 stream discovery currently reports
 * as live, as full-width rows — the replacement for the old top-of-feed live
 * strip, which spent most of its life empty. Rows tap through to the stream
 * view; discovery is re-kicked on appear and on pull-to-refresh (both honor
 * the "Show live streams" switch).
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun LiveVideoFeed(
    streams: List<LiveStream>,
    liveContentHidden: Boolean,
    eventRepo: EventRepository,
    queueProfileFetch: (String) -> Unit,
    onRefresh: () -> Unit,
    onSelect: (hostPubkey: String, dTag: String, relayHint: String?) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp)
) {
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) { onRefresh() }

    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = {
            onRefresh()
            // Discovery runs on its own subscriptions — hold the spinner
            // briefly so the async kickoff reads as work.
            refreshing = true
            scope.launch {
                delay(1200)
                refreshing = false
            }
        },
        modifier = modifier.fillMaxSize()
    ) {
        when {
            liveContentHidden -> LiveVideoFeedState(
                icon = Icons.Outlined.VideocamOff,
                title = "Live video is off",
                detail = "Turn it back on in Settings → Interface → Show live streams."
            )
            streams.isEmpty() -> LiveVideoFeedState(
                icon = Icons.Outlined.Sensors,
                title = "No one is streaming right now",
                detail = "Live streams on your relays appear here the moment they start."
            )
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = contentPadding
            ) {
                items(streams, key = { it.aTagValue }) { stream ->
                    LiveVideoFeedRow(
                        stream = stream,
                        eventRepo = eventRepo,
                        queueProfileFetch = queueProfileFetch,
                        onClick = {
                            onSelect(
                                stream.activity.hostPubkey,
                                stream.activity.dTag,
                                stream.activity.relayHints.firstOrNull()
                            )
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveVideoFeedRow(
    stream: LiveStream,
    eventRepo: EventRepository,
    queueProfileFetch: (String) -> Unit,
    onClick: () -> Unit
) {
    val displayPubkey = stream.activity.streamerPubkey ?: stream.activity.hostPubkey
    val profile = remember(displayPubkey) { eventRepo.getProfileData(displayPubkey) }
    // Discovery queues the host's profile; the streamer behind a p-tag can
    // still be uncached — self-heal on screen like the pill rows did.
    LaunchedEffect(displayPubkey) {
        if (profile == null) queueProfileFetch(displayPubkey)
    }
    val title = stream.activity.title
        ?: profile?.displayString
        ?: "Live Stream"
    val hostName = profile?.displayString ?: displayPubkey.take(12)

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(12.dp)
        ) {
            Box {
                ProfilePicture(url = profile?.picture, size = 52, onClick = null)
                Text(
                    text = "LIVE",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = FontWeight.Black,
                        letterSpacing = 0.5.sp
                    ),
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = 4.dp, y = 4.dp)
                        .background(Color(0xFFE53935), RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = hostName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Outlined.ChatBubbleOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(13.dp)
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = stream.chatters.size.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    Icons.Outlined.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun LiveVideoFeedState(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    detail: String
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        // Scrollable so pull-to-refresh still engages from the empty state
        // (PullToRefreshBox needs a scrollable child for the gesture).
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 40.dp)
    ) {
        Spacer(Modifier.weight(1f))
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.size(40.dp)
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Spacer(Modifier.weight(1f))
    }
}
