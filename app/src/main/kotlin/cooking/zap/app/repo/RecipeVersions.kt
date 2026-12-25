package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RecipeDeletion
import cooking.zap.app.nostr.RecipeFormats
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.OwnRecordRelays
import cooking.zap.app.relay.OwnRecords
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What an edit replaces: [version], and a deletion dated [deletedAt] if the member chose to
 * publish after one. Anything newer needs their answer first.
 */
data class Replaces(val version: NostrEvent, val deletedAt: Long = 0) {
    /** An edit has to be dated after this, or relays keep what it replaces. */
    val newestDate: Long get() = maxOf(version.created_at, deletedAt)
}

/**
 * Looks for a version of the member's own recipe that is newer than the one they are
 * editing, such as one saved on another device. Every publish replaces the whole recipe,
 * so without this the newer one would be gone.
 */
class RecipeVersions(
    relayPool: RelayPool,
    outboxRouter: OutboxRouter,
    private val eventRepo: EventRepository,
    userReadRelaysProvider: () -> List<String>,
    timeouts: OwnRecordReader.Timeouts = OwnRecordReader.Timeouts(),
) {
    sealed interface Found {
        /** Nothing newer. */
        data object Newest : Found
        data class Newer(val event: NostrEvent) : Found
        data class Deleted(val at: Long) : Found
        /** Can't tell. [silent]: the member's relays that connected but didn't answer. */
        data class NotChecked(val silent: Set<String> = emptySet()) : Found
    }

    private val reader = OwnRecordReader(relayPool, timeouts)
    private val relays =
        OwnRecordRelays(relayPool, outboxRouter, timeouts, setOf(RelayConfig.MEMBERS_RELAY), userReadRelaysProvider)

    /**
     * For opening the editor. Goes on once enough relays have answered: a slow one doesn't
     * keep the member waiting, because [beforePublishing] asks it again.
     * If [shown] isn't signed, any signed version is newer.
     */
    suspend fun beforeEditing(shown: NostrEvent): Found = check(shown) { own, allKnown ->
        val read = read(shown, own, skip = own.toSet())
        val from = if (shown.verifySignature()) shown else shown.copy(id = "", created_at = 0)
        newerThan(Replaces(from), read.copies.values, known(shown))
            ?: if (read.complete && allKnown) Found.Newest else Found.NotChecked()
    }

    /**
     * Waits for all of the member's relays. If one stays silent, this is [Found.NotChecked].
     *
     * @param silentBefore only when the member tapped Try again: the relays that were silent
     *   the first time. One of them is then ignored if it's the only one still silent and
     *   another relay has the version being replaced, or a newer one. Otherwise a dead relay
     *   would block publishing for good. What we accept: a newer version that only this relay
     *   has is replaced without a warning. Edits made in our apps also go to
     *   [RelayConfig.ARTICLES_RELAYS], which are asked too, so that should be rare.
     */
    suspend fun beforePublishing(replaces: Replaces, silentBefore: Set<String> = emptySet()): Found =
        check(replaces.version) { own, allKnown ->
            val read = read(replaces.version, own)
            newerThan(replaces, read.copies.values, known(replaces.version))
                ?: if (allKnown && isEnough(replaces, read, silentBefore)) Found.Newest
                else Found.NotChecked(read.silent.toSet())
        }

    private suspend fun check(of: NostrEvent, ask: suspend (own: List<String>, allKnown: Boolean) -> Found): Found =
        withContext(Dispatchers.Default) {
            try {
                val (own, allKnown) = relays.own("recipe-", of.pubkey)
                ask(own, allKnown).also { found ->
                    // So the recipe's own page shows it from now on.
                    if (found is Found.Newer && RecipeFormats.forEvent(found.event) != null) eventRepo.cacheEvent(found.event)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("RecipeVersions", "Couldn't check for a newer version", e)
                Found.NotChecked()
            }
        }

    private suspend fun read(of: NostrEvent, own: List<String>, skip: Set<String> = emptySet()) =
        reader.readBeforeWrite(
            "recipe-check-", of.pubkey, of.kind, RecipeParser.dTag(of),
            counted = own, also = relays.others() + RelayConfig.ARTICLES_RELAYS, skip = skip,
        )

    /** The newest version on this phone, which may not have reached a relay yet. Only a signed copy. */
    private fun known(of: NostrEvent) =
        eventRepo.findAddressableEvent(of.kind, of.pubkey, RecipeParser.dTag(of))?.takeIf { it.verifySignature() }

    companion object {
        /** Null when there's nothing newer than what [replaces] says. */
        internal fun newerThan(replaces: Replaces, copies: Collection<OwnRecords.Copy>, known: NostrEvent? = null): Found? {
            val newest = (copies.mapNotNull { it.event } + listOfNotNull(known))
                .fold(replaces.version) { a, b -> if (OwnRecordReader.isNewer(b, a)) b else a }
            val blanked = RecipeDeletion.isBlankedReplacement(newest)
            val deletedAt = maxOf(copies.maxOfOrNull { it.deletedAt } ?: 0, if (blanked) newest.created_at else 0)
            return when {
                newest.id != replaces.version.id && !blanked && newest.created_at > maxOf(deletedAt, replaces.deletedAt) ->
                    Found.Newer(newest)
                deletedAt > replaces.deletedAt && deletedAt >= replaces.version.created_at -> Found.Deleted(deletedAt)
                else -> null
            }
        }

        /** Whether the relays that answered are enough to go on. See [beforePublishing]. */
        internal fun isEnough(replaces: Replaces, read: OwnRecords, silentBefore: Set<String>): Boolean {
            if (read.silent.isEmpty()) return read.complete
            val silent = read.silent.singleOrNull()?.takeIf { it in silentBefore } ?: return false
            val anotherHasIt = read.copies.any { (url, copy) -> url != silent && copy.isUpToDate(replaces) }
            val others = read.reads.filter { it.url != silent }
            return anotherHasIt && (others.isEmpty() || OwnRecordReader.isComplete(others))
        }

        private fun OwnRecords.Copy.isUpToDate(replaces: Replaces): Boolean {
            if (replaces.deletedAt >= replaces.version.created_at) {
                return maxOf(deletedAt, event?.created_at ?: 0) >= replaces.deletedAt
            }
            return event != null && !OwnRecordReader.isNewer(replaces.version, event)
        }
    }
}
