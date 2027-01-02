package cooking.zap.app.bites

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSink
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import cooking.zap.app.relay.HttpClientFactory
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps the clips a cook is watching on the phone, so a repeat or a swipe back doesn't
 * download them again. What was watched longest ago goes first when it's full. Only for while
 * the app runs: a new start empties it.
 *
 * It only ever saves a download. If it can't be used, because the phone is full for example,
 * clips play from the network as they would without it.
 */
@OptIn(UnstableApi::class)
class BiteStore(folder: File, limit: Long, private val network: DataSource.Factory) : DataSource.Factory {
    private val clips: Clips

    init {
        SimpleCache.delete(folder, null)
        // The other constructors keep an index in a database, to open large stores faster.
        @Suppress("DEPRECATION")
        clips = Clips(SimpleCache(folder, LeastRecentlyUsedCacheEvictor(limit)))
    }

    override fun createDataSource(): DataSource = CacheDataSource.Factory()
        .setCache(clips)
        .setCacheKeyFactory(::keyOf)
        .setUpstreamDataSourceFactory { WholeSource(network.createDataSource()) }
        .setCacheWriteDataSinkFactory { SpareSink(CacheDataSink(clips, CacheDataSink.DEFAULT_FRAGMENT_SIZE)) }
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        .createDataSource()

    companion object {
        /** Three of the largest clips we post (50 MB): the one playing, the next and the one before. */
        const val LIMIT_BYTES = 150L * 1024 * 1024

        @Volatile private var store: BiteStore? = null

        /** One for the whole app: two can't share a folder. */
        fun of(context: Context): BiteStore = store ?: synchronized(this) {
            store ?: BiteStore(
                File(context.applicationContext.cacheDir, "bites"),
                LIMIT_BYTES,
                OkHttpDataSource.Factory(HttpClientFactory.getMediaClient()),
            ).also { store = it }
        }
    }
}

/** The stored clips. Answers "not here" where [cache] would stop the clip with an error. */
@OptIn(UnstableApi::class)
private class Clips(private val cache: Cache) : Cache by cache {
    private val lengths = ConcurrentHashMap<String, Long>()

    override fun startReadWriteNonBlocking(key: String, position: Long, length: Long): CacheSpan? {
        if (key.startsWith(ASK_AGAIN)) return null
        return try {
            cache.startReadWriteNonBlocking(key, position, length).also { if (it?.isCached == false) keepLength(key) }
        } catch (_: Cache.CacheException) {
            null
        }
    }

    override fun applyContentMetadataMutations(key: String, mutations: ContentMetadataMutations) {
        (mutations.editedValues[ContentMetadata.KEY_CONTENT_LENGTH] as? Long)?.let { lengths[key] = it }
        try {
            cache.applyContentMetadataMutations(key, mutations)
        } catch (_: Cache.CacheException) {
            // Only the copy on disk is missing, and that isn't read again.
        }
    }

    /**
     * [cache] forgets a clip's length when Android clears its files, even if the clip is being
     * read. Without it, the next repeat asks the server for what comes after the end.
     */
    private fun keepLength(key: String) {
        val length = lengths[key] ?: return
        if (ContentMetadata.getContentLength(cache.getContentMetadata(key)) != C.LENGTH_UNSET.toLong()) return
        // Not [cache]'s own: an error here would leave the clip locked, and it's never stored again.
        applyContentMetadataMutations(key, ContentMetadataMutations().also { ContentMetadataMutations.setContentLength(it, length) })
    }
}

/**
 * A stream's playlist can change while it plays, so it's asked for again. The pieces it lists
 * don't change. Its address needn't say what it is, but the player allows compression only for
 * playlists and keys, never for video.
 */
@OptIn(UnstableApi::class)
private fun keyOf(request: DataSpec): String {
    val key = CacheKeyFactory.DEFAULT.buildCacheKey(request)
    return if (request.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)) ASK_AGAIN + key else key
}

private const val ASK_AGAIN = "ask again "

/** An end before the promised length is an error, which the player resumes from, not the end of the clip. */
@OptIn(UnstableApi::class)
private class WholeSource(private val source: DataSource) : DataSource by source {
    private var left = C.LENGTH_UNSET.toLong()

    override fun open(dataSpec: DataSpec): Long = source.open(dataSpec).also { left = it }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = source.read(buffer, offset, length)
        if (left == C.LENGTH_UNSET.toLong()) return count
        if (count == C.RESULT_END_OF_INPUT && left > 0) throw EOFException("The download stopped $left bytes early")
        if (count > 0) left -= count
        return count
    }

    // Java's default methods aren't delegated.
    override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders
}

/**
 * Writes to [sink] while that works. The clip goes on when it doesn't.
 *
 * A download that doesn't say how long it is isn't written: nobody can tell a whole one from
 * one that was cut off.
 */
@OptIn(UnstableApi::class)
internal class SpareSink(private val sink: DataSink) : DataSink {
    private var works = false

    override fun open(dataSpec: DataSpec) {
        works = dataSpec.length != C.LENGTH_UNSET.toLong()
        if (works) attempt { sink.open(dataSpec) }
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        if (works) attempt { sink.write(buffer, offset, length) }
    }

    override fun close() = attempt { sink.close() }

    private inline fun attempt(step: () -> Unit) {
        try {
            step()
        } catch (_: IOException) {
            works = false
        }
    }
}
