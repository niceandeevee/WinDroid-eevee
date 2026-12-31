package run.w10m.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.system.Os
import android.text.TextUtils
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.io.File
import kotlin.math.abs

/**
 * The app's settings, opened from the launcher icon's long-press shortcut (`res/xml/shortcuts.xml`, patterned after
 * `tiann/iDroid`) or by the menu button over Windows. They are made as Windows' own are: a list of pages, and on each page
 * headings with what belongs to them. [Stage] puts them where Windows' screen is, with Windows' keys at the foot.
 */
class SettingsActivity : Activity() {
    private enum class Page(val title: Int) {
        LIST(R.string.settings_title), SYSTEM(R.string.settings_system), FILES(R.string.settings_section_transfer),
        IMAGE(R.string.settings_section_image), UPDATE(R.string.settings_section_update), LOGS(R.string.settings_view_logs),
        FOUND(R.string.settings_found)
    }

    /** Something that the search knows: its name, what is said about it, and where it is. */
    private class Known(val page: Page, val title: String, val about: String, val view: View)

    private enum class LogSource(val title: Int) { KERNEL(R.string.settings_logs_kernel), UNPACK(R.string.settings_logs_unpack), PREVIOUS(R.string.settings_logs_previous) }

    private lateinit var session: Session
    private lateinit var updater: AppUpdater
    private lateinit var look: Look
    private val main = Handler(Looper.getMainLooper())

    private lateinit var pages: Map<Page, View>
    private var page = Page.LIST
    private lateinit var stage: Stage

    // The search
    private val known = ArrayList<Known>()
    /** The page that is being made. */
    private var making = Page.LIST
    private lateinit var find: FindBox
    private lateinit var findAgain: FindBox
    private lateinit var suggestions: LinearLayout
    private lateinit var offer: View
    private lateinit var results: LinearLayout
    private lateinit var resultsTitle: View
    /** The page was reached by a result: Back leads to the others. */
    private var byResult = false

    private var logSource = LogSource.KERNEL
    private var detailed = false

    /** What the list says about each page. */
    private val about = HashMap<Page, TextView>()

    // System
    private lateinit var systemBusy: Bar
    private lateinit var systemState: TextView
    private lateinit var restart: Button
    private lateinit var power: Button
    private lateinit var pin: Button
    private lateinit var pinHint: TextView
    private lateinit var networkStatus: TextView
    private var network: DefaultNetwork? = null
    private lateinit var graphics: View
    private lateinit var refreshValue: TextView
    private lateinit var resolutionValue: TextView
    private lateinit var aotSummary: TextView
    private lateinit var aotButton: Button

    // Calls and messages; only where there is a phone
    private var telephony: Toggle? = null
    private lateinit var telephonyState: TextView
    private lateinit var telephonyGo: Button

    // Only where there is Bluetooth
    private var bluetooth: Toggle? = null
    private lateinit var bluetoothState: TextView
    private lateinit var bluetoothGo: Button

    // Files & Windows Apps
    private lateinit var portalToggle: Toggle
    private lateinit var portalStatus: TextView
    private var portalSyncing = false

    // Windows' image
    private lateinit var imageState: TextView
    private lateinit var imagePace: TextView
    private lateinit var imageBar: Bar
    private lateinit var imageDownload: Button
    private lateinit var imageFile: View
    private lateinit var imagePick: Button
    private lateinit var imageVersion: TextView
    private lateinit var imageMore: Button
    private lateinit var imageDetails: LinearLayout

    // The app's updates
    private lateinit var updateState: TextView
    private lateinit var updateBar: Bar
    private lateinit var updateNotes: TextView
    private lateinit var updateGo: Button

    // The logs
    private lateinit var tabs: Map<LogSource, View>
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView

    private val onUpdate: (AppUpdater.State) -> Unit = { if (!isDestroyed) showUpdate(it) }
    private val onSession: (Session.State) -> Unit = { if (!isDestroyed) showWindows() }
    private val refreshLog = object : Runnable {
        override fun run() {
            showLog()
            main.postDelayed(this, 1000)
        }
    }

    /** Android tells nobody that the user has unpinned the app with its gesture, and the page keeps the focus then. */
    private val refreshPinning = object : Runnable {
        override fun run() {
            if (page == Page.SYSTEM) showPinning()
            main.postDelayed(this, 1000)
        }
    }

    private fun epx(n: Int) = look.epx(n)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = Session.get(this)
        updater = AppUpdater.get(this)
        updater.onAppStart()
        look = Look(this)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))

        pages = mapOf(
            Page.LIST to listPage(), Page.SYSTEM to systemPage(), Page.FILES to filesPage(),
            Page.IMAGE to imagePage(), Page.UPDATE to updatePage(), Page.LOGS to logsPage(), Page.FOUND to foundPage(),
        )
        val frame = FrameLayout(this).apply { pages.values.forEach {
            it.isFocusable = false // or Android lights up the whole page for who has a keyboard
            addView(it, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        } }
        stage = Stage(this, look, frame, ::back, { openWindows(startScreen = true) }, ::search)
        stage.open()
        // While one writes, there is more room for what is found.
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> frame.post { resultsTitle.showIf(!stage.keyboardUp) } }
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::back)
        page = savedInstanceState?.getString(PAGE)?.let(Page::valueOf) ?: asked()
        pages.forEach { (which, view) -> view.visibility = if (which == page) View.VISIBLE else View.GONE }
        opened()
        if (savedInstanceState != null) return
        stage.arrive()
        if (intent.getStringExtra(PAGE) == SEARCH) stage.post(::search)
    }

    /** Also when Android's Back or a result ends it: around the page nothing moves. */
    override fun finish() {
        super.finish()
        atOnce()
    }

    /** The page that the activity was opened for. */
    private fun asked() = if (intent.getStringExtra(PAGE) == LOGS) Page.LOGS else Page.LIST

    /** A new size of the display does not always make the page again. */
    override fun onConfigurationChanged(new: Configuration) {
        super.onConfigurationChanged(new)
        updateResolutionLabel()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString(PAGE, page.name)
    }

    override fun onResume() {
        super.onResume()
        if (look.old()) return recreate()
        updater.settingsInFront = true
        updater.onActivityResumed(this)
        updater.addListener(onUpdate)
        session.watch(onSession)
        showTelephony()
        showBluetooth()
        showPortalState()
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val callback = DefaultNetwork { showNetwork() }
        network = callback
        // Without a network the callback says nothing.
        if (connectivity.activeNetwork == null) showNetwork()
        connectivity.registerDefaultNetworkCallback(callback, main)
        if (page == Page.LOGS) main.post(refreshLog)
        main.post(refreshPinning)
    }

    override fun onPause() {
        network?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        network = null
        session.unwatch(onSession)
        updater.removeListener(onUpdate)
        updater.settingsInFront = false
        updater.onActivityPaused(this)
        main.removeCallbacks(refreshLog)
        main.removeCallbacks(refreshPinning)
        if (intent.getBooleanExtra(FROM_WINDOWS, false) && (session.state == Session.State.Off || session.state == Session.State.Closing)) session.stayOff = true
        super.onPause()
    }

    override fun onDestroy() {
        updater.onActivityDestroyed(this)
        super.onDestroy()
    }

    /** From a page to the list, unless the page was asked for from elsewhere. */
    private fun back() {
        when {
            offer.visibility == View.VISIBLE -> find.clear()
            byResult && page != Page.FOUND -> go(Page.FOUND)
            page == Page.LIST || page == asked() && !byResult -> finish()
            else -> go(Page.LIST)
        }
    }

    @Deprecated("Only called before Android 13")
    override fun onBackPressed() = back()

    private fun go(to: Page) {
        if (to == page) return
        look.turn(pages.getValue(page), pages.getValue(to), deeper = to != Page.LIST && !(byResult && to == Page.FOUND))
        if (to == Page.LIST || to == Page.FOUND) byResult = false
        page = to
        find.leave()
        find.clear()
        findAgain.leave()
        opened()
    }

    private fun opened() {
        if (page == Page.SYSTEM) showPinning()
        main.removeCallbacks(refreshLog)
        if (page == Page.LOGS) {
            chooseLog()
            main.postDelayed(refreshLog, 1000)
        } else {
            showLogSizes()
        }
    }

    /** To the page that shows how far Windows is, or Windows, as the user has left it or with its Start screen. */
    private fun openWindows(startScreen: Boolean = false) {
        session.stayOff = false
        if (startScreen && session.state == Session.State.Running) {
            session.link?.key(0x5B, true) // VK_LWIN
            session.link?.key(0x5B, false)
        }
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        atOnce()
        finish()
    }

    // ── What the pages are made of ──────────────────────────────────────────

    private fun header(what: Page) = look.row().apply {
        setBackgroundColor(look.chrome)
        minimumHeight = epx(48)
        addView(look.icon(R.drawable.ic_settings, look.colors.accent), LinearLayout.LayoutParams(epx(24), epx(24)).apply { marginStart = epx(12) })
        addView(look.text(face = Look.Face.SEMIBOLD).apply {
            setText(what.title)
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(11) })
    }

    /** Headings, and what belongs to them. [busy] runs along below the title. */
    private fun page(what: Page, busy: Bar? = null, fill: LinearLayout.() -> Unit) = look.column().apply {
        making = what
        setBackgroundColor(look.back)
        isClickable = true // what is under it must not be tapped as they change places
        addView(header(what))
        addView(FrameLayout(context).apply {
            addView(look.scroll(look.column().apply {
                setPadding(epx(12), 0, epx(12), epx(36))
                fill()
            }).apply { isFillViewport = false })
            if (busy != null) addView(busy, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    }

    private fun LinearLayout.heading(what: Int, first: Boolean = false) = addView(look.heading(getString(what)).also { know(what, it) }, look.full(if (first) 22 else 36))

    /** The search finds this view on the page that is being made. */
    private fun know(title: Int, view: View, about: Int? = null) {
        known += Known(making, getString(title), about?.let(::getString).orEmpty(), view)
    }

    /** A button that the search finds. */
    private fun LinearLayout.command(what: Int, above: Int, tap: () -> Unit) = addView(look.button(what, tap).also { know(what, it) }, look.own(above))

    private fun LinearLayout.toggle(what: Int, about: Int, on: Boolean, turned: (Boolean) -> Unit): Toggle {
        addView(look.text().apply {
            setText(what)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO // the switch says it
            know(what, this, about)
        }, look.full(12))
        val toggle = Toggle(context, look, what, on, turned)
        addView(toggle, look.own(2))
        addView(look.text(13f, look.soft).apply { setText(about) }, look.full(4))
        return toggle
    }

    private fun line(what: Int, value: String) = getString(R.string.settings_line, getString(what), value)

    private fun listPage() = look.column().apply {
        setBackgroundColor(look.chrome)
        isClickable = true
        addView(header(Page.LIST))
        find = FindBox(context, look, R.string.settings_find, ::suggest) { go(Page.FOUND, it) }
        addView(find, look.full(8).apply {
            marginStart = epx(12)
            marginEnd = epx(12)
        })
        val list = look.scroll(look.column().apply {
            setPadding(0, epx(8), 0, epx(24))
            fun entry(icon: Int, to: Page) {
                val (row, text) = look.entry(icon, to.title) { go(to) }
                about[to] = text
                addView(row, look.full(0))
            }
            ICONS.forEach { (page, icon) -> entry(icon, page) }
        })
        suggestions = look.column()
        offer = look.scroll(suggestions).apply {
            isFillViewport = false
            background = GradientDrawable().apply {
                setColor(look.sheet)
                setStroke(epx(1), 0xFF767676.toInt())
            }
            setPadding(epx(1), epx(1), epx(1), epx(1))
            visibility = View.GONE
        }
        addView(FrameLayout(context).apply {
            addView(list, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(offer, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                marginStart = epx(12)
                marginEnd = epx(12)
            })
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    }

    // ── The search ──────────────────────────────────────────────────────────

    /** The page of what was found, as Windows' own settings have it. */
    private fun foundPage() = look.column().apply {
        setBackgroundColor(look.back)
        isClickable = true
        addView(look.column().apply {
            setBackgroundColor(look.chrome)
            resultsTitle = header(Page.FOUND)
            addView(resultsTitle)
            findAgain = FindBox(context, look, R.string.settings_find, ::showFound, ::showFound)
            addView(findAgain, look.full(8).apply {
                marginStart = epx(12)
                marginEnd = epx(12)
                bottomMargin = epx(12)
            })
        }, look.full(0))
        results = look.column().apply { setPadding(epx(12), epx(4), epx(12), epx(24)) }
        addView(look.scroll(results), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    }

    /** The key for it: from every page to the box, as Windows' leads to its own search from everywhere. */
    private fun search() {
        if (page != Page.FOUND) go(Page.LIST)
        (if (page == Page.FOUND) findAgain else find).write()
    }

    private fun go(to: Page, words: String) {
        findAgain.words = words
        go(to)
    }

    /** Whether it is on its page now: some things are only there when they can be used. */
    private fun Known.there(): Boolean {
        val top = pages.getValue(page)
        var v = view
        while (v !== top) {
            if (v.visibility != View.VISIBLE) return false
            v = v.parent as? View ?: return false
        }
        return true
    }

    /** What has all the words in its name or in what is said about it; those come first whose name begins with them. */
    private fun found(words: String): List<Known> {
        val parts = words.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return emptyList()
        val pageNames = ICONS.keys.map { Known(it, getString(it.title), about[it]?.text?.toString().orEmpty(), pages.getValue(it)) }
        return (pageNames + known.filter { it.there() })
            .filter { k -> parts.all { it in k.title.lowercase() || it in k.about.lowercase() } }
            .distinctBy { it.page to it.title }
            .sortedBy { k ->
                val title = k.title.lowercase()
                when {
                    title.startsWith(parts[0]) -> 0
                    title.split(' ').any { it.startsWith(parts[0]) } -> 1
                    parts.all { it in title } -> 2
                    else -> 3
                }
            }
    }

    private fun suggest(words: String) {
        val all = found(words)
        suggestions.removeAllViews()
        all.take(SUGGESTIONS).forEach { suggestions.addView(result(it, look.colors.accent, byResult = false), look.full(0)) }
        offer.showIf(all.isNotEmpty())
    }

    private fun showFound(words: String) {
        val all = found(words)
        results.removeAllViews()
        all.forEach { results.addView(result(it, look.fore, byResult = true), look.full(0)) }
        if (all.isEmpty() && words.isNotBlank()) results.addView(look.text().apply { text = getString(R.string.settings_found_none, words.trim()) }, look.full(6))
    }

    private fun result(what: Known, color: Int, byResult: Boolean) = look.row().apply {
        minimumHeight = epx(44)
        setPadding(epx(12), epx(6), epx(12), epx(6))
        background = look.pressed()
        addView(look.icon(ICONS.getValue(what.page), color), LinearLayout.LayoutParams(epx(16), epx(16)))
        addView(look.text().apply { text = what.title }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = epx(12) })
        setOnClickListener {
            go(what.page)
            this@SettingsActivity.byResult = byResult
            scrollTo(what.view)
        }
    }

    /** The page is moved until this is near its top. */
    private fun scrollTo(what: View) {
        if (what === pages[page]) return
        var scroll = what.parent
        while (scroll != null && scroll !is ScrollView) scroll = scroll.parent
        (scroll as? ScrollView)?.run {
            post {
                val place = Rect(0, 0, what.width, what.height)
                offsetDescendantRectToMyCoords(what, place)
                scrollTo(0, (place.top - epx(12)).coerceAtLeast(0))
            }
        }
    }

    // The launcher shortcut has its own task. Only the gear opens Settings on top of Windows.
    private fun canPin() = !isTaskRoot && intent.getBooleanExtra(FROM_WINDOWS, false) &&
        session.state == Session.State.Running && !isInMultiWindowMode &&
        !getSystemService(DevicePolicyManager::class.java).isLockTaskPermitted(packageName)

    private fun showPinning() {
        val mode = getSystemService(ActivityManager::class.java).lockTaskModeState
        val pinned = mode == ActivityManager.LOCK_TASK_MODE_PINNED
        // Unpin stays available even if Windows shuts down. Never offer to leave a managed kiosk.
        val visible = pinned || mode == ActivityManager.LOCK_TASK_MODE_NONE && canPin()
        pin.showIf(visible)
        pinHint.showIf(visible)
        pin.setText(if (pinned) R.string.unpin_screen else R.string.pin_screen)
        pinHint.setText(if (pinned) R.string.pinned_hint else R.string.pin_hint)
        pin.setOnClickListener { changePinning(mode) }
    }

    private fun changePinning(mode: Int) {
        // Never do the reverse of what the button said if Android changed state in the meantime.
        if (mode != getSystemService(ActivityManager::class.java).lockTaskModeState) return showPinning()
        try {
            when (mode) {
                ActivityManager.LOCK_TASK_MODE_PINNED -> stopLockTask()
                ActivityManager.LOCK_TASK_MODE_NONE -> if (canPin()) startLockTask() else return showPinning()
                else -> return
            }
            // Android pins the task, not this page. The system prompt does not necessarily take
            // focus or return a result. Go back to Windows and read the actual state next time.
            finish()
        } catch (_: RuntimeException) {
            Toast.makeText(this, R.string.pinning_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun systemPage(): View {
        systemBusy = Bar(this, look)
        systemState = look.text()
        restart = look.button(R.string.restart) { askPower(restart = true) }
        power = look.button()
        refreshValue = look.text(13f, look.soft)
        resolutionValue = look.text(13f, look.soft)
        aotSummary = look.text(13f, look.soft)
        aotButton = look.button(R.string.aot_precompile) { askRebuildAot() }
        return page(Page.SYSTEM, systemBusy) {
            heading(R.string.channel, first = true)
            addView(systemState, look.full(12))
            addView(restart, look.own(14))
            addView(power, look.own(14))
            know(R.string.restart, restart)
            pin = look.button()
            pinHint = look.text(13f, look.soft)
            know(R.string.pin_screen, pin, R.string.pin_hint)
            addView(pin, look.own(14))
            addView(pinHint, look.full(6))
            heading(R.string.network_default)
            networkStatus = look.text()
            addView(networkStatus, look.full(12))
            command(R.string.network_manage, 12) { openNetwork() }
            graphics = look.column().apply {
                heading(R.string.settings_graphics)
                toggle(R.string.gpu, R.string.gpu_about, session.windows.gpu) {
                    session.windows.gpu = it
                    updateRefreshLabel() // Auto depends on it
                }
                toggle(R.string.gpu_all_apps, R.string.gpu_all_apps_about, session.windows.gpuAllApps) { session.windows.gpuAllApps = it }
                addView(look.text().apply {
                    setText(R.string.refresh_rate)
                    know(R.string.refresh_rate, this)
                }, look.full(16))
                addView(refreshValue, look.full(4))
                addView(look.button(R.string.refresh_rate_change) { showRefreshRatePicker() }, look.own(10))
                toggle(R.string.show_fps, R.string.show_fps_about, session.windows.showFps) { session.windows.showFps = it }
            }
            addView(graphics)
            heading(R.string.settings_display)
            addView(resolutionValue, look.full(8))
            toggle(R.string.native_resolution, R.string.native_resolution_about, session.windows.nativeResolution) { on ->
                if (session.windows.nativeResolution != on) {
                    session.windows.nativeResolution = on
                    updateResolutionLabel()
                    askRestartForDisplay()
                }
            }
            toggle(R.string.extend_cutout, R.string.extend_cutout_about, session.windows.extendIntoCutout) { on ->
                if (session.windows.extendIntoCutout != on) {
                    session.windows.extendIntoCutout = on
                    updateResolutionLabel()
                    askRestartForDisplay()
                }
            }
            heading(R.string.settings_performance)
            toggle(R.string.aot_auto_compile, R.string.aot_auto_compile_about, session.windows.autoCompileAot) { session.windows.autoCompileAot = it }
            addView(look.text().apply {
                setText(R.string.aot_precompile)
                know(R.string.aot_precompile, this)
            }, look.full(16))
            addView(aotSummary, look.full(4))
            addView(aotButton, look.own(10))
            toggle(R.string.verbose_log, R.string.verbose_log_about, session.windows.verboseLog) { session.windows.verboseLog = it }
            if (Telephony.exists(context)) {
                heading(R.string.telephony)
                telephony = toggle(R.string.telephony_use, R.string.telephony_about, session.windows.telephony, ::changeTelephony)
                telephonyState = look.text(13f, look.soft)
                addView(telephonyState, look.full(4))
                telephonyGo = look.button(R.string.telephony_go_on) { giveTelephony() }
                addView(telephonyGo, look.own(10))
                showTelephony()
            }
            if (Bluetooth.exists(context)) {
                heading(R.string.bluetooth)
                bluetooth = toggle(R.string.bluetooth_use, R.string.bluetooth_about, session.windows.bluetooth, ::changeBluetooth)
                bluetoothState = look.text(13f, look.soft)
                addView(bluetoothState, look.full(4))
                bluetoothGo = look.button(R.string.telephony_go_on) { giveBluetooth() }
                addView(bluetoothGo, look.own(10))
                addView(look.button(R.string.bluetooth_pair) { runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } }, look.own(10))
                showBluetooth()
            }
            heading(R.string.sensors)
            toggle(R.string.share_sensors, R.string.share_sensors_about, session.windows.shareSensors) { on ->
                session.windows.shareSensors = on
                if (!on) session.sensors.end()
            }
            heading(R.string.settings_arch)
            addArchitectureInfo(this)
        }
    }

    // ── Calls and messages ──────────────────────────────────────────────────

    private fun changeTelephony(on: Boolean) {
        if (session.windows.telephony == on) return
        session.windows.telephony = on
        showTelephony()
        if (on) return Ask(this, getString(R.string.telephony_use), getString(R.string.telephony_why), R.string.wifi_go_on, R.string.wifi_no) { giveTelephony() }.show()
        // An app cannot give this back by itself.
        if (Telephony.hasRole(this)) Ask(this, getString(R.string.telephony_use), getString(R.string.telephony_give_back), R.string.camera_blocked_open) {
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
        }.show()
    }

    /** One question of Android's after the other: that for the calls first, for it brings most of the permissions. */
    private fun giveTelephony() {
        if (!session.windows.telephony) return
        if (!Telephony.hasRole(this)) {
            val roles = getSystemService(RoleManager::class.java)
            if (!roles.isRoleAvailable(RoleManager.ROLE_DIALER)) return showTelephony()
            @Suppress("DEPRECATION")
            startActivityForResult(roles.createRequestRoleIntent(RoleManager.ROLE_DIALER), ROLE)
        } else if (Telephony.PERMISSIONS.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(Telephony.PERMISSIONS, PHONE)
        } else {
            showTelephony()
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (results.isEmpty()) return
        if (code == NEARBY) {
            showBluetooth()
            // Android does not ask any more after the user has said no twice.
            if (!Bluetooth.allowed(this) && !shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)) {
                Ask(this, getString(R.string.telephony_refused), getString(R.string.bluetooth_refused_how), R.string.camera_blocked_open) { openAppInfo() }.show()
            }
        }
        if (code != PHONE) return
        showTelephony()
        if (results.any { it != PackageManager.PERMISSION_GRANTED }) telephonyRefused()
    }

    /** By the user, or by Android itself: it keeps both from apps that do not come from a store, until the user allows it on the app's page. */
    private fun telephonyRefused() {
        showTelephony()
        if (isFinishing) return
        Ask(this, getString(R.string.telephony_refused), getString(R.string.telephony_refused_how), R.string.camera_blocked_open) {
            openAppInfo()
        }.show()
    }

    private fun openAppInfo() = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    private fun showTelephony() {
        telephony ?: return
        val on = session.windows.telephony
        val ready = Telephony.ready(this, session.windows)
        telephonyGo.showIf(on && !ready)
        val runs = session.state == Session.State.Running
        val says = when {
            on && !ready -> R.string.telephony_missing
            ready && runs && !session.windows.telephonyRuns || !on && runs && session.windows.telephonyRuns -> R.string.telephony_restart
            else -> null
        }
        telephonyState.showIf(says != null)
        says?.let(telephonyState::setText)
    }

    // ── Bluetooth ───────────────────────────────────────────────────────────

    private fun changeBluetooth(on: Boolean) {
        if (session.windows.bluetooth == on) return
        session.windows.bluetooth = on
        showBluetooth()
        if (on) giveBluetooth()
    }

    private fun giveBluetooth() {
        if (session.windows.bluetooth && !Bluetooth.allowed(this)) requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), NEARBY)
    }

    private fun showBluetooth() {
        bluetooth ?: return
        val on = session.windows.bluetooth
        val ready = Bluetooth.ready(this, session.windows)
        bluetoothGo.showIf(on && !ready)
        val says = when {
            on && !ready -> R.string.bluetooth_missing
            session.state == Session.State.Running && ready != session.windows.bluetoothRuns -> R.string.telephony_restart
            else -> null
        }
        bluetoothState.showIf(says != null)
        says?.let(bluetoothState::setText)
    }

    private fun addArchitectureInfo(parent: LinearLayout) {
        val uname = runCatching { Os.uname() }.getOrNull()
        val machine = uname?.machine ?: System.getProperty("os.arch").orEmpty()
        val kernel = uname?.release?.substringBefore('-') ?: System.getProperty("os.version").orEmpty()
        val soc = if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL.isNotBlank() && Build.SOC_MODEL != Build.UNKNOWN) {
            Build.SOC_MODEL
        } else {
            Build.HARDWARE
        }
        val cores = Runtime.getRuntime().availableProcessors()
        val abi64 = Build.SUPPORTED_64_BIT_ABIS.joinToString(", ")
        val abi32 = Build.SUPPORTED_32_BIT_ABIS.joinToString(", ")

        val cpuSummary = listOf(soc, machine, getString(R.string.arch_cores, cores)).filter { it.isNotBlank() }.joinToString(" · ")
        val osSummary = if (kernel.isNotBlank()) {
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · Linux $kernel"
        } else {
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        }
        val abi64Summary = abi64.ifBlank { getString(R.string.arch_none) }
        val abi32Summary = abi32.ifBlank { getString(R.string.arch_none_64_only) }

        for ((label, value) in listOf(
            R.string.arch_cpu_label to cpuSummary,
            R.string.arch_os_label to osSummary,
            R.string.arch_abi64_label to abi64Summary,
            R.string.arch_abi32_label to abi32Summary,
            R.string.arch_wow32_label to getString(R.string.arch_wow32_value),
        )) {
            parent.addView(look.text(13f, look.soft).apply { text = line(label, value) }, look.full(6))
        }
        val note = if (abi32.isBlank()) {
            getString(R.string.arch_wow32_note_64only)
        } else {
            getString(R.string.arch_wow32_note_dual, abi32)
        }
        parent.addView(look.text(13f, look.soft).apply { text = note }, look.full(10))
    }

    private fun showNetwork() {
        val n = network ?: return
        if (n.current != null && n.kind == "none") return
        val transport = getString(when (n.kind) {
            "wifi" -> R.string.network_wifi
            "cell" -> R.string.network_cell
            "eth" -> R.string.network_eth
            "other" -> R.string.network_other
            else -> R.string.network_none
        })
        val details = buildList {
            add(transport)
            if (n.vpn) add("VPN")
            if (n.metered) add(getString(R.string.network_metered))
            if (n.privateDns) add(getString(R.string.network_private_dns))
        }.joinToString(" · ")
        val status = when {
            n.blocked -> R.string.network_blocked
            n.portal -> R.string.network_sign_in
            n.validated -> R.string.network_online
            else -> R.string.network_unknown
        }
        networkStatus.text = if (n.current == null) details else "$details\n" + getString(status)
    }

    private fun openNetwork() {
        if (settingsBarred()) return
        for (action in listOf(Settings.Panel.ACTION_INTERNET_CONNECTIVITY, Settings.Panel.ACTION_WIFI, Settings.ACTION_WIFI_SETTINGS)) {
            try {
                startActivity(Intent(action))
                return
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        Toast.makeText(this, R.string.network_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun filesPage(): View {
        val portal = WebPortal.get(this)
        portalStatus = look.text(13f, look.soft).apply {
            setOnClickListener {
                if (portal.running) {
                    val url = portal.primaryUrl()
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("WinDroid Web Portal", url))
                    Toast.makeText(this@SettingsActivity, R.string.copied, Toast.LENGTH_SHORT).show()
                }
            }
        }
        portalToggle = Toggle(this, look, R.string.portal_title, portal.running) { on ->
            if (portalSyncing) return@Toggle
            if (on) {
                if (!portal.start()) {
                    Toast.makeText(this, R.string.portal_start_failed, Toast.LENGTH_LONG).show()
                }
            } else {
                portal.stop()
            }
            showPortalState()
        }
        return page(Page.FILES) {
            heading(R.string.files_title, first = true)
            addView(look.text(13f, look.soft).apply { setText(R.string.files_settings_subtitle) }, look.full(10))
            command(R.string.files_title, 12) { open(FilesActivity::class.java) }

            heading(R.string.installer_title)
            addView(look.text(13f, look.soft).apply { setText(R.string.installer_settings_subtitle) }, look.full(10))
            command(R.string.installer_title, 12) { open(InstallActivity::class.java) }

            heading(R.string.store)
            toggle(R.string.store_instead, R.string.store_instead_about, session.windows.ownStore) { session.windows.ownStore = it }
            command(R.string.store_open, 12) { open(StoreActivity::class.java) }

            heading(R.string.portal_title)
            addView(portalToggle, look.own(8))
            addView(portalStatus, look.full(6))
        }
    }

    private fun open(page: Class<out Activity>) {
        startActivity(Intent(this, page))
        atOnce()
    }

    private fun showPortalState() {
        val portal = WebPortal.get(this)
        portalSyncing = true
        portalToggle.isChecked = portal.running
        portalSyncing = false
        if (portal.running) {
            val urls = portal.urls().joinToString(" · ")
            portalStatus.setTextColor(look.colors.accent)
            portalStatus.text = getString(R.string.portal_running_url, urls)
            tell(Page.FILES, getString(R.string.portal_running_url, portal.primaryUrl()))
        } else {
            portalStatus.setTextColor(look.soft)
            portalStatus.setText(R.string.portal_stopped_hint)
            tell(Page.FILES, getString(R.string.files_settings_subtitle))
        }
    }

    private fun supportedRefreshRates(): List<Int> {
        val d = display ?: return listOf(60)
        val cur = d.mode ?: return listOf(60)
        val sameSize = d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }.ifEmpty { listOf(cur) }
        return sameSize.map { kotlin.math.round(it.refreshRate).toInt().coerceIn(30, 240) }.distinct().sorted()
    }

    private fun updateRefreshLabel() {
        val rates = supportedRefreshRates()
        val maxHz = rates.maxOrNull() ?: 60
        session.displayMaxRefreshRate = maxHz
        val chosen = session.windows.refreshRate
        val rate = if (chosen <= 0) getString(R.string.refresh_rate_auto_value, session.windows.autoRefreshRate(maxHz)) else getString(R.string.refresh_rate_hz, chosen)
        refreshValue.text = "$rate\n${getString(R.string.gpu_about)}" // the kernel is told when it starts (Windows.startKernel)
    }

    private fun showRefreshRatePicker() {
        val rates = supportedRefreshRates()
        val maxHz = rates.maxOrNull() ?: 60
        val values = listOf(0) + rates
        val labels = values.map { hz ->
            if (hz == 0) getString(R.string.refresh_rate_auto_value, session.windows.autoRefreshRate(maxHz)) else getString(R.string.refresh_rate_hz, hz)
        }.toTypedArray()
        val selected = values.indexOf(session.windows.refreshRate).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.refresh_rate_dialog_title)
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                session.windows.refreshRate = values[which]
                updateRefreshLabel()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateResolutionLabel() {
        val (w, h) = session.targetResolution()
        resolutionValue.text = if (session.windows.nativeResolution) {
            getString(R.string.display_resolution_native, w, h)
        } else {
            getString(R.string.display_resolution_default, w, h)
        }
    }

    private fun askRestartForDisplay() {
        val same = session.targetResolution() == session.sessionWidth to session.sessionHeight
        if (session.state == Session.State.Running && !session.settingUp && !same) askPower(restart = true, why = getString(R.string.display_restart_message))
    }

    private fun updateAotSummary() {
        val info = session.windows.aotCacheInfo()
        aotSummary.text = if (info.moduleCount > 0) {
            getString(R.string.aot_summary_cached, info.moduleCount, Formatter.formatShortFileSize(this, info.totalBytes))
        } else {
            getString(R.string.aot_summary_empty)
        }
        aotButton.isEnabled = session.windows.isImageInstalled() && session.state !is Session.State.Unpacking
    }

    private fun askRebuildAot() = Ask(
        this,
        getString(R.string.aot_confirm_title),
        getString(R.string.aot_confirm_message),
        R.string.aot_confirm_action,
    ) {
        session.rebuildAot()
        openWindows()
    }.show()
    private fun imagePage(): View {
        imageState = look.text()
        imagePace = look.text(13f, look.soft)
        imageBar = Bar(this, look)
        imageDownload = look.button { askDownload() }
        imagePick = look.button(R.string.pick) { pick() }
        imageVersion = look.text()
        imageDetails = look.column()
        imageMore = look.button(R.string.image_details) {
            detailed = true
            showDetails()
        }
        return page(Page.IMAGE) {
            heading(R.string.image_section_update, first = true)
            addView(imageState, look.full(12))
            addView(imageBar, look.full(14))
            addView(imagePace, look.full(8))
            addView(imageDownload, look.own(14))
            imageFile = look.column().apply {
                heading(R.string.image_section_file)
                addView(look.text().apply { setText(R.string.image_file_about) }, look.full(12))
                addView(imagePick, look.own(14))
            }
            addView(imageFile)
            heading(R.string.image_section_about)
            addView(imageVersion, look.full(12))
            addView(imageDetails)
            addView(imageMore, look.own(14))
        }
    }

    private fun updatePage(): View {
        updateState = look.text()
        updateBar = Bar(this, look)
        updateNotes = look.text(13f, look.soft).apply {
            // The button below is to be seen without moving the page. A tap shows the rest.
            maxLines = NOTES
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { maxLines = if (maxLines == NOTES) Int.MAX_VALUE else NOTES }
        }
        updateGo = look.button()
        return page(Page.UPDATE) {
            heading(R.string.update_section_state, first = true)
            addView(updateState, look.full(12))
            addView(updateBar, look.full(14))
            addView(updateNotes, look.full(8))
            addView(updateGo, look.own(14))
            heading(R.string.update_section_settings)
            toggle(R.string.settings_auto_update, R.string.settings_auto_update_about, updater.autoUpdateEnabled) { on ->
                updater.autoUpdateEnabled = on
                if (on) updater.checkIfDue()
            }
            heading(R.string.update_section_about)
            val version = "${updater.installedVersionName} (${updater.installedVersionCode})${if (BuildConfig.DEBUG) " · debug" else ""}"
            addView(look.text().apply { text = getString(R.string.settings_version, version) }, look.full(12))
        }
    }

    // ── How it is ───────────────────────────────────────────────────────────

    /** What the list says of a page; [news] is in the accent's colour. */
    private fun tell(of: Page, what: String, news: Boolean = false) = about.getValue(of).run {
        text = what
        setTextColor(if (news) look.colors.accent else look.soft)
    }

    private fun showWindows() {
        val s = session.state
        val w = session.windows
        val says = getString(
            when (s) {
                Session.State.Running -> if (session.settingUp) R.string.setting_up else R.string.running
                Session.State.Starting -> R.string.starting
                Session.State.Closing -> R.string.closing
                is Session.State.Unpacking -> s.work.title
                is Session.State.Failed -> R.string.failed
                is Session.State.Choose -> s.ask.title
                Session.State.Off, Session.State.Limited -> if (w.lacksPack()) R.string.image_installed_none else R.string.off
            },
        )
        systemState.text = says
        systemBusy.showIf(s == Session.State.Starting || s == Session.State.Closing || s is Session.State.Unpacking)
        tell(Page.SYSTEM, says)
        showPinning()
        val off = s == Session.State.Off || s == Session.State.Limited || s is Session.State.Failed || s is Session.State.Choose
        restart.showIf(s == Session.State.Running && !session.settingUp)
        power.showIf(s == Session.State.Running || off && !w.lacksPack())
        if (off) {
            power.setText(R.string.turn_on)
            power.setOnClickListener {
                // The page of the image says that there is a new one; who starts Windows here does not want it now.
                if (w.hasImageUpdate()) session.skipImageUpdate() else session.start()
                openWindows()
            }
        } else {
            power.setText(R.string.turn_off)
            power.setOnClickListener { askPower(restart = false) }
        }
        graphics.showIf(w.gpuDriver())
        updateRefreshLabel()
        updateResolutionLabel()
        updateAotSummary()
        showImage(s)
    }

    private fun showImage(s: Session.State) {
        val w = session.windows
        val there = w.packed || w.isImageInstalled()
        val tag = w.installedImageTag()
        val version = when {
            w.packed -> getString(R.string.image_installed_builtin)
            !there -> getString(R.string.image_installed_none)
            tag == null -> getString(R.string.image_installed_unknown)
            tag.startsWith(Windows.LOCAL_TAG_PREFIX) -> getString(R.string.image_installed_local)
            else -> getString(R.string.image_installed, tag)
        }
        imageVersion.text = version
        val newer = w.hasImageUpdate(evenSkipped = true)
        val coming = s as? Session.State.Unpacking
        val begun = w.downloaded()
        imageState.text = when {
            coming != null -> getString(coming.work.title)
            w.packed -> getString(R.string.image_hint_packed)
            begun > 0 -> getString(R.string.image_hint_begun, w.imageTag, Formatter.formatShortFileSize(this, begun))
            !there -> getString(R.string.image_hint_none, w.imageTag)
            newer -> getString(R.string.image_hint_update, w.imageTag)
            else -> getString(R.string.image_hint_ok)
        }
        imageBar.showIf(coming != null)
        imageBar.done = coming?.done
        val pace = listOfNotNull(coming?.done?.let { "${(it * 100).toInt()}%" }, coming?.amount, coming?.pace).joinToString(" · ")
        imagePace.text = pace
        imagePace.showIf(pace.isNotEmpty())
        when {
            coming != null -> tell(Page.IMAGE, listOfNotNull(getString(coming.work.title), coming.done?.let { "${(it * 100).toInt()}%" }).joinToString(" · "), news = true)
            there && newer -> tell(Page.IMAGE, getString(R.string.image_status_update, w.imageTag), news = true)
            there && !w.packed -> tell(Page.IMAGE, "$version · ${getString(R.string.image_status_ok)}")
            else -> tell(Page.IMAGE, version)
        }

        // With Windows' files in the app a newer app brings them.
        val may = !w.packed && w.unfit() == null
        imageDownload.showIf(may && coming == null)
        imageDownload.setText(if (there) R.string.download_update else R.string.download_image)
        imageFile.showIf(may)
        imageDownload.isEnabled = session.canChangeImage
        imagePick.isEnabled = session.canChangeImage
        showDetails()
    }

    private fun showDetails() {
        imageMore.showIf(!detailed)
        imageDetails.removeAllViews()
        if (!detailed) return
        val w = session.windows
        fun detail(what: Int, value: String) = imageDetails.addView(look.text().apply {
            text = line(what, value)
            setTextIsSelectable(true)
        }, look.full(8))
        detail(R.string.image_target_label, "${w.imageTag} (${w.imageAsset})")
        val overlay = w.overlayInfo
        detail(
            R.string.image_overlay_label,
            if (overlay.fileCount > 0) getString(R.string.image_overlay_summary, overlay.fileCount, Formatter.formatShortFileSize(this, overlay.totalBytes)) else getString(R.string.image_overlay_none),
        )
        w.installedImageSha256()?.let { detail(R.string.image_sha_label, it) }
    }

    private fun showUpdate(s: AppUpdater.State) {
        fun size(bytes: Long) = Formatter.formatShortFileSize(this, bytes)
        var update: UpdateManifest? = null
        var done: Float? = null
        var waits = false
        var go: Pair<Int, () -> Unit>? = null
        val check = R.string.update_action_check to updater::checkNow
        updateState.text = when (s) {
            AppUpdater.State.Idle -> {
                update = updater.pendingUpdate
                go = if (update != null) R.string.update_action_download to updater::checkNow else check
                if (update != null) getString(R.string.update_status_available, update.versionName, size(update.size)) else checkedAt() ?: getString(R.string.update_status_never_checked)
            }
            AppUpdater.State.Checking -> {
                waits = true
                getString(R.string.update_status_checking)
            }
            AppUpdater.State.UpToDate -> {
                go = check
                listOfNotNull(getString(R.string.update_status_up_to_date), checkedAt()).joinToString("\n")
            }
            is AppUpdater.State.Downloading -> {
                update = s.update
                waits = true
                done = if (s.update.size > 0) (s.bytes.toFloat() / s.update.size).coerceIn(0f, 1f) else null
                getString(R.string.update_status_downloading, s.update.versionName, size(s.bytes), size(s.update.size))
            }
            is AppUpdater.State.Ready -> {
                update = s.update
                go = R.string.update_action_install to { updater.install(this) }
                getString(R.string.update_status_ready, s.update.versionName, size(s.update.size))
            }
            is AppUpdater.State.Installing -> {
                update = s.update
                waits = true
                getString(R.string.update_status_installing)
            }
            is AppUpdater.State.Failed -> {
                go = R.string.update_action_retry to updater::checkNow
                getString(R.string.update_status_failed, AppUpdater.describe(this, s.reason))
            }
        }
        updateBar.showIf(waits)
        updateBar.done = done
        val notes = update?.let(::notes).orEmpty()
        updateNotes.text = notes
        updateNotes.showIf(notes.isNotEmpty())
        updateGo.showIf(go != null)
        go?.let { (what, tap) ->
            updateGo.setText(what)
            updateGo.setOnClickListener { tap() }
        }
        if (update != null) tell(Page.UPDATE, getString(R.string.update_row_available, update.versionName), news = true)
        else tell(Page.UPDATE, getString(R.string.settings_version, updater.installedVersionName))
    }

    private fun notes(update: UpdateManifest): String {
        val w = session.windows
        val installed = w.installedImageTag()?.removePrefix(Windows.LOCAL_TAG_PREFIX)
        val image = if (!w.packed && update.imageTag.isNotEmpty() && installed != null && installed != update.imageTag) getString(R.string.update_prompt_image_note, update.imageTag) else null
        return listOfNotNull(update.brief.ifEmpty { null }, image).joinToString("\n\n")
    }

    private fun checkedAt(): String? {
        val at = updater.lastCheckedAt.takeIf { it > 0L } ?: return null
        val now = System.currentTimeMillis()
        val ago = if (now - at in 0 until DateUtils.MINUTE_IN_MILLIS) getString(R.string.update_just_now) else DateUtils.getRelativeTimeSpanString(at, now, DateUtils.MINUTE_IN_MILLIS).toString()
        return getString(R.string.update_last_checked, ago)
    }

    // ── What the user is asked ──────────────────────────────────────────────

    /** What it means to stop Windows now. */
    private fun warning() = getString(if (session.settingUp) R.string.image_ask_setting_up else R.string.image_ask_running)

    private fun askPower(restart: Boolean, why: String? = null) {
        val current = session.link ?: return
        val message = when {
            restart -> R.string.restart_confirm
            session.settingUp -> R.string.image_ask_setting_up
            else -> R.string.settings_turn_off_confirm
        }
        Ask(
            this, getString(if (restart) R.string.restart_title else R.string.turn_off_title),
            listOfNotNull(why, getString(message)).joinToString("\n\n"), if (restart) R.string.restart else R.string.turn_off,
        ) {
            if (session.confirmPower(current, restart)) openWindows()
        }.show()
    }

    private fun askDownload() {
        val w = session.windows
        val go = {
            session.download()
            openWindows()
        }
        val again = if (w.isImageInstalled() && !w.hasImageUpdate(evenSkipped = true)) getString(R.string.image_ask_again, w.imageTag) else null
        val stops = if (session.on) warning() else null
        val text = listOfNotNull(again, stops)
        if (text.isEmpty()) go() else Ask(this, getString(R.string.download_update), text.joinToString("\n\n"), if (again != null) R.string.image_again else R.string.image_update, act = go).show()
    }

    /** Android has no type for a pack, so every file can be chosen. */
    private fun pick() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PACK)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "$e", Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code == ROLE) return if (Telephony.hasRole(this)) giveTelephony() else telephonyRefused()
        val pack = (if (code == PACK) data?.data else null) ?: return
        session.check(pack, wrong = { why ->
            if (!isFinishing && !isDestroyed) Ask(this, getString(R.string.pick), why, no = null).show()
        }) { name -> if (!isFinishing && !isDestroyed) askTake(pack, name) }
    }

    private fun askTake(pack: Uri, name: String) {
        val go = {
            session.take(pack)
            openWindows()
        }
        if (session.on) Ask(this, getString(R.string.pick), "$name\n\n${warning()}", R.string.image_import, act = go).show() else go()
    }

    // ── Logs ────────────────────────────────────────────────────────────────

    /** Tabs above and commands below, as Windows' Alarms & Clock has them. A finger that goes sideways changes the tab, too. */
    private fun logsPage() = look.column().apply {
        setBackgroundColor(look.back)
        isClickable = true
        addView(header(Page.LOGS))
        tabs = LogSource.entries.associateWith { source ->
            look.column().apply {
                background = look.pressed()
                contentDescription = getString(source.title)
                addView(look.text().apply {
                    setText(source.title)
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(MATCH_PARENT, epx(40)))
                addView(View(context), LinearLayout.LayoutParams(MATCH_PARENT, epx(4)))
                setOnClickListener { showLogOf(source) }
            }
        }
        addView(look.row().apply {
            gravity = Gravity.CENTER
            setBackgroundColor(look.band)
            tabs.values.forEach { addView(it, LinearLayout.LayoutParams(epx(96), WRAP_CONTENT)) }
        }, look.full(0))
        logText = look.text(10f).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(epx(12), epx(12), epx(12), epx(12))
        }
        logScroll = look.scroll(logText)
        addView(Sideways(context) { step ->
            val there = LogSource.entries.filter { tabs.getValue(it).visibility == View.VISIBLE }
            there.getOrNull(there.indexOf(logSource) + step)?.let(::showLogOf)
        }.apply { addView(logScroll) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        addView(commands())
    }

    /** Windows' bar of commands: signs, and their names once the three dots are tapped. */
    private fun commands() = look.row().apply {
        setBackgroundColor(look.band)
        gravity = Gravity.END or Gravity.TOP
        val name = look.text(12f).apply {
            setText(R.string.copy)
            gravity = Gravity.CENTER
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(look.column().apply {
            contentDescription = getString(R.string.copy)
            background = look.pressed()
            addView(look.icon(R.drawable.ic_copy, look.fore).apply { setPadding(0, epx(14), 0, epx(14)) }, LinearLayout.LayoutParams(MATCH_PARENT, epx(48)))
            addView(name, LinearLayout.LayoutParams(MATCH_PARENT, epx(20)))
            setOnClickListener { copyLog() }
        }, LinearLayout.LayoutParams(epx(68), WRAP_CONTENT))
        addView(look.iconButton(R.drawable.ic_more, R.string.more) { name.showIf(name.visibility != View.VISIBLE) }, LinearLayout.LayoutParams(epx(48), epx(48)))
    }

    private fun logFile(source: LogSource): File = when (source) {
        LogSource.KERNEL -> session.windows.kernelLog
        LogSource.UNPACK -> session.windows.unpackLog
        LogSource.PREVIOUS -> File(filesDir, "kernel.last.log")
    }

    private fun showLogSizes() {
        val sizes = listOf(LogSource.KERNEL, LogSource.UNPACK).filter { logFile(it).length() > 0 }
            .map { "${getString(it.title)} ${Formatter.formatShortFileSize(this, logFile(it).length())}" }
        tell(Page.LOGS, sizes.joinToString(" · ").ifEmpty { getString(R.string.settings_logs_empty) })
    }

    /** The log of what is happening, or has happened last. */
    private fun chooseLog() {
        val unpacks = session.state is Session.State.Unpacking || logFile(LogSource.KERNEL).length() == 0L
        tabs.getValue(LogSource.PREVIOUS).showIf(logFile(LogSource.PREVIOUS).length() > 0)
        showLogOf(if (unpacks && logFile(LogSource.UNPACK).length() > 0) LogSource.UNPACK else LogSource.KERNEL)
    }

    private fun showLogOf(which: LogSource) {
        logSource = which
        tabs.forEach { (source, tab) ->
            val on = source == which
            tab.isSelected = on
            tab as LinearLayout
            (tab.getChildAt(0) as TextView).setTextColor(if (on) look.colors.accent else look.soft)
            tab.getChildAt(1).setBackgroundColor(if (on) look.colors.accent else 0)
        }
        showLog(end = true)
    }

    /** Who reads at its end sees what comes; who has moved up, or marked something, is left where they are. */
    private fun showLog(end: Boolean = false) {
        if (!end && logText.hasSelection()) return
        val text = Windows.tail(logFile(logSource), 32_000).ifEmpty { getString(R.string.settings_logs_empty) }
        if (!end && text == logText.text.toString()) return
        val follow = end || logScroll.scrollY + logScroll.height >= logText.height - epx(24)
        logText.text = text
        if (follow) logScroll.post { logScroll.scrollTo(0, logText.height) }
    }

    /** From Android 13 on Android says itself that something was copied. */
    private fun copyLog() {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(getString(R.string.log), Windows.tail(logFile(logSource), 200_000)))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    /** Takes a finger that goes sideways away from what is in it: 1, to what is on the right, or -1. */
    @SuppressLint("ViewConstructor")
    private class Sideways(context: Context, private val go: (Int) -> Unit) : FrameLayout(context) {
        private val far = ViewConfiguration.get(context).scaledTouchSlop * 3
        private var x = 0f
        private var y = 0f

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                x = e.x
                y = e.y
            }
            return e.actionMasked == MotionEvent.ACTION_MOVE && abs(e.x - x) > far && abs(e.x - x) > 2 * abs(e.y - y)
        }

        @SuppressLint("ClickableViewAccessibility") // the tabs can be tapped
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_UP) go(if (e.x < x) 1 else -1)
            return true
        }
    }

    companion object {
        /** Extra: which page to open; [LOGS], [SEARCH] or none. */
        const val PAGE = "page"
        const val LOGS = "logs"

        /** The list of pages, ready to search. */
        const val SEARCH = "search"

        /** Extra: opened over Windows, which is seen again after it, and not from the launcher. */
        const val FROM_WINDOWS = "from_windows"

        /** The pages of the list, and their pictures. */
        private val ICONS = linkedMapOf(
            Page.SYSTEM to R.drawable.ic_system, Page.FILES to R.drawable.ic_files, Page.IMAGE to R.drawable.ic_image,
            Page.UPDATE to R.drawable.ic_update, Page.LOGS to R.drawable.ic_log,
        )

        /** The numbers of the questions for calls and messages. */
        private const val ROLE = 11
        private const val PHONE = 12
        private const val NEARBY = 13

        /** So many places are offered while one writes; Enter shows all. */
        private const val SUGGESTIONS = 5

        /** So many lines of what is new are shown at first. */
        private const val NOTES = 5

        /** The number of the question for a file. */
        private const val PACK = 1
    }
}

/**
 * Whether Android opens none of its settings now, as the app is pinned; the user is told then. startActivity does not say so: the page
 * closes itself at once, and a panel, which has a task of its own, does not come at all.
 */
internal fun Activity.settingsBarred(): Boolean {
    if (getSystemService(ActivityManager::class.java).lockTaskModeState != ActivityManager.LOCK_TASK_MODE_PINNED) return false
    Toast.makeText(this, R.string.pinned_no_settings, Toast.LENGTH_LONG).show()
    return true
}

/**
 * The page that was just started, or left, comes or goes without Android's movement. Windows and the app's settings are in the same place,
 * with the same bars around them: those stay as they are, and only the page between them moves.
 */
@Suppress("DEPRECATION") // what is new is only for a page as a whole, not for one that is being started
internal fun Activity.atOnce() = overridePendingTransition(0, 0)

internal fun View.showIf(yes: Boolean) {
    visibility = if (yes) View.VISIBLE else View.GONE
}
