package cooking.zap.app.relay

import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.Nip11
import cooking.zap.app.nostr.Nip65
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RelayMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

enum class OnboardingPhase(val display: String) {
    CONNECTING("Connecting to bootstrap relays..."),
    DISCOVERING("Discovering relays..."),
    SELECTING("Selecting the perfect relays..."),
    TESTING("Testing relays..."),
    WALLET_SETUP("Setting up your wallet..."),
    BROADCASTING("Broadcasting relay list..."),
    DONE("Done!"),
    FAILED("Using default relays")
}

object RelayProber {
    private const val TAG = "RelayProber"
    val BOOTSTRAP = listOf("wss://relay.primal.net", "wss://indexer.coracle.social", "wss://relay.nos.social")
    const val HARVEST_LIMIT = 500
    const val MIN_FREQUENCY = 3
    const val TOP_EXCLUDE = 5
    const val CANDIDATES_TO_PROBE = 15
    const val PROBE_TIMEOUT_MS = 8000L
    const val NIP11_TIMEOUT_MS = 5000L
    private const val HARVEST_TIMEOUT_MS = 3000L

    /** The longest one round of tests takes, whatever the relays do. Harvesting before it has its own limits. */
    const val TEST_LIMIT_MS = 15_000L

    suspend fun discoverAndSelect(
        keypair: Keys.Keypair,
        onPhase: (OnboardingPhase) -> Unit,
        onProbing: (String) -> Unit = {}
    ): List<RelayConfig> = withContext(Dispatchers.IO) {
        val nip11Client = HttpClientFactory.createHttpClient(
            connectTimeoutSeconds = NIP11_TIMEOUT_MS / 1000,
            readTimeoutSeconds = NIP11_TIMEOUT_MS / 1000
        )
        val wsClient = HttpClientFactory.createRelayClient()
        try {
            select(
                harvest = ::harvestRelayLists,
                test = { url -> probe(url, keypair, nip11Client, wsClient) },
                onPhase = onPhase,
                onProbing = onProbing
            )
        } finally {
            HttpClientFactory.safeShutdownClient(nip11Client)
            HttpClientFactory.safeShutdownClient(wsClient)
        }
    }

    /** [discoverAndSelect] without the network. Which relays are kept: [SignUpRelays.choose]. */
    internal suspend fun select(
        harvest: suspend (onFirstEvent: () -> Unit) -> List<NostrEvent>,
        test: suspend (String) -> ProbeResult,
        onPhase: (OnboardingPhase) -> Unit = {},
        onProbing: (String) -> Unit = {},
        limitMs: Long = TEST_LIMIT_MS
    ): List<RelayConfig> = coroutineScope {
        onPhase(OnboardingPhase.CONNECTING)
        // Tested while the relay lists come in, so they don't make sign-up longer. The defaults
        // are for when no lists come.
        val known = (SignUpRelays.ALWAYS_TESTED + RelayConfig.DEFAULTS.map { it.url })
            .distinctBy(RelayConfig::normalizeForCompare)
        val knownTests = async { testAll(known, limitMs, test) }

        // 1. Harvest kind 10002 from the bootstrap relays
        val harvested = try {
            harvest { onPhase(OnboardingPhase.DISCOVERING) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Discovery failed: ${e.message}", e)
            emptyList()
        }
        Log.d(TAG, "Harvested ${harvested.size} relay list events")

        // 2. Tally relay URL frequency and filter to middle tier
        onPhase(OnboardingPhase.SELECTING)
        val candidates = filterMiddleTier(tallyRelayUrls(harvested))
        Log.d(TAG, "Selected ${candidates.size} candidates for probing: $candidates")

        // 3. Probe candidates concurrently
        val tested = if (candidates.isEmpty()) {
            Log.w(TAG, "No candidates, using defaults")
            knownTests.await()
        } else {
            onPhase(OnboardingPhase.TESTING)
            val wanted = candidates.map(RelayConfig::normalizeForCompare)
            val others = candidates.filter { url -> known.none { it == RelayConfig.normalizeForCompare(url) } }
            testAll(others, limitMs, test, onProbing) +
                knownTests.await().filter { it.url in SignUpRelays.ALWAYS_TESTED || it.url in wanted }
        }
        val passed = tested.count { it.answer == ProbeResult.Answer.ACCEPTED }
        Log.d(TAG, "$passed relays passed probing")

        // 4. Select
        val selected = SignUpRelays.choose(tested)
        Log.d(TAG, "Selected ${selected.size} relays: $selected")
        onPhase(if (candidates.isEmpty() || passed == 0) OnboardingPhase.FAILED else OnboardingPhase.DONE)
        selected.map { RelayConfig(it, read = true, write = true) }
    }

    /** Tests [urls] at the same time. One that isn't done after [limitMs] counts as silent and isn't waited for. */
    private suspend fun testAll(
        urls: List<String>,
        limitMs: Long,
        test: suspend (String) -> ProbeResult,
        onProbing: (String) -> Unit = {}
    ): List<ProbeResult> {
        // Its own scope: a test stuck in a blocking call can't be cancelled, and coroutineScope would wait for it.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val done = Channel<ProbeResult>(Channel.UNLIMITED)
        val results = ArrayList<ProbeResult>()
        try {
            for (url in urls) scope.launch {
                onProbing(url)
                done.send(
                    try {
                        test(url)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ProbeResult(url, ProbeResult.Answer.SILENT, reason = "Error: ${e.message}")
                    }
                )
            }
            withTimeoutOrNull(limitMs) { repeat(urls.size) { results += done.receive() } }
        } finally {
            scope.cancel()
        }
        return results + urls.filter { url -> results.none { it.url == url } }
            .map { ProbeResult(it, ProbeResult.Answer.SILENT, reason = "Time limit") }
    }

    private suspend fun harvestRelayLists(onFirstEvent: () -> Unit = {}): List<NostrEvent> {
        val client = HttpClientFactory.createRelayClient()

        val events = mutableListOf<NostrEvent>()

        for (bootstrapUrl in BOOTSTRAP) {
            try {
                val relay = Relay(RelayConfig(bootstrapUrl, read = true, write = false), client)
                relay.autoReconnect = false
                relay.connect()

                val connected = withTimeoutOrNull(5000L) {
                    while (!relay.isConnected) delay(100)
                    true
                } ?: false

                if (!connected) {
                    relay.disconnect()
                    continue
                }

                val subId = "harvest-${System.currentTimeMillis()}"
                val filter = Filter(kinds = listOf(10002), limit = HARVEST_LIMIT)
                relay.send(ClientMessage.req(subId, filter))

                // Collect events until EOSE or timeout.
                // Use a CompletableDeferred to break out of collect on EOSE.
                val done = CompletableDeferred<Unit>()
                val collectJob = coroutineScope {
                    launch {
                        relay.messages.collect { msg ->
                            when (msg) {
                                is RelayMessage.EventMsg -> {
                                    if (msg.subscriptionId == subId) {
                                        if (events.isEmpty()) onFirstEvent()
                                        events.add(msg.event)
                                    }
                                }
                                is RelayMessage.Eose -> {
                                    if (msg.subscriptionId == subId) {
                                        relay.send(ClientMessage.close(subId))
                                        done.complete(Unit)
                                    }
                                }
                                else -> {}
                            }
                        }
                    }.also { job ->
                        // Cancel collection on EOSE or timeout
                        launch {
                            withTimeoutOrNull(HARVEST_TIMEOUT_MS) { done.await() }
                            job.cancel()
                        }
                    }
                }

                relay.disconnect()
                // If we got enough from the first relay, skip the second
                if (events.size >= HARVEST_LIMIT / 2) break
            } catch (e: Exception) {
                Log.w(TAG, "Failed to harvest from $bootstrapUrl: ${e.message}")
            }
        }

        HttpClientFactory.safeShutdownClient(client)
        return events
    }

    private fun tallyRelayUrls(events: List<NostrEvent>): Map<String, Int> {
        val tally = HashMap<String, Int>()
        for (event in events) {
            val relays = Nip65.parseRelayList(event)
            for (relay in relays) {
                val url = relay.url.trimEnd('/')
                if (RelayConfig.isValidUrl(url)) {
                    tally[url] = (tally[url] ?: 0) + 1
                }
            }
        }
        return tally
    }

    private fun filterMiddleTier(tally: Map<String, Int>): List<String> {
        val sorted = tally.entries.sortedByDescending { it.value }
        return sorted
            .drop(TOP_EXCLUDE)                    // skip mega-relays
            .filter { it.value >= MIN_FREQUENCY } // skip too-obscure
            .take(CANDIDATES_TO_PROBE)
            .map { it.key }
    }

    private suspend fun probe(
        url: String,
        keypair: Keys.Keypair,
        nip11Client: OkHttpClient,
        wsClient: OkHttpClient
    ): ProbeResult {
        val startTime = System.currentTimeMillis()

        // NIP-11 check — null (no doc) is OK, restrictive fields cause rejection
        val relayInfo = Nip11.fetchRelayInfo(url, nip11Client)
        if (relayInfo != null && !relayInfo.isOpenPublicRelay()) {
            return ProbeResult(url, ProbeResult.Answer.REFUSED, reason = "NIP-11: restricted")
        }

        // Ephemeral write test: connect, send kind 20242, await OK
        val relay = Relay(RelayConfig(url, read = true, write = true), wsClient)
        relay.autoReconnect = false
        return try {
            relay.connect()

            val connected = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                while (!relay.isConnected) delay(100)
                true
            } ?: false
            if (!connected) return ProbeResult(url, ProbeResult.Answer.SILENT, reason = "Connection timeout")

            val event = NostrEvent.create(
                privkey = keypair.privkey,
                pubkey = keypair.pubkey,
                kind = 20242,
                content = ""
            )
            coroutineScope {
                // Listens before the event goes out, or a fast answer would be missed.
                val answer = async(start = CoroutineStart.UNDISPATCHED) {
                    relay.messages.filterIsInstance<RelayMessage.Ok>().first { it.eventId == event.id }
                }
                relay.send(ClientMessage.event(event))
                val ok = withTimeoutOrNull(PROBE_TIMEOUT_MS) { answer.await() }
                answer.cancel()
                val latency = System.currentTimeMillis() - startTime
                when {
                    ok == null -> ProbeResult(url, ProbeResult.Answer.SILENT, reason = "OK timeout")
                    ok.accepted -> ProbeResult(url, ProbeResult.Answer.ACCEPTED, latency, "OK")
                    else -> ProbeResult(url, ProbeResult.Answer.REFUSED, latency, "Rejected: ${ok.message}")
                }
            }
        } finally {
            relay.disconnect()
        }
    }
}
