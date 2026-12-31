package cooking.zap.app.nostr

/**
 * Parses a zap.cooking recipe — a NIP-23 long-form event (`kind 30023`)
 * tagged `#t zapcooking` (or legacy `nostrcooking`) — into the structured
 * fields the recipe UI needs.
 *
 * The content body is a fixed Markdown shape authored by the zap.cooking
 * web editor. This follows the frontend's `src/lib/recipeValidator.ts`
 * (`parseMarkdownForEditing` and `validateMarkdownTemplate`) and
 * `src/lib/recipe/sections.ts`: the same sections, the same emoji field
 * labels, the same leniency, and the same names of parts
 * (`### For the sauce`, frontend #1192).
 *
 * Drift confirmed against live events (Step 0, ZAPCOOKING_ANDROID_BUILD.md
 * §Phase 1) and handled here:
 *  - `published_at` tag is **optional** — absent on every live `zapcooking`
 *    event, present on legacy `nostrcooking`. [publishedAt] falls back to
 *    the event's `created_at`.
 *  - `## Details` prep/cook/servings are **all optional and free-text**
 *    (no normalized units, e.g. "10", "30min", "45 minutes + proofing").
 *    Each is a nullable raw string; absent fields stay null.
 *  - `## Directions` may contain section-header pseudo-steps
 *    (e.g. "1. Tangzhong:") — the frontend keeps these as flat steps, so
 *    do we.
 *
 * Pure JVM (regex + string ops only), so it unit-tests hermetically
 * against a real fetched event — see `RecipeParserTest`.
 */
object RecipeParser {

    /** NIP-23 long-form kind used for recipes. */
    const val RECIPE_KIND = 30023

    /**
     * Root `#t` tags that mark a long-form event as a recipe.
     * `zapcooking` is current; `nostrcooking` is the legacy tag — support
     * both (build doc §1).
     */
    val RECIPE_HASHTAGS = listOf("zapcooking", "nostrcooking")

    /** Free-text recipe timings — each optional, never assumed numeric. */
    data class RecipeDetails(
        val prepTime: String? = null,
        val cookTime: String? = null,
        val servings: String? = null,
    ) {
        val isEmpty: Boolean get() = prepTime == null && cookTime == null && servings == null
    }

    /** The name of a part, such as "For the sauce", shown above the item at [before]. */
    data class PartName(val before: Int, val name: String)

    /**
     * Text of a recipe the edit form has no field for, such as `## Notes` or a line before
     * the first heading. [after] is the section it follows, or empty at the start. [inside]
     * is for lines in Details itself, such as "Total time".
     */
    data class OtherSection(val after: String, val text: String, val inside: Boolean = false)

    /**
     * The structured Markdown body, mirroring the frontend `MarkdownTemplate`.
     *
     * [ingredients] and [directions] are only ingredients and steps, for everything that
     * counts, scales, cooks or buys them. The names of parts are beside them, for the page.
     *
     * [ingredientLines] and [directionLines] are the same lists as the edit form has them,
     * each name in its place as `### For the sauce`. [RecipeSerializer] writes these, so
     * change them together with the lists: [scaleIngredients] does.
     *
     * [otherSections] is only there after [parseForEditing], for the serializer to put back.
     */
    data class RecipeContent(
        val chefNotes: String? = null,
        val details: RecipeDetails = RecipeDetails(),
        val ingredients: List<String> = emptyList(),
        val directions: List<String> = emptyList(),
        val additionalMarkdown: String? = null,
        val ingredientNames: List<PartName> = emptyList(),
        val directionNames: List<PartName> = emptyList(),
        val ingredientLines: List<String> = ingredients,
        val directionLines: List<String> = directions,
        val otherSections: List<OtherSection> = emptyList(),
    ) {
        /** Every ingredient through [scale], and the names of parts as they are. */
        fun scaleIngredients(scale: (String) -> String): RecipeContent = copy(
            ingredients = ingredients.map(scale),
            ingredientLines = ingredientLines.map { if (partName(it) == null) scale(it) else it },
        )
    }

    private val PART_NAME = Regex("^#{3,6}\\s+(\\S.*)$")

    /**
     * The name of a part, such as "For the sauce". It's a line of its own, `### For the sauce`,
     * above the first ingredient or step of that part. Null for any other line: "#10 can" and
     * "# Note" aren't names.
     */
    fun partName(line: String): String? = PART_NAME.find(line.trim())?.groupValues?.get(1)

    /** A body from the edit form's lines, where a name is typed as `### For the sauce`. */
    fun contentFromLines(
        chefNotes: String?,
        details: RecipeDetails,
        ingredientLines: List<String>,
        directionLines: List<String>,
        additionalMarkdown: String?,
        otherSections: List<OtherSection> = emptyList(),
    ): RecipeContent {
        val ingredients = ItemList()
        ingredientLines.forEach { ingredients.addNameOrItem(it) }
        val directions = stepsFrom(directionLines)
        return RecipeContent(
            chefNotes = chefNotes,
            details = details,
            ingredients = ingredients.items,
            directions = directions.items,
            additionalMarkdown = additionalMarkdown,
            ingredientNames = ingredients.names,
            directionNames = directions.names,
            ingredientLines = ingredients.lines,
            directionLines = directions.lines,
            otherSections = otherSections,
        )
    }

    /** One of the two lists while it's read. */
    private class ItemList {
        val items = mutableListOf<String>()
        val names = mutableListOf<PartName>()
        val lines = mutableListOf<String>()

        fun addItem(text: String) {
            items.add(text)
            lines.add(text)
        }

        fun addNameOrItem(line: String) {
            val name = partName(line) ?: return addItem(line)
            names.add(PartName(items.size, name))
            lines.add(line)
        }
    }

    /**
     * Steps and the names above them. A name with no steps of its own stays a step, without
     * the `#`s: some cooks write every step as a heading.
     */
    private fun stepsFrom(lines: List<String>): ItemList {
        val out = ItemList()
        val names = lines.map { partName(it) }
        lines.forEachIndexed { i, line ->
            val name = names[i]
            if (name != null && i + 1 < lines.size && names[i + 1] == null) {
                out.names.add(PartName(out.items.size, name))
            } else {
                out.items.add(name ?: line)
            }
            out.lines.add(line)
        }
        return out
    }

    /** A fully-resolved recipe: addressable coordinates, tags, parsed body. */
    data class Recipe(
        val id: String,
        /** Author pubkey (hex) — the `author` half of the `naddr` coordinate. */
        val author: String,
        /** Addressable `d` identifier — the `dTag` half of the coordinate. */
        val dTag: String,
        val title: String?,
        /**
         * Every `image` tag value, in event order — the web writes one `image`
         * tag per photo with no limit (`create/+page.svelte:353-356`,
         * `MediaUploader.svelte` `limit = 0`), so a recipe routinely carries
         * several and the first is the cover.
         *
         * This is a **list, not a single cover**, because the edit path
         * re-serializes a recipe from this model: a `String?` cover would make
         * "fix a typo" publish one `image` tag and silently delete every other
         * photo. A model that is lossy about a tag is a deletion of that tag
         * the moment anything writes the model back out.
         */
        val images: List<String>,
        val summary: String?,
        /** `published_at` if present, else the event `created_at` (epoch seconds). */
        val publishedAt: Long,
        /** Every `#t` value on the event, verbatim. */
        val hashtags: List<String>,
        /**
         * Display categories derived from the `<root>-<category>` tag
         * convention (e.g. `zapcooking-italian` -> `italian`), excluding the
         * root tag itself and the per-recipe `<root>-<dTag>` slug tag.
         */
        val categories: List<String>,
        val content: RecipeContent,
    ) {
        /** Cover photo — the first `image` tag, or null when the recipe has none. */
        val image: String? get() = images.firstOrNull()
    }

    /**
     * True when [event] is a long-form recipe. A NIP-23 `kind 30023` is a
     * recipe ONLY IF it carries a recipe root `#t` tag AND its content has the
     * recipe-template shape ([isRecipeContent]).
     *
     * The tag alone is NOT sufficient: recipes and plain long-form articles
     * share `kind 30023`, and an article that merely carries `#t zapcooking`
     * would otherwise leak into the recipe feed. The web drops these by running
     * the editor's save-time guard `validateMarkdownTemplate` on every event;
     * mirroring that content gate here is what keeps articles out — see
     * [validateMarkdownTemplate].
     */
    fun isRecipe(event: NostrEvent): Boolean =
        event.kind == RECIPE_KIND &&
            tagValues(event, "t").any { it in RECIPE_HASHTAGS } &&
            isRecipeContent(event.content)

    /**
     * True when [markdown] has the recipe-template structure — i.e.
     * [validateMarkdownTemplate] accepts it. This is the content-shape half of
     * [isRecipe] and the single shared gate every recipe-feed path funnels
     * through (via `RecipeFormats.forEvent` -> `Nip23RecipeFormat.matches`).
     */
    fun isRecipeContent(markdown: String): Boolean =
        validateMarkdownTemplate(markdown) is TemplateValidation.Valid

    /**
     * The original publication moment: `published_at` when the event carries
     * it, else the event's own `created_at`.
     *
     * Public because the **edit** path needs it off the original event to write
     * it back (an edit republishes with a fresh `created_at`, so without this
     * the fallback below would silently re-date the recipe to the edit time).
     */
    fun publishedAt(event: NostrEvent): Long =
        firstTagValue(event, "published_at")?.toLongOrNull() ?: event.created_at

    /**
     * The addressable `d` identifier, empty when absent (NIP-01 treats a missing
     * `d` as `""`). Public for the same reason as [publishedAt]: the edit path
     * reads it off the original event, not off a re-parsed model.
     */
    fun dTag(event: NostrEvent): String = firstTagValue(event, "d") ?: ""

    /** Resolve a recipe event into [Recipe]. Does not validate it is a recipe. */
    fun parse(event: NostrEvent): Recipe {
        val hashtags = tagValues(event, "t")
        val dTag = dTag(event)

        return Recipe(
            id = event.id,
            author = event.pubkey,
            dTag = dTag,
            title = firstTagValue(event, "title"),
            images = tagValues(event, "image"),
            summary = firstTagValue(event, "summary"),
            publishedAt = publishedAt(event),
            hashtags = hashtags,
            categories = deriveCategories(hashtags, dTag),
            content = parseContent(event.content),
        )
    }

    // ---- Markdown body parsing (port of parseMarkdownForEditing) ----------

    // Emoji-prefixed Details fields. The live bytes are irregular: ⏲️ Prep is
    // U+23F2 + U+FE0F and 🍽️ Servings is U+1F37D + U+FE0F (variation selector
    // present), but 🍳 Cook is bare U+1F373 (no selector). Each pattern is the
    // base emoji followed by `️?` — a trailing U+FE0F made OPTIONAL — and `\s*`
    // for the gap, so this is a strict SUPERSET of the frontend's single
    // authored-glyph + single-space regex: it matches everything the editor
    // emits, and also survives a client that strips the selector or pads the
    // space. (Cook keeps an optional selector too; harmless, and symmetric.)
    private val PREP_TIME = Regex("⏲️?\\s*Prep time[:\\s]+([^\\n]+)", RegexOption.IGNORE_CASE)
    private val COOK_TIME = Regex("🍳️?\\s*Cook time[:\\s]+([^\\n]+)", RegexOption.IGNORE_CASE)
    private val SERVINGS = Regex("🍽️?\\s*Servings[:\\s]+([^\\n]+)", RegexOption.IGNORE_CASE)

    private val NUMBERED_STEP = Regex("^(\\d+)\\.\\s*(.+)$")

    /** What the recipe page shows: the first plain section of each name. */
    fun parseContent(markdown: String): RecipeContent = read(markdown, everything = false)

    /**
     * Everything in the recipe, for text that is published again: repeated sections and ones
     * with a longer heading are joined, and what has no field is in
     * [RecipeContent.otherSections].
     */
    fun parseForEditing(markdown: String): RecipeContent = read(markdown, everything = true)

    private fun read(markdown: String, everything: Boolean): RecipeContent {
        val sections = sectionsOf(markdown)
        fun body(name: String): String {
            val found = sections.filter { it.name == name }
            return (if (everything) found else found.filter { it.plain }.take(1))
                .map { (if (it.plain) it.body else "### ${it.heading}\n${it.body}").trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")
        }
        val details = body("Details")
        val ingredients = parseIngredients(body("Ingredients"))
        val directions = parseDirections(body("Directions"), everyLine = everything)
        return RecipeContent(
            chefNotes = body("Chef's notes").takeIf { it.isNotEmpty() },
            details = parseDetails(details),
            ingredients = ingredients.items,
            directions = directions.items,
            additionalMarkdown = body("Additional Resources").takeIf { it.isNotEmpty() },
            ingredientNames = ingredients.names,
            directionNames = directions.names,
            ingredientLines = ingredients.lines,
            directionLines = directions.lines,
            otherSections = if (everything) otherSections(sections, details) else emptyList(),
        )
    }

    private fun otherSections(sections: List<Section>, details: String): List<OtherSection> = buildList {
        // All three are found before any is removed: an empty one takes in the line below it.
        val lines = listOf(PREP_TIME, COOK_TIME, SERVINGS).mapNotNull { it.find(details)?.value }
            .fold(details) { rest, field -> rest.replaceFirst(field, "") }
            .split('\n').filterNot { EMPTY_BULLET.matches(it) }.joinToString("\n").trim()
        if (lines.isNotEmpty()) add(OtherSection("Details", lines, inside = true))
        var after = ""
        for (section in sections) {
            if (section.name != null) after = section.name
            else if (section.text.isNotBlank()) add(OtherSection(after, section.text.trim()))
        }
    }
    private val EMPTY_BULLET = Regex("\\s*[-*]\\s*")

    private fun parseDetails(body: String): RecipeDetails {
        return RecipeDetails(
            prepTime = PREP_TIME.find(body)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() },
            cookTime = COOK_TIME.find(body)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() },
            servings = SERVINGS.find(body)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    private fun parseIngredients(body: String): ItemList {
        val out = ItemList()
        for (line in body.split('\n')) {
            val t = line.trim()
            when {
                t.isEmpty() -> Unit
                t.startsWith("- ") || t.startsWith("* ") -> out.addItem(t.substring(2).trim())
                // "#10 can" is an ingredient. Any other `#` line isn't shown, but the edit
                // form has it, so that saving doesn't delete it.
                partName(t) == null && t.startsWith("#") && t.getOrNull(1) !in '0'..'9' -> out.lines.add(t)
                // Lenient: any other line is an ingredient, unstripped (as the frontend does).
                else -> out.addNameOrItem(t)
            }
        }
        return out
    }

    private fun parseDirections(body: String, everyLine: Boolean): ItemList {
        val out = mutableListOf<String>()
        // As in [validateMarkdownTemplate]: after a `#`, every line of a recipe counts.
        var keep = everyLine
        for (line in body.split('\n')) {
            val t = line.trim()
            val numbered = NUMBERED_STEP.find(t)
            when {
                numbered != null -> out.add(numbered.groupValues[2].trim())
                t.startsWith("- ") -> out.add(t.substring(2).trim())
                // Lenient fallback for substantial unmarked lines.
                t.isNotEmpty() && (t.startsWith("#") || keep || t.length > 10) -> out.add(t)
            }
            if ('#' in line) keep = true
        }
        return stepsFrom(out)
    }

    // ---- Tag helpers ------------------------------------------------------

    /**
     * `<root>-<category>` tags minus the root and the per-recipe
     * `<root>-<dTag>` slug, with the root prefix stripped for display.
     */
    private fun deriveCategories(hashtags: List<String>, dTag: String): List<String> {
        val root = hashtags.firstOrNull { it in RECIPE_HASHTAGS } ?: return emptyList()
        val slugTag = "$root-$dTag"
        val prefix = "$root-"
        return hashtags
            .filter { it != root && it != slugTag && it.startsWith(prefix) }
            .map { it.removePrefix(prefix) }
    }

    private fun firstTagValue(event: NostrEvent, name: String): String? =
        event.tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)

    private fun tagValues(event: NostrEvent, name: String): List<String> =
        event.tags.filter { it.size >= 2 && it[0] == name }.map { it[1] }

    // ---- Sections (port of withSectionHeadings and splitSections) ---------

    private val SECTION_NAMES = listOf("Chef's notes", "Details", "Ingredients", "Directions", "Additional Resources")
    private val INDENTED_HEADING = Regex("^ {1,3}(?=## )", RegexOption.MULTILINE)
    private val SECTION_START = Regex("^(?=## )", RegexOption.MULTILINE)
    private val HEADING_LINE_OPTIONS = setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)
    private val HEADINGS = SECTION_NAMES.associateWith { Regex("^## $it", HEADING_LINE_OPTIONS) }
    private val SMALLER_HEADINGS = SECTION_NAMES.associateWith {
        Regex("^[ \\t]*#{2,6} (?=$it[A-Za-z ']*$)", HEADING_LINE_OPTIONS)
    }

    /** A piece of [splitSections]. The heading is empty for what comes before the first one. */
    private class Section(val text: String) {
        private val hasHeading = text.startsWith("## ")
        val heading = if (hasHeading) text.substringBefore('\n').drop(3).trim() else ""
        var body = if (hasHeading) text.substringAfter('\n', "") else text
        // Cheffy sometimes writes `## Chef's notes (optional)`.
        private val title = heading.lowercase().replace(OPTIONAL_NOTES, "$1")

        /** The section the app takes it for. Its heading may say more: "Ingredients for the sauce". */
        val name: String? =
            if (PLAIN_HEADING.matches(title)) SECTION_NAMES.find { title.startsWith(it.lowercase()) } else null

        /** The heading is just that name. */
        val plain = title == name?.lowercase()
    }
    private val OPTIONAL_NOTES = Regex("^(chef's notes)\\s*\\(optional\\)$")
    private val PLAIN_HEADING = Regex("[a-z\\s']+")

    /**
     * The sections to read. Cooks type `## ` headings of their own in the two free-text
     * fields: right after one of those, a heading the app doesn't know is still part of it.
     */
    private fun sectionsOf(markdown: String): List<Section> {
        val out = mutableListOf<Section>()
        for (section in splitSections(markdown).map { Section(it) }) {
            val field = out.lastOrNull()?.takeIf { it.name == "Chef's notes" || it.name == "Additional Resources" }
            if (field != null && section.name == null && section.heading.isNotEmpty()) {
                field.body = "${field.body.trimEnd()}\n\n## ${section.heading}\n${section.body}"
            } else {
                out.add(section)
            }
        }
        return out
    }

    /**
     * A recipe's text cut at each `## ` that starts a line. A section ends only at the next
     * one, so any other `#` inside it is just text. What comes before the first is included.
     *
     * Some recipes use smaller or indented headings (`### Directions`). Those count as
     * sections only when the recipe has no `## Ingredients` or no `## Directions`, and only
     * for a name that has no `## ` heading of its own.
     */
    private fun splitSections(markdown: String): List<String> {
        var text = markdown.replace(INDENTED_HEADING, "")
        val missing = SECTION_NAMES.filterNot { HEADINGS.getValue(it).containsMatchIn(text) }
        if ("Ingredients" in missing || "Directions" in missing) {
            missing.forEach { text = text.replace(SMALLER_HEADINGS.getValue(it), "## ") }
        }
        return text.split(SECTION_START)
    }

    // ---- Strict recipe-template validation (port of validateMarkdownTemplate) ----

    /**
     * Result of [validateMarkdownTemplate]: either the parsed [template] when the
     * markdown has the recipe-template shape, or a human-readable [reason] string
     * when it does not. Mirrors the web's `MarkdownTemplate | string` return.
     */
    sealed interface TemplateValidation {
        data class Valid(val template: RecipeContent) : TemplateValidation
        data class Invalid(val reason: String) : TemplateValidation
    }

    /** The heading of a section the validator reads. **Case-sensitive**, as on the web. */
    private val TEMPLATE_HEADING = Regex("^## [A-Za-z\\s']+\\n")
    private val LEADING_STEP_NUMBER = Regex("^\\d+\\.")
    private val LEADING_DIGITS = Regex("^\\d+")

    // Exact Details field labels the web compares with `===`. The live bytes are
    // irregular: ⏲️ Prep carries U+FE0F and 🍽️ Servings carries U+FE0F, but
    // 🍳 Cook is the bare glyph (no selector). Matched verbatim — these gate only
    // the optional Details block, not the recipe/article decision.
    private const val PREP_KEY = "- ⏲️ Prep time"
    private const val COOK_KEY = "- 🍳 Cook time"
    private const val SERVINGS_KEY = "- 🍽️ Servings"

    /**
     * Strict recipe-template validator — a byte-faithful port of the web editor's
     * save-time guard `validateMarkdownTemplate` (`src/lib/parser.ts`). The web
     * runs this BEFORE publishing, so every real zap.cooking recipe already
     * satisfies it; porting it (rather than inventing a stricter rule) is what
     * keeps Android from over-rejecting genuine recipes — if the web shipped it,
     * this accepts it.
     *
     * Acceptance rule, identical to the web:
     *  - the body must contain at least one `## ` section ([TEMPLATE_HEADING]);
     *  - any `## Directions` must be a 1-based, strictly +1 incrementing ordered
     *    list (a prose "Directions" section is rejected), up to its first `#`.
     *    Recipes have been published with anything after one, so refusing them
     *    would hide them;
     *  - after parsing there must be **at least one ingredient AND at least one
     *    direction**.
     *
     * Unlike the lenient [parseContent], ingredient/direction lines are matched
     * against the **raw** (un-trimmed) line exactly as the web does.
     */
    fun validateMarkdownTemplate(markdown: String): TemplateValidation {
        var chefNotes: String? = null
        var prepTime = ""
        var cookTime = ""
        var servings = ""
        val ingredients = mutableListOf<String>()
        val directions = mutableListOf<String>()
        var additionalMarkdown: String? = null

        val sections = splitSections(markdown).filter { TEMPLATE_HEADING.containsMatchIn(it) }
        if (sections.isEmpty()) return TemplateValidation.Invalid("Sections are missing.")

        for (section in sections) {
            when {
                section.startsWith("## Chef's notes") -> {
                    val notes = section.substringAfter("## Chef's notes").trim()
                    if (notes.length > 99999) {
                        return TemplateValidation.Invalid("Chef's notes exceed character limit.")
                    }
                    chefNotes = notes
                }

                section.startsWith("## Details") -> {
                    for (line in section.split("\n").drop(1)) {
                        // JS destructures `const [key, value] = line.split(': ')` —
                        // value is the SECOND segment (null when no ": " present).
                        val parts = line.split(": ")
                        val key = parts[0]
                        val value = parts.getOrNull(1) ?: continue
                        when (key) {
                            PREP_KEY -> {
                                if (value.length > 999) return TemplateValidation.Invalid("Prep time exceeds character limit.")
                                prepTime = value
                            }
                            COOK_KEY -> {
                                if (value.length > 999) return TemplateValidation.Invalid("Cook time exceeds character limit.")
                                cookTime = value
                            }
                            SERVINGS_KEY -> {
                                if (value.length > 999) return TemplateValidation.Invalid("Servings exceed character limit.")
                                servings = value
                            }
                        }
                    }
                }

                section.startsWith("## Ingredients") -> {
                    // Raw line, not trimmed.
                    for (line in section.split("\n").drop(1)) {
                        if (line.startsWith("- ")) {
                            val ingredient = line.substring(2).trim()
                            if (ingredient.length > 9999) return TemplateValidation.Invalid("An ingredient exceeds the character limit.")
                            ingredients.add(ingredient)
                        }
                    }
                }

                section.startsWith("## Directions") -> {
                    var prevStepNumber = 0L
                    var strict = true
                    for (line in section.split("\n").drop(1)) {
                        val step = LEADING_STEP_NUMBER.find(line)
                        if (step != null) {
                            // parseInt of the leading digits; overflow can't equal
                            // prev+1, so it falls through to the order-error like JS.
                            val stepNumber = LEADING_DIGITS.find(line)!!.value.toLongOrNull() ?: Long.MAX_VALUE
                            if (strict && stepNumber != prevStepNumber + 1) {
                                return TemplateValidation.Invalid("Directions are not in the correct ordered list format.")
                            }
                            val stepDescription = line.substring(step.range.last + 1).trim()
                            if (stepDescription.length > 9999) return TemplateValidation.Invalid("A step in the directions exceeds the character limit.")
                            directions.add(stepDescription)
                            prevStepNumber = stepNumber
                        } else if (line.trim().isNotEmpty()) {
                            if (strict && !line.trim().startsWith("#")) {
                                return TemplateValidation.Invalid("Directions are not in the correct ordered list format.")
                            }
                            directions.add(line.trim())
                        }
                        if ('#' in line) strict = false
                    }
                }

                section.startsWith("## Additional Resources") -> {
                    additionalMarkdown = section.substringAfter("## Additional Resources").trim()
                }
            }
        }

        if (directions.size < 1 || ingredients.size < 1) {
            return TemplateValidation.Invalid("Directions and/or ingredients list too short.")
        }

        return TemplateValidation.Valid(
            contentFromLines(
                chefNotes = chefNotes?.takeIf { it.isNotEmpty() },
                details = RecipeDetails(
                    prepTime = prepTime.takeIf { it.isNotEmpty() },
                    cookTime = cookTime.takeIf { it.isNotEmpty() },
                    servings = servings.takeIf { it.isNotEmpty() },
                ),
                ingredientLines = ingredients,
                directionLines = directions,
                additionalMarkdown = additionalMarkdown?.takeIf { it.isNotEmpty() },
            )
        )
    }
}
