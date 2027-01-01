package cooking.zap.app.mealplan

import cooking.zap.app.nostr.HiddenRecipes
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.repo.CookbookCovers
import cooking.zap.app.repo.RecipeBookmarkRepository.CookbookList
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Build Cheffy planning candidates from raw recipe events.
 *
 * Port of frontend `src/lib/services/recipeDiscoveryService.ts` (commit 8caef33)
 * for the **pure** half: event → candidate, tag/ingredient shaping, first-seen
 * merge, and the saved-coordinate fill (cache, then the network). Relay I/O
 * lives in `repo/MealPlanCandidateSource` so this module stays unit-testable
 * and [mealplan] does not grow a second recipe feed.
 *
 * Tags are read off the raw `t` values. [RecipeParser.Recipe.categories] is
 * the wrong source: it prefix-strips `zapcooking-*`, which deletes the
 * breakfast signal [SlotEligibility] keys on (`zapcooking-breakfast` →
 * `zapcooking breakfast` after normalize).
 */
object MealPlanCandidates {

    const val EXPLORE_LIMIT = 150
    /** Asked for, since most of the newest recipes may be held out of discovery. */
    const val EXPLORE_FETCH_LIMIT = 500
    const val MY_RECIPES_LIMIT = 200
    const val SAVED_NETWORK_CAP = 64
    const val SAVED_AT_ONCE = 8
    const val FETCH_TIMEOUT_MS = 8_000L

    private val META_TAGS = setOf("zapcooking", "nostrcooking")

    /** Web's SIMPLE leading-quantity strip — not [IngredientParser.parseIngredient]. */
    private val LEADING_QUANTITY = Regex(
        """^\d[\d\s/.\-¼½¾⅓⅔⅛⅜⅝⅞]*\s*(?:cups?|tbsp|tsp|oz|lbs?|g|kg|ml|l|cloves?|cans?|slices?)?\s+""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_BULLET = Regex("""^[-*•]\s+""")

    /**
     * Android-only wrapper: wire-shaped [recipe] plus a preview [image].
     * Phase 2's DTO mapper never sees [image] — only [recipe] is serialized.
     */
    data class Candidate(
        val recipe: MealPlanGeneration.RecipeCandidate,
        val image: String? = null,
    ) : SlotEligibility.Candidate {
        override val title: String get() = recipe.title
        override val tags: List<String> get() = recipe.tags
        val a: String get() = recipe.a
    }

    /**
     * What a search found. [incomplete] means some recipes couldn't be loaded, so none isn't an answer.
     *
     * [askRelays] is set when a saved list came only from the phone. It searches again after asking
     * relays for the list, for when nothing here fits: a relay may have a newer one.
     */
    data class Discovery(
        val candidates: List<Candidate>,
        val incomplete: Boolean = false,
        val askRelays: (suspend () -> Discovery)? = null,
    ) {
        /** At most [limit] candidates, also after [askRelays]. */
        fun take(limit: Int): Discovery =
            copy(candidates = candidates.take(limit), askRelays = askRelays?.let { ask -> suspend { ask().take(limit) } })
    }

    /**
     * Build a candidate from the RAW EVENT. Returns null when the coordinate
     * is malformed, hidden, or otherwise unusable. Does not consult
     * [RecipeParser.parse] for tags or ingredients.
     */
    fun candidateFromEvent(event: NostrEvent): Candidate? {
        val a = coordinateFromEvent(event) ?: return null
        val dTag = RecipeParser.dTag(event)
        val title = (
            firstTag(event, "title")
                ?: dTag.takeIf { it.isNotEmpty() }
                ?: "Recipe"
            ).take(MealPlanGeneration.MAX_TITLE_CHARS)
        val details = event.content.takeIf { it.isNotEmpty() }
            ?.let { RecipeParser.parseContent(it).details }
        val prep = firstTag(event, "prep_time") ?: details?.prepTime
        val cook = firstTag(event, "cook_time") ?: details?.cookTime
        val servings = firstTag(event, "servings") ?: details?.servings
        return Candidate(
            recipe = MealPlanGeneration.RecipeCandidate(
                a = a,
                title = title,
                tags = recipeTags(event),
                ingredients = ingredientsFromEvent(event),
                prepTime = prep?.takeIf { it.isNotEmpty() },
                cookTime = cook?.takeIf { it.isNotEmpty() },
                servings = servings?.takeIf { it.isNotEmpty() },
            ),
            image = firstTag(event, "image"),
        )
    }

    /** First-seen-by-coordinate merge. Later groups cannot replace an earlier hit. */
    fun mergeFirstSeen(groups: List<List<Candidate>>): List<Candidate> {
        val byA = LinkedHashMap<String, Candidate>()
        for (group in groups) {
            for (candidate in group) {
                if (candidate.a !in byA) byA[candidate.a] = candidate
            }
        }
        return byA.values.toList()
    }

    /**
     * Run [loaders] concurrently. A thrown loader degrades to empty and
     * incomplete rather than failing the whole run (web `discoverRecipesForPlanning` `all`).
     * [Discovery.askRelays] of the result runs only those loaders again that have one.
     */
    suspend fun mergeLoaders(loaders: List<suspend () -> Discovery>): Discovery =
        coroutineScope {
            val results = loaders.map { loader ->
                async {
                    try {
                        loader()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        Discovery(emptyList(), incomplete = true)
                    }
                }
            }.awaitAll()
            Discovery(
                candidates = mergeFirstSeen(results.map { it.candidates }),
                incomplete = results.any { it.incomplete },
                askRelays = if (results.all { it.askRelays == null }) null else suspend {
                    mergeLoaders(results.map { found -> found.askRelays ?: suspend { found } })
                },
            )
        }

    /**
     * Cache-first saved resolution with a **capped** network fill, [atOnce] lookups at a time.
     *
     * [cacheLookup] / [networkFetch] are injected so tests can assert call
     * counts without relays. Unresolved coordinates are dropped (no d-tag
     * fallback row — Cheffy cannot plan a recipe it has not read). One that
     * timed out, or whose [networkFetch] called `noAnswer`, makes the result
     * incomplete.
     */
    suspend fun resolveSaved(
        lists: List<CookbookList>,
        cacheLookup: suspend (kind: Int, author: String, dTag: String) -> NostrEvent?,
        networkFetch: suspend (kind: Int, author: String, dTag: String, noAnswer: () -> Unit) -> NostrEvent?,
        isUsable: (NostrEvent) -> Boolean = { true },
        networkCap: Int = SAVED_NETWORK_CAP,
        atOnce: Int = SAVED_AT_ONCE,
        timeoutMs: Long = FETCH_TIMEOUT_MS,
        onDrop: (String) -> Unit = {},
    ): Discovery {
        val coordinates = RecipePickerLogic.uniqueCoordinates(lists)
            .filter { MealPlanGeneration.isRecipeCoordinate(it) && !HiddenRecipes.isHidden(it) }
        if (coordinates.isEmpty()) return Discovery(emptyList())

        val byA = LinkedHashMap<String, Candidate>()
        val missing = mutableListOf<String>()
        for (a in coordinates) {
            val parsed = CookbookCovers.parseCoordinate(a) ?: continue
            val cached = cacheLookup(parsed.kind, parsed.author, parsed.dTag)
            val candidate = cached?.takeIf(isUsable)?.let { candidateFromEvent(it) }
            if (candidate != null) {
                byA[candidate.a] = candidate
            } else {
                missing.add(a)
            }
        }

        val toFetch = missing.take(networkCap)
        val answered = ConcurrentHashMap.newKeySet<String>()
        if (toFetch.isNotEmpty()) {
            val fetched = fetchLimited(toFetch, atOnce, timeoutMs) { a ->
                val parsed = CookbookCovers.parseCoordinate(a) ?: return@fetchLimited null
                var noAnswer = false
                val event = networkFetch(parsed.kind, parsed.author, parsed.dTag) { noAnswer = true }
                if (!noAnswer) answered.add(a)
                event?.takeIf(isUsable)?.let { candidateFromEvent(it) }
            }
            for (candidate in fetched) byA[candidate.a] = candidate
        }
        for (a in missing) {
            if (a !in byA) onDrop(a)
        }
        return Discovery(coordinates.mapNotNull { byA[it] }, incomplete = toFetch.any { it !in answered })
    }

    /**
     * At most [atOnce] in-flight [fetch] calls. The next one starts as soon as one ends, so a
     * slow one holds up only itself. Results that come back null are omitted (the caller logs
     * the drop).
     */
    suspend fun <T> fetchLimited(
        items: List<T>,
        atOnce: Int = SAVED_AT_ONCE,
        timeoutMs: Long = FETCH_TIMEOUT_MS,
        fetch: suspend (T) -> Candidate?,
    ): List<Candidate> = coroutineScope {
        val turns = Semaphore(atOnce.coerceAtLeast(1))
        items.map { item ->
            // The time limit starts with the lookup, not while it waits for its turn.
            async { turns.withPermit { withTimeoutOrNull(timeoutMs) { fetch(item) } } }
        }.awaitAll().filterNotNull()
    }

    internal fun recipeTags(event: NostrEvent): List<String> {
        val raw = event.tags.mapNotNull { tag ->
            if (tag.size < 2 || tag[0] != "t") return@mapNotNull null
            val value = tag[1].trim()
            if (value.isEmpty()) return@mapNotNull null
            // Exact equality on the lowercased value — never prefix match.
            // uniqueTrim stores tags lowercased, so a case-sensitive skip of
            // "zapcooking" would let "ZapCooking" slip through and be stored
            // as the meta tag we meant to drop. "zapcooking-breakfast" still
            // survives (it is not equal to "zapcooking").
            if (value.lowercase(Locale.ROOT) in META_TAGS) return@mapNotNull null
            value
        }
        return uniqueTrim(raw, MealPlanGeneration.MAX_TAGS_PER_CANDIDATE, lowercase = true)
    }

    internal fun ingredientsFromEvent(event: NostrEvent): List<String> {
        val tagged = mutableListOf<String>()
        for (tag in event.tags) {
            if (tag.isEmpty() || tag[0] != "ingredient") continue
            val value = when {
                tag.size >= 4 -> tag[3].ifEmpty { tag.getOrNull(1).orEmpty() }
                tag.size >= 2 -> tag[1]
                else -> ""
            }
            if (value.isNotEmpty()) tagged.add(value)
        }
        val lines = if (tagged.isNotEmpty()) {
            tagged
        } else if (event.content.isNotEmpty()) {
            IngredientParser.parseIngredientsFromRecipe(event.content).map { parsed ->
                parsed.name.ifBlank { parsed.originalText }
            }
        } else {
            emptyList()
        }
        return uniqueTrim(
            lines.map { stripQuantity(it) },
            MealPlanGeneration.MAX_INGREDIENTS_PER_CANDIDATE,
            lowercase = false,
        )
    }

    internal fun coordinateFromEvent(event: NostrEvent): String? {
        val dTag = RecipeParser.dTag(event)
        if (dTag.isEmpty() || event.pubkey.isEmpty()) return null
        if (HiddenRecipes.isHidden(event.kind, event.pubkey, dTag)) return null
        val a = "${event.kind}:${event.pubkey}:$dTag"
        return a.takeIf { MealPlanGeneration.isRecipeCoordinate(it) }
    }

    private fun firstTag(event: NostrEvent, name: String): String? =
        event.tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    private fun stripQuantity(line: String): String {
        val cleaned = line.replace(LEADING_BULLET, "").trim()
        return cleaned.replace(LEADING_QUANTITY, "").trim().ifEmpty { cleaned }
    }

    /**
     * Unique by lowercase key. [lowercase] true stores the lowercased form
     * (tags — eligibility is case-insensitive anyway); false keeps first-seen
     * original case (ingredients, matching web `uniqueTrim`).
     */
    internal fun uniqueTrim(values: List<String>, cap: Int, lowercase: Boolean): List<String> {
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<String>()
        for (raw in values) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val key = trimmed.lowercase(Locale.ROOT)
            if (key in seen) continue
            seen.add(key)
            val stored = (if (lowercase) key else trimmed).take(80)
            out.add(stored)
            if (out.size >= cap) break
        }
        return out
    }
}
