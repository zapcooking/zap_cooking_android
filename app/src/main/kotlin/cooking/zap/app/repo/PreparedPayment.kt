package cooking.zap.app.repo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** What an on-chain payment is prepared for. */
internal data class OnchainPayment(val address: String, val amountSats: Long)

/**
 * One payment the wallet prepared, held together with what it was prepared for ([K]: an invoice,
 * or an address and amount). It can only be taken out by naming the same thing, and only once.
 * Main thread only.
 */
internal class PreparedPayment<K : Any, V : Any> {
    private var request: Job? = null
    private var ready: Pair<K, V>? = null

    /**
     * Drops what was held or on its way, then asks the wallet to prepare [key].
     * [onAnswer] isn't called once something else was asked for, or after [clear].
     */
    fun prepare(
        scope: CoroutineScope,
        key: K,
        ask: suspend (K) -> Result<V>,
        onAnswer: (Result<V>) -> Unit
    ) {
        clear()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val answer = ask(key)
            // The wallet may not notice that it was cancelled, so its answer can still come.
            if (request !== coroutineContext.job) return@launch
            answer.onSuccess { ready = key to it }
            onAnswer(answer)
        }
        request = job
        job.start()
    }

    /** What was prepared for exactly [key], or null. */
    fun find(key: K): V? = ready?.takeIf { it.first == key }?.second

    /** [find], and nothing is held afterwards, so it can't be sent a second time. */
    fun take(key: K): V? = find(key).also { clear() }

    fun clear() {
        request?.cancel()
        request = null
        ready = null
    }
}
