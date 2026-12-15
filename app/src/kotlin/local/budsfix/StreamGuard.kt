package local.budsfix

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor

/**
 * Stream guard: keeps Android's Bluetooth from deadlocking when an LE Audio device stops being the active device
 * while the audio clock of its stream is still running.
 *
 * The bug (Bluetooth module com.google.android.bt 371899999 on this Googlebook, code of June 2026):
 * LeAudioClientImpl::GroupSetActive(-1) shuts down the stream's worker thread, and MessageLoopThread::Suspend holds
 * the thread's api_mutex_ while it waits for the worker; the worker's queued SourceImpl::StopAudioTicks needs the
 * same mutex. After 2 s the assert in handler.cc:115 aborts Bluetooth (23 times from 2026-11-13 to 2026-12-13).
 * Google's fix (commit 5cf98f216, merged 2026-06-26) is not in this module. With the audio clock stopped first, the
 * shutdown never needs that mutex: proven 10 of 10 on 2026-12-14, while the same disconnect without it crashed.
 *
 * The guard stops the clock with the "LeAudioSuspended" audio switch Android itself uses during calls, BEFORE the
 * link ends:
 *  - link check: while audio flows to an LE Audio device, one small GATT read every 250 ms. After 1 s without an
 *    answer the clock is stopped; Android only declares a silent link lost after 5 s.
 *  - disconnects the Googlebook starts (Settings, apps, this helper): the Bluetooth log line "disconnect_acl:
 *    Disconnecting peer" comes about 25 ms before the link drops.
 *  - lid closed: the Googlebook goes to sleep, and Bluetooth then closes its links.
 *  - last net: the instant reaction when a link to the active device ends.
 * The stream is resumed as soon as the earbuds answer again or the device has stopped being active, and always
 * within 8 s. The guard never connects or disconnects anything. File no-stream-guard switches it off.
 */
object StreamGuard {
    private const val DIR = "/data/local/tmp/budsfix"
    private val MARK_FILE = File("$DIR/stream-guard-suspended")
    private val OFF_FILE = File("$DIR/no-stream-guard")

    private const val LE_AUDIO = 22
    private const val TICK_FLOWING_MS = 250L
    private const val TICK_ACTIVE_MS = 500L
    private const val TICK_IDLE_MS = 2_000L
    /** No answer for this long means the link is dying (the earbuds answered within 24 to 110 ms in tests). */
    private const val SILENCE_MS = 1_000L
    private const val ANSWER_FRESH_MS = 300L
    private const val CONNECT_WAIT_MS = 1_500L
    /** Keep checking this long after music stops: the output only goes to standby 3 s after the last sound. */
    private const val FLOW_GRACE_MS = 5_000L
    private const val RESUME_AFTER_GONE_MS = 300L
    private const val MAX_SUSPEND_MS = 8_000L
    private const val NO_DROP_MAX_MS = 3_000L
    /** With the lid closed the Googlebook sleeps; if it is still awake after this long, resume. */
    private const val LID_AWAKE_MAX_MS = 30_000L
    private const val CALL_LIMIT_MS = 10_000L

    private val BATTERY_LEVEL = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
    private val DEVICE_NAME = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")

    private lateinit var ctx: Context
    private lateinit var adapter: BluetoothAdapter
    private lateinit var log: (String) -> Unit
    private lateinit var health: (String, String, String) -> Unit
    private lateinit var h: Handler

    private class Watch(val device: BluetoothDevice, val openedAt: Long) {
        @Volatile var gatt: BluetoothGatt? = null
        @Volatile var ch: BluetoothGattCharacteristic? = null
        @Volatile var connected = false
        @Volatile var gone = false
        @Volatile var lastAnswer = 0L
        @Volatile var sentAt = 0L
        @Volatile var outstanding = false
        @Volatile var noReadable = false
    }

    private val lock = Any()
    private val watches = HashMap<String, Watch>()
    private val suspendLock = Any()

    @Volatile private var activeAddrs: Set<String> = emptySet()
    @Volatile private var activeNames: Map<String, String> = emptyMap()
    @Volatile private var flowing = false
    @Volatile private var mode = AudioManager.MODE_NORMAL
    @Volatile private var lastFlowAt = 0L
    @Volatile private var lidClosed = false
    @Volatile private var suspendedAt = 0L
    @Volatile private var suspendedUptime = 0L
    @Volatile private var suspendReason = ""
    @Volatile private var suspendKind = ""
    @Volatile private var callStartedAt = 0L
    @Volatile private var stops = 0
    private var server: BluetoothGattServer? = null
    private val tickTask = Runnable { tick() }
    /** A read the earbuds have not answered for this long is given up, long before Android's own 30 s request timeout. */
    private const val READ_GIVE_UP_MS = 5_000L
    @Volatile private var pausedUntil = 0L

    fun start(c: Context, a: BluetoothAdapter, logf: (String) -> Unit, healthf: (String, String, String) -> Unit) {
        ctx = c; adapter = a; log = logf; health = healthf
        if (OFF_FILE.exists()) {
            health("stream-guard", "info", "the stream guard is switched off (file no-stream-guard)")
            return
        }
        val t = HandlerThread("budsfix-streamguard").apply { start() }
        h = Handler(t.looper)
        startCallWatchdog()
        h.post {
            if (readMark()) setSuspended(false, "the previous helper stopped while the stream was suspended", "")
            openGattServer()
            startLogWatch()
            startLidWatch()
            registerPlaybackWake()
            checkModule()
            report()
            h.post(tickTask)
        }
    }

    /** Ends a test run: resumes the stream if the guard holds it suspended. */
    fun stopForTest() {
        if (suspendedAt != 0L || readMark()) setSuspended(false, "the test run ends", "")
    }

    /** The Bluetooth module this guard was written and tested for. A newer one may contain Google's fix. */
    private const val TESTED_MODULE = 371899999L

    private fun checkModule() {
        val v = try {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo("com.google.android.bt", 0x40000000 /* MATCH_APEX */).longVersionCode
        } catch (_: Throwable) { -1L }
        when {
            v == TESTED_MODULE -> health("stream-guard-module", "ok", "Bluetooth module $v, the version with the deadlock this guard prevents")
            v > 0 -> health("stream-guard-module", "info", "the Bluetooth module is now $v (the guard was tested on $TESTED_MODULE); it stays on and is harmless if Google's fix is in it")
            else -> health("stream-guard-module", "info", "could not read the Bluetooth module version")
        }
    }

    private fun report() {
        health("stream-guard", "ok", "guarding the LE Audio stream against Android's Bluetooth deadlock " +
            "(link check while audio plays, Googlebook disconnects, lid, instant reaction); " +
            "stopped the audio clock before a link ended $stops times since this start")
    }

    // ---- the audio switch -------------------------------------------------------------------------

    private val setParams by lazy { Class.forName("android.media.AudioSystem").getMethod("setParameters", String::class.java) }

    private fun audioSwitch(suspend: Boolean): Any? {
        callStartedAt = SystemClock.uptimeMillis()
        return try { setParams.invoke(null, "LeAudioSuspended=" + (if (suspend) "true" else "false")) }
        catch (e: Throwable) { "failed: ${e.cause ?: e}" }
        finally { callStartedAt = 0L }
    }

    /** Stops (on = true) or restarts the earbuds' audio stream. Logs why. Safe to call from any thread. */
    private fun setSuspended(on: Boolean, why: String, kind: String) {
        synchronized(suspendLock) {
            if (on) {
                if (suspendedAt != 0L) return
                if (mode != AudioManager.MODE_NORMAL) {
                    log("stream guard: $why, but a call is active (audio mode $mode), so the stream is left alone")
                    return
                }
                val t0 = SystemClock.elapsedRealtimeNanos()
                val r = audioSwitch(true)
                val us = (SystemClock.elapsedRealtimeNanos() - t0) / 1000
                suspendedAt = SystemClock.elapsedRealtime(); suspendedUptime = SystemClock.uptimeMillis()
                suspendReason = why; suspendKind = kind
                stops++
                writeMark(true)
                log("stream guard: $why; stopped the earbuds' audio clock first (result $r, in $us us)")
                if (r != 0) health("stream-guard-switch", "attention", "the audio switch the stream guard uses answered $r instead of 0 at ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}; after an Android update it may no longer stop the earbuds' audio clock")
                else health("stream-guard-switch", "ok", "the audio switch worked the last time it was used")
                h.post(::report)
            } else {
                val r = audioSwitch(false)
                val held = if (suspendedAt != 0L) " after ${SystemClock.elapsedRealtime() - suspendedAt} ms" else ""
                log("stream guard: $why; resumed the stream$held (result $r)")
                suspendedAt = 0L; suspendedUptime = 0L; suspendReason = ""; suspendKind = ""
                writeMark(false)
            }
        }
    }

    private fun readMark(): Boolean = try { MARK_FILE.readText().trim() == "1" } catch (_: Throwable) { false }
    private fun writeMark(on: Boolean) { try { MARK_FILE.writeText(if (on) "1\n" else "0\n") } catch (_: Throwable) {} }

    private fun startCallWatchdog() {
        Thread({
            while (true) {
                SystemClock.sleep(1_000)
                val s = callStartedAt
                if (s != 0L && SystemClock.uptimeMillis() - s > CALL_LIMIT_MS) {
                    log("stream guard: the audio switch has not returned for ${CALL_LIMIT_MS / 1000} s; exiting so a fresh helper starts and resumes the stream")
                    Runtime.getRuntime().halt(5)
                }
            }
        }, "budsfix-streamguard-watchdog").apply { isDaemon = true }.start()
    }

    // ---- state of the active LE Audio device ------------------------------------------------------

    private fun activeLe(): List<BluetoothDevice> = try {
        (BluetoothAdapter::class.java.getMethod("getActiveDevices", Int::class.javaPrimitiveType)
            .invoke(adapter, LE_AUDIO) as List<*>).filterIsInstance<BluetoothDevice>()
    } catch (_: Throwable) { emptyList() }

    private val isConnectedOn by lazy { BluetoothDevice::class.java.getMethod("isConnected", Int::class.javaPrimitiveType) }
    private fun leConnected(d: BluetoothDevice): Boolean = try { isConnectedOn.invoke(d, 2 /* LE */) as Boolean } catch (_: Throwable) { false }

    private fun otherStillConnected(addr: String): Boolean = try {
        adapter.getRemoteDevice(addr).let { leConnected(it) }
    } catch (_: Throwable) { false }

    private fun audioManager(): AudioManager? = try { ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager? } catch (_: Throwable) { null }

    private fun nameOf(addr: String): String = activeNames[addr] ?: "the earbuds"

    private fun suffixMatch(line: String): String? {
        for (a in activeAddrs) if (line.contains(a.takeLast(5), ignoreCase = true)) return a
        return null
    }

    // ---- the periodic check -----------------------------------------------------------------------

    private fun tick() {
        var next = TICK_IDLE_MS
        try {
            val now = SystemClock.elapsedRealtime()
            val am = audioManager()
            mode = try { am?.mode ?: AudioManager.MODE_NORMAL } catch (_: Throwable) { AudioManager.MODE_NORMAL }
            val active = activeLe()
            activeAddrs = active.map { it.address }.toSet()
            activeNames = active.associate { it.address to (try { it.name } catch (_: Throwable) { null } ?: "the earbuds") }
            val music = try { am?.isMusicActive ?: false } catch (_: Throwable) { false }
            if (music) lastFlowAt = now
            flowing = active.isNotEmpty() && (music || now - lastFlowAt < FLOW_GRACE_MS)
            if (active.isNotEmpty()) next = if (flowing) TICK_FLOWING_MS else TICK_ACTIVE_MS
            if (suspendedAt != 0L) next = TICK_FLOWING_MS // resume promptly once the teardown is done

            val checking = flowing && !lidClosed && now >= pausedUntil
            if (checking) for (d in active) ensureWatch(d, now)
            val keep = if (checking) activeAddrs else emptySet()
            val drop = synchronized(lock) { watches.values.filter { it.device.address !in keep || it.gone } }
            for (w in drop) closeWatch(w)

            val ws = synchronized(lock) { watches.values.filter { it.connected && it.ch != null && !it.gone } }
            val stuck = ws.filter { it.outstanding && now - it.sentAt > READ_GIVE_UP_MS }
            if (stuck.isNotEmpty() && suspendedAt == 0L) {
                // The link is still up (Android has not declared it lost) but a read went unanswered: stop reading
                // for a minute rather than risk Android's own request timeout closing a healthy link.
                for (w in stuck) closeWatch(w)
                pausedUntil = now + 60_000L
                log("stream guard: ${nameOf(stuck.first().device.address)} left a read unanswered for ${READ_GIVE_UP_MS / 1000} s while the link stayed up; pausing the link check for a minute")
            }
            for (w in ws) if (w !in stuck) sendRead(w, now)

            if (suspendedAt == 0L) {
                if (flowing && ws.isNotEmpty() && ws.all { now - it.lastAnswer >= SILENCE_MS }) {
                    val silent = ws.minOf { now - it.lastAnswer }
                    setSuspended(true, "${nameOf(ws.first().device.address)} stopped answering for $silent ms (link check)", "silent")
                }
            } else {
                resumeIfDone(now, ws, active)
            }
        } catch (e: Throwable) {
            log("stream guard: check failed: $e")
        }
        h.postDelayed(tickTask, next)
    }

    private fun resumeIfDone(now: Long, ws: List<Watch>, active: List<BluetoothDevice>) {
        val held = now - suspendedAt
        val stillActive = active.isNotEmpty()
        when {
            suspendKind == "lid" -> when {
                !lidClosed -> setSuspended(false, "the lid is open again", "")
                SystemClock.uptimeMillis() - suspendedUptime > LID_AWAKE_MAX_MS ->
                    setSuspended(false, "the lid is closed but the Googlebook stayed awake", "")
            }
            suspendKind == "silent" && ws.any { now - it.lastAnswer < ANSWER_FRESH_MS } ->
                setSuspended(false, "the earbuds answer again", "")
            !stillActive && held >= RESUME_AFTER_GONE_MS ->
                setSuspended(false, "the link ended and Android finished its teardown safely", "")
            suspendKind != "silent" && stillActive && held > NO_DROP_MAX_MS ->
                setSuspended(false, "the link did not end", "")
            held > MAX_SUSPEND_MS -> setSuspended(false, "the longest suspension (8 s) passed", "")
        }
    }

    // ---- link check -------------------------------------------------------------------------------

    private fun ensureWatch(d: BluetoothDevice, now: Long) {
        val existing = synchronized(lock) { watches[d.address] }
        if (existing != null) {
            if (!existing.connected && now - existing.openedAt > CONNECT_WAIT_MS) closeWatch(existing)
            return
        }
        // Only ever join an existing LE link: a watch must never create or restore a connection.
        if (!leConnected(d)) return
        val w = Watch(d, now)
        synchronized(lock) { watches[d.address] = w }
        try {
            w.gatt = d.connectGatt(ctx, false, watchCallback(w), BluetoothDevice.TRANSPORT_LE)
        } catch (e: Throwable) {
            log("stream guard: could not start the link check for ${nameOf(d.address)} ($e)")
            synchronized(lock) { watches.remove(d.address) }
        }
    }

    private fun closeWatch(w: Watch) {
        synchronized(lock) { if (watches[w.device.address] === w) watches.remove(w.device.address) }
        try { w.gatt?.close() } catch (_: Throwable) {}
        w.gatt = null
    }

    private fun sendRead(w: Watch, now: Long) {
        if (w.outstanding) return
        val g = w.gatt ?: return
        val c = w.ch ?: return
        w.sentAt = now; w.outstanding = true
        val ok = try { g.readCharacteristic(c) } catch (_: Throwable) { false }
        if (!ok) w.outstanding = false
    }

    private fun watchCallback(w: Watch) = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                w.connected = true
                try { g.discoverServices() } catch (_: Throwable) {}
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val was = w.connected
                w.gone = true; w.connected = false
                if (was) linkGone(w.device.address, "the link check saw the link end")
                h.post { closeWatch(w) }
            }
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val all = try { g.services.flatMap { it.characteristics } } catch (_: Throwable) { emptyList() }
            val readable = all.filter { (it.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0 }
            val c = readable.firstOrNull { it.uuid == BATTERY_LEVEL } ?: readable.firstOrNull { it.uuid == DEVICE_NAME } ?: readable.firstOrNull()
            if (c == null) {
                if (!w.noReadable) log("stream guard: ${nameOf(w.device.address)} offers no readable value, so the link check cannot watch it")
                w.noReadable = true
                return
            }
            w.lastAnswer = SystemClock.elapsedRealtime()
            w.ch = c
        }
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            w.lastAnswer = SystemClock.elapsedRealtime()
            w.outstanding = false
        }
    }

    // ---- early warnings and the last net ----------------------------------------------------------

    private fun linkGone(addr: String, how: String) {
        if (addr !in activeAddrs) return
        // Earbuds made of two devices (Galaxy Buds 4): while another member of the active group is still connected,
        // Android keeps the group active and tears nothing down, so there is nothing to protect.
        if (activeAddrs.any { it != addr && otherStillConnected(it) }) return
        setSuspended(true, "the link to ${nameOf(addr)} ended ($how)", "gone")
    }

    private fun openGattServer() {
        try {
            val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            server = bm.openGattServer(ctx, object : BluetoothGattServerCallback() {
                override fun onConnectionStateChange(dev: BluetoothDevice, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_DISCONNECTED) linkGone(dev.address, "instant reaction")
                }
            })
            if (server == null) health("stream-guard-net", "attention", "the stream guard's instant reaction could not start (no GATT server)")
            else health("stream-guard-net", "ok", "the stream guard's instant reaction is ready")
        } catch (e: Throwable) {
            health("stream-guard-net", "attention", "the stream guard's instant reaction could not start ($e)")
        }
    }

    /**
     * Reads the system log as it is written, to see a disconnect the Googlebook starts about 25 ms before the link
     * drops. Drains continuously; if the reader ever ends, it is restarted after 5 s.
     */
    private fun startLogWatch() {
        Thread({
            while (true) {
                var p: Process? = null
                try {
                    p = ProcessBuilder("/system/bin/logcat", "-b", "main", "-T", "1", "-v", "brief").redirectErrorStream(true).start()
                    health("stream-guard-log", "ok", "the stream guard reads the Bluetooth log")
                    p.inputStream.bufferedReader().forEachLine { onLogLine(it) }
                    health("stream-guard-log", "attention", "the stream guard's log watch ended; it restarts in 5 s")
                } catch (e: Throwable) {
                    health("stream-guard-log", "attention", "the stream guard cannot read the Bluetooth log ($e)")
                } finally {
                    try { p?.destroy() } catch (_: Throwable) {}
                }
                SystemClock.sleep(5_000)
            }
        }, "budsfix-streamguard-log").apply { isDaemon = true }.start()
    }

    /** Other parts of the helper (the reconnect assist) see every log line here first. */
    @Volatile var lineHook: ((String) -> Unit)? = null

    private fun onLogLine(l: String) {
        try { lineHook?.invoke(l) } catch (_: Throwable) {}
        if (activeAddrs.isEmpty() || suspendedAt != 0L) return
        if (l.contains("disconnect_acl: Disconnecting peer")) {
            if (!l.contains("BT_TRANSPORT_LE")) return
            val a = suffixMatch(l) ?: return
            setSuspended(true, "the Googlebook is closing the link to ${nameOf(a)} (seen in the Bluetooth log before the link drops)", "local")
        } else if (l.contains("Binder") && l.contains("isconnect")) {
            if (l.contains("transport=1")) return
            val a = suffixMatch(l) ?: return
            setSuspended(true, "an app asked Bluetooth to disconnect ${nameOf(a)}", "local")
        } else if (l.contains("ISO disconnection from GD")) {
            if (l.contains("LOCAL_HOST")) return // normal stream stops and reconfigurations
            // With two-device earbuds the line does not say which earbud's channel closed; one earbud dropping
            // leaves the group active. Their last-earbud drop is caught by the link check and the instant reaction.
            if (activeAddrs.size > 1) return
            setSuspended(true, "an audio channel to ${nameOf(activeAddrs.first())} was lost (instant reaction)", "gone")
        }
    }

    /** The lid, through the same device state callback Android's Bluetooth sleep code uses. */
    private fun startLidWatch() {
        try {
            val dsmClass = Class.forName("android.hardware.devicestate.DeviceStateManager")
            val dsm = ctx.getSystemService(dsmClass) ?: error("no device state service")
            val dsClass = Class.forName("android.hardware.devicestate.DeviceState")
            val lidClosedProp = dsClass.getField("PROPERTY_LAPTOP_HARDWARE_CONFIGURATION_LID_CLOSED").getInt(null)
            val hasProperty = dsClass.getMethod("hasProperty", Int::class.javaPrimitiveType)
            val cbClass = Class.forName("android.hardware.devicestate.DeviceStateManager\$DeviceStateCallback")
            val handler = java.lang.reflect.InvocationHandler { proxy, m, args ->
                when (m.name) {
                    "onDeviceStateChanged" -> {
                        val s = args?.firstOrNull()
                        if (s != null && dsClass.isInstance(s)) onLid(hasProperty.invoke(s, lidClosedProp) as Boolean)
                        null
                    }
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "toString" -> "budsfix lid watch"
                    else -> null
                }
            }
            val cb = java.lang.reflect.Proxy.newProxyInstance(cbClass.classLoader, arrayOf(cbClass), handler)
            dsmClass.getMethod("registerCallback", Executor::class.java, cbClass).invoke(dsm, Executor { it.run() }, cb)
        } catch (e: Throwable) {
            log("stream guard: the lid watch is not available on this version (${e.cause ?: e})")
        }
    }

    private fun onLid(closed: Boolean) {
        val was = lidClosed
        lidClosed = closed
        if (closed && !was && activeAddrs.isNotEmpty())
            setSuspended(true, "the lid closed while ${nameOf(activeAddrs.first())} were active; the Googlebook goes to sleep and Bluetooth will close the link", "lid")
        if (!closed && was && suspendKind == "lid") h.post { setSuspended(false, "the lid is open again", "") }
    }

    /** Checks at once when playback starts or stops, instead of at the next tick. */
    private fun registerPlaybackWake() {
        try {
            audioManager()?.registerAudioPlaybackCallback(object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) {
                    h.removeCallbacks(tickTask); h.post(tickTask)
                }
            }, h)
        } catch (e: Throwable) {
            log("stream guard: could not watch playback ($e); checking on a timer only")
        }
    }
}
