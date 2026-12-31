package run.w10m.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.TelecomManager
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import run.w10m.app.Calls.state

/** A call, when Windows is not there to show it: dark in both of Windows' themes, as the page of its Phone is. */
class CallActivity : Activity() {
    private lateinit var look: Look
    private lateinit var root: FrameLayout
    private lateinit var who: TextView
    private lateinit var how: TextView
    private lateinit var first: Button
    private lateinit var second: Button
    private lateinit var more: View
    private lateinit var keys: View
    private lateinit var speaker: Button
    private lateinit var mute: Button
    private lateinit var hold: Button
    private var asked: AskChoice? = null
    private val main = Handler(Looper.getMainLooper())
    private val watcher = ::show
    private val clock = object : Runnable {
        override fun run() {
            time()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        look = Look(this, Colors(light = false, accent = Colors.of(this).accent))
        who = look.text(34f, face = Look.Face.LIGHT).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        how = look.text(color = look.soft)
        first = look.button()
        second = look.button()
        speaker = look.button(R.string.call_speaker) { Calls.tapped(Calls.SPEAKER) }
        mute = look.button(R.string.call_mute) { Calls.tapped(Calls.MUTE) }
        hold = look.button(R.string.call_hold) { Calls.first?.let { if (it.state == Calls.HELD) it.call.unhold() else it.call.hold() } }
        keys = look.keypad({ Calls.tone(it) }, { Calls.tone(null) }).apply { visibility = View.GONE }
        more = look.column().apply {
            addView(look.pair(speaker, mute), look.full(0))
            addView(look.pair(hold, look.button(R.string.call_keys) { keys.visibility = if (keys.visibility == View.VISIBLE) View.GONE else View.VISIBLE }), look.full(8))
        }
        root = FrameLayout(this).apply {
            setBackgroundColor(0xFF1F1F1F.toInt())
            addView(look.column().apply {
                addView(who, look.full(48))
                addView(how, look.full(8))
                addView(View(context), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                addView(keys, look.full(0))
                addView(more, look.full(16))
                addView(look.pair(first, second), look.full(24))
            }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left + look.epx(16), b.top, b.right + look.epx(16), b.bottom + look.epx(16))
                insets
            }
        }
        setContentView(root)
        Look.bars(this)
        Look.dress(this, light = false)
    }

    override fun onStart() {
        super.onStart()
        Calls.watch(watcher)
        show()
        clock.run()
    }

    override fun onStop() {
        Calls.tone(null)
        Calls.unwatch(watcher)
        main.removeCallbacks(clock)
        super.onStop()
    }

    private fun show() {
        val one = Calls.first
        if (one == null) return finish()
        val rings = one.state == Calls.RINGS
        who.text = Calls.name(one).ifEmpty { getString(R.string.call_withheld) }
        time()
        first.setText(if (rings) R.string.call_answer else R.string.call_end)
        first.setOnClickListener { if (rings) Calls.answer(one) else Calls.hangUp(one) }
        second.setText(R.string.call_ignore)
        second.setOnClickListener { Calls.hangUp(one) }
        second.visibility = if (rings) View.VISIBLE else View.GONE
        more.visibility = if (rings) View.GONE else View.VISIBLE
        if (rings) keys.visibility = View.GONE
        @Suppress("DEPRECATION")
        speaker.setText(if (Calls.audio?.route == CallAudioState.ROUTE_SPEAKER) R.string.call_speaker_off else R.string.call_speaker)
        mute.setText(if (Calls.audio?.isMuted == true) R.string.call_mute_off else R.string.call_mute)
        hold.setText(if (one.state == Calls.HELD) R.string.call_go_on else R.string.call_hold)
        chooseCard(one)
    }

    /** With two cards and none chosen in Android's settings, it waits for this. */
    @Suppress("DEPRECATION")
    private fun chooseCard(one: Calls.One) {
        if (one.call.state != Call.STATE_SELECT_PHONE_ACCOUNT) {
            asked?.dismiss()
            asked = null
            return
        }
        if (asked != null) return
        val telecom = getSystemService(TelecomManager::class.java)
        val cards = try {
            telecom.callCapablePhoneAccounts
        } catch (_: SecurityException) {
            emptyList()
        }
        if (cards.isEmpty()) return one.call.disconnect()
        asked = AskChoice(this, getString(R.string.call_which_card), null, cards.map { card ->
            (telecom.getPhoneAccount(card)?.label ?: card.id) to { one.call.phoneAccountSelected(card, false) }
        }).apply {
            show()
            setOnCancelListener { one.call.disconnect() }
        }
    }

    private fun time() {
        val one = Calls.first ?: return
        how.text = if (one.state == Calls.ON && one.since > 0) DateUtils.formatElapsedTime((SystemClock.elapsedRealtime() - one.since) / 1000) else getString(Calls.says(one))
    }

    override fun onDestroy() {
        asked?.dismiss()
        super.onDestroy()
    }

    companion object {
        /** Android lets the app for calls do this from anywhere, while there is one. */
        fun open(context: Context) {
            runCatching { context.startActivity(Intent(context, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }
}

/** The twelve keys. [up] comes after each [down]. */
@SuppressLint("ClickableViewAccessibility")
fun Look.keypad(down: (Char) -> Unit, up: () -> Unit) = column().apply {
    for (row in listOf("123", "456", "789", "*0#")) addView(row().apply {
        for (c in row) addView(button().apply {
            text = c.toString()
            textSize = 20f
            setOnClickListener { } // for a screen reader, whose tap is no touch
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { v.isPressed = true; down(c) }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; up() }
                }
                true
            }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    if (action != android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) return super.performAccessibilityAction(host, action, args)
                    down(c)
                    host.postDelayed(up, 150)
                    return true
                }
            }
        }, LinearLayout.LayoutParams(0, epx(52), 1f).apply { setMargins(epx(2), epx(2), epx(2), epx(2)) })
    }, full(0))
}

/**
 * Where a number comes that is tapped in another app: Android wants this of the app for calls. Nothing is called before the
 * user says so.
 */
class DialActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val look = Look(this)
        val number = look.text(28f, face = Look.Face.LIGHT).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = look.epx(56)
            maxLines = 2
            text = savedInstanceState?.getString(NUMBER) ?: given(intent)
        }
        this.number = number
        val call = look.button(R.string.call_dial) {
            val to = number.text.toString()
            if (to.isNotEmpty() && Calls.place(this, to)) finish()
        }
        val delete = look.button(R.string.call_delete) { number.text = number.text.dropLast(1) }
        delete.setOnLongClickListener { number.text = ""; true }
        val root = look.column().apply {
            setBackgroundColor(look.back)
            addView(look.heading(getString(R.string.call_title)), look.full(12))
            addView(View(context), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(number, look.full(0))
            addView(look.keypad({ number.append(it.toString()) }, {}), look.full(12))
            addView(look.pair(call, delete), look.full(12))
            setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left + look.epx(16), b.top, b.right + look.epx(16), b.bottom + look.epx(16))
                insets
            }
        }
        setContentView(root, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { height = MATCH_PARENT })
        Look.bars(this)
        Look.dress(this, look.colors.light)
    }

    private lateinit var number: TextView

    private fun given(intent: Intent) = intent.data?.takeIf { it.scheme == "tel" }?.schemeSpecificPart.orEmpty().filter { it.isDigit() || it in "+*#,;" }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        given(intent).let { if (it.isNotEmpty()) number.text = it }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString(NUMBER, number.text.toString())
    }

    private companion object {
        const val NUMBER = "number"
    }
}
