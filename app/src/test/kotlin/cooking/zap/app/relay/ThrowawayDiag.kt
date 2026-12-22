package cooking.zap.app.relay

/** Throwaway: what the relays were doing when a wait ran out. */
object ThrowawayDiag {
    fun dump(what: String, pool: RelayPool, urls: List<String>, requests: Int, extra: String = "") {
        val out = StringBuilder("DIAG ==== $what count=${pool.connectedCount.value} requests=$requests $extra\n")
        val index = RelayPool::class.java.getDeclaredField("relayIndex").apply { isAccessible = true }.get(pool) as Map<*, *>
        for (url in urls) {
            val relay = index[url] as Relay?
            val socket = relay?.let { Relay::class.java.getDeclaredField("webSocket").apply { isAccessible = true }.get(it) }
            out.append("DIAG $url known=${relay != null} connected=${relay?.isConnected} socket=${socket != null} last=${relay?.connectionState?.replayCache} cooldown=${relay?.cooldownUntil}\n")
        }
        for ((thread, frames) in Thread.getAllStackTraces()) {
            val name = thread.name
            if (listOf("relay-", "OkHttp", "MockWebServer", "DefaultDispatcher").none { it in name }) continue
            out.append("DIAG thread $name ${thread.state}: ${frames.take(7).joinToString(" < ") { it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber }}\n")
        }
        print(out)
    }
}
