package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.Bolt11
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import android.content.ContentResolver
import cooking.zap.app.nostr.InvoiceAmountCheck
import cooking.zap.app.nostr.InvoiceMismatchException
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.RemoteSigner
import cooking.zap.app.nostr.Nip57
import cooking.zap.app.nostr.Nip78
import cooking.zap.app.nostr.Noffer
import cooking.zap.app.nostr.NofferData
import cooking.zap.app.nostr.NofferException
import cooking.zap.app.nostr.NofferPricing
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.RelayEvent
import cooking.zap.app.repo.SigningMode
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.BalanceUnit
import cooking.zap.app.repo.NofferClient
import cooking.zap.app.repo.NwcLiveness
import cooking.zap.app.repo.NwcRepository
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.ProfileContent
import cooking.zap.app.repo.OnchainPayment
import cooking.zap.app.repo.PreparedPayment
import cooking.zap.app.repo.SparkRepository
import cooking.zap.app.repo.StableBalanceState
import cooking.zap.app.repo.StoredPhrase
import cooking.zap.app.repo.WalletMode
import cooking.zap.app.repo.WalletModeRepository
import cooking.zap.app.repo.WalletProvider
import android.util.Log
import cooking.zap.app.repo.WalletTransaction
import cooking.zap.app.repo.ZapSender
import cooking.zap.app.repo.checkedOfferInvoice
import cooking.zap.app.repo.formatMsatsAsSats
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.deleteWalletBackups
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient

sealed class WalletState {
    object NotConnected : WalletState()
    object Connecting : WalletState()
    data class Connected(val balanceMsats: Long) : WalletState()
    data class Error(val message: String) : WalletState()
}

sealed class BackupStatus {
    object None : BackupStatus()
    object InProgress : BackupStatus()
    object Success : BackupStatus()
    data class Error(val message: String) : BackupStatus()
}

data class BackupEntry(val mnemonic: String, val walletId: String?, val createdAt: Long)

sealed class RestoreFromRelayStatus {
    object Idle : RestoreFromRelayStatus()
    object Searching : RestoreFromRelayStatus()
    data class Found(val mnemonic: String, val walletId: String?, val createdAt: Long) : RestoreFromRelayStatus()
    data class MultipleFound(val backups: List<BackupEntry>) : RestoreFromRelayStatus()
    object NotFound : RestoreFromRelayStatus()
    data class Error(val message: String) : RestoreFromRelayStatus()
}

data class RelayBackupInfo(val relayUrl: String, val hasBackup: Boolean)

sealed class DeleteBackupStatus {
    object Idle : DeleteBackupStatus()
    object InProgress : DeleteBackupStatus()
    object Success : DeleteBackupStatus()
    data class Error(val message: String) : DeleteBackupStatus()
}

sealed class AutoCheckState {
    object Idle : AutoCheckState()
    object Checking : AutoCheckState()
    data class Found(val mnemonic: String, val walletId: String?, val createdAt: Long) : AutoCheckState()
    data class MultipleFound(val backups: List<BackupEntry>) : AutoCheckState()
    object NotFound : AutoCheckState()
}

sealed class NwcRestoreState {
    object Idle : NwcRestoreState()
    object Checking : NwcRestoreState()
    data class Found(val connectionString: String, val createdAt: Long) : NwcRestoreState()
    object NotFound : NwcRestoreState()
}

sealed class FeeState {
    object Idle : FeeState()
    object Loading : FeeState()
    data class Estimated(val feeSats: Long) : FeeState()
    object Unavailable : FeeState()
}

/** What the Wallet tab shows for the built-in (Spark) wallet stored on this phone. */
enum class StoredWallet {
    /** Nothing: no Spark wallet in use, or it is connected. */
    NONE,
    CONNECTING,
    CANT_CONNECT,
    /** Its phrase is stored, but this phone can't read it. Connecting can't work. */
    CANT_OPEN,
}

internal fun storedWallet(mode: WalletMode, phrase: StoredPhrase, state: WalletState): StoredWallet = when {
    mode != WalletMode.SPARK || state is WalletState.Connected -> StoredWallet.NONE
    phrase == StoredPhrase.NONE -> StoredWallet.NONE
    phrase == StoredPhrase.UNREADABLE -> StoredWallet.CANT_OPEN
    state is WalletState.Connecting -> StoredWallet.CONNECTING
    else -> StoredWallet.CANT_CONNECT
}

sealed class WalletPage {
    object Home : WalletPage()
    object ModeSelection : WalletPage()
    object NwcSetup : WalletPage()
    object SparkSetup : WalletPage()
    object SparkRestoreSeed : WalletPage()
    data class SparkBackup(val mnemonic: String) : WalletPage()
    object SendInput : WalletPage()
    object ScanQR : WalletPage()
    data class SendAmount(val address: String) : WalletPage()
    data class SendConfirm(
        val invoice: String,
        val amountSats: Long?,
        val paymentHash: String?,
        val description: String?,
        /** Shown above Pay when the invoice isn't for the amount the member typed. */
        val amountNote: String? = null
    ) : WalletPage()
    data class Sending(val invoice: String) : WalletPage()
    data class SendResult(val success: Boolean, val message: String) : WalletPage()
    object ReceiveAmount : WalletPage()
    data class ReceiveInvoice(val invoice: String, val amountSats: Long) : WalletPage()
    data class ReceiveSuccess(val amountSats: Long) : WalletPage()
    object Transactions : WalletPage()
    object Settings : WalletPage()
    object LightningAddressSetup : WalletPage()
    object LightningAddressQR : WalletPage()
    object DeleteWalletConfirm : WalletPage()
    object BackupToRelay : WalletPage()
    object RestoreFromRelay : WalletPage()
    // On-chain flows (deposit address is shown inline as a Receive tab, not a page)
    data class OnchainSendAmount(val address: String) : WalletPage()
    data class OnchainSendConfirm(
        val address: String,
        val amountSats: Long,
        val feeQuote: cooking.zap.app.repo.SparkRepository.OnchainFeeQuote
    ) : WalletPage()
    data class OnchainSendResult(
        val success: Boolean,
        val paymentId: String?,
        val message: String
    ) : WalletPage()
}

class WalletViewModel(
    val nwcRepo: NwcRepository,
    val sparkRepo: SparkRepository,
    val walletModeRepo: WalletModeRepository,
    val eventRepo: EventRepository,
    val relayPool: RelayPool,
    val keyRepo: KeyRepository,
    private val contentResolver: ContentResolver? = null,
    private val ownLists: OwnLists? = null,
) : ViewModel() {

    private val _walletMode = MutableStateFlow(walletModeRepo.getMode())
    val walletMode: StateFlow<WalletMode> = _walletMode

    private val _balanceUnit = MutableStateFlow(walletModeRepo.getBalanceUnit())
    val balanceUnit: StateFlow<BalanceUnit> = _balanceUnit

    fun setBalanceUnit(unit: BalanceUnit) {
        walletModeRepo.setBalanceUnit(unit)
        _balanceUnit.value = unit
    }

    private val activeProvider: WalletProvider
        get() = when (_walletMode.value) {
            WalletMode.SPARK -> sparkRepo
            else -> nwcRepo
        }

    private val _walletState = MutableStateFlow<WalletState>(
        if (activeProvider.hasConnection()) WalletState.Connecting else WalletState.NotConnected
    )
    val walletState: StateFlow<WalletState> = _walletState

    private val _connectionString = MutableStateFlow("")
    val connectionString: StateFlow<String> = _connectionString

    /** Live status lines emitted during connection */
    private val _statusLines = MutableStateFlow<List<String>>(emptyList())
    val statusLines: StateFlow<List<String>> = _statusLines

    // Page navigation
    private val pageStack = mutableListOf<WalletPage>(WalletPage.Home)
    private val _currentPage = MutableStateFlow<WalletPage>(WalletPage.Home)
    val currentPage: StateFlow<WalletPage> = _currentPage

    /** Whether the member is looking at the wallet. Its pages stay open when they go to another screen. */
    var isOnScreen = false

    /** How a payment ended (true: sent) whose own page the member wasn't on. Kept until it is shown. */
    private val _resultsElsewhere = Channel<Boolean>(Channel.UNLIMITED)
    val resultsElsewhere: Flow<Boolean> = _resultsElsewhere.receiveAsFlow()

    // Send flow
    private val _sendInput = MutableStateFlow("")
    val sendInput: StateFlow<String> = _sendInput

    private val _sendAmount = MutableStateFlow("")
    val sendAmount: StateFlow<String> = _sendAmount

    private val _sendError = MutableStateFlow<String?>(null)
    val sendError: StateFlow<String?> = _sendError

    /**
     * Non-null when the configured NWC wallet failed a liveness probe — the
     * string was revoked or the wallet went unresponsive (zapcooking_ios#140
     * parity). The wallet screen surfaces it as a "Wallet not responding"
     * alert (dismissing the alert does NOT clear this — only a passed
     * re-probe does, so refreshState keeps probing cheaply instead of
     * firing doomed balance RPCs).
     */
    private val _nwcConnectionProblem = MutableStateFlow<String?>(null)
    val nwcConnectionProblem: StateFlow<String?> = _nwcConnectionProblem

    fun clearNwcConnectionProblem() {
        _nwcConnectionProblem.value = null
    }

    // Receive flow
    private val _receiveAmount = MutableStateFlow("")
    val receiveAmount: StateFlow<String> = _receiveAmount

    // Transactions
    private val _transactions = MutableStateFlow<List<WalletTransaction>>(emptyList())
    val transactions: StateFlow<List<WalletTransaction>> = _transactions

    private val _transactionsError = MutableStateFlow<String?>(null)
    val transactionsError: StateFlow<String?> = _transactionsError

    /** Incremented when new profiles arrive for transaction counterparties, to trigger UI refresh. */
    private val _profileRefreshKey = MutableStateFlow(0)
    val profileRefreshKey: StateFlow<Int> = _profileRefreshKey

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    // Fee estimation
    private val _feeState = MutableStateFlow<FeeState>(FeeState.Idle)
    val feeState: StateFlow<FeeState> = _feeState
    /** The fee and the prepared payment, for the invoice on the confirm page. */
    private val preparedInvoice = PreparedPayment<String, Pair<Long?, Any>>()

    // On-chain state
    val unclaimedDeposits: StateFlow<List<breez_sdk_spark.DepositInfo>> = sparkRepo.unclaimedDeposits
    private val _onchainFeeLoading = MutableStateFlow(false)
    val onchainFeeLoading: StateFlow<Boolean> = _onchainFeeLoading
    private val _onchainError = MutableStateFlow<String?>(null)
    val onchainError: StateFlow<String?> = _onchainError
    // Fee quote for the on-chain send amount screen, fetched inline (Get Fee
    // Quote) before navigating to the confirm screen.
    private val _onchainFeeQuote = MutableStateFlow<SparkRepository.OnchainFeeQuote?>(null)
    val onchainFeeQuote: StateFlow<SparkRepository.OnchainFeeQuote?> = _onchainFeeQuote
    private val preparedOnchain = PreparedPayment<OnchainPayment, Pair<SparkRepository.OnchainFeeQuote, Any>>()
    // Bitcoin deposit address shown inline in the Receive screen's Bitcoin tab.
    private val _depositAddress = MutableStateFlow<String?>(null)
    val depositAddress: StateFlow<String?> = _depositAddress
    private val _depositAddressLoading = MutableStateFlow(false)
    val depositAddressLoading: StateFlow<Boolean> = _depositAddressLoading
    private val _depositAddressError = MutableStateFlow<String?>(null)
    val depositAddressError: StateFlow<String?> = _depositAddressError

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore

    private val _hasMoreTransactions = MutableStateFlow(true)
    val hasMoreTransactions: StateFlow<Boolean> = _hasMoreTransactions

    // Spark setup
    private val _restoreMnemonic = MutableStateFlow("")
    val restoreMnemonic: StateFlow<String> = _restoreMnemonic

    /** The last create, restore or default couldn't save its phrase, so nothing was changed. */
    private val _phraseNotSaved = MutableStateFlow(false)
    val phraseNotSaved: StateFlow<Boolean> = _phraseNotSaved

    // Lightning address
    private val _lightningAddress = MutableStateFlow<String?>(null)
    val lightningAddress: StateFlow<String?> = _lightningAddress

    private val _lightningAddressLoading = MutableStateFlow(false)
    val lightningAddressLoading: StateFlow<Boolean> = _lightningAddressLoading

    private val _lightningAddressError = MutableStateFlow<String?>(null)
    val lightningAddressError: StateFlow<String?> = _lightningAddressError

    // NWC node info (alias + supported methods) — fetched once post-connect.
    val nwcNodeAlias: StateFlow<String?> = nwcRepo.nodeAlias
    val nwcSupportedMethods: StateFlow<List<String>> = nwcRepo.supportedMethods

    // Spark identity pubkey — populated from the SDK's GetInfoResponse.
    val sparkIdentityPubkey: StateFlow<String?> = sparkRepo.identityPubkey

    // Opt-in USD balance, held as Spark's USDB stablecoin. Spark-only; NWC
    // wallets have no equivalent, so the UI gates on the wallet mode.
    val stableBalance: StateFlow<StableBalanceState> = sparkRepo.stableBalance
    val isSyncing: StateFlow<Boolean> = sparkRepo.isSyncing

    private val _stableBalanceUpdating = MutableStateFlow(false)
    val stableBalanceUpdating: StateFlow<Boolean> = _stableBalanceUpdating

    private val _stableBalanceError = MutableStateFlow<String?>(null)
    val stableBalanceError: StateFlow<String?> = _stableBalanceError

    // NWC connection metadata for the Wallet Info expandable in settings.
    val nwcConnectionInfo: StateFlow<NwcRepository.ConnectionInfo?> = nwcRepo.connectionInfo

    // Lightning address availability check
    private val _addressAvailable = MutableStateFlow<Boolean?>(null)
    val addressAvailable: StateFlow<Boolean?> = _addressAvailable

    private val _addressCheckLoading = MutableStateFlow(false)
    val addressCheckLoading: StateFlow<Boolean> = _addressCheckLoading

    // Nostr bio update prompt
    private val _showBioPrompt = MutableStateFlow(false)
    val showBioPrompt: StateFlow<Boolean> = _showBioPrompt

    // Relay backup
    private val _backupStatus = MutableStateFlow<BackupStatus>(BackupStatus.None)
    val backupStatus: StateFlow<BackupStatus> = _backupStatus

    private val _restoreFromRelayStatus = MutableStateFlow<RestoreFromRelayStatus>(RestoreFromRelayStatus.Idle)
    val restoreFromRelayStatus: StateFlow<RestoreFromRelayStatus> = _restoreFromRelayStatus

    // Seed backup acknowledgement
    private val _seedBackupAcked = MutableStateFlow(sparkRepo.isSeedBackupAcknowledged())
    val seedBackupAcked: StateFlow<Boolean> = _seedBackupAcked

    // Auto-check for relay backup on SparkSetup entry
    private val _autoCheckState = MutableStateFlow<AutoCheckState>(AutoCheckState.Idle)
    val autoCheckState: StateFlow<AutoCheckState> = _autoCheckState

    // Auto-check for NWC backup on NwcSetup entry
    private val _nwcRestoreState = MutableStateFlow<NwcRestoreState>(NwcRestoreState.Idle)
    val nwcRestoreState: StateFlow<NwcRestoreState> = _nwcRestoreState

    // Per-relay backup status
    private val _relayBackupStatuses = MutableStateFlow<List<RelayBackupInfo>>(emptyList())
    val relayBackupStatuses: StateFlow<List<RelayBackupInfo>> = _relayBackupStatuses

    private val _relayBackupCheckLoading = MutableStateFlow(false)
    val relayBackupCheckLoading: StateFlow<Boolean> = _relayBackupCheckLoading

    // Delete relay backup
    private val _deleteBackupStatus = MutableStateFlow<DeleteBackupStatus>(DeleteBackupStatus.Idle)
    val deleteBackupStatus: StateFlow<DeleteBackupStatus> = _deleteBackupStatus

    // True when relay backup check completed and no relays have the backup
    private val _backupMissing = MutableStateFlow(false)
    val backupMissing: StateFlow<Boolean> = _backupMissing

    /** True for the nsec-derived default wallet — drives copy/visibility tweaks. */
    private val _isDefaultWallet = MutableStateFlow(computeIsDefaultWallet())
    val isDefaultWallet: StateFlow<Boolean> = _isDefaultWallet

    /**
     * Resolve the active keypair and ask [sparkRepo] whether the stored
     * mnemonic matches the deterministic nsec derivation. False for
     * watch-only / signed-out accounts.
     */
    private fun computeIsDefaultWallet(): Boolean {
        val privkey = keyRepo.getKeypair()?.privkey ?: return false
        return sparkRepo.isDefaultWallet(privkey)
    }

    /**
     * Wipe per-wallet display state so swapping wallets (Spark mnemonic
     * restored from backup, default-wallet generation, paste a new
     * mnemonic, disconnect, delete) doesn't carry the previous wallet's
     * transactions / pagination / lightning address into the new
     * wallet's UI. Mirrors iOS `WalletStore.clearDisplayState`.
     *
     * The repo-side `_balance` flow is cleared inside `clearMnemonic` and
     * `saveMnemonic` — only ViewModel-side display state needs explicit
     * clearing here.
     */
    private fun clearWalletDisplayState() {
        // A payment one wallet prepared is never kept for the next one.
        clearFeeState()
        clearOnchainQuote()
        _transactions.value = emptyList()
        _transactionsError.value = null
        _hasMoreTransactions.value = true
        _lightningAddress.value = null
        _lightningAddressError.value = null
        _lightningAddressLoading.value = false
        // Reset the seed-backup ack flag — sparkRepo.saveMnemonic clears
        // the underlying prefs key, but the ViewModel-side StateFlow
        // would otherwise stay at the prior wallet's acknowledged value
        // until the next refreshState() call.
        _seedBackupAcked.value = false
    }

    /**
     * Set after [deleteWallet] so a subsequent [navigateHome] doesn't
     * immediately re-derive the default wallet — the user explicitly
     * disconnected to pick a different one. Persisted in
     * [WalletModeRepository] so the choice survives app restarts.
     */
    private var skipAutoCreate: Boolean = walletModeRepo.isAutoCreateSkipped()

    private val _registeredAddress = MutableStateFlow<String?>(null)

    private var connectJob: Job? = null
    private var statusCollectJob: Job? = null
    private var connectionMonitorJob: Job? = null

    /** True while a liveness probe is in flight — refreshState must not fire a
     *  full balance RPC into the same possibly-dead wallet concurrently. */
    private val _nwcProbeInFlight = MutableStateFlow(false)

    /** Handle to the running probe so a reconnect cancels it instead of
     *  leaking it next to the new one (two probes + a stale monitor could
     *  race each other's verdicts). */
    private var livenessProbeJob: Job? = null
    private var syncPollJob: Job? = null
    private var searchRelayBackupJob: Job? = null
    private var relayBackupStatusJob: Job? = null
    private var nwcRestoreJob: Job? = null
    private val httpClient get() = cooking.zap.app.relay.HttpClientFactory.createRelayClient()

    init {
        // Wallet backup queries must bypass event dedup so the same event
        // from multiple relays is emitted (needed for per-relay status tracking)
        // and so events already seen earlier in the session are still returned.
        relayPool.registerDedupBypass("relay-status-")
        relayPool.registerDedupBypass("auto-check-")
        relayPool.registerDedupBypass("wallet-backup-")
        relayPool.registerDedupBypass("delete-backup-")

        val mode = walletModeRepo.getMode()
        when (mode) {
            WalletMode.NWC -> {
                if (nwcRepo.hasConnection()) {
                    _connectionString.value = nwcRepo.getConnectionString() ?: ""
                    connectNwcWallet(nwcRepo.getConnectionString() ?: "")
                }
            }
            WalletMode.SPARK -> {
                if (sparkRepo.hasMnemonic()) {
                    connectSparkWallet()
                }
            }
            WalletMode.NONE -> {}
        }

        // Auto-navigate to success screen when an incoming payment is received
        viewModelScope.launch {
            sparkRepo.paymentReceived.collect { amountMsats ->
                if (_currentPage.value is WalletPage.ReceiveInvoice) {
                    stopSyncPolling()
                    val amountSats = amountMsats / 1000
                    pageStack.removeAt(pageStack.lastIndex)
                    val successPage = WalletPage.ReceiveSuccess(amountSats)
                    pageStack.add(successPage)
                    _currentPage.value = successPage
                    refreshBalance()
                }
            }
        }
        viewModelScope.launch {
            nwcRepo.paymentReceived.collect { amountMsats ->
                if (_currentPage.value is WalletPage.ReceiveInvoice) {
                    val amountSats = amountMsats / 1000
                    pageStack.removeAt(pageStack.lastIndex)
                    val successPage = WalletPage.ReceiveSuccess(amountSats)
                    pageStack.add(successPage)
                    _currentPage.value = successPage
                    refreshBalance()
                }
            }
        }

        // Reload the transaction list whenever the provider signals a state change
        // (payment pending/settled, deposit claimed) so updates appear without a
        // manual refresh.
        viewModelScope.launch {
            sparkRepo.transactionsChanged.collect { refreshTransactionsQuietly() }
        }
        viewModelScope.launch {
            nwcRepo.transactionsChanged.collect { refreshTransactionsQuietly() }
        }

        // Auto-fetch lightning address when Spark connected
        if (mode == WalletMode.SPARK && sparkRepo.hasMnemonic()) {
            viewModelScope.launch {
                sparkRepo.isConnected.first { it }
                fetchLightningAddress()
            }
        }
    }

    // --- Stored Spark wallet that isn't connected ---

    fun storedWallet(): StoredWallet =
        storedWallet(_walletMode.value, sparkRepo.storedPhrase(), _walletState.value)

    fun retryStoredWallet() {
        if (sparkRepo.isConnected.value) {
            // Connected, but its balance couldn't be read.
            _walletState.value = WalletState.Connecting
            refreshBalance()
        } else {
            connectSparkWallet()
        }
    }

    /**
     * Open the setup choices while a stored wallet can't connect. Its messages stop here, or they
     * would look like the new setup had failed. If it still connects, the tab goes straight to it.
     */
    fun setUpAnotherWallet() {
        connectJob?.cancel()
        statusCollectJob?.cancel()
        _statusLines.value = emptyList()
        _walletState.value = WalletState.NotConnected
        navigateTo(WalletPage.ModeSelection)
    }

    // --- Navigation ---

    fun navigateTo(page: WalletPage) {
        _phraseNotSaved.value = false
        if (page is WalletPage.SparkRestoreSeed || page is WalletPage.RestoreFromRelay) _sendError.value = null
        pageStack.add(page)
        _currentPage.value = page
        // Auto-check relay backup statuses when entering Settings.
        // Default wallets re-derive from the nsec so they don't use relay backup.
        if (page is WalletPage.Settings
            && _walletMode.value == WalletMode.SPARK
            && keyRepo.isLoggedIn()
            && !computeIsDefaultWallet()
        ) {
            checkRelayBackupStatuses()
        }
    }

    fun navigateBack(): Boolean {
        if (pageStack.size <= 1) return false
        _phraseNotSaved.value = false
        val leaving = pageStack.removeAt(pageStack.lastIndex)
        if (leaving is WalletPage.SendConfirm) clearFeeState()
        if (leaving is WalletPage.OnchainSendAmount) clearOnchainQuote()
        _currentPage.value = pageStack.last()
        return true
    }

    fun navigateHome() {
        stopSyncPolling()
        clearFeeState()
        clearOnchainQuote()
        pageStack.clear()
        pageStack.add(WalletPage.Home)
        _currentPage.value = WalletPage.Home
        _sendInput.value = ""
        _sendAmount.value = ""
        _sendError.value = null
        _phraseNotSaved.value = false
        _receiveAmount.value = ""
        _restoreMnemonic.value = ""
        _lightningAddressError.value = null
        _addressAvailable.value = null
    }

    /**
     * Public action for the SparkSetup screen's "Use my default wallet" CTA.
     * Re-derives the nsec-tied wallet after the user previously disconnected.
     *
     * The seed backup is not auto-acked — iOS leaves it false so the
     * "default wallet is secured by your key" welcome banner can render,
     * and Android should match. The user dismisses it by tapping through
     * to the seed view.
     */
    fun useDefaultWallet() {
        val keypair = keyRepo.getKeypair() ?: return
        switchSparkWallet { sparkRepo.defaultMnemonic(keypair.privkey) }
    }

    /**
     * Save the phrase from [mnemonic] and connect its wallet. A different phrase already stored is
     * kept. False if it couldn't be saved: nothing has changed, and [phraseNotSaved] says so.
     */
    private fun switchSparkWallet(mnemonic: () -> String): Boolean {
        val saved = try {
            sparkRepo.saveMnemonic(mnemonic())
        } catch (e: Exception) {
            Log.e("WalletVM", "could not make the phrase: ${e::class.simpleName}")
            false
        }
        _sendError.value = null
        _phraseNotSaved.value = !saved
        if (!saved) return false
        clearWalletDisplayState()
        // Computed, not assumed: a user restoring their nsec-derived default
        // via NIP-78 should still light up the "default wallet" surface
        // (and skip the non-default backup nag).
        _isDefaultWallet.value = computeIsDefaultWallet()
        skipAutoCreate = false
        walletModeRepo.setAutoCreateSkipped(false)
        // Setup is done. Home shows it connecting, and what to do if it can't.
        navigateHome()
        connectSparkWallet()
        return true
    }

    val isOnHome: Boolean get() = pageStack.size <= 1

    // --- Wallet Mode Selection ---

    fun selectNwcMode() {
        navigateTo(WalletPage.NwcSetup)
        autoCheckNwcBackup()
    }

    fun selectSparkMode() {
        navigateTo(WalletPage.SparkSetup)
    }

    private fun autoCheckNwcBackup() {
        val signer = buildSigner() ?: return
        // Cancel any check still in flight from a previous visit to this screen —
        // otherwise two overlapping checks both write to _nwcRestoreState and
        // whichever happens to finish last wins, even if it's the stale one.
        nwcRestoreJob?.cancel()
        _nwcRestoreState.value = NwcRestoreState.Checking
        nwcRestoreJob = viewModelScope.launch {
            try {
                relayPool.ensureWriteRelaysConnected()
                val pubkey = signer.pubkeyHex
                val subId = "nwc-restore-${System.currentTimeMillis()}"
                val filter = Filter(
                    kinds = listOf(Nip78.KIND),
                    authors = listOf(pubkey),
                    dTags = listOf("zapcooking-nwc-backup")
                )
                val seenEventIds = mutableSetOf<String>()
                val events = mutableListOf<NostrEvent>()
                var eoseCount = 0
                val collectJob = launch {
                    relayPool.relayEvents.collect { relayEvent: RelayEvent ->
                        if (relayEvent.subscriptionId == subId && seenEventIds.add(relayEvent.event.id)) {
                            events.add(relayEvent.event)
                        }
                    }
                }
                val eoseJob = launch {
                    relayPool.eoseSignals.collect { id ->
                        if (id == subId) eoseCount++
                    }
                }
                try {
                    yield()
                    val allCount = relayPool.getRelayUrls().size
                    relayPool.sendToAll(ClientMessage.req(subId, filter))

                    withTimeoutOrNull(8_000) {
                        while (eoseCount < allCount) {
                            delay(200)
                            if (eoseCount >= (allCount * 2 + 2) / 3) break
                        }
                    }
                } finally {
                    collectJob.cancel()
                    eoseJob.cancel()
                    relayPool.closeOnAllRelays(subId)
                }

                val latest = events
                    .filter { !Nip78.isDeletedBackup(it) }
                    .maxByOrNull { it.created_at }

                if (latest == null) {
                    _nwcRestoreState.value = NwcRestoreState.NotFound
                    return@launch
                }

                val decrypted = try {
                    withContext(Dispatchers.Default) {
                        signer.nip44Decrypt(latest.content, latest.pubkey)
                    }
                } catch (_: Exception) { null }

                if (decrypted != null &&
                    (decrypted.startsWith("nostr+walletconnect://") || decrypted.startsWith("nostrwalletconnect://"))) {
                    _nwcRestoreState.value = NwcRestoreState.Found(decrypted, latest.created_at)
                } else {
                    _nwcRestoreState.value = NwcRestoreState.NotFound
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _nwcRestoreState.value = NwcRestoreState.NotFound
            }
        }
    }

    fun acceptNwcRestore() {
        val state = _nwcRestoreState.value as? NwcRestoreState.Found ?: return
        _nwcRestoreState.value = NwcRestoreState.Idle
        connectNwcWallet(state.connectionString)
    }

    fun dismissNwcRestore() {
        _nwcRestoreState.value = NwcRestoreState.Idle
    }

    private fun autoCheckRelayBackup() {
        val signer = buildSigner() ?: return
        _autoCheckState.value = AutoCheckState.Checking
        viewModelScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                relayPool.ensureWriteRelaysConnected()
                val tConn = System.currentTimeMillis()
                Log.d("WalletBackup", "autoCheck: ensureWriteRelaysConnected took ${tConn - t0}ms")
                val pubkey = signer.pubkeyHex
                val ts = System.currentTimeMillis()
                val subId = "auto-check-$ts"
                val filter = Nip78.backupFilter(pubkey)
                val seenEventIds = mutableSetOf<String>()
                val events = mutableListOf<NostrEvent>()
                var eoseCount = 0
                var foundSparkBackup = false
                Log.d("WalletBackup", "autoCheck: connected=${relayPool.connectedCount.value} all=${relayPool.getRelayUrls().size}")
                val collectJob = launch {
                    relayPool.relayEvents.collect { relayEvent: RelayEvent ->
                        if (relayEvent.subscriptionId == subId && seenEventIds.add(relayEvent.event.id)) {
                            val dTag = Nip78.extractDTag(relayEvent.event)
                            if (dTag != null && dTag.startsWith("spark-wallet-backup")) {
                                foundSparkBackup = true
                                Log.d("WalletBackup", "autoCheck: spark backup d=$dTag from=${relayEvent.relayUrl} +${System.currentTimeMillis() - tConn}ms")
                            }
                            events.add(relayEvent.event)
                        }
                    }
                }
                val eoseJob = launch {
                    relayPool.eoseSignals.collect { id ->
                        if (id == subId) {
                            eoseCount++
                            Log.d("WalletBackup", "autoCheck: EOSE $eoseCount +${System.currentTimeMillis() - tConn}ms")
                        }
                    }
                }
                yield() // ensure collectors are subscribed before sending REQ
                val allCount = relayPool.getRelayUrls().size
                val minEose = (allCount * 2 + 2) / 3 // 2/3 majority
                relayPool.sendToAll(ClientMessage.req(subId, filter))
                Log.d("WalletBackup", "autoCheck: REQ sent to $allCount relays (need $minEose EOSE) +${System.currentTimeMillis() - tConn}ms")

                // Wait for 2/3 of relays, or early-exit if backup found + majority
                withTimeoutOrNull(10_000) {
                    while (eoseCount < allCount) {
                        delay(200)
                        if (eoseCount >= minEose && (foundSparkBackup || eoseCount >= allCount - 2)) break
                    }
                }
                val tEose = System.currentTimeMillis()
                Log.d("WalletBackup", "autoCheck: EOSE wait done $eoseCount/$allCount events=${events.size} (deduped) took ${tEose - tConn}ms (total ${tEose - t0}ms)")
                collectJob.cancel()
                eoseJob.cancel()
                relayPool.closeOnAllRelays(subId)

                // Filter to spark-wallet-backup events only, group by d-tag
                val sparkEvents = events.filter { event ->
                    val dTag = Nip78.extractDTag(event)
                    dTag != null && dTag.startsWith("spark-wallet-backup") && !Nip78.isDeletedBackup(event)
                }
                Log.d("WalletBackup", "autoCheck: ${sparkEvents.size} valid spark events out of ${events.size} total")

                val newestPerWallet = sparkEvents
                    .groupBy { Nip78.extractDTag(it) }
                    .mapValues { (_, evts) -> evts.maxByOrNull { it.created_at }!! }
                    .values.sortedByDescending { it.created_at }

                if (newestPerWallet.isEmpty()) {
                    Log.d("WalletBackup", "autoCheck: no valid spark backup (total ${System.currentTimeMillis() - t0}ms)")
                    _autoCheckState.value = AutoCheckState.NotFound
                    return@launch
                }

                val tDecrypt = System.currentTimeMillis()
                val decrypted = withContext(Dispatchers.Default) {
                    newestPerWallet.mapNotNull { event ->
                        val mnemonic = Nip78.decryptBackup(signer, event)
                        if (mnemonic != null) {
                            BackupEntry(
                                mnemonic = mnemonic,
                                walletId = Nip78.extractWalletId(event),
                                createdAt = event.created_at
                            )
                        } else {
                            Log.d("WalletBackup", "autoCheck: decrypt FAILED for d=${Nip78.extractDTag(event)}")
                            null
                        }
                    }
                }
                Log.d("WalletBackup", "autoCheck: decrypted ${decrypted.size}/${newestPerWallet.size} in ${System.currentTimeMillis() - tDecrypt}ms")

                when {
                    decrypted.isEmpty() -> {
                        _autoCheckState.value = AutoCheckState.NotFound
                    }
                    decrypted.size == 1 -> {
                        val entry = decrypted.first()
                        Log.d("WalletBackup", "autoCheck: single wallet found, ${entry.mnemonic.split(" ").size} words (total ${System.currentTimeMillis() - t0}ms)")
                        _autoCheckState.value = AutoCheckState.Found(
                            mnemonic = entry.mnemonic,
                            walletId = entry.walletId,
                            createdAt = entry.createdAt
                        )
                    }
                    else -> {
                        Log.d("WalletBackup", "autoCheck: ${decrypted.size} wallets found (total ${System.currentTimeMillis() - t0}ms)")
                        _autoCheckState.value = AutoCheckState.MultipleFound(decrypted)
                    }
                }
            } catch (_: Exception) {
                _autoCheckState.value = AutoCheckState.NotFound
            }
        }
    }

    fun restoreFromAutoCheck() {
        val state = _autoCheckState.value
        if (state is AutoCheckState.Found) {
            _autoCheckState.value = AutoCheckState.Idle
            restoreSparkWallet(state.mnemonic)
        }
    }

    fun selectAutoCheckBackup(entry: BackupEntry) {
        _autoCheckState.value = AutoCheckState.Found(
            mnemonic = entry.mnemonic,
            walletId = entry.walletId,
            createdAt = entry.createdAt
        )
    }

    fun dismissAutoCheck() {
        _autoCheckState.value = AutoCheckState.Idle
    }

    // --- NWC Connection ---

    fun updateConnectionString(value: String) {
        _connectionString.value = value
    }

    fun connectNwcWallet(uri: String = _connectionString.value, silent: Boolean = false) {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return

        val parsed = cooking.zap.app.nostr.Nip47.parseConnectionString(trimmed)
        if (parsed == null) {
            _walletState.value = WalletState.Error("Invalid connection string")
            return
        }

        walletModeRepo.setMode(WalletMode.NWC)
        _walletMode.value = WalletMode.NWC
        skipAutoCreate = false
        walletModeRepo.setAutoCreateSkipped(false)

        _statusLines.value = emptyList()
        if (!silent) _walletState.value = WalletState.Connecting
        nwcRepo.saveConnectionString(trimmed)
        _connectionString.value = trimmed

        // Extract lud16 from NWC URI if present
        if (parsed.lud16 != null) {
            _lightningAddress.value = parsed.lud16
        }

        startStatusCollection(nwcRepo)
        nwcRepo.connect()
        // Prove the wallet actually answers before trusting the session:
        // connect() only opens the relay subscription, so a revoked or
        // offline wallet would otherwise "connect" and the first RPC would
        // hang the full request timeout in silence. The URI stays saved in
        // both failure cases (an offline wallet may come back); the doomed
        // balance/monitor refreshes are skipped entirely. A previous probe
        // or monitor from an earlier connect is cancelled first — a stale
        // monitor can observe the new false→true relay transition and fire
        // a balance fetch that races this probe's verdict.
        livenessProbeJob?.cancel()
        connectionMonitorJob?.cancel()
        livenessProbeJob = viewModelScope.launch {
            _nwcProbeInFlight.value = true
            try {
                val problem = nwcRepo.probeLiveness().let(::nwcLivenessProblem)
                _nwcConnectionProblem.value = problem
                if (problem == null) {
                    startConnectionMonitor(nwcRepo)
                } else {
                    _statusLines.value = _statusLines.value + problem
                    _walletState.value = WalletState.Error(problem)
                }
            } finally {
                _nwcProbeInFlight.value = false
            }
        }
    }

    /**
     * Translate a liveness verdict into user-facing copy, mirroring the iOS
     * `nwcLivenessProblem` strings: refused and unresponsive get distinct
     * wording so the user knows whether to mint a fresh connection string
     * or just check whether their wallet app is open.
     */
    private fun nwcLivenessProblem(liveness: NwcLiveness): String? = when (liveness) {
        NwcLiveness.Alive -> null
        NwcLiveness.Refused ->
            "Your wallet refused this connection — it may have been revoked. " +
                "Reconnect with a fresh connection string from your wallet app."
        NwcLiveness.Unresponsive ->
            "Your wallet didn't respond within a few seconds. It may be offline, " +
                "or the connection was revoked — check your wallet app and try again."
    }

    // --- Spark Connection ---

    fun generateSparkWallet() {
        switchSparkWallet { sparkRepo.newMnemonic() }
    }

    fun updateRestoreMnemonic(value: String) {
        _restoreMnemonic.value = value
    }

    /** False if the phrase isn't valid or couldn't be saved. The wallet is then unchanged. */
    fun restoreSparkWallet(mnemonic: String = _restoreMnemonic.value): Boolean {
        val trimmed = mnemonic.trim().lowercase()
        Log.d("WalletBackup", "restoreSparkWallet: validating ${trimmed.split(" ").size} words")
        val validationError = sparkRepo.validateMnemonic(trimmed)
        if (validationError != null) {
            Log.e("WalletVM", "restoreSparkWallet: validation failed: $validationError")
            _phraseNotSaved.value = false
            _sendError.value = validationError
            return false
        }
        Log.d("WalletBackup", "restoreSparkWallet: saving and connecting")
        return switchSparkWallet { trimmed }
    }

    fun confirmSparkBackup() {
        connectSparkWallet()
    }

    private fun connectSparkWallet(silent: Boolean = false) {
        // Its verdict is about the NWC wallet, and would replace this one's state.
        livenessProbeJob?.cancel()
        walletModeRepo.setMode(WalletMode.SPARK)
        _walletMode.value = WalletMode.SPARK

        _statusLines.value = emptyList()
        if (!silent) _walletState.value = WalletState.Connecting

        startStatusCollection(sparkRepo)
        sparkRepo.connect()
        startConnectionMonitor(sparkRepo)

        // Fetch lightning address and check relay backup once connected
        viewModelScope.launch {
            sparkRepo.isConnected.first { it }
            fetchLightningAddress()
            if (keyRepo.isLoggedIn() && !computeIsDefaultWallet()) {
                checkRelayBackupStatuses()
            }
        }
    }

    fun showMnemonicBackup() {
        val mnemonic = sparkRepo.getMnemonic() ?: return
        navigateTo(WalletPage.SparkBackup(mnemonic))
    }

    fun acknowledgeSeedBackup() {
        sparkRepo.setSeedBackupAcknowledged(true)
        _seedBackupAcked.value = true
        navigateBack()
    }

    // --- Shared connection helpers ---

    private fun startStatusCollection(provider: WalletProvider) {
        statusCollectJob?.cancel()
        statusCollectJob = viewModelScope.launch {
            provider.statusLog.collect { line ->
                _statusLines.value = _statusLines.value + line
            }
        }
    }

    private fun startConnectionMonitor(provider: WalletProvider) {
        connectJob?.cancel()
        val timeoutMs = if (_walletMode.value == WalletMode.SPARK) 60_000L else 20_000L
        connectJob = viewModelScope.launch {
            // Spark says when an attempt has failed, so there is no need to wait out the timeout.
            val failed = if (provider === sparkRepo) sparkRepo.connectFailed else flowOf(false)
            val connected = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                combine(provider.isConnected, failed) { up, down -> up to down }
                    .first { (up, down) -> up || down }.first
            }
            if (connected != true && _walletState.value !is WalletState.Connected) {
                _statusLines.value = _statusLines.value + "Connection timed out"
                _walletState.value = WalletState.Error("Connection timed out")
            }
        }

        connectionMonitorJob?.cancel()
        connectionMonitorJob = viewModelScope.launch {
            provider.isConnected.collect { connected ->
                if (connected) {
                    val result = provider.fetchBalance()
                    result.fold(
                        onSuccess = { balanceMsats ->
                            _walletState.value = WalletState.Connected(balanceMsats)
                        },
                        onFailure = { e ->
                            _walletState.value = WalletState.Error(e.message ?: "Failed to fetch balance")
                        }
                    )
                    // Fetch NWC node info (alias / methods) so the dashboard top
                    // bar and Wallet Info expandable can render it. Spark exposes
                    // its identity via getInfo() on the SDK side; no extra fetch
                    // needed there.
                    if (provider === nwcRepo) {
                        launch { nwcRepo.fetchNodeInfo() }
                    }
                }
            }
        }
    }

    /**
     * Reads the balance again. With [keepShown], a balance on screen stays when it can't be read:
     * an error here replaces the whole wallet, which would hide how a payment ended.
     */
    fun refreshBalance(keepShown: Boolean = false) {
        viewModelScope.launch {
            val result = activeProvider.fetchBalance()
            result.fold(
                onSuccess = { balanceMsats ->
                    _walletState.value = WalletState.Connected(balanceMsats)
                },
                onFailure = { e ->
                    if (keepShown && _walletState.value is WalletState.Connected) return@launch
                    _walletState.value = WalletState.Error(e.message ?: "Failed to fetch balance")
                }
            )
        }
    }

    /**
     * Turn the USD balance on or off.
     *
     * The conversion itself happens inside the Spark SDK; this only records
     * the preference and then reloads, because enabling can immediately
     * convert an existing balance and the dashboard would otherwise keep
     * showing the pre-toggle figure.
     */
    fun setStableBalanceEnabled(enabled: Boolean) {
        if (_walletMode.value != WalletMode.SPARK) return
        if (_stableBalanceUpdating.value) return
        _stableBalanceUpdating.value = true
        _stableBalanceError.value = null
        viewModelScope.launch {
            sparkRepo.setStableBalanceEnabled(enabled).fold(
                onSuccess = {
                    refreshBalance()
                    refreshTransactionsQuietly()
                },
                onFailure = { e ->
                    _stableBalanceError.value = e.message ?: "Unable to update USD balance"
                }
            )
            _stableBalanceUpdating.value = false
        }
    }

    fun clearStableBalanceError() {
        _stableBalanceError.value = null
    }

    fun deleteWallet() {
        connectJob?.cancel()
        statusCollectJob?.cancel()
        connectionMonitorJob?.cancel()
        livenessProbeJob?.cancel()

        val wasSpark = _walletMode.value == WalletMode.SPARK

        when (_walletMode.value) {
            WalletMode.NWC -> {
                nwcRepo.disconnect()
                nwcRepo.clearConnection()
            }
            WalletMode.SPARK -> {
                sparkRepo.disconnect()
                sparkRepo.clearMnemonic()
            }
            WalletMode.NONE -> {}
        }

        walletModeRepo.setMode(WalletMode.NONE)
        _walletMode.value = WalletMode.NONE
        _walletState.value = WalletState.NotConnected
        _connectionString.value = ""
        _statusLines.value = emptyList()
        clearWalletDisplayState()
        _isDefaultWallet.value = false

        // Suppress the auto-create on the next navigateHome — the user
        // explicitly disconnected to choose a different wallet. They'll land
        // on the SparkSetup screen with the three options. Persist so the
        // choice survives app restarts.
        skipAutoCreate = true
        walletModeRepo.setAutoCreateSkipped(true)

        pageStack.clear()
        pageStack.add(WalletPage.Home)
        if (wasSpark && keyRepo.hasKeypair()) {
            pageStack.add(WalletPage.SparkSetup)
            _currentPage.value = WalletPage.SparkSetup
        } else {
            _currentPage.value = WalletPage.Home
        }
    }

    /**
     * Cancel on the NWC page. While a Spark wallet is still connecting the page offers Cancel for
     * that too, and [disconnectWallet] would delete its phrase: only leave the page then.
     *
     * A Spark wallet still stored on this phone is the wallet in use again.
     */
    fun cancelNwcSetup() {
        if (_walletMode.value == WalletMode.NWC) disconnectWallet() else navigateHome()
        if (_walletMode.value == WalletMode.NONE && sparkRepo.storedPhrase() != StoredPhrase.NONE) {
            walletModeRepo.setMode(WalletMode.SPARK)
            refreshState()
        }
    }

    fun disconnectWallet() {
        connectJob?.cancel()
        statusCollectJob?.cancel()
        connectionMonitorJob?.cancel()
        livenessProbeJob?.cancel()

        when (_walletMode.value) {
            WalletMode.NWC -> {
                nwcRepo.disconnect()
                nwcRepo.clearConnection()
            }
            WalletMode.SPARK -> {
                sparkRepo.disconnect()
                sparkRepo.clearMnemonic()
            }
            WalletMode.NONE -> {}
        }

        walletModeRepo.setMode(WalletMode.NONE)
        _walletMode.value = WalletMode.NONE
        _walletState.value = WalletState.NotConnected
        _connectionString.value = ""
        _statusLines.value = emptyList()
        clearWalletDisplayState()
        navigateHome()
    }

    /**
     * Suspend the active wallet connection for an account switch without clearing
     * stored credentials. The new account's wallet will be loaded by refreshState()
     * after the repo reload completes.
     */
    fun suspendForAccountSwitch() {
        connectJob?.cancel()
        statusCollectJob?.cancel()
        connectionMonitorJob?.cancel()
        livenessProbeJob?.cancel()

        when (_walletMode.value) {
            WalletMode.NWC -> nwcRepo.disconnect()
            WalletMode.SPARK -> sparkRepo.disconnect()
            WalletMode.NONE -> {}
        }

        _walletMode.value = WalletMode.NONE
        _walletState.value = WalletState.NotConnected
        _connectionString.value = ""
        _statusLines.value = emptyList()
        clearWalletDisplayState()
        navigateHome()
    }

    fun refreshState() {
        _walletMode.value = walletModeRepo.getMode()
        _isDefaultWallet.value = computeIsDefaultWallet()
        _seedBackupAcked.value = sparkRepo.isSeedBackupAcknowledged()
        skipAutoCreate = walletModeRepo.isAutoCreateSkipped()
        val mode = _walletMode.value
        val provider = activeProvider

        if (!provider.hasConnection()) {
            _walletState.value = WalletState.NotConnected
            return
        }

        if (provider.isConnected.value) {
            // A wallet that failed its liveness probe — or is being probed
            // right now — would silently eat the full request timeout: skip
            // the doomed refresh. A standing problem gets a CHEAP re-probe
            // instead, so a wallet that recovered clears the flag and the
            // balance follows; the probe in-flight flag covers the window
            // before the first verdict lands.
            val nwcProblemStanding = mode == WalletMode.NWC && _nwcConnectionProblem.value != null
            when {
                mode == WalletMode.NWC && _nwcProbeInFlight.value -> {}
                nwcProblemStanding -> viewModelScope.launch {
                    val problem = nwcRepo.probeLiveness().let(::nwcLivenessProblem)
                    _nwcConnectionProblem.value = problem
                    if (problem == null) refreshBalance()
                }
                else -> refreshBalance()
            }
            if (mode == WalletMode.SPARK) fetchLightningAddress()
        } else if (_walletState.value is WalletState.Connected) {
            // Was previously connected — reconnect silently
            when (mode) {
                WalletMode.NWC -> connectNwcWallet(nwcRepo.getConnectionString() ?: "", silent = true)
                WalletMode.SPARK -> connectSparkWallet(silent = true)
                WalletMode.NONE -> {}
            }
        } else {
            when (mode) {
                WalletMode.NWC -> connectNwcWallet(nwcRepo.getConnectionString() ?: "")
                // Not while another wallet is being set up, see [setUpAnotherWallet].
                WalletMode.SPARK -> if (WalletPage.ModeSelection !in pageStack) connectSparkWallet()
                WalletMode.NONE -> {}
            }
        }
    }

    // --- Lightning Address ---

    fun fetchLightningAddress() {
        if (_walletMode.value != WalletMode.SPARK) return
        viewModelScope.launch {
            _lightningAddressLoading.value = true
            val result = sparkRepo.getLightningAddress()
            result.fold(
                onSuccess = { address ->
                    _lightningAddress.value = address
                },
                onFailure = { /* silently ignore */ }
            )
            _lightningAddressLoading.value = false
        }
    }

    fun checkAddressAvailable(username: String) {
        _addressCheckLoading.value = true
        _addressAvailable.value = null
        _lightningAddressError.value = null
        viewModelScope.launch {
            val result = sparkRepo.checkLightningAddressAvailable(username)
            result.fold(
                onSuccess = { available ->
                    _addressAvailable.value = available
                    if (!available) {
                        _lightningAddressError.value = "Username is already taken"
                    }
                },
                onFailure = { e ->
                    _lightningAddressError.value = e.message ?: "Check failed"
                }
            )
            _addressCheckLoading.value = false
        }
    }

    fun registerLightningAddress(username: String) {
        _lightningAddressLoading.value = true
        _lightningAddressError.value = null
        viewModelScope.launch {
            val result = sparkRepo.registerLightningAddress(username)
            result.fold(
                onSuccess = { fullAddress ->
                    _lightningAddress.value = fullAddress
                    _registeredAddress.value = fullAddress
                    _showBioPrompt.value = true
                    _lightningAddressLoading.value = false
                },
                onFailure = { e ->
                    _lightningAddressError.value = e.message ?: "Registration failed"
                    _lightningAddressLoading.value = false
                }
            )
        }
    }

    fun dismissBioPrompt() {
        _showBioPrompt.value = false
        _registeredAddress.value = null
        navigateBack()
    }

    fun addAddressToNostrBio() {
        val address = _registeredAddress.value ?: return
        val signer = buildSigner() ?: return
        val lists = ownLists ?: return
        _showBioPrompt.value = false

        viewModelScope.launch {
            // When it can't be saved, OwnLists.messages says why.
            lists.edit(signer, 0) {
                ProfileContent.edited(
                    eventRepo.getSignedProfile(signer.pubkeyHex), eventRepo.getProfileData(signer.pubkeyHex), mapOf("lud16" to address),
                )
            }

            _registeredAddress.value = null
            navigateBack()
        }
    }

    fun deleteLightningAddress() {
        _lightningAddressLoading.value = true
        _lightningAddressError.value = null
        viewModelScope.launch {
            val result = sparkRepo.deleteLightningAddress()
            result.fold(
                onSuccess = {
                    _lightningAddress.value = null
                },
                onFailure = { e ->
                    _lightningAddressError.value = e.message ?: "Failed to delete address"
                }
            )
            _lightningAddressLoading.value = false
        }
    }

    fun resetAddressSetupState() {
        _addressAvailable.value = null
        _addressCheckLoading.value = false
        _lightningAddressError.value = null
    }

    // --- Send flow ---

    fun updateSendInput(value: String) {
        _sendInput.value = value
        _sendError.value = null
    }

    fun updateSendAmount(digit: Char) {
        val current = _sendAmount.value
        if (current.length < 10) {
            _sendAmount.value = current + digit
        }
    }

    fun sendAmountBackspace() {
        val current = _sendAmount.value
        if (current.isNotEmpty()) {
            _sendAmount.value = current.dropLast(1)
        }
    }

    fun setSendAmount(amount: String) {
        _sendAmount.value = amount.filter { it.isDigit() }.take(12)
    }

    fun processInput(input: String = _sendInput.value) {
        val trimmed = input.trim()
            .removePrefix("lightning:")
            .removePrefix("bitcoin:")
            .removePrefix("BITCOIN:")
        _sendError.value = null

        when {
            Noffer.isNofferString(trimmed) -> {
                val noffer = Noffer.decodeOrNull(trimmed)
                if (noffer == null) {
                    _sendError.value = "Invalid CLINK offer"
                    return
                }
                // Resolve the offer service's profile so the send pages and
                // transaction history can show the payee by name.
                eventRepo.requestProfileIfMissing(noffer.pubkey)
                if (noffer.pricing == NofferPricing.FIXED) {
                    // Amount is baked into the offer — go straight to the invoice.
                    resolveNofferInvoice(noffer, null)
                } else {
                    _sendAmount.value = ""
                    navigateTo(WalletPage.SendAmount(noffer.raw))
                }
            }
            isBitcoinAddress(trimmed) -> {
                if (_walletMode.value != WalletMode.SPARK) {
                    _sendError.value = "On-chain Bitcoin requires a Spark wallet"
                    return
                }
                _sendAmount.value = ""
                _onchainError.value = null
                clearOnchainQuote()
                navigateTo(WalletPage.OnchainSendAmount(trimmed))
            }
            trimmed.lowercase().startsWith("lnbc") -> {
                val decoded = Bolt11.decode(trimmed)
                if (decoded == null) {
                    _sendError.value = "Invalid BOLT11 invoice"
                    return
                }
                if (decoded.isExpired()) {
                    _sendError.value = "Invoice has expired"
                    return
                }
                navigateTo(WalletPage.SendConfirm(
                    invoice = trimmed,
                    amountSats = decoded.amountSats,
                    paymentHash = decoded.paymentHash,
                    description = decoded.description
                ))
            }
            trimmed.contains("@") && trimmed.contains(".") -> {
                _sendAmount.value = ""
                navigateTo(WalletPage.SendAmount(trimmed))
            }
            else -> {
                _sendError.value = "Enter a lightning address, BOLT11 invoice, Bitcoin address, or CLINK offer"
            }
        }
    }

    private fun isBitcoinAddress(s: String): Boolean {
        if (s.length < 26 || s.length > 90) return false
        // Bech32 / Bech32m segwit addresses (bc1q… or bc1p…) — enforce valid charset
        if (s.lowercase().startsWith("bc1")) {
            return s.matches(Regex("bc1[ac-hj-np-z02-9]{6,87}", RegexOption.IGNORE_CASE))
        }
        // Legacy P2PKH (1…) and P2SH (3…)
        if (s.startsWith("1") || s.startsWith("3")) {
            return s.matches(Regex("[13][a-km-zA-HJ-NP-Z1-9]{25,34}"))
        }
        return false
    }

    fun resolveLightningAddress(address: String, amountSats: Long) {
        // The SendAmount page is shared between lightning addresses and CLINK
        // offers — route noffer-shaped input through the kind-21001 RPC.
        if (Noffer.isNofferString(address)) {
            val noffer = Noffer.decodeOrNull(address)
            if (noffer == null) {
                _sendError.value = "Invalid CLINK offer"
                return
            }
            resolveNofferInvoice(noffer, amountSats)
            return
        }
        _isLoading.value = true
        viewModelScope.launch {
            try {
                lightningAddressConfirmPage(address, amountSats, httpClient).fold(
                    onSuccess = { navigateTo(it) },
                    onFailure = { _sendError.value = it.message ?: "Failed to resolve address" }
                )
            } catch (e: Exception) {
                _sendError.value = e.message ?: "Failed to resolve address"
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * Request a bolt11 invoice for a CLINK offer via the kind-21001 RPC and
     * move to the confirm page. [amountSats] is null for Fixed offers (the
     * service knows the price).
     */
    private fun resolveNofferInvoice(noffer: NofferData, amountSats: Long?) {
        _isLoading.value = true
        viewModelScope.launch {
            try {
                val signer = buildSigner()
                if (signer == null) {
                    _sendError.value = "Sign in with a key that can sign to pay an offer"
                    return@launch
                }
                val invoice = NofferClient.requestInvoice(noffer, signer, amountSats)
                val payeeName = eventRepo.getProfileData(noffer.pubkey)?.displayString
                navigateTo(offerConfirmPage(noffer, amountSats, invoice, payeeName))
            } catch (e: NofferException) {
                _sendError.value = if (e.code == 5 && e.rangeMin != null && e.rangeMax != null) {
                    "Amount out of range: ${e.rangeMin}-${e.rangeMax} sats"
                } else {
                    e.message ?: "Failed to resolve offer"
                }
            } catch (e: Exception) {
                _sendError.value = e.message ?: "Failed to resolve offer"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun prepareFee(invoice: String) {
        clearFeeState()
        if (_walletMode.value != WalletMode.SPARK) {
            _feeState.value = FeeState.Unavailable
            return
        }
        _feeState.value = FeeState.Loading
        preparedInvoice.prepare(viewModelScope, invoice, sparkRepo::prepareSendPayment) { answer ->
            val feeSats = answer.getOrNull()?.first
            _feeState.value = if (feeSats != null) FeeState.Estimated(feeSats) else FeeState.Unavailable
        }
    }

    private fun clearFeeState() {
        _feeState.value = FeeState.Idle
        preparedInvoice.clear()
    }

    fun payInvoice(invoice: String) {
        // Only the invoice on the page, and only once: after the first tap the page is Sending.
        if ((_currentPage.value as? WalletPage.SendConfirm)?.invoice != invoice) return
        val prepared = preparedInvoice.take(invoice)
        clearFeeState()
        val sending = WalletPage.Sending(invoice)
        navigateTo(sending)
        viewModelScope.launch {
            val result = if (prepared != null && _walletMode.value == WalletMode.SPARK) {
                sparkRepo.sendPreparedPayment(prepared.second)
            } else {
                // Nothing was prepared for this invoice, so the wallet prepares it now.
                activeProvider.payInvoice(invoice)
            }

            result.fold(
                onSuccess = {
                    showResult(sending, WalletPage.SendResult(true, "Payment sent!"), success = true)
                    refreshBalance(keepShown = true)
                },
                onFailure = { e ->
                    showResult(sending, WalletPage.SendResult(false, e.message ?: "Payment failed"), success = false)
                }
            )
        }
    }

    /**
     * Puts a payment's [result] where that payment's own page is, also when another page is on top.
     * When the member has left that page, no other page is touched and [resultsElsewhere] tells them.
     * It also tells them when they are on another screen: the Wallet tab would close the page unseen.
     */
    private fun showResult(own: WalletPage, result: WalletPage, success: Boolean) {
        // The same page, not an equal one: the same invoice can be opened again meanwhile.
        val at = pageStack.indexOfFirst { it === own }
        if (at < 0 || !isOnScreen) _resultsElsewhere.trySend(success)
        if (at < 0) return
        pageStack[at] = result
        _currentPage.value = pageStack.last()
    }

    // --- On-chain flow ---

    /**
     * Fetch a Bitcoin deposit address for the Receive screen's Bitcoin tab.
     * Caches the result; re-selecting the tab won't refetch unless [force] is set.
     */
    fun loadDepositAddress(force: Boolean = false) {
        if (!force && _depositAddress.value != null) return
        if (_depositAddressLoading.value) return
        _depositAddressLoading.value = true
        _depositAddressError.value = null
        viewModelScope.launch {
            sparkRepo.getDepositAddress().fold(
                onSuccess = { address -> _depositAddress.value = address },
                onFailure = { e -> _depositAddressError.value = e.message ?: "Failed to get deposit address" }
            )
            _depositAddressLoading.value = false
        }
    }

    /**
     * Fetch a fee quote for an on-chain send and hold it inline (the amount
     * screen shows the breakdown + Continue). Does not navigate.
     */
    fun prepareOnchainSend(address: String, amountSats: Long) {
        clearOnchainQuote()
        _onchainFeeLoading.value = true
        _onchainError.value = null
        preparedOnchain.prepare(
            viewModelScope,
            OnchainPayment(address, amountSats),
            { sparkRepo.prepareOnchainSend(it.address, it.amountSats) }
        ) { answer ->
            answer.fold(
                onSuccess = { (feeQuote, _) -> _onchainFeeQuote.value = feeQuote },
                onFailure = { e -> _onchainError.value = e.message ?: "Failed to estimate fee" }
            )
            _onchainFeeLoading.value = false
        }
    }

    /** Discard a fee quote, held or on its way (e.g. when the amount changes or on back). */
    fun clearOnchainQuote() {
        _onchainFeeQuote.value = null
        _onchainFeeLoading.value = false
        preparedOnchain.clear()
    }

    /** Advance from the amount screen to the confirm screen using the held quote. */
    fun continueToOnchainConfirm(address: String, amountSats: Long) {
        // A quote for another address or amount is dropped, which brings "Get Fee Quote" back.
        val (quote, _) = preparedOnchain.find(OnchainPayment(address, amountSats)) ?: return clearOnchainQuote()
        navigateTo(WalletPage.OnchainSendConfirm(address, amountSats, quote))
    }

    /** Sends what was prepared for exactly this address and amount, once. */
    fun sendOnchain(
        address: String,
        amountSats: Long,
        speed: breez_sdk_spark.OnchainConfirmationSpeed = breez_sdk_spark.OnchainConfirmationSpeed.MEDIUM
    ) {
        val prepared = preparedOnchain.take(OnchainPayment(address, amountSats))
        clearOnchainQuote()
        if (prepared == null) {
            // A second tap while it is being sent changes nothing. Otherwise there is nothing to
            // send for this page, so go back to where a new fee can be asked for.
            if (!_isLoading.value && _currentPage.value is WalletPage.OnchainSendConfirm) navigateBack()
            return
        }
        _isLoading.value = true
        val confirming = pageStack.last()
        viewModelScope.launch {
            sparkRepo.sendOnchain(prepared.second, speed).fold(
                onSuccess = { paymentId ->
                    showResult(confirming, WalletPage.OnchainSendResult(true, paymentId, "Payment sent"), success = true)
                    refreshBalance(keepShown = true)
                },
                onFailure = { e ->
                    showResult(
                        confirming,
                        WalletPage.OnchainSendResult(false, null, e.message ?: "Payment failed"),
                        success = false
                    )
                }
            )
            _isLoading.value = false
        }
    }

    fun claimAllDeposits() {
        viewModelScope.launch {
            sparkRepo.unclaimedDeposits.value.forEach { deposit ->
                sparkRepo.claimDeposit(deposit.txid, deposit.vout)
            }
        }
    }

    // --- Receive flow ---

    /** Set the receive amount directly from the native keyboard input field. */
    fun setReceiveAmount(value: String) {
        _receiveAmount.value = value
    }

    fun generateInvoice(amountSats: Long, description: String = "", expirySecs: Int = 3600) {
        _isLoading.value = true
        viewModelScope.launch {
            val result = activeProvider.makeInvoice(amountSats * 1000, description, expirySecs)
            result.fold(
                onSuccess = { invoice ->
                    navigateTo(WalletPage.ReceiveInvoice(invoice, amountSats))
                    startSyncPolling()
                },
                onFailure = { e ->
                    _sendError.value = e.message ?: "Failed to create invoice"
                }
            )
            _isLoading.value = false
        }
    }

    // --- Transactions ---

    /**
     * Re-list transactions without toggling the loading spinner or resetting
     * paging — used for live updates (pending → settled, claimed deposits).
     */
    private fun refreshTransactionsQuietly() {
        viewModelScope.launch {
            val mapped = withContext(Dispatchers.IO) {
                val zapMaps = eventRepo.getZapReceiptCounterparties()
                activeProvider.listTransactions().map { txs -> enrichTransactions(txs, zapMaps) }
            }
            mapped.onSuccess { txs ->
                _transactions.value = dedupTransactions(txs)
                requestMissingProfiles(txs)
            }
        }
    }

    fun loadTransactions() {
        _isLoading.value = true
        _transactionsError.value = null
        _hasMoreTransactions.value = true
        viewModelScope.launch {
            // Kick off sync + zap receipt fetch in background (don't block)
            if (_walletMode.value == WalletMode.SPARK) {
                launch { sparkRepo.syncWallet() }
            }
            val zapJob = launch { fetchUserZapReceipts() }

            // Show transactions immediately using whatever zap data we already have cached
            val mapped = withContext(Dispatchers.IO) {
                val zapMaps = eventRepo.getZapReceiptCounterparties()
                val result = activeProvider.listTransactions()
                result.map { txs -> enrichTransactions(txs, zapMaps) }
            }
            mapped.fold(
                onSuccess = { txs ->
                    _transactions.value = dedupTransactions(txs)
                    _hasMoreTransactions.value = txs.size >= 50
                    requestMissingProfiles(txs)
                },
                onFailure = { e -> _transactionsError.value = e.message ?: "Failed to load transactions" }
            )
            _isLoading.value = false

            // After zap receipts arrive, re-enrich to pick up newly fetched counterparties
            zapJob.join()
            val current = _transactions.value
            if (current.isNotEmpty()) {
                val reEnriched = withContext(Dispatchers.IO) {
                    val zapMaps = eventRepo.getZapReceiptCounterparties()
                    enrichTransactions(current, zapMaps)
                }
                if (reEnriched != current) {
                    _transactions.value = dedupTransactions(reEnriched)
                    requestMissingProfiles(reEnriched)
                }
            }
        }
    }

    /**
     * Collapse exact backend duplicates and order transactions deterministically.
     *
     * A self-send surfaces as two records sharing one payment hash — one
     * outgoing, one incoming. Both legs must survive (we only drop repeats of
     * the same (paymentHash, type)), and on a timestamp tie the incoming
     * "received" leg sorts above its outgoing "sent" leg so the conclusion of
     * the payment reads on top. Mirrors iOS WalletStore.dedupTransactions.
     */
    private fun dedupTransactions(txs: List<WalletTransaction>): List<WalletTransaction> =
        txs.distinctBy { it.paymentHash to it.type }
            .sortedWith(
                compareByDescending<WalletTransaction> { it.settledAt ?: it.createdAt }
                    .thenBy { if (it.type == "incoming") 0 else 1 }
            )

    private fun enrichTransactions(
        txs: List<WalletTransaction>,
        zapMaps: EventRepository.ZapCounterpartyMaps
    ): List<WalletTransaction> {
        return txs.map { tx ->
            if (tx.counterpartyPubkey != null) tx
            else {
                val pubkey = extractCounterpartyPubkey(tx, zapMaps)
                if (pubkey != null && tx.type == "outgoing") {
                    ZapSender.persistRecipient(tx.paymentHash, pubkey)
                }
                tx.copy(counterpartyPubkey = pubkey)
            }
        }
    }

    private fun requestMissingProfiles(txs: List<WalletTransaction>) {
        val missing = txs.mapNotNull { it.counterpartyPubkey }
            .distinct()
            .filter { eventRepo.getProfileData(it) == null }
        missing.forEach { eventRepo.requestProfileIfMissing(it) }
        if (missing.isNotEmpty()) {
            viewModelScope.launch {
                delay(3_000)
                _profileRefreshKey.value++
            }
        }
    }

    fun loadMoreTransactions() {
        if (_isLoadingMore.value) return
        _isLoadingMore.value = true
        viewModelScope.launch {
            val currentSize = _transactions.value.size
            val mapped = withContext(Dispatchers.IO) {
                val zapMaps = eventRepo.getZapReceiptCounterparties()
                val result = activeProvider.listTransactions(limit = 50, offset = currentSize)
                result.map { txs ->
                    txs.map { tx ->
                        if (tx.counterpartyPubkey != null) tx
                        else {
                            val pubkey = extractCounterpartyPubkey(tx, zapMaps)
                            if (pubkey != null && tx.type == "outgoing") {
                                ZapSender.persistRecipient(tx.paymentHash, pubkey)
                            }
                            tx.copy(counterpartyPubkey = pubkey)
                        }
                    }
                }
            }
            mapped.fold(
                onSuccess = { txs ->
                    _transactions.value = dedupTransactions(_transactions.value + txs)
                    _hasMoreTransactions.value = txs.size >= 50
                    val missing = txs.mapNotNull { it.counterpartyPubkey }
                        .distinct()
                        .filter { eventRepo.getProfileData(it) == null }
                    missing.forEach { eventRepo.requestProfileIfMissing(it) }
                    if (missing.isNotEmpty()) {
                        viewModelScope.launch {
                            delay(3_000)
                            _profileRefreshKey.value++
                        }
                    }
                },
                onFailure = { /* silently ignore pagination errors */ }
            )
            _isLoadingMore.value = false
        }
    }

    /**
     * One-shot relay queries for kind 9735 zap receipts involving the current user.
     * Fetches both incoming (p tag = us) and outgoing (P tag = us) receipts.
     * Events auto-persist to ObjectBox via the normal relay event pipeline.
     */
    private suspend fun fetchUserZapReceipts() {
        val pubkey = keyRepo.getPubkeyHex() ?: run {
            Log.d("WalletBackup", "fetchUserZapReceipts: no pubkey")
            return
        }
        val ts = System.currentTimeMillis()

        // Incoming: receipts where we're the recipient (lowercase p tag)
        val inSubId = "zap-rcpt-in-$ts"
        val inFilter = Filter(kinds = listOf(9735), pTags = listOf(pubkey), limit = 1000)
        relayPool.sendToReadRelays(ClientMessage.req(inSubId, inFilter))

        // Outgoing: receipts where we're the sender (uppercase P tag)
        // Not all relays index #P, but those that do will return our outgoing zap receipts.
        val outSubId = "zap-rcpt-out-$ts"
        val outFilter = Filter(kinds = listOf(9735), bigPTags = listOf(pubkey), limit = 1000)
        relayPool.sendToReadRelays(ClientMessage.req(outSubId, outFilter))

        // Wait for EOSE from both in parallel
        coroutineScope {
            launch { withTimeoutOrNull(5_000) { relayPool.eoseSignals.first { it == inSubId } } }
            launch { withTimeoutOrNull(5_000) { relayPool.eoseSignals.first { it == outSubId } } }
        }
        relayPool.closeOnAllRelays(inSubId)
        relayPool.closeOnAllRelays(outSubId)
    }

    /**
     * Extract the counterparty pubkey from a transaction.
     * Uses persisted zap receipts (kind 9735) from ObjectBox — survives app restarts.
     * Falls back to ZapSender in-memory map and description parsing.
     */
    private fun extractCounterpartyPubkey(
        tx: WalletTransaction,
        zapMaps: EventRepository.ZapCounterpartyMaps
    ): String? {
        if (tx.type == "outgoing") {
            zapMaps.recipients[tx.paymentHash]?.let { return it }
            ZapSender.getZapRecipient(tx.paymentHash)?.let { return it }
        } else {
            zapMaps.senders[tx.paymentHash]?.let { return it }
        }

        // Fuzzy match by amount + timestamp (handles Spark wrapped invoices)
        val bucket = tx.createdAt / 60
        for (off in -5L..5L) {
            val key = "${tx.amountMsats}:${bucket + off}"
            zapMaps.byAmountTime[key]?.let { (sender, recipient) ->
                if (tx.type == "outgoing" && recipient != null) return recipient
                if (tx.type == "incoming" && sender != null) return sender
            }
        }

        // Fallback: try parsing description as kind 9734 zap request
        val desc = tx.description ?: return null
        return try {
            val event = NostrEvent.fromJson(desc)
            if (event.kind != 9734) return null
            if (tx.type == "outgoing") {
                event.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1)
            } else {
                event.pubkey
            }
        } catch (_: Exception) {
            null
        }
    }

    fun getProfileData(pubkey: String) = eventRepo.getProfileData(pubkey)

    // --- Sync polling for receive ---

    private fun startSyncPolling() {
        syncPollJob?.cancel()
        if (_walletMode.value != WalletMode.SPARK) return
        syncPollJob = viewModelScope.launch {
            while (_currentPage.value is WalletPage.ReceiveInvoice) {
                sparkRepo.syncWallet()
                delay(3_000)
            }
        }
    }

    private fun stopSyncPolling() {
        syncPollJob?.cancel()
        syncPollJob = null
    }

    // --- Relay Backup / Restore ---

    private fun buildSigner(): NostrSigner? {
        return when (keyRepo.getSigningMode()) {
            SigningMode.LOCAL -> {
                val keypair = keyRepo.getKeypair() ?: return null
                LocalSigner(keypair.privkey, keypair.pubkey)
            }
            SigningMode.REMOTE -> {
                val pubkey = keyRepo.getPubkeyHex() ?: return null
                val pkg = keyRepo.getSignerPackage() ?: return null
                val cr = contentResolver ?: return null
                RemoteSigner(pubkey, cr, pkg)
            }
            SigningMode.READ_ONLY -> null
        }
    }

    fun backupToRelay() {
        val mnemonic = sparkRepo.getMnemonic() ?: return
        val signer = buildSigner() ?: run {
            _backupStatus.value = BackupStatus.Error("No signing key available")
            return
        }

        _backupStatus.value = BackupStatus.InProgress
        viewModelScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                relayPool.ensureWriteRelaysConnected()
                val tConn = System.currentTimeMillis()
                Log.d("WalletBackup", "backup: ensureWriteRelaysConnected took ${tConn - t0}ms")
                val event = withContext(Dispatchers.Default) {
                    Nip78.createBackupEvent(signer, mnemonic)
                }
                val tEncrypt = System.currentTimeMillis()
                Log.d("WalletBackup", "backup: createBackupEvent (encrypt+sign) took ${tEncrypt - tConn}ms")
                val msg = ClientMessage.event(event)
                val sent = relayPool.sendToWriteRelays(msg)
                Log.d("WalletBackup", "backup: sendToWriteRelays sent=$sent +${System.currentTimeMillis() - tEncrypt}ms (total ${System.currentTimeMillis() - t0}ms)")
                if (sent > 0) {
                    _backupStatus.value = BackupStatus.Success
                    _backupMissing.value = false
                    // Allow relays time to index the event, then refresh statuses
                    delay(3_000)
                    checkRelayBackupStatuses()
                } else {
                    _backupStatus.value = BackupStatus.Error("No relays accepted the backup")
                }
            } catch (e: Exception) {
                _backupStatus.value = BackupStatus.Error(e.message ?: "Backup failed")
            }
        }
    }

    fun resetBackupStatus() {
        _backupStatus.value = BackupStatus.None
    }

    fun searchRelayBackup() {
        val signer = buildSigner() ?: run {
            _restoreFromRelayStatus.value = RestoreFromRelayStatus.Error("No signing key available")
            return
        }

        // Cancel any search still in flight — otherwise two overlapping
        // searches both write to _restoreFromRelayStatus and whichever
        // happens to finish last wins, even if it's the stale one.
        searchRelayBackupJob?.cancel()
        _restoreFromRelayStatus.value = RestoreFromRelayStatus.Searching
        searchRelayBackupJob = viewModelScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                relayPool.ensureWriteRelaysConnected()
                val tConn = System.currentTimeMillis()
                Log.d("WalletBackup", "search: ensureWriteRelaysConnected took ${tConn - t0}ms")
                val pubkey = signer.pubkeyHex
                val ts = System.currentTimeMillis()
                val subId = "wallet-backup-$ts"
                val filter = Nip78.backupFilter(pubkey)
                // Collect events until enough relays EOSE
                val seenEventIds = mutableSetOf<String>()
                val events = mutableListOf<NostrEvent>()
                var eoseCount = 0
                var foundSparkBackup = false
                Log.d("WalletBackup", "search: connected=${relayPool.connectedCount.value} read=${relayPool.getReadRelayUrls().size} all=${relayPool.getRelayUrls().size}")
                val collectJob = launch {
                    relayPool.relayEvents.collect { relayEvent: RelayEvent ->
                        if (relayEvent.subscriptionId == subId && seenEventIds.add(relayEvent.event.id)) {
                            val dTag = Nip78.extractDTag(relayEvent.event)
                            if (dTag != null && dTag.startsWith("spark-wallet-backup")) {
                                foundSparkBackup = true
                                Log.d("WalletBackup", "search: spark backup d=$dTag from=${relayEvent.relayUrl} +${System.currentTimeMillis() - tConn}ms")
                            }
                            events.add(relayEvent.event)
                        }
                    }
                }
                val eoseJob = launch {
                    relayPool.eoseSignals.collect { id ->
                        if (id == subId) {
                            eoseCount++
                            Log.d("WalletBackup", "search: EOSE $eoseCount +${System.currentTimeMillis() - tConn}ms")
                        }
                    }
                }
                val tEose: Long
                try {
                    yield() // ensure collectors are subscribed before sending REQ
                    val allCount = relayPool.getRelayUrls().size
                    val minEose = (allCount * 2 + 2) / 3 // 2/3 majority
                    relayPool.sendToAll(ClientMessage.req(subId, filter))
                    Log.d("WalletBackup", "search: REQ sent to $allCount relays (need $minEose EOSE) +${System.currentTimeMillis() - tConn}ms")

                    // Wait for 2/3 of relays, or early-exit if backup found + majority
                    withTimeoutOrNull(10_000) {
                        while (eoseCount < allCount) {
                            delay(200)
                            if (eoseCount >= minEose && (foundSparkBackup || eoseCount >= allCount - 2)) break
                        }
                    }
                    tEose = System.currentTimeMillis()
                    Log.d("WalletBackup", "search: EOSE wait done $eoseCount/$allCount events=${events.size} (deduped) took ${tEose - tConn}ms (total ${tEose - t0}ms)")
                } finally {
                    // Always clean up, even if this coroutine is cancelled (a
                    // newer search superseding it) or an exception is thrown —
                    // otherwise the collectors leak for the rest of the app's
                    // lifetime and the subscription is never closed.
                    collectJob.cancel()
                    eoseJob.cancel()
                    relayPool.closeOnAllRelays(subId)
                }

                // Filter to spark-wallet-backup events only, group by d-tag (keep newest per wallet)
                val sparkEvents = events.filter { event ->
                    val dTag = Nip78.extractDTag(event)
                    dTag != null && dTag.startsWith("spark-wallet-backup") && !Nip78.isDeletedBackup(event)
                }
                Log.d("WalletBackup", "search: ${sparkEvents.size} valid spark events out of ${events.size} total")

                // Group by d-tag and keep the newest event per wallet
                val newestPerWallet = sparkEvents
                    .groupBy { Nip78.extractDTag(it) }
                    .mapValues { (_, evts) -> evts.maxByOrNull { it.created_at }!! }
                    .values.sortedByDescending { it.created_at }

                if (newestPerWallet.isEmpty()) {
                    Log.d("WalletBackup", "search: no valid spark backup (total ${System.currentTimeMillis() - t0}ms)")
                    _restoreFromRelayStatus.value = RestoreFromRelayStatus.NotFound
                    return@launch
                }

                // Decrypt all unique wallet backups
                val tDecrypt = System.currentTimeMillis()
                val decrypted = withContext(Dispatchers.Default) {
                    newestPerWallet.mapNotNull { event ->
                        val mnemonic = Nip78.decryptBackup(signer, event)
                        if (mnemonic != null) {
                            BackupEntry(
                                mnemonic = mnemonic,
                                walletId = Nip78.extractWalletId(event),
                                createdAt = event.created_at
                            )
                        } else {
                            Log.d("WalletBackup", "search: decrypt FAILED for d=${Nip78.extractDTag(event)}")
                            null
                        }
                    }
                }
                Log.d("WalletBackup", "search: decrypted ${decrypted.size}/${newestPerWallet.size} in ${System.currentTimeMillis() - tDecrypt}ms")

                when {
                    decrypted.isEmpty() -> {
                        Log.d("WalletBackup", "search: all decryptions failed (total ${System.currentTimeMillis() - t0}ms)")
                        _restoreFromRelayStatus.value = RestoreFromRelayStatus.NotFound
                    }
                    decrypted.size == 1 -> {
                        val entry = decrypted.first()
                        Log.d("WalletBackup", "search: single wallet found, ${entry.mnemonic.split(" ").size} words (total ${System.currentTimeMillis() - t0}ms)")
                        _restoreFromRelayStatus.value = RestoreFromRelayStatus.Found(
                            mnemonic = entry.mnemonic,
                            walletId = entry.walletId,
                            createdAt = entry.createdAt
                        )
                    }
                    else -> {
                        Log.d("WalletBackup", "search: ${decrypted.size} wallets found (total ${System.currentTimeMillis() - t0}ms)")
                        _restoreFromRelayStatus.value = RestoreFromRelayStatus.MultipleFound(decrypted)
                    }
                }
            } catch (e: CancellationException) {
                // Superseded by a newer search — leave its status untouched
                // instead of stomping it with an Error.
                throw e
            } catch (e: Exception) {
                Log.e("WalletBackup", "search: error", e)
                _restoreFromRelayStatus.value = RestoreFromRelayStatus.Error(e.message ?: "Search failed")
            }
        }
    }

    fun restoreFromRelayBackup() {
        val status = _restoreFromRelayStatus.value
        Log.d("WalletBackup", "restoreFromRelayBackup: status=${status::class.simpleName}")
        if (status !is RestoreFromRelayStatus.Found) return
        Log.d("WalletBackup", "restoreFromRelayBackup: restoring wallet ${status.walletId}, ${status.mnemonic.split(" ").size} words")
        if (!restoreSparkWallet(status.mnemonic)) return // stay on the page, which shows why
        _restoreFromRelayStatus.value = RestoreFromRelayStatus.Idle
        navigateHome()
    }

    fun selectBackupToRestore(entry: BackupEntry) {
        _restoreFromRelayStatus.value = RestoreFromRelayStatus.Found(
            mnemonic = entry.mnemonic,
            walletId = entry.walletId,
            createdAt = entry.createdAt
        )
    }

    fun resetRestoreFromRelayStatus() {
        _restoreFromRelayStatus.value = RestoreFromRelayStatus.Idle
    }

    // --- Relay Backup Status & Delete ---

    fun checkRelayBackupStatuses() {
        val mnemonic = sparkRepo.getMnemonic() ?: return
        val pubkey = keyRepo.getPubkeyHex() ?: return

        // Cancel any check still in flight — otherwise two overlapping checks
        // both write to _relayBackupStatuses and whichever happens to finish
        // last wins, even if it's the stale one.
        relayBackupStatusJob?.cancel()
        _relayBackupCheckLoading.value = true
        relayBackupStatusJob = viewModelScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                relayPool.ensureWriteRelaysConnected()
                val tConn = System.currentTimeMillis()
                Log.d("WalletBackup", "statusCheck: ensureWriteRelaysConnected took ${tConn - t0}ms")
                val relayUrls = relayPool.getRelayUrls()
                val filter = Nip78.backupFilterForDTag(pubkey, mnemonic)
                val ts = System.currentTimeMillis()
                // "relay-backup" prefix matches SubscriptionTracker's priority
                // list so repeated checks are never silently dropped by the
                // per-relay subscription soft cap.
                val subId = "relay-backup-status-$ts"

                // Track which relays returned a valid backup
                val relaysWithBackup = mutableSetOf<String>()
                // Track EOSE count to know when all relays have responded
                var eoseCount = 0
                val relayCount = relayUrls.size
                val minEose = (relayCount * 2 + 2) / 3 // 2/3 majority

                val collectJob = launch {
                    relayPool.relayEvents.collect { relayEvent: RelayEvent ->
                        if (relayEvent.subscriptionId == subId && !Nip78.isDeletedBackup(relayEvent.event)) {
                            Log.d("WalletBackup", "statusCheck: backup found on ${relayEvent.relayUrl} +${System.currentTimeMillis() - tConn}ms")
                            relaysWithBackup.add(relayEvent.relayUrl)
                        }
                    }
                }

                val eoseJob = launch {
                    relayPool.eoseSignals.collect { id ->
                        if (id == subId) {
                            eoseCount++
                            Log.d("WalletBackup", "statusCheck: EOSE $eoseCount/$relayCount +${System.currentTimeMillis() - tConn}ms")
                        }
                    }
                }
                try {
                    yield() // ensure both collectors are subscribed before sending REQ

                    relayPool.sendToAll(ClientMessage.req(subId, filter))
                    Log.d("WalletBackup", "statusCheck: REQ sent to $relayCount relays (need $minEose EOSE)")

                    // Wait until 2/3 of relays respond or timeout
                    withTimeoutOrNull(8_000) {
                        while (eoseCount < relayCount) {
                            delay(200)
                            if (eoseCount >= minEose) break
                        }
                    }
                    Log.d("WalletBackup", "statusCheck: done EOSE=$eoseCount/$relayCount backupOn=${relaysWithBackup.size} relays (total ${System.currentTimeMillis() - t0}ms)")
                } finally {
                    // Always clean up, even if this coroutine is cancelled (a
                    // newer check superseding it) or an exception is thrown.
                    collectJob.cancel()
                    eoseJob.cancel()
                    relayPool.closeOnAllRelays(subId)
                }

                val statuses = relayUrls.map { url ->
                    RelayBackupInfo(relayUrl = url, hasBackup = url in relaysWithBackup)
                }
                _relayBackupStatuses.value = statuses
                // Only flag backup as missing if a majority of relays responded
                val minResponses = (relayCount + 1) / 2 // at least half
                _backupMissing.value = eoseCount >= minResponses && statuses.none { it.hasBackup }
            } catch (e: CancellationException) {
                // Superseded by a newer check — don't run the error path or
                // clear the loading flag below (that check owns it now).
                throw e
            } catch (_: Exception) {
                // Keep existing statuses on error
            } finally {
                // Only clear loading if we're still the active check. A newer
                // check may have cancelled this one and already set loading=true
                // for itself; clearing it here would leave that check's UI stuck
                // in a non-loading state.
                if (relayBackupStatusJob == coroutineContext[Job]) {
                    _relayBackupCheckLoading.value = false
                }
            }
        }
    }

    fun deleteRelayBackup() {
        val signer = buildSigner() ?: run {
            _deleteBackupStatus.value = DeleteBackupStatus.Error("No signing key available")
            return
        }

        _deleteBackupStatus.value = DeleteBackupStatus.InProgress
        viewModelScope.launch {
            try {
                val deleted = deleteWalletBackups(relayPool, signer)

                if (deleted.backups == 0) {
                    _deleteBackupStatus.value = DeleteBackupStatus.Success
                    _relayBackupStatuses.value = emptyList()
                    return@launch
                }

                if (deleted.sent > 0) {
                    _deleteBackupStatus.value = DeleteBackupStatus.Success
                    // Allow relays time to index tombstones, then refresh statuses
                    delay(3_000)
                    checkRelayBackupStatuses()
                } else {
                    _deleteBackupStatus.value = DeleteBackupStatus.Error("No relays accepted the delete")
                }
            } catch (e: Exception) {
                _deleteBackupStatus.value = DeleteBackupStatus.Error(e.message ?: "Delete failed")
            }
        }
    }

    fun resetDeleteBackupStatus() {
        _deleteBackupStatus.value = DeleteBackupStatus.Idle
    }
}

/**
 * The confirm page for paying [amountSats] to a lightning address. It only opens for an
 * invoice for exactly that amount.
 */
internal suspend fun lightningAddressConfirmPage(
    address: String,
    amountSats: Long,
    httpClient: OkHttpClient
): Result<WalletPage.SendConfirm> {
    fun problem(message: String) = Result.failure<WalletPage.SendConfirm>(Exception(message))

    val amountMsats = InvoiceAmountCheck.askedMsats(amountSats)
        ?: return problem("Amount out of range: 1-${Bolt11.MAX_SATS} sats")
    val payInfo = Nip57.resolveLud16(address, httpClient)
        ?: return problem("Could not resolve lightning address")
    if (amountMsats < payInfo.minSendable || amountMsats > payInfo.maxSendable) {
        return problem("Amount out of range: ${payInfo.minSendable / 1000}-${payInfo.maxSendable / 1000} sats")
    }
    val invoice = Nip57.fetchSimpleInvoice(payInfo.callback, amountMsats, httpClient).getOrElse {
        return if (it is InvoiceMismatchException) Result.failure(it) else problem("Failed to fetch invoice")
    }
    val decoded = Bolt11.decode(invoice)
    return Result.success(WalletPage.SendConfirm(
        invoice = invoice,
        amountSats = amountSats,
        paymentHash = decoded?.paymentHash,
        description = decoded?.description ?: address
    ))
}

/**
 * The confirm page for an offer's invoice, which always shows the invoice's own amount.
 * [typedSats] is null when the member typed no amount. For a variable offer it is only a
 * guide, because the service sets the price: the page says so when the invoice differs.
 * Throws [InvoiceMismatchException] when the invoice isn't for the amount typed for any
 * other offer, or its amount can't be read.
 */
internal fun offerConfirmPage(
    noffer: NofferData,
    typedSats: Long?,
    invoice: String,
    payeeName: String?
): WalletPage.SendConfirm {
    val isGuide = noffer.pricing == NofferPricing.VARIABLE
    val checked = checkedOfferInvoice(invoice, typedSats.takeUnless { isGuide })
    val amountNote = typedSats
        ?.takeIf { isGuide && InvoiceAmountCheck.askedMsats(it) != checked.msats }
        ?.let { "You entered ${java.text.DecimalFormat("#,##0").format(it)} sats, but the invoice is for ${formatMsatsAsSats(checked.msats)} sats." }
    val decoded = Bolt11.decode(invoice)
    // Map the payment hash to the offer's service pubkey so the
    // transaction history resolves the payee's profile, same as zaps.
    decoded?.paymentHash?.let { ZapSender.persistRecipient(it, noffer.pubkey) }
    return WalletPage.SendConfirm(
        invoice = invoice,
        // The page shows whole sats: round up, so it never shows less than will be paid.
        amountSats = (checked.msats + 999) / 1000,
        paymentHash = decoded?.paymentHash,
        description = decoded?.description?.takeIf { it.isNotBlank() }
            ?: payeeName?.let { "CLINK offer to $it" }
            ?: "CLINK offer",
        amountNote = amountNote
    )
}
