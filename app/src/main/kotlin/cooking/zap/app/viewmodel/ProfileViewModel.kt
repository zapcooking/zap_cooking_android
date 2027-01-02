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
import cooking.zap.app.nostr.ProfileData
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.BlossomRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.nostr.toHex
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.ProfileContent
import cooking.zap.app.ui.util.GifToMp4Converter
import cooking.zap.app.ui.util.MediaCompressor
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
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

    var ownLists: OwnLists? = null

    /** The fields the member changed. A newer version of their profile only fills in the others. */
    private val edited = HashSet<MutableStateFlow<String>>()

    private fun edit(field: MutableStateFlow<String>, value: String) {
        edited += field
        field.value = value
    }

    private fun fill(profile: ProfileData) {
        fun set(field: MutableStateFlow<String>, value: String?) {
            if (field !in edited) field.value = value.orEmpty()
        }
        set(_name, profile.displayName?.ifBlank { null } ?: profile.name)
        set(_about, profile.about)
        set(_picture, profile.picture)
        set(_nip05, profile.nip05)
        set(_banner, profile.banner)
        set(_lud16, profile.lud16)
        set(_clinkOffer, profile.clinkOffer)
    }

    fun updateName(value: String) = edit(_name, value)
    fun updateAbout(value: String) = edit(_about, value)
    fun updatePicture(value: String) = edit(_picture, value)
    fun updateNip05(value: String) = edit(_nip05, value)
    fun updateBanner(value: String) = edit(_banner, value)
    fun updateLud16(value: String) = edit(_lud16, value)
    fun updateClinkOffer(value: String) = edit(_clinkOffer, value)

    private val _uploading = MutableStateFlow<String?>(null)
    val uploading: StateFlow<String?> = _uploading

    private var refreshJob: Job? = null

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
                    ImageTarget.PICTURE -> edit(_picture, url)
                    ImageTarget.BANNER -> edit(_banner, url)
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

        edited.clear()
        _error.value = null
        // Load from cache immediately
        eventRepo.getProfileToShow(pubkeyHex)?.let(::fill)

        // Request fresh profile from relays
        if (relayPool == null) return
        val subId = "editprofile"
        relayPool.closeOnAllRelays(subId)
        val filter = Filter(kinds = listOf(0), authors = listOf(pubkeyHex), limit = 5)
        relayPool.sendToAll(ClientMessage.req(subId, filter))

        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            relayPool.relayEvents.collect { (event, _, subscriptionId) ->
                if (subscriptionId != subId) return@collect
                if (event.kind == 0 && event.pubkey == pubkeyHex) {
                    eventRepo.addEvent(event)
                    eventRepo.getProfileToShow(pubkeyHex)?.let(::fill)
                }
            }
        }
    }

    /** The form's fields to change in the profile that's there: what the member edited, or all of it when there is none. */
    private fun changes(all: Boolean): Map<String, String> = buildMap {
        fun change(field: MutableStateFlow<String>, name: String, value: String = field.value) {
            if (all || field in edited) put(name, value)
        }
        change(_name, "display_name") // ProfileContent decides whether `name` follows.
        change(_about, "about")
        change(_picture, "picture")
        change(_nip05, "nip05")
        change(_banner, "banner")
        change(_lud16, "lud16")
        change(_clinkOffer, "clink_offer", value = Noffer.stripNostrPrefix(_clinkOffer.value))
    }

    /** Save the form. What the member typed stays when it can't be saved, with the reason in [error]. */
    fun publishProfile(eventRepo: EventRepository, signer: NostrSigner? = null, onSaved: () -> Unit) {
        val s = signer ?: keyRepo.getKeypair()?.let { LocalSigner(it.privkey, it.pubkey) }
        val lists = ownLists
        if (s == null || lists == null) {
            _error.value = "Not logged in"
            return
        }
        if (_publishing.value) return
        _publishing.value = true
        _error.value = null
        viewModelScope.launch {
            try {
                val result = lists.edit(s, 0, quiet = true) {
                    // It may have been read just now, and have fields this form didn't.
                    eventRepo.getProfileToShow(s.pubkeyHex)?.let(::fill)
                    val signed = eventRepo.getSignedProfile(s.pubkeyHex)
                    ProfileContent.edited(signed, shown = null, changes(all = signed == null))
                }
                when (result) {
                    OwnLists.Result.DONE -> onSaved()
                    OwnLists.Result.STOPPED -> _error.value = "Failed to publish"
                    else -> _error.value = OwnLists.messageFor(0, result)
                }
            } finally {
                _publishing.value = false
            }
        }
    }
}
