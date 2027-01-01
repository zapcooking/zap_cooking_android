package cooking.zap.app.repo

import android.content.SharedPreferences
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RecipeFormats
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Which stretches of the catalog this phone has fetched, so recipes between the
 * newest page and older stored ones aren't skipped.
 *
 * What is stored can't say that: a recipe opened from a link, or a catalog from
 * last week, leaves unfetched recipes above it. Saved after every page, so a fill
 * that stops partway carries on from there, even after the app is closed.
 */
@Serializable
internal data class RecipeFeedCoverage(
    /** Newest first. Two spans never touch: between them is a gap. */
    val spans: List<Span> = emptyList(),
    /** When the whole catalog was first covered. Null until then. */
    val completedAt: Long? = null,
    /** When a page first came back short while a relay was silent, so it may have missed some. */
    val doubtedAt: Long? = null,
) {
    /** `created_at` from [top] down to [bottom], both included. */
    @Serializable
    data class Span(val top: Long, val bottom: Long)

    /** Where the next older page starts. Below it is a gap, or nothing fetched yet. */
    val reached: Long? get() = spans.firstOrNull()?.bottom

    /** No gap between now and [floor], the oldest stored recipe. */
    fun isComplete(floor: Long?): Boolean = spans.size == 1 && spans[0].bottom <= (floor ?: Long.MAX_VALUE)

    /** `until` is inclusive, so the page after a span starts where it ends and joins it. */
    fun plus(top: Long, bottom: Long): RecipeFeedCoverage {
        var added = Span(maxOf(top, bottom), bottom)
        val apart = ArrayList<Span>()
        for (span in spans) {
            if (span.bottom <= added.top && added.bottom <= span.top) {
                added = Span(maxOf(added.top, span.top), minOf(added.bottom, span.bottom))
            } else {
                apart += span
            }
        }
        return copy(spans = (apart + added).sortedByDescending { it.top })
    }

    /** Nothing older than [floor] is stored any more, so it has to be fetched again. */
    fun without(olderThan: Long): RecipeFeedCoverage =
        copy(spans = spans.filter { it.top >= olderThan }.map { Span(it.top, maxOf(it.bottom, olderThan)) })

    /** With a gap at each of [dates]: what was fetched there isn't stored, so it's fetched again after a restart. */
    fun withGapsAt(dates: Collection<Long>): RecipeFeedCoverage = copy(
        spans = dates.toSet().fold(spans) { all, date ->
            all.flatMap { span ->
                if (date !in span.bottom..span.top) listOf(span)
                else listOf(Span(span.top, date + 1), Span(date - 1, span.bottom)).filter { it.top >= it.bottom }
            }
        },
    )

    /** A fill got all the way down. */
    fun completed(now: Long) = if (completedAt == null) copy(completedAt = now) else this

    /** Some of what this covers may have been missed. */
    fun doubted(now: Long) = if (doubtedAt == null) copy(doubtedAt = now) else this

    /**
     * What to go by at launch: the saved coverage, less whatever is no longer stored.
     * [floor] is null when no recipes are.
     */
    fun atLaunch(floor: Long?, now: Long): RecipeFeedCoverage = when {
        floor == null -> RecipeFeedCoverage()
        completedAt != null && now - completedAt > TRUSTED_SECONDS -> RecipeFeedCoverage()
        doubtedAt != null && now - doubtedAt > DOUBTED_SECONDS -> RecipeFeedCoverage()
        else -> without(floor)
    }

    companion object {
        /**
         * How long a finished catalog is trusted. Looking again finds recipes from a
         * relay that didn't answer, or that reached a relay late.
         */
        const val TRUSTED_SECONDS = 7 * 86_400L

        /** The same after a page that may have missed some. Not every launch: a relay can stay down. */
        const val DOUBTED_SECONDS = 3_600L
    }
}

/** What the Recipes feed keeps on the phone. Tests stand in for it. */
internal interface RecipeFeedStore {
    /** Every stored event of the recipe kinds, newest first. Reads the disk. */
    fun recipes(limit: Int): List<NostrEvent>
    /** Returns once they are stored. */
    fun store(events: List<NostrEvent>)
    var coverage: RecipeFeedCoverage
    /** Events older than this were deleted to save space, except the member's own. */
    val prunedBefore: Long
}

/** [RecipeFeedStore] over the event database and [prefs]. */
internal class PhoneRecipeFeedStore(
    private val eventRepo: EventRepository,
    private val prefs: SharedPreferences?,
) : RecipeFeedStore {
    override fun recipes(limit: Int): List<NostrEvent> {
        val persistence = eventRepo.eventPersistence ?: return emptyList()
        return RecipeFormats.active.flatMap { persistence.getEventsByKind(it.kind, limit) }
    }

    override fun store(events: List<NostrEvent>) {
        eventRepo.eventPersistence?.persistNow(events)
    }

    override var coverage: RecipeFeedCoverage
        get() = prefs?.getString(COVERAGE, null)
            ?.let { runCatching { Json.decodeFromString<RecipeFeedCoverage>(it) }.getOrNull() }
            ?: RecipeFeedCoverage()
        set(value) {
            val unsaved = eventRepo.eventPersistence?.unsaved?.dates(RecipeFormats.active.mapTo(HashSet()) { it.kind }).orEmpty()
            prefs?.edit()?.putString(COVERAGE, Json.encodeToString(value.withGapsAt(unsaved)))?.apply()
        }

    override val prunedBefore: Long get() = prefs?.getLong(PRUNED_BEFORE, 0L) ?: 0L

    companion object {
        const val PREFS_NAME = "recipe_feed"
        const val PRUNED_BEFORE = "pruned_before"
        private const val COVERAGE = "coverage"
    }
}
