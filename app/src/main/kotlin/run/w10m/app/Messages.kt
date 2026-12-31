package run.w10m.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Telephony.Sms.Intents
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * Text messages between Android and Windows. Android's own app for them stays what it is, and has every message as well: one that
 * comes is kept here only until Windows has it, and one that Windows sends is written down there by Android itself.
 *
 * Main thread only.
 */
object Messages {
    /** So many wait for Windows. The kernel takes 64, and Android has those that do not fit. */
    private const val MOST = 500
    private const val AT_ONCE = 50
    private const val SENT = "run.w10m.app.SENT"

    private fun folder(context: Context) = File(context.filesDir, "messages")

    /** The kernel was told of these, and has not said yet that Windows has them. */
    private val told = HashSet<String>()
    private val written = HashMap<Int, StringBuilder>()
    private var sends = 0

    /** Another kernel. */
    fun forget() {
        told.clear()
        written.clear()
    }

    /** `<key> <ms since 1970> <from> <text>` of the oldest that the kernel can still take. */
    fun next(context: Context): List<String> = folder(context).list().orEmpty().filter { it !in told && !it.endsWith(NEW) }.sorted()
        .take((AT_ONCE - told.size).coerceAtLeast(0)).mapNotNull { key ->
            val what = try {
                File(folder(context), key).readText()
            } catch (e: IOException) {
                Log.w(Session.TAG, "a message", e)
                return@mapNotNull null
            }
            told += key
            "$key $what"
        }

    fun taken(context: Context, key: String) {
        if (told.remove(key)) File(folder(context), key).delete()
    }

    private const val NEW = ".new"

    /** A message has come. It is on the drive before Android may end the app again. */
    fun keep(context: Context, ms: Long, from: String, text: String) {
        val folder = folder(context).apply { mkdirs() }
        val key = "%d%03d".format(System.currentTimeMillis(), sends++ % 1000)
        val new = File(folder, key + NEW)
        new.writeText("$ms ${Telephony.hex(from)} ${Telephony.hex(text)}")
        new.renameTo(File(folder, key))
        val all = folder.list().orEmpty().sorted()
        all.take((all.size - MOST).coerceAtLeast(0)).forEach { File(folder, it).delete() }
    }

    /** A long text comes in pieces, of bytes and not of characters. */
    fun write(token: Int, piece: String) {
        if (written.size > 16) written.clear()
        written.getOrPut(token, ::StringBuilder).append(piece)
    }

    fun send(context: Context, token: Int, to: String, answer: (Boolean) -> Unit) {
        val text = Telephony.unhex(written.remove(token)?.toString() ?: "-")
        if (text.isEmpty() || to.isEmpty()) return answer(false)
        val action = "$SENT.${sends++}"
        try {
            val card = SubscriptionManager.getDefaultSmsSubscriptionId()
            val sms = context.getSystemService(SmsManager::class.java).let { if (SubscriptionManager.isValidSubscriptionId(card)) it.createForSubscriptionId(card) else it }
            val parts = sms.divideMessage(text)
            var left = parts.size
            var well = true
            // Android says it for every part, in any order.
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    if (resultCode != Activity.RESULT_OK) well = false
                    if (--left > 0) return
                    context.unregisterReceiver(this)
                    answer(well)
                }
            }
            val sent = PendingIntent.getBroadcast(context, 0, Intent(action).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE)
            @Suppress("UnspecifiedRegisterReceiverFlag") // before Android 13 there is no such flag, and the name is of this moment
            if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(receiver, IntentFilter(action))
            try {
                sms.sendMultipartTextMessage(to, null, parts, ArrayList(parts.map { sent }), null)
            } catch (e: RuntimeException) {
                context.unregisterReceiver(receiver)
                throw e
            }
        } catch (e: RuntimeException) { // no permission any more, no card, or a number that is none
            Log.w(Session.TAG, "a message was not sent: ${e.javaClass.simpleName}")
            answer(false)
        }
    }
}

/** Android tells every app with the permission of a message, whether the app runs or not. */
class MessageReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intents.SMS_RECEIVED_ACTION) return
        val session = Session.get(context)
        if (!Telephony.ready(context, session.windows)) return
        val parts = Intents.getMessagesFromIntent(intent)?.filterNotNull().orEmpty()
        val first = parts.firstOrNull() ?: return
        val text = parts.joinToString("") { it.displayMessageBody.orEmpty() }
        if (text.isEmpty()) return
        try {
            Messages.keep(context, first.timestampMillis, first.displayOriginatingAddress.orEmpty(), text)
        } catch (e: IOException) { // no space; Android has it
            Log.w(Session.TAG, "a message", e)
        }
        session.telephony.messages()
    }
}
