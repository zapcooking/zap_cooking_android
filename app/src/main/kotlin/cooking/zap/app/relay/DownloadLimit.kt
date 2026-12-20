package cooking.zap.app.relay

import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.IOException

/**
 * Most bytes one picture may download. The image loader can hold a whole file in memory, and any
 * post can point it at any file. 32 MB leaves room for full-size camera photos and the largest
 * animated GIF found in the food feed (22.5 MB).
 */
const val MAX_IMAGE_DOWNLOAD_BYTES = 32L * 1024 * 1024

/** The file is over the limit, so asking again can't help. */
class DownloadTooLargeException(maxBytes: Long) : IOException("Download is larger than $maxBytes bytes")

/**
 * This client with a cap on every response: going over it fails the read like a dropped
 * connection. Bytes are counted as they arrive, because the size header can be missing or wrong;
 * the header is only used to give up earlier. Connections are still shared with this client,
 * which itself stays uncapped.
 */
fun OkHttpClient.withDownloadLimit(maxBytes: Long = MAX_IMAGE_DOWNLOAD_BYTES): OkHttpClient =
    newBuilder().addInterceptor { chain ->
        val response = chain.proceed(chain.request())
        val body = response.body ?: return@addInterceptor response
        if (body.contentLength() > maxBytes) {
            response.close()
            throw DownloadTooLargeException(maxBytes)
        }
        val counted = object : ForwardingSource(body.source()) {
            private var total = 0L
            override fun read(sink: Buffer, byteCount: Long): Long {
                val read = super.read(sink, byteCount)
                if (read > 0) total += read
                if (total > maxBytes) throw DownloadTooLargeException(maxBytes)
                return read
            }
        }
        response.newBuilder()
            .body(counted.buffer().asResponseBody(body.contentType(), body.contentLength()))
            .build()
    }.build()
