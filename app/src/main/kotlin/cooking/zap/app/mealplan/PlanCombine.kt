package cooking.zap.app.mealplan

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Puts the cook's changes on top of a newer version of a week, saved somewhere else.
 *
 * A week is compared one meal and one note at a time. The cook's changes are the difference
 * between `base`, the version they started from, and `mine`. Where only one side changed
 * something, that change is kept. Where both did, differently, the cook has to choose. Always
 * builds on the newer version, so whatever it holds that isn't compared here is kept.
 */
object PlanCombine {

    /** One meal, or the notes of a day ([slot] is null) or of the week ([day] is null too). */
    data class Spot(val day: String?, val slot: String?)

    data class Combined(
        /** Both sides' changes, with the cook's own in each of [conflicts]. */
        val mine: Schema.MealPlan,
        /** Both sides' changes, with the newer version's in each of [conflicts]. */
        val newer: Schema.MealPlan,
        /** Changed on both sides, differently. In the order they're shown. */
        val conflicts: List<Spot>,
        /** Whether [mine] and [newer] hold anything the newer version doesn't, and so have to be saved. */
        val mineChanged: Boolean,
        val newerChanged: Boolean,
    )

    /** A field of the week ([day] is null) or of a day, or a meal ([field] is null). */
    private data class Key(val day: String?, val slot: String?, val field: String?) {
        /** Null for a field this app doesn't know. */
        val spot: Spot? get() = if (this.field == null || this.field == NOTES) Spot(day, slot) else null
    }

    private const val NOTES = "notes"
    private const val SLOTS = "slots"
    private val OWN_FIELDS = setOf("schemaVersion", "week", "days", "createdAt", "updatedAt")

    private fun parts(plan: Schema.MealPlan): Map<Key, JsonElement> = buildMap {
        for ((field, value) in plan.json) if (field !in OWN_FIELDS) put(Key(null, null, field), value)
        for (day in plan.days.keys) {
            for ((field, value) in plan.day(day).orEmpty()) {
                if (field != SLOTS) put(Key(day, null, field), value)
                else (value as? JsonObject)?.forEach { (slot, meal) -> put(Key(day, slot, null), meal) }
            }
        }
    }.filterValues { !isNothing(it) }

    private fun isNothing(value: JsonElement) =
        value is JsonNull || (value is JsonPrimitive && value.isString && value.content.isBlank())

    /** What the cook would call the same. A recipe is its address: the title is only a copy of its name. */
    private fun comparable(value: JsonElement?): Any? = when (value) {
        null -> null
        is JsonPrimitive -> if (value.isString) value.content.trim() else value
        is JsonObject -> when ((value["type"] as? JsonPrimitive)?.contentOrNull) {
            "recipe" -> value.filterKeys { it != "title" }
            "text" -> value + ("text" to JsonPrimitive((value["text"] as? JsonPrimitive)?.contentOrNull?.trim()))
            else -> value
        }
        else -> value
    }

    private fun same(a: JsonElement?, b: JsonElement?) = comparable(a) == comparable(b)

    /**
     * @param sent saves from this phone that no relay confirmed. One can reach a relay anyway,
     * so what it held there isn't somebody else's change.
     */
    fun combine(
        base: Schema.MealPlan,
        mine: Schema.MealPlan,
        newer: Schema.MealPlan,
        sent: List<Schema.MealPlan> = emptyList(),
    ): Combined {
        val was = parts(base)
        val here = parts(mine)
        val there = parts(newer)
        val before = sent.map(::parts)

        val apply = LinkedHashMap<Key, JsonElement?>()
        val both = LinkedHashMap<Key, JsonElement?>()
        for (key in here.keys + was.keys + before.flatMap { it.keys }) {
            val (b, m, t) = Triple(was[key], here[key], there[key])
            if (same(m, t)) continue
            val changedThere = !same(t, b)
            val isOurs = changedThere && before.any { same(it[key], t) }
            // The same as at the start, but a save in between said otherwise: changed back.
            if (same(m, b) && !isOurs) continue
            when {
                !changedThere || isOurs -> apply[key] = m
                // Nobody can be asked about a field this app doesn't know, and nobody changed it here.
                key.spot != null -> both[key] = m
            }
        }
        return Combined(
            mine = with(newer, apply + both),
            newer = with(newer, apply),
            conflicts = both.keys.mapNotNull { it.spot }.sortedWith(compareBy(::order)),
            mineChanged = apply.isNotEmpty() || both.isNotEmpty(),
            newerChanged = apply.isNotEmpty(),
        )
    }

    /** By day, a day's notes after its meals, and the week's notes last. */
    private fun order(spot: Spot): Int {
        if (spot.day == null) return Int.MAX_VALUE
        val slot = Schema.SLOT_KEYS.indexOf(spot.slot).let { if (it < 0) Schema.SLOT_KEYS.size else it }
        return Schema.DAY_KEYS.indexOf(spot.day) * (Schema.SLOT_KEYS.size + 1) + slot
    }

    private fun JsonObject.put(key: String, value: JsonElement?) =
        JsonObject(if (value == null) this - key else this + (key to value))

    private fun with(plan: Schema.MealPlan, changes: Map<Key, JsonElement?>): Schema.MealPlan {
        var root = plan.json
        for ((key, value) in changes) {
            if (key.day == null) {
                root = root.put(key.field!!, value)
                continue
            }
            val days = root["days"] as? JsonObject ?: JsonObject(emptyMap())
            val day = days[key.day] as? JsonObject ?: JsonObject(emptyMap())
            val changed = if (key.field != null) day.put(key.field, value) else {
                val slots = (day[SLOTS] as? JsonObject ?: JsonObject(emptyMap())).put(key.slot!!, value)
                day.put(SLOTS, slots.takeIf { it.isNotEmpty() })
            }
            root = root.put("days", days.put(key.day, changed))
        }
        return Schema.MealPlan(root)
    }
}
