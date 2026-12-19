package app.localdrop

import android.app.Application
import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class Status { QUEUED, RUNNING, SAVING, PAUSED, COMPLETE, FAILED, CANCELED }
val Status.arabic: String get() = when(this) {
    Status.QUEUED -> "في الانتظار"
    Status.RUNNING -> "جارٍ التنزيل"
    Status.SAVING -> "جارٍ الحفظ"
    Status.PAUSED -> "متوقف مؤقتًا"
    Status.COMPLETE -> "مكتمل"
    Status.FAILED -> "تعذر التنزيل"
    Status.CANCELED -> "ملغى"
}
data class Choice(val selector: String, val label: String, val mp3: Boolean = false, val estimatedBytes: Long = 0)
data class Preview(val url: String, val title: String, val thumbnail: String, val duration: Long,
                   val choices: List<Choice>, val fallback: Boolean)
data class Download(val id: String = UUID.randomUUID().toString(), val url: String,
    val title: String, val selector: String, val mp3: Boolean, val fallback: Boolean,
    val folder: String, val status: Status = Status.QUEUED, val progress: Int = 0,
    val message: String = "", val uri: String = "", val created: Long = System.currentTimeMillis(),
    val thumbnail: String = "", val qualityLabel: String = "", val estimatedBytes: Long = 0)

class LocalDropApp : Application() {
    lateinit var store: Store; private set
    lateinit var engine: Extractor; private set
    override fun onCreate() {
        super.onCreate()
        store = Store(this); engine = Extractor(this)
        AppAnalytics.setEnabled(this, store.analyticsEnabled)
    }
}
val Context.app: LocalDropApp get() = applicationContext as LocalDropApp

class Store(private val context: Context) {
    val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val file = AtomicFile(File(context.filesDir, "downloads.json"))
    private val mutable = MutableStateFlow(read())
    val items = mutable.asStateFlow()
    var quality: Int
        get() = prefs.getInt("quality", 1080)
        set(v) { prefs.edit().putInt("quality", v).apply() }
    var folder: String
        get() = prefs.getString("folder", "Movies")!!
        set(v) { prefs.edit().putString("folder", v).apply() }
    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifi", false)
        set(v) { prefs.edit().putBoolean("wifi", v).apply() }
    /** Firebase Analytics + Crashlytics collection. On by default; the
     *  user can switch it off in Settings. */
    var analyticsEnabled: Boolean
        get() = prefs.getBoolean("analytics", true)
        set(v) { prefs.edit().putBoolean("analytics", v).apply() }
    @Synchronized fun add(p: Preview, c: Choice) {
        AppAnalytics.downloadStarted(context, p, c)
        commit(mutable.value + Download(url=p.url, title=p.title, selector=c.selector,
            mp3=c.mp3, fallback=p.fallback, folder=folder,
            thumbnail=p.thumbnail,qualityLabel=c.label,estimatedBytes=c.estimatedBytes))
    }
    /** Queue converting a video already on the device to MP3. The picked
     *  content URI is the job's url; audio always publishes to Downloads. */
    @Synchronized fun addLocal(title: String, uri: String, estimatedBytes: Long) {
        val choice = Choice(MediaRules.LOCAL_MP3_SELECTOR, "MP3 · من الجهاز", true, estimatedBytes)
        AppAnalytics.downloadStarted(context,
            Preview(uri, title, "", 0, listOf(choice), false), choice)
        commit(mutable.value + Download(url=uri, title=title,
            selector=MediaRules.LOCAL_MP3_SELECTOR, mp3=true, fallback=false,
            folder="Downloads", qualityLabel=choice.label, estimatedBytes=estimatedBytes))
    }
    @Synchronized fun change(id: String, save: Boolean = true, fn: (Download) -> Download) {
        val list = mutable.value.map { if (it.id == id) fn(it) else it }
        if (save) commit(list) else mutable.value = list
    }
    fun get(id: String) = items.value.firstOrNull { it.id == id }
    /** Remove a finished/failed/cancelled entry and its private staging files.
     *  Running or saving jobs are never deleted from here. */
    @Synchronized fun delete(id: String) {
        val d = items.value.firstOrNull { it.id == id } ?: return
        if (d.status in listOf(Status.RUNNING, Status.SAVING)) return
        commit(items.value.filter { it.id != id })
        File(File(context.filesDir, "transfers"), id).deleteRecursively()
        File(context.filesDir, "pending-$id").delete()
    }
    @Synchronized fun clearFinished() {
        val keep = items.value.filter { it.status !in listOf(Status.COMPLETE, Status.CANCELED, Status.FAILED) }
        items.value.filter { it.status in listOf(Status.COMPLETE, Status.CANCELED, Status.FAILED) }
            .forEach {
                File(File(context.filesDir, "transfers"), it.id).deleteRecursively()
                File(context.filesDir, "pending-${it.id}").delete()
            }
        commit(keep)
    }
    private fun commit(list: List<Download>) {
        val bytes = JSONArray().apply { list.forEach { d -> put(JSONObject().apply {
            put("id",d.id); put("url",d.url); put("title",d.title); put("selector",d.selector)
            put("mp3",d.mp3); put("fallback",d.fallback); put("folder",d.folder)
            put("status",d.status.name); put("progress",d.progress); put("message",d.message)
            put("uri",d.uri); put("created",d.created)
            put("thumbnail",d.thumbnail); put("qualityLabel",d.qualityLabel); put("estimatedBytes",d.estimatedBytes)
        }) } }.toString().toByteArray()
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) } catch(e: Exception) { file.failWrite(stream); throw e }
        mutable.value = list
    }
    private fun read(): List<Download> = try {
        val array = JSONArray(file.openRead().use { it.readBytes().toString(Charsets.UTF_8) })
        List(array.length()) { i -> array.getJSONObject(i).let { j ->
            val old = Status.valueOf(j.getString("status"))
            Download(j.getString("id"),j.getString("url"),j.getString("title"),j.getString("selector"),
                j.getBoolean("mp3"),j.getBoolean("fallback"),j.getString("folder"),
                if(old in listOf(Status.RUNNING,Status.SAVING,Status.QUEUED)) Status.PAUSED else old,
                j.optInt("progress"), if(old in listOf(Status.RUNNING,Status.SAVING,Status.QUEUED))
                    "توقف التنزيل. اضغط استئناف للمتابعة." else j.optString("message"),j.optString("uri"),j.getLong("created"),
                j.optString("thumbnail"),j.optString("qualityLabel"),j.optLong("estimatedBytes"))
        } }
    } catch (_: java.io.FileNotFoundException) { emptyList() }
}
