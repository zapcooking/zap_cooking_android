package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.StringRes
import cooking.zap.app.R
import cooking.zap.app.nostr.Bolt11
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.Nip57
import cooking.zap.app.nostr.Nip89
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.nostr.SignerRejectedException
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient

/**
 * A zap the recipient's setup refuses outright — no lightning address, no Nostr
 * zap support, an amount outside their limits. Unlike a failed payment, sending
 * it again cannot succeed, so a caller that offers a retry drops it instead.
 */
class ZapRefusedException(message: String) : Exception(message)

/** Something broke before the wallet was asked, so nothing was paid. [text] is what to tell the member. */
class ZapNotStartedException(cause: Throwable) : Exception(cause.message, cause) {
    @StringRes val text: Int = when (cause) {
        is SignerRejectedException, is SignerCancelledException -> R.string.zap_not_approved
        else -> R.string.zap_not_started
    }
}

class ZapSender(
    private val keyRepo: KeyRepository,
    private val getWalletProvider: () -> WalletProvider,
    private val relayPool: RelayPool,
    private val relayListRepo: RelayListRepository,
    private val httpClient: OkHttpClient,
    private val interfacePrefs: InterfacePreferences
) {
    var signer: NostrSigner? = null

    companion object {
        private const val PREFS_NAME = "wisp_zap_recipients"
        private const val MAX_ENTRIES = 500

        /** In-memory map of payment hash → recipient pubkey for outgoing zaps. */
        private val _zapRecipients = LinkedHashMap<String, String>()
        private var prefs: SharedPreferences? = null

        /** Call once from Application.onCreate to enable persistence. */
        fun init(context: Context) {
            prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            // Load persisted entries into memory
            synchronized(_zapRecipients) {
                prefs?.all?.forEach { (hash, pubkey) ->
                    if (pubkey is String) _zapRecipients[hash] = pubkey
                }
                if (_zapRecipients.isNotEmpty()) {
                    Log.d("ZapSender", "Loaded ${_zapRecipients.size} persisted zap recipients")
                }
            }
        }

        fun getZapRecipient(paymentHash: String): String? = synchronized(_zapRecipients) {
            _zapRecipients[paymentHash]
        }

        /**
         * Persist a payment hash → recipient pubkey mapping.
         * Called both at zap-send time and when resolving historical zap receipts.
         */
        fun persistRecipient(paymentHash: String, recipientPubkey: String) {
            synchronized(_zapRecipients) {
                if (_zapRecipients[paymentHash] == recipientPubkey) return
                _zapRecipients[paymentHash] = recipientPubkey
                while (_zapRecipients.size > MAX_ENTRIES) {
                    val first = _zapRecipients.keys.first()
                    _zapRecipients.remove(first)
                    prefs?.edit()?.remove(first)?.apply()
                }
            }
            prefs?.edit()?.putString(paymentHash, recipientPubkey)?.apply()
        }

        private fun recordZap(bolt11: String, recipientPubkey: String) {
            val decoded = Bolt11.decode(bolt11)
            val hash = decoded?.paymentHash ?: return
            persistRecipient(hash, recipientPubkey)
        }
    }

    /** Private zaps are signed and read with the key itself, so not with a remote signer. */
    fun hasLocalKey(): Boolean = keyRepo.getKeypair() != null

    suspend fun sendZap(
        recipientLud16: String,
        recipientPubkey: String,
        eventId: String?,
        amountMsats: Long,
        message: String = "",
        isAnonymous: Boolean = false,
        isPrivate: Boolean = false,
        extraTags: List<List<String>> = emptyList(),
        extraRelayHints: List<String> = emptyList(),
        eventCreatedAt: Long? = null,
        /** Asked before the request is made and again before it is paid. If not null, nothing is paid. */
        refusal: () -> Exception? = { null }
    ): Result<Unit> {
        val bolt11 = try {
            invoiceFor(
                recipientLud16, recipientPubkey, eventId, amountMsats, message, isAnonymous, isPrivate,
                extraTags, extraRelayHints, eventCreatedAt, refusal,
            )
        } catch (e: Exception) {
            // The app itself stopped this zap: nobody is waiting for it. A signer app that only
            // stopped waiting is told like any other error.
            currentCoroutineContext().ensureActive()
            Result.failure(ZapNotStartedException(e))
        }.getOrElse { return Result.failure(it) }

        // Pay via wallet
        val payResult = getWalletProvider().payInvoice(bolt11)
        payResult.exceptionOrNull()?.let { error ->
            // Callers know this one: the zap counts as on its way.
            if (error is kotlinx.coroutines.CancellationException) return Result.failure(error)
            return Result.failure(ZapPaymentException(paymentProblem(error), error))
        }
        return payResult.map { }
    }

    /** Everything before the wallet is asked: the invoice for a zap that the member signed. */
    private suspend fun invoiceFor(
        recipientLud16: String,
        recipientPubkey: String,
        eventId: String?,
        amountMsats: Long,
        message: String,
        isAnonymous: Boolean,
        isPrivate: Boolean,
        extraTags: List<List<String>>,
        extraRelayHints: List<String>,
        eventCreatedAt: Long?,
        refusal: () -> Exception?
    ): Result<String> {
        if (amountMsats !in 1..Bolt11.MAX_SATS * 1000) {
            return Result.failure(ZapRefusedException("Amount out of range (1-${Bolt11.MAX_SATS} sats)"))
        }

        // 1. LNURL discovery
        val payInfo = Nip57.resolveLud16(recipientLud16, httpClient)
            ?: return Result.failure(Exception("Could not resolve lightning address"))

        if (!payInfo.allowsNostr) {
            return Result.failure(ZapRefusedException("Recipient does not support Nostr zaps"))
        }

        if (amountMsats < payInfo.minSendable || amountMsats > payInfo.maxSendable) {
            return Result.failure(ZapRefusedException("Amount out of range (${payInfo.minSendable / 1000}-${payInfo.maxSendable / 1000} sats)"))
        }

        // 2. Build zap request (kind 9734). For DIP-03 private zaps we route
        // the receipt only to both parties' NIP-51 DM relays — assumed to be
        // AUTH-gated for reads — so the LNURL-published kind 9735 (which
        // carries the recipient pubkey, amount, and target note id) never lands
        // on a publicly readable relay. The anon-tag envelope hides the sender
        // identity as a second layer in case the LNURL ignores `relays` or one
        // of the DM relays turns out to serve reads unauthed.
        val relayUrls = if (isPrivate) {
            val recipientDmRelays = relayListRepo.getDmRelays(recipientPubkey) ?: emptyList()
            val ourDmRelays = relayPool.getDmRelayUrls()
            val combined = (ourDmRelays + recipientDmRelays).distinct().take(5)
            if (combined.isEmpty()) {
                return Result.failure(Exception("Private zaps require DM relays on both sides"))
            }
            combined
        } else {
            val recipientRelays = relayListRepo.getReadRelays(recipientPubkey) ?: emptyList()
            val ourRelays = relayPool.getReadRelayUrls()
            (extraRelayHints + recipientRelays + ourRelays).distinct().take(5)
                .ifEmpty { relayPool.getRelayUrls().take(3) }
        }

        val allExtraTags = buildList {
            if (interfacePrefs.isClientTagEnabled()) add(Nip89.clientTag())
            addAll(extraTags)
        }

        refusal()?.let { return Result.failure(it) }
        val zapRequest = when {
            isAnonymous -> {
                val throwaway = Keys.generate()
                Nip57.buildZapRequest(
                    senderPrivkey = throwaway.privkey,
                    senderPubkey = throwaway.pubkey,
                    recipientPubkey = recipientPubkey,
                    eventId = eventId,
                    amountMsats = amountMsats,
                    relayUrls = relayUrls,
                    lnurl = recipientLud16,
                    message = message,
                    extraTags = allExtraTags
                )
            }
            isPrivate -> {
                // DIP-03 requires a concrete note target (id + created_at) to
                // derive the deterministic ephemeral key. Profile / addressable
                // zaps fall back to non-private at the UI gate; this is a
                // defensive guard.
                if (eventId == null || eventCreatedAt == null) {
                    return Result.failure(Exception("Private zaps require a note target"))
                }
                val keypair = keyRepo.getKeypair()
                    ?: return Result.failure(Exception("Private zaps require a local private key"))
                Nip57.buildPrivateZapRequest(
                    senderPrivkey = keypair.privkey,
                    senderPubkey = keypair.pubkey,
                    recipientPubkey = recipientPubkey,
                    eventId = eventId,
                    eventCreatedAt = eventCreatedAt,
                    amountMsats = amountMsats,
                    relayUrls = relayUrls,
                    lnurl = recipientLud16,
                    message = message,
                    extraTags = allExtraTags
                )
            }
            else -> {
                val s = signer
                val keypair = keyRepo.getKeypair()
                when {
                    s != null -> Nip57.buildZapRequestWithSigner(
                        signer = s,
                        recipientPubkey = recipientPubkey,
                        eventId = eventId,
                        amountMsats = amountMsats,
                        relayUrls = relayUrls,
                        lnurl = recipientLud16,
                        message = message,
                        extraTags = allExtraTags
                    )
                    keypair != null -> Nip57.buildZapRequest(
                        senderPrivkey = keypair.privkey,
                        senderPubkey = keypair.pubkey,
                        recipientPubkey = recipientPubkey,
                        eventId = eventId,
                        amountMsats = amountMsats,
                        relayUrls = relayUrls,
                        lnurl = recipientLud16,
                        message = message,
                        extraTags = allExtraTags
                    )
                    else -> return Result.failure(Exception("No signer or keypair available"))
                }
            }
        }

        // 3. Fetch invoice from LNURL callback. It has to be for exactly this amount.
        val bolt11 = Nip57.fetchInvoice(payInfo.callback, amountMsats, zapRequest, httpClient)
            .getOrElse { return Result.failure(it) }

        // The last check: from here to the payment nothing waits.
        refusal()?.let { return Result.failure(it) }

        // 4. Record zap recipient for transaction history display
        recordZap(bolt11, recipientPubkey)
        return Result.success(bolt11)
    }
}
