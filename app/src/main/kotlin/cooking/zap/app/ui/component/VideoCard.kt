package cooking.zap.app.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.ProfileData
import cooking.zap.app.nostr.toNpub
import cooking.zap.app.report.isIn
import cooking.zap.app.repo.EventRepository
import kotlinx.coroutines.delay

/**
 * The loaded body of a NIP-71 video card: poster (imeta `image`, blurhash
 * placeholder) with play affordance and duration pill, SHORT/VIDEO badge +
 * title, author footer. Mirrors the app's ArticleCard card shape.
 *
 * Two callers:
 * - [VideoEmbedCard] (below) after it resolves a `nostr:naddr…` embed;
 * - QuotedNote / PostCard when the event is already in hand.
 * The tap routes to the video reader via [onVideoClick]; regular 21/22
 * posts without a `d` tag have no coordinate and render without routing.
 */
@Composable
fun VideoCardContent(
    event: NostrEvent,
    profile: ProfileData? = null,
    onVideoClick: ((Int, String, String) -> Unit)? = null,
    onProfileClick: ((String) -> Unit)? = null
) {
    val hiddenHere by LocalReporter.current.reported.hidden.collectAsState()
    if (event.isIn(hiddenHere)) {
        ReportedNotice()
        return
    }

    val meta = remember(event.id) { Nip71.metadataOf(event) }
    val route = remember(event.id) { Nip71.coordinateOf(event) }

    Surface(
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onVideoClick != null && route != null) {
                    Modifier.clickable { onVideoClick(route.kind, route.pubkey, route.dTag) }
                } else Modifier
            )
    ) {
        Column {
            VideoPoster(meta)

            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (meta?.isShort == true) "SHORT" else "VIDEO",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier
                            .background(
                                MaterialTheme.colorScheme.primaryContainer,
                                RoundedCornerShape(4.dp)
                            )
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = meta?.title ?: "Video",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 6.dp)
                ) {
                    // The author name routes to the profile; the rest of the card
                    // opens the video via the surrounding clickable.
                    val displayName = profile?.displayString
                        ?: event.pubkey.toNpub().let { "${it.take(12)}...${it.takeLast(4)}" }
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (onProfileClick != null) {
                            Modifier.clickable { onProfileClick(event.pubkey) }
                        } else Modifier
                    )
                    Text(
                        text = " \u00b7 ${formatVideoTimestamp(meta?.publishedAt ?: event.created_at)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                }
            }
        }
    }
}

/**
 * Rich preview card for a NIP-71 video referenced inside note content via
 * `nostr:naddr1…`. State machine mirrors ArticleCard: resolve from the event
 * cache, fetch by coordinate on miss, loading state while in flight.
 */
@Composable
fun VideoEmbedCard(
    kind: Int,
    dTag: String,
    author: String,
    relayHints: List<String>,
    eventRepo: EventRepository,
    onVideoClick: ((Int, String, String) -> Unit)?,
    onProfileClick: ((String) -> Unit)?
) {
    val version by eventRepo.quotedEventVersion.collectAsState()
    val event = remember(kind, author, dTag, version) {
        eventRepo.findAddressableEvent(kind, author, dTag)
    }
    val profile = remember(author, version) { eventRepo.getProfileData(author) }

    // Fetch ladder (cross-client plan): hints + defaults first, then — if the
    // coordinate came back empty — one broader retry that adds
    // relay.divine.video (addressable kinds only). diVine videos are usually
    // absent from general relays, so without this the card would spin forever
    // on a cold cache. Conclude "not found" (tap to retry) after both passes.
    var loadTimedOut by remember(kind, author, dTag) { mutableStateOf(false) }
    LaunchedEffect(kind, author, dTag) {
        if (eventRepo.findAddressableEvent(kind, author, dTag) == null) {
            eventRepo.requestAddressableEvent(kind, author, dTag, relayHints)
            delay(6_000)
            if (eventRepo.findAddressableEvent(kind, author, dTag) == null) {
                eventRepo.retryAddressableEvent(kind, author, dTag, relayHints)
                delay(12_000)
            }
            if (eventRepo.findAddressableEvent(kind, author, dTag) == null) loadTimedOut = true
        }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        if (event == null && loadTimedOut) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        loadTimedOut = false
                        eventRepo.requestAddressableEvent(kind, author, dTag, relayHints)
                    }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(14.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Videocam,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Video not found — tap to retry",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else if (event == null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(14.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.width(14.dp).height(14.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Loading video...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            VideoCardContent(
                event = event,
                profile = profile,
                onVideoClick = onVideoClick,
                onProfileClick = onProfileClick
            )
        }
    }
}

@Composable
private fun VideoPoster(meta: Nip71.VideoMetadata?) {
    val posterUrl = meta?.primary?.thumbnailUrl
    val blurPainter = rememberMediaPlaceholderPainter(
        thumbhash = meta?.primary?.thumbhash,
        blurhash = meta?.primary?.blurhash,
        dimension = meta?.primary?.dim
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(posterAspect(meta?.primary?.dim))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
    ) {
        if (posterUrl != null) {
            AsyncImage(
                model = posterUrl,
                contentDescription = meta?.alt ?: meta?.title,
                contentScale = ContentScale.Crop,
                placeholder = blurPainter,
                modifier = Modifier.fillMaxSize()
            )
        }
        Icon(
            imageVector = Icons.Filled.PlayArrow,
            contentDescription = "Play",
            tint = Color.White.copy(alpha = 0.9f),
            modifier = Modifier
                .align(Alignment.Center)
                .size(44.dp)
        )
        if (meta?.duration != null) {
            Text(
                text = formatDuration(meta.duration),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }
}

/** imeta `dim` when usable; portrait sources clamp to 4:5, so a 9:16 short doesn't tower over the feed. */
private fun posterAspect(dim: String?): Float {
    val ratio = dim?.let {
        val w = it.substringBefore('x').toFloatOrNull()
        val h = it.substringAfter('x', "").toFloatOrNull()
        if (w != null && h != null && h > 0) w / h else null
    } ?: return 16f / 9f
    return maxOf(ratio, 4f / 5f)
}

fun formatDuration(seconds: Double?): String {
    val total = seconds?.toInt() ?: return ""
    return "%d:%02d".format(total / 60, total % 60)
}

private fun formatVideoTimestamp(epoch: Long): String {
    val diff = System.currentTimeMillis() - epoch * 1000
    if (diff < 0) return ""
    val seconds = diff / 1000
    val minutes = seconds / 60
    val hours = minutes / 60
    val days = hours / 24
    return when {
        seconds < 60 -> "${seconds}s"
        minutes < 60 -> "${minutes}m"
        hours < 24 -> "${hours}h"
        days < 7 -> "${days}d"
        else -> java.text.SimpleDateFormat("MMM d", java.util.Locale.US)
            .format(java.util.Date(epoch * 1000))
    }
}
