package cooking.zap.app.bites

import android.content.SharedPreferences
import cooking.zap.app.fresh.FeedRelay
import cooking.zap.app.relay.HttpClientFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Which creators are in Fresh: the Bites tab shows only their clips. The relay doesn't say why
 * someone is in, and the app must never say or guess it. The same for every account.
 */
class FreshCooks(
    private val prefs: SharedPreferences,
    /** Those of the asked accounts that are in Fresh. Throws when it can't say. */
    private val ask: suspend (List<String>) -> Set<String>,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    enum class Answer { YES, NO, FAILED }

    @Serializable
    private data class Saved(val yes: Boolean, val at: Long)

    private val saved = ConcurrentHashMap(
        prefs.getString(ANSWERS, null)
            ?.let { runCatching { json.decodeFromString(format, it) }.getOrNull() }.orEmpty()
    )
    private val _answers = MutableStateFlow<Map<String, Answer>>(emptyMap())

    /** Who was asked about since the app started. Someone who isn't in here is still being asked about. */
    val answers: StateFlow<Map<String, Answer>> = _answers

    private val mutex = Mutex()

    /**
     * Asks about those without an answer from the past hour. Until the new answer is in, the old
     * one stands. When the relay can't say, a yes holds for a day.
     */
    suspend fun check(creators: Collection<String>) = mutex.withLock {
        // The relay turns down a whole request over one of these, and nobody in Fresh has one.
        val (real, odd) = creators.distinct().partition { ACCOUNT.matches(it) }
        val known = real.mapNotNull { creator -> saved[creator]?.takeIf(::isFresh)?.let { creator to it.yes } }.toMap()
        _answers.update { it + odd.associateWith { Answer.NO } + known.mapValues { (_, yes) -> answer(yes) } }
        val unknown = real - known.keys
        for (batch in unknown.chunked(MAX_PER_REQUEST)) {
            val inFresh = try {
                ask(batch)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (inFresh != null) {
                val at = nowMs()
                batch.forEach { saved[it] = Saved(it in inFresh, at) }
                save()
                _answers.update { it + batch.associateWith { creator -> answer(creator in inFresh) } }
            } else {
                _answers.update { it + batch.associateWith { creator -> if (stillYes(creator)) Answer.YES else Answer.FAILED } }
            }
        }
    }

    /** Before the list starts over: only what the past hour's answers say still counts. */
    fun startOver() = _answers.update { all -> all.filter { it.value != Answer.FAILED && saved[it.key]?.let(::isFresh) == true } }

    /** Before trying again: those we couldn't get an answer for are being asked about once more. */
    fun forgetFailures() = _answers.update { all -> all.filterValues { it != Answer.FAILED } }

    private fun answer(yes: Boolean) = if (yes) Answer.YES else Answer.NO

    // Below zero when the phone's clock was set back.
    private fun age(answer: Saved) = nowMs() - answer.at
    private fun isFresh(answer: Saved) = age(answer) in 0 until HOUR_MS
    private fun stillYes(creator: String) = saved[creator]?.let { it.yes && age(it) in 0 until DAY_MS } == true

    private fun save() {
        saved.entries.removeIf { age(it.value) !in 0 until DAY_MS }
        prefs.edit().putString(ANSWERS, json.encodeToString(format, saved)).apply()
    }

    companion object {
        /** The most the relay takes at once. */
        const val MAX_PER_REQUEST = 250
        const val HOUR_MS = 60 * 60 * 1000L
        private const val DAY_MS = 24 * HOUR_MS
        private const val ANSWERS = "answers"
        private val ACCOUNT = Regex("[0-9a-f]{64}")
        private val json = Json { ignoreUnknownKeys = true }
        private val format = MapSerializer(String.serializer(), Saved.serializer())
    }
}

/** `POST /trust` on the Fresh relay. It isn't told who asks. */
class FreshLookup(
    private val url: String = "https://${FeedRelay.HOST}/trust",
    private val client: OkHttpClient = HttpClientFactory.getShortTimeoutClient(),
) {
    @Serializable
    private data class Question(val pubkeys: List<String>)

    /** No default on purpose: an answer without the list is a failure, not "nobody". */
    @Serializable
    private data class Reply(val trusted: List<String>)

    suspend fun ask(creators: List<String>): Set<String> = withContext(Dispatchers.IO) {
        val body = json.encodeToString(Question.serializer(), Question(creators)).toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url).post(body).build()).execute().use { answer ->
            // Busy (429) or just started (503) says nothing about anyone.
            if (!answer.isSuccessful) throw IOException("HTTP ${answer.code}")
            json.decodeFromString(Reply.serializer(), answer.body?.string().orEmpty()).trusted.toSet()
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
