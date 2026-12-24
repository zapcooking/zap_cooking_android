package cooking.zap.app.repo

import cooking.zap.app.mealplan.Schema
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** A save of a week that was signed and sent, and that no relay is known to have. */
data class SentPlan(val version: ListVersion, val plan: Schema.MealPlan)

/** A newer version of a week that the cook has to choose about. [deleted]: the week was deleted, and [plan] is empty. */
data class AskedAbout(val version: ListVersion, val plan: Schema.MealPlan, val deleted: Boolean = false)

/** One week with changes that no relay is known to have. */
data class UnsentPlan(
    val weekId: String,
    val mine: Schema.MealPlan,
    /** The version [mine] was changed from. Null when there was none. */
    val base: Schema.MealPlan?,
    val version: ListVersion,
    val sent: List<SentPlan>,
    /** What an older version of the app left here without knowing whether a relay had it. */
    val unchecked: Schema.MealPlan? = null,
    /**
     * Changes kept here before that couldn't be read when the week was changed again. Both
     * changed the same meal or note, so the cook has to choose.
     */
    val earlier: UnsentPlan? = null,
    /**
     * What the cook was choosing about. It may be gone from relays by the time they do: a save
     * from here that no relay confirmed can still replace it there.
     */
    val askedAbout: AskedAbout? = null,
    /** Only for [earlier]: [mine] is in the week already, and [askedAbout] is all that's left of it. */
    val onlyAsks: Boolean = false,
)

/**
 * What waits on the phone for one account, in an [UnsentGroceryStore] of its own.
 *
 * @param unchecked ids of the plans an older version of this app left on the phone. It counted
 * a save as done even when no relay had taken it, so these may never have been sent.
 */
data class UnsentPlans(val weeks: List<UnsentPlan> = emptyList(), val unchecked: Set<String> = emptySet()) {

    @Serializable
    private data class Stored(val weeks: List<StoredWeek> = emptyList(), val unchecked: Set<String> = emptySet())

    @Serializable
    private data class StoredWeek(
        val id: String,
        val mine: JsonObject,
        val base: JsonObject? = null,
        val at: Long = 0,
        val versionId: String = "",
        val sent: List<StoredSent> = emptyList(),
        val unchecked: JsonObject? = null,
        val earlier: StoredWeek? = null,
        // Read on its own, so that one that can't be read doesn't take the cook's changes with it.
        val askedAbout: JsonElement? = null,
        val onlyAsks: Boolean = false,
    )

    @Serializable
    private data class StoredSent(val at: Long, val versionId: String, val plan: JsonObject)

    @Serializable
    private data class StoredAsked(val at: Long, val versionId: String, val plan: JsonObject, val deleted: Boolean = false)

    fun encode(): String = json.encodeToString(
        Stored(weeks.map(::stored), unchecked),
    )

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        private fun stored(w: UnsentPlan): StoredWeek = StoredWeek(
            w.weekId, w.mine.json, w.base?.json, w.version.at, w.version.id,
            w.sent.map { StoredSent(it.version.at, it.version.id, it.plan.json) },
            w.unchecked?.json,
            w.earlier?.let(::stored),
            w.askedAbout?.let { json.encodeToJsonElement(StoredAsked(it.version.at, it.version.id, it.plan.json, it.deleted)) },
            w.onlyAsks,
        )

        private fun plan(w: StoredWeek): UnsentPlan = UnsentPlan(
            w.id, Schema.MealPlan(w.mine), w.base?.let(Schema::MealPlan), ListVersion(w.at, w.versionId),
            w.sent.map { SentPlan(ListVersion(it.at, it.versionId), Schema.MealPlan(it.plan)) },
            w.unchecked?.let(Schema::MealPlan),
            w.earlier?.let(::plan),
            w.askedAbout?.let(::asked),
            w.onlyAsks,
        )

        /** Null when it can't be read. Then the changes are checked against relays again, as any others are. */
        private fun asked(stored: JsonElement): AskedAbout? = try {
            json.decodeFromJsonElement<StoredAsked>(stored)
                .let { AskedAbout(ListVersion(it.at, it.versionId), Schema.MealPlan(it.plan), it.deleted) }
                // Throws for one that isn't a plan.
                .also { about -> about.plan.days.keys.forEach { about.plan.day(it) } }
        } catch (e: IllegalArgumentException) {
            null
        }

        /** Throws when [text] can't be read. */
        fun decode(text: String): UnsentPlans =
            json.decodeFromString<Stored>(text).let { UnsentPlans(it.weeks.map(::plan), it.unchecked) }
    }
}
