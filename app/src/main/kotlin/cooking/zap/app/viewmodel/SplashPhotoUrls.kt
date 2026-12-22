package cooking.zap.app.viewmodel

import cooking.zap.app.repo.MuteRepository

private val IMAGE_URL_REGEX = Regex(
    """https?://\S+\.(?:jpg|jpeg|png)(?:[?#]\S*)?""",
    RegexOption.IGNORE_CASE
)

private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "avif")

/** The file extension of a link's path in lower case, or null when it has none. */
private fun extensionOf(url: String): String? = url
    .substringBefore('#').substringBefore('?')
    .substringAfter("://")
    .substringAfter('/', "")
    .substringAfterLast('/')
    .substringAfterLast('.', "")
    .lowercase()
    .takeIf { it.isNotEmpty() }

/**
 * True only when the type or the extension says this is a picture and neither says otherwise.
 * A link with neither is not used: a missing background photo costs nothing, and a video would be
 * downloaded whole.
 */
internal fun isSplashPhoto(url: String, mimeType: String? = null): Boolean {
    val mimeIsImage = mimeType?.trim()?.takeIf { it.isNotEmpty() }?.startsWith("image/", ignoreCase = true)
    val extensionIsImage = extensionOf(url)?.let { it in IMAGE_EXTENSIONS }
    return mimeIsImage != false && extensionIsImage != false && (mimeIsImage == true || extensionIsImage == true)
}

/** The pictures a food note offers the sign-in screen: its `imeta` and `image` tags, then links in its text. */
internal fun splashPhotoUrls(tags: List<List<String>>, content: String, author: String = ""): List<String> {
    // This screen reads relays on its own connection, before anyone is signed in.
    if (MuteRepository.isAppBlocked(author)) return emptyList()
    val fromTags = tags.mapNotNull { tag ->
        when (tag.firstOrNull()) {
            "imeta" -> {
                fun field(name: String) = tag.drop(1).firstOrNull { it.startsWith("$name ") }?.substringAfter(' ')?.trim()
                field("url")?.takeIf { isSplashPhoto(it, field("m")) }
            }
            "image" -> tag.getOrNull(1)?.takeIf { isSplashPhoto(it) }
            else -> null
        }
    }
    val fromText = IMAGE_URL_REGEX.findAll(content).map { it.value }.filter { isSplashPhoto(it) }
    return fromTags + fromText
}

/**
 * The saved list, keeping only links that name a picture file. Older versions saved videos here,
 * and this is what lets those phones recover.
 */
internal fun splashPhotosFromCache(saved: String?): List<String> =
    saved.orEmpty().split("\n").filter { it.isNotBlank() && isSplashPhoto(it) }
