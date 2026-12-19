package app.localdrop

import java.net.URI

/**
 * Pure rules for the two v2.3 job kinds that do not go through yt-dlp's
 * normal format selection:
 *
 *  - TikTok photo posts (منشور صور): yt-dlp's TikTok extractor has no image
 *    carousel support. A `/photo/` link fails with "Unsupported URL" and the
 *    `/video/` form of the same post returns only the sound. The images live
 *    in the post page's rehydration JSON, so the app fetches them itself and
 *    assembles an MP4 slideshow with the bundled FFmpeg.
 *  - Converting a video already on the device to MP3 with FFmpeg.
 *
 * Kept free of Android and org.json types so it stays unit-testable on the JVM.
 */
object MediaRules {
    /** Download.selector sentinel: assemble a TikTok photo post into MP4. */
    const val SLIDESHOW_SELECTOR = "slideshow"
    /** Download.selector sentinel: convert a picked on-device video to MP3. */
    const val LOCAL_MP3_SELECTOR = "local-mp3"

    private fun hostOf(url: String): String? =
        runCatching { URI(url).host?.lowercase() }.getOrNull()

    fun isTikTokHost(url: String): Boolean {
        val host = hostOf(url) ?: return false
        return host == "tiktok.com" || host.endsWith(".tiktok.com")
    }

    /** True for a canonical TikTok photo-post link (…/@user/photo/<id>),
     *  with or without share parameters (?_r=1&_t=…). */
    fun isPhotoPostUrl(url: String): Boolean {
        if (!isTikTokHost(url)) return false
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        return path.split('/').contains("photo")
    }

    /** True for a TikTok share/short link whose post kind is hidden until
     *  the redirect resolves: vm./vt. subdomains and tiktok.com/t/… paths. */
    fun isShortLink(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (!isTikTokHost(url)) return false
        if (host == "vm.tiktok.com" || host == "vt.tiktok.com") return true
        val segments = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
        return segments.firstOrNull() == "t"
    }

    /** The /video/ form of a photo-post link: yt-dlp accepts it and returns
     *  the post's sound; the page itself carries the image list. Share
     *  parameters are dropped so the canonical form is clean. Non-photo
     *  links pass through untouched. */
    fun videoUrl(url: String): String {
        if (!isPhotoPostUrl(url)) return url
        val uri = runCatching { URI(url) }.getOrNull() ?: return url.replace("/photo/", "/video/")
        val path = uri.path.split('/').joinToString("/") { if (it == "photo") "video" else it }
        return runCatching {
            URI(uri.scheme?.lowercase() ?: "https", null, uri.host?.lowercase(),
                -1, path, null, null).toASCIIString()
        }.getOrDefault(url.replace("/photo/", "/video/"))
    }

    /** True when yt-dlp rejected the link outright instead of inspecting
     *  it — the signature of a photo post reached through a short link. */
    fun looksUnsupported(message: String?): Boolean =
        message.orEmpty().contains("unsupported url", ignoreCase = true)

    /** Whether a failed TikTok inspection should be retried as a photo
     *  post: yt-dlp said "Unsupported URL", or its error printed the
     *  canonical /photo/ URL it landed on after the redirect. */
    fun needsPhotoRescue(url: String, message: String?): Boolean =
        isTikTokHost(url) && (looksUnsupported(message) || photoUrlInError(message.orEmpty()) != null)

    /** Ordered, de-duplicated canonical candidates for the photo-post
     *  rescue: the /photo/ URL recovered from yt-dlp's error first, then
     *  the redirect-resolved URL, then the original link. TikTok hosts
     *  only — a stray URL in an error message must never be fetched. */
    fun canonicalCandidates(original: String, errorMessage: String?, resolved: String?): List<String> =
        listOfNotNull(photoUrlInError(errorMessage.orEmpty()), resolved, original)
            .filter { isTikTokHost(it) }
            .distinct()

    private val PHOTO_URL_IN_TEXT =
        Regex("""https?://(?:[a-z0-9-]+\.)*tiktok\.com/[^\s<>"']*?/photo/[^\s<>"']*""", RegexOption.IGNORE_CASE)

    /** Short links (vm.tiktok.com, tiktok.com/t/…) redirect to the /photo/
     *  URL, which yt-dlp then rejects as unsupported and prints in its error.
     *  Recover that canonical URL so the slideshow path can take over. */
    fun photoUrlInError(message: String): String? =
        PHOTO_URL_IN_TEXT.find(message)?.value?.trimEnd('.', ',', ')', ']', ';')

    /** Seconds each slideshow image stays on screen: an equal share of the
     *  sound's duration, or a fixed 3s when there is no sound. Never so
     *  short that FFmpeg drops frames entirely. */
    fun perImageSeconds(audioSeconds: Double, imageCount: Int): Double {
        if (imageCount <= 0) return 3.0
        if (audioSeconds <= 0) return 3.0
        return (audioSeconds / imageCount).coerceAtLeast(0.4)
    }

    /** Slideshow canvas: the first image's size, made even for H.264/yuv420p
     *  and capped so a huge source image cannot blow up encode time/memory. */
    fun canvasSize(width: Int, height: Int): Pair<Int, Int> {
        var w = width.coerceAtLeast(2)
        var h = height.coerceAtLeast(2)
        val longest = maxOf(w, h)
        if (longest > 1920) {
            val scale = 1920.0 / longest
            w = (w * scale).toInt().coerceAtLeast(2)
            h = (h * scale).toInt().coerceAtLeast(2)
        }
        if (w % 2 != 0) w -= 1
        if (h % 2 != 0) h -= 1
        return w.coerceAtLeast(2) to h.coerceAtLeast(2)
    }

    /** History title for a picked on-device video: display name minus its
     *  extension, with a plain fallback for unnamed files. */
    fun localTitle(displayName: String): String =
        displayName.substringBeforeLast(".").trim().ifBlank { "فيديو من الجهاز" }

    private val FFMPEG_TIME = Regex("""time=(\d+):(\d{2}):(\d{2}(?:\.\d+)?)""")

    /** Elapsed output seconds from an FFmpeg stats line ("time=00:01:23.45"),
     *  or null when the line carries no timestamp. */
    fun ffmpegTimeSeconds(line: String): Double? {
        val m = FFMPEG_TIME.find(line) ?: return null
        val (h, min, s) = m.destructured
        return h.toDouble() * 3600 + min.toDouble() * 60 + s.toDouble()
    }
}
