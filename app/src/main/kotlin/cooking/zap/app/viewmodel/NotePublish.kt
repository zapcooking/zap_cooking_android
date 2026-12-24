package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.PublishResult
import cooking.zap.app.repo.EventRepository
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Send a signed public note and, only if a relay took it, record it: the last step of the
 * composer's immediate publish and of a PoW-mined note ([PowManager]). Returns the number of relays sent to; 0 means nothing was
 * sent and nothing was recorded.
 *
 * [send] is tried once; if no relay was reachable, [reconnect] is asked to bring the write
 * relays back and [send] is tried once more. On success the note goes into the feed (so it
 * appears without waiting for the relay echo) and is announced on
 * [EventRepository.publishedEvents].
 *
 * Scheduled posts and private replies never come through here: the composer returns on each
 * of those before this call.
 */
internal suspend fun sendSignedNote(
    event: NostrEvent,
    eventRepo: EventRepository?,
    send: () -> Int,
    reconnect: suspend () -> Int,
    trackPublish: (eventId: String, sentCount: Int) -> Unit,
): Int {
    var sentCount = send()
    // If no relays were reachable, try reconnecting write relays and retry once
    if (sentCount == 0 && reconnect() > 0) sentCount = send()
    if (sentCount == 0) return 0
    trackPublish(event.id, sentCount)
    // Insert into feed so the note appears immediately without waiting for relay echo
    eventRepo?.addEvent(event)
    eventRepo?.announcePublished(event)
    return sentCount
}

/**
 * [sendSignedNote] for a recipe comment: it counts as sent, and shows under the recipe, only
 * once a relay says it took it. 0 means none did in time. Sending the same [event] again is
 * safe: a relay that already has it accepts it again.
 *
 * [forget] takes the comment back from relays that aren't connected, so one the cook was told
 * wasn't sent doesn't go out later.
 */
internal suspend fun sendRecipeComment(
    event: NostrEvent,
    eventRepo: EventRepository?,
    results: Flow<PublishResult>,
    send: () -> Int,
    reconnect: suspend () -> Int,
    trackPublish: (eventId: String, sentCount: Int) -> Unit,
    forget: () -> Unit,
    timeoutMs: Long = RECIPE_COMMENT_TIMEOUT_MS,
): Int = coroutineScope {
    // Listening before it's sent, so a quick answer isn't missed.
    val accepted = async(start = CoroutineStart.UNDISPATCHED) {
        withTimeoutOrNull(timeoutMs) { results.first { it.eventId == event.id && it.accepted } } != null
    }
    var sentCount = send()
    if (sentCount == 0 && reconnect() > 0) sentCount = send()
    if (sentCount == 0) {
        accepted.cancel()
        forget()
        return@coroutineScope 0
    }
    trackPublish(event.id, sentCount)
    if (!accepted.await()) {
        forget()
        return@coroutineScope 0
    }
    eventRepo?.addEvent(event)
    eventRepo?.announcePublished(event)
    sentCount
}

internal const val RECIPE_COMMENT_TIMEOUT_MS = 15_000L

/** A signed recipe comment no relay has taken yet, kept so that trying again can't post it twice. */
internal class UnsentComment(val event: NostrEvent, tags: List<List<String>>) {
    private val tags = said(tags)

    /** Whether the cook is sending the same words to the same place again. */
    fun isSame(pubkey: String, content: String, tags: List<List<String>>) =
        event.pubkey == pubkey && event.content == content && this.tags == said(tags)

    /** Relay hints can change between two tries. */
    private fun said(tags: List<List<String>>) = tags.map { tag ->
        if (tag[0].length == 1) tag.take(2) else tag
    }
}
