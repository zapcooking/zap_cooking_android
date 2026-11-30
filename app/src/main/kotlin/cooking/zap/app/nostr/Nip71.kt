package cooking.zap.app.nostr

object Nip71 {
    const val KIND_VIDEO_HORIZONTAL = 21
    const val KIND_VIDEO_VERTICAL = 22

    data class VideoMeta(
        val url: String,
        val mimeType: String? = null,
        val dim: String? = null,
        val thumbnailUrl: String? = null,
        val duration: Int? = null,
        val thumbhash: String? = null,
        val blurhash: String? = null,
        val hash: String? = null,
        val fallback: List<String> = emptyList()
    )

    fun parseVideoMeta(event: NostrEvent): List<VideoMeta> {
        return event.tags.filter { it.firstOrNull() == "imeta" && it.size > 1 }
            .mapNotNull { tag ->
                val fields = mutableMapOf<String, String>()
                val fallbacks = mutableListOf<String>()
                for (i in 1 until tag.size) {
                    val part = tag[i]
                    val spaceIdx = part.indexOf(' ')
                    if (spaceIdx > 0) {
                        val key = part.substring(0, spaceIdx)
                        val value = part.substring(spaceIdx + 1)
                        if (key == "fallback") fallbacks.add(value)
                        else fields[key] = value
                    }
                }
                val url = fields["url"] ?: return@mapNotNull null
                VideoMeta(
                    url = url,
                    mimeType = fields["m"],
                    dim = fields["dim"],
                    thumbnailUrl = fields["image"],
                    duration = fields["duration"]?.toIntOrNull(),
                    thumbhash = fields["thumbhash"],
                    blurhash = fields["blurhash"],
                    hash = fields["x"],
                    fallback = fallbacks
                )
            }
    }

    fun buildVideoTags(
        title: String?,
        media: List<VideoMeta>,
        hashtags: List<String> = emptyList(),
        contentWarning: String? = null
    ): List<List<String>> {
        val tags = mutableListOf<List<String>>()
        if (!title.isNullOrBlank()) {
            tags.add(listOf("title", title))
        }
        for (entry in media) {
            val imetaParts = mutableListOf("imeta")
            imetaParts.add("url ${entry.url}")
            entry.mimeType?.let { imetaParts.add("m $it") }
            entry.dim?.let { imetaParts.add("dim $it") }
            entry.thumbnailUrl?.let { imetaParts.add("image $it") }
            entry.duration?.let { imetaParts.add("duration $it") }
            entry.thumbhash?.let { imetaParts.add("thumbhash $it") }
            entry.blurhash?.let { imetaParts.add("blurhash $it") }
            entry.hash?.let { imetaParts.add("x $it") }
            for (fb in entry.fallback) imetaParts.add("fallback $fb")
            tags.add(imetaParts)
        }
        for (hashtag in hashtags) {
            tags.add(listOf("t", hashtag))
        }
        contentWarning?.let { tags.add(listOf("content-warning", it)) }
        return tags
    }

    fun getTitle(event: NostrEvent): String? {
        return event.tags.firstOrNull { it.firstOrNull() == "title" && it.size > 1 }?.get(1)
    }

    fun isVideo(event: NostrEvent): Boolean = isVideoKind(event.kind)

    // Reading NIP-71 events (embeds, addressable video)

    // Two families: the regular media kinds above (whose imeta flows through
    // the NIP-92 gallery path), and the addressable variants (34235, 34236)
    // that diVine publishes — NIP-33 replaceable events keyed by
    // `kind:author:d`, with an often-empty `content` and `title` as the
    // display text.
    const val KIND_ADDRESSABLE_VIDEO = 34235
    const val KIND_ADDRESSABLE_SHORT_VIDEO = 34236

    val videoKinds: Set<Int> = setOf(
        KIND_VIDEO_HORIZONTAL, KIND_VIDEO_VERTICAL,
        KIND_ADDRESSABLE_VIDEO, KIND_ADDRESSABLE_SHORT_VIDEO
    )

    fun isVideoKind(kind: Int?): Boolean = kind != null && kind in videoKinds

    // The addressable variants only — the kinds an `naddr` / `q` coordinate
    // can name. Regular 21/22 carry no `d` tag and keep the note surfaces.
    fun isAddressableVideoKind(kind: Int?): Boolean =
        kind == KIND_ADDRESSABLE_VIDEO || kind == KIND_ADDRESSABLE_SHORT_VIDEO

    // NIP-33 coordinates

    data class Coordinate(val kind: Int, val pubkey: String, val dTag: String) {
        val value: String get() = "$kind:$pubkey:$dTag"
    }

    /**
     * Parse a NIP-33 coordinate (`"34236:<pubkey>:<d>"`) as carried by `q`
     * tags (NIP-18 allows a quote to name an addressable event by address)
     * and `a` tags. Anything that isn't `<int>:<64-hex>:<string>` — including
     * a plain 64-hex event id — returns null, so callers can treat ids and
     * coordinates differently.
     */
    fun parseCoordinate(raw: String): Coordinate? {
        val parts = raw.split(":")
        if (parts.size != 3) return null
        val kind = parts[0].toIntOrNull() ?: return null
        if (!parts[1].matches(HEX_64)) return null
        return Coordinate(kind = kind, pubkey = parts[1], dTag = parts[2])
    }

    /** The event's own coordinate; null for non-video kinds and for 21/22 posts without a `d` tag. */
    fun coordinateOf(event: NostrEvent): Coordinate? {
        if (!isVideoKind(event.kind)) return null
        val d = dTagOf(event)
        if (d.isEmpty()) return null
        return Coordinate(kind = event.kind, pubkey = event.pubkey, dTag = d)
    }

    fun dTagOf(event: NostrEvent): String =
        event.tags.firstOrNull { it.firstOrNull() == "d" && it.size > 1 }?.get(1) ?: ""

    // Playback metadata

    data class Variant(val url: String, val mime: String?, val isHls: Boolean)

    /**
     * Parsed playback metadata for a NIP-71 video event. `primary` is the
     * variant the player should use, carrying its imeta-derived poster /
     * blurhash / dimensions; `content` is often empty — `title` is the
     * display text.
     */
    data class VideoMetadata(
        val variants: List<Variant>,
        val primary: VideoMeta,
        val title: String?,
        val alt: String?,
        val duration: Double?,
        val publishedAt: Long,
        val hashtags: List<String>,
        val contentWarning: String?,
        val isShort: Boolean
    )

    /**
     * Parse a video event's playback metadata. Returns null for non-video
     * kinds and for events with no imeta at all — a bare content-URL video
     * is the NIP-92 path's job, not this.
     */
    fun metadataOf(event: NostrEvent): VideoMetadata? {
        if (!isVideoKind(event.kind)) return null
        val variants = imetaVariants(event.tags)
        if (variants.isEmpty()) return null

        // Preference order from the cross-client plan: mp4 / H.264 first,
        // then other direct video files, then HLS, then no-mime URLs. Stable
        // within a class so the author's imeta order survives, and `fallback`
        // entries trail their own tag's URL.
        val ranked = variants
            .withIndex()
            .sortedWith(compareBy({ variantClass(it.value.mime) }, { it.index }))
            .map { it.value }
        val primary = ranked.first()

        val metaMap = parseVideoMeta(event)
        val primaryMeta = metaMap.firstOrNull { it.url == primary.url }
            ?: VideoMeta(url = primary.url, mimeType = primary.mime)

        // "dim" is WxH; height > width means portrait — which also marks a
        // regular 21 as a short even when the kind says otherwise.
        val dimIsPortrait = primaryMeta.dim?.let { dim ->
            val w = dim.substringBefore('x').toIntOrNull() ?: return@let false
            val h = dim.substringAfter('x', "").toIntOrNull() ?: return@let false
            h > w
        } ?: false

        val duration = event.tags.firstOrNull { it.size >= 2 && it[0] == "duration" }
            ?.get(1)?.toDoubleOrNull()
            ?: imetaDurations(event.tags)[primary.url]

        return VideoMetadata(
            variants = ranked,
            primary = primaryMeta,
            title = firstTag(event, "title"),
            alt = firstTag(event, "alt"),
            duration = duration,
            publishedAt = event.tags.firstOrNull { it.size >= 2 && it[0] == "published_at" }
                ?.get(1)?.toLongOrNull()
                ?: event.created_at,
            hashtags = event.tags.filter { it.firstOrNull() == "t" && it.size > 1 }.map { it[1] },
            contentWarning = firstTag(event, "content-warning"),
            isShort = event.kind == KIND_VIDEO_VERTICAL ||
                event.kind == KIND_ADDRESSABLE_SHORT_VIDEO ||
                dimIsPortrait
        )
    }

    /** Walk imeta tags in tag order: one variant per imeta URL, plus one per `fallback` URL inside the same tag. */
    private fun imetaVariants(tags: List<List<String>>): List<Variant> {
        val out = mutableListOf<Variant>()
        for (tag in tags) {
            if (tag.firstOrNull() != "imeta") continue
            var url: String? = null
            var mime: String? = null
            val fallbacks = mutableListOf<String>()
            for (i in 1 until tag.size) {
                val entry = tag[i]
                when {
                    entry.startsWith("url ") -> url = entry.removePrefix("url ")
                    entry.startsWith("m ") -> mime = entry.removePrefix("m ")
                    entry.startsWith("fallback ") -> fallbacks.add(entry.removePrefix("fallback "))
                }
            }
            url?.let { out.add(Variant(url = it, mime = mime, isHls = isHls(mime))) }
            for (fallback in fallbacks) {
                out.add(Variant(url = fallback, mime = mime, isHls = isHls(mime)))
            }
        }
        return out
    }

    /** `duration <seconds>` inside an imeta, keyed by that imeta's URL. */
    private fun imetaDurations(tags: List<List<String>>): Map<String, Double> {
        val out = mutableMapOf<String, Double>()
        for (tag in tags) {
            if (tag.firstOrNull() != "imeta") continue
            var url: String? = null
            var duration: Double? = null
            for (i in 1 until tag.size) {
                val entry = tag[i]
                when {
                    entry.startsWith("url ") -> url = entry.removePrefix("url ")
                    entry.startsWith("duration ") -> duration = entry.removePrefix("duration ").toDoubleOrNull()
                }
            }
            if (url != null && duration != null) out[url] = duration
        }
        return out
    }

    private fun isHls(mime: String?): Boolean =
        mime != null && (mime.equals("application/x-mpegURL", ignoreCase = true) ||
            mime.equals("application/vnd.apple.mpegurl", ignoreCase = true))

    private fun variantClass(mime: String?): Int = when {
        mime == null -> 3
        isHls(mime) -> 2
        mime.startsWith("video/mp4", ignoreCase = true) ||
            mime.startsWith("video/quicktime", ignoreCase = true) -> 0
        mime.startsWith("video/", ignoreCase = true) -> 1
        else -> 3
    }

    private fun firstTag(event: NostrEvent, name: String): String? =
        event.tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)

    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")
}
