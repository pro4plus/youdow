package app.localdrop

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.ffmpeg.FFmpeg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request as NewPipeRequest
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** What a TikTok photo post page carries: the images yt-dlp throws away,
 *  plus the sound it would have returned on its own. */
private data class PhotoPost(
    val title: String,
    val thumbnail: String,
    val imageUrls: List<String>,
    val imageWidth: Int,
    val imageHeight: Int,
    val musicUrl: String,
    val musicDurationSec: Long,
)

class Extractor(private val context: Context) {
    // Keep updates from replacing the extractor while it is executing.
    private val lock = Mutex()
    private var initialized = false
    private val updatePrefs = context.getSharedPreferences("extractor_updates",Context.MODE_PRIVATE)
    private val mutableUpdateStatus = MutableStateFlow(updatePrefs.getString("status","سيُفحص تحديث الأداة تلقائيًا عند أول استخدام.")!!)
    val updateStatus = mutableUpdateStatus.asStateFlow()
    // FFmpeg child processes by job id, so pause/cancel can stop them the
    // same way YoutubeDL.destroyProcessById stops yt-dlp.
    private val ffmpegProcesses = ConcurrentHashMap<String, Process>()
    private val http = OkHttpClient.Builder()
        .connectTimeout(30,TimeUnit.SECONDS).readTimeout(60,TimeUnit.SECONDS).build()
    private fun status(text: String) {
        mutableUpdateStatus.value=text
        updatePrefs.edit().putString("status",text).apply()
    }
    private fun init() {
        if (initialized) return
        YoutubeDL.getInstance().init(context)
        FFmpeg.getInstance().init(context)
        NewPipe.init(object : Downloader() {
            val client = OkHttpClient.Builder().connectTimeout(30,TimeUnit.SECONDS)
                .readTimeout(45,TimeUnit.SECONDS).build()
            override fun execute(request: NewPipeRequest): Response {
                val b = okhttp3.Request.Builder().url(request.url())
                request.headers().forEach { (k,v) -> v.forEach { b.addHeader(k,it) } }
                val body = request.dataToSend()?.toRequestBody()
                    ?: if(request.httpMethod() in listOf("POST","PUT","PATCH")) ByteArray(0).toRequestBody() else null
                b.method(request.httpMethod(),body)
                return client.newCall(b.build()).execute().use {
                    Response(it.code,it.message,it.headers.toMultimap(),it.body?.string(),it.request.url.toString())
                }
            }
        })
        initialized = true
    }
    suspend fun update(): String = withContext(Dispatchers.IO) { lock.withLock {
        init()
        try { updateNightly() } catch(e: Exception) {
            status("تعذر تحديث الأداة: ${LinkRules.error(e)}")
            throw e
        }
    } }
    // Caller holds lock: never replace the executable during extraction or merging.
    private fun updateNightly(): String {
        updatePrefs.edit().putLong("attempt",System.currentTimeMillis()).apply()
        status("جارٍ فحص أحدث إصدار لأداة التنزيل…")
        val result=YoutubeDL.getInstance().updateYoutubeDL(context,YoutubeDL.UpdateChannel.NIGHTLY)
            ?: error("Extractor update returned no result")
        // Read the installed executable, rather than trusting a cached version preference.
        val request=YoutubeDLRequest(emptyList<String>()).apply { addOption("--version") }
        val version=YoutubeDL.getInstance().execute(request,"version-check").out.trim()
        require(version.isNotBlank()) { "Cannot verify extractor version" }
        val text=if(result == YoutubeDL.UpdateStatus.DONE) "تم تحديث أداة التنزيل: $version"
            else "أداة التنزيل محدثة: $version"
        updatePrefs.edit().putLong("success",System.currentTimeMillis()).apply()
        status(text)
        return text
    }
    private fun ensureUpdated() {
        if(!UpdatePolicy.due(System.currentTimeMillis(),updatePrefs.getLong("success",0),updatePrefs.getLong("attempt",0))) return
        try { updateNightly() } catch(e: Exception) {
            // Network outages must not stop use of a previously installed extractor.
            if(e is kotlinx.coroutines.CancellationException) throw e
            status("تعذر التحديث التلقائي؛ سنستخدم الإصدار الموجود ونحاول لاحقًا. ${LinkRules.error(e)}")
        }
    }
    suspend fun inspect(url: String): Preview = withContext(Dispatchers.IO) { lock.withLock {
        init()
        ensureUpdated()
        // Direct media file (CDN / direct mp4, mp3, ...): no extractor round-trip.
        if (LinkRules.isDirectMedia(url)) {
            val ext = url.substringBefore("?").substringAfterLast(".", "mp4").lowercase()
            val audioOnly = ext in setOf("mp3", "m4a", "aac", "ogg", "oga", "wav", "flac", "opus")
            val choices = if (audioOnly) listOf(
                Choice("bestaudio", "صوت · الصيغة الأصلية"),
                Choice("bestaudio", "صوت · MP3", true)
            ) else listOf(Choice("best", "ملف مباشر · ${ext.uppercase()}"))
            return@withLock Preview(url, LinkRules.directTitle(url), "", 0, choices, false)
        }
        // TikTok photo post: yt-dlp rejects /photo/ links and returns only
        // the sound for the /video/ form. Read the images from the page.
        if (MediaRules.isPhotoPostUrl(url)) {
            try {
                return@withLock inspectPhotoPost(url)
            } catch(e: Exception) {
                if(e is kotlinx.coroutines.CancellationException) throw e
                // Page unreadable (captcha, layout change): the sound alone
                // is still better than a dead end — and never the raw
                // "Unsupported URL" error yt-dlp gives for /photo/ links.
                try {
                    return@withLock inspectOnce(MediaRules.videoUrl(url))
                } catch(soundError: Exception) {
                    if(soundError is kotlinx.coroutines.CancellationException) throw soundError
                    throw IllegalStateException("تعذر قراءة منشور الصور من تيك توك.", soundError)
                }
            }
        }
        try {
            val p = inspectOnce(url)
            // Audio-only TikTok result = a photo post reached through its
            // /video/ link or a short link that resolved there. Upgrade it
            // to the slideshow when the page carries the images.
            if (MediaRules.isTikTokHost(url) && p.choices.all { it.selector == "bestaudio" }) {
                val canonical = resolveCanonical(url) ?: url
                try { return@withLock inspectPhotoPost(canonical) }
                catch(e: Exception) {
                    if(e is kotlinx.coroutines.CancellationException) throw e
                    // Keep the sound preview, but point it at the canonical
                    // /video/ URL: downloading MP3 from the short link
                    // would hit the same "Unsupported URL" failure.
                    return@withLock p.copy(url = MediaRules.videoUrl(canonical))
                }
            }
            p
        } catch(e: Exception) {
            if(e is kotlinx.coroutines.CancellationException) throw e
            // Photo post behind a short link (vm./vt.tiktok.com, /t/…):
            // yt-dlp followed the redirect to the /photo/ URL and rejected
            // it as unsupported. Resolve the redirect ourselves, read the
            // images from the page, and fall back to the sound alone —
            // the raw extractor error must never reach the user here.
            if (MediaRules.needsPhotoRescue(url, e.message)) {
                return@withLock rescuePhotoPost(url, e)
            }
            var lastError: Exception = e
            // "No formats" usually means the bundled extractor is outdated for
            // this site. Update it now and retry once, instead of telling the
            // user to update and inspect the link again by hand.
            if (LinkRules.needsExtractorRefresh(e)) {
                runCatching { updateNightly() }
                try {
                    return@withLock inspectOnce(url)
                } catch (retryError: Exception) {
                    if (retryError is kotlinx.coroutines.CancellationException) throw retryError
                    lastError = retryError
                }
            }
            val msg = lastError.message.orEmpty().lowercase()
            if (!LinkRules.youtube(url) || listOf("drm","private","login","sign in").any { it in msg }) throw lastError
            try { preview(url,fallbackInfo(url),true) }
            catch(fallbackError: Exception) {
                if(fallbackError is kotlinx.coroutines.CancellationException) throw fallbackError
                // Preserve both failures; the previous implementation lost the yt-dlp reason.
                throw IllegalStateException("yt-dlp: ${lastError.message}\nNewPipe: ${fallbackError.message}",lastError)
            }
        }
    } }

    // Caller holds lock.
    private fun inspectOnce(url: String): Preview {
        val r = base(url).apply { addOption("--dump-single-json"); addOption("--skip-download") }
        return preview(url, JSONObject(YoutubeDL.getInstance().execute(r, "inspect").out), false)
    }

    // ---- TikTok photo posts -------------------------------------------------

    /** Follow a TikTok share link's redirects and return the canonical URL
     *  it lands on (…/@user/photo/<id>?_r=1&_t=… for a photo post), or null
     *  when the redirect cannot be resolved. HEAD first so no page body is
     *  downloaded; some edges refuse HEAD, so GET is the fallback. */
    private fun resolveCanonical(url: String): String? {
        for (head in listOf(true, false)) {
            try {
                val builder = Request.Builder().url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept-Language", "en-US,en;q=0.9")
                if (head) builder.head()
                http.newCall(builder.build()).execute().use { response ->
                    val finalUrl = response.request.url.toString()
                    if (response.isSuccessful && MediaRules.isTikTokHost(finalUrl))
                        return finalUrl
                }
            } catch(e: Exception) {
                if(e is kotlinx.coroutines.CancellationException) throw e
            }
        }
        return null
    }

    /** yt-dlp rejected a TikTok link as unsupported: treat it as a photo
     *  post whatever form it arrived in. Try the slideshow from every
     *  canonical candidate, then the sound alone via the /video/ form.
     *  Worst case is a clear Arabic message, never the raw error. */
    private fun rescuePhotoPost(url: String, cause: Exception): Preview {
        val candidates = MediaRules.canonicalCandidates(url, cause.message, resolveCanonical(url))
        var lastError: Exception = cause
        for (candidate in candidates) {
            try {
                return inspectPhotoPost(candidate)
            } catch(e: Exception) {
                if(e is kotlinx.coroutines.CancellationException) throw e
                lastError = e
            }
        }
        for (candidate in candidates) {
            try {
                return inspectOnce(MediaRules.videoUrl(candidate))
            } catch(e: Exception) {
                if(e is kotlinx.coroutines.CancellationException) throw e
                lastError = e
            }
        }
        throw IllegalStateException("تعذر قراءة منشور الصور من تيك توك.", lastError)
    }

    private fun inspectPhotoPost(url: String): Preview {
        // A short link hides the canonical URL the MP3 choice and the
        // slideshow job need; resolve it before building the preview.
        val canonical = if (MediaRules.isShortLink(url)) resolveCanonical(url) ?: url else url
        val post = fetchPhotoPost(canonical, http)
        val choices = listOf(
            Choice(MediaRules.SLIDESHOW_SELECTOR, "فيديو صور · MP4"),
            Choice("bestaudio", "صوت · MP3", true),
        )
        return Preview(MediaRules.videoUrl(canonical), post.title, post.thumbnail,
            post.musicDurationSec, choices, false)
    }

    /** Fetch the post page and pull the image list + sound out of its
     *  rehydration JSON. The /video/ form of the URL is the one that carries
     *  imagePost; the /photo/ form is tried as a fallback. */
    private fun fetchPhotoPost(url: String, client: OkHttpClient): PhotoPost {
        val candidates = listOf(MediaRules.videoUrl(url), url).distinct()
        var lastError: Exception? = null
        for (candidate in candidates) {
            try {
                val html = getText(client, candidate)
                return parsePhotoPost(html)
            } catch(e: Exception) {
                if(e is kotlinx.coroutines.CancellationException) throw e
                lastError = e
            }
        }
        throw IllegalStateException("تعذر قراءة منشور الصور من تيك توك.", lastError)
    }

    private fun parsePhotoPost(html: String): PhotoPost {
        val marker = "__UNIVERSAL_DATA_FOR_REHYDRATION__"
        val at = html.indexOf(marker)
        require(at >= 0) { "rehydration data not found" }
        val jsonStart = html.indexOf('>', at) + 1
        val jsonEnd = html.indexOf("</script>", jsonStart)
        require(jsonStart > 0 && jsonEnd > jsonStart) { "rehydration data malformed" }
        val root = JSONObject(html.substring(jsonStart, jsonEnd))
        val item = findPhotoItem(root, 0) ?: error("imagePost not found")
        val imagePost = item.getJSONObject("imagePost")
        val images = imagePost.optJSONArray("images") ?: JSONArray()
        val urls = mutableListOf<String>()
        var width = 0
        var height = 0
        for (i in 0 until images.length()) {
            val image = images.optJSONObject(i) ?: continue
            val list = image.optJSONObject("imageURL")?.optJSONArray("urlList")
            val first = (0 until (list?.length() ?: 0))
                .mapNotNull { list?.optString(it)?.takeIf { u -> u.startsWith("http") } }
                .firstOrNull()
            if (first != null) {
                urls += first
                if (width == 0) {
                    width = image.optInt("imageWidth")
                    height = image.optInt("imageHeight")
                }
            }
        }
        require(urls.isNotEmpty()) { "photo post has no images" }
        val music = item.optJSONObject("music")
        val title = item.optString("desc").ifBlank { imagePost.optString("title") }
            .ifBlank { "منشور صور تيك توك" }
        val cover = item.optJSONObject("video")?.optString("cover").orEmpty()
        return PhotoPost(
            title = title,
            thumbnail = cover.ifBlank { urls.first() },
            imageUrls = urls,
            imageWidth = width,
            imageHeight = height,
            musicUrl = music?.optString("playUrl").orEmpty(),
            musicDurationSec = music?.optLong("duration") ?: 0,
        )
    }

    /** Depth-bounded search for the item object that owns imagePost, so a
     *  scope rename in TikTok's page JSON does not break extraction. */
    private fun findPhotoItem(node: Any?, depth: Int): JSONObject? {
        if (depth > 8) return null
        return when (node) {
            is JSONObject -> {
                val images = node.optJSONObject("imagePost")?.optJSONArray("images")
                if (images != null && images.length() > 0) node
                else node.keys().asSequence()
                    .firstNotNullOfOrNull { findPhotoItem(node.opt(it), depth + 1) }
            }
            is JSONArray -> (0 until node.length()).asSequence()
                .firstNotNullOfOrNull { findPhotoItem(node.opt(it), depth + 1) }
            else -> null
        }
    }

    private fun getText(client: OkHttpClient, url: String): String {
        val request = Request.Builder().url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code} for photo post page")
            response.body?.string() ?: error("Empty photo post page")
        }
    }

    private fun downloadToFile(client: OkHttpClient, url: String, target: File) {
        val request = Request.Builder().url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://www.tiktok.com/")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code} downloading $url")
            val body = response.body ?: error("Empty response downloading $url")
            target.outputStream().use { out -> body.byteStream().use { it.copyTo(out) } }
        }
        require(target.isFile && target.length() > 0) { "Downloaded file is empty: $url" }
    }

    /** OkHttp bound to the Wi-Fi network when Wi-Fi-only is on, so slideshow
     *  media cannot fall back to cellular the way yt-dlp's --source-address
     *  prevents it for normal downloads. */
    private fun mediaClient(): OkHttpClient {
        if (!context.app.store.wifiOnly) return http
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val wifi = cm.allNetworks.firstOrNull { network ->
            cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: error("Wi-Fi network required")
        return http.newBuilder()
            .socketFactory(wifi.socketFactory)
            // OkHttp 4.x Dns is a plain Kotlin interface: no SAM lambda.
            .dns(object : Dns {
                override fun lookup(hostname: String) =
                    wifi.getAllByName(hostname).toList()
            })
            .build()
    }

    private fun requireStillRunning(id: String) {
        if (context.app.store.get(id)?.status != Status.RUNNING)
            throw YoutubeDL.CanceledException()
    }

    /** Download the post's images and sound, then assemble an MP4 slideshow:
     *  every image shown for an equal share of the sound (3s each when the
     *  post has no usable sound). Caller holds lock. */
    private fun downloadSlideshow(d: Download, dir: File, onProgress: (Int) -> Unit): File {
        val client = mediaClient()
        val post = fetchPhotoPost(d.url, client)
        onProgress(5)
        val imageFiles = post.imageUrls.mapIndexed { index, imageUrl ->
            requireStillRunning(d.id)
            val temp = File(dir, "img-%03d.part".format(Locale.US, index))
            downloadToFile(client, imageUrl, temp)
            val named = File(dir, "img-%03d.%s".format(Locale.US, index, sniffImageExt(temp)))
            require(temp.renameTo(named)) { "Cannot stage slideshow image $index" }
            onProgress(5 + 35 * (index + 1) / post.imageUrls.size)
            named
        }
        // Sound: the page's own play URL first, yt-dlp's audio format as a
        // fallback, a silent slideshow last — the user still gets the video.
        var audioFile: File? = null
        if (post.musicUrl.startsWith("http")) {
            val target = File(dir, "audio.m4a")
            audioFile = runCatching { downloadToFile(client, post.musicUrl, target); target }
                .getOrNull()
        }
        if (audioFile == null) {
            requireStillRunning(d.id)
            audioFile = runCatching {
                // The job URL may still be a short link (blind download);
                // yt-dlp only accepts the canonical /video/ form.
                val canonical = if (MediaRules.isShortLink(d.url))
                    resolveCanonical(d.url) ?: d.url else d.url
                val r = base(MediaRules.videoUrl(canonical)).apply {
                    addOption("-f", "bestaudio/best")
                    addOption("-o", File(dir, "audio.%(ext)s").absolutePath)
                    addOption("--newline"); addOption("--progress")
                }
                YoutubeDL.getInstance().execute(r, d.id) { _, _, _ -> }
                dir.listFiles()?.firstOrNull { it.name.startsWith("audio.") && it.length() > 0 }
            }.getOrNull()
        }
        onProgress(45)
        val audioSeconds = audioFile?.let { probeDurationSec(it) }
            ?.takeIf { it > 0 } ?: post.musicDurationSec.toDouble()
        val perImage = MediaRules.perImageSeconds(audioSeconds, imageFiles.size)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            .also { BitmapFactory.decodeFile(imageFiles.first().absolutePath, it) }
        val (canvasW, canvasH) = MediaRules.canvasSize(
            if (bounds.outWidth > 0) bounds.outWidth else post.imageWidth,
            if (bounds.outHeight > 0) bounds.outHeight else post.imageHeight)
        // Concat demuxer: mixed image formats are fine, each entry carries
        // its display duration; the last file repeats (demuxer quirk).
        val listFile = File(dir, "slides.txt")
        listFile.writeText(buildString {
            imageFiles.forEach { file ->
                append("file '${file.name}'\n")
                append("duration %.3f\n".format(Locale.US, perImage))
            }
            append("file '${imageFiles.last().name}'\n")
        })
        val output = File(dir, "media.mp4")
        val filter = "scale=$canvasW:$canvasH:force_original_aspect_ratio=decrease," +
            "pad=$canvasW:$canvasH:(ow-iw)/2:(oh-ih)/2:black,setsar=1,fps=30,format=yuv420p"
        val args = mutableListOf("-y", "-f", "concat", "-safe", "0", "-i", listFile.absolutePath)
        val audio = audioFile
        if (audio != null) {
            args += listOf("-i", audio.absolutePath)
        } else {
            args += listOf("-f", "lavfi", "-i", "anullsrc=channel_layout=stereo:sample_rate=44100")
        }
        args += listOf("-vf", filter, "-c:v", "libx264", "-preset", "veryfast", "-crf", "20",
            "-c:a", "aac", "-b:a", "160k", "-shortest", "-movflags", "+faststart",
            output.absolutePath)
        val totalSeconds = if (audioFile != null && audioSeconds > 0)
            minOf(audioSeconds, perImage * imageFiles.size) else perImage * imageFiles.size
        runFfmpeg(d.id, dir, args, totalSeconds, 45, 54, onProgress)
        require(output.isFile && output.length() > 0) { "Slideshow assembly produced no file" }
        return output
    }

    private fun sniffImageExt(file: File): String {
        val head = ByteArray(12)
        val read = file.inputStream().use { it.read(head) }
        fun bytes(vararg values: Int) = values.indices.all { head[it] == values[it].toByte() }
        return when {
            read >= 3 && bytes(0xFF, 0xD8, 0xFF) -> "jpg"
            read >= 4 && bytes(0x89, 0x50, 0x4E, 0x47) -> "png"
            read >= 12 && String(head, 0, 4) == "RIFF" && String(head, 8, 4) == "WEBP" -> "webp"
            else -> "jpg"
        }
    }

    // ---- Convert an on-device video to MP3 ----------------------------------

    /** Copy the picked video into private staging, then extract its audio
     *  as MP3 with the bundled FFmpeg. Caller holds lock. */
    private fun convertLocal(d: Download, dir: File, onProgress: (Int) -> Unit): File {
        val uri = Uri.parse(d.url)
        val resolver = context.contentResolver
        var displayName = ""
        var size = -1L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    displayName = cursor.getString(0).orEmpty()
                    if (!cursor.isNull(1)) size = cursor.getLong(1)
                }
            }
        }
        val ext = displayName.substringAfterLast(".", "")
            .lowercase().takeIf { it.length in 2..5 }
            ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(resolver.getType(uri))
            ?: "mp4"
        val input = File(dir, "input.$ext")
        val source = resolver.openInputStream(uri)
            ?: throw IllegalStateException("تعذر فتح الفيديو المختار. اختره مجددًا من الجهاز.")
        source.use { stream ->
            input.outputStream().use { out ->
                val buffer = ByteArray(128 * 1024)
                var copied = 0L
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    copied += read
                    if (copied % (8 * 1024 * 1024) < buffer.size) requireStillRunning(d.id)
                    if (size > 0) onProgress((30 * copied / size).toInt().coerceIn(0, 30))
                }
            }
        }
        require(input.isFile && input.length() > 0) { "Copied video is empty" }
        onProgress(30)
        val retriever = MediaMetadataRetriever()
        val durationSec: Double = try {
            retriever.setDataSource(input.absolutePath)
            val hasAudio = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            if (!hasAudio)
                throw IllegalStateException("هذا الفيديو لا يحتوي على صوت يمكن استخراجه.")
            (retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) / 1000.0
        } finally {
            retriever.release()
        }
        val output = File(dir, "media.mp3")
        runFfmpeg(d.id, dir,
            listOf("-y", "-i", input.absolutePath, "-vn",
                "-codec:a", "libmp3lame", "-q:a", "2", output.absolutePath),
            durationSec, 30, 69, onProgress)
        require(output.isFile && output.length() > 0) { "MP3 conversion produced no file" }
        return output
    }

    private fun probeDurationSec(file: File): Double {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0) / 1000.0
        } catch (e: Exception) {
            0.0
        } finally {
            retriever.release()
        }
    }

    // ---- Bundled FFmpeg ------------------------------------------------------
    // The ffmpeg module only unpacks the binary for yt-dlp's postprocessing;
    // it exposes no execute API. Run the same binary yt-dlp runs
    // (nativeLibraryDir/libffmpeg.so) with the same LD_LIBRARY_PATH the
    // library computes in YoutubeDL.init, so behaviour matches merging/MP3
    // extraction that already works on the device.

    private fun runFfmpeg(id: String, dir: File, args: List<String>, totalSeconds: Double,
                          basePercent: Int, spanPercent: Int, onProgress: (Int) -> Unit) {
        val binary = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        require(binary.isFile) { "Bundled FFmpeg binary missing" }
        val packages = File(File(context.noBackupFilesDir, "youtubedl-android"), "packages")
        val libraryPath = listOf("python", "ffmpeg", "aria2c")
            .joinToString(":") { File(packages, "$it/usr/lib").absolutePath }
        val process = ProcessBuilder(listOf(binary.absolutePath) + args)
            .directory(dir)
            .redirectErrorStream(true)
            .apply {
                environment()["LD_LIBRARY_PATH"] = libraryPath
                environment()["TMPDIR"] = context.cacheDir.absolutePath
            }
            .start()
        ffmpegProcesses[id] = process
        val tail = ArrayDeque<String>()
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    tail.addLast(line)
                    if (tail.size > 60) tail.removeFirst()
                    if (totalSeconds > 0) {
                        MediaRules.ffmpegTimeSeconds(line)?.let { elapsed ->
                            val fraction = (elapsed / totalSeconds).coerceIn(0.0, 1.0)
                            onProgress(basePercent + (spanPercent * fraction).toInt())
                        }
                    }
                }
            }
            val exit = process.waitFor()
            if (exit != 0) throw IllegalStateException(
                "ffmpeg exited with code $exit\n" + tail.joinToString("\n"))
        } finally {
            ffmpegProcesses.remove(id, process)
        }
    }

    // org.json stays behind this boundary: FormatRules works on plain data.
    private fun entryOf(f: JSONObject) = FormatEntry(
        url = f.optString("url").takeIf { it.isNotEmpty() },
        manifestUrl = f.optString("manifest_url").takeIf { it.isNotEmpty() },
        hasFragments = (f.optJSONArray("fragments")?.length() ?: 0) > 0,
        hasDrm = f.optBoolean("has_drm"),
    )
    private fun preview(url: String, raw: JSONObject, fallback: Boolean): Preview {
        // Playlist / channel JSON carries entries instead of formats: inspect the
        // first video (downloads stay single-video; --no-playlist in base()).
        val j = raw.optJSONArray("entries")?.optJSONObject(0) ?: raw
        require(!j.optBoolean("has_drm")) { "DRM protected" }
        require(!j.optBoolean("is_live")) { "Unsupported live stream; try after the broadcast ends" }
        val formats = j.optJSONArray("formats") ?: JSONArray()
        val fs = (0 until formats.length()).map { formats.getJSONObject(it) }
            .filter { FormatRules.usable(entryOf(it)) }
            .toMutableList()
        // Single-format sources (direct file, generic extractor) expose one url.
        if (fs.isEmpty() && (j.optString("url").startsWith("http://") || j.optString("url").startsWith("https://"))) {
            fs += JSONObject().apply {
                put("format_id", "best"); put("url", j.optString("url"))
                put("ext", j.optString("ext", "mp4")); put("height", j.optInt("height", 0))
                put("vcodec", j.optString("vcodec", "unknown"))
                put("acodec", j.optString("acodec", "unknown"))
            }
        }
        val audio=fs.filter { it.optString("vcodec","none") == "none" && it.optString("acodec","none") != "none" }
        val choices=fs.filter { it.optString("vcodec","none") != "none" &&
            (it.optString("acodec","none") != "none" || audio.isNotEmpty()) }
            .sortedWith(compareByDescending<JSONObject> { it.optInt("height") }
                .thenBy { it.optString("protocol").contains("m3u8") }
                .thenByDescending { it.optDouble("fps",0.0) }).map { f ->
                val separate=f.optString("acodec","none") == "none"
                Choice(f.getString("format_id") + if(separate) "+bestaudio" else "",
                    "${f.optInt("height")}p · ${f.optString("ext")} · فيديو وصوت" +
                        if(separate) " (دمج)" else "", estimatedBytes=if(separate) 0 else
                            f.optLong("filesize",f.optLong("filesize_approx",0)))
            }.toMutableList()
        if(audio.isNotEmpty()) { choices += Choice("bestaudio","صوت · الصيغة الأصلية"); choices += Choice("bestaudio","صوت · MP3",true) }
        require(choices.isNotEmpty()) { "No downloadable formats available; update extractor" }
        return Preview(url,j.optString("title","Video"),j.optString("thumbnail"),j.optLong("duration"),choices,fallback)
    }
    private fun base(url: String) = YoutubeDLRequest(url).apply {
        // Single video, even for playlist links: the first video is inspected
        // and downloaded, the whole list is never pulled silently.
        addOption("--no-playlist"); addOption("--socket-timeout", 30)
        addOption("--retries", 10); addOption("--fragment-retries", 10)
        // Official yt-dlp EJS scripts run locally using the library's bundled QuickJS.
        if (LinkRules.youtube(url)) addOption("--remote-components", "ejs:github")
    }
    suspend fun download(d: Download, dir: File, onProgress: (Int)->Unit): File = withContext(Dispatchers.IO) { lock.withLock {
        init(); dir.mkdirs()
        // The two v2.3 job kinds run FFmpeg directly; everything else is the
        // yt-dlp path below, unchanged.
        when (d.selector) {
            MediaRules.SLIDESHOW_SELECTOR -> {
                try {
                    return@withLock downloadSlideshow(d, dir, onProgress)
                } catch(e: Exception) {
                    if(e is kotlinx.coroutines.CancellationException ||
                        e is YoutubeDL.CanceledException) throw e
                    // Blind download of a TikTok link that turned out to be
                    // a normal video (no imagePost on the page): download
                    // it the usual way instead of failing. A real photo
                    // post whose page is unreadable keeps the clear
                    // Arabic message from fetchPhotoPost.
                    val canonical = resolveCanonical(d.url) ?: d.url
                    if (MediaRules.isPhotoPostUrl(canonical) ||
                        context.app.store.get(d.id)?.status != Status.RUNNING) throw e
                    return@withLock downloadYtDlp(
                        d.copy(url = canonical, selector = "bestvideo+bestaudio/best", mp3 = false),
                        dir, onProgress)
                }
            }
            MediaRules.LOCAL_MP3_SELECTOR -> return@withLock convertLocal(d, dir, onProgress)
        }
        downloadYtDlp(d, dir, onProgress)
    } }

    // Caller holds lock.
    private fun downloadYtDlp(d: Download, dir: File, onProgress: (Int)->Unit): File {
        ensureUpdated()
        val sourceAddress = if(context.app.store.wifiOnly) {
            val cm=context.getSystemService(ConnectivityManager::class.java)
            val network=cm.activeNetwork ?: error("Network unavailable")
            check(cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) { "Wi-Fi network required" }
            cm.getLinkProperties(network)?.linkAddresses?.firstOrNull { it.address is java.net.Inet4Address }
                ?.address?.hostAddress ?: error("Wi-Fi IPv4 network required")
        } else null
        val r = if(d.fallback) {
            // Refresh expiring URLs on each attempt; stable format IDs retain partial files.
            val info=File(dir,"source.json").apply { writeText(fallbackInfo(d.url).toString()) }
            YoutubeDLRequest(emptyList<String>()).apply { addOption("--load-info-json",info.absolutePath) }
        } else base(d.url)
        // Binding the transfer socket to the Wi-Fi address prevents cellular fallback.
        if(sourceAddress != null) r.addOption("--source-address",sourceAddress)
        r.addOption("-f",d.selector); r.addOption("--continue")
        // yt-dlp's default preserves complete downloads, but lets postprocessors replace
        // an incomplete merge/conversion output on retry. --no-overwrites disabled both.
        r.addOption("--verbose") // Includes FFmpeg stderr, not only its final error line.
        r.addOption("-o",File(dir,"media.%(ext)s").absolutePath)
        r.addOption("--merge-output-format","mkv"); r.addOption("--newline"); r.addOption("--progress")
        // Format 312 arrives as MPEG-TS despite its .mp4 extension. Generate missing
        // presentation timestamps from decoding timestamps BEFORE reading each input.
        // Keep stream copying; no video re-encode or invented frame rate.
        r.addOption("--postprocessor-args","Merger+ffmpeg_i:-fflags +genpts")
        r.addCommands(listOf("--print-to-file","after_move:filepath",File(dir,"result.txt").absolutePath))
        if(d.mp3) { r.addOption("-x"); r.addOption("--audio-format","mp3"); r.addOption("--audio-quality","0") }
        try {
            YoutubeDL.getInstance().execute(r,d.id) { progress, _, _ -> onProgress(progress.toInt().coerceIn(0,100)) }
        } catch(e: Exception) {
            if(e is kotlinx.coroutines.CancellationException || e is YoutubeDL.CanceledException) throw e
            if(MergeRecovery.needed(e.message.orEmpty(),d.selector,d.mp3)) {
                // One retry only, and never restart a paused/canceled job.
                if(context.app.store.get(d.id)?.status != Status.RUNNING) throw YoutubeDL.CanceledException()
                context.app.store.change(d.id) { it.copy(message="جارٍ إصلاح توقيت الفيديو وإعادة ترميزه؛ قد يستغرق ذلك وقتًا ويغيّر الجودة قليلًا.") }
                r.addOption("--postprocessor-args",MergeRecovery.OUTPUT_ARGS)
                try {
                    YoutubeDL.getInstance().execute(r,d.id) { _, _, _ -> }
                } catch(repairError: Exception) {
                    if(repairError is kotlinx.coroutines.CancellationException || repairError is YoutubeDL.CanceledException) throw repairError
                    throw IllegalStateException("فشل إصلاح التوقيت بإعادة الترميز. الصيغة: ${d.selector}\n${repairError.message}")
                }
            } else throw IllegalStateException(
                "الصيغة: ${d.selector}; MP3: ${d.mp3}; المستخرج: ${if(d.fallback) "NewPipe" else "yt-dlp"}\n${e.message}")
        }
        val output = File(dir,"result.txt").readLines().lastOrNull { it.isNotBlank() }
            ?: error("No output file")
        return File(output).also { require(it.isFile && it.length()>0 && it.canonicalFile.parentFile == dir.canonicalFile) }
    }
    fun stop(id: String) {
        YoutubeDL.getInstance().destroyProcessById(id)
        ffmpegProcesses.remove(id)?.destroy()
    }
    private fun fallbackInfo(url: String): JSONObject {
        val info = StreamInfo.getInfo(ServiceList.YouTube,url)
        val formats=JSONArray()
        (info.videoStreams + info.videoOnlyStreams).filter {
            it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.content.startsWith("https://")
        }.forEach { s -> formats.put(JSONObject().apply {
            put("format_id",s.id); put("url",s.content); put("ext",s.format?.suffix ?: "mp4")
            put("height",Regex("\\d+").find(s.resolution)?.value?.toIntOrNull() ?: 0)
            put("vcodec","unknown"); put("acodec",if(s.isVideoOnly) "none" else "unknown")
        }) }
        info.audioStreams.filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.content.startsWith("https://") }
            .forEach { s -> formats.put(JSONObject().apply {
                put("format_id",s.id); put("url",s.content); put("ext",s.format?.suffix ?: "m4a")
                put("vcodec","none"); put("acodec","unknown"); put("abr",s.averageBitrate)
            }) }
        return JSONObject().apply {
            put("id",info.id); put("title",info.name); put("duration",info.duration)
            put("thumbnail",info.thumbnails.firstOrNull()?.url ?: ""); put("webpage_url",url)
            put("extractor","newpipe"); put("formats",formats)
        }
    }

    private companion object {
        // Desktop UA: TikTok serves the full post page (with imagePost) to it.
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
