package cooking.zap.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.Blossom
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.toHex
import cooking.zap.app.repo.BlossomRepository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.OwnLists
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class BlossomServersViewModel(app: Application) : AndroidViewModel(app) {
    private val keyRepo = KeyRepository(app)
    val blossomRepo = BlossomRepository(app, keyRepo.getPubkeyHex())
    var ownLists: OwnLists? = null

    val servers: StateFlow<List<String>> = blossomRepo.servers

    private val _newServerUrl = MutableStateFlow("")
    val newServerUrl: StateFlow<String> = _newServerUrl

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _published = MutableStateFlow(false)
    val published: StateFlow<Boolean> = _published

    /** Re-point prefs at the current user's file so flows pick up their server data. */
    fun reload() {
        blossomRepo.reload(keyRepo.getPubkeyHex())
    }

    fun refreshServers() {
        blossomRepo.refreshFromPrefs()
    }

    fun updateNewServerUrl(url: String) {
        _newServerUrl.value = url
    }

    /**
     * Change the list once it's known to be the member's own newest one, like
     * [RelayViewModel.change]. When that can't be checked now, nothing changes.
     */
    private fun change(change: (List<String>) -> List<String>?) {
        val lists = ownLists
        val pubkey = keyRepo.getPubkeyHex()
        // An account that can't sign keeps its changes on this phone.
        val check = lists != null && pubkey != null && !keyRepo.isReadOnly()
        viewModelScope.launch {
            if (check) {
                if (!lists!!.learn(pubkey!!, Blossom.KIND_SERVER_LIST)) return@launch
                blossomRepo.refreshFromPrefs()
            }
            change(servers.value)?.let { blossomRepo.saveBlossomServers(it) }
        }
    }

    fun addServer() {
        val raw = _newServerUrl.value.trim().trimEnd('/')
        if (raw.isBlank()) return
        if (raw.startsWith("http://")) {
            _error.value = "Only HTTPS servers are supported"
            return
        }
        val url = if (raw.startsWith("https://")) raw else "https://$raw"
        change { current ->
            if (url in current) {
                _error.value = "Server already added"
                return@change null
            }
            if (_newServerUrl.value.trim().trimEnd('/') == raw) _newServerUrl.value = ""
            _error.value = null
            current + url
        }
    }

    fun removeServer(url: String) = change { it - url }

    fun moveServer(from: Int, to: Int) {
        val item = servers.value.getOrNull(from) ?: return
        if (to !in servers.value.indices) return
        change { current ->
            if (item !in current) null
            else (current - item).toMutableList().apply { add(to.coerceAtMost(size), item) }
        }
    }

    fun publishServerList(signer: NostrSigner? = null) {
        val s = signer ?: keyRepo.getKeypair()?.let { LocalSigner(it.privkey, it.pubkey) } ?: return
        val lists = ownLists ?: return
        _published.value = false
        viewModelScope.launch {
            val result = lists.edit(s, Blossom.KIND_SERVER_LIST) {
                blossomRepo.refreshFromPrefs()
                OwnLists.Draft(Blossom.buildServerListTags(servers.value))
            }
            blossomRepo.refreshFromPrefs()
            when (result) {
                OwnLists.Result.DONE -> {
                    _published.value = true
                    _error.value = null
                }
                OwnLists.Result.STOPPED -> _error.value = "Failed to sign event"
                else -> Unit // OwnLists.messages says why
            }
        }
    }
}
