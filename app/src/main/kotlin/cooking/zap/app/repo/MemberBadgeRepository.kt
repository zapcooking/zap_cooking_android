package cooking.zap.app.repo

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/**
 * One person's entry in the public `/api/membership` answer. [active] is null
 * when the server didn't say, which is not the same as "not a member".
 */
@Serializable
data class MemberBadgeAnswer(
    val active: Boolean? = null,
    val tier: String? = null,
)

/**
 * The chef hat after a member's name: its label and its two colors. The same
 * as `MemberBadge.svelte` and `tier.ts` on the website.
 */
data class MemberBadge(val label: String, val hat: Long, val mark: Long)

/** The badge for a tier as the server sends it. The server decides who is a Founder. */
internal fun memberBadgeFor(tier: String?): MemberBadge {
    val sent = tier.orEmpty().trim().lowercase()
    return when (sent) {
        "founders", "founder", "genesis_founder", "genesis-founder", "genesis founder" ->
            MemberBadge("Founders Club", hat = 0xFFF5B800, mark = 0xFF33201A)
        "pro_kitchen", "pro-kitchen", "pro kitchen", "pro" ->
            MemberBadge("Pro Kitchen", hat = 0xFF8B5CF6, mark = 0xFFFFFFFF)
        "cook_plus", "cook-plus", "cook plus", "cook" -> memberHat("Cook+")
        "lifetime" -> memberHat("Lifetime")
        "", "member" -> memberHat("Member")
        // A tier the app doesn't know yet, shown as sent.
        else -> memberHat(
            sent.split(' ', '_', '-').filter { it.isNotEmpty() }
                .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
        )
    }
}

private fun memberHat(label: String) = MemberBadge(label, hat = 0xFFEC4700, mark = 0xFFFFFFFF)

/**
 * Who gets a member badge. Answers are kept by public key, so a late answer can
 * only ever show on the person it is about. They live in memory only.
 *
 * "Left out of the answer" and "the lookup failed" are never taken as "not a
 * member": what was known before stays, and the question is asked again soon.
 *
 * Call [look] on the main thread; [scope] must run there too.
 */
class MemberBadgeRepository(
    private val scope: CoroutineScope,
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
    /** The answer for one lowercase public key, or null if it was left out. */
    private val ask: suspend (String) -> MemberBadgeAnswer?,
) {
    private val _badges = MutableStateFlow<Map<String, MemberBadge>>(emptyMap())

    /** Active members only, by lowercase public key. */
    val badges: StateFlow<Map<String, MemberBadge>> = _badges.asStateFlow()

    private val asking = mutableSetOf<String>()
    private val askAgainAt = mutableMapOf<String, Long>()

    /** Ask about [pubkey], unless that is already under way or was answered a short time ago. */
    fun look(pubkey: String) {
        val key = pubkey.lowercase()
        if (!PUBKEY.matches(key) || key in asking) return
        askAgainAt[key]?.let { if (now() < it) return }
        asking += key
        scope.launch {
            try {
                val answer = ask(key)
                val wait = when (answer?.active) {
                    true -> {
                        _badges.update { it + (key to memberBadgeFor(answer?.tier)) }
                        MEMBER_MS
                    }
                    false -> {
                        _badges.update { it - key }
                        NOT_A_MEMBER_MS
                    }
                    null -> NO_ANSWER_MS
                }
                askAgainAt[key] = now() + wait
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                askAgainAt[key] = now() + NO_ANSWER_MS
            } finally {
                asking -= key
            }
        }
    }

    internal companion object {
        // The website's times (membershipStatus.ts).
        const val MEMBER_MS = 10 * 60_000L
        const val NOT_A_MEMBER_MS = 60_000L
        const val NO_ANSWER_MS = 30_000L

        private val PUBKEY = Regex("[0-9a-f]{64}")
    }
}
