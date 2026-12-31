package run.w10m.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedDispatcher

/**
 * The page that comes when the user opens the Store in Windows, as Microsoft's has nothing for Windows 10 Mobile any more. It is laid
 * out as that one was on a phone in 2016 and 2017; the sizes were taken from pictures of it. What there is, and how it gets into
 * Windows, is in [Store]. It says that it is not Microsoft's, has no stars that nobody gave, and no pictures or signs of others.
 */
class StoreActivity : Activity() {
    private enum class Page(val title: Int) {
        HOME(R.string.store_home), APPS(R.string.store_apps), GAMES(R.string.store_games), DOWNLOADS(R.string.store_downloads),
        LIBRARY(R.string.store_library), FIND(R.string.key_search), APP(R.string.store_apps)
    }

    /** A page, and the app on it if it is that of one. */
    private data class Place(val page: Page, val app: StoreApp? = null)

    private lateinit var session: Session
    private lateinit var store: Store
    private lateinit var look: Look
    private val main = Handler(Looper.getMainLooper())

    private val way = ArrayList<Place>()
    private lateinit var title: TextView
    private lateinit var count: TextView
    private lateinit var host: FrameLayout
    private lateinit var shade: View
    private lateinit var menu: View
    private val entries = HashMap<Page, View>()
    private var shown: View? = null

    /** What the page at hand has to show anew when something changes. */
    private var refresh: () -> Unit = {}
    private val onStore: () -> Unit = {
        showCount()
        refresh()
    }

    private fun epx(n: Int) = look.epx(n)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = Session.get(this)
        store = Store.get(this)
        look = Look(this)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        host = FrameLayout(this)
        val body = FrameLayout(this).apply {
            setBackgroundColor(look.back)
            addView(look.column().apply {
                addView(header())
                addView(host, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            })
            shade = View(context).apply {
                visibility = View.GONE
                setOnClickListener { closeMenu() }
            }
            addView(shade)
            menu = menu().apply { visibility = View.GONE }
            addView(menu, FrameLayout.LayoutParams(epx(MENU), MATCH_PARENT))
        }
        Stage(this, look, body, ::back, ::toStart) { go(Place(Page.FIND)) }.apply {
            open()
            if (savedInstanceState == null) arrive()
        }
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::back)
        for (p in savedInstanceState?.getStringArrayList(WAY).orEmpty()) {
            val (page, app) = p.split(' ', limit = 2).let { Page.valueOf(it[0]) to it.getOrNull(1) }
            if (page != Page.APP) way += Place(page) else store.apps.firstOrNull { it.id == app }?.let { way += Place(page, it) }
        }
        if (way.isEmpty()) way += Place(Page.HOME)
        show(null)
        if (savedInstanceState == null && intent.getBooleanExtra(FROM_WINDOWS, false)) main.postDelayed(leaveTheirs, SETTLES)
    }

    /** Microsoft's Store is below, and would go on and say in the end that it finds nothing. Behind the Start screen Windows suspends it. */
    private val leaveTheirs = Runnable { pressStart() }

    override fun onDestroy() {
        main.removeCallbacks(leaveTheirs)
        super.onDestroy()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putStringArrayList(WAY, way.mapTo(ArrayList()) { "${it.page.name} ${it.app?.id.orEmpty()}" })
    }

    override fun onResume() {
        super.onResume()
        if (look.old()) return recreate()
        store.watch(onStore)
        onStore()
        turning?.let { main.postDelayed(it, TURN) }
    }

    override fun onPause() {
        turning?.let(main::removeCallbacks)
        store.unwatch(onStore)
        super.onPause()
    }

    override fun finish() {
        super.finish()
        atOnce()
    }

    @Deprecated("Only called before Android 13")
    override fun onBackPressed() = back()

    // ── From page to page ───────────────────────────────────────────────────

    private fun back() {
        when {
            menu.visibility == View.VISIBLE -> closeMenu()
            way.size > 1 -> {
                way.removeAt(way.lastIndex)
                show(false)
            }
            // Below is Microsoft's Store, which the user did not want to see.
            intent.getBooleanExtra(FROM_WINDOWS, false) -> toStart()
            else -> finish()
        }
    }

    private fun go(to: Place) {
        closeMenu()
        if (way.last() == to) return
        // Those of the menu are beside each other, and Back leads from them to the first.
        if (to.page != Page.APP) while (way.size > 1) way.removeAt(way.lastIndex)
        if (to.page == Page.HOME) way.clear()
        way += to
        show(true)
    }

    private fun show(deeper: Boolean?) {
        turning?.let(main::removeCallbacks)
        turning = null
        refresh = {}
        val at = way.last()
        title.text = getString(if (at.app?.game == true) R.string.store_games else at.page.title).uppercase()
        entries.forEach { (page, mark) -> mark.visibility = if (page == at.page) View.VISIBLE else View.INVISIBLE }
        val to = when (at.page) {
            Page.HOME -> home()
            Page.APPS -> list({ store.apps.filter { !it.game } })
            Page.GAMES -> list({ store.apps.filter { it.game } })
            Page.DOWNLOADS -> list({ store.tasks.reversed().map { it.app } }, R.string.store_no_downloads)
            Page.LIBRARY -> list({ store.apps.filter { store.installed(it) != null } }, R.string.store_empty_library)
            Page.FIND -> find()
            Page.APP -> app(at.app!!)
        }
        shown?.let(host::removeView)
        host.addView(to, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        shown = to
        if (deeper != null) look.come(to, deeper)
    }

    private fun toStart() {
        session.stayOff = false
        pressStart()
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        atOnce()
        finish()
    }

    private fun pressStart() {
        if (session.state != Session.State.Running) return
        session.link?.key(0x5B, true) // VK_LWIN
        session.link?.key(0x5B, false)
    }

    // ── What is around them ─────────────────────────────────────────────────

    private fun header() = look.row().apply {
        setBackgroundColor(look.chrome)
        addView(look.iconButton(R.drawable.ic_menu, R.string.store_menu) { openMenu() }, LinearLayout.LayoutParams(epx(48), epx(48)))
        title = look.text(face = Look.Face.SEMIBOLD).apply { isAccessibilityHeading = true }
        addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(10) })
        addView(look.iconButton(R.drawable.ic_search, R.string.key_search) { go(Place(Page.FIND)) }, LinearLayout.LayoutParams(epx(48), epx(48)))
        // Only while there is something, with how many.
        count = look.text().apply {
            gravity = Gravity.CENTER_VERTICAL
            background = look.pressed()
            contentDescription = getString(R.string.store_downloads)
            setPadding(epx(4), 0, epx(12), 0)
            val sign = getDrawable(R.drawable.ic_download)!!.mutate().apply {
                setTint(look.fore)
                setBounds(0, 0, epx(20), epx(20))
            }
            setCompoundDrawablesRelative(sign, null, null, null)
            setOnClickListener { go(Place(Page.DOWNLOADS)) }
        }
        addView(count, LinearLayout.LayoutParams(WRAP_CONTENT, epx(48)))
    }

    private fun showCount() {
        val n = store.busy
        count.showIf(n > 0)
        count.text = "$n"
    }

    private fun menu() = look.column().apply {
        setBackgroundColor(look.sheet)
        isClickable = true
        addView(look.iconButton(R.drawable.ic_menu, R.string.store_menu) { closeMenu() }, LinearLayout.LayoutParams(epx(48), epx(48)))
        fun line(says: Int, above: Int, page: Page?, tap: () -> Unit) = addView(look.row().apply {
            background = look.pressed()
            val mark = View(context).apply {
                setBackgroundColor(look.colors.accent)
                visibility = View.INVISIBLE
            }
            if (page != null) entries[page] = mark
            addView(mark, LinearLayout.LayoutParams(epx(5), epx(21)))
            addView(look.text().apply { setText(says) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(20) })
            setOnClickListener { tap() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, epx(35)).apply { topMargin = epx(above) })
        for (p in listOf(Page.HOME, Page.APPS, Page.GAMES)) line(p.title, 0, p) { go(Place(p)) }
        line(Page.DOWNLOADS.title, 18, Page.DOWNLOADS) { go(Place(Page.DOWNLOADS)) }
        line(R.string.settings_title, 0, null) {
            closeMenu()
            startActivity(Intent(context, SettingsActivity::class.java))
            atOnce()
        }
        line(Page.LIBRARY.title, 0, Page.LIBRARY) { go(Place(Page.LIBRARY)) }
        addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
        // Where Microsoft's had the user's account.
        addView(look.text(13f, look.soft).apply { setText(R.string.store_ours) }, look.full(8).apply { setMargins(epx(12), epx(8), epx(12), epx(16)) })
    }

    private fun openMenu() {
        shade.visibility = View.VISIBLE
        menu.visibility = View.VISIBLE
        menu.translationX = -epx(MENU).toFloat()
        menu.animate().translationX(0f).setDuration(200).withEndAction(null)
    }

    private fun closeMenu() {
        if (menu.visibility != View.VISIBLE) return
        shade.visibility = View.GONE
        menu.animate().translationX(-epx(MENU).toFloat()).setDuration(150).withEndAction { menu.visibility = View.GONE }
    }

    // ── The first page ──────────────────────────────────────────────────────

    /** Turns the banner. */
    private var turning: Runnable? = null

    private fun home(): View {
        val (games, apps) = store.apps.partition { it.game }
        val page = look.column()
        page.addView(banner(store.apps.take(5)), LinearLayout.LayoutParams(MATCH_PARENT, epx(203)))
        fun wide(icon: Int, says: Int, to: Page) = page.addView(look.row().apply {
            background = look.pressed(ColorDrawable(look.band))
            setPadding(epx(13), 0, epx(12), 0)
            addView(look.icon(icon, look.fore), LinearLayout.LayoutParams(epx(22), epx(22)))
            addView(look.text().apply { setText(says) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(13) })
            setOnClickListener { go(Place(to)) }
        }, LinearLayout.LayoutParams(MATCH_PARENT, epx(48)).apply { topMargin = epx(4) })
        wide(R.drawable.ic_apps, R.string.store_apps, Page.APPS)
        wide(R.drawable.ic_games, R.string.store_games, Page.GAMES)
        val again = ArrayList<() -> Unit>()
        again += shelf(page, R.string.store_picks, apps, Page.APPS)
        again += shelf(page, R.string.store_games, games, Page.GAMES)
        page.addView(View(this), LinearLayout.LayoutParams(0, epx(24)))
        refresh = { again.forEach { it() } }
        return look.scroll(page)
    }

    /** One app after the other over the whole width. */
    private fun banner(some: List<StoreApp>): View {
        var at = 0
        val name = look.text(24f, Color.WHITE, Look.Face.LIGHT)
        val about = look.text(13f, 0xCCFFFFFF.toInt()).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val letter = look.text(120f, 0x33FFFFFF, Look.Face.LIGHT)
        val dots = look.row()
        some.forEach { _ -> dots.addView(View(this), LinearLayout.LayoutParams(epx(4), epx(4)).apply { marginEnd = epx(5) }) }
        val box = FrameLayout(this).apply {
            addView(letter, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.END or Gravity.TOP).apply { setMargins(0, 0, epx(20), 0) })
            addView(look.column().apply {
                addView(name)
                addView(about, look.full(2))
                addView(dots, look.own(10))
            }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(epx(12), 0, epx(12), epx(10)) })
            setOnClickListener { go(Place(Page.APP, some[at])) }
        }
        fun put() {
            val app = some[at]
            box.background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(app.colour, dark(app.colour, 0.45f)))
            name.text = app.name
            about.text = app.about
            letter.text = app.name.take(1)
            for (i in some.indices) dots.getChildAt(i).setBackgroundColor(if (i == at) Color.WHITE else 0x66FFFFFF)
        }
        put()
        turning = object : Runnable {
            override fun run() {
                at = (at + 1) % some.size
                put()
                main.postDelayed(this, TURN)
            }
        }.also { if (shown != null) main.postDelayed(it, TURN) }
        return box
    }

    /** A row of cards that goes sideways. Gives what shows anew which of them are installed. */
    private fun shelf(page: LinearLayout, says: Int, some: List<StoreApp>, all: Page): () -> Unit {
        page.addView(look.row().apply {
            setPadding(epx(12), 0, epx(12), 0)
            addView(look.heading(getString(says)), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(look.text().apply {
                setText(R.string.store_show_all)
                setPadding(epx(8), epx(8), 0, epx(8))
                background = look.pressed()
                setOnClickListener { go(Place(all)) }
            })
        }, look.full(20))
        val states = ArrayList<Pair<StoreApp, TextView>>()
        val cards = look.row().apply {
            gravity = Gravity.TOP
            setPadding(epx(12), 0, epx(8), 0)
        }
        for (app in some) cards.addView(look.column().apply {
            addView(picture(app, 34f), LinearLayout.LayoutParams(epx(88), epx(148)))
            addView(look.text(13f).apply {
                text = app.name
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }, look.full(6))
            val state = look.text(13f, look.soft)
            states += app to state
            addView(state, look.full(3))
            foreground = look.pressed()
            isFocusable = true
            setOnClickListener { go(Place(Page.APP, app)) }
        }, LinearLayout.LayoutParams(epx(88), WRAP_CONTENT).apply { marginEnd = epx(4) })
        page.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(cards)
        }, look.full(6))
        return { for ((app, state) in states) state.setText(short(app)) }.also { it() }
    }

    private fun short(app: StoreApp) = if (store.installed(app) != null) R.string.store_installed else R.string.store_free

    /** What stands for an app: its colour and first letter. Its own sign is its maker's. */
    private fun picture(app: StoreApp, size: Float) = look.text(size, Color.WHITE, Look.Face.LIGHT).apply {
        text = app.name.take(1)
        gravity = Gravity.CENTER
        setBackgroundColor(app.colour)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun dark(colour: Int, of: Float) = Color.rgb((Color.red(colour) * of).toInt(), (Color.green(colour) * of).toInt(), (Color.blue(colour) * of).toInt())

    // ── Lists ───────────────────────────────────────────────────────────────

    private fun list(what: () -> List<StoreApp>, nothing: Int = R.string.store_found_nothing): View {
        val rows = look.column().apply { setPadding(0, epx(8), 0, epx(24)) }
        refresh = fill(rows, what, nothing)
        refresh()
        return look.scroll(rows)
    }

    /** Makes the rows anew only if others are to be there. */
    private fun fill(rows: LinearLayout, what: () -> List<StoreApp>, nothing: Int): () -> Unit {
        var had: List<StoreApp>? = null
        val states = ArrayList<Pair<StoreApp, TextView>>()
        return {
            val now = what()
            if (now != had) {
                had = now
                rows.removeAllViews()
                states.clear()
                if (now.isEmpty()) rows.addView(look.text(color = look.soft).apply { setText(nothing) }, look.full(8).apply { marginStart = epx(12); marginEnd = epx(12) })
                for (app in now) rows.addView(row(app, states))
            }
            for ((app, state) in states) state.text = store.task(app)?.takeIf { it.step != Store.Step.DONE }?.let(::words) ?: getString(short(app))
        }
    }

    private fun row(app: StoreApp, states: ArrayList<Pair<StoreApp, TextView>>) = look.row().apply {
        setPadding(epx(12), epx(6), epx(12), epx(6))
        background = look.pressed()
        addView(picture(app, 26f), LinearLayout.LayoutParams(epx(56), epx(56)))
        addView(look.column().apply {
            addView(look.text().apply { text = app.name })
            addView(look.text(13f, look.soft).apply { text = app.by }, look.full(2))
            val state = look.text(13f, look.soft).apply { maxLines = 2 }
            states += app to state
            addView(state, look.full(2))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(12) })
        setOnClickListener { go(Place(Page.APP, app)) }
    }

    private fun find(): View {
        var words = ""
        val rows = look.column()
        val again = fill(rows, { if (words.isBlank()) store.apps else store.apps.filter { a -> words.trim().split(' ').all { w -> "${a.name} ${a.by} ${a.about}".contains(w, true) } } }, R.string.store_found_nothing)
        val box = FindBox(this, look, R.string.store_find, { words = it; again() }, {})
        refresh = again
        again()
        box.post { box.write() }
        return look.column().apply {
            addView(box, look.full(12).apply { marginStart = epx(12); marginEnd = epx(12) })
            addView(look.scroll(rows.apply { setPadding(0, epx(8), 0, epx(24)) }), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
    }

    // ── One app ─────────────────────────────────────────────────────────────

    private fun app(app: StoreApp): View {
        val page = look.column()
        page.addView(FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(blend(app.colour), look.back))
            addView(look.row().apply {
                gravity = Gravity.TOP
                addView(picture(app, 48f), LinearLayout.LayoutParams(epx(92), epx(92)))
                addView(look.column().apply {
                    addView(look.text(24f, face = Look.Face.LIGHT).apply {
                        text = app.name
                        isAccessibilityHeading = true
                    })
                    addView(look.text(13f, look.soft).apply { text = app.by }, look.full(6))
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(12) })
            }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(epx(12), epx(22), epx(12), epx(12)) })
        })
        val rest = look.column().apply { setPadding(epx(12), 0, epx(12), epx(32)) }
        page.addView(rest)

        val state = look.text()
        val bar = Bar(this, look)
        val first = look.button { act(app) }
        val second = look.button(R.string.store_cancel) { store.task(app)?.let(store::cancel) }
        rest.addView(state)
        rest.addView(bar, look.full(8))
        rest.addView(look.row().apply {
            addView(first, LinearLayout.LayoutParams(WRAP_CONTENT, epx(32)))
            addView(second, LinearLayout.LayoutParams(WRAP_CONTENT, epx(32)).apply { marginStart = epx(4) })
        }, look.own(8))
        first.minWidth = epx(100)
        second.minWidth = epx(100)
        val note = look.text(13f, look.soft).apply { setText(R.string.store_not_tried) }
        rest.addView(note, look.full(8))

        fun part(says: Int) = rest.addView(look.heading(getString(says)), look.full(28))
        part(R.string.store_description)
        rest.addView(look.text().apply { text = app.about }, look.full(8))
        part(R.string.store_information)
        fun fact(says: Int): TextView {
            rest.addView(look.text(13f, face = Look.Face.SEMIBOLD).apply { setText(says) }, look.full(12))
            return look.text(13f, look.soft).also { rest.addView(it, look.full(2)) }
        }
        fact(R.string.store_published_by).text = app.by
        fact(R.string.store_licence).text = app.licence
        val version = fact(R.string.store_version)
        val released = fact(R.string.store_released)
        val size = fact(R.string.store_size)
        val file = fact(R.string.store_file)
        fact(R.string.store_from).text = Uri.parse(app.fixed?.main?.url ?: app.page).host
        rest.addView(look.link(R.string.store_page) { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(app.page))) } }, look.own(12))

        var wrong: String? = null
        var asked = false
        refresh = {
            val task = store.task(app)?.takeIf { it.step != Store.Step.DONE }
            val has = store.installed(app)
            val new = store.known(app)
            state.text = when {
                task != null -> words(task)
                has != null -> getString(R.string.store_is_installed)
                else -> getString(R.string.store_free)
            }
            bar.showIf(task?.busy == true && task.step != Store.Step.WINDOWS_OFF)
            bar.done = task?.part
            first.isEnabled = task?.busy != true
            first.setText(when {
                task?.step == Store.Step.FAILED -> R.string.store_retry
                has == null -> R.string.store_install
                new != null && new.version != has -> R.string.store_update
                else -> R.string.store_to_start
            })
            second.showIf(task?.step == Store.Step.WAITS || task?.step == Store.Step.LOADS)
            note.showIf(has == null)
            val dash = wrong ?: getString(if (asked) R.string.store_nothing else R.string.store_looking)
            version.text = new?.version ?: dash
            released.text = new?.date ?: "–"
            size.text = new?.let { Formatter.formatShortFileSize(this, it.main.bytes) } ?: "–"
            file.text = new?.main?.name ?: "–"
        }
        refresh()
        val mine = Place(Page.APP, app)
        store.ask(app) {
            asked = true
            wrong = it
            if (!isDestroyed && way.lastOrNull() == mine) refresh()
        }
        return look.scroll(page)
    }

    private fun act(app: StoreApp) {
        val has = store.installed(app)
        val new = store.known(app)
        if (has != null && store.task(app)?.step != Store.Step.FAILED && (new == null || new.version == has)) toStart() else store.install(app)
    }

    /** The app's colour as a light behind its name. */
    private fun blend(colour: Int): Int {
        fun mix(a: Int, b: Int) = (a * 0.55f + b * 0.45f).toInt()
        return Color.rgb(mix(Color.red(colour), Color.red(look.back)), mix(Color.green(colour), Color.green(look.back)), mix(Color.blue(colour), Color.blue(look.back)))
    }

    private fun words(task: Store.Task): String = when (task.step) {
        Store.Step.WAITS -> getString(R.string.store_waits)
        Store.Step.LOADS -> getString(R.string.store_loads, Formatter.formatShortFileSize(this, task.had), Formatter.formatShortFileSize(this, task.all))
        Store.Step.READS -> getString(R.string.store_reads)
        Store.Step.WINDOWS_OFF -> getString(R.string.store_windows_off)
        Store.Step.INSTALLS -> getString(R.string.store_installs)
        Store.Step.DONE -> getString(R.string.store_installed)
        Store.Step.FAILED -> task.why
    }

    companion object {
        /** The page came because the user opened the Store in Windows. */
        const val FROM_WINDOWS = "windows"
        private const val WAY = "way"
        private const val MENU = 224
        private const val TURN = 6000L

        /** Windows is about to bring its Store to the front; a guess at how long that takes. */
        private const val SETTLES = 1500L
    }
}
