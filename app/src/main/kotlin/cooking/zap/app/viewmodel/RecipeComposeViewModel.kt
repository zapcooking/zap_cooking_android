package cooking.zap.app.viewmodel

import android.content.ContentResolver
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.RecipeFormats
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.repo.BlossomRepository
import cooking.zap.app.repo.RecipePublisher
import cooking.zap.app.repo.RecipeVersions
import cooking.zap.app.repo.Replaces
import cooking.zap.app.ui.util.MediaCompressor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Backs [cooking.zap.app.ui.screen.RecipeComposeScreen] — authoring a recipe
 * from scratch and publishing it as a kind-30023 event via the proven 2.2
 * spine ([RecipePublisher]), the same path Sous Chef Publish uses (concern:
 * recipe-compose).
 *
 * Form fields mirror the web `/create` order: title, categories, summary,
 * chef's notes, prep/cook/servings, ingredients, directions, photos,
 * additional resources. Images are uploaded to Blossom **as they're picked**;
 * publish is blocked until every upload has resolved (no half-uploaded image
 * can be signed in). State survives rotation but **not** process death — v1 has
 * no draft autosave (web parity); persistence is a follow-up.
 */
class RecipeComposeViewModel : ViewModel() {

    /** A single ingredient/direction row — stable [id] so Compose keys survive edits/removals. */
    data class Row(val id: Long, val text: String)

    /** A picked image and its Blossom upload status. */
    data class ImageItem(val id: Long, val status: Status) {
        sealed interface Status {
            data object Uploading : Status
            data class Done(val url: String) : Status
            data class Failed(val error: Exception) : Status
        }
    }

    sealed interface PublishState {
        data object Idle : PublishState
        data object Publishing : PublishState
        data class Error(val message: String) : PublishState
        data class Published(val author: String, val dTag: String) : PublishState
        /** An edit that wasn't published: the member has to decide, or try again. */
        data class Stopped(val found: RecipeVersions.Found) : PublishState
    }

    /** Opening a recipe to edit it. */
    enum class EditLoad { NONE, CHECKING, DELETED }

    private val _title = MutableStateFlow("")
    val title: StateFlow<String> = _title

    private val _categories = MutableStateFlow<List<String>>(emptyList())
    val categories: StateFlow<List<String>> = _categories

    private val _summary = MutableStateFlow("")
    val summary: StateFlow<String> = _summary

    private val _chefNotes = MutableStateFlow("")
    val chefNotes: StateFlow<String> = _chefNotes

    private val _prepTime = MutableStateFlow("")
    val prepTime: StateFlow<String> = _prepTime

    private val _cookTime = MutableStateFlow("")
    val cookTime: StateFlow<String> = _cookTime

    private val _servings = MutableStateFlow("")
    val servings: StateFlow<String> = _servings

    private val _additionalResources = MutableStateFlow("")
    val additionalResources: StateFlow<String> = _additionalResources

    private val _ingredients = MutableStateFlow(listOf(Row(nextId(), "")))
    val ingredients: StateFlow<List<Row>> = _ingredients

    private val _directions = MutableStateFlow(listOf(Row(nextId(), "")))
    val directions: StateFlow<List<Row>> = _directions

    private val _images = MutableStateFlow<List<ImageItem>>(emptyList())
    val images: StateFlow<List<ImageItem>> = _images

    /** Image description (NIP-92 imeta `alt`) per hosted image URL
     *  (alt-text handoff §3). Blank/absent means undescribed. */
    private val _altTexts = MutableStateFlow<Map<String, String>>(emptyMap())
    val altTexts: StateFlow<Map<String, String>> = _altTexts

    /** Set (or clear, when blank-after-trim) the alt text for an uploaded image URL. */
    fun setAltText(url: String, rawAlt: String) {
        val sanitized = cooking.zap.app.ui.component.sanitizeAltText(rawAlt)
        _altTexts.value = if (sanitized == null) _altTexts.value - url else _altTexts.value + (url to sanitized)
    }

    private val _altGeneration = MutableStateFlow<cooking.zap.app.ui.component.AltTextGeneration?>(null)
    val altGeneration: StateFlow<cooking.zap.app.ui.component.AltTextGeneration?> = _altGeneration

    private val zapCookingApi = cooking.zap.app.api.ZapCookingApi()

    /** "Generate with AI (Cook+)" — see [ComposeViewModel.generateAltText]. */
    fun generateAltText(url: String, signer: NostrSigner?) {
        if (signer == null) return
        if (_altGeneration.value?.running == true) return
        _altGeneration.value = cooking.zap.app.ui.component.AltTextGeneration(url, running = true)
        viewModelScope.launch {
            val base64 = cooking.zap.app.cheffy.AltTextImagePrep.fetchAsBase64(url)
            val result = if (base64 == null) {
                cooking.zap.app.api.AltTextResult.ImageUnreadable
            } else {
                zapCookingApi.requestAltText(base64, signer)
            }
            _altGeneration.value = cooking.zap.app.ui.component.AltTextGeneration(url, running = false, result = result)
        }
    }

    fun consumeAltGeneration() {
        _altGeneration.value = null
    }

    private val _publishState = MutableStateFlow<PublishState>(PublishState.Idle)
    val publishState: StateFlow<PublishState> = _publishState

    /** One-line notice shown after a pre-fill (e.g. a lossy Cheffy parse). */
    private val _prefillNotice = MutableStateFlow<String?>(null)
    val prefillNotice: StateFlow<String?> = _prefillNotice

    private var prefilled = false

    /**
     * The event being replaced when the screen is in **edit** mode, else null.
     *
     * Held as the original [NostrEvent] rather than as a flag plus a coordinate,
     * because the edit serialize needs the event itself: it carries the
     * identifier, the publication moment, and every tag this form does not
     * model. A boolean here would be a re-serialize from the form alone, which
     * is the deletion this build exists to avoid.
     */
    private var editing: NostrEvent? = null

    /** What publishing the edit may replace without asking. Grows when the member says so. */
    private var replaces: Replaces? = null

    private val _editLoad = MutableStateFlow(EditLoad.NONE)
    val editLoad: StateFlow<EditLoad> = _editLoad

    /** The editor was opened without being able to look for a newer version. */
    private val _editUnchecked = MutableStateFlow(false)
    val editUnchecked: StateFlow<Boolean> = _editUnchecked

    /** The newer version the member is reading, on top of the editor. */
    private val _newerVersion = MutableStateFlow<RecipeParser.Recipe?>(null)
    val newerVersion: StateFlow<RecipeParser.Recipe?> = _newerVersion

    /** True once [prefillFromEvent] has put the screen in edit mode. */
    private val _isEditing = MutableStateFlow(false)
    val isEditing: StateFlow<Boolean> = _isEditing

    /** True when an edit was asked for and its recipe could not be loaded. */
    private val _editUnavailable = MutableStateFlow(false)
    val editUnavailable: StateFlow<Boolean> = _editUnavailable

    // --- simple field setters ---
    fun setTitle(v: String) { _title.value = v }
    fun setSummary(v: String) { _summary.value = v }
    fun setChefNotes(v: String) { _chefNotes.value = v }
    fun setPrepTime(v: String) { _prepTime.value = v }
    fun setCookTime(v: String) { _cookTime.value = v }
    fun setServings(v: String) { _servings.value = v }
    fun setAdditionalResources(v: String) { _additionalResources.value = v }

    // --- categories (free-text chips) ---
    fun addCategory(raw: String) {
        val v = raw.trim()
        if (v.isEmpty()) return
        // De-dupe on the slugged form so "Italian" and "italian" don't both add.
        // slug() already lowercases with Locale.ROOT (web parity) — don't pre-
        // lowercase with the device locale (Turkish-i footgun).
        val slug = RecipeFormats.primary.slug(v)
        if (_categories.value.any { RecipeFormats.primary.slug(it) == slug }) return
        _categories.update { it + v }
    }

    fun removeCategory(value: String) {
        _categories.update { list -> list.filterNot { it == value } }
    }

    // --- ingredient / direction rows ---
    fun updateIngredient(id: Long, text: String) = updateRow(_ingredients, id, text)
    fun addIngredient() = addRow(_ingredients)
    fun removeIngredient(id: Long) = removeRow(_ingredients, id)

    fun updateDirection(id: Long, text: String) = updateRow(_directions, id, text)
    fun addDirection() = addRow(_directions)
    fun removeDirection(id: Long) = removeRow(_directions, id)

    private fun updateRow(flow: MutableStateFlow<List<Row>>, id: Long, text: String) =
        flow.update { rows -> rows.map { if (it.id == id) it.copy(text = text) else it } }

    private fun addRow(flow: MutableStateFlow<List<Row>>) =
        flow.update { it + Row(nextId(), "") }

    private fun removeRow(flow: MutableStateFlow<List<Row>>, id: Long) =
        flow.update { rows ->
            val next = rows.filterNot { it.id == id }
            // Always keep at least one (empty) row so the field never disappears.
            next.ifEmpty { listOf(Row(nextId(), "")) }
        }

    // --- pre-fill from a Cheffy structured-recipe reply (concern 2.3c) ---

    /**
     * Seed the form from raw recipe markdown (a Cheffy "Save"). Parses via the
     * shared [RecipeParser.parseContent] (the byte-faithful port of the web
     * `parseMarkdownForEditing`) and extracts the title from the first `# `
     * heading. **Leaves images, categories, and summary empty** (mirroring the
     * web), so the user must add a photo + category before publish.
     *
     * Lossy-parse salvage (mirrors the web): if the parse yields no
     * ingredients/directions, the raw markdown is dropped into Additional
     * Resources with empty rows and a notice — `blockReason` then stays active
     * until the user fills the rows, so a bad parse can't be published blindly.
     *
     * Runs **once** (idempotent) — the compose route also consumes the hand-off
     * once, but this guards against a re-entrant call.
     */
    fun prefillFromMarkdown(markdown: String) {
        if (prefilled) return
        prefilled = true

        // Reset to a clean slate FIRST so the seeded state is deterministic and
        // the empty-fields contract (images/categories/summary) holds regardless
        // of any prior edits or a render-before-LaunchedEffect race.
        resetForm()

        val title = TITLE_HEADING.find(markdown)?.groupValues?.get(1)?.trim()?.ifBlank { null } ?: "Untitled"
        val parsed = RecipeParser.parseContent(markdown)
        val parseLooksGood = parsed.ingredients.isNotEmpty() && parsed.directions.isNotEmpty()

        _title.value = title
        if (parseLooksGood) {
            _chefNotes.value = parsed.chefNotes.orEmpty()
            _prepTime.value = parsed.details.prepTime.orEmpty()
            _cookTime.value = parsed.details.cookTime.orEmpty()
            _servings.value = parsed.details.servings.orEmpty()
            _ingredients.value = parsed.ingredientLines.map { Row(nextId(), it) }
            _directions.value = parsed.directionLines.map { Row(nextId(), it) }
            _additionalResources.value = parsed.additionalMarkdown.orEmpty()
        } else {
            // Salvage the raw text so nothing is lost; rows stay the reset single
            // blank row so publish remains gated until the user fixes it.
            _additionalResources.value = markdown.trim()
            _prefillNotice.value = "Couldn't parse that recipe cleanly — review the raw text in Additional Resources."
        }
        // images / categories / summary intentionally left empty (web parity) —
        // resetForm() above guarantees it.
    }

    /**
     * Opens [shown] to edit it, or the newest version the relays have. The form stays away
     * until that's known. Null when the recipe isn't on this phone any more.
     */
    fun openForEdit(shown: NostrEvent?, versions: RecipeVersions) {
        if (prefilled || _editLoad.value != EditLoad.NONE) return
        if (shown == null) return markEditUnavailable()
        _isEditing.value = true
        _editLoad.value = EditLoad.CHECKING
        viewModelScope.launch {
            val found = versions.beforeEditing(shown)
            if (found is RecipeVersions.Found.Deleted) {
                _editLoad.value = EditLoad.DELETED
                return@launch
            }
            val version = (found as? RecipeVersions.Found.Newer)?.event ?: shown.takeIf { it.verifySignature() }
            _editUnchecked.value = version != null && found is RecipeVersions.Found.NotChecked
            // Blocked, not blank — see markEditUnavailable.
            if (version == null || !prefillFromEvent(version)) markEditUnavailable()
            _editLoad.value = EditLoad.NONE
        }
    }

    /**
     * Seed the form from an existing recipe [event] and put the screen in
     * **edit** mode — [publish] then republishes at the same address instead of
     * creating a second recipe.
     *
     * Shares [prefillFromMarkdown]'s once-only guard for the same reason: the
     * route consumes the hand-off once, and a re-entrant call after the member
     * has started typing would silently discard their edits.
     *
     * Unlike the Cheffy pre-fill this seeds images, categories and summary too —
     * an edit form that came up without the recipe's own photos would publish a
     * recipe without them the moment the member pressed the button.
     *
     * Photos arrive already hosted, so they go straight in as
     * [ImageItem.Status.Done]: nothing is re-uploaded, and the URLs written back
     * out are the ones already on the event.
     *
     * Returns false when [event] is not a recipe this app can parse, so the
     * caller can refuse to open the editor rather than show an empty form
     * over a real recipe.
     */
    fun prefillFromEvent(event: NostrEvent): Boolean {
        if (prefilled) return editing != null
        val format = RecipeFormats.forEvent(event) ?: return false
        prefilled = true

        resetForm()
        val recipe = format.parse(event)
        editing = event
        replaces = Replaces(event)
        _isEditing.value = true

        _title.value = recipe.title.orEmpty()
        _summary.value = recipe.summary.orEmpty()
        // Category chips come back as the slugged values the event carries (the
        // `<root>-` prefix stripped) — the display casing was never on the wire
        // to recover, on this surface or the web's.
        _categories.value = recipe.categories
        _images.value = recipe.images
            .filter { it.isNotBlank() }
            .map { ImageItem(nextId(), ImageItem.Status.Done(it)) }
        // Alt text: seed the editor from the original's NIP-92 imeta tags
        // (matched by exact URL against the image tags) so an edit shows,
        // edits, or clears each description instead of silently keeping the
        // old ones — the publisher prunes imeta as an owned tag and rewrites
        // it from this map.
        // Re-sanitize seeded descriptions (2000-code-point cap + blank
        // collapse): the original event's imeta is third-party input.
        _altTexts.value = cooking.zap.app.ui.component.parseImetaTags(event.tags)
            .mapNotNull { (url, meta) ->
                meta.alt?.let { alt -> cooking.zap.app.ui.component.sanitizeAltText(alt)?.let { url to it } }
            }
            .toMap()

        val c = RecipeParser.parseForEditing(event.content)
        _chefNotes.value = c.chefNotes.orEmpty()
        _prepTime.value = c.details.prepTime.orEmpty()
        _cookTime.value = c.details.cookTime.orEmpty()
        _servings.value = c.details.servings.orEmpty()
        _additionalResources.value = c.additionalMarkdown.orEmpty()
        // Keep one blank row when a section parsed empty, so the field never
        // disappears — same invariant the row helpers maintain.
        // The lines, not only the ingredients and steps: a name of a part has a row too.
        _ingredients.value = c.ingredientLines.map { Row(nextId(), it) }
            .ifEmpty { listOf(Row(nextId(), "")) }
        _directions.value = c.directionLines.map { Row(nextId(), it) }
            .ifEmpty { listOf(Row(nextId(), "")) }
        return true
    }

    /**
     * The editor was opened for a recipe that could not be loaded (evicted from
     * the cache between the tap and the route). Puts the screen in edit mode
     * with publish blocked.
     *
     * **Blocked, not empty.** The dangerous failure here is not an error — it is
     * a blank *create* form standing in for an edit: the member fills it in,
     * presses the button, and publishes a second recipe while believing they
     * corrected the first. Refusing to publish is the only outcome that cannot
     * be mistaken for having worked.
     */
    fun markEditUnavailable() {
        prefilled = true
        _isEditing.value = true
        _editUnavailable.value = true
    }

    /** Empty every form field — the explicit clean slate [prefillFromMarkdown] seeds onto. */
    private fun resetForm() {
        _title.value = ""
        _summary.value = ""
        _chefNotes.value = ""
        _prepTime.value = ""
        _cookTime.value = ""
        _servings.value = ""
        _additionalResources.value = ""
        _categories.value = emptyList()
        _ingredients.value = listOf(Row(nextId(), ""))
        _directions.value = listOf(Row(nextId(), ""))
        _images.value = emptyList()
        _altTexts.value = emptyMap()
        _prefillNotice.value = null
    }

    // --- images ---

    /**
     * Read each [uris] entry, compress it, and upload to Blossom. The item is
     * appended in [ImageItem.Status.Uploading] immediately (so the UI shows a
     * placeholder + blocks publish) and flips to [Done]/[Failed] when the
     * upload resolves. [signer] must be non-null (READ_ONLY can't reach here).
     */
    fun addImages(
        uris: List<Uri>,
        contentResolver: ContentResolver,
        blossomRepo: BlossomRepository,
        signer: NostrSigner?,
    ) {
        if (signer == null) return
        // Enqueue all placeholders synchronously (UI shows them + publish is
        // blocked immediately), then read/compress/upload sequentially from a
        // single IO coroutine — never read bytes or sniff MIME on the Main
        // thread, and never fan out N parallel uploads at once (resource spike).
        val pending = uris.map { uri -> nextId() to uri }
        _images.update { list -> list + pending.map { (id, _) -> ImageItem(id, ImageItem.Status.Uploading) } }
        viewModelScope.launch(Dispatchers.IO) {
            for ((id, uri) in pending) {
                val status = try {
                    val rawBytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("Couldn't read the selected image.")
                    val rawMime = contentResolver.getType(uri) ?: "image/jpeg"
                    val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(rawMime) ?: "jpg"
                    val compressed = if (rawMime.startsWith("image/")) {
                        MediaCompressor.compressForContent(rawBytes, rawMime).asTriple()
                    } else {
                        Triple(rawBytes, rawMime, ext)
                    }
                    val url = blossomRepo.uploadMedia(compressed.first, compressed.second, compressed.third, signer)
                    ImageItem.Status.Done(url)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ImageItem.Status.Failed(e)
                }
                _images.update { list -> list.map { if (it.id == id) it.copy(status = status) else it } }
            }
        }
    }

    fun removeImage(id: Long) {
        // Compute outside the CAS: StateFlow.update retries its lambda on
        // contention, and a state write inside it (dropping the alt) would
        // run once per retry against intermediate lists. Read, then write
        // each flow exactly once.
        val list = _images.value
        val removed = list.firstOrNull { it.id == id } ?: return
        _images.value = list.filterNot { it.id == id }
        // A removed image takes its description with it.
        (removed.status as? ImageItem.Status.Done)?.url?.let { url ->
            _altTexts.value = _altTexts.value - url
        }
    }

    // --- derived validation (mirrors the web `canPublish` + upload-block guard) ---

    private val hostedImageUrls: List<String>
        get() = _images.value.mapNotNull { (it.status as? ImageItem.Status.Done)?.url }

    private fun cleanIngredients() = _ingredients.value.flatMap { publishedLines(it.text) }
    private fun cleanDirections() = _directions.value.flatMap { publishedLines(it.text) }

    /**
     * Why publish is blocked, or null if ready — the defensive publish-time
     * check (reads current `.value`s). The UI must use the value-taking
     * [blockReason] overload with **collected** state so the gate recomposes
     * (reading `.value` here is not a Compose snapshot read — a screen that
     * called this directly would freeze the gate at its first value).
     */
    fun blockReason(canSign: Boolean): String? = blockReason(
        canSign, _title.value, _categories.value, _images.value, _ingredients.value, _directions.value,
        _editUnavailable.value,
    )

    /**
     * Build the recipe from the form and publish via the multi-image
     * [RecipePublisher] overload — or, in edit mode ([prefillFromEvent]),
     * republish it as a replacement at the original address. Re-validates
     * defensively; the screen also gates the button. Optimistic: on success the
     * just-signed event is already cached, so the caller can navigate straight
     * to the recipe.
     *
     * One entry point for both, because everything before the final call is the
     * same snapshot-and-validate: a second `publishEdit` method here would be
     * that whole body copied, and the copy is what drifts.
     *
     * An edit can end as [PublishState.Stopped]. The form isn't touched by that.
     */
    fun publish(publisher: RecipePublisher, signer: NostrSigner?, clientTagEnabled: Boolean) {
        publish(publisher, signer, clientTagEnabled, silentBefore = emptySet())
    }

    /** The member's answer to [PublishState.Stopped]: publish this edit, or try the check again. */
    fun publishAfterStop(publisher: RecipePublisher, signer: NostrSigner?, clientTagEnabled: Boolean) {
        val found = (_publishState.value as? PublishState.Stopped)?.found ?: return
        // Only what they were asked about. If there's something newer still, they're asked again.
        when (found) {
            is RecipeVersions.Found.Newer -> replaces = replaces?.copy(version = found.event)
            is RecipeVersions.Found.Deleted -> replaces = replaces?.copy(deletedAt = found.at)
            is RecipeVersions.Found.NotChecked, RecipeVersions.Found.Newest -> Unit
        }
        val silent = (found as? RecipeVersions.Found.NotChecked)?.silent.orEmpty()
        publish(publisher, signer, clientTagEnabled, silentBefore = silent)
    }

    /** Back to the form after [PublishState.Stopped]. */
    fun keepEditing() {
        if (_publishState.value is PublishState.Stopped) _publishState.value = PublishState.Idle
    }

    /** Read the newer version that stopped the publish. */
    fun showNewerVersion() {
        val newer = ((_publishState.value as? PublishState.Stopped)?.found as? RecipeVersions.Found.Newer)?.event ?: return
        _newerVersion.value = (RecipeFormats.forEvent(newer) ?: RecipeFormats.primary).parse(newer)
        keepEditing()
    }

    fun closeNewerVersion() {
        _newerVersion.value = null
    }

    private fun publish(
        publisher: RecipePublisher,
        signer: NostrSigner?,
        clientTagEnabled: Boolean,
        silentBefore: Set<String>,
    ) {
        if (_publishState.value == PublishState.Publishing || _editLoad.value != EditLoad.NONE) return
        if (signer == null) {
            _publishState.value = PublishState.Error("Sign in to publish recipes.")
            return
        }
        val reason = blockReason(canSign = true)
        if (reason != null) {
            _publishState.value = PublishState.Error(reason)
            return
        }
        // Snapshot every field once, up front — the user could keep editing
        // while the async publish runs; the built Recipe and the signed tags
        // must agree.
        val title = _title.value.trim()
        val imageUrls = hostedImageUrls
        val categories = _categories.value
        val original = editing
        val replaces = replaces
        val altTexts = _altTexts.value
        val recipe = RecipeParser.Recipe(
            id = original?.id.orEmpty(),
            author = signer.pubkeyHex,
            // On an edit the address is the original's — never re-derived from
            // the (possibly retitled) title, which would publish a second
            // recipe and leave the first live. The serializer reads it off the
            // original event too; this keeps the in-memory model agreeing with
            // what gets signed rather than carrying a stale slug.
            dTag = original?.let { RecipeParser.dTag(it) } ?: RecipeFormats.primary.slug(title),
            title = title,
            images = imageUrls,
            summary = _summary.value.trim().ifBlank { null },
            publishedAt = original?.let { RecipeParser.publishedAt(it) } ?: 0L,
            hashtags = emptyList(),
            categories = categories,
            content = RecipeParser.contentFromLines(
                chefNotes = _chefNotes.value.trim().ifBlank { null },
                details = RecipeParser.RecipeDetails(
                    prepTime = _prepTime.value.trim().ifBlank { null },
                    cookTime = _cookTime.value.trim().ifBlank { null },
                    servings = _servings.value.trim().ifBlank { null },
                ),
                ingredientLines = cleanIngredients(),
                directionLines = cleanDirections(),
                additionalMarkdown = _additionalResources.value.trim().ifBlank { null },
                // What the form doesn't show, or saving would delete it.
                otherSections = original?.let { RecipeParser.parseForEditing(it.content).otherSections }.orEmpty(),
            ),
        )
        _publishState.value = PublishState.Publishing
        viewModelScope.launch {
            _publishState.value = if (original != null) {
                val r = publisher.publishEdit(
                    original = original,
                    replaces = replaces ?: Replaces(original),
                    recipe = recipe,
                    categories = categories,
                    imageUrls = imageUrls,
                    signer = signer,
                    includeClientTag = clientTagEnabled,
                    altByImageUrl = altTexts,
                    silentBefore = silentBefore,
                )
                when (r) {
                    is RecipePublisher.EditResult.Published -> PublishState.Published(r.author, r.dTag)
                    is RecipePublisher.EditResult.Stopped -> PublishState.Stopped(r.found)
                    is RecipePublisher.EditResult.Error -> PublishState.Error(r.message)
                }
            } else {
                val r = publisher.publish(
                    recipe = recipe,
                    categories = categories,
                    imageUrls = imageUrls,
                    signer = signer,
                    includeClientTag = clientTagEnabled,
                    altByImageUrl = altTexts,
                )
                when (r) {
                    is RecipePublisher.Result.Published -> PublishState.Published(r.author, r.dTag)
                    is RecipePublisher.Result.Error -> PublishState.Error(r.message)
                }
            }
        }
    }

    companion object {
        /**
         * Pure gate over plain values (mirrors the web `canPublish` + the
         * upload-block guard). The UI calls this with **collected** snapshot
         * state so Compose subscribes and the publish gate recomposes as fields
         * fill in (e.g. after a Cheffy pre-fill); the instance [blockReason]
         * delegates here with current `.value`s for the publish-time re-check.
         */
        fun blockReason(
            canSign: Boolean,
            title: String,
            categories: List<String>,
            images: List<ImageItem>,
            ingredients: List<Row>,
            directions: List<Row>,
            editUnavailable: Boolean = false,
        ): String? = when {
            // First, and above even the sign-in check: every reason below is
            // "finish the form", and this one is "the form is not the recipe
            // you asked to edit" — filling it in cannot clear it.
            editUnavailable ->
                "Couldn't load this recipe to edit. Go back and open it again."
            !canSign -> "Sign in to publish recipes."
            title.isBlank() -> "Add a title."
            categories.isEmpty() -> "Add at least one category."
            images.isEmpty() -> "Add at least one photo."
            images.any { it.status !is ImageItem.Status.Done } ->
                "Wait for photos to finish uploading (remove any that failed)."
            // Only names of parts isn't a recipe: every reader would hide it.
            ingredients.none { row -> publishedLines(row.text).any { RecipeParser.partName(it) == null } } ->
                "Add at least one ingredient."
            directions.none { it.text.isNotBlank() } -> "Add at least one direction."
            else -> null
        }

        /**
         * What a row is published as. Every reader refuses a step with a second line, so a line
         * break becomes a space. The name of a part in the row stays a line of its own.
         */
        fun publishedLines(row: String): List<String> {
            val out = mutableListOf<String>()
            for (line in row.split(LINE_BREAKS).map { it.trim() }.filter { it.isNotEmpty() }) {
                val last = out.lastOrNull()
                if (last == null || RecipeParser.partName(last) != null || RecipeParser.partName(line) != null) {
                    out.add(line)
                } else {
                    out[out.lastIndex] = "$last $line"
                }
            }
            return out
        }
        private val LINE_BREAKS = Regex("[\\r\\n\\u2028\\u2029]+")

        /** The number before each row of the steps, as they'll be published: none for a name. */
        fun stepNumbers(rows: List<Row>): List<Int?> {
            var step = 0
            return rows.map { row ->
                val names = publishedLines(row.text).map { RecipeParser.partName(it) != null }.ifEmpty { listOf(false) }
                val number = if (names.first()) null else step + 1
                step += names.count { !it }
                number
            }
        }

        // Process-wide monotonic row/image ids (stable Compose keys). Not for crypto.
        private var counter = 0L
        @Synchronized private fun nextId(): Long = ++counter

        // First `# ` heading → recipe title (mirrors the web `extractRecipeTitle`).
        private val TITLE_HEADING = Regex("^#\\s+(.+)$", RegexOption.MULTILINE)
    }
}
