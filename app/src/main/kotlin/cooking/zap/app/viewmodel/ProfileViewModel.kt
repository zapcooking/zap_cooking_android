package cooking.zap.app.viewmodel

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.media.uploadErrorText
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Noffer
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.ProfileData
import cooking.zap.app.nostr.ProfileEdit
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.BlossomRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.nostr.toHex
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.OwnProfilePublisher
import cooking.zap.app.ui.util.GifToMp4Converter
import cooking.zap.app.ui.util.MediaCompressor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class ProfileViewModel(app: Application) : AndroidViewModel(app) {
    private val keyRepo = KeyRepository(app)
    private val blossomRepo = BlossomRepository(app, keyRepo.getPubkeyHex())

    private val _name = MutableStateFlow("")
    val name: StateFlow<String> = _name

    private val _about = MutableStateFlow("")
    val about: StateFlow<String> = _about

    private val _picture = MutableStateFlow("")
    val picture: StateFlow<String> = _picture

    private val _nip05 = MutableStateFlow("")
    val nip05: StateFlow<String> = _nip05

    private val _banner = MutableStateFlow("")
    val banner: StateFlow<String> = _banner

    private val _lud16 = MutableStateFlow("")
    val lud16: StateFlow<String> = _lud16

    private val _clinkOffer = MutableStateFlow("")
    val clinkOffer: StateFlow<String> = _clinkOffer

    private val _publishing = MutableStateFlow(false)
    val publishing: StateFlow<Boolean> = _publishing

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    fun updateName(value: String) { _name.value = value }
    fun updateAbout(value: String) { _about.value = value }
    fun updatePicture(value: String) { _picture.value = value }
    fun updateNip05(value: String) { _nip05.value = value }
    fun updateBanner(value: String) { _banner.value = value }
    fun updateLud16(value: String) { _lud16.value = value }
    fun updateClinkOffer(value: String) { _clinkOffer.value = value }

    private val _uploading = MutableStateFlow<String?>(null)
    val uploading: StateFlow<String?> = _uploading

    private var refreshJob: Job? = null
    private var eventRepo: EventRepository? = null

    /** The form as it was filled in, to tell which fields the user changed. */
    private var loaded: Map<String, String> = emptyMap()

    private val _saved = MutableSharedFlow<Unit>()
    /** Emits when a save has gone out. */
    val saved: SharedFlow<Unit> = _saved

    private fun form(): Map<String, String> = mapOf(
        ProfileEdit.NAME to _name.value,
        "about" to _about.value,
        "picture" to _picture.value,
        "nip05" to _nip05.value,
        "banner" to _banner.value,
        "lud16" to _lud16.value,
        ProfileEdit.CLINK_OFFER to Noffer.stripNostrPrefix(_clinkOffer.value),
    )

    private fun showProfile(profile: ProfileData) {
        _name.value = profile.displayName?.ifBlank { null } ?: profile.name ?: ""
        _about.value = profile.about ?: ""
        _picture.value = profile.picture ?: ""
        _nip05.value = profile.nip05 ?: ""
        _banner.value = profile.banner ?: ""
        _lud16.value = profile.lud16 ?: ""
        _clinkOffer.value = profile.clinkOffer ?: ""
        loaded = form()
    }

    fun uploadImage(contentResolver: ContentResolver, uri: Uri, target: ImageTarget, signer: NostrSigner? = null) {
        _error.value = null // An earlier refusal isn't about this one.
        viewModelScope.launch {
            try {
                _uploading.value = when (target) {
                    ImageTarget.PICTURE -> "Uploading avatar..."
                    ImageTarget.BANNER -> "Uploading banner..."
                }
                val raw = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw Exception("Cannot read file")
                val srcMime = contentResolver.getType(uri) ?: "application/octet-stream"
                val (bytes, mime, ext) = when {
                    srcMime == "image/gif" -> GifToMp4Converter.convert(raw, getApplication())
                    srcMime.startsWith("image/") -> MediaCompressor.compressForProfile(raw, srcMime).asTriple()
                    else -> Triple(raw, srcMime, MimeTypeMap.getSingleton().getExtensionFromMimeType(srcMime) ?: "bin")
                }
                val url = blossomRepo.uploadMedia(bytes, mime, ext, signer)
                when (target) {
                    ImageTarget.PICTURE -> _picture.value = url
                    ImageTarget.BANNER -> _banner.value = url
                }
                _uploading.value = null
            } catch (e: Exception) {
                _error.value = uploadErrorText(getApplication(), e)
                _uploading.value = null
            }
        }
    }

    enum class ImageTarget { PICTURE, BANNER }

    fun loadCurrentProfile(eventRepo: EventRepository, relayPool: RelayPool? = null) {
        val pubkeyHex = keyRepo.getPubkeyHex() ?: return
        this.eventRepo = eventRepo
        _error.value = null

        // Load from cache immediately
        val profile = eventRepo.getProfileData(pubkeyHex)
        if (profile != null) {
            showProfile(profile)
        }

        // Request fresh profile from relays
        if (relayPool == null) return
        val subId = "editprofile"
        relayPool.closeOnAllRelays(subId)
        val filter = Filter(kinds = listOf(0), authors = listOf(pubkeyHex), limit = 1)
        relayPool.sendToAll(ClientMessage.req(subId, filter))

        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            relayPool.relayEvents.collect { (event, _, subscriptionId) ->
                if (subscriptionId != subId) return@collect
                if (event.kind == 0 && event.pubkey == pubkeyHex) {
                    eventRepo.addEvent(event)
                    val updated = eventRepo.getProfileData(pubkeyHex) ?: return@collect
                    // Not while saving: the changes being saved are read from the form.
                    if (!_publishing.value) showProfile(updated)
                }
            }
        }
    }

    /** Saves the fields the user changed. [saved] emits when it's done, [error] says why not. */
    fun publishProfile(relayPool: RelayPool, signer: NostrSigner? = null) {
        if (_publishing.value) return
        val s = signer ?: keyRepo.getKeypair()?.let { LocalSigner(it.privkey, it.pubkey) }
        val repo = eventRepo
        if (s == null || repo == null) {
            _error.value = "Not logged in"
            return
        }
        val before = loaded
        val changes = form().filter { (key, value) -> value != before[key].orEmpty() }

        _publishing.value = true
        _error.value = null
        viewModelScope.launch {
            try {
                if (changes.isNotEmpty()) {
                    when (OwnProfilePublisher(relayPool, repo).publish(s, changes)) {
                        // Unless the screen was reopened and filled in again meanwhile.
                        OwnProfilePublisher.Result.PUBLISHED -> if (loaded === before) loaded = before + changes
                        OwnProfilePublisher.Result.PROFILE_NOT_LOADED -> {
                            _error.value = PROFILE_NOT_LOADED
                            return@launch
                        }
                        OwnProfilePublisher.Result.NO_RELAYS -> {
                            _error.value = "Failed to publish: no relay connected"
                            return@launch
                        }
                    }
                }
                _saved.emit(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = "Failed to publish: ${e.message}"
            } finally {
                _publishing.value = false
            }
        }
    }

    companion object {
        const val PROFILE_NOT_LOADED =
            "Couldn't load your current profile, so nothing was changed. Check your connection and try again."
    }
}
