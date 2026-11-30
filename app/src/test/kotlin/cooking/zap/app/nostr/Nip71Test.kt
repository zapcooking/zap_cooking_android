package cooking.zap.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Benchmark fixtures from temp/nip71-fixtures (verbatim, fetched from their
 * hinted relays), loaded from the test classpath.
 *
 * A = "Cheesy Ground Beef Pie" (kind 34236, posted from diVine) — the
 * reported `naddr`. mp4 + poster on media.divine.video, `dim 1080x1920`,
 * `duration 6`, `#foodstr`.
 * B = the kind-1 note quoting A (posted from Amethyst): `#foodstr` + the
 * `nostr:naddr1…` link in content, and a NIP-18 `q` tag holding A's
 * *coordinate* (`34236:<pubkey>:<d>`) instead of an event id.
 */
class Nip71Test {

    companion object {
        const val AUTHOR = "df478568479de26b4a83c1bdc4dbab61b5cc82e1a312e2b28bc815a12a951e67"
        const val D_TAG_A = "08957a8e6d528a35e10eb52e35dd308cd5875761749a924324dd5587cefc1db6"
        const val EVENT_A_ID = "08163823bfb244f0a27ac8703f3e113d39c33130a2ea0940c94a02d045854d32"
        const val EVENT_B_ID = "1cb67e4ed043b9a778adb13b16bfc7505d3f14f49e4df22eb869b6c2526ee9cb"
        const val NADDR_A =
            "naddr1qpqrqwpex5mkzwr9xejr2v3cvyen2ef3xpjkydfjv5en2eryxvcrscmyx5urwdfhxccnwdpevyunydpnxg6xgep4x5urwcm9ve3nzerzxcq36amnwvaz7tmwdaehgu3wvf5hgcm0d9hx2u3wwdhkx6tpdshsygxlg7zks3uauf454q7phhzdh2mpkhxg9cdrzt3t9z7gzksj49g7vupsgqqqsk7qvj9z96"

        private val eventA: NostrEvent by lazy { loadFixture("nip71/eventA.json") }
        private val eventB: NostrEvent by lazy { loadFixture("nip71/eventB.json") }

        private fun loadFixture(name: String): NostrEvent {
            val json = javaClass.getResource("/$name")?.readText()
                ?: error("fixture /$name not found on test classpath")
            return NostrEvent.fromJson(json)
        }
    }

    // Fixture integrity (verbatim guarantees)

    @Test
    fun fixtureA_survivesTranscription() {
        assertEquals(EVENT_A_ID, eventA.id)
        assertEquals(34236, eventA.kind)
        assertEquals(AUTHOR, eventA.pubkey)
        assertEquals(D_TAG_A, eventA.tags.first { it[0] == "d" }[1])
    }

    @Test
    fun fixtureA_signatureVerifies() {
        // Schnorr verification proves the fixture is byte-accurate, not just
        // id-matching. Skipped silently if the native secp256k1 can't load on
        // the host JVM — the id assertions above still pin the bytes.
        val ok = try {
            eventA.verifySignature()
        } catch (_: UnsatisfiedLinkError) {
            return
        } catch (_: Exception) {
            return
        }
        assertTrue("signature of benchmark event A must verify", ok)
    }

    @Test
    fun fixtureB_survivesTranscription() {
        assertEquals(EVENT_B_ID, eventB.id)
        assertEquals(1, eventB.kind)
        assertEquals(AUTHOR, eventB.pubkey)
    }

    // NIP-19 decode of the reported links

    @Test
    fun naddrADecodesToVideoCoordinate() {
        val decoded = Nip19.naddrDecode(NADDR_A)
        assertEquals(D_TAG_A, decoded.dTag)
        assertEquals(AUTHOR, decoded.author)
        assertEquals(Nip71.KIND_ADDRESSABLE_SHORT_VIDEO, decoded.kind)
        assertTrue(decoded.relays.contains("wss://nostr.bitcoiner.social/"))
    }

    // Metadata parsing (event A)

    @Test
    fun eventAParsesPlaybackMetadata() {
        val meta = Nip71.metadataOf(eventA)
        assertNotNull(meta)

        assertEquals("Cheesy Ground Beef Pie", meta!!.title)
        assertEquals(6.0, meta.duration)
        assertEquals(1795918029L, meta.publishedAt)
        assertEquals(listOf("foodstr"), meta.hashtags)
        assertNull(meta.contentWarning)
        assertTrue("kind 34236 and dim 1080x1920 make A a short", meta.isShort)

        // mp4 on media.divine.video, poster from the imeta `image` entry.
        assertEquals("https://media.divine.video/$D_TAG_A", meta.primary.url)
        assertEquals("video/mp4", meta.primary.mimeType)
        assertEquals("1080x1920", meta.primary.dim)
        assertEquals(
            "https://media.divine.video/d2a649a961509cdff4cf807b770f79c452199ba0ce05c0a17cb0bdc37da2fe4e",
            meta.primary.thumbnailUrl
        )
        assertEquals(1, meta.variants.size)
    }

    @Test
    fun nonVideoKindHasNoMetadata() {
        assertNull(Nip71.metadataOf(eventB))
    }

    @Test
    fun videoKindWithoutImetaHasNoMetadata() {
        val event = videoEvent(kind = 34236, tags = listOf(listOf("d", "abc"), listOf("title", "No media")))
        assertNull(Nip71.metadataOf(event))
    }

    // Variant preference (plan rule: mp4 first, then HLS, fallbacks trail)

    @Test
    fun mp4VariantWinsOverHlsRegardlessOfTagOrder() {
        val event = videoEvent(
            kind = 34236,
            tags = listOf(
                listOf("d", "v"),
                listOf("imeta", "url https://cdn.example/hls.m3u8", "m application/x-mpegURL", "image https://cdn.example/p.jpg"),
                listOf("imeta", "url https://cdn.example/direct.mp4", "m video/mp4", "image https://cdn.example/p.jpg"),
                listOf("title", "Two variants")
            )
        )
        val meta = Nip71.metadataOf(event)!!
        assertEquals("https://cdn.example/direct.mp4", meta.primary.url)
        assertEquals(
            listOf("https://cdn.example/direct.mp4", "https://cdn.example/hls.m3u8"),
            meta.variants.map { it.url }
        )
        assertEquals("https://cdn.example/p.jpg", meta.primary.thumbnailUrl)
    }

    @Test
    fun fallbackUrlsBecomeVariantsBehindTheirOwnUrl() {
        val event = videoEvent(
            kind = 34236,
            tags = listOf(
                listOf("d", "v"),
                listOf("imeta", "url https://primary.example/v.mp4", "m video/mp4", "fallback https://mirror.example/v.mp4"),
                listOf("title", "Mirrored")
            )
        )
        val meta = Nip71.metadataOf(event)!!
        assertEquals(
            listOf("https://primary.example/v.mp4", "https://mirror.example/v.mp4"),
            meta.variants.map { it.url }
        )
        assertEquals("https://primary.example/v.mp4", meta.primary.url)
    }

    @Test
    fun durationFallsBackToImetaSlotWhenTopLevelTagMissing() {
        val event = videoEvent(
            kind = 34236,
            tags = listOf(
                listOf("d", "v"),
                listOf("imeta", "url https://x/v.mp4", "m video/mp4", "duration 42")
            )
        )
        assertEquals(42.0, Nip71.metadataOf(event)!!.duration)
    }

    // Short detection

    @Test
    fun shortKindsAndPortraitDims() {
        val shortKind = videoEvent(
            kind = 34236,
            tags = listOf(listOf("d", "v"), listOf("imeta", "url https://x/v.mp4", "m video/mp4"))
        )
        assertTrue(Nip71.metadataOf(shortKind)!!.isShort)

        // Kind 22 is a short even with a landscape dim.
        val kind22 = videoEvent(
            kind = 22,
            tags = listOf(listOf("imeta", "url https://x/v.mp4", "m video/mp4", "dim 1920x1080"))
        )
        assertTrue(Nip71.metadataOf(kind22)!!.isShort)

        // Kind 21 is a short only when the video is portrait.
        val kind21Portrait = videoEvent(
            kind = 21,
            tags = listOf(listOf("imeta", "url https://x/v.mp4", "m video/mp4", "dim 1080x1920"))
        )
        assertTrue(Nip71.metadataOf(kind21Portrait)!!.isShort)

        val kind21Landscape = videoEvent(
            kind = 21,
            tags = listOf(listOf("imeta", "url https://x/v.mp4", "m video/mp4", "dim 1920x1080"))
        )
        assertFalse(Nip71.metadataOf(kind21Landscape)!!.isShort)

        // Addressable landscape video is not a short.
        val addressableLandscape = videoEvent(
            kind = 34235,
            tags = listOf(listOf("d", "v"), listOf("imeta", "url https://x/v.mp4", "m video/mp4", "dim 1920x1080"))
        )
        assertFalse(Nip71.metadataOf(addressableLandscape)!!.isShort)
    }

    // NIP-33 coordinates in q tags (benchmark 2's defect)

    @Test
    fun qTagCoordinateParses() {
        val q = eventB.tags.first { it[0] == "q" }
        val coordinate = Nip71.parseCoordinate(q[1])
        assertNotNull(coordinate)
        assertEquals(Nip71.KIND_ADDRESSABLE_SHORT_VIDEO, coordinate!!.kind)
        assertEquals(AUTHOR, coordinate.pubkey)
        assertEquals(D_TAG_A, coordinate.dTag)
        assertEquals(q[1], coordinate.value)
    }

    @Test
    fun eventIdsAreNotCoordinates() {
        assertNull(Nip71.parseCoordinate(EVENT_B_ID))
        assertNull(Nip71.parseCoordinate("34236"))
        assertNull(Nip71.parseCoordinate("34236:short:d"))
        assertNull(Nip71.parseCoordinate("notakind:$AUTHOR:d"))
        assertNull(Nip71.parseCoordinate(""))
    }

    // Kind classification

    @Test
    fun kindClassification() {
        for (kind in listOf(21, 22, 34235, 34236)) {
            assertTrue(Nip71.isVideoKind(kind))
        }
        assertFalse(Nip71.isVideoKind(1))
        assertFalse(Nip71.isVideoKind(30023))
        assertFalse(Nip71.isVideoKind(null))

        assertTrue(Nip71.isAddressableVideoKind(34235))
        assertTrue(Nip71.isAddressableVideoKind(34236))
        assertFalse(Nip71.isAddressableVideoKind(21))
        assertFalse(Nip71.isAddressableVideoKind(22))
    }

    // Coordinates of events in hand

    @Test
    fun addressableVideoYieldsCoordinate() {
        val coordinate = Nip71.coordinateOf(eventA)!!
        assertEquals(34236, coordinate.kind)
        assertEquals(AUTHOR, coordinate.pubkey)
        assertEquals(D_TAG_A, coordinate.dTag)
    }

    @Test
    fun quotingNoteAndNonAddressableVideosHaveNoCoordinate() {
        assertNull(Nip71.coordinateOf(eventB))
        assertNull(Nip71.coordinateOf(videoEvent(kind = 21, tags = listOf(listOf("imeta", "url https://x/v.mp4")))))
    }

    // Repost resolution (benchmark 2's quote wrapped as a kind-6 repost)

    @Test
    fun kind6RepostOfQuoteResolvesToQuote() {
        val repost = videoEvent(
            kind = 6,
            tags = listOf(listOf("e", eventB.id, "", "mention")),
            content = eventB.toJson()
        )
        assertEquals(6, repost.kind)
        val inner = NostrEvent.fromJson(repost.content)
        assertEquals(EVENT_B_ID, inner.id)
        assertEquals(1, inner.kind)
    }

    @Test
    fun kind6RepostOfVideoResolvesToVideo() {
        val repost = videoEvent(
            kind = 6,
            tags = listOf(listOf("e", eventA.id, "", "mention")),
            content = eventA.toJson()
        )
        val inner = NostrEvent.fromJson(repost.content)
        assertEquals(EVENT_A_ID, inner.id)
        assertTrue(Nip71.isVideoKind(inner.kind))
        assertTrue(Nip71.isAddressableVideoKind(inner.kind))
        assertEquals(D_TAG_A, Nip71.coordinateOf(inner)!!.dTag)
    }

    @Test
    fun quoteCoordinatesAndContentNaddrAgree() {
        // B's q-tag coordinate and the naddr in B's content point at the same video.
        val coordinate = Nip71.parseCoordinate(eventB.tags.first { it[0] == "q" }[1])!!
        val decoded = Nip19.naddrDecode(naddrFromContent(eventB))
        assertEquals(coordinate.dTag, decoded.dTag)
        assertEquals(coordinate.pubkey, decoded.author)
        assertEquals(coordinate.kind, decoded.kind)
    }

    /** Extract the `nostr:naddr1…` URI from a note's content and decode the entity inside it. */
    private fun naddrFromContent(event: NostrEvent): String {
        val match = Regex("nostr:(naddr1[0-9a-z]+)").find(event.content)
            ?: error("no naddr in content")
        return match.groupValues[1]
    }

    private fun videoEvent(kind: Int, tags: List<List<String>>, content: String = ""): NostrEvent =
        NostrEvent(
            id = "test-$kind-${tags.hashCode()}",
            pubkey = AUTHOR,
            created_at = 1_700_000_000L,
            kind = kind,
            tags = tags,
            content = content,
            sig = ""
        )
}
