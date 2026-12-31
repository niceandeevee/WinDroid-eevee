package run.w10m.app

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log

/**
 * The phone's card, network, calls and messages for the Windows that runs (kernel/src/nt/telephony.hpp). Android makes the
 * calls ([Calls]) and sends the messages ([Messages]); Windows' Phone and Messaging show them. No number, name or text goes into a log.
 */
class Telephony(private val context: Context) {
    // Everything below happens on the main thread.
    private val main = Handler(context.mainLooper)
    private var link: Link? = null
    private var last = ""
    private var phone: TelephonyManager? = null
    private var network = 0
    private var bars = 0
    private var operator = ""

    private val listener = object : TelephonyCallback(), TelephonyCallback.ServiceStateListener, TelephonyCallback.SignalStrengthsListener {
        override fun onServiceStateChanged(s: ServiceState) {
            network = if (s.state != ServiceState.STATE_IN_SERVICE) 0 else if (s.roaming) 2 else 1
            operator = s.operatorAlphaLong ?: ""
            say()
        }

        override fun onSignalStrengthsChanged(s: SignalStrength) {
            // Android has 0 to 4, Windows 0 to 5.
            bars = s.level.let { if (it == 0) 0 else it + 1 }
            say()
        }
    }

    /** Windows starts, and was told that there is a phone. */
    fun begin(link: Link) {
        this.link = link
        last = ""
        val all = context.getSystemService(TelephonyManager::class.java)
        val card = SubscriptionManager.getDefaultVoiceSubscriptionId().takeIf(SubscriptionManager::isValidSubscriptionId)
            ?: SubscriptionManager.getDefaultSubscriptionId()
        phone = if (SubscriptionManager.isValidSubscriptionId(card)) all.createForSubscriptionId(card) else all
        try {
            phone?.registerTelephonyCallback(context.mainExecutor, listener)
        } catch (e: SecurityException) { // the permission has just been taken away
            Log.w(Session.TAG, "the phone's state", e)
        }
        Calls.windows(this)
        say()
    }

    fun end() {
        if (link == null) return
        phone?.unregisterTelephonyCallback(listener)
        phone = null
        link = null
        network = 0
        bars = 0
        Calls.windows(null)
        Messages.forget()
    }

    /** On a thread of the link: the kernel is there, and has none of the messages yet. */
    fun connected() {
        main.post {
            Messages.forget()
            messages()
        }
    }

    /** What has come and Windows does not have. */
    fun messages() {
        val link = link ?: return
        Messages.next(context).forEach { link.sendLine("S in $it") }
    }

    /** The calls there are, for as long as nothing else is said of them. */
    fun calls(line: String) {
        link?.tell(line)
    }

    /** On a thread of the link: `C ...` and `S ...`. */
    fun take(line: String) {
        main.post { if (link != null) act(line.split(" ")) }
    }

    private fun act(w: List<String>) {
        val word = w.getOrNull(1)
        val number = w.getOrNull(2)?.toIntOrNull()
        when (w[0]) {
            "C" -> when (word) {
                "dial" -> Calls.dial(context, number ?: return, unhex(w.getOrNull(3) ?: return))
                "emergency" -> Calls.androidsDialler(context, unhex(w.getOrNull(2) ?: return))
                "do" -> Calls.act(number ?: return, w.getOrNull(3)?.toIntOrNull() ?: 0)
                "tone" -> Calls.tones(w.getOrNull(2) ?: return)
                "tone+" -> Calls.tone(w.getOrNull(2)?.firstOrNull())
                "tone-" -> Calls.tone(null)
            }
            "S" -> when (word) {
                "text" -> Messages.write(number ?: return, w.getOrNull(3) ?: return)
                "send" -> {
                    val to = link
                    Messages.send(context, number ?: return, unhex(w.getOrNull(3) ?: return)) { well -> to?.sendLine("S sent $number ${if (well) 1 else 0}") }
                }
                "ack" -> {
                    Messages.taken(context, w.getOrNull(2) ?: return)
                    messages()
                }
            }
        }
    }

    private fun say() {
        val link = link ?: return
        val phone = phone ?: return
        val card = phone.simState == TelephonyManager.SIM_STATE_READY
        val home = phone.simOperator.orEmpty().takeIf { it.length in 5..6 && it.all(Char::isDigit) }
        val name = operator.ifEmpty { phone.networkOperatorName.orEmpty() }
        val line = if (!card || home == null) "P 0 0 0 0 - - -"
            else "P 1 $network $bars ${home.take(3).toInt()} ${home.drop(3)} ${hex(name)} ${hex(own(phone))}"
        if (line != last) link.tell(line)
        last = line
    }

    /** Few cards know it. */
    private fun own(phone: TelephonyManager): String = try {
        if (Build.VERSION.SDK_INT >= 33) context.getSystemService(SubscriptionManager::class.java).getPhoneNumber(phone.subscriptionId)
        else @Suppress("DEPRECATION") phone.line1Number.orEmpty()
    } catch (_: RuntimeException) { // not allowed, or no such card
        ""
    }

    companion object {
        val PERMISSIONS = arrayOf(
            Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS,
            Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS,
        )

        fun exists(context: Context) = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)

        fun hasRole(context: Context) = context.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_DIALER)

        /** Whether the user has it on, and Android has given all that it needs. */
        fun ready(context: Context, windows: Windows) = windows.telephony && exists(context) && hasRole(context) &&
            PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

        /** For a line to the kernel: UTF-8 in hexadecimal digits, and `-` for nothing. */
        fun hex(text: String) = if (text.isEmpty()) "-" else text.toByteArray().joinToString("") { "%02x".format(it) }

        fun unhex(digits: String): String = if (digits == "-") "" else runCatching {
            String(ByteArray(digits.length / 2) { digits.substring(2 * it, 2 * it + 2).toInt(16).toByte() })
        }.getOrDefault("")
    }
}
