package cooking.zap.app.relay

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.CopyOnWriteArrayList

/** Hands a [Relay] sockets that go nowhere, so a test decides when and in what order things happen. */
internal class FakeSocketClient(
    /** Runs after a socket is made and before the relay gets it. */
    private val beforeReturning: (FakeSocket) -> Unit = {},
) : OkHttpClient() {
    val sockets = CopyOnWriteArrayList<FakeSocket>()

    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
        FakeSocket(request, listener).also {
            sockets += it
            beforeReturning(it)
        }
}

internal class FakeSocket(private val request: Request, val listener: WebSocketListener) : WebSocket {
    val sent = CopyOnWriteArrayList<String>()
    @Volatile var cancelled = false
        private set

    /** What OkHttp does once the relay has answered the handshake. */
    fun open() = listener.onOpen(
        this,
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Switching Protocols").build(),
    )

    override fun send(text: String): Boolean = sent.add(text)
    override fun send(bytes: ByteString): Boolean = true
    override fun close(code: Int, reason: String?): Boolean = true
    override fun cancel() {
        cancelled = true
    }
    override fun queueSize(): Long = 0
    override fun request(): Request = request
}

internal fun waitUntil(ms: Long = 10_000, check: () -> Boolean): Boolean {
    val end = System.nanoTime() + ms * 1_000_000
    while (!check()) {
        if (System.nanoTime() > end) return false
        Thread.sleep(5)
    }
    return true
}
