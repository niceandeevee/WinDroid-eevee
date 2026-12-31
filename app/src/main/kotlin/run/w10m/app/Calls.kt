package run.w10m.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.TelephonyManager
import android.util.Log

/**
 * Android's calls: Windows' Phone shows them while the user is in Windows, [CallActivity] at any other time, and a notification
 * always. Android itself makes them, and has the sound of them; this only says what the user wants. Main thread only.
 */
object Calls {
    /** One call. The kernel gives the ids of those that are dialled in Windows, below 1000. */
    class One(val call: Call, var id: Int) {
        var since = 0L // when it was first on, by the clock that counts from the start of the phone
    }

    val all = ArrayList<One>()
    private var service: PhoneService? = null
    private var windows: Telephony? = null
    private var ids = FIRST
    private val main = Handler(Looper.getMainLooper())

    /** Dialled in Windows, and Android has not come with the call yet. */
    private val dialled = LinkedHashMap<Int, Runnable>()
    /** The kernel hears once that a call has ended, and why. */
    private val over = ArrayList<String>()
    private var watchers = emptyList<() -> Unit>()
    private var earpiece: PowerManager.WakeLock? = null

    /** The one that matters most: what rings, then what is on. */
    val first get() = all.firstOrNull { it.state == RINGS } ?: all.firstOrNull { it.state == GOES_OUT } ?: all.firstOrNull { it.state == ON } ?: all.firstOrNull()

    fun watch(watcher: () -> Unit) { watchers = watchers + watcher }
    fun unwatch(watcher: () -> Unit) { watchers = watchers - watcher }

    // ── Windows ─────────────────────────────────────────────────────────────

    fun windows(t: Telephony?) {
        windows = t
        dialled.values.forEach(main::removeCallbacks)
        dialled.clear()
        over.clear()
        if (t == null) return
        // The new kernel counts from 1 again.
        all.forEach { if (it.id < FIRST) it.id = nextId() }
        if (all.isNotEmpty()) say()
    }

    private fun nextId() = ids.also { if (++ids > LAST) ids = FIRST }

    /** The user is in front of Windows, which shows the calls itself. */
    private fun inWindows(context: Context) = windows != null && Session.get(context).shown

    private fun say() {
        val t = windows ?: return
        val now = all.filter { it.call.children.isEmpty() && it.state != 0 }.map { one ->
            val d = one.call.details
            val number = d.handle?.takeIf { d.handlePresentation == TelecomManager.PRESENTATION_ALLOWED }?.schemeSpecificPart.orEmpty()
            line(one.id, one.comesIn, one.state, 0, number, name(one).takeIf { it != number }.orEmpty())
        }
        t.calls((listOf("C") + over + now).joinToString(" "))
        over.clear()
    }

    private fun line(id: Int, comesIn: Boolean, state: Int, why: Int, number: String, name: String) =
        "$id ${if (comesIn) 1 else 2} $state $why ${Telephony.hex(number)} ${Telephony.hex(name)}"

    fun dial(context: Context, id: Int, number: String) {
        // Android says nothing if it does not make the call: a dead number, or a card that is not there.
        val fails = Runnable { if (dialled.remove(id) != null) { over += line(id, false, ENDED, 2, "", ""); say() } }
        dialled[id] = fails
        main.postDelayed(fails, 20_000)
        if (!place(context, number, id)) {
            main.removeCallbacks(fails)
            fails.run()
        }
    }

    /** False: not by this app. An emergency call is Android's own dialler's, whoever asks. */
    fun place(context: Context, number: String, id: Int? = null): Boolean {
        if (number.isBlank()) return false
        if (emergency(context, number)) {
            androidsDialler(context, number)
            return false
        }
        val extras = Bundle()
        if (id != null) extras.putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, Bundle().apply { putInt(ID, id) })
        return try {
            context.getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel", number, null), extras)
            true
        } catch (e: RuntimeException) { // the permission is gone, or there is nothing to call with
            Log.w(Session.TAG, "no call: ${e.javaClass.simpleName}")
            false
        }
    }

    /** If in doubt it is one. */
    private fun emergency(context: Context, number: String) = try {
        context.getSystemService(TelephonyManager::class.java).isEmergencyNumber(number)
    } catch (_: RuntimeException) {
        number.length <= 3
    }

    fun androidsDialler(context: Context, number: String) {
        val own = context.getSystemService(TelecomManager::class.java).systemDialerPackage
        val dial = Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (own == null || runCatching { context.startActivity(dial.setPackage(own)) }.isFailure)
            runCatching { context.startActivity(Intent(Intent.ACTION_DIAL).setPackage(null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** What the user did in Windows' Phone; the numbers are RILMANAGECALLPARAMSCOMMAND of Microsoft's rilapitypes.h. */
    fun act(command: Int, id: Int) {
        val on = all.filter { it.state == ON }
        val held = all.filter { it.state == HELD }
        val rings = all.firstOrNull { it.state == RINGS }
        val one = all.firstOrNull { it.id == id }
        when (command) {
            2 -> { on.forEach { it.call.disconnect() }; if (rings != null) answer(rings) else held.firstOrNull()?.call?.unhold() }
            3 -> one?.let(::hangUp)
            4 -> if (rings != null) answer(rings) else if (held.isNotEmpty()) held.first().call.unhold() else on.forEach { it.call.hold() }
            5 -> one?.let { if (it.state == HELD) it.call.unhold() }
            6, 7 -> (on.firstOrNull() ?: held.firstOrNull())?.let { a -> a.call.conferenceableCalls.firstOrNull()?.let(a.call::conference) ?: a.call.mergeConference() }
            0xA -> all.filter { it.state == GOES_OUT }.forEach(::hangUp)
            0xB -> all.toList().forEach(::hangUp)
            0xC -> held.forEach(::hangUp)
            0xD -> (one?.takeIf { it.state == RINGS } ?: rings)?.let(::answer)
        }
    }

    fun answer(one: One) = one.call.answer(VideoProfile.STATE_AUDIO_ONLY)

    fun hangUp(one: One) = if (one.state == RINGS) one.call.reject(false, null) else one.call.disconnect()

    // ── Tones ───────────────────────────────────────────────────────────────

    /** The call that plays one, until it is told to stop. */
    private var playing: Call? = null

    fun tone(what: Char?) {
        playing?.stopDtmfTone()
        playing = if (what == null) null else all.firstOrNull { it.state == ON }?.call?.also { it.playDtmfTone(what) }
    }

    fun tones(all: String) {
        all.forEachIndexed { i, c ->
            main.postDelayed({ tone(c) }, i * 250L)
            main.postDelayed({ tone(null) }, i * 250L + 150)
        }
    }

    // ── Android ─────────────────────────────────────────────────────────────

    /** 2 goes out, 3 rings, 4 is on, 6 is held; 0: it ends, or nothing yet. */
    @Suppress("DEPRECATION")
    val One.state get() = when (call.state) {
        Call.STATE_NEW, Call.STATE_CONNECTING, Call.STATE_DIALING, Call.STATE_SELECT_PHONE_ACCOUNT, Call.STATE_PULLING_CALL -> GOES_OUT
        Call.STATE_RINGING, Call.STATE_SIMULATED_RINGING -> RINGS
        Call.STATE_ACTIVE, Call.STATE_AUDIO_PROCESSING -> ON
        Call.STATE_HOLDING -> HELD
        else -> 0
    }
    val One.comesIn get() = call.details.callDirection == Call.Details.DIRECTION_INCOMING

    /** Android's name for it, that of its contacts; then what the network says; then the number. */
    fun name(one: One): String {
        val d = one.call.details
        if (d.handlePresentation != TelecomManager.PRESENTATION_ALLOWED) return ""
        return d.contactDisplayName ?: d.callerDisplayName?.takeIf { it.isNotBlank() && d.callerDisplayNamePresentation == TelecomManager.PRESENTATION_ALLOWED }
            ?: d.handle?.schemeSpecificPart.orEmpty()
    }

    private val listener = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = changed()
        override fun onDetailsChanged(call: Call, details: Call.Details) = changed()
        override fun onChildrenChanged(call: Call, children: List<Call>) = changed()
    }

    fun added(service: PhoneService, call: Call) {
        this.service = service
        val comesIn = call.details.callDirection == Call.Details.DIRECTION_INCOMING
        // Android may leave the id out; then it is the one that was dialled first.
        val given = if (comesIn) null else call.details.intentExtras?.getInt(ID, 0)?.takeIf { it in dialled } ?: dialled.keys.firstOrNull()
        given?.let { main.removeCallbacks(dialled.remove(it)!!) }
        val one = One(call, given ?: nextId())
        all += one
        call.registerCallback(listener, main)
        changed()
        @Suppress("DEPRECATION")
        if (!inWindows(service) && !comesIn || call.state == Call.STATE_SELECT_PHONE_ACCOUNT) CallActivity.open(service)
    }

    fun removed(call: Call) {
        val one = all.firstOrNull { it.call === call } ?: return
        call.unregisterCallback(listener)
        all.remove(one)
        if (playing === call) playing = null
        val why = when (call.details.disconnectCause?.code) {
            DisconnectCause.BUSY -> 1
            DisconnectCause.ERROR, DisconnectCause.RESTRICTED, DisconnectCause.CONNECTION_MANAGER_NOT_SUPPORTED -> 2
            DisconnectCause.LOCAL, DisconnectCause.REJECTED, DisconnectCause.CANCELED -> 3
            else -> 0
        }
        if (windows != null) over += line(one.id, one.comesIn, ENDED, why, "", "")
        changed()
    }

    fun gone() {
        all.toList().forEach { removed(it.call) }
        service = null
    }

    val audio: CallAudioState? @Suppress("DEPRECATION") get() = service?.callAudioState

    fun mute(yes: Boolean) { service?.setMuted(yes) }

    @Suppress("DEPRECATION")
    fun speaker(yes: Boolean) { service?.setAudioRoute(if (yes) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_WIRED_OR_EARPIECE) }

    fun changed() {
        all.forEach { if (it.since == 0L && it.state == ON) it.since = android.os.SystemClock.elapsedRealtime() }
        say()
        service?.let { s ->
            notify(s)
            nearEar(s)
        }
        watchers.forEach { it() }
    }

    /** At the ear the screen goes dark, and does not take the cheek for a finger. */
    @Suppress("DEPRECATION")
    private fun nearEar(context: Context) {
        val power = context.getSystemService(PowerManager::class.java)
        val wanted = all.any { it.state == ON || it.state == GOES_OUT } && audio?.route == CallAudioState.ROUTE_EARPIECE
        if (wanted && earpiece == null && power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK))
            earpiece = power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "w10m:call").apply { acquire() }
        if (!wanted) earpiece?.let {
            it.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
            earpiece = null
        }
    }

    // ── The notification ────────────────────────────────────────────────────

    private var rang: Call? = null

    private fun notify(context: Context) {
        val n = context.getSystemService(NotificationManager::class.java)
        val one = first
        if (one == null) {
            rang = null
            return n.cancel(NOTIFICATION)
        }
        val rings = one.state == RINGS
        // In Windows its own page is there, and nothing goes over it.
        val loud = rings && !inWindows(context)
        n.createNotificationChannel(NotificationChannel(LOUD, context.getString(R.string.calls_coming), NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) }) // Android rings
        n.createNotificationChannel(NotificationChannel(QUIET, context.getString(R.string.calls_running), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(context, 2, Intent(context, CallActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        fun action(what: String, says: Int) = Notification.Action.Builder(null, context.getString(says),
            PendingIntent.getBroadcast(context, 0, Intent(context, CallReceiver::class.java).setAction(what), PendingIntent.FLAG_IMMUTABLE)).build()
        val b = Notification.Builder(context, if (loud) LOUD else QUIET).setSmallIcon(R.drawable.ic_call).setContentIntent(open).setOngoing(true)
            .setCategory(Notification.CATEGORY_CALL).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentTitle(name(one).ifEmpty { context.getString(R.string.call_withheld) }).setContentText(context.getString(says(one)))
        if (rings) {
            b.addAction(action(ANSWER, R.string.call_answer)).addAction(action(HANG_UP, R.string.call_ignore))
        } else {
            b.addAction(action(HANG_UP, R.string.call_end))
            b.addAction(action(SPEAKER, if (audio.speaker) R.string.call_speaker_off else R.string.call_speaker))
            b.addAction(action(MUTE, if (audio?.isMuted == true) R.string.call_mute_off else R.string.call_mute))
        }
        if (loud) b.setFullScreenIntent(open, true)
        n.notify(NOTIFICATION, b.build())
        if (loud && rang !== one.call) {
            rang = one.call
            if (!n.areNotificationsEnabled()) CallActivity.open(context)
        }
    }

    fun says(one: One) = when (one.state) {
        RINGS -> R.string.call_rings
        GOES_OUT -> R.string.call_goes_out
        ON -> R.string.call_on
        HELD -> R.string.call_held
        else -> R.string.call_ends
    }

    private val CallAudioState?.speaker @Suppress("DEPRECATION") get() = this?.route == CallAudioState.ROUTE_SPEAKER

    fun tapped(what: String?) {
        val one = first ?: return
        when (what) {
            ANSWER -> if (one.state == RINGS) answer(one)
            HANG_UP -> hangUp(one)
            SPEAKER -> speaker(!audio.speaker)
            MUTE -> mute(audio?.isMuted != true)
        }
    }

    const val GOES_OUT = 2
    const val RINGS = 3
    const val ON = 4
    const val ENDED = 5
    const val HELD = 6
    private const val FIRST = 1000
    private const val LAST = 999_999
    private const val ID = "run.w10m.app.CALL"
    private const val NOTIFICATION = 7
    private const val LOUD = "calls_coming"
    private const val QUIET = "calls"
    const val ANSWER = "run.w10m.app.ANSWER"
    const val HANG_UP = "run.w10m.app.HANG_UP"
    const val SPEAKER = "run.w10m.app.SPEAKER"
    const val MUTE = "run.w10m.app.MUTE"
}

/** The buttons of the notification. */
class CallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Calls.tapped(intent.action)
}

/** Android binds this while there is a call, and this app is the one for calls. */
class PhoneService : InCallService() {
    override fun onCallAdded(call: Call) = Calls.added(this, call)
    override fun onCallRemoved(call: Call) = Calls.removed(call)
    override fun onBringToForeground(keypad: Boolean) = CallActivity.open(this)

    @Deprecated("CallEndpoint is only there since Android 14")
    override fun onCallAudioStateChanged(state: CallAudioState) = Calls.changed()

    override fun onDestroy() {
        Calls.gone()
        super.onDestroy()
    }
}
