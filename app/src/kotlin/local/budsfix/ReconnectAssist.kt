package local.budsfix

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.SystemClock
import java.io.File

/**
 * Reconnect assist: connects the Pixel Buds to this device when they are out of the case and in range but not
 * connected here.
 *
 * Why: on 2026-12-14 the buds went into their case at 06:07 and the Googlebook went to sleep at 06:11. They came out
 * again while it slept and connected only to the Lenovo Tab P12. When the Googlebook woke at 02:18 the next day,
 * Android restarted its LE Audio scan for the buds' "connect to me" announcement, but the buds never sent one again,
 * so they stayed disconnected (the scan got 0 results in 11 minutes). Android itself only reconnects on waking the
 * devices that were connected when it went to sleep.
 *
 * Signal: Play services writes the buds' battery values as soon as it sees their Fast Pair broadcast (at 02:18:13,
 * one second after the wake), which means they are out and in range. The helper then calls BluetoothDevice.connect(),
 * which connected them at once every time in tests.
 *
 * Thomas's rule: a manual disconnect stays disconnected; a real drop or taking the buds out of the case must
 * reconnect by itself. So a disconnect asked for by an app or Settings (seen in the Bluetooth log) blocks the assist
 * until the buds have been back in the case (Fast Pair reports a bud charging) or are connected again.
 *
 * Only where the buds use LE Audio and not Classic audio (the Googlebook). On the Tab P12 the buds reconnect by
 * themselves over Classic, and two helpers both pulling the buds could take turns pushing each other off, since the
 * buds hold two devices at a time. At most 2 tries per 10 minutes. File no-reconnect-assist switches it off.
 */
object ReconnectAssist {
    private const val DIR = "/data/local/tmp/budsfix"
    private val OFF_FILE = File("$DIR/no-reconnect-assist")
    private val MANUAL_FILE = File("$DIR/reconnect-manual")
    private const val LE_AUDIO = 22
    private const val A2DP = 2
    private const val POLICY_ALLOWED = 100
    private const val TRY_GAP_MS = 60_000L
    private const val WINDOW_MS = 10 * 60_000L
    private const val TRIES_PER_WINDOW = 2
    private const val VERIFY_MS = 12_000L

    private lateinit var adapter: BluetoothAdapter
    private lateinit var log: (String) -> Unit
    private lateinit var health: (String, String, String) -> Unit
    private lateinit var post: (Long, () -> Unit) -> Unit
    private lateinit var isConnected: (BluetoothDevice) -> Boolean
    @Volatile private var leProxy: BluetoothProfile? = null
    @Volatile private var a2dpProxy: BluetoothProfile? = null

    @Volatile private var enabled = false
    @Volatile private var manual: String? = null
    private val tries = ArrayDeque<Long>()
    @Volatile private var lastTry = 0L
    @Volatile private var budsSuffixes: Set<String> = emptySet()

    fun start(ctx: Context, a: BluetoothAdapter, logf: (String) -> Unit, healthf: (String, String, String) -> Unit,
              postf: (Long, () -> Unit) -> Unit, connectedf: (BluetoothDevice) -> Boolean) {
        adapter = a; log = logf; health = healthf; post = postf; isConnected = connectedf
        if (OFF_FILE.exists()) { health("reconnect-assist", "info", "the reconnect assist is switched off (file no-reconnect-assist)"); return }
        manual = try { MANUAL_FILE.readText().trim().ifEmpty { null } } catch (_: Throwable) { null }
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == LE_AUDIO) leProxy = proxy else if (profile == A2DP) a2dpProxy = proxy
            }
            override fun onServiceDisconnected(profile: Int) {
                if (profile == LE_AUDIO) leProxy = null else if (profile == A2DP) a2dpProxy = null
            }
        }
        try { adapter.getProfileProxy(ctx, listener, LE_AUDIO); adapter.getProfileProxy(ctx, listener, A2DP) }
        catch (e: Throwable) { health("reconnect-assist", "attention", "the reconnect assist cannot reach LE Audio ($e)"); return }
        enabled = true
        StreamGuard.lineHook = ::onLogLine
        health("reconnect-assist", "ok", "connects the Pixel Buds here when they are out of the case and in range but not connected (only where they use LE Audio)")
    }

    private fun policy(proxy: Any?, d: BluetoothDevice): Int? = try {
        proxy?.javaClass?.getMethod("getConnectionPolicy", BluetoothDevice::class.java)?.invoke(proxy, d) as Int?
    } catch (_: Throwable) { null }

    /** True where the buds should use LE Audio and Classic audio is switched off for them (the Googlebook). */
    private fun leAudioOnly(d: BluetoothDevice): Boolean {
        val le = policy(leProxy, d) ?: return false
        val classic = policy(a2dpProxy, d)
        return le == POLICY_ALLOWED && classic != POLICY_ALLOWED
    }

    /** Called when Fast Pair wrote new battery values for Pixel Buds (it saw their broadcast). budCharging: a bud
     *  reports charging with a real level, so it is in the case. */
    fun seen(d: BluetoothDevice, budCharging: Boolean) {
        if (!enabled) return
        budsSuffixes = budsSuffixes + d.address.takeLast(5).lowercase()
        if (budCharging) {
            // In the case: never connect now (Thomas's rule is to connect when they come OUT of the case), but a
            // manual disconnect is over once they have been back in the case.
            if (manual != null) {
                log("reconnect assist: the buds were back in the case; a later reconnect is allowed again")
                setManual(null)
            }
            return
        }
        if (isConnected(d)) { if (manual != null) setManual(null); return }
        if (manual != null) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTry < TRY_GAP_MS) return
        while (tries.isNotEmpty() && now - tries.first() > WINDOW_MS) tries.removeFirst()
        if (tries.size >= TRIES_PER_WINDOW) return
        if (!leAudioOnly(d)) return
        tries.addLast(now); lastTry = now
        val r = try { BluetoothDevice::class.java.getMethod("connect").invoke(d) } catch (e: Throwable) { "failed: ${e.cause ?: e}" }
        log("reconnect assist: ${d.name} are in range but not connected here; connecting them (result $r)")
        post(VERIFY_MS) {
            if (isConnected(d)) {
                log("reconnect assist: ${d.name} are connected again")
                health("reconnect-assist", "ok", "connected the Pixel Buds here at ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date())} when they came into range")
            } else {
                log("reconnect assist: ${d.name} did not connect within ${VERIFY_MS / 1000} s (they may be in a closed case or busy with two other devices)")
            }
        }
    }

    private fun setManual(addr: String?) {
        manual = addr
        try { MANUAL_FILE.writeText((addr ?: "") + "\n") } catch (_: Throwable) {}
    }

    /** From the stream guard's log watch: a disconnect asked for by an app or Settings is a manual disconnect. */
    private fun onLogLine(l: String) {
        if (!l.contains("Binder") || !l.contains("isconnect") || l.contains("transport=1")) return
        val s = budsSuffixes.firstOrNull { l.contains(it, ignoreCase = true) } ?: return
        if (manual == s) return
        log("reconnect assist: a manual disconnect of the buds was asked for; they stay disconnected until they have been back in the case")
        setManual(s)
    }
}
