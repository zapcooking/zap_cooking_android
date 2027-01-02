package cooking.zap.app.bites

import android.content.Context
import cooking.zap.app.FeatureFlags
import cooking.zap.app.fresh.FreshFeedWiring
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.Nip89
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.repo.RecipeRepository
import cooking.zap.app.viewmodel.BiteDeleteViewModel
import cooking.zap.app.viewmodel.BitePostingViewModel
import cooking.zap.app.viewmodel.BitesViewModel
import cooking.zap.app.viewmodel.FeedViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/** The app's repositories behind the Bites screen. */
object BitesWiring {
    private val _deleted = MutableStateFlow<List<NostrEvent>>(emptyList())
    /** The deletions sent since the app started. */
    val deleted: StateFlow<List<NostrEvent>> = _deleted

    fun deletion(app: FeedViewModel) = BiteDeletion(PoolBiteRelays(app.relayPool, retry = true), PoolBiteSender(app.relayPool))

    /** The tag naming the app, unless the cook turned that off. */
    private fun client(app: FeedViewModel): List<String>? = Nip89.clientTag().takeIf { app.interfacePrefs.isClientTagEnabled() }

    fun folder(context: Context, pubkey: String) = BiteShots.folder(BiteShots.root(context), pubkey)

    /** What the camera and the finished clip need from the phone and the app. */
    fun makerParts(context: Context, app: FeedViewModel): BiteMaker.Parts {
        val phone = context.applicationContext
        val relays = PoolBiteRelays(app.relayPool, retry = true)
        return BiteMaker.Parts(
            rig = { CameraXRig(phone) },
            length = BiteMedia::length,
            room = { runCatching { phone.noBackupFilesDir.usableSpace }.getOrNull()?.takeIf { it > 0 } },
            check = { BiteUpload.prepare(it).mime },
            find = { BitePost.count(it.id, relays) },
            join = { shots, to -> BiteJoin.join(phone, shots, to) },
            client = { client(app) },
        )
    }

    /** Who posts a Bite, for as long as it takes. Not a word goes out once someone else is signed in. */
    fun poster(context: Context, app: FeedViewModel, signer: NostrSigner): BitePostingViewModel.Account {
        val phone = context.applicationContext
        val owner = signer.pubkeyHex
        val relays = PoolBiteRelays(app.relayPool, retry = true)
        val sender = PoolBiteSender(app.relayPool)
        return BitePostingViewModel.Account(owner, folder(phone, owner), client = { client(app) }) { file, onProgress ->
            BitePost(
                owner = owner,
                upload = { BiteUpload.video(phone, file ?: throw BiteUpload.Unusable(BiteUpload.Problem.MISSING), signer, onProgress) },
                poster = { file?.let { BiteUpload.poster(phone, it, signer) } },
                sign = { signer.signEvent(Nip71.KIND_ADDRESSABLE_SHORT_VIDEO, it.content, it.tags, it.createdAt) },
                send = sender::answer,
                relays = relays,
                account = app::getUserPubkey,
                client = { client(app) },
            )
        }
    }

    /** Whether this account has a Bite here that isn't posted. Reads the disk. */
    fun isWaiting(context: Context, pubkey: String): Boolean = BiteShots.isWaiting(folder(context, pubkey))

    /** @param posting has to forget a Bite that's deleted while it can still be sent again. */
    fun deleteSources(context: Context, app: FeedViewModel, posting: BitePostingViewModel) = BiteDeleteViewModel.Sources(
        deletion = deletion(app),
        account = app::getUserPubkey,
        signer = { app.signer },
        onDeleted = { request ->
            _deleted.update { it + request }
            posting.deleted(request, folder(context, request.pubkey), client(app))
            // The app's other feeds and saved posts drop it too.
            app.eventRepo.addEvent(request)
        },
    )

    /** The clip a link names by id. Not one the cook just deleted: a relay can go on serving it. */
    suspend fun findClip(app: FeedViewModel, deletion: BiteDeletion, id: String, linkRelays: List<String>): NostrEvent? {
        if (deleted.value.any { BiteRules.names(it, id) }) return null
        val found = deletion.findClip(id, linkRelays) ?: return null
        app.eventRepo.addEventRelay(id, found.url)
        return found.clip
    }

    private val linkRelays = ConcurrentHashMap<String, List<String>>()

    /** A post was opened by a link naming these relays. Deleting it from any screen has to reach them. */
    fun openedByLink(id: String, relays: List<String>) {
        if (relays.isNotEmpty()) linkRelays[id] = relays
    }

    fun relaysInLink(id: String): List<String> = linkRelays[id].orEmpty()

    /** Where a clip was seen, and what its link names. */
    fun seenOn(app: FeedViewModel, clip: NostrEvent, hint: String? = null): List<String> =
        listOfNotNull(hint) + relaysInLink(clip.id) + app.eventRepo.getEventRelays(clip.id)

    /** @param freshOnly only clips from cooks in Fresh, and the cook's own. */
    fun sources(context: Context, app: FeedViewModel, freshOnly: Boolean = FeatureFlags.BITES_TAB_ENABLED): BitesViewModel.Sources {
        val hidden = hiddenList(context, app)
        return BitesViewModel.Sources(
            feed = { scope, retry -> BitesFeed(scope, PoolBiteRelays(app.relayPool, retry), hidden.hidden, deleted = deleted) },
            refreshHidden = hidden::refresh,
            rules = { FreshFeedWiring.readerRules(app.muteRepo) },
            rulesChanged = FreshFeedWiring.rulesChanged(app.muteRepo),
            reported = app.reporter.reported.hidden,
            hasRecipe = { hasRecipe(app.recipeRepo, it) },
            cooks = if (freshOnly) freshCooks(context) else null,
            account = app::getUserPubkey,
        )
    }

    /** Found, tagged as a recipe, and not one we hide. */
    suspend fun hasRecipe(recipes: RecipeRepository, recipe: Nip71.Coordinate): Boolean =
        recipes.requestRecipe(recipe.pubkey, recipe.dTag) != null

    private var cooks: FreshCooks? = null

    @Synchronized
    private fun freshCooks(context: Context) = cooks ?: FreshCooks(
        context.applicationContext.getSharedPreferences("bites_fresh_cooks", Context.MODE_PRIVATE),
        FreshLookup()::ask,
    ).also { cooks = it }

    /** One for the app, so a list fetched while Bites is open reaches the feed on screen. */
    private var list: HiddenBitesList? = null

    @Synchronized
    private fun hiddenList(context: Context, app: FeedViewModel) = list ?: HiddenBitesList(
        context.applicationContext.getSharedPreferences("hidden_bites", Context.MODE_PRIVATE),
        app.zapCookingApi::getHiddenBites,
    ).also { list = it }
}
