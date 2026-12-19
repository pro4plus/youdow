package app.localdrop

import org.junit.Assert.*
import org.junit.Test

class MediaRulesTest {
    @Test fun detectsTikTokPhotoPostUrls() {
        assertTrue(MediaRules.isPhotoPostUrl("https://www.tiktok.com/@user/photo/7689250607613463829"))
        assertTrue(MediaRules.isPhotoPostUrl("https://m.tiktok.com/@user/photo/123?lang=ar"))
        assertFalse(MediaRules.isPhotoPostUrl("https://www.tiktok.com/@user/video/7689250607613463829"))
        // Short links hide the post kind until they redirect.
        assertFalse(MediaRules.isPhotoPostUrl("https://vm.tiktok.com/ZMabc123/"))
        // A /photo/ path on another host is not a TikTok photo post.
        assertFalse(MediaRules.isPhotoPostUrl("https://example.com/photo/123"))
        assertFalse(MediaRules.isPhotoPostUrl("https://tiktok.com.attacker.test/@user/photo/123"))
        assertFalse(MediaRules.isPhotoPostUrl("not a url"))
    }

    @Test fun swapsPhotoPathToVideoPath() {
        assertEquals(
            "https://www.tiktok.com/@user/video/7689250607613463829",
            MediaRules.videoUrl("https://www.tiktok.com/@user/photo/7689250607613463829"))
        // Non-photo links pass through untouched.
        assertEquals(
            "https://www.tiktok.com/@user/video/123",
            MediaRules.videoUrl("https://www.tiktok.com/@user/video/123"))
    }

    @Test fun recoversPhotoUrlFromExtractorError() {
        // What yt-dlp prints for a short link that redirects to a photo post.
        val error = "ERROR: Unsupported URL: https://www.tiktok.com/@some.user/photo/7689250607613463829"
        assertEquals("https://www.tiktok.com/@some.user/photo/7689250607613463829",
            MediaRules.photoUrlInError(error))
        assertNull(MediaRules.photoUrlInError("ERROR: Unsupported URL: https://example.com/photo/1"))
        assertNull(MediaRules.photoUrlInError("ERROR: Video unavailable"))
    }

    @Test fun detectsTikTokShortLinks() {
        // The exact link form that failed on the user's phone in v2.3.
        assertTrue(MediaRules.isShortLink("https://vt.tiktok.com/ZSGgJtCNU/"))
        assertTrue(MediaRules.isShortLink("https://vm.tiktok.com/ZMabc123/"))
        assertTrue(MediaRules.isShortLink("https://www.tiktok.com/t/ZTRabc123/"))
        assertFalse(MediaRules.isShortLink(
            "https://www.tiktok.com/@user9401805143695/photo/7702906132762856711?_r=1&_t=ZS-9CMx0YepMEm"))
        assertFalse(MediaRules.isShortLink("https://www.tiktok.com/@user/video/123"))
        assertFalse(MediaRules.isShortLink("https://example.com/t/abc"))
        assertFalse(MediaRules.isShortLink("not a url"))
    }

    @Test fun canonicalPhotoUrlFromShortLinkRedirect() {
        // vt.tiktok.com/ZSGgJtCNU/ 301-redirects to this canonical form.
        val canonical =
            "https://www.tiktok.com/@user9401805143695/photo/7702906132762856711?_r=1&_t=ZS-9CMx0YepMEm"
        assertTrue(MediaRules.isPhotoPostUrl(canonical))
        // The /video/ form drops share parameters for yt-dlp.
        assertEquals("https://www.tiktok.com/@user9401805143695/video/7702906132762856711",
            MediaRules.videoUrl(canonical))
    }

    @Test fun unsupportedTikTokLinkNeedsPhotoRescue() {
        val short = "https://vt.tiktok.com/ZSGgJtCNU/"
        // The exact failure the user saw: generic extractor, Unsupported URL.
        val error = "WARNING: [generic] Falling back on generic information extractor\n" +
            "ERROR: Unsupported URL: https://vt.tiktok.com/ZSGgJtCNU/"
        assertTrue(MediaRules.looksUnsupported(error))
        assertTrue(MediaRules.needsPhotoRescue(short, error))
        assertTrue(MediaRules.needsPhotoRescue("https://www.tiktok.com/t/ZTRabc/",
            "ERROR: Unsupported URL: https://www.tiktok.com/t/ZTRabc/"))
        // Other failures keep their own classification; no rescue.
        assertFalse(MediaRules.needsPhotoRescue(short, "ERROR: This video is private"))
        assertFalse(MediaRules.needsPhotoRescue("https://example.com/v/1",
            "ERROR: Unsupported URL: https://example.com/v/1"))
        assertFalse(MediaRules.looksUnsupported("ERROR: Video unavailable"))
        assertFalse(MediaRules.looksUnsupported(null))
    }

    @Test fun canonicalCandidatesAreOrderedAndTikTokOnly() {
        val short = "https://vt.tiktok.com/ZSGgJtCNU/"
        val canonical =
            "https://www.tiktok.com/@user9401805143695/photo/7702906132762856711?_r=1&_t=ZS-9CMx0YepMEm"
        // Error-recovered URL first, then redirect-resolved, then original.
        assertEquals(listOf(canonical, short),
            MediaRules.canonicalCandidates(short,
                "ERROR: Unsupported URL: $canonical", canonical))
        // No URL in the error: resolved canonical, then the short link.
        assertEquals(listOf(canonical, short),
            MediaRules.canonicalCandidates(short,
                "ERROR: Unsupported URL: $short", canonical))
        // Redirect resolution failed too: the original link is still tried
        // (fetching it follows the redirect at the HTTP layer).
        assertEquals(listOf(short),
            MediaRules.canonicalCandidates(short, "ERROR: Unsupported URL: $short", null))
        // A non-TikTok URL is never fetched as a candidate.
        assertEquals(listOf(short),
            MediaRules.canonicalCandidates(short, null, "https://example.com/photo/1"))
    }

    @Test fun splitsAudioDurationAcrossImages() {
        assertEquals(3.0, MediaRules.perImageSeconds(30.0, 10), 0.001)
        assertEquals(0.7, MediaRules.perImageSeconds(7.0, 10), 0.001)
        // No sound: fixed 3 seconds per image.
        assertEquals(3.0, MediaRules.perImageSeconds(0.0, 10), 0.001)
        assertEquals(3.0, MediaRules.perImageSeconds(-1.0, 4), 0.001)
        // Very short sound over many images still shows each one briefly.
        assertEquals(0.4, MediaRules.perImageSeconds(2.0, 35), 0.001)
        assertEquals(3.0, MediaRules.perImageSeconds(30.0, 0), 0.001)
    }

    @Test fun canvasIsEvenAndCapped() {
        assertEquals(1080 to 1920, MediaRules.canvasSize(1080, 1920))
        assertEquals(1078 to 1918, MediaRules.canvasSize(1079, 1919))
        // Oversized source is scaled down, aspect preserved, still even.
        val (w, h) = MediaRules.canvasSize(3000, 4000)
        assertEquals(1440 to 1920, w to h)
        assertEquals(2 to 2, MediaRules.canvasSize(0, 0))
    }

    @Test fun localTitleStripsExtension() {
        assertEquals("My Video", MediaRules.localTitle("My Video.mp4"))
        assertEquals("VID_2026", MediaRules.localTitle("VID_2026.MOV"))
        assertEquals("clip", MediaRules.localTitle("clip"))
        assertEquals("فيديو من الجهاز", MediaRules.localTitle(".mp4"))
        assertEquals("فيديو من الجهاز", MediaRules.localTitle(""))
    }

    @Test fun parsesFfmpegStatsTime() {
        assertEquals(83.45, MediaRules.ffmpegTimeSeconds(
            "frame= 1234 fps= 30 q=28.0 size=    1024kB time=00:01:23.45 bitrate= 100.5kbits/s speed=1.2x")!!, 0.001)
        assertEquals(3723.0, MediaRules.ffmpegTimeSeconds("time=01:02:03.00")!!, 0.001)
        assertNull(MediaRules.ffmpegTimeSeconds("Input #0, mov,mp4,m4a, from 'input.mp4':"))
        assertNull(MediaRules.ffmpegTimeSeconds(""))
    }
}
