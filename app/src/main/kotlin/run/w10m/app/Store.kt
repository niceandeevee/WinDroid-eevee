package run.w10m.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** A file to be had from [url]. With [packed], it is a deflated part of the file there, which begins [at] so many bytes. */
class StoreFile(val name: String, val url: String, val bytes: Long, val sha256: String?, val at: Long = 0, val packed: Long = 0)

/** What an app consists of now. [parts]: frameworks that its maker has put beside it. */
class StoreRelease(val version: String, val date: String, val main: StoreFile, val parts: List<StoreFile>)

/** An app of res/raw/store.json. */
class StoreApp(json: JSONObject) {
    val id: String = json.getString("id")
    val name: String = json.getString("name")
    val by: String = json.getString("by")
    val about: String = json.getString("about")
    val licence: String = json.getString("licence")
    val colour = Color.parseColor(json.getString("colour"))
    val game = json.getBoolean("game")

    /** On GitHub, `who/what`: its newest release is asked for there. */
    val repo: String? = json.optString("repo").ifEmpty { null }
    val page: String = repo?.let { "https://github.com/$it" } ?: json.getString("page")

    /** Without a [repo]: the one there is. */
    val fixed = if (repo == null) StoreRelease(json.getString("version"), json.getString("released"), json.getJSONObject("file").let { file(it, it.getString("name")) }, emptyList()) else null

    companion object {
        fun file(f: JSONObject, name: String) = StoreFile(name, f.getString("url"), f.getLong("bytes"), f.getString("sha256"), f.optLong("at"), f.optLong("packed"))
    }
}

/**
 * The apps of the page that takes the place of Microsoft's Store ([StoreActivity]): what there is, and the way of one into Windows.
 * Everything comes from its maker, and Microsoft's frameworks, which most apps need, from Microsoft or beside an app of VideoLAN's.
 * Nothing of it is in this app or on a server of ours.
 *
 * Everything is on the main thread but for what [work] does, one thing after the other. It goes on when the page is closed.
 */
class Store private constructor(private val context: Context) {
    enum class Step { WAITS, LOADS, READS, WINDOWS_OFF, INSTALLS, DONE, FAILED }

    /** How far an app is that the user has asked for. */
    class Task(val app: StoreApp) {
        var step = Step.WAITS
        var had = 0L
        var all = 0L
        var why = ""
        @Volatile var cancelled = false
        internal var job = ""
        internal var name = ""
        internal var version = ""
        internal var since = 0L
        val busy get() = step != Step.DONE && step != Step.FAILED
        val part get() = if (step == Step.LOADS && all > 0) had / all.toFloat() else null
    }

    /** For the user, who sees the words. */
    private class Refused(text: String) : IOException(text)

    val apps: List<StoreApp>
    private class Framework(val name: String, val version: String, val file: StoreFile)
    private val frameworks: Map<String, Framework>

    /** The newest last. */
    val tasks = ArrayList<Task>()
    private val watchers = LinkedHashSet<() -> Unit>()
    private val main = Handler(context.mainLooper)
    private val work = Executors.newSingleThreadExecutor()
    private val questions = Executors.newSingleThreadExecutor()
    private val releases = ConcurrentHashMap<String, Pair<Long, StoreRelease>>()
    private val kept = context.getSharedPreferences("store", Context.MODE_PRIVATE)
    private val session = Session.get(context)
    private val web = GitHubMirrors(context, "")

    init {
        val all = JSONObject(context.resources.openRawResource(R.raw.store).bufferedReader().use { it.readText() })
        apps = all.getJSONArray("apps").objects().map(::StoreApp)
        frameworks = all.getJSONArray("frameworks").objects().map { f ->
            val name = f.getString("name")
            Framework(name, f.getString("version"), StoreApp.file(f, "$name.appx"))
        }.associateBy { it.name.lowercase() }
    }

    fun watch(watcher: () -> Unit) {
        watchers += watcher
    }

    fun unwatch(watcher: () -> Unit) {
        watchers -= watcher
    }

    private fun changed() = watchers.toList().forEach { it() }

    fun task(app: StoreApp) = tasks.lastOrNull { it.app === app }

    val busy get() = tasks.count { it.busy }

    // ── What there is ───────────────────────────────────────────────────────

    /** The version of [app] that was installed from here, as long as Windows has the app. */
    fun installed(app: StoreApp): String? {
        val name = kept.getString("${app.id}.package", null) ?: return null
        val drive = WindowsFiles.driveRoot(context) ?: return null
        // An app that Windows uses where it was unpacked has no folder of Windows' own. Others have both, until the user removes them.
        val there = if (kept.getBoolean("${app.id}.unpacked", false)) File(AppInstaller.appsDir(context), name).isDirectory else has(drive, name)
        return if (there) kept.getString("${app.id}.version", null) else null
    }

    private var packages: Pair<Long, List<String>>? = null

    /** The folders of the packages that Windows has. A page asks for each app of a list, several times a second while one is downloaded. */
    @Synchronized
    private fun packages(drive: File): List<String> {
        val now = SystemClock.elapsedRealtime()
        packages?.let { if (now - it.first < 1000) return it.second }
        return File(drive, "Data/Programs/WindowsApps").list().orEmpty().asList().also { packages = now to it }
    }

    private fun has(drive: File, name: String) = packages(drive).any { it.startsWith("${name}_", ignoreCase = true) }

    fun known(app: StoreApp) = app.fixed ?: releases[app.id]?.second

    /** Asks for the newest release of [app]; [then] is told what is wrong, or null. */
    fun ask(app: StoreApp, then: (String?) -> Unit) {
        val had = releases[app.id]
        if (app.fixed != null || had != null && SystemClock.elapsedRealtime() - had.first < FRESH) return then(null)
        questions.execute {
            val wrong = runCatching { release(app) }.exceptionOrNull()?.let(::words)
            main.post { then(wrong) }
        }
    }

    private fun release(app: StoreApp): StoreRelease {
        app.fixed?.let { return it }
        releases[app.id]?.takeIf { SystemClock.elapsedRealtime() - it.first < FRESH }?.let { return it.second }
        val c = web.open("https://api.github.com/repos/${app.repo}/releases?per_page=15", acceptHeader = "application/vnd.github+json", trackActive = false)
        val text = try {
            when (c.responseCode) {
                200 -> c.inputStream.bufferedReader().use { it.readText() }
                403, 429 -> throw Refused(context.getString(R.string.store_too_often))
                404 -> throw Refused(context.getString(R.string.store_nothing))
                else -> throw IOException("HTTP ${c.responseCode}")
            }
        } finally {
            c.disconnect()
        }
        val all = JSONArray(text).objects().filter { !it.optBoolean("draft") }.mapNotNull { r ->
            val files = r.getJSONArray("assets").objects().map { a ->
                StoreFile(a.getString("name"), a.getString("browser_download_url"), a.getLong("size"), a.optString("digest").takeIf { it.startsWith("sha256:") }?.substring(7))
            }
            val names = files.map { it.name }
            val best = StoreChoice.best(names) ?: return@mapNotNull null
            r.optBoolean("prerelease") to StoreRelease(
                r.getString("tag_name"), r.optString("published_at").take(10), files[names.indexOf(best)], files.filter { StoreChoice.framework(it.name) },
            )
        }
        val found = (all.firstOrNull { !it.first } ?: all.firstOrNull())?.second ?: throw Refused(context.getString(R.string.store_nothing))
        releases[app.id] = SystemClock.elapsedRealtime() to found
        return found
    }

    // ── One app into Windows ────────────────────────────────────────────────

    fun install(app: StoreApp) {
        if (task(app)?.busy == true) return
        tasks.removeAll { it.app === app }
        val task = Task(app)
        tasks += task
        if (WindowsFiles.driveRoot(context) == null) return fail(task, context.getString(R.string.installer_drive_not_ready))
        // The first start installs Windows' own apps, and another installation in between changes what that does.
        if (session.settingUp || Windows(context).settingUp()) return fail(task, context.getString(R.string.store_setting_up))
        changed()
        work.execute {
            val folder = File(context.cacheDir, "store/${app.id}")
            try {
                bring(task, folder)
            } catch (e: Exception) {
                Log.i(Session.TAG, "store: ${app.id}", e)
                main.post { if (task.cancelled) forget(task) else fail(task, words(e)) }
            } finally {
                // What a broken line has left is of use for the next try.
                if (task.cancelled || task.job.isNotEmpty()) folder.deleteRecursively()
            }
        }
    }

    /** Only as long as Windows does not have it yet. */
    fun cancel(task: Task) {
        if (task.step != Step.WAITS && task.step != Step.LOADS) return
        task.cancelled = true
        web.cancel()
        forget(task)
    }

    private fun forget(task: Task) {
        tasks -= task
        changed()
    }

    private fun fail(task: Task, why: String) {
        task.why = why
        step(task, Step.FAILED)
    }

    private fun step(task: Task, to: Step) {
        task.step = to
        changed()
    }

    private fun bring(task: Task, folder: File) {
        if (task.cancelled) throw IOException("cancelled")
        val app = task.app
        val release = release(app)
        folder.mkdirs()
        val space = (WindowsFiles.driveRoot(context) ?: folder).usableSpace
        // It is on the drive once packed, once for Windows and once as a spare.
        if (space < release.main.bytes * 5) throw Refused(context.getString(R.string.store_no_room))
        val whole = load(task, release.main, folder)
        main.post { step(task, Step.READS) }
        val (file, beside) = StorePackage.unpack(whole, folder)
        val what = StorePackage.read(file, folder)
        if (what == null || what.name.isEmpty()) throw Refused(context.getString(R.string.store_damaged, release.main.name))
        if (what.architecture !in ARCHITECTURES) throw Refused(context.getString(R.string.store_other_processor))
        if (what.windows.isEmpty()) throw Refused(context.getString(R.string.store_nothing))
        if (AppInstaller.compareVersions(what.windows, AppInstaller.OS_VERSION) > 0) throw Refused(context.getString(R.string.store_newer_windows, what.windows))
        val parts = beside + release.parts.map { load(task, it, folder) }
        val missing = ArrayList<File>()
        for ((name, version) in what.needs) {
            if (parts.any { it.name.startsWith(name, true) || StorePackage.read(it, folder)?.name.equals(name, true) }) continue
            if (windowsHas(name, version)) continue
            val ours = frameworks[name.lowercase()]
            if (ours != null && AppInstaller.compareVersions(ours.version, version) >= 0) missing += load(task, ours.file, folder)
            else if (name.lowercase() !in WITH_WINDOWS) throw Refused(context.getString(R.string.store_no_framework, "$name $version"))
        }
        if (task.cancelled) throw IOException("cancelled")
        // Not the maker's certificate: Windows would believe it from then on in everything, and it installs without.
        task.name = what.name
        task.version = release.version
        task.job = AppInstaller.prepareAndQueue(context, file, extraDeps = parts + missing, certificates = false)
        main.post { follow(task) }
    }

    /** Whether the framework is installed, by an app that needed it before. */
    private fun windowsHas(name: String, version: String): Boolean {
        val drive = WindowsFiles.driveRoot(context) ?: return false
        return packages(drive).any {
            val p = it.split('_')
            p.size >= 3 && p[0].equals(name, true) && p[2].equals("arm", true) && AppInstaller.compareVersions(p[1], version) >= 0
        }
    }

    /** Windows installs it, and says in a file how far it is. */
    private fun follow(task: Task) {
        val s = AppInstaller.readStatus(context, task.job)
        val runs = session.state == Session.State.Running
        when {
            s?.isSuccess == true -> {
                // Windows has its own copy, or uses the unpacked one.
                File(AppInstaller.stageDir(context), task.job).deleteRecursively()
                synchronized(this) { packages = null }
                val drive = WindowsFiles.driveRoot(context)
                val id = task.app.id
                kept.edit().putString("$id.package", task.name).putString("$id.version", task.version)
                    .putBoolean("$id.unpacked", drive == null || !has(drive, task.name)).apply()
                return step(task, Step.DONE)
            }
            s?.state == "error" -> {
                File(AppInstaller.stageDir(context), task.job).deleteRecursively()
                return fail(task, AppInstaller.explainError(context, s))
            }
            !runs -> task.since = 0
            task.since == 0L -> task.since = SystemClock.elapsedRealtime()
            SystemClock.elapsedRealtime() - task.since > PATIENCE -> return fail(task, context.getString(R.string.store_no_answer))
        }
        val now = if (runs) Step.INSTALLS else Step.WINDOWS_OFF
        if (task.step != now) step(task, now)
        main.postDelayed({ follow(task) }, 1000)
    }

    // ── From the network ────────────────────────────────────────────────────

    /** [f], in [folder], whole and as it should be. What is there of it already is not fetched again. */
    private fun load(task: Task, f: StoreFile, folder: File): File {
        val to = File(folder, StoreChoice.plain(f.name))
        main.post {
            task.had = 0
            task.all = f.bytes
            step(task, Step.LOADS)
        }
        if (to.isFile && to.length() == f.bytes && matches(to, f)) return to
        val part = File(folder, "${to.name}.part")
        var tries = 0
        while (true) try {
            if (f.packed > 0) slice(task, f, part) else rest(task, f, part)
            break
        } catch (e: IOException) {
            if (task.cancelled || e is Refused || ++tries == TRIES) throw e
            Thread.sleep(1500L * tries)
        }
        if (!matches(part, f)) {
            part.delete()
            throw Refused(context.getString(R.string.store_damaged, f.name))
        }
        if (!part.renameTo(to)) throw IOException("${to.name} cannot be kept")
        return to
    }

    private fun matches(file: File, f: StoreFile) = file.length() == f.bytes && (f.sha256 == null || RunningHash().of(file) { false }.equals(f.sha256, true))

    private fun rest(task: Task, f: StoreFile, part: File) {
        var had = part.length()
        if (had > f.bytes) had = 0
        if (had == f.bytes) return
        val c = web.open(f.url, rangeHeader = if (had > 0) "bytes=$had-" else null) { task.cancelled }
        try {
            if (c.responseCode != 200 && c.responseCode != 206) throw IOException("HTTP ${c.responseCode}")
            if (c.contentType.orEmpty().startsWith("text/html")) throw IOException("a page instead of ${f.name}")
            if (c.responseCode == 200) had = 0
            c.inputStream.use { copy(task, it, part, had, f.bytes) }
        } finally {
            c.disconnect()
        }
    }

    /** One file out of a large package of Microsoft's, without the rest of it. With a byte more: an inflater may want one after the end. */
    private fun slice(task: Task, f: StoreFile, part: File) {
        val c = web.open(f.url, rangeHeader = "bytes=${f.at}-${f.at + f.packed}") { task.cancelled }
        try {
            if (c.responseCode != 206) throw IOException("HTTP ${c.responseCode}")
            InflaterInputStream(c.inputStream, Inflater(true), 1 shl 16).use { copy(task, it, part, 0, f.bytes) }
        } finally {
            c.disconnect()
        }
    }

    private fun copy(task: Task, from: java.io.InputStream, part: File, start: Long, all: Long) {
        var had = start
        var said = 0L
        FileOutputStream(part, start > 0).use { to ->
            val bytes = ByteArray(1 shl 16)
            while (true) {
                if (task.cancelled) throw IOException("cancelled")
                val n = from.read(bytes)
                if (n < 0) break
                if (had + n > all) throw IOException("more than $all bytes")
                to.write(bytes, 0, n)
                had += n
                val now = SystemClock.elapsedRealtime()
                if (now - said < 200) continue
                said = now
                val so = had
                main.post {
                    task.had = so
                    changed()
                }
            }
        }
        if (had != all) throw IOException("$had of $all bytes")
    }

    private fun words(e: Throwable): String = when (e) {
        is Refused -> e.message.orEmpty()
        is IOException -> context.getString(R.string.store_no_line, e.message ?: "$e")
        else -> e.message ?: "$e"
    }

    companion object {
        private const val FRESH = 15 * 60_000L
        private const val PATIENCE = 6 * 60_000L
        private const val TRIES = 4
        private val ARCHITECTURES = setOf("arm", "arm64", "neutral")

        /** What AppInstaller takes from where Windows' own apps came from. */
        private val WITH_WINDOWS = setOf(
            "microsoft.vclibs.120.00.phone", "microsoft.net.native.framework.1.1", "microsoft.net.native.framework.1.3",
            "microsoft.net.native.runtime.1.1", "microsoft.net.native.runtime.1.3", "microsoft.net.native.runtime.1.4",
        )

        @SuppressLint("StaticFieldLeak") // the application's context
        private var one: Store? = null

        fun get(context: Context): Store = one ?: Store(context.applicationContext).also { one = it }

        private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
    }
}
