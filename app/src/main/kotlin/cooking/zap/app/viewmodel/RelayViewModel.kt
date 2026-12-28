package cooking.zap.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.Nip65
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.RelaySetType
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.OwnLists.Draft
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class RelayViewModel(app: Application) : AndroidViewModel(app) {
    private val keyRepo = KeyRepository(app)
    var relayPool: RelayPool? = null
    var ownLists: OwnLists? = null

    private val _selectedTab = MutableStateFlow(RelaySetType.GENERAL)
    val selectedTab: StateFlow<RelaySetType> = _selectedTab

    val relays: StateFlow<List<RelayConfig>> = keyRepo.relaysFlow
    val dmRelays: StateFlow<List<String>> = keyRepo.dmRelaysFlow
    val searchRelays: StateFlow<List<String>> = keyRepo.searchRelaysFlow
    val blockedRelays: StateFlow<List<String>> = keyRepo.blockedRelaysFlow

    /** Re-point prefs at the current user's file so flows pick up their relay data. */
    fun reload() {
        keyRepo.reloadPrefs(keyRepo.getPubkeyHex())
    }

    private val _newRelayUrl = MutableStateFlow("")
    val newRelayUrl: StateFlow<String> = _newRelayUrl

    fun selectTab(tab: RelaySetType) {
        _selectedTab.value = tab
        _newRelayUrl.value = ""
    }

    fun updateNewRelayUrl(value: String) {
        _newRelayUrl.value = value
    }

    /**
     * Change the list on [tab], once it's known to be the member's own newest one: what is here
     * from an earlier version may not be theirs. When that can't be checked now, nothing changes,
     * and [OwnLists.messages] says so.
     */
    private fun change(tab: RelaySetType, change: () -> Unit) {
        val lists = ownLists
        val pubkey = keyRepo.getPubkeyHex()
        // An account that can't sign keeps its changes on this phone.
        if (lists == null || pubkey == null || keyRepo.isReadOnly()) return change()
        viewModelScope.launch {
            if (!lists.learn(pubkey, tab.eventKind)) return@launch
            reload()
            change()
        }
    }

    fun addRelay() {
        val url = _newRelayUrl.value.trim().trimEnd('/')
        if (url.isBlank()) return
        if (!RelayConfig.isValidUrl(url)) return
        val tab = _selectedTab.value
        change(tab) {
            when (tab) {
                RelaySetType.GENERAL -> {
                    if (relays.value.any { it.url == url }) return@change
                    keyRepo.saveRelays(relays.value + RelayConfig(url))
                }
                RelaySetType.DM -> {
                    if (url in dmRelays.value) return@change
                    keyRepo.saveDmRelays(dmRelays.value + url)
                }
                RelaySetType.SEARCH -> {
                    if (url in searchRelays.value) return@change
                    keyRepo.saveSearchRelays(searchRelays.value + url)
                }
                RelaySetType.BLOCKED -> {
                    if (url in blockedRelays.value) return@change
                    saveBlocked(blockedRelays.value + url)
                }
            }
            // Unless they typed something else while the list was checked.
            if (_newRelayUrl.value.trim().trimEnd('/') == url) _newRelayUrl.value = ""
        }
    }

    private fun saveBlocked(urls: List<String>) {
        keyRepo.saveBlockedRelays(urls)
        relayPool?.updateBlockedUrls(urls)
    }

    fun removeRelay(url: String) {
        val tab = _selectedTab.value
        change(tab) {
            when (tab) {
                RelaySetType.GENERAL -> keyRepo.saveRelays(relays.value.filter { it.url != url })
                RelaySetType.DM -> keyRepo.saveDmRelays(dmRelays.value.filter { it != url })
                RelaySetType.SEARCH -> keyRepo.saveSearchRelays(searchRelays.value.filter { it != url })
                RelaySetType.BLOCKED -> saveBlocked(blockedRelays.value.filter { it != url })
            }
        }
    }

    /** Sets the opposite of what the member sees, also when checking the list changes it first. */
    private fun toggle(url: String, shown: (RelayConfig) -> Boolean, set: (RelayConfig, Boolean) -> RelayConfig) {
        val value = !shown(relays.value.firstOrNull { it.url == url } ?: return)
        change(RelaySetType.GENERAL) {
            keyRepo.saveRelays(relays.value.map { if (it.url == url) set(it, value) else it })
        }
    }

    fun toggleRead(url: String) = toggle(url, { it.read }) { relay, on -> relay.copy(read = on) }

    fun toggleWrite(url: String) = toggle(url, { it.write }) { relay, on -> relay.copy(write = on) }

    fun toggleAuth(url: String) = toggle(url, { it.auth }) { relay, on -> relay.copy(auth = on) }

    /**
     * Publish the list on the open tab, as the screen shows it.
     * @param onResult whether it was sent. Not called when [OwnLists.messages] says why it wasn't.
     */
    fun publishRelayList(signer: NostrSigner? = null, onResult: (Boolean) -> Unit) {
        val s = signer ?: keyRepo.getKeypair()?.let { LocalSigner(it.privkey, it.pubkey) }
        val lists = ownLists
        if (s == null || lists == null) return onResult(false)
        val tab = _selectedTab.value
        viewModelScope.launch {
            val result = lists.edit(s, tab.eventKind, alsoTo = RelayConfig.DEFAULT_INDEXER_RELAYS) {
                reload()
                Draft(
                    when (tab) {
                        RelaySetType.GENERAL -> Nip65.buildRelayTags(relays.value)
                        RelaySetType.DM -> Nip51.buildRelaySetTags(dmRelays.value)
                        RelaySetType.SEARCH -> Nip51.buildRelaySetTags(searchRelays.value)
                        RelaySetType.BLOCKED -> Nip51.buildRelaySetTags(blockedRelays.value)
                    }
                )
            }
            reload()
            when (result) {
                OwnLists.Result.DONE -> onResult(true)
                OwnLists.Result.STOPPED -> onResult(false)
                else -> Unit
            }
        }
    }
}
