package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.Nip65
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.hexToByteArray
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.viewmodel.FeedChoiceStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

enum class SigningMode { LOCAL, REMOTE, READ_ONLY }

@Serializable
data class AccountInfo(
    val pubkeyHex: String,
    val signingMode: SigningMode,
    val displayName: String? = null,
    val picture: String? = null
)

/** Where leaving an unfinished sign-up left the phone. See [KeyRepository.leaveSignUp]. */
enum class SignUpExit {
    /** Another account on the phone is active again. */
    OTHER_ACCOUNT,

    /** The new key was the only account and is gone; nobody is signed in. */
    SIGNED_OUT,

    /** The account is the only one and its key was kept, so it is still the active account. */
    KEPT
}

/**
 * Every account's private key lives in [encPrefs]. Nothing here clears that store as a whole:
 * a key is only ever removed by account, in [removeAccount].
 */
class KeyRepository internal constructor(
    private val encPrefs: SharedPreferences,
    /** Names of the settings files on this phone, or null when they can't be listed. */
    private val savedFiles: () -> List<String>? = { emptyList() },
    /** Different each time the app starts. */
    private val appRun: String = APP_RUN,
    private val now: () -> Long = System::currentTimeMillis,
    private val openPrefs: (String) -> SharedPreferences
) {
    constructor(context: Context) : this(
        openKeyStore(context),
        { java.io.File(context.applicationInfo.dataDir, "shared_prefs").list()?.toList() },
        openPrefs = { name -> context.getSharedPreferences(name, Context.MODE_PRIVATE) }
    )

    /** Whose settings [prefs] has. */
    private var prefsOwner: String? = getPubkeyHex()
    private var prefs: SharedPreferences = openPrefs(prefsName(prefsOwner))

    /** Removed with the account, so an account added again starts as a new sign-in. */
    private val feedChoice = FeedChoiceStore(openPrefs(FeedChoiceStore.PREFS_NAME))

    private val json = Json { ignoreUnknownKeys = true }

    // Observable flows so UI (RelayViewModel) sees updates immediately.
    // SharedPreferences instances are cached per file name within the same process,
    // so the listener fires for writes from ANY KeyRepository instance (e.g. EventRouter's).
    private val _relays = MutableStateFlow(loadRelays())
    val relaysFlow: StateFlow<List<RelayConfig>> = _relays

    private val _dmRelays = MutableStateFlow(loadDmRelays())
    val dmRelaysFlow: StateFlow<List<String>> = _dmRelays

    private val _searchRelays = MutableStateFlow(loadSearchRelays())
    val searchRelaysFlow: StateFlow<List<String>> = _searchRelays

    private val _blockedRelays = MutableStateFlow(loadBlockedRelays())
    val blockedRelaysFlow: StateFlow<List<String>> = _blockedRelays

    // Strong reference to prevent GC — listener syncs flows when prefs change from any instance
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "relays" -> _relays.value = loadRelays()
            "dm_relays" -> _dmRelays.value = loadDmRelays()
            "search_relays" -> _searchRelays.value = loadSearchRelays()
            "blocked_relays" -> _blockedRelays.value = loadBlockedRelays()
        }
    }

    // --- Multi-account registry ---

    private val _accounts = MutableStateFlow(loadAccountList())
    val accountsFlow: StateFlow<List<AccountInfo>> = _accounts

    init {
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        migrateToMultiAccount()
    }

    /**
     * One-time migration: if legacy keys exist but no account registry,
     * wrap the current single account into the new format.
     */
    private fun migrateToMultiAccount() {
        if (encPrefs.contains("accounts")) return
        val pubkey = encPrefs.getString("pubkey", null) ?: return
        val mode = getSigningMode()
        val privkey = encPrefs.getString("privkey", null)

        if (privkey != null) {
            encPrefs.edit().putString("privkey_$pubkey", privkey).apply()
        }

        val account = AccountInfo(pubkey, mode)
        encPrefs.edit()
            .putString("accounts", json.encodeToString(listOf(account)))
            .putString("active_pubkey", pubkey)
            .apply()
        _accounts.value = listOf(account)
    }

    fun getAccountList(): List<AccountInfo> = _accounts.value

    /**
     * Every other account that was ever used on this phone: the ones that are signed in, and the
     * ones that left settings behind when they were removed. Null when that can't be told.
     */
    fun otherAccountsUsed(pubkeyHex: String): Set<String>? {
        val left = savedFiles()?.mapNotNull { ACCOUNT_FILE.matchEntire(it)?.groupValues?.get(1) } ?: return null
        return (loadAccountList().map { it.pubkeyHex } + left).toSet() - pubkeyHex
    }

    /** Whether what was saved for [pubkeyHex] before 1.10.2 has to be confirmed by their relays. */
    fun mayBeAnothers(pubkeyHex: String): Boolean = otherAccountsUsed(pubkeyHex)?.isNotEmpty() ?: true

    fun setAsideFile(pubkeyHex: String?): SharedPreferences = openPrefs(SetAsideFile.name(pubkeyHex))

    /** Whether [pubkeyHex] is signed in on this phone, open or not. Read afresh: another instance may have logged it out. */
    fun hasAccount(pubkeyHex: String): Boolean = loadAccountList().any { it.pubkeyHex == pubkeyHex }

    fun getAccountCount(): Int = _accounts.value.size

    fun getActivePubkey(): String? = encPrefs.getString("active_pubkey", null)

    private fun addAccount(pubkeyHex: String, signingMode: SigningMode, privkeyHex: String? = null, signerPackage: String? = null) {
        val accounts = loadAccountList().toMutableList()
        // Remove existing entry for this pubkey (re-login scenario)
        accounts.removeAll { it.pubkeyHex == pubkeyHex }
        accounts.add(AccountInfo(pubkeyHex, signingMode))

        val editor = encPrefs.edit()
            .putString("accounts", json.encodeToString(accounts))
            .putString("active_pubkey", pubkeyHex)

        if (privkeyHex != null) {
            editor.putString("privkey_$pubkeyHex", privkeyHex)
        } else {
            editor.remove("privkey_$pubkeyHex")
        }
        if (signerPackage != null) {
            editor.putString("signer_package_$pubkeyHex", signerPackage)
        } else {
            editor.remove("signer_package_$pubkeyHex")
        }
        // Signing in with this key means it is no longer just the one a sign-up generated.
        // saveGeneratedKeypair records it again afterwards.
        if (encPrefs.getString(SIGN_UP_PUBKEY, null) == pubkeyHex) editor.forgetSignUp()
        editor.apply()
        _accounts.value = accounts
    }

    fun switchToAccount(pubkeyHex: String) {
        val accounts = loadAccountList()
        val account = accounts.find { it.pubkeyHex == pubkeyHex } ?: return

        // Sync legacy keys from indexed storage
        val editor = encPrefs.edit()
            .putString("pubkey", pubkeyHex)
            .putString("active_pubkey", pubkeyHex)
            .putString("signing_mode", account.signingMode.name)
            // Moving between accounts ends any sign-up, so a later Back can't remove its key.
            .forgetSignUp()

        when (account.signingMode) {
            SigningMode.LOCAL -> {
                val privkey = encPrefs.getString("privkey_$pubkeyHex", null)
                editor.putString("privkey", privkey)
                editor.remove("signer_package")
            }
            SigningMode.REMOTE -> {
                val signerPkg = encPrefs.getString("signer_package_$pubkeyHex", null)
                editor.remove("privkey")
                editor.putString("signer_package", signerPkg)
            }
            SigningMode.READ_ONLY -> {
                editor.remove("privkey")
                editor.remove("signer_package")
            }
        }
        editor.apply()
    }

    fun removeAccount(pubkeyHex: String) {
        val accounts = loadAccountList().toMutableList()
        accounts.removeAll { it.pubkeyHex == pubkeyHex }

        val editor = encPrefs.edit()
            .putString("accounts", json.encodeToString(accounts))

        editor.remove("privkey_$pubkeyHex")
        editor.remove("signer_package_$pubkeyHex")
        if (encPrefs.getString(SIGN_UP_PUBKEY, null) == pubkeyHex) editor.forgetSignUp()

        // If removing the active account, clear legacy keys
        if (getPubkeyHex() == pubkeyHex) {
            editor.remove("pubkey")
                .remove("privkey")
                .remove("signing_mode")
                .remove("active_pubkey")
        }
        editor.apply()
        _accounts.value = accounts
        feedChoice.forget(pubkeyHex)
        MuteRepository.forget(pubkeyHex, openPrefs)
    }

    /**
     * Log out the active account and return the account to switch to, or null if none is left.
     * With no active account there is nothing to remove, and no key is touched.
     */
    fun removeActiveAccount(): AccountInfo? {
        getPubkeyHex()?.let { removeAccount(it) }
        refreshAccounts()
        return _accounts.value.firstOrNull()
    }

    // --- Unfinished sign-up ---

    /**
     * Save a key this device just generated for a new account. Records, next to the key, that it
     * came from a sign-up and which account was active before. [leaveSignUp] relies on that
     * record, so it holds after the app is killed. The key is written first: without the record
     * it is simply kept.
     */
    fun saveGeneratedKeypair(keypair: Keys.Keypair) {
        val previous = getPubkeyHex()
        saveKeypair(keypair)
        encPrefs.edit()
            .forgetSignUp()
            .putString(SIGN_UP_PUBKEY, keypair.pubkey.toHex())
            .putString(SIGN_UP_PREVIOUS, previous)
            .putString(SIGN_UP_RUN, appRun)
            .putLong(SIGN_UP_AT, now())
            .apply()
    }

    /**
     * Sign-up made the active key a moment ago, so the account surely has no profile, relay list
     * or follows yet. Not so once the app has closed, or the step was left open for long: sign-up
     * may have published them by then, or the cook may have taken the key to another app.
     */
    fun isJustMade(): Boolean {
        val active = getPubkeyHex() ?: return false
        if (encPrefs.getString(SIGN_UP_PUBKEY, null) != active || hasFinishedOnboarding(active)) return false
        return encPrefs.getString(SIGN_UP_RUN, null) == appRun && now() - encPrefs.getLong(SIGN_UP_AT, 0L) in 0..JUST_NOW_MS
    }

    /**
     * Keep the active key from now on, even if its onboarding is never finished. Called before
     * the sign-up publishes, uploads or registers anything under the key.
     */
    fun keepSignUpKey() {
        encPrefs.edit().putBoolean(SIGN_UP_KEPT, true).apply()
    }

    /**
     * Back out of the profile step. Removes the active key only if this device generated it in
     * the sign-up now being left, nothing has been published with it, and its onboarding isn't
     * finished; any other account that ends up on that step keeps its key. Then returns to the
     * account that was active before, or to a remaining one if that is no longer known.
     */
    fun leaveSignUp(): SignUpExit {
        val leaving = getPubkeyHex()
        val fromSignUp = leaving != null && encPrefs.getString(SIGN_UP_PUBKEY, null) == leaving
        val discard = fromSignUp &&
            !encPrefs.getBoolean(SIGN_UP_KEPT, false) &&
            !hasFinishedOnboarding(leaving!!)
        val previous = if (fromSignUp) encPrefs.getString(SIGN_UP_PREVIOUS, null) else null

        val others = loadAccountList().filter { it.pubkeyHex != leaving }
        val next = others.find { it.pubkeyHex == previous } ?: others.firstOrNull()

        // Switch first: if the app dies in between, the new key is still there and simply kept.
        if (next != null) switchToAccount(next.pubkeyHex)
        if (discard) removeAccount(leaving!!)
        refreshAccounts()
        return when {
            next != null -> SignUpExit.OTHER_ACCOUNT
            leaving == null || discard -> SignUpExit.SIGNED_OUT
            else -> SignUpExit.KEPT
        }
    }

    private fun SharedPreferences.Editor.forgetSignUp(): SharedPreferences.Editor =
        remove(SIGN_UP_PUBKEY).remove(SIGN_UP_PREVIOUS).remove(SIGN_UP_KEPT)
            .remove(SIGN_UP_RUN).remove(SIGN_UP_AT)

    fun updateAccountMetadata(pubkeyHex: String, displayName: String?, picture: String?) {
        val accounts = loadAccountList().toMutableList()
        val index = accounts.indexOfFirst { it.pubkeyHex == pubkeyHex }
        if (index < 0) return
        val current = accounts[index]
        if (current.displayName == displayName && current.picture == picture) return
        accounts[index] = current.copy(displayName = displayName, picture = picture)
        encPrefs.edit().putString("accounts", json.encodeToString(accounts)).apply()
        _accounts.value = accounts
    }

    /**
     * Move an account one position earlier (offset -1) or later (offset +1)
     * in the persisted account list. No-op if already at that end.
     */
    fun moveAccount(pubkeyHex: String, offset: Int) {
        val accounts = loadAccountList().toMutableList()
        val index = accounts.indexOfFirst { it.pubkeyHex == pubkeyHex }
        val target = index + offset
        if (index < 0 || target < 0 || target >= accounts.size) return
        val moved = accounts.removeAt(index)
        accounts.add(target, moved)
        encPrefs.edit().putString("accounts", json.encodeToString(accounts)).apply()
        _accounts.value = accounts
    }

    /**
     * Re-read the account list from encrypted prefs. Useful when another
     * KeyRepository instance has written to the same backing store and our
     * cached _accounts flow is stale.
     */
    fun refreshAccounts() {
        _accounts.value = loadAccountList()
    }

    private fun loadAccountList(): List<AccountInfo> {
        val str = encPrefs.getString("accounts", null) ?: return emptyList()
        return try {
            json.decodeFromString<List<AccountInfo>>(str)
        } catch (_: Exception) {
            emptyList()
        }
    }

    // --- Existing key methods (write to legacy keys + register in account list) ---

    fun saveKeypair(keypair: Keys.Keypair) {
        val pubHex = keypair.pubkey.toHex()
        val privHex = keypair.privkey.toHex()
        encPrefs.edit()
            .putString("privkey", privHex)
            .putString("pubkey", pubHex)
            .putString("signing_mode", SigningMode.LOCAL.name)
            .apply()
        addAccount(pubHex, SigningMode.LOCAL, privkeyHex = privHex)
    }

    fun getKeypair(): Keys.Keypair? {
        val privHex = encPrefs.getString("privkey", null) ?: return null
        val pubHex = encPrefs.getString("pubkey", null) ?: return null
        return Keys.Keypair(privHex.hexToByteArray(), pubHex.hexToByteArray())
    }

    /**
     * Sign in with a signer app. If this account's private key is already on the phone, switches
     * to it with its key and returns false: a sign-in never deletes a stored key. To move to a
     * signer, the account is logged out first.
     */
    fun savePubkeyOnly(pubkeyHex: String, signerPackage: String?): Boolean {
        if (switchToStoredKey(pubkeyHex)) return false
        // A signer that doesn't name itself must not cost the account the one it already uses.
        val signer = signerPackage ?: encPrefs.getString("signer_package_$pubkeyHex", null)
        encPrefs.edit()
            .putString("pubkey", pubkeyHex)
            .putString("signing_mode", SigningMode.REMOTE.name)
            .putString("signer_package", signer)
            .remove("privkey")
            .apply()
        addAccount(pubkeyHex, SigningMode.REMOTE, signerPackage = signer)
        return true
    }

    /**
     * Sign in watch-only. If the account is already on the phone with its private key or a
     * signer, switches to it as it is and returns false.
     */
    fun savePubkeyReadOnly(pubkeyHex: String): Boolean {
        if (switchToStoredKey(pubkeyHex)) return false
        if (loadAccountList().any { it.pubkeyHex == pubkeyHex && it.signingMode == SigningMode.REMOTE }) {
            switchToAccount(pubkeyHex)
            return false
        }
        encPrefs.edit()
            .putString("pubkey", pubkeyHex)
            .putString("signing_mode", SigningMode.READ_ONLY.name)
            .remove("privkey")
            .apply()
        addAccount(pubkeyHex, SigningMode.READ_ONLY)
        return true
    }

    /** Make [pubkeyHex] active with the private key stored for it; false if there is none. */
    private fun switchToStoredKey(pubkeyHex: String): Boolean {
        val privkey = encPrefs.getString("privkey_$pubkeyHex", null)
            ?: encPrefs.getString("privkey", null).takeIf { getPubkeyHex() == pubkeyHex }
            ?: return false
        val listed = loadAccountList().any { it.pubkeyHex == pubkeyHex && it.signingMode == SigningMode.LOCAL }
        if (listed && encPrefs.contains("privkey_$pubkeyHex")) {
            switchToAccount(pubkeyHex)
        } else {
            // The key is here but the account list lost track of it: list it again.
            saveKeypair(Keys.Keypair(privkey.hexToByteArray(), pubkeyHex.hexToByteArray()))
        }
        return true
    }

    fun getSigningMode(): SigningMode {
        val mode = encPrefs.getString("signing_mode", null) ?: return SigningMode.LOCAL
        return try { SigningMode.valueOf(mode) } catch (_: Exception) { SigningMode.LOCAL }
    }

    fun isReadOnly(): Boolean = getSigningMode() == SigningMode.READ_ONLY

    fun getSignerPackage(): String? = encPrefs.getString("signer_package", null)

    fun getPubkeyHex(): String? = encPrefs.getString("pubkey", null)

    fun isLoggedIn(): Boolean = encPrefs.getString("pubkey", null) != null

    fun hasKeypair(): Boolean = encPrefs.getString("privkey", null) != null

    fun getNpub(): String? {
        val pubHex = encPrefs.getString("pubkey", null) ?: return null
        return Nip19.npubEncode(pubHex.hexToByteArray())
    }

    fun reloadPrefs(pubkeyHex: String?) {
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        prefsOwner = pubkeyHex
        prefs = openPrefs(prefsName(pubkeyHex))
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        _relays.value = loadRelays()
        _dmRelays.value = loadDmRelays()
        _searchRelays.value = loadSearchRelays()
        _blockedRelays.value = loadBlockedRelays()
        prefs.edit().remove("local_relay").apply()
    }

    /**
     * Whether each saved relay list came from a checked event, and its date. Versions before
     * this check saved the lists without a date, so only [OwnLists] may replace those.
     */
    private val relayListDates = mapOf(
        10002 to "relays", Nip51.KIND_DM_RELAYS to "dm_relays",
        Nip51.KIND_SEARCH_RELAYS to "search_relays", Nip51.KIND_BLOCKED_RELAYS to "blocked_relays",
    ).mapValues { (_, key) -> CheckedDate({ prefs }, "${key}_updated", listOf(key)) { setAsideFile(prefsOwner) } }

    fun relayListDate(kind: Int): CheckedDate = relayListDates.getValue(kind)

    /**
     * The member's saved inbox list is there and empty. That's a choice, not a missing list,
     * also when an older version saved it without a check.
     */
    fun hasEmptiedInboxes(): Boolean = prefs.getString("dm_relays", null) == "[]"

    /**
     * Save one of the member's relay lists.
     * @param event checked by the caller. @param certain see [CheckedDate.accepts].
     * @return false when it isn't used.
     */
    @Synchronized
    fun saveRelayList(event: NostrEvent, certain: Boolean = false): Boolean {
        val date = relayListDates[event.kind] ?: return false
        if (!date.accepts(event.created_at, certain)) return false
        if (event.kind == 10002) {
            // A list without relays would leave the app with none, so it's never used.
            val relays = Nip65.parseRelayList(event).ifEmpty {
                // A list saved before 1.10.2 isn't used instead of this one: the defaults are.
                val owner = prefsOwner
                if (certain && date.isOld && owner != null && mayBeAnothers(owner)) {
                    if (setRelayListAside(10002) == SetAside.FAILED) return false
                    saveRelays(RelayConfig.DEFAULTS)
                }
                if (certain) date.save(prefs.edit(), event.created_at).apply()
                return false
            }
            // Whether to log in to a relay is set here and isn't in the list.
            val before = loadRelays().associateBy { it.url }
            val kept = relays.map { relay -> before[relay.url]?.let { relay.copy(auth = it.auth) } ?: relay }
            date.save(prefs.edit(), event.created_at).putString("relays", json.encodeToString(kept)).apply()
            _relays.value = kept
            return true
        }
        val urls = Nip51.parseRelaySet(event)
        val editor = date.save(prefs.edit(), event.created_at)
        when (event.kind) {
            Nip51.KIND_DM_RELAYS -> editor.putString("dm_relays", json.encodeToString(urls))
            Nip51.KIND_SEARCH_RELAYS -> editor.putString("search_relays", json.encodeToString(urls))
            else -> editor.putString("blocked_relays", json.encodeToString(urls))
        }
        editor.apply()
        when (event.kind) {
            Nip51.KIND_DM_RELAYS -> _dmRelays.value = urls
            Nip51.KIND_SEARCH_RELAYS -> _searchRelays.value = urls
            else -> _blockedRelays.value = urls
        }
        return true
    }

    /** Stop using a relay list saved before 1.10.2, and keep it apart. */
    @Synchronized
    fun setRelayListAside(kind: Int): SetAside {
        val date = relayListDates.getValue(kind)
        val hadSome = when (kind) {
            10002 -> _relays.value.map { it.url }.toSet() != RelayConfig.DEFAULTS.map { it.url }.toSet()
            Nip51.KIND_DM_RELAYS -> _dmRelays.value.isNotEmpty()
            Nip51.KIND_SEARCH_RELAYS -> _searchRelays.value.isNotEmpty()
            else -> _blockedRelays.value.isNotEmpty()
        }
        if (!date.setAside()) return SetAside.FAILED
        when (kind) {
            10002 -> _relays.value = loadRelays()
            Nip51.KIND_DM_RELAYS -> _dmRelays.value = emptyList()
            Nip51.KIND_SEARCH_RELAYS -> _searchRelays.value = emptyList()
            else -> _blockedRelays.value = emptyList()
        }
        return if (hadSome) SetAside.KEPT else SetAside.EMPTY
    }

    fun saveRelays(relays: List<RelayConfig>) {
        relayListDate(10002).note(prefs.edit()).putString("relays", json.encodeToString(relays)).apply()
        _relays.value = relays
    }

    fun getRelays(): List<RelayConfig> = _relays.value

    private fun loadRelays(): List<RelayConfig> {
        val str = prefs.getString("relays", null) ?: return RelayConfig.DEFAULTS
        return try {
            json.decodeFromString<List<RelayConfig>>(str)
        } catch (_: Exception) {
            RelayConfig.DEFAULTS
        }
    }

    fun saveDmRelays(urls: List<String>) {
        relayListDate(Nip51.KIND_DM_RELAYS).note(prefs.edit()).putString("dm_relays", json.encodeToString(urls)).apply()
        _dmRelays.value = urls
    }

    fun getDmRelays(): List<String> = _dmRelays.value

    private fun loadDmRelays(): List<String> {
        val str = prefs.getString("dm_relays", null) ?: return emptyList()
        return try { json.decodeFromString(str) } catch (_: Exception) { emptyList() }
    }

    fun saveSearchRelays(urls: List<String>) {
        relayListDate(Nip51.KIND_SEARCH_RELAYS).note(prefs.edit()).putString("search_relays", json.encodeToString(urls)).apply()
        _searchRelays.value = urls
    }

    fun getSearchRelays(): List<String> = _searchRelays.value

    private fun loadSearchRelays(): List<String> {
        val str = prefs.getString("search_relays", null) ?: return emptyList()
        return try { json.decodeFromString(str) } catch (_: Exception) { emptyList() }
    }

    fun saveBlockedRelays(urls: List<String>) {
        relayListDate(Nip51.KIND_BLOCKED_RELAYS).note(prefs.edit()).putString("blocked_relays", json.encodeToString(urls)).apply()
        _blockedRelays.value = urls
    }

    fun getBlockedRelays(): List<String> = _blockedRelays.value

    private fun loadBlockedRelays(): List<String> {
        val str = prefs.getString("blocked_relays", null) ?: return emptyList()
        return try { json.decodeFromString(str) } catch (_: Exception) { emptyList() }
    }

    fun isOnboardingComplete(): Boolean {
        if (prefs.getBoolean("onboarding_done", false)) return true
        // Migration for existing users who had the app before onboarding was added:
        // They'll have contacts data saved from previous sessions. New key users won't.
        val pubkeyHex = getPubkeyHex() ?: return false
        if (hasStoredFollows(pubkeyHex)) {
            markOnboardingComplete()
            return true
        }
        return false
    }

    /** [isOnboardingComplete] for a named account, read from its own file and without writing. */
    private fun hasFinishedOnboarding(pubkeyHex: String): Boolean =
        openPrefs(prefsName(pubkeyHex)).getBoolean("onboarding_done", false) || hasStoredFollows(pubkeyHex)

    private fun hasStoredFollows(pubkeyHex: String): Boolean =
        openPrefs("wisp_contacts_$pubkeyHex").contains("follows")

    fun markOnboardingComplete() =
        prefs.edit().putBoolean("onboarding_done", true).apply()

    companion object {
        private const val SIGN_UP_PUBKEY = "sign_up_pubkey"
        private const val SIGN_UP_PREVIOUS = "sign_up_previous_pubkey"
        /** A file an account leaves behind. Nothing deletes these when the account is removed. */
        private val ACCOUNT_FILE = Regex("(?:wisp_prefs|group_rooms)_([0-9a-f]{64})\\.xml")
        private const val SIGN_UP_KEPT = "sign_up_key_kept"
        private const val SIGN_UP_RUN = "sign_up_app_run"
        private const val SIGN_UP_AT = "sign_up_at"

        private val APP_RUN = java.util.UUID.randomUUID().toString()

        /** Long enough to back up a key and fill in a profile. */
        private const val JUST_NOW_MS = 60 * 60 * 1000L

        private fun openKeyStore(context: Context): SharedPreferences = EncryptedSharedPreferences.create(
            context,
            "wisp_keys",
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )

        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_prefs_$pubkeyHex" else "wisp_prefs"
    }
}
