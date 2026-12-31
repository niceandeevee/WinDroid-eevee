package run.w10m.app

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Which of a release's files is the one for a phone. Makers name them as they like. */
object StoreChoice {
    private val PACKAGE = Regex("""\.(appx|appxbundle|msix|msixbundle|zip)$""")
    private val FRAMEWORK = Regex("""^microsoft\.(vclibs|net\.native|ui\.xaml|services)\..*\.(appx|msix)$""")
    private val ARM = Regex("""(^|[^a-z0-9])arm(32|v7)?([^a-z0-9]|$)""")
    private val ARM64 = Regex("""(^|[^a-z0-9])arm64([^a-z0-9]|$)""")
    private val OTHER = Regex("""(^|[^a-z0-9])(x86|x64|amd64|win32|desktop|xbox)([^a-z0-9]|$)""")
    private val NEVER = Regex("""symbols|appxsym|appxupload|source|(^|[^a-z])src[^a-z]|android|linux|macos|depend|language-|\.lang-|scale-""")
    private val PHONE = Regex("""w10m|mobile|lumia|10586|14393|15063|15254""")
    private val OLD = Regex("""wp8|8\.1|phone8|win8""")

    /** The one to take, or null if there is none. */
    fun best(names: List<String>): String? = names.filter { points(it) != null }.maxByOrNull { points(it)!! }

    /** A framework, for this processor or for any. */
    fun framework(name: String) = name.lowercase().let { FRAMEWORK.matches(it) && (ARM.containsMatchIn(it) || !OTHER.containsMatchIn(it) && !ARM64.containsMatchIn(it)) }

    private fun points(name: String): Int? {
        val n = name.lowercase()
        if (!PACKAGE.containsMatchIn(n) || FRAMEWORK.matches(n) || NEVER.containsMatchIn(n)) return null
        val arm = ARM.containsMatchIn(n)
        if (!arm && OTHER.containsMatchIn(n)) return null
        var p = if (arm) 8 else if (ARM64.containsMatchIn(n)) 3 else 0
        if (n.endsWith("bundle")) p += 2
        if (n.endsWith(".zip")) p -= 1
        if (PHONE.containsMatchIn(n)) p += 3
        if (OLD.containsMatchIn(n)) p -= 6
        return p
    }

    /** A name for a file of ours: no folder, and nothing that has a meaning. */
    fun plain(name: String) = name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[^A-Za-z0-9._-]"), "_").trimStart('.').takeLast(100).ifEmpty { "package" }
}

/** What a package says of itself: the least [windows] that it runs on, empty if it is only for computers, and the frameworks that it [needs]. */
class StorePackage(val name: String, val architecture: String, val windows: String, val needs: List<Pair<String, String>>) {
    companion object {
        private const val MOST = 1L shl 30

        /** Not an app, but what belongs to one. */
        private const val PICTURES = "resources"

        /** Null: it is not a package that Windows would know. */
        fun read(file: File, folder: File): StorePackage? = ZipFile(file).use { zip ->
            zip.entry("AppxManifest.xml")?.let { e -> return zip.getInputStream(e).use(::manifest) }
            if (zip.entry("AppxMetadata/AppxBundleManifest.xml") == null) return null
            // A bundle has a package for each processor, and some with only pictures and texts.
            val inner = zip.entries().asSequence().filter { StoreChoice.best(listOf(it.name)) != null }.sortedByDescending { "arm" in it.name.lowercase() }
            var first: StorePackage? = null
            for (e in inner) {
                val copy = File(folder, "inner")
                try {
                    zip.save(e, copy)
                    val p = read(copy, folder) ?: continue
                    if (p.architecture == "arm" || p.architecture == "neutral") return p
                    if (p.architecture != PICTURES && (first == null || p.architecture == "arm64")) first = p
                } finally {
                    copy.delete()
                }
            }
            first
        }

        /** The app in [whole], if that is an archive with everything that belongs to it, and the frameworks in it. */
        fun unpack(whole: File, folder: File): Pair<File, List<File>> {
            if (!whole.name.endsWith(".zip", true)) return whole to emptyList()
            ZipFile(whole).use { zip ->
                val names = zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
                val short = names.associateBy { it.substringAfterLast('/').substringAfterLast('\\') }
                val best = StoreChoice.best(short.keys.filter { !it.endsWith(".zip", true) }) ?: throw IOException("no package in ${whole.name}")
                fun take(name: String) = File(folder, StoreChoice.plain(name)).also { zip.save(zip.getEntry(short.getValue(name)), it) }
                // Those for every processor may be there under the same names, in folders.
                val parts = names.filter { n -> StoreChoice.framework(n.substringAfterLast('/').substringAfterLast('\\')) && Regex("""[/\\](x86|x64|arm64)[/\\]""", RegexOption.IGNORE_CASE) !in n }
                return take(best) to parts.map { n -> File(folder, StoreChoice.plain(n)).also { zip.save(zip.getEntry(n), it) } }
            }
        }

        private fun ZipFile.entry(name: String): ZipEntry? = getEntry(name) ?: entries().asSequence().firstOrNull { it.name.replace('\\', '/').equals(name, true) }

        private fun ZipFile.save(e: ZipEntry, to: File) = getInputStream(e).use { from ->
            to.outputStream().use { out ->
                val bytes = ByteArray(1 shl 16)
                var all = 0L
                while (true) {
                    val n = from.read(bytes)
                    if (n < 0) break
                    all += n
                    if (all > MOST) throw IOException("${e.name} is too large")
                    out.write(bytes, 0, n)
                }
            }
        }

        fun manifest(from: InputStream): StorePackage {
            val x = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
            x.setInput(from, null)
            var name = ""
            var architecture = "neutral"
            val windows = HashMap<String, String>()
            val needs = ArrayList<Pair<String, String>>()
            while (x.next() != XmlPullParser.END_DOCUMENT) {
                if (x.eventType != XmlPullParser.START_TAG) continue
                fun of(what: String): String = x.getAttributeValue(null, what).orEmpty()
                when (x.name) {
                    "Identity" -> if (name.isEmpty()) {
                        name = of("Name")
                        architecture = if (of("ResourceId").isNotEmpty()) PICTURES else of("ProcessorArchitecture").lowercase().ifEmpty { "neutral" }
                    }
                    "TargetDeviceFamily" -> windows[of("Name")] = of("MinVersion")
                    "PackageDependency" -> needs += of("Name") to of("MinVersion").ifEmpty { "0" }
                }
            }
            // Without a word about it, it is for Windows 8.1.
            val least = windows["Windows.Mobile"] ?: windows["Windows.Universal"] ?: if (windows.isEmpty()) "0" else ""
            return StorePackage(name, architecture, least, needs)
        }
    }
}
