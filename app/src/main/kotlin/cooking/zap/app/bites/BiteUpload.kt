package cooking.zap.app.bites

import android.content.Context
import cooking.zap.app.media.Mp4Cleaner
import cooking.zap.app.media.text
import cooking.zap.app.nostr.Blossom
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.HttpClientFactory
import cooking.zap.app.repo.BlossomRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Gets a Bite's video ready and puts it on a server. `BlossomRepository` can't be used for the
 * video: it doesn't report progress, sends it to where the server makes another file of it, and
 * doesn't say whether the server changed it.
 */
object BiteUpload {
    /**
     * Why a video can't be used. Another try with the same one gives the same answer, except after
     * [NOT_TAKEN]: none of the creator's servers took it.
     */
    enum class Problem {
        NOT_TAKEN,
        /** It was here, and isn't anymore. */
        MISSING,
        /** The phone didn't hand it over. */
        UNOPENED,
        TYPE, SIZE, LENGTH, UNREADABLE, LOCATION,
    }

    class Unusable(val problem: Problem) : Exception(problem.name)

    /** @param isTheServers it answered, so the connection isn't the problem. */
    sealed class Failure(why: String, val isTheServers: Boolean) : Exception(why) {
        class Stalled : Failure("stalled", false)
        class Refused(val code: Int) : Failure("refused: $code", true)
        class BadAnswer : Failure("bad answer", true)
        class NoServer : Failure("no server", true)
    }

    /** A video without its location: the only kind that's uploaded. */
    class Ready(val bytes: ByteArray, val mime: String, val look: Look)

    /** What the phone can tell about a video. The size is as it's shown. */
    data class Look(val seconds: Double, val width: Int? = null, val height: Int? = null)

    const val MOST_BYTES = 50L * 1024 * 1024
    /** A slow connection can take a while, and the server may check the date when it's done. */
    private const val SIGNED_FOR_SECONDS = 60L * 60
    private const val POSTER_MS = 30_000L
    private const val MOST_ANSWER_BYTES = 64L * 1024

    // Getting it ready

    /** Checks and cleans a copy. The file stays as it is, and nothing is uploaded. */
    suspend fun prepare(file: File, look: (File) -> Look? = BiteMedia::look): Ready = withContext(Dispatchers.IO) {
        if (!file.isFile) throw Unusable(Problem.MISSING)
        if (file.length() > MOST_BYTES) throw Unusable(Problem.SIZE)
        val bytes = try {
            file.readBytes()
        } catch (_: IOException) {
            throw Unusable(Problem.MISSING)
        }
        if (bytes.size > MOST_BYTES) throw Unusable(Problem.SIZE)
        val mime = mime(bytes)
        val seen = look(file)?.takeIf { it.seconds.isFinite() && it.seconds > 0 } ?: throw Unusable(Problem.UNREADABLE)
        if (BiteRules.tooLong(seen.seconds)) throw Unusable(Problem.LENGTH)
        ensureActive()
        try {
            Mp4Cleaner.clean(bytes)
        } catch (_: Mp4Cleaner.Uncleanable) {
            throw Unusable(Problem.LOCATION)
        }
        Ready(bytes, mime, seen)
    }

    /** By what's in the file: the name can say anything. */
    private fun mime(bytes: ByteArray): String {
        if (!Mp4Cleaner.looksLikeMp4(bytes)) throw Unusable(Problem.TYPE)
        // Files from before there was an `ftyp` are QuickTime.
        return if (bytes.text(4, 4) != "ftyp" || bytes.text(8, 4) == "qt  ") "video/quicktime" else "video/mp4"
    }

    // Sending it

    private val http by lazy {
        // `BiteUploadWatch` decides when it's taking too long, a little sooner than these.
        HttpClientFactory.createHttpClient(connectTimeoutSeconds = 30, readTimeoutSeconds = 180, writeTimeoutSeconds = 60)
            .newBuilder().followSslRedirects(false).build()
    }

    /**
     * Tries the servers in turn.
     *
     * @param authorization the header for all of them.
     * @param onProgress gets 0 to 1, and starts again with the next server.
     * @param isSafe which addresses may get it.
     */
    suspend fun send(
        video: Ready,
        servers: List<String>,
        authorization: String,
        client: OkHttpClient = http,
        isSafe: (HttpUrl) -> Boolean = { it.isHttps },
        onProgress: (Double) -> Unit,
    ): BiteDraft.Video {
        val hash = Blossom.sha256Hex(video.bytes)
        var failure: Exception = Failure.NoServer()
        for (server in servers) {
            // Not `/media`, which makes another file of it.
            val url = "${server.trimEnd('/')}/upload".toHttpUrlOrNull()?.takeIf(isSafe) ?: continue
            try {
                return stored(video, hash, put(video, url, authorization, client, onProgress))
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                failure = e
            }
        }
        throw failure
    }

    private suspend fun put(
        video: Ready, url: HttpUrl, authorization: String, client: OkHttpClient, onProgress: (Double) -> Unit,
    ): String = coroutineScope {
        val watch = BiteUploadWatch(onProgress)
        val request = Request.Builder().url(url).header("Authorization", authorization).put(Body(video, watch)).build()
        val answer = async { client.newCall(request).answer() }
        val clock = launch {
            while (!watch.isStalled) {
                delay(1000)
                watch.tick()
            }
            answer.cancel()
        }
        try {
            answer.await()
        } catch (e: CancellationException) {
            if (watch.isStalled) throw Failure.Stalled()
            throw e
        } finally {
            clock.cancel()
        }
    }

    private class Body(private val video: Ready, private val watch: BiteUploadWatch) : RequestBody() {
        override fun contentType() = video.mime.toMediaType()
        override fun contentLength() = video.bytes.size.toLong()

        override fun writeTo(sink: BufferedSink) {
            var sent = 0
            while (sent < video.bytes.size) {
                val part = minOf(PART, video.bytes.size - sent)
                sink.write(video.bytes, sent, part)
                sink.flush()
                sent += part
                watch.moved(sent.toLong(), video.bytes.size.toLong())
            }
        }
    }

    private const val PART = 32 * 1024

    private suspend fun Call.answer(): String = suspendCancellableCoroutine { waiting ->
        waiting.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = waiting.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val said = try {
                    response.use { if (it.isSuccessful) it.peekBody(MOST_ANSWER_BYTES).string() else throw Failure.Refused(it.code) }
                } catch (e: Exception) {
                    return waiting.resumeWithException(e)
                }
                waiting.resume(said)
            }
        })
    }

    /** What the server made of it, which can differ from what was sent. */
    fun stored(video: Ready, hash: String, answer: String): BiteDraft.Video {
        val said = runCatching { Json.parseToJsonElement(answer) as? JsonObject }.getOrNull() ?: throw Failure.BadAnswer()
        fun text(name: String) = (said[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val url = text("url")?.takeIf(::isSecure) ?: throw Failure.BadAnswer()
        return BiteDraft.Video(
            url = url,
            mime = servedType(text("type"), url, video.mime),
            size = (said["size"] as? JsonPrimitive)?.content?.toLongOrNull()?.takeIf { it > 0 } ?: video.bytes.size.toLong(),
            seconds = video.look.seconds,
            width = video.look.width,
            height = video.look.height,
            hash = hash.takeIf { text("sha256").equals(it, ignoreCase = true) },
        )
    }

    private val VIDEO_TYPE = Regex("video/[a-z0-9_.+-]+")

    private fun servedType(said: String?, url: String, sent: String): String {
        said?.lowercase()?.takeIf(VIDEO_TYPE::matches)?.let { return it }
        return when (url.toHttpUrlOrNull()?.pathSegments?.lastOrNull()?.substringAfterLast('.', "")?.lowercase()) {
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            else -> sent
        }
    }

    private fun isSecure(url: String): Boolean = url.none { it.isWhitespace() } && url.toHttpUrlOrNull()?.isHttps == true

    // All of it, for an account

    suspend fun video(context: Context, file: File, signer: NostrSigner, onProgress: (Double) -> Unit): BiteDraft.Video {
        val video = prepare(file)
        val servers = BlossomRepository.uploadOrder(BlossomRepository.readServersFromPrefs(context, signer.pubkeyHex))
        val hash = withContext(Dispatchers.Default) { Blossom.sha256Hex(video.bytes) }
        val authorization = Blossom.createUploadAuth(signer, hash, SIGNED_FOR_SECONDS)
        try {
            return withContext(Dispatchers.Default) { send(video, servers, authorization, onProgress = onProgress) }
        } catch (e: Failure) {
            throw if (e.isTheServers) Unusable(Problem.NOT_TAKEN) else e
        }
    }

    /**
     * A still from just after the start, on the same servers. A Bite is fine without one, so it's
     * left out when it fails or takes long.
     */
    suspend fun poster(context: Context, file: File, signer: NostrSigner): String? = within(POSTER_MS) {
        val still = BiteMedia.still(file) ?: return@within null
        BlossomRepository(context, signer.pubkeyHex).uploadMedia(still, "image/jpeg", "jpg", signer).takeIf(::isSecure)
    }

    /** Null when it fails or takes longer, also when the work doesn't stop: a signer app may never answer. */
    suspend fun within(ms: Long, work: suspend () -> String?): String? {
        val working = CoroutineScope(SupervisorJob() + Dispatchers.IO).async { work() }
        return try {
            withTimeoutOrNull(ms) { working.await() }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            working.cancel()
        }
    }
}

/**
 * Follows one upload: how far it is, and whether it still moves. Counts ticks, not time, so the
 * time the app was paused doesn't count.
 */
class BiteUploadWatch(private val onProgress: (Double) -> Unit) {
    private var idle = 0
    private var isSent = false

    @get:Synchronized
    val isStalled: Boolean get() = idle >= if (isSent) LONGEST_ANSWER else LONGEST

    /** Once a second. */
    @Synchronized
    fun tick() {
        idle++
    }

    fun moved(sent: Long, of: Long) {
        synchronized(this) {
            idle = 0
            isSent = of > 0 && sent >= of
        }
        if (of > 0) onProgress(minOf(1.0, sent.toDouble() / of))
    }

    companion object {
        /** Seconds in which nothing moved. */
        const val LONGEST = 30
        /** Once it's all sent, the server may take a while to process it. */
        const val LONGEST_ANSWER = 120
    }
}
