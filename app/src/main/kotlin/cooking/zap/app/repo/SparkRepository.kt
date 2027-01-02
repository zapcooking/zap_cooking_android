package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import breez_sdk_spark.Bolt11InvoiceDescription
import breez_sdk_spark.CheckLightningAddressRequest
import breez_sdk_spark.ClaimDepositRequest
import breez_sdk_spark.ConnectRequest
import breez_sdk_spark.DepositInfo
import breez_sdk_spark.EventListener
import breez_sdk_spark.GetInfoRequest
import breez_sdk_spark.ListPaymentsRequest
import breez_sdk_spark.ListUnclaimedDepositsRequest
import breez_sdk_spark.Network
import breez_sdk_spark.OnchainConfirmationSpeed
import breez_sdk_spark.PaymentDetails
import breez_sdk_spark.PaymentMethod
import breez_sdk_spark.PaymentRequest
import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.PaymentType
import breez_sdk_spark.PrepareSendPaymentRequest
import breez_sdk_spark.ReceivePaymentMethod
import breez_sdk_spark.ReceivePaymentRequest
import breez_sdk_spark.RegisterLightningAddressRequest
import breez_sdk_spark.SdkEvent
import breez_sdk_spark.SdkException
import breez_sdk_spark.Seed
import breez_sdk_spark.SendPaymentMethod
import breez_sdk_spark.SendPaymentOptions
import breez_sdk_spark.SendPaymentRequest
import breez_sdk_spark.StableBalanceActiveLabel
import breez_sdk_spark.StableBalanceConfig
import breez_sdk_spark.StableBalanceToken
import breez_sdk_spark.UpdateUserSettingsRequest
import breez_sdk_spark.SyncWalletRequest
import breez_sdk_spark.connect
import breez_sdk_spark.defaultConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import cooking.zap.app.BuildConfig
import cooking.zap.app.nostr.Keys
import java.io.File
import java.math.BigInteger
import java.security.SecureRandom

private const val KEY_MNEMONIC = "spark_mnemonic"
private const val KEY_SEED_ACKED = "seed_backup_acked"

/** Phrases a later one took the place of, oldest first, one per line. In the same file as the current one. */
private const val KEY_KEPT_PHRASES = "spark_kept_mnemonics"

private fun normalizePhrase(phrase: String): String =
    phrase.trim().lowercase().replace(Regex("\\s+"), " ")

/**
 * Make [mnemonic] the current phrase. A different phrase already stored may be the only copy of a
 * wallet's money, so it is kept, in the same write. The backup ack was for the old phrase, so it goes.
 *
 * False if the old phrase can't be read or either one can't be saved. Then nothing has changed.
 */
internal fun replacePhrase(prefs: SharedPreferences, mnemonic: String): Boolean {
    val old: String?
    val oldKept: String?
    val oldAcked: Boolean
    try {
        old = prefs.getString(KEY_MNEMONIC, null)
        oldKept = prefs.getString(KEY_KEPT_PHRASES, null)
        oldAcked = prefs.getBoolean(KEY_SEED_ACKED, false)
    } catch (e: Exception) {
        return false // stored, but it can't be decrypted
    }
    val kept = (oldKept.orEmpty().lines() + listOfNotNull(old).map(::normalizePhrase))
        .filter { it.isNotBlank() && it != normalizePhrase(mnemonic) }
        .distinct()
        .joinToString("\n")
        .ifEmpty { null }

    fun write(phrase: String?, keptPhrases: String?, acked: Boolean): Boolean = try {
        val edit = prefs.edit()
            .putOrRemove(KEY_MNEMONIC, phrase)
            .putOrRemove(KEY_KEPT_PHRASES, keptPhrases)
        if (acked) edit.putBoolean(KEY_SEED_ACKED, true) else edit.remove(KEY_SEED_ACKED)
        // commit, not apply: only commit says whether it reached the disk.
        edit.commit() &&
            prefs.getString(KEY_MNEMONIC, null) == phrase &&
            prefs.getString(KEY_KEPT_PHRASES, null) == keptPhrases
    } catch (e: Exception) {
        false
    }

    if (write(mnemonic, kept, acked = false)) return true
    // A commit that fails has still changed the copy in memory, so put that back.
    write(old, oldKept, oldAcked)
    return false
}

private fun SharedPreferences.Editor.putOrRemove(key: String, value: String?): SharedPreferences.Editor =
    if (value != null) putString(key, value) else remove(key)

/**
 * The phrase stored in [prefs], or if there is none, the one from [derive], which is then saved.
 * A stored phrase may be the only copy of a wallet's money, so a default never replaces it.
 */
internal fun storedOrDefaultPhrase(prefs: SharedPreferences, derive: () -> String): String =
    prefs.getString(KEY_MNEMONIC, null)
        ?: derive().also { check(replacePhrase(prefs, it)) { "Could not save the default wallet" } }

/** Whether a recovery phrase is stored, and whether this phone can still read it. */
enum class StoredPhrase { NONE, READABLE, UNREADABLE }

internal fun storedPhrase(prefs: SharedPreferences): StoredPhrase = try {
    if (prefs.getString(KEY_MNEMONIC, null) != null) StoredPhrase.READABLE else StoredPhrase.NONE
} catch (e: Exception) {
    StoredPhrase.UNREADABLE // it can't be decrypted
}

/** The stored phrase, or null if there is none or it can't be read. [storedPhrase] tells which. */
internal fun readPhrase(prefs: SharedPreferences): String? = try {
    prefs.getString(KEY_MNEMONIC, null)
} catch (e: Exception) {
    null
}

class SparkRepository(
    private val context: Context,
    pubkeyHex: String? = null
) : WalletProvider {
    private val TAG = "SparkRepository"

    companion object {
        private val BREEZ_API_KEY: String get() = BuildConfig.BREEZ_API_KEY

        /**
         * Spark's USDB stablecoin — the asset behind the wallet's opt-in USD
         * balance. The identifier is the token's own on-network id and is the
         * same value the web client uses, so a seed shared between the two
         * lands on the same token.
         */
        const val USDB_TOKEN_IDENTIFIER =
            "btkn1xgrvjwey5ngcagvap2dzzvsy4uk8ua9x69k82dwvt5e7ef9drm9qztux87"

        /**
         * Label the SDK keys the stable balance under. Written into
         * [StableBalanceConfig] at connect and read back off
         * `UserSettings.stableBalanceActiveLabel` to tell whether the user
         * has USD mode on.
         */
        const val USDB_LABEL = "USDB"

        /**
         * Fallback precision for USDB, used before the token metadata has
         * arrived (a wallet with a zero USDB balance reports no metadata at
         * all). USDB is a six-decimal token; getting this wrong would
         * misplace the decimal point on the first render.
         */
        const val DEFAULT_USDB_DECIMALS = 6

        // Domain Lightning addresses are registered under. `sats.zap.cooking`
        // is a CNAME to Breez's hosted LNURL server (breez.tips), registered
        // with Breez against this API key — the same setup the web and iOS
        // apps use. Passed to the SDK as `config.lnurlDomain` at connect time.
        private const val LNURL_DOMAIN = "sats.zap.cooking"

        // BIP39 English wordlist subset is large; for mnemonic generation we use
        // the SDK's Seed.Mnemonic which validates the mnemonic on connect.
        // We generate a 16-byte entropy and convert to mnemonic externally.
        // For now, we'll generate a random 12-word phrase placeholder that the user
        // should replace with a proper BIP39 mnemonic from the SDK's built-in generator.

        private val BIP39_WORDS: List<String> by lazy {
            // Load the BIP39 wordlist from the bundled resource, or use a minimal fallback
            try {
                val stream = SparkRepository::class.java.getResourceAsStream("/bip39-english.txt")
                stream?.bufferedReader()?.readLines()?.filter { it.isNotBlank() } ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private var encPrefs = createEncPrefs(pubkeyHex)

    fun reload(pubkeyHex: String?) {
        disconnect()
        encPrefs = createEncPrefs(pubkeyHex)
        _balance.value = null
        _stableBalance.value = StableBalanceState()
    }

    private fun createEncPrefs(pubkeyHex: String?) = EncryptedSharedPreferences.create(
        context,
        if (pubkeyHex != null) "wisp_spark_$pubkeyHex" else "wisp_spark",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    private var sdk: breez_sdk_spark.BreezSdk? = null
    private var eventListenerId: String? = null
    private var scope: CoroutineScope? = null

    private val _balance = MutableStateFlow<Long?>(null)
    override val balance: StateFlow<Long?> = _balance

    private val _isConnected = MutableStateFlow(false)
    override val isConnected: StateFlow<Boolean> = _isConnected

    /** The last [connect] ended in an error. It isn't tried again until the next [connect]. */
    private val _connectFailed = MutableStateFlow(false)
    val connectFailed: StateFlow<Boolean> = _connectFailed

    private val _statusLog = MutableSharedFlow<String>(extraBufferCapacity = 32)
    override val statusLog: SharedFlow<String> = _statusLog

    private val _paymentReceived = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    override val paymentReceived: SharedFlow<Long> = _paymentReceived

    private val _transactionsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    override val transactionsChanged: SharedFlow<Unit> = _transactionsChanged

    // True from connect() until the first Synced — the payment list trails
    // the balance while the SDK fills its local table, and UI reads this to
    // say "still counting" instead of showing stale history silently.
    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing

    // Identity pubkey from the SDK's GetInfoResponse — exposed for the
    // Wallet Info expandable in settings. Populated on first balance fetch
    // after connect.
    private val _identityPubkey = MutableStateFlow<String?>(null)
    val identityPubkey: StateFlow<String?> = _identityPubkey

    private val _unclaimedDeposits = MutableStateFlow<List<DepositInfo>>(emptyList())
    val unclaimedDeposits: StateFlow<List<DepositInfo>> = _unclaimedDeposits

    /**
     * The wallet's USD (USDB) balance and whether USD mode is switched on.
     *
     * Separate from [balance], which stays strictly satoshi-denominated —
     * `GetInfoResponse.balanceSats` is sats-only and tokens live in their own
     * `tokenBalances` map. The two are genuinely distinct piles of money and
     * are never summed.
     */
    private val _stableBalance = MutableStateFlow(StableBalanceState())
    val stableBalance: StateFlow<StableBalanceState> = _stableBalance

    private fun emitStatus(msg: String) {
        Log.d(TAG, msg)
        _statusLog.tryEmit(msg)
    }

    // --- Mnemonic management ---

    /** Never throws: the feed and the Wallet tab ask as they open. */
    fun storedPhrase(): StoredPhrase = storedPhrase(encPrefs)

    /** True if there is a phrase this phone can read, so a wallet to connect. */
    fun hasMnemonic(): Boolean = storedPhrase() == StoredPhrase.READABLE

    override fun hasConnection(): Boolean = hasMnemonic()

    fun newMnemonic(): String {
        val wordlist = requireWordlist()
        val random = SecureRandom()
        val entropy = ByteArray(16) // 128 bits → 12 words
        random.nextBytes(entropy)
        return entropyToMnemonic(entropy, wordlist)
    }

    /**
     * Generate a BIP39 mnemonic deterministically from a Nostr private key.
     * The same privkey always produces the same mnemonic, so a user's default
     * Spark wallet is recoverable on any device by signing in with their nsec.
     *
     * Does NOT auto-acknowledge the seed backup — iOS's equivalent leaves the
     * ack flag false so the "default wallet is secured by your key" welcome
     * banner can render, and Android should match. The user can dismiss the
     * banner by tapping it / acknowledging in the seed-view page.
     *
     * Never replaces a phrase already stored for this account: it returns that one instead.
     * To switch to the default wallet, pass [defaultMnemonic] to [saveMnemonic].
     */
    fun generateDefaultFromPrivkey(privkey: ByteArray): String =
        storedOrDefaultPhrase(encPrefs) { defaultMnemonic(privkey) }

    /** The phrase of this key's default wallet. Saves nothing. */
    fun defaultMnemonic(privkey: ByteArray): String =
        entropyToMnemonic(Keys.deriveSparkEntropy(privkey), requireWordlist())

    private fun requireWordlist(): List<String> {
        val wordlist = BIP39_WORDS
        if (wordlist.size < 2048) {
            error("BIP39 wordlist not available. Bundle bip39-english.txt in resources.")
        }
        return wordlist
    }

    private fun entropyToMnemonic(entropy: ByteArray, wordlist: List<String>): String {
        // SHA-256 hash of entropy for checksum
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(entropy)
        val checksumBits = entropy.size / 4 // 4 bits for 16 bytes

        // Convert entropy + checksum to bits
        val bits = StringBuilder()
        for (b in entropy) bits.append(String.format("%8s", Integer.toBinaryString(b.toInt() and 0xFF)).replace(' ', '0'))
        val hashBits = String.format("%8s", Integer.toBinaryString(hash[0].toInt() and 0xFF)).replace(' ', '0')
        bits.append(hashBits.substring(0, checksumBits))

        // Split into 11-bit groups
        val words = mutableListOf<String>()
        val bitStr = bits.toString()
        for (i in bitStr.indices step 11) {
            val end = minOf(i + 11, bitStr.length)
            val index = Integer.parseInt(bitStr.substring(i, end), 2)
            words.add(wordlist[index])
        }
        return words.joinToString(" ")
    }

    /** Validate a mnemonic: correct word count, all words in BIP39 wordlist, valid checksum. */
    fun validateMnemonic(mnemonic: String): String? {
        val words = mnemonic.trim().lowercase().split(Regex("\\s+"))
        if (words.size !in listOf(12, 15, 18, 21, 24)) {
            return "Recovery phrase must be 12, 15, 18, 21, or 24 words"
        }
        val wordlist = BIP39_WORDS
        if (wordlist.size < 2048) return null // can't validate without wordlist
        val invalid = words.filter { it !in wordlist }
        if (invalid.isNotEmpty()) {
            return "Invalid word${if (invalid.size > 1) "s" else ""}: ${invalid.take(3).joinToString(", ")}"
        }
        // Checksum validation
        val indices = words.map { wordlist.indexOf(it) }
        val bits = StringBuilder()
        for (idx in indices) {
            bits.append(String.format("%11s", Integer.toBinaryString(idx)).replace(' ', '0'))
        }
        val totalBits = words.size * 11
        val checksumBits = totalBits / 33
        val entropyBits = totalBits - checksumBits
        val entropyBytes = ByteArray(entropyBits / 8)
        for (i in entropyBytes.indices) {
            entropyBytes[i] = Integer.parseInt(bits.substring(i * 8, i * 8 + 8), 2).toByte()
        }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(entropyBytes)
        val hashBits = String.format("%8s", Integer.toBinaryString(hash[0].toInt() and 0xFF)).replace(' ', '0')
        val expectedChecksum = hashBits.substring(0, checksumBits)
        val actualChecksum = bits.substring(entropyBits, entropyBits + checksumBits)
        if (expectedChecksum != actualChecksum) {
            return "Invalid recovery phrase (checksum mismatch)"
        }
        return null
    }

    /**
     * Save a Spark mnemonic. Resets the seed-backup ack flag because
     * the previous acknowledgement applied to whatever mnemonic was in
     * place before — a newly-restored / newly-pasted wallet should be
     * treated as un-acked so the welcome / backup banner renders for
     * the new seed. Mirrors iOS `SparkWallet.saveMnemonic` which clears
     * the equivalent `spark_seed_acked_<pubkey>` UserDefaults key.
     *
     * A different phrase already stored is kept, see [replacePhrase]. Also stops the old wallet.
     * False if the phrase couldn't be saved: then the old phrase and wallet are as they were.
     */
    fun saveMnemonic(mnemonic: String): Boolean {
        if (!replacePhrase(encPrefs, mnemonic)) return false
        disconnect()
        _balance.value = null
        return true
    }

    fun getMnemonic(): String? = readPhrase(encPrefs)

    /** Remove the current phrase. Phrases kept by [saveMnemonic] stay. */
    fun clearMnemonic() {
        encPrefs.edit()
            .remove(KEY_MNEMONIC)
            .remove(KEY_SEED_ACKED)
            .apply()
        _balance.value = null
        _stableBalance.value = StableBalanceState()
        _isConnected.value = false
    }

    /**
     * True when the currently-saved mnemonic matches the deterministic
     * derivation `entropyToMnemonic(Keys.deriveSparkEntropy(privkey))` for
     * this account — i.e. the wallet is recoverable on any device by
     * signing in with the same key.
     *
     * Compares the stored mnemonic against the deterministic derivation
     * rather than relying on a sticky `spark_is_default` flag — a wallet
     * restored from a non-default NIP-78 backup correctly reports `false`
     * here even on a device where the user had previously generated the
     * default wallet (a stale flag was surfacing the "default wallet"
     * banner over a non-default restored wallet on iOS; mirror fix here).
     */
    fun isDefaultWallet(privkey: ByteArray): Boolean {
        val current = getMnemonic() ?: return false
        val wordlist = BIP39_WORDS
        if (wordlist.size < 2048) return false
        val derived = entropyToMnemonic(Keys.deriveSparkEntropy(privkey), wordlist)
        return normalizePhrase(current) == normalizePhrase(derived)
    }

    fun isSeedBackupAcknowledged(): Boolean = try {
        encPrefs.getBoolean(KEY_SEED_ACKED, false)
    } catch (e: Exception) {
        false // it can't be decrypted
    }

    fun setSeedBackupAcknowledged(acked: Boolean) {
        encPrefs.edit().putBoolean(KEY_SEED_ACKED, acked).apply()
    }

    // --- SDK lifecycle ---

    private val storageDir: File
        get() = File(context.filesDir, "spark_data").also { it.mkdirs() }

    override fun connect() {
        val mnemonic = getMnemonic() ?: run {
            emitStatus("No mnemonic configured")
            return
        }
        // The payment list trails the balance: the SDK's first sync fills the
        // local payments table, and until it lands listPayments returns stale
        // history. UI surfaces read this to say "still counting".
        _isSyncing.value = true

        scope?.cancel()
        _connectFailed.value = false
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope

        newScope.launch {
            try {
                emitStatus("Initializing Spark SDK...")

                val config = defaultConfig(Network.MAINNET)
                config.apiKey = BREEZ_API_KEY
                // Register USDB so the SDK can run the Bitcoin↔USDB
                // conversions behind the opt-in USD balance. Declaring the
                // token does nothing on its own — nothing converts until the
                // user turns USD mode on via [setStableBalanceEnabled], which
                // is what sets `UserSettings.stableBalanceActiveLabel`.
                config.stableBalanceConfig = StableBalanceConfig(
                    tokens = listOf(
                        StableBalanceToken(
                            label = USDB_LABEL,
                            tokenIdentifier = USDB_TOKEN_IDENTIFIER
                        )
                    )
                )
                config.lnurlDomain = LNURL_DOMAIN

                val seed = Seed.Mnemonic(mnemonic, null)
                val request = ConnectRequest(
                    config = config,
                    seed = seed,
                    storageDir = storageDir.absolutePath
                )

                val instance = connect(request)
                sdk = instance

                // Register event listener
                val listener = object : EventListener {
                    override suspend fun onEvent(e: SdkEvent) {
                        when (e) {
                            is SdkEvent.Synced -> {
                                emitStatus("Synced")
                                // A stable-balance conversion settles on the
                                // sync that follows its payment: the balance
                                // and the history row both land here, without
                                // a manual refresh.
                                _isSyncing.value = false
                                refreshBalanceInternal()
                                _transactionsChanged.tryEmit(Unit)
                            }
                            is SdkEvent.PaymentSucceeded -> {
                                emitStatus("Payment succeeded")
                                refreshBalanceInternal()
                                _transactionsChanged.tryEmit(Unit)
                                if (e.payment.paymentType == PaymentType.RECEIVE) {
                                    _paymentReceived.tryEmit(e.payment.amount.toLong() * 1000)
                                }
                            }
                            is SdkEvent.PaymentFailed -> {
                                emitStatus("Payment failed")
                                _transactionsChanged.tryEmit(Unit)
                            }
                            is SdkEvent.PaymentPending -> {
                                // Some payment types may surface here; refresh so any
                                // pending state is reflected without a manual reload.
                                emitStatus("Payment pending")
                                refreshBalanceInternal()
                                _transactionsChanged.tryEmit(Unit)
                            }
                            is SdkEvent.UnclaimedDeposits -> {
                                emitStatus("Unclaimed deposits: ${e.unclaimedDeposits.size}")
                                _unclaimedDeposits.value = e.unclaimedDeposits
                                _transactionsChanged.tryEmit(Unit)
                            }
                            is SdkEvent.ClaimedDeposits -> {
                                emitStatus("Deposits claimed")
                                _unclaimedDeposits.value = emptyList()
                                refreshBalanceInternal()
                                _transactionsChanged.tryEmit(Unit)
                            }
                            else -> {}
                        }
                    }
                }
                eventListenerId = instance.addEventListener(listener)

                _isConnected.value = true
                emitStatus("Connected to Spark")

                refreshBalanceInternal()
            } catch (e: Exception) {
                emitStatus("Connection failed: ${e.message}")
                Log.e(TAG, "Spark connect failed", e)
                _isConnected.value = false
                // A cancelled attempt was replaced or stopped, which isn't a failure.
                if (newScope.isActive) _connectFailed.value = true
            }
        }
    }

    override fun disconnect() {
        val instance = sdk
        val listenerId = eventListenerId
        sdk = null
        eventListenerId = null
        scope?.cancel()
        scope = null
        _isConnected.value = false
        _stableBalance.value = StableBalanceState()

        // Clean up native SDK on a standalone scope so cancelling our main scope
        // doesn't kill the teardown coroutine
        if (instance != null) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    if (listenerId != null) {
                        instance.removeEventListener(listenerId)
                    }
                    instance.disconnect()
                } catch (e: Exception) {
                    Log.e(TAG, "Spark disconnect error", e)
                }
            }
        }
    }

    // --- Balance ---

    private suspend fun refreshBalanceInternal(ensureSynced: Boolean = false) {
        try {
            val instance = sdk ?: return
            val info = instance.getInfo(GetInfoRequest(ensureSynced = ensureSynced))
            _balance.value = info.balanceSats.toLong() * 1000 // convert sats to msats
            _identityPubkey.value = info.identityPubkey
            refreshStableBalance(instance, info)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to refresh balance", e)
        }
    }

    override suspend fun fetchBalance(): Result<Long> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val info = instance.getInfo(GetInfoRequest(ensureSynced = false))
            val balanceMsats = info.balanceSats.toLong() * 1000
            _balance.value = balanceMsats
            _identityPubkey.value = info.identityPubkey
            refreshStableBalance(instance, info)
            Result.success(balanceMsats)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // --- USD (USDB) balance ---

    /**
     * Read the USDB token balance out of a [GetInfoResponse] and pair it with
     * whether USD mode is currently on.
     *
     * The two come from different places: the balance rides along on
     * `getInfo`, while the on/off state lives in `UserSettings`. A failure to
     * read the settings keeps the previous flag rather than reporting USD mode
     * off — flipping the dashboard to sats on a transient error would read as
     * the user's USD balance having vanished.
     */
    private suspend fun refreshStableBalance(
        instance: breez_sdk_spark.BreezSdk,
        info: breez_sdk_spark.GetInfoResponse
    ) {
        val usdb = info.tokenBalances.values.firstOrNull {
            it.tokenMetadata.identifier == USDB_TOKEN_IDENTIFIER
        }
        val active = try {
            instance.getUserSettings().stableBalanceActiveLabel == USDB_LABEL
        } catch (e: Exception) {
            Log.d(TAG, "Could not read stable balance setting: ${e.message}")
            _stableBalance.value.active
        }
        _stableBalance.value = StableBalanceState(
            active = active,
            label = usdb?.tokenMetadata?.ticker?.takeIf { it.isNotBlank() } ?: USDB_LABEL,
            baseUnits = usdb?.balance ?: BigInteger.ZERO,
            decimals = usdb?.tokenMetadata?.decimals?.toInt() ?: DEFAULT_USDB_DECIMALS
        )
    }

    /**
     * Turn the USD balance on or off.
     *
     * Enabling tells the SDK to convert eligible incoming Bitcoin to USDB;
     * disabling converts the remaining USDB back to Bitcoin. Both legs run
     * inside the SDK — the app never quotes a rate or moves a token itself.
     *
     * Syncs before re-reading, and re-reads with `ensureSynced` on, because a
     * conversion that has only just been requested is not yet reflected in a
     * cached `getInfo`, and showing the pre-toggle figure would look like the
     * switch had not taken.
     */
    suspend fun setStableBalanceEnabled(enabled: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
                emitStatus(if (enabled) "Enabling USD balance..." else "Converting USD balance to Bitcoin...")
                instance.updateUserSettings(
                    UpdateUserSettingsRequest(
                        // Null leaves a setting untouched; only the stable
                        // balance label is being changed here.
                        sparkPrivateModeEnabled = null,
                        stableBalanceActiveLabel = if (enabled) {
                            StableBalanceActiveLabel.Set(USDB_LABEL)
                        } else {
                            StableBalanceActiveLabel.Unset
                        }
                    )
                )
                try {
                    instance.syncWallet(SyncWalletRequest)
                } catch (e: Exception) {
                    Log.d(TAG, "Sync after stable balance toggle failed: ${e.message}")
                }
                refreshBalanceInternal(ensureSynced = true)
                _transactionsChanged.tryEmit(Unit)
                emitStatus(if (enabled) "USD balance enabled" else "USD balance turned off")
                Result.success(Unit)
            } catch (e: Exception) {
                emitStatus("Could not update USD balance: ${e.message}")
                Log.e(TAG, "setStableBalanceEnabled failed", e)
                Result.failure(e)
            }
        }

    // --- Send ---

    override suspend fun payInvoice(bolt11: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            emitStatus("Preparing payment...")

            val prepareReq = PrepareSendPaymentRequest(paymentRequest = PaymentRequest.Input(bolt11))
            val prepareResponse = instance.prepareSendPayment(prepareReq)

            emitStatus("Sending payment...")
            val options = SendPaymentOptions.Bolt11Invoice(
                preferSpark = false,
                completionTimeoutSecs = 30u
            )
            val sendResponse = try {
                instance.sendPayment(SendPaymentRequest(prepareResponse, options))
            } catch (e: Exception) {
                throw sparkSendError(e)
            }

            val paymentId = sendResponse.payment.let { sparkPaymentId(it.id, it.status) }
            emitStatus("Payment sent")
            Result.success(paymentId)
        } catch (e: Exception) {
            emitStatus(sparkStatusLine(e))
            Result.failure(e)
        }
    }

    /** Prepare a bolt11 payment and extract fee estimate. Returns (feeSats, prepareResponse). */
    suspend fun prepareSendPayment(bolt11: String): Result<Pair<Long?, Any>> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val prepareReq = PrepareSendPaymentRequest(paymentRequest = PaymentRequest.Input(bolt11))
            val prepareResponse = instance.prepareSendPayment(prepareReq)

            val feeSats = when (val method = prepareResponse.paymentMethod) {
                is SendPaymentMethod.Bolt11Invoice -> {
                    val spark = method.sparkTransferFeeSats?.toLong() ?: 0L
                    val lightning = method.lightningFeeSats?.toLong() ?: 0L
                    spark + lightning
                }
                is SendPaymentMethod.SparkAddress -> method.fee.toLong()
                is SendPaymentMethod.SparkInvoice -> method.fee.toLong()
                else -> null
            }

            Result.success(Pair(feeSats, prepareResponse as Any))
        } catch (e: Exception) {
            Log.e(TAG, "Prepare payment failed", e)
            Result.failure(e)
        }
    }

    /** Send using a previously prepared response (avoids double-prepare). */
    suspend fun sendPreparedPayment(prepareData: Any): Result<String> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val prepareResponse = prepareData as breez_sdk_spark.PrepareSendPaymentResponse

            emitStatus("Sending payment...")
            val options = SendPaymentOptions.Bolt11Invoice(
                preferSpark = false,
                completionTimeoutSecs = 30u
            )
            val sendResponse = try {
                instance.sendPayment(SendPaymentRequest(prepareResponse, options))
            } catch (e: Exception) {
                throw sparkSendError(e)
            }

            val paymentId = sendResponse.payment.let { sparkPaymentId(it.id, it.status) }
            emitStatus("Payment sent")
            Result.success(paymentId)
        } catch (e: Exception) {
            emitStatus(sparkStatusLine(e))
            Result.failure(e)
        }
    }

    // --- Receive ---

    override suspend fun makeInvoice(amountMsats: Long, description: String, expirySecs: Int): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
                emitStatus("Creating invoice...")

                val amountSats = (amountMsats / 1000).toULong()
                val method = ReceivePaymentMethod.Bolt11Invoice(
                    description = Bolt11InvoiceDescription.Memo(description.ifEmpty { "Zap Cooking wallet" }),
                    amountSats = amountSats,
                    expirySecs = expirySecs.toUInt(),
                    paymentHash = null,
                    receiverIdentityPublicKey = null,
                    preimage = null
                )
                val response = instance.receivePayment(ReceivePaymentRequest(method))
                emitStatus("Invoice created")
                Result.success(response.paymentRequest)
            } catch (e: Exception) {
                emitStatus("Invoice creation failed: ${e.message}")
                Result.failure(e)
            }
        }

    // --- Sync polling ---

    /** Trigger an SDK sync to speed up payment detection. */
    suspend fun syncWallet() {
        withContext(Dispatchers.IO) {
            try {
                sdk?.syncWallet(SyncWalletRequest)
            } catch (e: Exception) {
                Log.d(TAG, "Sync failed: ${e.message}")
            }
        }
    }

    // --- Transactions ---

    override suspend fun listTransactions(limit: Int, offset: Int): Result<List<WalletTransaction>> =
        withContext(Dispatchers.IO) {
            try {
                val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
                val response = instance.listPayments(ListPaymentsRequest(
                    limit = limit.toUInt(),
                    offset = offset.toUInt(),
                    sortAscending = false
                ))
                val transactions = response.payments.map { payment ->
                    val details = payment.details
                    val lightningDetails = details as? PaymentDetails.Lightning
                    val tokenDetails = details as? PaymentDetails.Token

                    // On-chain deposits/withdrawals carry just a txid; use it as
                    // the identifier so dedup and the (future) detail drawer work.
                    val onchainTxid = when (details) {
                        is PaymentDetails.Deposit -> details.txId
                        is PaymentDetails.Withdraw -> details.txId
                        else -> null
                    }

                    // A payment can be denominated in something other than sats:
                    // a direct token transfer, or a stable-balance receive that
                    // kept its Lightning method while the USDB it produced is
                    // recorded only on the conversion. See [extractPaymentAsset].
                    val conversions = payment.conversionDetails?.conversions
                        ?.map { conversion ->
                            SparkConversion(
                                from = conversion.from.toAssetSide(),
                                to = conversion.to.toAssetSide()
                            )
                        }
                        ?: emptyList()
                    val amountBaseUnits = payment.amount.toString()
                    // A conversion row reads in the denomination of what the
                    // conversion produced: "Converted from Bitcoin" arrived
                    // as USDB (token row), "Converted from USDB" arrived as
                    // sats (plain sats row). extractPaymentAsset's token side
                    // is only applied when the token is the destination.
                    val toBitcoin = conversionDestinedForBitcoin(conversions)
                    val asset = if (toBitcoin) null else extractPaymentAsset(
                        amountBaseUnits = amountBaseUnits,
                        isTokenMethod = payment.method == PaymentMethod.TOKEN,
                        tokenTicker = tokenDetails?.metadata?.ticker,
                        tokenDecimals = tokenDetails?.metadata?.decimals?.toInt(),
                        conversions = conversions
                    )
                    val amountSats = extractPaymentSats(
                        amountBaseUnits = amountBaseUnits,
                        // A to-bitcoin conversion has no asset row but its
                        // sats still come from the conversion's bitcoin leg —
                        // payment.amount may hold the token units that left.
                        hasAsset = asset != null || toBitcoin,
                        conversions = conversions
                    )
                    // Only a fee the SDK reports in the asset's own units can be
                    // shown against an asset row; anything else is sats against a
                    // token amount and is dropped rather than mislabelled. The
                    // same caution applies to conversions in either direction:
                    // their fee's denomination isn't stated on payment.fees, so
                    // conversion rows carry no fee figure at all.
                    val assetFee = asset
                        ?.takeIf { it.feeInAsset && payment.fees.signum() != 0 }
                        ?.let { TokenAmounts.scale(payment.fees.toString(), it.decimals) }

                    // Prefer bolt11-decoded hash (matches ZapSender records), fall back to HTLC hash, then payment ID
                    val decoded = lightningDetails?.invoice?.let {
                        cooking.zap.app.nostr.Bolt11.decode(it)
                    }
                    val htlcHash = lightningDetails?.htlcDetails?.paymentHash?.lowercase()
                    // A token transfer's own tx hash is the identifier that
                    // matches what the network shows for it.
                    val paymentHash = onchainTxid
                        ?: tokenDetails?.txHash
                        ?: decoded?.paymentHash
                        ?: htlcHash
                        ?: payment.id
                    // Prefer Spark's description, fall back to bolt11 description
                    // (bolt11 tag 13 may contain the kind 9734 zap request JSON)
                    val description = lightningDetails?.description
                        ?: decoded?.description

                    val isPending = payment.status == PaymentStatus.PENDING

                    WalletTransaction(
                        type = when (payment.paymentType) {
                            PaymentType.SEND -> "outgoing"
                            else -> "incoming"
                        },
                        description = description,
                        paymentHash = paymentHash,
                        amountMsats = amountSats * 1000,
                        // Fees on an asset row live in [assetFee] or nowhere;
                        // never in the sats field alongside a token amount.
                        // Conversion rows drop them too — see [assetFee] above.
                        feeMsats = if (asset != null || conversions.isNotEmpty()) {
                            0
                        } else {
                            payment.fees.toLong() * 1000
                        },
                        createdAt = payment.timestamp.toLong(),
                        // Unconfirmed/unsettled payments have no settle time yet.
                        settledAt = if (payment.status == PaymentStatus.COMPLETED) payment.timestamp.toLong() else null,
                        pending = isPending,
                        isOnchain = onchainTxid != null,
                        assetTicker = asset?.ticker,
                        assetAmount = asset?.let { TokenAmounts.scale(it.baseUnits, it.decimals) },
                        assetFee = assetFee,
                        conversionFrom = extractConversionFrom(conversions)
                    )
                }
                Result.success(transactions)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    // --- On-chain ---

    data class OnchainFeeQuote(
        val fastFeeSats: Long,
        val mediumFeeSats: Long,
        val slowFeeSats: Long
    )

    /** Generate a Bitcoin address for receiving an on-chain deposit. */
    suspend fun getDepositAddress(): Result<String> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val response = instance.receivePayment(
                ReceivePaymentRequest(ReceivePaymentMethod.BitcoinAddress(newAddress = null))
            )
            Result.success(response.paymentRequest)
        } catch (e: Exception) {
            Log.e(TAG, "getDepositAddress failed", e)
            Result.failure(e)
        }
    }

    /**
     * Prepare an on-chain send and return fee estimates.
     * Returns (feeQuote, prepareResponse); pass the response to [sendOnchain].
     */
    suspend fun prepareOnchainSend(
        address: String,
        amountSats: Long
    ): Result<Pair<OnchainFeeQuote, Any>> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val prepareReq = PrepareSendPaymentRequest(
                paymentRequest = PaymentRequest.Input(address),
                amount = amountSats.toBigInteger()
            )
            val prepareResponse = instance.prepareSendPayment(prepareReq)
            val method = prepareResponse.paymentMethod as? SendPaymentMethod.BitcoinAddress
                ?: return@withContext Result.failure(Exception("Unexpected payment method for Bitcoin address"))
            val feeQuote = method.feeQuote
            val quote = OnchainFeeQuote(
                fastFeeSats = (feeQuote.speedFast.userFeeSat + feeQuote.speedFast.l1BroadcastFeeSat).toLong(),
                mediumFeeSats = (feeQuote.speedMedium.userFeeSat + feeQuote.speedMedium.l1BroadcastFeeSat).toLong(),
                slowFeeSats = (feeQuote.speedSlow.userFeeSat + feeQuote.speedSlow.l1BroadcastFeeSat).toLong()
            )
            Result.success(Pair(quote, prepareResponse as Any))
        } catch (e: Exception) {
            Log.e(TAG, "prepareOnchainSend failed", e)
            Result.failure(e)
        }
    }

    /** Execute a previously prepared on-chain send. Returns the payment ID. */
    suspend fun sendOnchain(
        prepareData: Any,
        speed: OnchainConfirmationSpeed = OnchainConfirmationSpeed.MEDIUM
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val prepareResponse = prepareData as breez_sdk_spark.PrepareSendPaymentResponse
            val options = SendPaymentOptions.BitcoinAddress(confirmationSpeed = speed)
            val sendResponse = try {
                instance.sendPayment(SendPaymentRequest(prepareResponse, options))
            } catch (e: Exception) {
                throw sparkSendError(e)
            }
            // Prefer the on-chain txid (correct for mempool links); fall back to payment.id
            val id = sendResponse.payment.let { sparkPaymentId(it.id, it.status) }
            val paymentId = (sendResponse.payment.details as? PaymentDetails.Withdraw)?.txId ?: id
            emitStatus("On-chain payment sent")
            refreshBalanceInternal()
            Result.success(paymentId)
        } catch (e: Exception) {
            emitStatus(sparkStatusLine(e))
            Log.e(TAG, "sendOnchain failed", e)
            Result.failure(e)
        }
    }

    /** List all deposits waiting to be claimed into the Spark balance. */
    suspend fun listUnclaimedDeposits(): Result<List<DepositInfo>> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val response = instance.listUnclaimedDeposits(ListUnclaimedDepositsRequest)
            _unclaimedDeposits.value = response.deposits
            Result.success(response.deposits)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Claim a confirmed on-chain deposit into the Spark balance. */
    suspend fun claimDeposit(txid: String, vout: UInt): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            instance.claimDeposit(ClaimDepositRequest(txid = txid, vout = vout))
            refreshBalanceInternal()
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "claimDeposit failed", e)
            Result.failure(e)
        }
    }

    // --- Lightning Address ---

    suspend fun getLightningAddress(): Result<String?> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val info = instance.getLightningAddress()
            Result.success(info?.lightningAddress)
        } catch (e: Exception) {
            Result.success(null)
        }
    }

    /** Like [getLightningAddress], but says when it couldn't find out. */
    suspend fun readLightningAddress(): Result<String?> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            Result.success(instance.getLightningAddress()?.lightningAddress)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun checkLightningAddressAvailable(username: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            try {
                val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
                val available = instance.checkLightningAddressAvailable(
                    CheckLightningAddressRequest(username)
                )
                Result.success(available)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun deleteLightningAddress(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            instance.deleteLightningAddress()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun registerLightningAddress(
        username: String,
        description: String = "Zap Cooking wallet"
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val instance = sdk ?: return@withContext Result.failure(Exception("Not connected"))
            val info = instance.registerLightningAddress(
                RegisterLightningAddressRequest(username, description)
            )
            Result.success(info.lightningAddress)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

/**
 * The wallet's USD balance, held as Spark's USDB stablecoin.
 *
 * [active] is the user's opt-in: when on, the SDK converts eligible incoming
 * Bitcoin to USDB and converts back on the way out. [baseUnits] can be
 * non-zero while [active] is off — a user who turned USD mode off mid-flight,
 * or who has USDB from another app on the same seed, still holds the funds
 * and must be able to see them.
 */
data class StableBalanceState(
    val active: Boolean = false,
    val label: String = SparkRepository.USDB_LABEL,
    /** Unscaled token base units; `U128` on the wire, so never a `Long`. */
    val baseUnits: BigInteger = BigInteger.ZERO,
    val decimals: Int = SparkRepository.DEFAULT_USDB_DECIMALS
) {
    /** True when there is USDB in the wallet, regardless of [active]. */
    val hasBalance: Boolean get() = baseUnits.signum() > 0

    /** Scaled to whole units at full precision, e.g. "15.766673". */
    val amount: String get() = TokenAmounts.scale(baseUnits.toString(), decimals)

    /** Row-sized form of [amount], e.g. "15.77". */
    val amountCompact: String get() = TokenAmounts.compact(amount)

    /**
     * True when the USD balance should lead the dashboard: either the user
     * opted in, or they are holding USDB and need to see it even though the
     * mode is off.
     */
    val isPrimary: Boolean get() = active || hasBalance
}

/**
 * Flatten one side of an SDK conversion to the fields the display layer
 * reads. Only the token side carries an asset identifier, which is what
 * tells the two legs of a swap apart.
 */
private fun breez_sdk_spark.ConversionSide.toAssetSide() = ConversionAssetSide(
    assetIdentifier = asset.identifier,
    ticker = asset.ticker,
    decimals = asset.decimals.toInt(),
    baseUnits = amount.toString()
)

/**
 * The wallet waits a while for a payment and then gives it back, also when it failed: it doesn't
 * throw. One that is still pending counts as sent.
 */
internal fun sparkPaymentId(id: String, status: PaymentStatus): String =
    if (status == PaymentStatus.FAILED) throw Exception("Your wallet couldn't send this payment. Nothing was paid.") else id

/**
 * What an [error] while the wallet was sending means for the payment. Only "not enough money" is a
 * clear no. One that was cancelled stays as it is: callers know that one.
 */
internal fun sparkSendError(error: Exception): Exception = when (error) {
    is SdkException.InsufficientFunds, is kotlinx.coroutines.CancellationException -> error
    else -> PaymentUnconfirmedException(error)
}

/** For the wallet's status lines, which the member can see. */
internal fun sparkStatusLine(error: Exception) =
    if (paymentProblem(error) == PaymentProblem.UNCONFIRMED) "Payment not confirmed" else "Payment failed"
