package cooking.zap.app.api

import cooking.zap.app.bites.HiddenBites
import cooking.zap.app.mealplan.MealPlanGeneration
import cooking.zap.app.nostr.Nip98
import cooking.zap.app.nostr.Nip98HeaderCache
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.nostr.SignerRejectedException
import cooking.zap.app.nostr.NourishParser
import cooking.zap.app.nostr.NourishScore
import cooking.zap.app.report.ReportSaved
import cooking.zap.app.report.SiteReport
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import cooking.zap.app.relay.HttpClientFactory
import cooking.zap.app.repo.MemberBadgeAnswer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Authenticated client for the zap.cooking backend (base
 * `https://zap.cooking`). AI and membership logic live server-side; this
 * client only calls HTTPS endpoints — it never holds OpenAI/Strike/Stripe
 * keys (see ZAPCOOKING_ANDROID_BUILD.md §"Backend-as-API rule").
 *
 * All network runs on `Dispatchers.IO`. Reuses the shared OkHttp pool
 * from [HttpClientFactory].
 */
class ZapCookingApi(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val client: OkHttpClient = HttpClientFactory.getGeneralClient(),
    private val nip98Cache: Nip98HeaderCache = Nip98HeaderCache(),
    /** Unix seconds. Injected so the schedule lead-time check is testable. */
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    /**
     * Schnorr check for an event a signer handed back. Injected because the
     * hermetic JVM suite has no native secp256k1; production always uses
     * [NostrEvent.verifySignature].
     */
    private val verifyEventSignature: (NostrEvent) -> Boolean = { it.verifySignature() },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json".toMediaType()

    /**
     * Drop every cached NIP-98 header. Called on account switch — the
     * cache is also identity-keyed (audit B2), so this is defense in
     * depth, not the primary isolation.
     */
    fun clearAuthCache() = nip98Cache.clear()

    /**
     * `GET /api/membership?pubkeys=<hex>` — public, unauthenticated **batch**
     * read of membership status. Use for badge surfaces and for READ_ONLY
     * accounts (which cannot sign).
     *
     * The server (see the frontend `src/routes/api/membership/+server.ts`,
     * `parsePubkeys` + the `results` map) takes a comma-separated `pubkeys`
     * query param — NOT a singular `pubkey` — and answers with a JSON object
     * keyed by the **lowercased** pubkey, each value shaped
     * `{ active, tier, expiresAt? }` (NOT the `{ found, isActive, member }`
     * shape of `check-status`). A request with no valid pubkeys yields `{}`.
     *
     * We therefore lowercase the pubkey (our pubkeys are lowercase hex, but
     * the server normalizes with `.toLowerCase()`, so the response key echoes
     * the lowercased value), send it as `pubkeys`, deserialize the keyed map,
     * and pull out our entry. A missing key (e.g. the `{}` response) maps to
     * an inactive [MembershipStatus] — the caller ([SousChefViewModel]) treats
     * inactive the same as unknown for the banner, and the server's 403 at
     * extraction time stays authoritative.
     */
    suspend fun getPublicMembership(pubkeyHex: String): MembershipStatus {
        val lookupKey = pubkeyHex.lowercase()
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/membership")
            .addQueryParameter("pubkeys", lookupKey)
            .build()
        val byPubkey = getJson(url, BATCH_MEMBERSHIP_SERIALIZER)
        return mapBatchMembership(byPubkey, lookupKey)
    }

    /**
     * The same public read, for the member badge: null when the server left
     * [pubkeyHex] out of its answer, which it does when it couldn't find out.
     * [getPublicMembership] reports that as inactive.
     */
    suspend fun getMemberBadgeAnswer(pubkeyHex: String): MemberBadgeAnswer? {
        val lookupKey = pubkeyHex.lowercase()
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/membership")
            .addQueryParameter("pubkeys", lookupKey)
            .build()
        return getJson(url, MapSerializer(String.serializer(), MemberBadgeAnswer.serializer()))[lookupKey]
    }

    /**
     * `GET /api/pantry/recipes-by-week` — public, unauthenticated weekly
     * new-recipe counts (~12 buckets, UTC ISO weeks, Monday start,
     * zero-filled).
     *
     * The upstream relay endpoint (`pantry.zap.cooking/api/stats/…`) is
     * Bearer-gated, but the frontend route holds `RELAY_API_SECRET`
     * server-side and passes the JSON straight through (frontend
     * `src/routes/api/pantry/recipes-by-week/+server.ts`). The app therefore
     * calls the backend and **never** the relay stats API directly, and sends
     * no auth header — see ZAPCOOKING_ANDROID_BUILD.md §"Backend-as-API rule".
     *
     * Every documented failure (503 secret unconfigured, 502 relay down, plus
     * ordinary network faults) surfaces as [ZapCookingApiException] or an
     * IOException; callers are expected to collapse all of them to "no trend"
     * rather than surface an error — this is a nice-to-have signal that must
     * never block the recipe feed.
     */
    suspend fun getRecipesByWeek(): List<RecipeWeek> {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/pantry/recipes-by-week")
            .build()
        return getJson(url, RecipesByWeekResponse.serializer()).weeks
    }

    /** `GET /api/bites/hidden`: clips taken out of Bites, public and the same for everyone. */
    suspend fun getHiddenBites(): HiddenBites =
        getJson(baseUrl.toHttpUrl().newBuilder().addPathSegments("api/bites/hidden").build(), HiddenBites.serializer())

    /**
     * `GET /api/reads/moderation`: the site's block lists, public and the same for
     * everyone. The request says nothing about the account or what it's reading.
     */
    suspend fun getBlockLists(): BlockLists =
        getJson(
            baseUrl.toHttpUrl().newBuilder().addPathSegments("api/reads/moderation").build(),
            BlockLists.serializer(),
        )

    /**
     * `POST /api/membership/check-status` — NIP-98 verified owner lookup.
     * Signs the request with [signer]; the backend returns the full
     * owner record only when the signature is valid AND the signing pubkey
     * equals the queried pubkey. An absent/invalid/mismatched signature
     * silently degrades to the public shape (it does NOT error), so the
     * proof the server accepted our NIP-98 is [MembershipStatus.owner].
     */
    suspend fun checkMembershipStatus(signer: NostrSigner): MembershipStatus {
        val bodyString = json.encodeToString(
            CheckStatusRequest.serializer(),
            CheckStatusRequest(pubkey = signer.pubkeyHex)
        )
        return authedPost("/api/membership/check-status", bodyString, signer, MembershipStatus.serializer())
    }

    /**
     * `POST /api/reads/moderation/report`: a report for our own review page. Deliberately without
     * a signature or an account. Only a 200 that says `ok: true` means it was stored. The app's
     * name goes along for the review page; the server ignores fields it doesn't know.
     */
    suspend fun sendReport(report: SiteReport): ReportSaved = withContext(Dispatchers.IO) {
        val body = json.encodeToString(
            ReportRequest.serializer(),
            ReportRequest(report.pubkey, report.eventId, report.reason, report.note, app = "android"),
        )
        val request = Request.Builder()
            .url("$baseUrl/api/reads/moderation/report")
            .post(body.toRequestBody(jsonMediaType))
            .build()
        try {
            client.newCall(request).execute().use { resp ->
                mapReportResponse(resp.code, resp.body?.string().orEmpty())
            }
        } catch (_: java.io.IOException) {
            ReportSaved.NOT_STORED
        }
    }

    // --- Request spine (shared by membership today + the AI endpoints in Phase 2) ---

    /**
     * NIP-98-authenticated POST. Signs [bodyString] via [signer] (the exact
     * bytes hashed into the `payload` tag are the bytes sent — single source
     * of truth), then runs the shared execute/error/decode path on
     * `Dispatchers.IO`. Pass [httpClient] to override the general client
     * (e.g. the long-timeout compute client for LLM endpoints).
     */
    private suspend fun <T> authedPost(
        path: String,
        bodyString: String,
        signer: NostrSigner,
        deserializer: DeserializationStrategy<T>,
        httpClient: OkHttpClient = client,
    ): T = withContext(Dispatchers.IO) {
        val url = "$baseUrl$path"
        val authHeader = Nip98.authHeader(signer, method = "POST", url = url, bodyString = bodyString)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", authHeader)
            .post(bodyString.toRequestBody(jsonMediaType))
            .build()
        execute(request, deserializer, httpClient)
    }

    /** Unauthenticated GET on `Dispatchers.IO`, sharing the execute path. */
    private suspend fun <T> getJson(
        url: HttpUrl,
        deserializer: DeserializationStrategy<T>,
    ): T = withContext(Dispatchers.IO) {
        execute(Request.Builder().url(url).get().build(), deserializer)
    }

    /**
     * Unauthenticated JSON POST on `Dispatchers.IO`, for endpoints that take
     * no identity at all (today: `/api/extract-recipe/public`). Any
     * member-gated endpoint belongs on [authedPost]/[authedRaw] — do not add
     * a pubkey-in-body caller here without re-verifying the live server
     * contract. Non-2xx throws
     * [ZapCookingApiException] carrying the HTTP code + body, so callers can
     * distinguish 400 (bad URL) / 429 (rate-limited) / 403 (membership).
     */
    private suspend fun <T> postJson(
        path: String,
        bodyString: String,
        deserializer: DeserializationStrategy<T>,
        httpClient: OkHttpClient = client,
    ): T = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$baseUrl$path")
            .post(bodyString.toRequestBody(jsonMediaType))
            .build()
        execute(request, deserializer, httpClient)
    }

    /**
     * `POST /api/extract-recipe/public` — anon URL-only recipe import (Sous
     * Chef, concern 2.1). Free + per-IP rate-limited; no pubkey, no NIP-98.
     * Returns the structured [NormalizedRecipe], NOT markdown.
     *
     * Uses the long-timeout compute client: server-side URL extraction (page
     * fetch + LLM parse) routinely exceeds the general client's 15s read
     * timeout, same as the image/text extraction and Nourish/Cheffy paths.
     */
    suspend fun extractRecipeFromUrl(url: String): ExtractRecipeResponse =
        postJson(
            "/api/extract-recipe/public",
            json.encodeToString(ExtractUrlRequest.serializer(), ExtractUrlRequest(url)),
            ExtractRecipeResponse.serializer(),
            httpClient = HttpClientFactory.getComputeClient(),
        )

    /**
     * `POST /api/extract-recipe` — NIP-98-authenticated image extraction
     * (Sous Chef, Phase 3). [dataUrl] is the prepared
     * `data:image/jpeg;base64,…` string, consumed verbatim server-side.
     * Member-gated: identity comes from the verified header, NOT a body
     * pubkey. Uses the long-timeout compute client (vision extraction
     * routinely exceeds the general 15s read timeout).
     */
    suspend fun extractRecipeFromImage(dataUrl: String, signer: NostrSigner): ExtractAuthedResult =
        extractAuthed(
            json.encodeToString(
                ExtractImageRequest.serializer(),
                ExtractImageRequest(type = "image", imageData = dataUrl),
            ),
            signer,
        )

    /** `POST /api/extract-recipe` — NIP-98-authenticated text extraction. */
    suspend fun extractRecipeFromText(text: String, signer: NostrSigner): ExtractAuthedResult =
        extractAuthed(
            json.encodeToString(
                ExtractTextRequest.serializer(),
                ExtractTextRequest(type = "text", textData = text),
            ),
            signer,
        )

    /**
     * Shared image/text extraction call. Maps the member-gate statuses (401 →
     * [ExtractAuthedResult.SignInRequired], 403 →
     * [ExtractAuthedResult.MembersOnly]); signer failures
     * ([cooking.zap.app.nostr.SignerRejectedException] /
     * [cooking.zap.app.nostr.SignerCancelledException]) and cancellation
     * propagate to the caller — a declined Amber prompt is not a network
     * error.
     */
    private suspend fun extractAuthed(bodyString: String, signer: NostrSigner): ExtractAuthedResult =
        try {
            val resp = authedPost(
                "/api/extract-recipe",
                bodyString,
                signer,
                ExtractRecipeResponse.serializer(),
                httpClient = HttpClientFactory.getComputeClient(),
            )
            val recipe = resp.recipe
            if (resp.success && recipe != null) {
                ExtractAuthedResult.Success(recipe)
            } else {
                ExtractAuthedResult.Error(resp.error ?: "Couldn't extract a recipe.")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SignerRejectedException) {
            throw e
        } catch (e: SignerCancelledException) {
            throw e
        } catch (e: ZapCookingApiException) {
            when (e.code) {
                401 -> ExtractAuthedResult.SignInRequired
                403 -> ExtractAuthedResult.MembersOnly
                else -> ExtractAuthedResult.Error(
                    parseError(e.body) ?: "Import failed (${e.code})."
                )
            }
        } catch (e: Exception) {
            ExtractAuthedResult.Error("Network error — check your connection and try again.")
        }

    /** Best-effort extraction of the server's `{ "error": ... }` from a 4xx body. */
    fun parseError(body: String): String? = try {
        json.decodeFromString(ExtractRecipeResponse.serializer(), body).error
    } catch (_: Exception) {
        null
    }

    /**
     * `POST /api/nourish` — member-gated compute (concern 2.4b). **NIP-98 with
     * body-hash binding**: since frontend commit 3ece3896 (2026-10-08) the
     * server takes the caller from the verified `Authorization` header, answers
     * 401 without one, and ignores a body `pubkey`, so
     * [NourishComputeRequest] carries none. Goes through [authedRaw], like
     * [sendCheffy]: the body is serialized once, and that String is both signed
     * and sent. The response carries the score directly, so we parse it here
     * (no pantry re-read); the server also publishes to pantry for future
     * viewers. Uses the long-timeout compute client — LLM scoring + the awaited
     * pantry publish routinely exceed 15s.
     * Lenient: ignores audience_scores/promptVersion/createdAt for v1.
     */
    suspend fun computeNourish(request: NourishComputeRequest, signer: NostrSigner): NourishComputeResult {
        val bodyString = json.encodeToString(NourishComputeRequest.serializer(), request)
        return try {
            val resp = authedRaw(
                method = "POST",
                url = "$baseUrl/api/nourish",
                bodyString = bodyString,
                signer = signer,
                httpClient = HttpClientFactory.getComputeClient(),
            )
            if (resp.code == 403) return NourishComputeResult.MembersOnly
            if (resp.code == 401) return NourishComputeResult.Error(NOURISH_NOT_SIGNED_MESSAGE)
            if (resp.code !in 200..299) {
                return NourishComputeResult.Error(
                    parseError(resp.body) ?: "Couldn't compute the Nourish score (${resp.code})."
                )
            }
            val obj = json.parseToJsonElement(resp.body).jsonObject
            val scores = obj["scores"]?.jsonObject
                ?: return NourishComputeResult.Error("No score in the response.")
            val score = NourishParser.parseScores(scores, NourishParser.extractImprovements(obj))
                ?.copy(macros = NourishParser.parseMacros(obj["macros"]))
                ?: return NourishComputeResult.Error("Couldn't read the Nourish score.")
            NourishComputeResult.Success(score)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SignerRejectedException) {
            NourishComputeResult.Error(NOURISH_NOT_SIGNED_MESSAGE)
        } catch (e: SignerCancelledException) {
            NourishComputeResult.Error(NOURISH_NOT_SIGNED_MESSAGE)
        } catch (e: Exception) {
            NourishComputeResult.Error("Network error — please try again.")
        }
    }

    /**
     * `POST /api/zappy` — Cheffy, the member-gated kitchen-companion chat
     * (concern 2.3; endpoint stays `/zappy` for back-compat, the feature is
     * "Cheffy"). **NIP-98 with body-hash binding** — the server has required
     * it since frontend commit 04cf67cd (2026-08-17): identity comes from the
     * verified `Authorization` header and a body `pubkey` is ignored, so
     * [CheffyRequest] carries none. Goes through [authedRaw] (header cache +
     * one silent re-sign-and-retry on a 401). The body is serialized exactly
     * once: that String is what we sign and what we send — re-serializing
     * between the two would 401 on the payload hash.
     *
     * **Stateless full-history**: the client passes the live thread
     * ([CheffyRequest.messages]) every request — the server keeps no session.
     * Whole-response (no streaming), so it uses the long-timeout compute client
     * — replies routinely exceed the general 15s read timeout.
     *
     * Status mapping lives in [mapCheffyResponse] (403 →
     * [CheffyResult.MembersOnly]). A declined/cancelled signer
     * ([SignerRejectedException] / [SignerCancelledException]) becomes a
     * [CheffyResult.Error] with signer copy, not a "network error".
     */
    suspend fun sendCheffy(request: CheffyRequest, signer: NostrSigner): CheffyResult {
        val bodyString = json.encodeToString(CheffyRequest.serializer(), request)
        return try {
            val resp = authedRaw(
                method = "POST",
                url = "$baseUrl/api/zappy",
                bodyString = bodyString,
                signer = signer,
                httpClient = HttpClientFactory.getComputeClient(),
            )
            mapCheffyResponse(resp.code, resp.body)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SignerRejectedException) {
            CheffyResult.Error(CHEFFY_SIGN_FAILED_MESSAGE)
        } catch (e: SignerCancelledException) {
            CheffyResult.Error(CHEFFY_SIGN_FAILED_MESSAGE)
        } catch (e: Exception) {
            CheffyResult.Error("Network error — please try again.")
        }
    }

    // --- Cheffy Note Review (CHEFFY_NOTE_REVIEW_PLAN.md, Phase 1) ---

    /**
     * `POST /api/zappy/note-review` — draft a warm comment or a
     * reverse-engineered recipe for a food photo in a kind-1 note. NIP-98
     * with body-hash binding, through [nip98Cache] (30s header reuse +
     * silent re-sign-and-retry on a 401 against a cached header — Phase 0
     * decision 1). Long-timeout compute client: vision drafting routinely
     * exceeds the general client's 15s read timeout.
     *
     * [noteText] is trimmed and hard-capped to [NOTE_TEXT_MAX_CHARS]
     * **before** serializing — the payload hash binds the signature to the
     * exact bytes sent, so capping after signing would 401. Blank-after-trim
     * context is omitted entirely. [noteId] is server-side logging only.
     *
     * Never auto-publishes anything: the returned draft is input to a
     * mandatory edit step (invariant D1).
     */
    suspend fun requestNoteReview(
        imageUrl: String,
        mode: NoteReviewMode,
        noteText: String? = null,
        noteId: String? = null,
        signer: NostrSigner,
    ): NoteReviewResult {
        val cappedNote = noteText?.trim()?.take(NOTE_TEXT_MAX_CHARS)?.takeIf { it.isNotEmpty() }
        val bodyString = json.encodeToString(
            NoteReviewRequest.serializer(),
            NoteReviewRequest(
                imageUrl = imageUrl,
                mode = mode.wire,
                noteText = cappedNote,
                noteId = noteId,
            ),
        )
        return try {
            val resp = authedRaw(
                method = "POST",
                url = "$baseUrl/api/zappy/note-review",
                bodyString = bodyString,
                signer = signer,
                httpClient = HttpClientFactory.getComputeClient(),
            )
            mapNoteReviewResponse(resp.code, resp.body)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SignerRejectedException) {
            NoteReviewResult.SignFailed
        } catch (e: SignerCancelledException) {
            NoteReviewResult.SignFailed
        } catch (e: Exception) {
            NoteReviewResult.Error(NETWORK_ERROR_MESSAGE)
        }
    }

    /**
     * `POST /api/zappy/note-review/credit-invoice` — mint a 21-sat credit
     * invoice for a non-member. The body is exactly `{}` (the NIP-98
     * identity IS the correlation — the invoice is bound server-side to the
     * authed pubkey). Success carries the BOLT11 plus [CreditInvoiceResult.Success.expiresAtMillis]
     * (ms epoch). Callers must never mint a second invoice while one is
     * live (invariant 5) — that discipline lives in the Phase 5 ViewModel,
     * not here.
     */
    suspend fun requestCreditInvoice(signer: NostrSigner): CreditInvoiceResult = try {
        val resp = authedRaw(
            method = "POST",
            url = "$baseUrl/api/zappy/note-review/credit-invoice",
            bodyString = EMPTY_JSON_BODY,
            signer = signer,
            httpClient = client,
        )
        mapCreditInvoiceResponse(resp.code, resp.body)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: SignerRejectedException) {
        CreditInvoiceResult.SignFailed
    } catch (e: SignerCancelledException) {
        CreditInvoiceResult.SignFailed
    } catch (e: Exception) {
        CreditInvoiceResult.Error(NETWORK_ERROR_MESSAGE)
    }

    /**
     * `GET /api/zappy/note-review/credit-status?id={invoiceId}` — the sole
     * crediting authority (invariant 4): wallet-side success signals are
     * advisory, only a `paid` from this endpoint credits. The `id` query
     * param rides the request URL while the signed `u` tag excludes it
     * ([Nip98.normalizeUrl] drops queries on both sides) — so under
     * [nip98Cache] one signed header covers ~10 polls at the 3s cadence,
     * across differing invoice ids.
     */
    suspend fun checkCreditStatus(signer: NostrSigner, invoiceId: String): CreditStatusResult = try {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/zappy/note-review/credit-status")
            .addQueryParameter("id", invoiceId)
            .build()
        val resp = authedRaw(
            method = "GET",
            url = url.toString(),
            bodyString = null,
            signer = signer,
            httpClient = client,
        )
        mapCreditStatusResponse(resp.code, resp.body)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: SignerRejectedException) {
        CreditStatusResult.SignFailed
    } catch (e: SignerCancelledException) {
        CreditStatusResult.SignFailed
    } catch (e: Exception) {
        CreditStatusResult.Error(NETWORK_ERROR_MESSAGE)
    }

    /**
     * `POST /api/zappy/meal-plan` — Cheffy fills a weekly planner from
     * client-supplied candidate recipes. NIP-98 with body-hash binding
     * (the body is unique per call, so [nip98Cache] never hits — every
     * request is a real signer round trip). Long-timeout compute client:
     * the model call plus a json_schema→json_object retry routinely
     * exceeds the general 15s read timeout.
     *
     * [onAuthHeaderReady] fires after the Authorization header is in
     * hand and before the HTTP call is issued — Phase 5's seam between
     * "waiting on your signer" and "Cheffy is working". Default null;
     * this PR adds no UI.
     *
     * The body is serialized exactly once: that String is what we sign
     * and what we send. Re-serializing between those two would 401.
     */
    suspend fun requestMealPlan(
        request: MealPlanGeneration.MealPlanGenerationRequest,
        signer: NostrSigner,
        onAuthHeaderReady: (() -> Unit)? = null,
    ): MealPlanResult {
        val count = request.candidates.size
        if (count == 0) {
            return MealPlanResult.InvalidRequest(
                MealPlanGeneration.GenerationValidationError.NO_CANDIDATES.id,
                "No recipes were available to plan with.",
            )
        }
        if (count > MealPlanGeneration.MAX_CANDIDATES) {
            return MealPlanResult.InvalidRequest(
                MealPlanGeneration.GenerationValidationError.TOO_MANY_CANDIDATES.id,
                "Too many candidate recipes (max ${MealPlanGeneration.MAX_CANDIDATES}).",
            )
        }
        val bodyString = encodeMealPlanBody(request)
        return try {
            val resp = authedRaw(
                method = "POST",
                url = "$baseUrl/api/zappy/meal-plan",
                bodyString = bodyString,
                signer = signer,
                httpClient = HttpClientFactory.getComputeClient(),
                onAuthHeaderReady = onAuthHeaderReady,
            )
            when (val mapped = mapMealPlanResponse(resp.code, resp.body)) {
                is MealPlanResult.Ok -> when (
                    val validated = MealPlanGeneration.validateGeneratedPlan(
                        MealPlanGeneration.GeneratedMealPlan(mapped.meals),
                        request,
                    )
                ) {
                    is MealPlanGeneration.ValidationResult.Ok ->
                        MealPlanResult.Ok(validated.plan.meals)
                    is MealPlanGeneration.ValidationResult.Err ->
                        MealPlanResult.Rejected(validated.error.id, validated.message)
                }
                else -> mapped
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SignerRejectedException) {
            MealPlanResult.SignFailed
        } catch (e: SignerCancelledException) {
            MealPlanResult.SignFailed
        } catch (e: Exception) {
            MealPlanResult.Failed(NETWORK_ERROR_MESSAGE)
        }
    }

    /**
     * `POST /api/zappy/ask-photo` with `purpose: "alt"` — Cook+ image
     * description generation for the composer's alt editor (alt-text
     * handoff §4). Long-timeout compute client: vision description has the
     * same latency profile as note review.
     *
     * [imageBase64] is the image **without** a `data:` prefix. Membership
     * is enforced server-side and fails closed: a 403 `NOT_MEMBER` maps to
     * [AltTextResult.NotMember] for the editor to render as an upsell.
     * Rate budget is shared with note review (8/hour, 30/day per pubkey).
     */
    suspend fun requestAltText(
        imageBase64: String,
        signer: NostrSigner,
    ): AltTextResult {
        val bodyString = json.encodeToString(
            AltTextRequest.serializer(),
            AltTextRequest(image = imageBase64, purpose = "alt"),
        )
        return try {
            val resp = authedRaw(
                method = "POST",
                url = "$baseUrl/api/zappy/ask-photo",
                bodyString = bodyString,
                signer = signer,
                httpClient = HttpClientFactory.getComputeClient(),
            )
            mapAltTextResponse(resp.code, resp.body)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SignerRejectedException) {
            AltTextResult.SignFailed
        } catch (e: SignerCancelledException) {
            AltTextResult.SignFailed
        } catch (e: Exception) {
            AltTextResult.Error(NETWORK_ERROR_MESSAGE)
        }
    }

    /** Raw status + body of an HTTP response, for callers that map codes themselves. */
    private data class RawResponse(val code: Int, val body: String)

    /**
     * NIP-98-authenticated request through [nip98Cache]: reuses a cached
     * header within its TTL; a 401 against a cached header is invalidated,
     * silently re-signed once, and retried once (Phase 0 decision 1). A
     * null [bodyString] sends a GET; non-null sends a POST whose exact
     * bytes are hash-bound into the header.
     *
     * [onAuthHeaderReady] is invoked once, after the header is obtained
     * and before the HTTP call is issued. Existing callers pass nothing
     * (default null) and are unchanged.
     */
    private suspend fun authedRaw(
        method: String,
        url: String,
        bodyString: String?,
        signer: NostrSigner,
        httpClient: OkHttpClient,
        onAuthHeaderReady: (() -> Unit)? = null,
    ): RawResponse = withContext(Dispatchers.IO) {
        var headerReadyNotified = false
        nip98Cache.withAuthHeader(
            signer = signer,
            method = method,
            url = url,
            bodyString = bodyString,
            isUnauthorized = { it.code == 401 },
        ) { authHeader ->
            if (!headerReadyNotified) {
                headerReadyNotified = true
                onAuthHeaderReady?.invoke()
            }
            val builder = Request.Builder().url(url).header("Authorization", authHeader)
            if (bodyString != null) {
                builder.post(bodyString.toRequestBody(jsonMediaType))
            } else {
                builder.get()
            }
            httpClient.newCall(builder.build()).execute().use { resp ->
                RawResponse(resp.code, resp.body?.string().orEmpty())
            }
        }
    }

    // --- Scheduled posts (contract: docs/schedule-contract.md in zapcooking/frontend) ---

    /**
     * Sign an event that will publish at [publishAt] (unix seconds):
     * `created_at` is that time, signed once. The result is checked before
     * it is returned — id, pubkey, kind, content, tags and `created_at`
     * must be exactly what was asked for and the signature must verify. A
     * signer that re-dates or alters what it signs (an external signer may
     * return a whole event of its own) comes back as
     * [ScheduleFailure.SignerChangedEvent] and is never sent.
     *
     * The lead-time check runs here, at the point of signing: 3 minutes or
     * less away, or 90 days or more, is [ScheduleFailure.BadPublishTime]
     * with no signer prompt.
     *
     * Never mine proof-of-work on an event headed here, and sign once: a
     * retry of [scheduleEvent] reuses this exact event.
     */
    suspend fun signForSchedule(
        signer: NostrSigner?,
        kind: Int,
        content: String,
        tags: List<List<String>>,
        publishAt: Long,
    ): ScheduleSignResult {
        if (signer == null) return ScheduleSignResult.Failed(ScheduleFailure.SignedOut)
        val now = nowSeconds()
        if (publishAt <= now + ScheduleWire.MIN_LEAD_SECONDS || publishAt >= now + ScheduleWire.MAX_LEAD_SECONDS) {
            return ScheduleSignResult.Failed(ScheduleFailure.BadPublishTime)
        }
        val expected = NostrEvent.createUnsigned(signer.pubkeyHex, kind, content, tags, createdAt = publishAt)
        val signed = try {
            signer.signEvent(kind = kind, content = content, tags = tags, createdAt = publishAt)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return ScheduleSignResult.Failed(ScheduleFailure.SignFailed)
        }
        val unchanged = signed.id == expected.id &&
            signed.pubkey == expected.pubkey &&
            signed.created_at == publishAt &&
            signed.kind == kind &&
            signed.content == content &&
            signed.tags == tags
        if (!unchanged || !verifyEventSignature(signed)) {
            return ScheduleSignResult.Failed(ScheduleFailure.SignerChangedEvent)
        }
        return ScheduleSignResult.Signed(signed)
    }

    /**
     * `POST /api/schedule` — schedule a signed event from [signForSchedule]
     * to the public relays (`relay_mode: "all"`). [relays] is the author's
     * own write relays, already filtered and capped by the caller; the
     * field is omitted when empty.
     *
     * Safe to call again with the SAME event after [ScheduleFailure.Network]
     * or [ScheduleFailure.Internal]: a 409 `already_scheduled` whose row is
     * pending, publishing or sent comes back as success. If the server
     * refuses the relay list (`bad_relays`), the request is sent once more
     * without it so the post still reaches the scheduler's fixed relays.
     */
    suspend fun scheduleEvent(
        signer: NostrSigner?,
        event: NostrEvent,
        relays: List<String> = emptyList(),
    ): ScheduleEventResult {
        if (signer == null) return ScheduleEventResult.Failed(ScheduleFailure.SignedOut)
        // The auth header's key is the caller's identity; an account switch
        // between signing and sending would be refused by the server anyway.
        if (event.pubkey != signer.pubkeyHex) return ScheduleEventResult.Failed(ScheduleFailure.PubkeyMismatch)

        val url = "$baseUrl/api/schedule"
        var sentRelays = relays
        var sent = scheduleSend(signer, "POST", url, ScheduleWire.buildScheduleBody(event, sentRelays))
        if (sent is ScheduleSent.Response && sentRelays.isNotEmpty() &&
            ScheduleWire.errorCode(sent.data) == "bad_relays"
        ) {
            sentRelays = emptyList()
            sent = scheduleSend(signer, "POST", url, ScheduleWire.buildScheduleBody(event, sentRelays))
        }
        return when (sent) {
            is ScheduleSent.Failure -> ScheduleEventResult.Failed(sent.failure)
            is ScheduleSent.Response -> ScheduleWire.mapScheduleResponse(sent.code, sent.data, event, sentRelays)
        }
    }

    /**
     * `GET /api/schedule[?status=…]` — the account's scheduled events,
     * newest publish time first (the server's order), at most 100. Rows
     * this client cannot read are skipped rather than failing the list.
     */
    suspend fun listScheduled(
        signer: NostrSigner?,
        status: ScheduleStatus? = null,
    ): ScheduleListResult {
        if (signer == null) return ScheduleListResult.Failed(ScheduleFailure.SignedOut)
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/schedule")
            .apply { if (status != null) addQueryParameter("status", status.wire) }
            .build()
        return when (val sent = scheduleSend(signer, "GET", url.toString(), bodyString = null)) {
            is ScheduleSent.Failure -> ScheduleListResult.Failed(sent.failure)
            is ScheduleSent.Response -> ScheduleWire.mapListResponse(sent.code, sent.data)
        }
    }

    /**
     * `DELETE /api/schedule/{id}` — cancel a pending scheduled event. A row
     * that was already cancelled counts as done;
     * [ScheduleFailure.NotCancellable] carries what happened instead
     * (publishing / sent / failed).
     */
    suspend fun cancelScheduled(signer: NostrSigner?, id: String): ScheduleCancelResult {
        if (signer == null) return ScheduleCancelResult.Failed(ScheduleFailure.SignedOut)
        // The id becomes a path segment; anything but an event id is not a row.
        if (!ScheduleWire.isEventId(id)) return ScheduleCancelResult.Failed(ScheduleFailure.NotFound)
        return when (val sent = scheduleSend(signer, "DELETE", "$baseUrl/api/schedule/$id", bodyString = null)) {
            is ScheduleSent.Failure -> ScheduleCancelResult.Failed(sent.failure)
            is ScheduleSent.Response -> ScheduleWire.mapCancelResponse(sent.code, sent.data, id)
        }
    }

    private sealed interface ScheduleSent {
        data class Response(val code: Int, val data: kotlinx.serialization.json.JsonObject) : ScheduleSent
        data class Failure(val failure: ScheduleFailure) : ScheduleSent
    }

    /**
     * One authenticated schedule request. Deliberately NOT routed through
     * [nip98Cache]: the schedule contract requires a freshly signed header
     * for every request, never a reused one. On 401 the request is sent
     * exactly once more with a newly signed header (the usual cause is a
     * header that aged past the verifier's 60 s behind a signer prompt).
     *
     * [url] may carry a query string; the signed `u` tag never does
     * ([Nip98.normalizeUrl]). A non-null [bodyString] is hashed into the
     * `payload` tag and sent byte for byte; GET and DELETE carry neither.
     */
    private suspend fun scheduleSend(
        signer: NostrSigner,
        method: String,
        url: String,
        bodyString: String?,
    ): ScheduleSent = withContext(Dispatchers.IO) {
        val first = scheduleSendOnce(signer, method, url, bodyString)
        if (first is ScheduleSent.Response && first.code == 401) {
            scheduleSendOnce(signer, method, url, bodyString)
        } else {
            first
        }
    }

    /** Sign a fresh header and issue the request once. Call only from `Dispatchers.IO`. */
    private suspend fun scheduleSendOnce(
        signer: NostrSigner,
        method: String,
        url: String,
        bodyString: String?,
    ): ScheduleSent {
        val authHeader = try {
            Nip98.authHeader(signer, method = method, url = url, bodyString = bodyString)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return ScheduleSent.Failure(ScheduleFailure.SignFailed)
        }
        val builder = Request.Builder().url(url).header("Authorization", authHeader)
        when (method) {
            "POST" -> builder.post(requireNotNull(bodyString).toRequestBody(jsonMediaType))
            "DELETE" -> builder.delete()
            else -> builder.get()
        }
        return try {
            client.newCall(builder.build()).execute().use { resp ->
                ScheduleSent.Response(resp.code, ScheduleWire.parseObject(resp.body?.string().orEmpty()))
            }
        } catch (_: java.io.IOException) {
            ScheduleSent.Failure(ScheduleFailure.Network)
        }
    }

    /** Single error/decode path. Call only from a `Dispatchers.IO` context. */
    private fun <T> execute(
        request: Request,
        deserializer: DeserializationStrategy<T>,
        httpClient: OkHttpClient = client,
    ): T {
        httpClient.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw ZapCookingApiException(resp.code, body)
            return json.decodeFromString(deserializer, body)
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://zap.cooking"

        /** Server-side `NOTE_TEXT_MAX_CHARS` — the client caps to match before signing. */
        internal const val NOTE_TEXT_MAX_CHARS = 1000

        /** The credit-invoice endpoint expects a body of exactly `{}`. */
        private const val EMPTY_JSON_BODY = "{}"

        private const val NETWORK_ERROR_MESSAGE =
            "Network error — check your connection and try again."

        private const val MEAL_PLAN_UNPARSEABLE_MESSAGE =
            "Cheffy could not finish that plan. Please try again."

        private const val MEAL_PLAN_NOT_MEMBER_FALLBACK =
            "Cheffy is available to Cook+ members."

        /** Signer declined or cancelled the NIP-98 approval (Amber). */
        internal const val CHEFFY_SIGN_FAILED_MESSAGE =
            "Cheffy needs your signer's approval to cook. Try again and approve the request."

        /** Server rejected the NIP-98 header even after the one silent re-sign. */
        internal const val CHEFFY_AUTH_REJECTED_MESSAGE =
            "Cheffy couldn't verify your key. Check your device clock and try again."

        /** Nourish: the signer declined, or the server rejected the signature (401). */
        internal const val NOURISH_NOT_SIGNED_MESSAGE =
            "That didn't go through because it wasn't signed. Try again when you're ready."

        /** Companion-scope decoder for the pure response-mapping helpers below. */
        private val lenientJson = Json { ignoreUnknownKeys = true }

        internal fun mapReportResponse(code: Int, body: String): ReportSaved = when {
            code == 429 -> ReportSaved.TOO_MANY
            code == 200 && decodeOrNull(ReportResponse.serializer(), body)?.ok == true -> ReportSaved.STORED
            else -> ReportSaved.NOT_STORED
        }

        private fun <T> decodeOrNull(deserializer: DeserializationStrategy<T>, body: String): T? =
            try {
                lenientJson.decodeFromString(deserializer, body)
            } catch (_: Exception) {
                null
            }

        /**
         * Map a `/api/zappy` response onto [CheffyResult]. Pure — unit-tested
         * against the server's real shapes. 403 → [CheffyResult.MembersOnly]
         * (the membership gate); 401 → a header rejected even after
         * [authedRaw]'s re-sign, surfaced with signer copy. The server
         * reports failures as `{ ok:false, error }` even on a 200, so the body
         * is parsed rather than trusting the status alone.
         */
        internal fun mapCheffyResponse(code: Int, body: String): CheffyResult {
            if (code == 403) return CheffyResult.MembersOnly
            if (code == 401) return CheffyResult.Error(CHEFFY_AUTH_REJECTED_MESSAGE)
            val obj = runCatching { lenientJson.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: return CheffyResult.Error("Cheffy could not respond.")
            val ok = obj["ok"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() } == "true"
            if (code !in 200..299 || !ok) {
                val msg = obj["error"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
                return CheffyResult.Error(msg ?: "Cheffy could not respond.")
            }
            val output = obj["output"]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }?.trim()
            if (output.isNullOrEmpty()) return CheffyResult.Error("Cheffy went quiet. Please try again.")
            return CheffyResult.Reply(output)
        }

        /**
         * Map a note-review response onto [NoteReviewResult]. Pure —
         * unit-tested against the server's real shapes. The typed `code`
         * in the body wins over the HTTP status; the status is the
         * fallback for bodies that fail to parse. `NOT_FOOD` and
         * `IMAGE_UNREADABLE` collapse into [NoteReviewResult.DeadEnd],
         * which deliberately carries no message: the UI must show a local
         * hedged line, never the server's text (which fires for CDN
         * fallback images on dead links too).
         */
        internal fun mapNoteReviewResponse(code: Int, body: String): NoteReviewResult {
            val resp = decodeOrNull(NoteReviewResponse.serializer(), body)
            if (code in 200..299 && resp != null && resp.ok) {
                val output = resp.output?.trim()
                if (!output.isNullOrEmpty()) {
                    return NoteReviewResult.Success(output, resp.creditsRemaining)
                }
                return NoteReviewResult.Error("Cheffy went quiet for a second. Please try again.")
            }
            return when (resp?.code) {
                "NOT_MEMBER" -> NoteReviewResult.NotMember
                "MEMBERSHIP_UNAVAILABLE" -> NoteReviewResult.MembershipUnavailable
                "RATE_LIMITED" -> NoteReviewResult.RateLimited(resp?.retryAfter)
                "NOT_FOOD", "IMAGE_UNREADABLE" -> NoteReviewResult.DeadEnd
                else -> when (code) {
                    403 -> NoteReviewResult.NotMember
                    503 -> NoteReviewResult.MembershipUnavailable
                    429 -> NoteReviewResult.RateLimited(resp?.retryAfter)
                    422 -> NoteReviewResult.DeadEnd
                    else -> NoteReviewResult.Error(
                        resp?.error ?: "Cheffy could not finish that one (HTTP $code)."
                    )
                }
            }
        }

        /**
         * Map a meal-plan response onto [MealPlanResult]. Pure.
         *
         * The body's typed `code` is read first; HTTP status is the
         * fallback for bodies that fail to parse. `no-candidates` is the
         * one code that picks its bucket regardless of status — 400 and
         * 422 otherwise share [MealPlanGeneration.GenerationValidationError]
         * and must be split by status. Server `error` strings pass
         * through as user-facing copy. There is no membership-unavailable
         * mapping: this endpoint fails open on a membership-service outage.
         */
        internal fun mapMealPlanResponse(code: Int, body: String): MealPlanResult {
            val resp = decodeOrNull(MealPlanApiResponse.serializer(), body)
            if (code in 200..299 && resp != null && resp.ok) {
                val meals = resp.plan?.meals
                if (meals != null) {
                    return MealPlanResult.Ok(meals.map { it.toGeneratedMeal() })
                }
                return MealPlanResult.Failed(resp.error ?: MEAL_PLAN_UNPARSEABLE_MESSAGE)
            }
            if (resp?.code == "no-candidates") {
                return MealPlanResult.NoCandidates(
                    resp.error ?: "No recipes were available to plan with.",
                )
            }
            val error = resp?.error
            return when (code) {
                401 -> MealPlanResult.SignInRequired
                403 -> MealPlanResult.MembersOnly(error ?: MEAL_PLAN_NOT_MEMBER_FALLBACK)
                429 -> MealPlanResult.RateLimited(resp?.retryAfter)
                400 -> MealPlanResult.InvalidRequest(
                    resp?.code.orEmpty(),
                    error ?: MEAL_PLAN_UNPARSEABLE_MESSAGE,
                )
                422 -> MealPlanResult.Rejected(
                    resp?.code.orEmpty(),
                    error ?: MEAL_PLAN_UNPARSEABLE_MESSAGE,
                )
                else -> MealPlanResult.Failed(error ?: MEAL_PLAN_UNPARSEABLE_MESSAGE)
            }
        }

        /**
         * Map an ask-photo (`purpose: "alt"`) response onto [AltTextResult].
         * Pure — unit-tested against the server's real shapes, same contract
         * as [mapNoteReviewResponse]: typed `code` wins over HTTP status.
         * The generated description is a draft — callers must put it in an
         * editable field, never publish it sight-unseen.
         */
        internal fun mapAltTextResponse(code: Int, body: String): AltTextResult {
            val resp = decodeOrNull(AltTextResponse.serializer(), body)
            if (code in 200..299 && resp != null && resp.ok) {
                val output = resp.output?.trim()
                if (!output.isNullOrEmpty()) {
                    return AltTextResult.Success(output)
                }
                return AltTextResult.Error("Cheffy went quiet for a second. Please try again.")
            }
            return when (resp?.code) {
                "NOT_MEMBER" -> AltTextResult.NotMember
                "MEMBERSHIP_UNAVAILABLE" -> AltTextResult.MembershipUnavailable
                "RATE_LIMITED" -> AltTextResult.RateLimited(resp?.retryAfter)
                "IMAGE_UNREADABLE" -> AltTextResult.ImageUnreadable
                else -> when (code) {
                    403 -> AltTextResult.NotMember
                    503 -> AltTextResult.MembershipUnavailable
                    429 -> AltTextResult.RateLimited(resp?.retryAfter)
                    422 -> AltTextResult.ImageUnreadable
                    else -> AltTextResult.Error(
                        resp?.error ?: "Cheffy could not describe that one (HTTP $code)."
                    )
                }
            }
        }

        /** Map a credit-invoice response onto [CreditInvoiceResult]. Pure. */
        internal fun mapCreditInvoiceResponse(code: Int, body: String): CreditInvoiceResult {
            val resp = decodeOrNull(CreditInvoiceResponse.serializer(), body)
            if (code in 200..299 && resp != null && resp.ok) {
                val invoiceId = resp.invoiceId
                val bolt11 = resp.bolt11
                val expiresAt = resp.expiresAt
                if (!invoiceId.isNullOrEmpty() && !bolt11.isNullOrEmpty() && expiresAt != null) {
                    return CreditInvoiceResult.Success(
                        invoiceId = invoiceId,
                        bolt11 = bolt11,
                        expiresAtMillis = expiresAt,
                    )
                }
            }
            return CreditInvoiceResult.Error(
                resp?.error ?: "Couldn't create an invoice (HTTP $code)."
            )
        }

        /**
         * Map a credit-status response onto [CreditStatusResult]. Pure. An
         * unknown `status` string maps to [CreditStatusResult.Error], NOT
         * to expired — per invariant 6 a check failure must never destroy
         * a potentially-paid invoice, and only a value the client
         * understands may drive that state machine.
         */
        internal fun mapCreditStatusResponse(code: Int, body: String): CreditStatusResult {
            val resp = decodeOrNull(CreditStatusResponse.serializer(), body)
            val status = when (resp?.status) {
                "paid" -> CreditStatus.PAID
                "pending" -> CreditStatus.PENDING
                "expired" -> CreditStatus.EXPIRED
                else -> null
            }
            if (code in 200..299 && resp != null && resp.ok && status != null) {
                return CreditStatusResult.Success(status, resp.balance ?: 0)
            }
            return CreditStatusResult.Error(
                resp?.error ?: "Couldn't check the invoice (HTTP $code)."
            )
        }

        /** Deserializer for the `/api/membership` keyed-map batch response. */
        internal val BATCH_MEMBERSHIP_SERIALIZER =
            MapSerializer(String.serializer(), PublicMembershipEntry.serializer())

        /**
         * Project the batch endpoint's per-pubkey entry onto the shared
         * [MembershipStatus] (the badge/banner UI only reads `isActive`). The
         * entry's `active` maps to `isActive`, and its top-level `tier` moves
         * under `member`. [lookupKey] is normalized to lowercase to match the
         * server-normalized map keys. A missing key (empty `{}` response, or the
         * pubkey simply absent) → an inactive status. Pure — unit-tested
         * against real-shape fixtures.
         */
        internal fun mapBatchMembership(
            byPubkey: Map<String, PublicMembershipEntry>,
            lookupKey: String,
        ): MembershipStatus {
            val key = lookupKey.lowercase()
            val entry = byPubkey[key]
                ?: return MembershipStatus(found = false, isActive = false)
            return MembershipStatus(
                found = true,
                isActive = entry.active,
                member = MembershipStatus.Member(
                    tier = entry.tier,
                    subscription_end = entry.expiresAt,
                ),
            )
        }
    }
}

/**
 * One entry in the `/api/membership` batch response
 * (`Record<pubkey, { active, tier, expiresAt? }>`). Distinct from
 * [MembershipStatus] because the batch endpoint uses `active`/top-level `tier`,
 * whereas `check-status` uses `isActive`/nested `member.tier`. Lenient defaults
 * so a partial entry never throws.
 */
@Serializable
internal data class PublicMembershipEntry(
    val active: Boolean = false,
    val tier: String? = null,
    val expiresAt: String? = null,
)

@Serializable
private data class ReportRequest(
    val pubkey: String,
    val eventId: String? = null,
    val reason: String,
    val details: String? = null,
    val app: String,
)

@Serializable
private data class ReportResponse(val ok: Boolean = false)

@Serializable
private data class CheckStatusRequest(val pubkey: String)

@Serializable
private data class ExtractUrlRequest(val url: String)

// No property defaults: the shared Json has encodeDefaults=false, so a
// defaulted `type` would be silently dropped from the wire body.
@Serializable
private data class ExtractImageRequest(val type: String, val imageData: String)

@Serializable
private data class ExtractTextRequest(val type: String, val textData: String)

/**
 * Outcome of the authenticated `/api/extract-recipe` call (image/text).
 * Mirrors [CheffyResult]/[NourishComputeResult], plus 401 → [SignInRequired]
 * (NIP-98 rejected — stale/invalid auth) distinct from 403 → [MembersOnly]
 * (valid auth, no active membership).
 */
sealed interface ExtractAuthedResult {
    data class Success(val recipe: NormalizedRecipe) : ExtractAuthedResult
    data object SignInRequired : ExtractAuthedResult
    data object MembersOnly : ExtractAuthedResult
    data class Error(val message: String) : ExtractAuthedResult
}

/**
 * `POST /api/nourish` request (concern 2.4b). Identity is NOT in the body: the
 * membership gate reads the signing pubkey from the NIP-98 header
 * ([ZapCookingApi.computeNourish]). recipePubkey/recipeDTag/contentHash let the server publish
 * the result to pantry for future viewers. contentHash = SHA-256 of the recipe
 * event's raw content (UTF-8), byte-exact with the server.
 */
@Serializable
data class NourishComputeRequest(
    val eventId: String,
    val title: String,
    val ingredients: List<String>,
    val tags: List<String>,
    val servings: String,
    val recipePubkey: String,
    val recipeDTag: String,
    val contentHash: String,
)

/** Outcome of [ZapCookingApi.computeNourish]. */
sealed interface NourishComputeResult {
    data class Success(val score: NourishScore) : NourishComputeResult
    /** 403 — the account isn't an active member. */
    object MembersOnly : NourishComputeResult
    data class Error(val message: String) : NourishComputeResult
}

/** Cheffy chat mode (concern 2.3). `chat` = conversation; `hungry` = "surprise me". */
enum class CheffyMode(val wire: String) { CHAT("chat"), HUNGRY("hungry") }

/** One prior turn in the stateless history the client re-sends each request. */
@Serializable
data class CheffyMessage(val role: String, val content: String)

/**
 * `POST /api/zappy` request (concern 2.3). Identity is NOT in the body: the
 * membership gate reads the signing pubkey from the NIP-98 `Authorization`
 * header ([ZapCookingApi.sendCheffy]), and the server ignores a body
 * `pubkey`. [messages] is the live thread (stateless — re-sent every
 * request; server keeps no session). For [CheffyMode.HUNGRY] the server
 * supplies its own prompt, so [prompt] is empty.
 */
@Serializable
data class CheffyRequest(
    val prompt: String,
    val mode: String,
    val messages: List<CheffyMessage>,
)

/** Outcome of [ZapCookingApi.sendCheffy]. Mirrors [NourishComputeResult]. */
sealed interface CheffyResult {
    data class Reply(val output: String) : CheffyResult
    /** 403 — the NIP-98-verified account isn't an active member. */
    object MembersOnly : CheffyResult
    /** Anything else, including a declined signer and a rejected header (401). */
    data class Error(val message: String) : CheffyResult
}

/** `/api/extract-recipe(/public)` response. Lenient — unknown keys ignored. */
@Serializable
data class ExtractRecipeResponse(
    val success: Boolean = false,
    val recipe: NormalizedRecipe? = null,
    val error: String? = null,
)

/**
 * The structured recipe the import endpoint returns — NOT markdown. Field
 * names match the server's `NormalizedRecipe` exactly (validated live). All
 * defaulted so a partial response never throws.
 */
@Serializable
data class NormalizedRecipe(
    val title: String = "",
    val summary: String = "",
    val chefsnotes: String = "",
    val preptime: String = "",
    val cooktime: String = "",
    val servings: String = "",
    val ingredients: List<String> = emptyList(),
    val directions: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val imageUrls: List<String> = emptyList(),
) {
    /**
     * Map to a [cooking.zap.app.nostr.RecipeParser.Recipe] for the read-only
     * import preview, reusing the recipe-detail rendering. Pure (unit-tested).
     * `id`/`author`/`dTag` are empty (not a published event); the missing
     * author means the preview shows no byline/date. Empty `imageUrls` →
     * `image` (the `images.firstOrNull()` cover) is null → no hero.
     */
    fun toRecipePreview(): cooking.zap.app.nostr.RecipeParser.Recipe =
        cooking.zap.app.nostr.RecipeParser.Recipe(
            id = "",
            author = "",
            dTag = "",
            title = title.ifBlank { null },
            images = imageUrls,
            summary = summary.ifBlank { null },
            publishedAt = 0L,
            hashtags = tags,
            categories = emptyList(),
            content = cooking.zap.app.nostr.RecipeParser.contentFromLines(
                chefNotes = chefsnotes.ifBlank { null },
                details = cooking.zap.app.nostr.RecipeParser.RecipeDetails(
                    prepTime = preptime.ifBlank { null },
                    cookTime = cooktime.ifBlank { null },
                    servings = servings.ifBlank { null },
                ),
                ingredientLines = ingredients,
                directionLines = directions,
                additionalMarkdown = null,
            ),
        )
}

/**
 * Response for both `/api/membership` (public) and
 * `/api/membership/check-status`. Lenient by design — the public and
 * owner shapes differ, and unknown keys are ignored for forward-compat.
 * [owner] is true only when the server verified a NIP-98 signature from
 * the queried pubkey itself.
 */
@Serializable
data class MembershipStatus(
    val found: Boolean = false,
    val isActive: Boolean = false,
    val isExpired: Boolean? = null,
    val owner: Boolean = false,
    val member: Member? = null,
    val error: String? = null,
) {
    @Serializable
    data class Member(
        val pubkey: String? = null,
        val tier: String? = null,
        val status: String? = null,
        val subscription_end: String? = null,
        val subscription_start: String? = null,
        val payment_method: String? = null,
    )
}

/** Non-2xx response from the zap.cooking backend. */
class ZapCookingApiException(val code: Int, val body: String) :
    Exception("zap.cooking API error $code: $body")

/**
 * The site's block lists (`GET /api/reads/moderation`), without its keywords and article
 * addresses, which don't apply to comments. No defaults on purpose: an answer without
 * these lists is a failure, not an empty list.
 */
@Serializable
data class BlockLists(val blockedPubkeys: List<String>, val blockedEventIds: List<String>)

// --- Weekly new-recipe stats (`GET /api/pantry/recipes-by-week`) ---

/**
 * `{ "weeks": [...], "timezone": "UTC", "week_start_day": "monday" }`.
 *
 * `weeks` defaults to empty so the error bodies (`{ "error": "recipe stats
 * unavailable" }`) and an unexpected `{}` decode to "no data" instead of
 * throwing — and the shared [Json] `ignoreUnknownKeys` is load-bearing here,
 * not merely defensive: the live response carries `timezone` and
 * `week_start_day` alongside `weeks` (verified against the live endpoint).
 */
@Serializable
data class RecipesByWeekResponse(val weeks: List<RecipeWeek> = emptyList())

/**
 * One weekly bucket. [weekStart] is the ISO date of the week's Monday in UTC;
 * [count] is the number of recipes published in that week.
 *
 * **The counted set is not the recipe feed's set.** The server counts kinds
 * 30023 + 35000 on the Pantry members relay only, whereas the feed reads
 * `kinds:[30023]` tagged `#t zapcooking`/`nostrcooking` across
 * [cooking.zap.app.relay.RelayConfig.ARTICLES_RELAYS] ∪ the indexer/default
 * read relays — a union that does NOT include Pantry. The two sets overlap;
 * neither contains the other. Any UI built on this must therefore avoid copy
 * implying "new recipes in this feed."
 */
@Serializable
data class RecipeWeek(
    @SerialName("week_start") val weekStart: String = "",
    val count: Int = 0,
)

// --- Cheffy Note Review types (CHEFFY_NOTE_REVIEW_PLAN.md, Phase 1) ---

/** Note-review draft mode. Wire values match the web contract exactly. */
enum class NoteReviewMode(val wire: String) { COMMENT("comment"), RECIPE("recipe") }

/**
 * Outcome of [ZapCookingApi.requestNoteReview]. Mirrors the server's typed
 * failures; the UI phase machine (Phase 2) maps these onto modal phases.
 */
sealed interface NoteReviewResult {
    /**
     * A draft was produced. [creditsRemaining] is present only when a
     * purchased credit was spent (display only — the server is the sole
     * spend accountant).
     */
    data class Success(val output: String, val creditsRemaining: Int? = null) : NoteReviewResult

    /** 403 `NOT_MEMBER` — render the membership/21-sats card. */
    data object NotMember : NoteReviewResult

    /**
     * 503 `MEMBERSHIP_UNAVAILABLE` — the endpoint fails CLOSED on a
     * membership-service outage (deviation D5). Render as a retryable
     * "try again shortly" state, NEVER as an upsell.
     */
    data object MembershipUnavailable : NoteReviewResult

    /** 429 — per-pubkey budget (8/hour, 30/day; regenerates share it). */
    data class RateLimited(val retryAfterSeconds: Int? = null) : NoteReviewResult

    /**
     * 422 `NOT_FOOD` / `IMAGE_UNREADABLE`, collapsed: the UI treats them
     * identically and shows a local hedged line — this type carries no
     * message by design so the server's text can never leak through.
     */
    data object DeadEnd : NoteReviewResult

    /** The signer declined/cancelled — a user choice, not an error. */
    data object SignFailed : NoteReviewResult

    data class Error(val message: String) : NoteReviewResult
}

/** Outcome of [ZapCookingApi.requestCreditInvoice]. */
sealed interface CreditInvoiceResult {
    /** [expiresAtMillis] is a ms-epoch timestamp (server contract). */
    data class Success(
        val invoiceId: String,
        val bolt11: String,
        val expiresAtMillis: Long,
    ) : CreditInvoiceResult

    /** The signer declined/cancelled — a user choice, not an error. */
    data object SignFailed : CreditInvoiceResult

    data class Error(val message: String) : CreditInvoiceResult
}

/** Wire status of a credit invoice, per the credit-status endpoint. */
enum class CreditStatus { PAID, PENDING, EXPIRED }

/**
 * Outcome of [ZapCookingApi.requestAltText] (ask-photo, `purpose: "alt"`).
 * The success text is a DRAFT for the editor's editable field — never
 * auto-published sight-unseen (alt-text handoff §4).
 */
sealed interface AltTextResult {
    data class Success(val description: String) : AltTextResult

    /** 403 `NOT_MEMBER` — the editor renders the Cook+ upsell. */
    data object NotMember : AltTextResult

    /** 503 `MEMBERSHIP_UNAVAILABLE` — retryable outage, never an upsell. */
    data object MembershipUnavailable : AltTextResult

    /** 429 — per-pubkey budget shared with note review (8/hour, 30/day). */
    data class RateLimited(val retryAfterSeconds: Int? = null) : AltTextResult

    /** 422 `IMAGE_UNREADABLE` — no message by design; UI shows a local line. */
    data object ImageUnreadable : AltTextResult

    /** The signer declined/cancelled — a user choice, not an error. */
    data object SignFailed : AltTextResult

    data class Error(val message: String) : AltTextResult
}

/**
 * Outcome of [ZapCookingApi.checkCreditStatus]. Callers must treat
 * [SignFailed]/[Error] as "check failed → keep the invoice" (invariant 6),
 * never as expired.
 */
sealed interface CreditStatusResult {
    data class Success(val status: CreditStatus, val balance: Int) : CreditStatusResult

    /** The signer declined/cancelled the poll's auth sign — stop polling, keep the invoice. */
    data object SignFailed : CreditStatusResult

    data class Error(val message: String) : CreditStatusResult
}

// No property defaults on required fields: the shared Json has
// encodeDefaults=false, so optional-null fields are omitted from the wire
// body exactly like the web client's `noteText?`/`noteId?`.
@Serializable
private data class NoteReviewRequest(
    val imageUrl: String,
    val mode: String,
    val noteText: String? = null,
    val noteId: String? = null,
)

/** `{ ok, output, creditsRemaining?, error?, code?, retryAfter? }` — lenient. */
@Serializable
private data class NoteReviewResponse(
    val ok: Boolean = false,
    val output: String? = null,
    val creditsRemaining: Int? = null,
    val error: String? = null,
    val code: String? = null,
    val retryAfter: Int? = null,
)

/** `{ image, purpose }` — purpose "alt" selects the neutral describer. */
@Serializable
private data class AltTextRequest(
    val image: String,
    val purpose: String,
)

/** `{ ok, output?, error?, code?, retryAfter? }` — lenient. */
@Serializable
private data class AltTextResponse(
    val ok: Boolean = false,
    val output: String? = null,
    val error: String? = null,
    val code: String? = null,
    val retryAfter: Int? = null,
)

/** `{ ok, invoiceId, bolt11, expiresAt }` — expiresAt is ms epoch. Lenient. */
@Serializable
private data class CreditInvoiceResponse(
    val ok: Boolean = false,
    val invoiceId: String? = null,
    val bolt11: String? = null,
    val expiresAt: Long? = null,
    val error: String? = null,
    val code: String? = null,
)

/** `{ ok, status, balance }` — lenient. */
@Serializable
private data class CreditStatusResponse(
    val ok: Boolean = false,
    val status: String? = null,
    val balance: Int? = null,
    val error: String? = null,
)
