package cooking.zap.app.report

import cooking.zap.app.nostr.Nip56
import cooking.zap.app.nostr.Nip56.ReportCategory
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What is being reported: a post by [eventId], or the person when that's null. */
data class ReportTarget(
    val pubkey: String,
    val eventId: String? = null,
    /** Only for hiding it on this phone. Never sent: it can carry words from the title. */
    val address: String? = null,
    /** A private reply, or a post only seen in the Pantry. A public report would tell everyone that it exists. */
    val isPrivate: Boolean = false,
    val group: Group? = null,
) {
    /** A chat message's room. Its admins get the public part, as before. */
    data class Group(val id: String, val relayUrl: String, val admins: List<String>)

    companion object {
        fun of(event: NostrEvent, isPrivate: Boolean = false) = ReportTarget(
            pubkey = event.pubkey,
            eventId = event.id,
            address = ReportedPosts.addressOf(event),
            // An unsigned post was never public, whatever the caller knows about it.
            isPrivate = isPrivate || event.sig.isBlank(),
        )
    }
}

/** What our server said. Only [STORED] is "sent". */
enum class ReportSaved { STORED, TOO_MANY, NOT_STORED }

/** Everything our server is told. It never includes who is reporting, or anything from the post. */
data class SiteReport(
    val pubkey: String,
    val eventId: String?,
    val reason: String,
    val note: String?,
)

/**
 * The one report window, opened from every post, comment, recipe, profile and chat message.
 *
 * Our server comes first. Only once it has the report is anything published, so "couldn't send"
 * is true for both halves and trying again never publishes twice. Child safety and illegal
 * content are never published at all: a public report would point people to the post.
 */
class ReportController(
    private val scope: CoroutineScope,
    val reported: ReportedPosts,
    private val account: () -> String?,
    private val signer: () -> NostrSigner?,
    private val save: suspend (SiteReport) -> ReportSaved,
    private val publish: (NostrEvent, ReportTarget.Group?) -> Unit,
    private val removeFromScreens: suspend (ReportTarget) -> Unit,
    private val isBlocked: (String) -> Boolean,
    private val block: (String) -> Unit,
    /** Whether the post with this id was only seen in the Pantry. */
    private val staysInPantry: (String) -> Boolean,
) {
    enum class Problem { NOT_SENT, TOO_MANY }

    data class State(
        val target: ReportTarget,
        /** Who opened it. Nothing is done as anyone else. */
        val account: String?,
        val canSign: Boolean,
        /** Nothing is chosen at first: the reason is the whole claim a report makes. */
        val category: ReportCategory? = null,
        val note: String = "",
        val sending: Boolean = false,
        val problem: Problem? = null,
        val sent: Boolean = false,
        val canBlock: Boolean = false,
        val blocked: Boolean = false,
    ) {
        /** Whether sending this also publishes a report. */
        val isPublic: Boolean
            get() = category != null && !category.isPrivate && canSign && !target.isPrivate
    }

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state

    /** Not for the cook's own posts or profile. */
    fun canReport(pubkey: String): Boolean = pubkey.isNotEmpty() && pubkey != account()

    fun open(target: ReportTarget) {
        if (!canReport(target.pubkey) || _state.value?.sending == true) return
        val me = account()
        // Asked here, for every screen at once. A chat message's report stays in the message's own room.
        val staysHere = target.group == null && target.eventId?.let(staysInPantry) == true
        _state.value = State(
            if (staysHere) target.copy(isPrivate = true) else target, me, canSign = signerFor(me) != null,
        )
    }

    fun choose(category: ReportCategory) = edit { it.copy(category = category) }

    fun writeNote(note: String) = edit { it.copy(note = note.take(MAX_NOTE)) }

    fun close() = _state.update { if (it?.sending == true) it else null }

    fun send() {
        val now = _state.value ?: return
        val category = now.category ?: return
        if (now.sending || now.sent) return
        if (account() != now.account) return close()
        val sending = now.copy(sending = true, problem = null)
        if (!_state.compareAndSet(now, sending)) return
        scope.launch {
            val target = now.target
            val note = now.note.trim()
            val saved = try {
                save(SiteReport(target.pubkey, target.eventId, category.siteReason, note.ifEmpty { null }))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ReportSaved.NOT_STORED
            }
            if (saved != ReportSaved.STORED) {
                _state.value = now.copy(
                    problem = if (saved == ReportSaved.TOO_MANY) Problem.TOO_MANY else Problem.NOT_SENT
                )
                return@launch
            }
            _state.value = now.copy(problem = null, sent = true, canBlock = !isBlocked(target.pubkey))
            target.eventId?.let {
                reported.hide(it, target.address)
                removeFromScreens(target)
            }
            if (now.isPublic) publishReport(now, category, note)
        }
    }

    /** For other apps. Ours is the report that counts, so a failure here isn't shown. */
    private suspend fun publishReport(from: State, category: ReportCategory, note: String) {
        try {
            val signer = signerFor(from.account) ?: return
            val group = from.target.group
            val event = signer.signEvent(
                kind = Nip56.KIND_REPORT,
                content = Nip56.reportContent(category, note),
                tags = Nip56.buildReportTags(
                    reportedPubkey = from.target.pubkey,
                    category = category,
                    eventId = from.target.eventId,
                    groupId = group?.id,
                    recipients = group?.let { it.admins + Nip56.PANTRY_MOD_ADMINS } ?: emptyList(),
                ),
            )
            // Signing can take a while, and the relays are the current account's.
            if (account() == from.account) publish(event, group)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** A separate choice, only after the report is sent. */
    fun blockPerson() {
        val now = _state.value ?: return
        if (!now.sent || !now.canBlock || now.blocked) return
        if (account() != now.account) return close()
        block(now.target.pubkey)
        _state.value = now.copy(blocked = true)
    }

    private fun signerFor(account: String?): NostrSigner? = signer()?.takeIf { it.pubkeyHex == account }

    private fun edit(change: (State) -> State) =
        _state.update { if (it == null || it.sending || it.sent) it else change(it) }

    companion object {
        /** Our server keeps this many characters. */
        const val MAX_NOTE = 500
    }
}
