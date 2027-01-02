package cooking.zap.app.nostr

import cooking.zap.app.relay.HttpClientFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Knows which `name@domain.tld` handles in note text can actually be paid.
 *
 * An email address, a NIP-05 handle and a Lightning address are spelled the
 * same way, so the text alone can't tell them apart. The only real test is the
 * address's own LNURL-pay endpoint. Until that has answered with a pay request,
 * the handle stays plain text (see `RichContent`). Same rule as iOS.
 *
 * Answers are kept in memory, and concurrent questions about one address share
 * a single request.
 */
class LightningAddressDirectory(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val now: () -> Long = System::currentTimeMillis,
    private val lookup: suspend (String) -> Verdict = ::askDomain
) {
    /** [lifetimeMs] is how long the answer stands before the address is asked again. */
    enum class Verdict(val lifetimeMs: Long) {
        PAYABLE(24 * 3_600_000L),

        /** The domain answered, and it isn't a Lightning address. */
        NOT_PAYABLE(3_600_000L),

        /** No usable answer (offline, timeout, server error). Says nothing about the address. */
        UNKNOWN(60_000L)
    }

    private class Entry(val verdict: Verdict, val expiresAt: Long)

    // Oldest first, so the oldest answer is the one dropped. Guarded by itself, as is [inFlight].
    private val cache = object : LinkedHashMap<String, Entry>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Entry>) = size > CACHE_LIMIT
    }
    private val inFlight = mutableMapOf<String, Deferred<Verdict>>()

    /** The answer already in hand, if it still stands. Never touches the network. */
    fun cached(address: String): Verdict? = synchronized(cache) {
        cache[address.lowercase()]?.takeIf { it.expiresAt > now() }?.verdict
    }

    /** The answer for [address], asking its domain when none is in hand. */
    suspend fun verdict(address: String): Verdict {
        val key = address.lowercase()
        val request = synchronized(cache) {
            cached(key)?.let { return it }
            inFlight.getOrPut(key) {
                scope.async(start = CoroutineStart.LAZY) {
                    val verdict = lookup(key)
                    synchronized(cache) {
                        cache.remove(key)
                        cache[key] = Entry(verdict, now() + verdict.lifetimeMs)
                        inFlight.remove(key)
                    }
                    verdict
                }
            }
        }
        return request.await()
    }

    companion object {
        val shared = LightningAddressDirectory()

        /**
         * Lookups one note may cause. Handles past this stay plain text, so a
         * note stuffed with addresses can't fan out into dozens of requests.
         */
        const val MAX_LOOKUPS_PER_NOTE = 5

        private const val CACHE_LIMIT = 500

        private const val MAX_BODY_BYTES = 64 * 1024L

        private val client: OkHttpClient by lazy {
            HttpClientFactory.getShortTimeoutClient().newBuilder().callTimeout(12, TimeUnit.SECONDS).build()
        }

        private fun askDomain(address: String): Verdict {
            val (user, domain) = address.split("@", limit = 2).takeIf { it.size == 2 } ?: return Verdict.NOT_PAYABLE
            return try {
                val request = Request.Builder().url("https://$domain/.well-known/lnurlp/$user").build()
                client.newCall(request).execute().use { readAnswer(it.code, it.peekBody(MAX_BODY_BYTES).string()) }
            } catch (_: IllegalArgumentException) {
                Verdict.NOT_PAYABLE // Not a valid URL.
            } catch (_: Exception) {
                Verdict.UNKNOWN
            }
        }

        internal fun readAnswer(status: Int, body: String): Verdict = when {
            // The same parse a payment starts with, so a card never leads to an
            // endpoint that paying would refuse.
            status == 200 -> if (Nip57.parsePayRequest(body) != null) Verdict.PAYABLE else Verdict.NOT_PAYABLE
            status == 408 || status == 429 || status >= 500 -> Verdict.UNKNOWN
            else -> Verdict.NOT_PAYABLE
        }
    }
}
