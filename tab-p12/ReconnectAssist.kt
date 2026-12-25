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
 * one second after the wake). The helper then calls BluetoothDevice.connect(); in the test on 2026-12-15 that
 * connected them within 12 s once they were out of the case.
 *
 * The user's rule: a manual disconnect stays disconnected; a real drop or taking the buds out of the case must
 * reconnect by itself. A manual disconnect is a disconnect request from the Bluetooth panel (SystemUI) or Settings,
 * which Bluetooth logs with the asking app's package name, read by the stream guard's log watch (the user's decision, 2026-12-17:
 * other apps' requests count as drops). Bluetooth logs the asking app only for requests on the whole device
 * (disconnectAllEnabledProfiles, disconnectAcl); a request on the LE Audio profile alone is logged without it and
 * therefore counts as a drop too. The block ends when a bud reports charging in the case, when the buds are
 * connected over LE Audio again, when the device restarts, or when this device has not seen the buds for 10 minutes
 * of awake time and then sees them again (the user's decision, 2026-12-17). Without the log watch (stream guard switched off) it
 * cannot see manual disconnects, so it stays off too; while the log watch is not reading live (also during its replay
 * of the lines a stopped helper missed), with the lid closed, or with Bluetooth off, it waits. Before each connect it
 * waits 1 s, waits until the log reader has handled every line up to the sighting, and checks again, so a manual
 * disconnect made a moment earlier is seen first.
 *
 * Only where LE Audio is allowed and Classic audio (music and calls) is switched off for the buds (the Googlebook). On
 * the Tab P12 the buds reconnect by themselves over Classic, and two helpers both pulling the buds could take turns
 * pushing each other off, since the buds hold two devices at a time. At most 2 tries per 10 minutes, at least a minute
 * apart, saved across helper restarts. After a failed try, or a sighting the limits allowed no try for, the next try
 * follows by itself, for up to KEEP_TRYING_MS after the sighting, but only while one try of the 10 minutes stays free
 * for the next real sighting, so about every 10 minutes. Until 2026-12-18 a failed try was only logged, 9 of 13 tries
 * had failed, and the buds then stayed away from the Googlebook for minutes (for example from 00:42 to 00:47). File
 * no-reconnect-assist switches it off.
 */
object ReconnectAssist {
    private const val DIR = "/data/local/tmp/budsfix"
    private val OFF_FILE = File("$DIR/no-reconnect-assist")
    private val MANUAL_FILE = File("$DIR/reconnect-manual")
    private val TRIES_FILE = File("$DIR/reconnect-tries")
    private const val LE_AUDIO = 22
    private const val A2DP = 2
    private const val HEADSET = 1
    private const val POLICY_ALLOWED = 100
    private const val POLICY_FORBIDDEN = 0
    private const val STATE_CONNECTED = 2
    private const val TRY_GAP_MS = 60_000L
    private const val WINDOW_MS = 10 * 60_000L
    private const val TRIES_PER_WINDOW = 2
    private const val VERIFY_MS = 12_000L
    /** The user's decision (2026-12-17): wait this long before each connect, then check the manual block again. */
    private const val CONNECT_DELAY_MS = 1_000L
    /** How many seconds a connect waits at most for a log reader that runs behind. */
    private const val READER_WAITS = 10
    /** While a pause holds the assist back, the decision runs again every RETRY_MS, RETRIES times (2 minutes). */
    private const val RETRY_MS = 5_000L
    private const val RETRIES = 24
    /** After one sighting, failed tries are repeated (within the limits above) for this much awake time. */
    private const val KEEP_TRYING_MS = 60 * 60_000L
    /** How many tries WINDOW_MS may hold with one that follows by itself: one stays free for the next sighting. */
    private const val TRIES_BY_ITSELF = TRIES_PER_WINDOW - 1
    /** A planned try looks at the clock at least this often, because a timer does not run while the device sleeps. */
    private const val WAIT_STEP_MS = 30_000L
    /** The apps where the user taps Disconnect (package names checked on the Googlebook on 2026-12-17). */
    private val MANUAL_PACKAGES = setOf("com.android.systemui", "com.android.settings")
    private val PACKAGE = Regex("packageName:([A-Za-z0-9_.]+)")
    /**
     * A manual block is never cleared by "connected over LE Audio" this soon after it was set: the request is logged
     * before the link drops, so LE Audio still reads connected for a moment. The in-case report needs no hold.
     */
    private const val MANUAL_HOLD_MS = 10_000L
    /**
     * The user's decision (2026-12-17): if this device has not seen the buds at all for this long (no battery values from Fast
     * Pair, for example because they lay in their closed case), the next sighting ends a manual block. Only awake time
     * counts (uptime): the Googlebook gets a report within a second of waking while the buds are in use elsewhere, so
     * counting sleep would end a manual block after every sleep. Fast Pair writes only values that changed, so steady
     * values count as not seen too.
     */
    private const val AWAY_MS = 10 * 60_000L

    private lateinit var adapter: BluetoothAdapter
    private lateinit var log: (String) -> Unit
    private lateinit var health: (String, String, String) -> Unit
    private lateinit var post: (Long, () -> Unit) -> Unit
    private lateinit var guarded: (() -> Any?) -> Any?
    @Volatile private var leProxy: BluetoothProfile? = null
    @Volatile private var a2dpProxy: BluetoothProfile? = null
    @Volatile private var hfpProxy: BluetoothProfile? = null

    @Volatile private var enabled = false
    /** The blocked buds' address ending, or null. */
    @Volatile private var manual: String? = null
    @Volatile private var manualAt = 0L
    /** Wall-clock time of the last change of the manual block, saved, so a replayed older line cannot undo a clear. */
    @Volatile private var manualChangedAt = 0L
    private val manualLock = Any()
    private val triesLock = Any()
    @Volatile private var pausedNote = ""
    @Volatile private var appliesNote = ""
    @Volatile private var connectPending = false
    /** The last try followed by itself (see TRIES_BY_ITSELF), so a sighting right after it waits only TRY_GAP_MS. */
    @Volatile private var lastTryPlanned = false
    @Volatile private var answeredOne = 0
    /** uptime of the last battery report this helper saw for the buds; 0 until the first one. */
    @Volatile private var lastSeenUptime = 0L
    /** Uptime of the last report of a bud charging in the case: a connect decided before it is dropped. */
    @Volatile private var lastInCaseUptime = 0L
    /** Counts sightings; a decision that waits for a pause to end stops when a newer sighting starts its own. */
    @Volatile private var sightingGen = 0
    /** Elapsed time when the block was set (for its hold; immune to clock changes). */
    @Volatile private var manualHoldFrom = 0L
    /** This boot's id: a restart of the device ends a manual block (the user's decision, 2026-12-17). */
    private val bootId: String = try { File("/proc/sys/kernel/random/boot_id").readText().trim() } catch (_: Throwable) { "" }
    private val tries = ArrayDeque<Long>() // wall-clock times of recent tries, saved in TRIES_FILE
    @Volatile private var budsSuffixes: Set<String> = emptySet()

    /** guardedf runs a Bluetooth call under the helper's watchdog, which ends the helper if the call hangs. */
    fun start(ctx: Context, a: BluetoothAdapter, logf: (String) -> Unit, healthf: (String, String, String) -> Unit,
              guardedf: (() -> Any?) -> Any?, postf: (Long, () -> Unit) -> Unit) {
        adapter = a; log = logf; health = healthf; post = postf; guarded = guardedf
        if (OFF_FILE.exists()) { health("reconnect-assist", "info", "the reconnect assist is switched off (file no-reconnect-assist)"); return }
        if (!StreamGuard.isRunning()) {
            health("reconnect-assist", "info", "the reconnect assist is off because the stream guard's log watch, which it needs to see manual disconnects, is switched off")
            return
        }
        // Line 1: the blocked buds' address ending (empty when none); line 2: when the block last changed; line 3: the
        // boot it was set in (older files have no line 3 and keep their block).
        val saved = try { MANUAL_FILE.readLines() } catch (_: Throwable) { emptyList() }
        manual = saved.getOrNull(0)?.trim()?.ifEmpty { null }
        manualChangedAt = saved.getOrNull(1)?.trim()?.toLongOrNull() ?: 0L
        manualAt = manualChangedAt
        val savedBoot = saved.getOrNull(2)?.trim().orEmpty()
        if (manual != null && savedBoot.isNotEmpty() && bootId.isNotEmpty() && savedBoot != bootId) {
            // The change time is the boot, so a replay could still bring back a manual disconnect made after it.
            setManual(null, System.currentTimeMillis() - SystemClock.elapsedRealtime())
            log("reconnect assist: this device restarted since the manual disconnect, so that block is over")
        }
        try { TRIES_FILE.readLines().mapNotNull { it.trim().toLongOrNull() }.forEach { tries.addLast(it) } } catch (_: Throwable) {}
        // Know the buds from the start (empty while Bluetooth is off; the helper's 30 s check adds them later, know()).
        budsSuffixes = try {
            g { adapter.bondedDevices.filter { (it.name ?: "").contains("Pixel Buds") }.map { it.address.takeLast(5).lowercase() }.toSet() }
        } catch (_: Throwable) { emptySet() }
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                when (profile) { LE_AUDIO -> leProxy = proxy; A2DP -> a2dpProxy = proxy; HEADSET -> hfpProxy = proxy }
            }
            override fun onServiceDisconnected(profile: Int) {
                when (profile) { LE_AUDIO -> leProxy = null; A2DP -> a2dpProxy = null; HEADSET -> hfpProxy = null }
            }
        }
        try {
            g { adapter.getProfileProxy(ctx, listener, LE_AUDIO) }
            g { adapter.getProfileProxy(ctx, listener, A2DP) }
            g { adapter.getProfileProxy(ctx, listener, HEADSET) }
        } catch (e: Throwable) { health("reconnect-assist", "attention", "the reconnect assist cannot reach LE Audio ($e)"); return }
        enabled = true
        StreamGuard.lineHooks += ::onLogLine
        health("reconnect-assist", "ok", "ready; it connects the Pixel Buds here when they are out of the case and in range but not connected, " +
            "only where LE Audio is allowed and Classic audio is switched off for them")
    }

    /** Called by the helper's 30 s check for every paired Pixel Buds, so buds paired or seen later are known too. */
    fun know(d: BluetoothDevice) {
        val s = d.address.takeLast(5).lowercase()
        if (s !in budsSuffixes) budsSuffixes = budsSuffixes + s
        // A sighting comes only when a battery value changed: the 30 s check also ends a block once the buds are
        // connected over LE Audio again (for example Disconnect, then Connect in the Bluetooth panel).
        if (enabled && blocked(s) && leAudioConnected(d) && clearManual(s))
            log("reconnect assist: the buds are connected over LE Audio again, so the manual disconnect is over")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> g(f: () -> T): T = guarded(f) as T

    private fun policy(proxy: Any?, d: BluetoothDevice): Int? = try {
        g { proxy?.javaClass?.getMethod("getConnectionPolicy", BluetoothDevice::class.java)?.invoke(proxy, d) as Int? }
    } catch (_: Throwable) { null }

    /**
     * True where the buds should use LE Audio and Classic audio is switched off for them (the Googlebook, read on
     * 2026-12-17: LE Audio 100, A2DP 0, phone calls (HFP) 0). connect() connects every profile whose setting is above
     * 0, so Classic music and calls must both read 0. Android also answers 0 for those when their service is detached,
     * Bluetooth is off or the call fails; what keeps this safe is that LE Audio answers 0 in the same failures, and
     * the assist acts only on an LE Audio answer of exactly 100. A profile service that never attached reads as null.
     */
    private fun leAudioOnly(d: BluetoothDevice): Boolean {
        val le = policy(leProxy, d) ?: return false
        val classic = policy(a2dpProxy, d) ?: return false
        val calls = policy(hfpProxy, d) ?: return false
        return le == POLICY_ALLOWED && classic == POLICY_FORBIDDEN && calls <= POLICY_FORBIDDEN
    }

    /** Connected over LE Audio (not just any link, such as one an app keeps open). */
    private fun leAudioConnected(d: BluetoothDevice): Boolean = try {
        g { (leProxy?.getConnectionState(d) ?: -1) == STATE_CONNECTED }
    } catch (_: Throwable) { false }

    private fun nameOf(d: BluetoothDevice): String = try { g { d.name } } catch (_: Throwable) { null } ?: "the Pixel Buds"

    /** Why the assist must not connect right now, or "" when it may. */
    private fun pauseReason(): String = when {
        !StreamGuard.logWatchHealthy() -> "the stream guard's log watch is not reading, so a manual disconnect could go unseen"
        StreamGuard.testRunning() -> "a stream guard test run is running, and its disconnects are not drops"
        StreamGuard.isLidClosed() -> "the lid is closed"
        (try { g { adapter.state } } catch (_: Throwable) { -1 }) != BluetoothAdapter.STATE_ON -> "Bluetooth is not on"
        else -> ""
    }

    /** Health text about whether the assist can act here, written only when it changes. */
    private fun noteApplies(key: String, level: String, text: String) {
        if (appliesNote == key) return
        appliesNote = key
        health("reconnect-assist", level, text)
    }

    /**
     * Called when Fast Pair wrote new battery values for Pixel Buds (it saw their broadcast). budCharging: a bud
     * reports charging with a real level, so it is in the case. Fast Pair's "both buds unknown" values count as out of
     * the case: on 2026-12-15 they were what announced the buds coming out of the case, and the reconnect worked.
     */
    fun seen(d: BluetoothDevice, budCharging: Boolean) {
        if (!enabled) return
        val mine = d.address.takeLast(5).lowercase()
        know(d)
        val up = SystemClock.uptimeMillis()
        val prev = lastSeenUptime
        lastSeenUptime = up
        // Not seen for AWAY_MS of awake time while this helper ran: they were away or in their closed case.
        if (prev > 0L && up - prev >= AWAY_MS && clearManual(mine, hold = false))
            log("reconnect assist: this device had not seen the buds for ${(up - prev) / 60_000} minutes of awake time (for example in their closed case), so the manual disconnect is over")
        if (budCharging) {
            // In the case: never connect now (the user's rule is to connect when they come OUT of the case), but a
            // manual disconnect is over once they have been back in the case. A connect still waiting is dropped.
            lastInCaseUptime = up
            if (clearManual(mine, hold = false)) log("reconnect assist: the buds were back in the case; a later reconnect is allowed again")
            return
        }
        decide(d, mine, up, synchronized(triesLock) { ++sightingGen }, 0)
    }

    /**
     * The decision for one sighting. Fast Pair writes only values that changed, so a sighting may not come again for
     * minutes: while a pause holds the assist back (log replay, a reader restart, the lid, a test run), the same
     * decision runs again every RETRY_MS for up to RETRIES times, until a newer sighting takes over ([gen]). [max] is
     * how many tries WINDOW_MS may hold with this one: all of them for a sighting, TRIES_BY_ITSELF for a planned try.
     */
    private fun decide(d: BluetoothDevice, mine: String, sightedUptime: Long, gen: Int, retry: Int, max: Int = TRIES_PER_WINDOW) {
        if (!enabled || gen != sightingGen || lastInCaseUptime > sightedUptime) return
        if (leAudioConnected(d)) { clearManual(mine); return }
        if (blocked(mine)) return
        val pause = pauseReason()
        if (pause.isNotEmpty()) {
            if (pause != pausedNote) { pausedNote = pause; log("reconnect assist: not connecting the buds now: $pause; trying again every ${RETRY_MS / 1000} s for ${RETRIES * RETRY_MS / 60_000} minutes") }
            if (retry < RETRIES) post(RETRY_MS) { decide(d, mine, sightedUptime, gen, retry + 1, max) }
            return
        }
        pausedNote = ""
        if (StreamGuard.leAudioSupported() == false) {
            noteApplies("idle", "info", "the reconnect assist does nothing here, because Bluetooth has no LE Audio on this device")
            return
        }
        if (leProxy == null || a2dpProxy == null || hfpProxy == null) {
            noteApplies("waiting", "info", "the reconnect assist is waiting for Android's LE Audio and Classic audio services to answer, so it cannot act yet")
            if (retry < RETRIES) post(RETRY_MS) { decide(d, mine, sightedUptime, gen, retry + 1, max) }
            return
        }
        if (!leAudioOnly(d)) {
            noteApplies("idle", "info", "the reconnect assist does nothing here, because LE Audio is not the only audio the Pixel Buds use on this device")
            return
        }
        noteApplies("active", "ok", "connects the Pixel Buds here when they are out of the case and in range but not connected (LE Audio only on this device)")
        if (!tryAllowed(System.currentTimeMillis(), max)) {
            val wait = gapAfterPlannedTry(System.currentTimeMillis(), max)
            if (wait > 0L) post(minOf(wait + 500L, WAIT_STEP_MS)) { decide(d, mine, sightedUptime, gen, retry, max) }
            else tryAgainLater(d, mine, sightedUptime)
            return
        }
        // A connect is already waiting (a few seconds at most). Look again after it instead of dropping this sighting.
        if (connectPending) { if (retry < RETRIES) post(RETRY_MS) { decide(d, mine, sightedUptime, gen, retry + 1, max) }; return }
        connectPending = true
        // Wait a moment and check again; the connect also waits until the log reader has handled every line up to
        // this moment, so a manual disconnect made just before is seen first even when the reader runs behind.
        val askedAt = System.currentTimeMillis()
        post(CONNECT_DELAY_MS) { connectNow(d, mine, askedAt, 1, sightedUptime, gen, retry, max) }
    }

    /** True when a try fits the limits (at least a minute apart, at most [max] in WINDOW_MS). */
    private fun tryAllowed(now: Long, max: Int): Boolean = synchronized(triesLock) {
        tries.removeAll { now - it > WINDOW_MS || it > now }
        !(tries.isNotEmpty() && now - tries.last() < TRY_GAP_MS) && tries.size < max
    }

    /** Milliseconds until a planned try fits the limits; 0 when one fits now. */
    private fun waitForTry(now: Long): Long = synchronized(triesLock) {
        tries.removeAll { now - it > WINDOW_MS || it > now }
        val gap = if (tries.isEmpty()) 0L else tries.last() + TRY_GAP_MS - now
        val window = if (tries.size < TRIES_BY_ITSELF) 0L else tries.elementAt(tries.size - TRIES_BY_ITSELF) + WINDOW_MS + 1 - now
        maxOf(gap, window, 0L)
    }

    /**
     * Milliseconds a real sighting still has to wait when only the minute after a planned try holds it back, else 0.
     * The try kept free for it is still there, so it must not be put off like a planned one (2026-12-18: the planned
     * try right after waking failed, and the sighting 57 s later would have waited 10 minutes).
     */
    private fun gapAfterPlannedTry(now: Long, max: Int): Long = synchronized(triesLock) {
        if (max > TRIES_BY_ITSELF && lastTryPlanned && tries.isNotEmpty() && tries.size < max) tries.last() + TRY_GAP_MS - now else 0L
    }

    /**
     * Plans the next decision for the moment a try fits again and still leaves one free for a sighting. It becomes the newest decision, so only one
     * is ever waiting; a later sighting takes over from it, and [decide] checks the case, the block, the link, the lid
     * and the limits again before anything happens.
     */
    private fun tryAgainLater(d: BluetoothDevice, mine: String, sightedUptime: Long) {
        if (SystemClock.uptimeMillis() - sightedUptime > KEEP_TRYING_MS) {
            log("reconnect assist: not trying again for now, because the buds were last seen more than ${KEEP_TRYING_MS / 60_000} minutes ago")
            return
        }
        waitThenDecide(d, mine, sightedUptime, synchronized(triesLock) { ++sightingGen })
    }

    private fun waitThenDecide(d: BluetoothDevice, mine: String, sightedUptime: Long, gen: Int) {
        post(minOf(waitForTry(System.currentTimeMillis()) + 500L, WAIT_STEP_MS)) {
            if (gen == sightingGen) {
                if (waitForTry(System.currentTimeMillis()) > 0L) waitThenDecide(d, mine, sightedUptime, gen)
                else decide(d, mine, sightedUptime, gen, 0, TRIES_BY_ITSELF)
            }
        }
    }

    private fun connectNow(d: BluetoothDevice, mine: String, askedAt: Long, attempt: Int, sightedUptime: Long, gen: Int, retry: Int, max: Int) {
        if (!StreamGuard.logReadPast(askedAt)) {
            if (attempt < READER_WAITS) { post(1_000L) { connectNow(d, mine, askedAt, attempt + 1, sightedUptime, gen, retry, max) }; return }
            connectPending = false
            log("reconnect assist: not connecting the buds yet, because the log reader is more than $READER_WAITS s behind and a manual disconnect could still be unread")
            if (retry < RETRIES) post(RETRY_MS) { decide(d, mine, sightedUptime, gen, retry + 1, max) }
            return
        }
        connectPending = false
        // Back in the case since the sighting (a charging report arrived during the wait): never connect then.
        if (lastInCaseUptime > sightedUptime) return
        if (blocked(mine) || leAudioConnected(d) || !leAudioOnly(d)) return
        if (pauseReason().isNotEmpty()) { if (retry < RETRIES) post(RETRY_MS) { decide(d, mine, sightedUptime, gen, retry + 1, max) }; return }
        val now = System.currentTimeMillis()
        // The last check sits right before the call, under the lock a manual disconnect is set with; a try is counted
        // only when the connect is really made.
        synchronized(manualLock) {
            if (manual.equals(mine, ignoreCase = true)) return
            synchronized(triesLock) {
                if (!tryAllowed(now, max)) { if (gen == sightingGen) tryAgainLater(d, mine, sightedUptime); return }
                tries.addLast(now); lastTryPlanned = max == TRIES_BY_ITSELF
                writeAtomically(TRIES_FILE, tries.joinToString("\n") + "\n")
            }
        }
        val r = try { g { BluetoothDevice::class.java.getMethod("connect").invoke(d) } } catch (e: Throwable) { "failed: ${e.cause ?: e}" }
        log("reconnect assist: ${nameOf(d)} are in range but not connected here; connecting them (result $r)")
        // Update-proof: connect() answers 0 (success) today. Answer 1 also comes while Bluetooth is just turning on or
        // off, so it is a warning only twice in a row; any other answer or a missing method is a warning at once.
        when {
            r == 0 -> { answeredOne = 0; health("reconnect-assist-call", "ok", "Android's connect call worked the last time it was used") }
            r == 1 && ++answeredOne < 2 -> {}
            else -> health("reconnect-assist-call", "attention", "Android's connect call answered $r instead of 0; after an update the reconnect assist may no longer reconnect the Pixel Buds")
        }
        post(VERIFY_MS) {
            if (leAudioConnected(d)) {
                log("reconnect assist: ${nameOf(d)} are connected again")
                health("reconnect-assist", "ok", "connected the Pixel Buds here at ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date())} when they came into range")
                appliesNote = "connected"
            } else {
                log("reconnect assist: ${nameOf(d)} did not connect over LE Audio within ${VERIFY_MS / 1000} s (they may be in a closed case or busy with two other devices)")
                // A newer sighting since this try has its own plan; replacing it would bring this older one back.
                if (gen == sightingGen) tryAgainLater(d, mine, sightedUptime)
            }
        }
    }

    private fun blocked(mine: String): Boolean = manual.equals(mine, ignoreCase = true)

    /** Writes a small file through a new file and a rename, so a kill in between never leaves it empty. */
    private fun writeAtomically(f: File, text: String) {
        try {
            val tmp = File(f.path + ".new")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) f.writeText(text)
        } catch (_: Throwable) {}
    }

    /** Sets (addr) or clears (null) the block; at = when it happened (a replayed line's own time). */
    private fun setManual(addr: String?, at: Long = System.currentTimeMillis()) {
        synchronized(manualLock) {
            manual = addr
            if (addr != null) {
                manualAt = at; manualChangedAt = maxOf(manualChangedAt, at)
                manualHoldFrom = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - at).coerceIn(0L, MANUAL_HOLD_MS)
            } else manualChangedAt = at
            writeAtomically(MANUAL_FILE, (addr ?: "") + "\n$manualChangedAt\n$bootId\n")
        }
    }

    /** True while a manual disconnect blocks these buds (the LE Audio repair step then leaves them alone). */
    fun isBlocked(d: BluetoothDevice): Boolean = enabled && blocked(d.address.takeLast(5).lowercase())

    /**
     * Clears the manual block of the buds ending in [mine]; with [hold], never within MANUAL_HOLD_MS of it being set.
     * True when it was cleared.
     */
    private fun clearManual(mine: String, hold: Boolean = true): Boolean = synchronized(manualLock) {
        if (!manual.equals(mine, ignoreCase = true) || (hold && SystemClock.elapsedRealtime() - manualHoldFrom < MANUAL_HOLD_MS)) return false
        setManual(null)
        true
    }

    /**
     * From the stream guard's log watch: Bluetooth logs requests on the whole device with the asking app
     * ("disconnectAllEnabledProfiles: device=..., from uid/pid=... packageName:..."). Only the Bluetooth panel
     * (SystemUI) and Settings count as a manual disconnect; other apps' requests count as drops and are only logged.
     * Requests for the Classic link alone (transport=1, the helper's own Classic fix) are ignored.
     */
    private fun onLogLine(l: String, wall: Long, replay: Boolean) {
        if (!l.contains("Binder") || !l.contains("isconnect") || !l.contains("from uid/pid") || l.contains("transport=1")) return
        val s = budsSuffixes.firstOrNull { StreamGuard.namesAddress(l, it) } ?: return
        val pkg = PACKAGE.find(l)?.groupValues?.get(1)
        if (pkg != null && pkg !in MANUAL_PACKAGES) {
            if (!replay) log("reconnect assist: $pkg asked Bluetooth to disconnect the buds; only the Bluetooth panel and Settings count as a manual disconnect, so the buds reconnect as after a drop")
            return
        }
        val at = if (replay && wall > 0L) wall else System.currentTimeMillis()
        synchronized(manualLock) {
            // A replayed line from before the last change (for example before the buds went back into the case) was
            // already handled; it must not bring a cleared block back.
            if (replay && wall <= manualChangedAt) return
            if (manual.equals(s, ignoreCase = true)) {
                manualAt = maxOf(manualAt, at)
                manualHoldFrom = maxOf(manualHoldFrom, SystemClock.elapsedRealtime() - (System.currentTimeMillis() - at).coerceIn(0L, MANUAL_HOLD_MS))
                return
            }
            setManual(s, at)
        }
        // The log write happens on the log watch thread after the guard has already acted on this line.
        log("reconnect assist: a manual disconnect of the buds was asked for" +
            (if (pkg == null) " (the log line did not say by which app; treated as manual)" else "") +
            (if (replay) " earlier, while the log was not being read live" else "") +
            "; they stay disconnected until they have been back in the case, are connected over LE Audio again, " +
            "this device restarts, or it has not seen them for 10 minutes")
    }
}
