package run.w10m.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler

/**
 * The devices that Android is paired with, and the switch, as a line for the kernel (kernel/src/nt/bluetooth.hpp):
 * `H on name {address class kind connected name}...`, names in hexadecimal digits.
 *
 * Only while the user has it on and has given the permission, see [ready]. No name and no address goes into a log.
 */
@SuppressLint("MissingPermission")  // begin() is called only if ready()
class Bluetooth(private val context: Context) {
    /** On the main thread: the user turns the switch in Windows. The activity opens Android's page; false: it cannot. */
    var onPanel: (on: Boolean) -> Boolean = { false }

    // Everything below happens on the main thread.
    private val main = Handler(context.mainLooper)
    private val manager: BluetoothManager? = context.getSystemService(BluetoothManager::class.java)
    private var tell: ((String) -> Unit)? = null
    private var sendLine: ((String) -> Unit)? = null
    /** The user is in Android's page. */
    private var away = false
    private var last = ""
    /** Addresses. Android has no list of all that is connected: it says who comes and goes, and at the start its profiles say who is there. */
    private val connected = HashSet<String>()
    /** Counts starts: what a profile says to an earlier one is not heard. */
    private var round = 0

    private val broadcasts = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val address = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)?.address
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> address?.let(connected::add)
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> address?.let(connected::remove)
                BluetoothAdapter.ACTION_STATE_CHANGED -> if (manager?.adapter?.isEnabled == true) look() else connected.clear()
            }
            say()
        }
    }

    /** Windows starts; see [Wifi.begin]. */
    fun begin(tell: (String) -> Unit, sendLine: (String) -> Unit) {
        this.tell = tell
        this.sendLine = sendLine
        last = ""
        connected.clear()
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        for (a in listOf(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED, BluetoothDevice.ACTION_BOND_STATE_CHANGED, BluetoothDevice.ACTION_NAME_CHANGED,
            BluetoothDevice.ACTION_ALIAS_CHANGED, BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED)) filter.addAction(a)
        // They are protected, or come from Android's Bluetooth, which is an app of its own: hence exported.
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(broadcasts, filter, null, main, Context.RECEIVER_EXPORTED)
        else context.registerReceiver(broadcasts, filter, null, main)
        if (manager?.adapter?.isEnabled == true) look()
        say()
    }

    fun end() {
        if (tell == null) return
        tell = null
        sendLine = null
        away = false
        round++
        context.unregisterReceiver(broadcasts)
    }

    /** On a thread of the link: `H on` or `H off`, see [onPanel]. */
    fun take(line: String) {
        if (line == "H on" || line == "H off") main.post {
            if (tell == null || away) return@post
            away = onPanel(line == "H on")
            if (!away) back()
        }
    }

    /** The user is in front of Windows again. */
    fun returned() {
        if (away) back()
    }

    private fun back() {
        away = false
        say()
        sendLine?.invoke("H back")
    }

    /** Who is connected already. */
    private fun look() {
        val adapter = manager?.adapter ?: return
        runCatching { manager?.getConnectedDevices(BluetoothProfile.GATT)?.forEach { connected += it.address } }
        val mine = round
        for (p in listOf(BluetoothProfile.HEADSET, BluetoothProfile.A2DP)) runCatching {
            adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    main.post {
                        // Asked once: from here on the broadcasts say it.
                        if (mine == round) runCatching { proxy.connectedDevices.forEach { connected += it.address } }
                        runCatching { adapter.closeProfileProxy(profile, proxy) }
                        if (mine == round) say()
                    }
                }

                override fun onServiceDisconnected(profile: Int) = Unit
            }, p)
        }
    }

    private fun say() {
        val tell = tell ?: return
        val adapter = manager?.adapter ?: return
        // The user can take the permission away at any time; Android then ends the app, but not at once.
        val line = runCatching {
            val on = adapter.isEnabled
            val devices = if (on) adapter.bondedDevices.orEmpty() else emptySet()
            "H ${bit(on)} ${Telephony.hex(short(adapter.name))}" + devices.sortedBy { it.address }.take(MOST).joinToString("") { d ->
                val kind = when (d.type) {
                    BluetoothDevice.DEVICE_TYPE_LE -> 2
                    BluetoothDevice.DEVICE_TYPE_DUAL -> 3
                    else -> 1
                }
                " ${d.address.replace(":", "")} ${"%x".format(d.bluetoothClass?.deviceClass ?: 0)} $kind ${bit(d.address in connected)} " +
                    Telephony.hex(short(d.alias ?: d.name))
            }
        }.getOrNull() ?: return
        if (line != last) tell(line)
        last = line
    }

    /** As much as the kernel keeps of a name. */
    private fun short(name: String?) = name.orEmpty().replace('\u0000', ' ').take(60)

    private fun bit(yes: Boolean) = if (yes) 1 else 0

    companion object {
        /** As many devices as the kernel is told of. */
        private const val MOST = 32

        fun exists(context: Context) = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)

        fun allowed(context: Context) = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

        /** Whether the user has it on, and Android has given what it needs. */
        fun ready(context: Context, windows: Windows) = windows.bluetooth && exists(context) && allowed(context)
    }
}
