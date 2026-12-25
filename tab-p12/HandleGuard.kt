package local.budsfix

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.media.AudioManager
import android.os.PowerManager
import android.os.SystemClock
import java.io.File

/**
 * Keeps the Lenovo Tab P12's Bluetooth from running out of file handles.
 *
 * The fault (read on 2026-12-18 in the machine code of its libbluetooth_jni.so, build ST_260919): the function that
 * frees a queue (fixed_queue_free) tests its two event handles the wrong way round and closes them only when there are
 * none, so every ended connection leaves handles open: 8 per L2CAP channel, 4 per RFCOMM port, 12 for one service
 * search with its channel. At 32768 open handles Bluetooth crashes with "Too many open files" (2026-11-26, 12-04).
 * Only a new Bluetooth process is free of them. Switching Bluetooth off and on does not give one: Lenovo's app
 * com.zui.udevice keeps Bluetooth LE registered, so the process goes on (2026-12-15 03:12:09 and 2026-12-17 05:35).
 *
 * What this does: it reads how many handles are open, and once there are about 20000, it ends the Bluetooth app one
 * time at a quiet moment (am force-stop). Android's Bluetooth switch stays on all the time, and Android starts the app
 * again by itself, as it did 0.4 s after each of the three real crashes. If it does not, this helper asks for it, also
 * after the helper itself was restarted in between. A moment is quiet when, for at least QUIET_MS, the screen was off,
 * no sound played, there was no call, no headset, earbuds or network sharing was connected, no phone or computer was
 * connected (it may be sending a file) and Bluetooth was not searching. Anything else on this Bluetooth, such as a mouse
 * or a keyboard, loses its connection for a few seconds (accepted by the user on 2026-12-18).
 *
 * How it counts: Android gives a new handle always the lowest free number, so when Bluetooth's log names handle N,
 * at least N are open. The kernel's table size (FDSize) is the second source, if the log ever stops naming them.
 *
 * Works only where the file restart-full-bluetooth exists (the Tab P12). Everything but [onLine] and [start] runs on the
 * worker.
 */
object HandleGuard {
    private const val DIR = "/data/local/tmp/budsfix"
    private val ON_FILE = File("$DIR/restart-full-bluetooth")
    /** "pid:start time|highest handle" of the Bluetooth process the count belongs to. */
    private val COUNT_FILE = File("$DIR/bt-handles")
    /** The wall-clock times of the last planned restarts, one per line, so the crash recorder can tell them apart. */
    private val PLANNED_FILE = File("$DIR/bt-planned-restarts")
    /**
     * "wall-clock time|time since boot|boot id|old pid:start time|stage" while a planned restart is not confirmed yet.
     * Stage "noted": Bluetooth was not touched yet. Stage "sent": the stop was sent, so Bluetooth must be seen back.
     */
    private val PENDING_FILE = File("$DIR/bt-restart-pending")
    private const val PACKAGE = "com.android.bluetooth"
    private const val DEFAULT_LIMIT = 32_768
    /** Restart from this share of the limit on: 20000 of 32768. */
    private const val DUE_PERCENT = 61L
    /** From this share on (about 28000), the health text says so when no quiet moment comes. */
    private const val URGENT_PERCENT = 85L
    /** While a restart is due: one look every LOOK_MS of awake time, so use between two looks does not go unseen. */
    private const val LOOK_MS = 5_000L
    /** It must have been quiet for this long, and in this many looks in a row. */
    private const val QUIET_MS = 180_000L
    private const val QUIET_LOOKS = 12
    /** After a longer pause between two looks this device slept, and nobody knows what happened: the time starts anew. */
    private const val SLEPT_MS = 30_000L
    /** Keeps the processor (not the screen) running for the quiet time, so it can be watched without a gap. */
    private const val WATCH_AWAKE_MS = QUIET_MS + 60_000L
    /** After a restart that could not be done at the end of the quiet time: no new try for this long. */
    private const val REST_MS = 30 * 60_000L
    /**
     * After this many quiet times that were cut short, each within an hour of the one before, it rests for a while after
     * every further one, so this device can sleep. Near the limit it never rests: a restart matters more then.
     */
    private const val MAX_BROKEN = 5
    private const val BROKEN_SERIES_MS = 3_600_000L
    private const val BROKEN_REST_MS = 10 * 60_000L
    /** Never two planned restarts within this time, whatever the count says. */
    private const val MIN_GAP_MS = 6 * 3_600_000L
    /** When the table is more than half full and the log names only lower handles, the log is believed this long. */
    private const val BLIND_AFTER_MS = 3 * 3_600_000L
    /** After the restart: one look every VERIFY_STEP_MS, VERIFY_STEPS times (10 minutes), then one every SLOW_STEP_MS. */
    private const val VERIFY_STEP_MS = 2_000L
    private const val VERIFY_STEPS = 300
    private const val SLOW_STEP_MS = 60_000L
    /** If Bluetooth is still off after this many looks (20 s), Android is asked to switch it on, then again every 60 s. */
    private const val FIRST_ENABLE_STEP = 10
    private const val ENABLE_EVERY_STEPS = 30
    /** After the first 10 minutes it is asked every 10 minutes. */
    private const val ENABLE_EVERY_SLOW_STEPS = 10
    /** The old process must be gone after this many looks (20 s); otherwise the force-stop did not work. */
    private const val SAME_PROCESS_STEPS = 10
    /** Keeps the processor (not the screen) running while Bluetooth comes back; Android ends it by itself after this. */
    private const val AWAKE_MS = 60_000L
    private const val PLANNED_TOLERANCE_MS = 15_000L
    /** Profiles whose connection means "in use": headset, A2DP, network sharing, A2DP sink, headset client, hearing aid, LE Audio. */
    private val IN_USE_PROFILES = intArrayOf(1, 2, 5, 11, 16, 21, 22)

    /** The running Bluetooth process: id is "pid:start time", name its command line. */
    class Bt(val pid: String, val id: String, val name: String)

    /** A restart that is due: for which process, and the text about its handles. */
    private class Due(val bt: Bt, val text: String, val urgent: Boolean, val limit: Int)

    private lateinit var ctx: Context
    private lateinit var adapter: BluetoothAdapter
    private lateinit var log: (String) -> Unit
    private lateinit var health: (String, String, String) -> Unit
    private lateinit var guarded: (() -> Any?) -> Any?
    private lateinit var post: (Long, () -> Unit) -> Unit
    private lateinit var run: (List<String>, Int, Long) -> Pair<String, String>
    private lateinit var bt: () -> Bt?
    private lateinit var budsConnected: () -> Boolean
    private lateinit var peerConnected: () -> Boolean
    private lateinit var endHelper: () -> Unit

    @Volatile private var enabled = false
    /** True from the force-stop until Bluetooth is confirmed back or was switched off by hand: the helper must not end itself then. */
    @Volatile var restarting = false
        private set

    // Written by the log reader's thread, read by the worker.
    private val lineLock = Any()
    private var linePid = ""
    private var lineMax = 0

    private var countFor = ""
    private var highest = 0
    private var savedHighest = 0
    private var blindSince = 0L
    private var due: Due? = null
    private var watching = false
    private var quietSince = 0L
    private var quietLooks = 0
    private var lastLook = 0L
    private var restUntil = 0L
    private var broken = 0
    private var brokenAt = 0L
    private var shown = ""
    private var awake: PowerManager.WakeLock? = null
    private var idAtStart = ""

    /**
     * [runf] runs a command with a size cap and a deadline and returns its output and "done" when it ended by itself.
     * [peerf] is true when a paired phone or computer is connected, or when that cannot be told. The Tab P12 cannot say over
     * which transport, so a lasting LE link counts too.
     * [endf] ends this helper the way it ends when Bluetooth goes off, so the supervisor starts a fresh one.
     */
    fun start(c: Context, a: BluetoothAdapter, logf: (String) -> Unit, healthf: (String, String, String) -> Unit,
              guardedf: (() -> Any?) -> Any?, postf: (Long, () -> Unit) -> Unit,
              runf: (List<String>, Int, Long) -> Pair<String, String>, btf: () -> Bt?, budsf: () -> Boolean,
              peerf: () -> Boolean, endf: () -> Unit) {
        ctx = c; adapter = a; log = logf; health = healthf; guarded = guardedf; post = postf
        // A command that cannot even be started (no memory) must not stop the checks that follow it.
        run = { cmd, cap, ms -> try { runf(cmd, cap, ms) } catch (e: Throwable) { "" to "failed: $e" } }
        bt = { try { btf() } catch (_: Throwable) { null } }
        budsConnected = budsf; peerConnected = peerf; endHelper = endf
        if (!ON_FILE.exists()) return
        enabled = true
        StreamGuard.lineHooks += ::onLine
        resumePending()
    }

    /**
     * A Bluetooth log line as the stream guard's reader gets it ("-v epoch"), for example "1797585422.770  2254  2412 I
     * bt_btif_sock_rfcomm: [btif_sock_rfc.cc(446)] cleanup_rfc_slot: cleanup_rfc_slot: slot->fd= 7025, slot->app_fd= -1".
     * Only lines of the Bluetooth process itself count (its process number is compared in [count]); any app could write
     * such a text.
     */
    private fun onLine(l: String, @Suppress("UNUSED_PARAMETER") wall: Long, @Suppress("UNUSED_PARAMETER") replay: Boolean) {
        val i = l.indexOf(LINE_MARK)
        if (i < 0) return
        val n = numberAt(l, i + LINE_MARK.length) ?: return
        val pid = pidOf(l) ?: return
        synchronized(lineLock) {
            if (pid != linePid) { linePid = pid; lineMax = 0 }
            if (n > lineMax) lineMax = n
        }
    }
    private const val LINE_MARK = "cleanup_rfc_slot: slot->fd="

    private fun numberAt(l: String, from: Int): Int? {
        var i = from
        while (i < l.length && l[i] == ' ') i++
        val s = i
        while (i < l.length && l[i] in '0'..'9' && i - s < 7) i++
        return if (i == s) null else l.substring(s, i).toIntOrNull()
    }

    /** The process number of a "-v epoch" line: the second field ("   1797340264.429  1234  5678 I Tag: ..."). */
    private fun pidOf(l: String): String? {
        var i = 0
        while (i < l.length && l[i] == ' ') i++
        while (i < l.length && l[i] != ' ') i++
        while (i < l.length && l[i] == ' ') i++
        val s = i
        while (i < l.length && l[i] in '0'..'9') i++
        return if (i == s || i >= l.length || l[i] != ' ') null else l.substring(s, i)
    }

    /** Every 30 s, on the worker: counts, and decides whether a restart is due. [look] then waits for the quiet moment. */
    fun tick() {
        if (!enabled || restarting) return
        if (undoLeft != 0L) takeBack(undoLeft) else if (markLeft) clearPending()
        val p = bt() ?: run { notDue(); return }
        if (p.name != PACKAGE) { notDue(); show("info", "the handle guard does nothing, because Bluetooth runs as ${p.name} here"); return }
        val limit = limitOf(p.pid)
        count(p)
        val blind = isBlind(p, limit)
        val text = if (blind) "more than ${limit / 2} of $limit handles are open in Bluetooth" else "at least ${highest / 100 * 100} of $limit handles are open in Bluetooth"
        if (!blind && highest.toLong() * 100 < limit * DUE_PERCENT) {
            notDue()
            show("info", "$text; from ${(limit.toLong() * DUE_PERCENT + 99) / 100} on it is restarted at a quiet moment")
            return
        }
        val now = System.currentTimeMillis()
        var tries = planned()
        if (tries.any { it > now }) {
            // This device's clock went back. Count the gap from now on, so it neither fails nor lasts for years.
            tries = tries.map { minOf(it, now) }
            if (!write(PLANNED_FILE, tries.joinToString("\n") + "\n")) { notDue(); show("attention", "$text, but this helper cannot write its files, so it does not restart Bluetooth"); return }
        }
        if (now - (tries.maxOrNull() ?: 0L) < MIN_GAP_MS) {
            notDue()
            show("attention", "$text, and the last restart was tried less than ${MIN_GAP_MS / 3_600_000} hours ago; the next one waits")
            return
        }
        // Without the exact number nobody knows how near the limit is.
        due = Due(p, text, blind || highest.toLong() * 100 >= limit * URGENT_PERCENT, limit)
        if (!watching) look()
    }

    /**
     * True when the table holds more than half the limit although the log names no such handle, so the log no longer tells
     * the count: at once when it is far behind, otherwise after BLIND_AFTER_MS.
     */
    private fun isBlind(p: Bt, limit: Int): Boolean {
        val half = limit / 2
        if ((statusNumber(p.pid, "FDSize:") ?: 0) <= half || highest > half) { blindSince = 0L; return false }
        val up = SystemClock.elapsedRealtime()
        if (blindSince == 0L) blindSince = up
        return highest < half * 3 / 4 || up - blindSince >= BLIND_AFTER_MS
    }

    private fun look() {
        val d = due
        if (d == null || restarting || SystemClock.elapsedRealtime() < restUntil) return
        val why = inUse()
        if (why != null) {
            // The next tick starts looking again.
            if (quietSince != 0L) {
                val up = SystemClock.elapsedRealtime()
                broken = if (up - brokenAt > BROKEN_SERIES_MS) 1 else broken + 1
                brokenAt = up
                if (broken >= MAX_BROKEN && !d.urgent) restUntil = up + BROKEN_REST_MS
            }
            notQuietNow()
            show(if (d.urgent) "attention" else "info", "${d.text}; the restart waits for a quiet moment ($why)" +
                if (d.urgent) ". At ${d.limit} Bluetooth crashes. It is restarted by itself once it is on, the screen has been off for 3 minutes, nothing plays, and no audio device, phone or computer is connected" else "")
            return
        }
        val up = SystemClock.elapsedRealtime()
        if (quietSince == 0L || up - lastLook > SLEPT_MS) {
            // Asked before this device is kept awake: under airplane mode nothing is done, also when Bluetooth is on.
            if (!switchIsOn(d)) return
            quietSince = up; quietLooks = 0
            stayAwake(WATCH_AWAKE_MS)
        }
        lastLook = up
        quietLooks++
        if (up - quietSince >= QUIET_MS && quietLooks >= QUIET_LOOKS) { restart(d); return }
        // The status says what the guard does now. Until 2026-12-24 nothing was written here, so the reason of the last
        // busy look (for example "the screen is on") stayed in the health file for the whole quiet wait.
        show(if (d.urgent) "attention" else "info", "${d.text}; everything is quiet now, and Bluetooth is restarted once that has lasted ${QUIET_MS / 60_000} minutes")
        watching = true
        post(LOOK_MS) { watching = false; look() }
    }

    private fun notQuietNow() { quietSince = 0L; quietLooks = 0; maySleep() }
    private fun notDue() { due = null; notQuietNow() }

    private fun show(level: String, text: String) {
        if (shown == level + text) return
        shown = level + text
        health("bt-handles", level, text)
    }

    /** Takes over the highest handle the log has named for this Bluetooth process, and keeps it across helper restarts. */
    private fun count(p: Bt) {
        if (p.id != countFor) {
            countFor = p.id
            val saved = try { COUNT_FILE.readText().trim().split('|') } catch (_: Throwable) { emptyList() }
            highest = if (saved.size == 2 && saved[0] == p.id) saved[1].toIntOrNull() ?: 0 else 0
            savedHighest = highest
            blindSince = 0L
            notQuietNow()
        }
        synchronized(lineLock) { if (linePid == p.pid && lineMax > highest) highest = lineMax }
        if (highest >= savedHighest + 100) { savedHighest = highest; write(COUNT_FILE, "${p.id}|$highest\n") }
    }

    /** Why this is not a quiet moment, or null when it is. Anything that cannot be read counts as in use. */
    private fun inUse(): String? = try {
        val power = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when {
            g { power.isInteractive } -> "the screen is on"
            g { adapter.state } != BluetoothAdapter.STATE_ON -> "Bluetooth is not on"
            g { audio.mode } != AudioManager.MODE_NORMAL -> "there is a call"
            g { audio.isMusicActive } -> "sound is playing"
            budsConnected() -> "the Pixel Buds are connected"
            IN_USE_PROFILES.any { p -> g { adapter.getProfileConnectionState(p) } != 0 } -> "an audio device or a shared network is connected"
            peerConnected() -> "a phone or a computer is connected and may be sending a file"
            g { adapter.isDiscovering } -> "Bluetooth is searching for devices"
            else -> null
        }
    } catch (e: Throwable) { "could not be checked: $e" }

    @Suppress("UNCHECKED_CAST")
    private fun <T> g(f: () -> T): T = guarded(f) as T

    private fun restart(d: Due) {
        // Only while Android's own Bluetooth switch is plainly on: then "on" is also what it must be afterwards.
        if (!switchIsOn(d)) return
        val wall = System.currentTimeMillis()
        val note = "$wall|${SystemClock.elapsedRealtime()}|${bootId()}|${d.bt.id}"
        // Both files first: they must exist before the process ends.
        if (!write(PENDING_FILE, "$note|noted\n") || !write(PLANNED_FILE, (planned().takeLast(19) + wall).joinToString("\n") + "\n")) {
            undo(wall)
            rest()
            show("attention", "${d.text}, but the restart could not be noted down, so it was not done")
            return
        }
        // The very last look, after the files: nothing may have started in between.
        if (inUse() != null || bt()?.id != d.bt.id) { undo(wall); return }
        if (!write(PENDING_FILE, "$note|sent\n")) {
            undo(wall)
            rest()
            show("attention", "${d.text}, but the restart could not be noted down, so it was not done")
            return
        }
        restarting = true
        due = null; quietSince = 0L; quietLooks = 0; broken = 0
        stayAwake(AWAKE_MS)
        log("handle guard: ${d.text}, because this Bluetooth never closes the handles of ended connections; ending the Bluetooth app once while nothing uses it, Android starts it again")
        val r = run(listOf("/system/bin/am", "force-stop", PACKAGE), 4_096, 10_000L)
        if (r.second != "done" || r.first.isNotBlank()) log("handle guard: am force-stop said: ${r.first.trim().take(200)} (${r.second})")
        verify(d.bt.id, wall, 1, false)
    }

    /** True when Android's Bluetooth switch is plainly on; otherwise says so and rests. */
    private fun switchIsOn(d: Due): Boolean {
        val switch = setting()
        if (switch == "1") return true
        rest()
        show(if (d.urgent) "attention" else "info", "${d.text}; the restart waits, because Android's Bluetooth switch " + if (switch == "2") "is under airplane mode" else "could not be read as on")
        return false
    }

    /** The stop was not sent after all: forget this try. */
    private fun undo(wall: Long) { takeBack(wall); notQuietNow() }

    private fun takeBack(wall: Long) {
        // In this order: if this helper ends in between, the next one still finds the mark and finishes the job.
        // When a file cannot be written now, every tick tries again.
        val gone = write(PLANNED_FILE, planned().filter { it != wall }.joinToString("\n") + "\n")
        undoLeft = if (gone) 0L else wall
        if (gone) clearPending()
    }

    /** It was quiet long enough, but the restart could not be done: let this device sleep and try again later. */
    private fun rest() { notQuietNow(); restUntil = SystemClock.elapsedRealtime() + REST_MS }

    /**
     * An ordinary partial wake lock that Android ends by itself after [ms]. Without it this device could sleep through the
     * quiet time, or fall asleep before Android has started Bluetooth again, and Bluetooth would stay off until the next
     * wake-up. The screen, the power button and the keys work as always.
     */
    private fun stayAwake(ms: Long) {
        val before = awake
        try {
            val power = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "budsfix:bluetooth-restart")
            lock.setReferenceCounted(false)
            lock.acquire(ms)
            awake = lock
            // Only now, so this device cannot fall asleep in between.
            try { before?.release() } catch (_: Throwable) {}
            awakeFailed = false
        } catch (e: Throwable) { if (!awakeFailed) log("handle guard: could not keep this device awake meanwhile: $e"); awakeFailed = true }
    }
    private var awakeFailed = false

    private fun maySleep() {
        try { awake?.release() } catch (_: Throwable) {}
        awake = null
    }

    /** After a helper restart in the middle of it: go on until Bluetooth is confirmed back. */
    private fun resumePending() {
        val s = try { PENDING_FILE.readText().trim().split('|') } catch (_: Throwable) { return }
        val wall = s.getOrNull(0)?.toLongOrNull()
        val age = s.getOrNull(1)?.toLongOrNull()?.let { SystemClock.elapsedRealtime() - it }
        if (wall == null || age == null || age < 0 || s.size != 5) { clearPending(); return }
        if (s[4] != "sent") { undo(wall); return }
        if (s[2] != bootId()) { clearPending(); return } // this device was restarted since: Bluetooth is new anyway
        idAtStart = bt()?.id ?: ""
        restarting = true
        if (age < AWAKE_MS) stayAwake(AWAKE_MS)
        verify(s[3], wall, (age / VERIFY_STEP_MS).coerceIn(1L, VERIFY_STEPS.toLong()).toInt(), true)
    }

    /** Looks again and again until [checkBack] has its answer. Whatever goes wrong in one look, the next one follows. */
    private fun verify(old: String, wall: Long, step: Int, fresh: Boolean) {
        post(if (step < VERIFY_STEPS) VERIFY_STEP_MS else SLOW_STEP_MS.takeIf { !fresh } ?: VERIFY_STEP_MS) {
            val over = try { checkBack(old, wall, step, fresh) } catch (e: Throwable) { log("handle guard: a look for Bluetooth failed: $e"); false }
            if (!over) verify(old, wall, step + 1, false)
        }
    }

    /** One look whether Bluetooth is back; true when there is nothing left to do. [fresh]: this helper has just started. */
    private fun checkBack(old: String, wall: Long, step: Int, fresh: Boolean): Boolean {
        val on = g { adapter.state } == BluetoothAdapter.STATE_ON
        val now = bt()
        val late = step >= VERIFY_STEPS
        if (on && (if (now == null) late else now.id != old)) {
            log("handle guard: Bluetooth is on again in a new process, ${((System.currentTimeMillis() - wall).coerceAtLeast(0L) + 999) / 1000} s after the stop at most")
            show("ok", "restarted Bluetooth at ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(wall))}, so its leftover handles are gone")
            over()
            // A fresh helper registers its listeners with the new process, as after every other Bluetooth stop. One that
            // did not start beside the old process and found Bluetooth back at its very first look has them already.
            if (!fresh || idAtStart == old) { restarting = true; endHelper() }
            return true
        }
        if (on && now != null && step >= SAME_PROCESS_STEPS) {
            log("handle guard: the Bluetooth app was not ended; nothing changed, the next try comes in ${MIN_GAP_MS / 3_600_000} hours at the earliest")
            show("attention", "Bluetooth needs a restart to free its leftover handles, but it was not ended")
            over()
            return true
        }
        if (on || step < FIRST_ENABLE_STEP) return false
        val ask = if (late) (step - VERIFY_STEPS) % ENABLE_EVERY_SLOW_STEPS == 0 else (step - FIRST_ENABLE_STEP) % ENABLE_EVERY_STEPS == 0
        if (late || ask) when (setting()) {
            // That is the owner's choice, made after the stop: it was on before.
            "0", "2" -> { log("handle guard: Bluetooth was switched off meanwhile (by hand or by airplane mode); left off"); show("info", "Bluetooth was switched off after a planned restart and is left off"); over(); return true }
            "1" -> if (ask) {
                val r = run(listOf("/system/bin/cmd", "bluetooth_manager", "enable"), 4_096, 10_000L)
                log("handle guard: Bluetooth is not back yet; asked Android to switch it on (${r.first.trim().replace('\n', ' ').take(120)}, ${r.second})")
            }
        }
        if (late) show("attention", "Bluetooth did not come back after a planned restart. This helper goes on asking Android for it every 10 minutes. Please switch it on in Settings, or restart this device")
        return false
    }

    private fun over() {
        clearPending()
        restarting = false
        notDue()
    }

    /** Android's saved Bluetooth switch: "1" on, "0" off by a person or an app, "2" under airplane mode, "" when it could not be read. */
    private fun setting(): String {
        val r = run(listOf("/system/bin/settings", "get", "global", "bluetooth_on"), 256, 5_000L)
        return if (r.second == "done") r.first.trim() else ""
    }

    private fun planned(): List<Long> = try { PLANNED_FILE.readLines().mapNotNull { it.trim().toLongOrNull() } } catch (_: Throwable) { emptyList() }

    /**
     * For the crash recorder: which entries of Android's crash list ([walls], oldest first, null when unreadable) are
     * planned restarts, because Android lists those too. Each one accounts for one entry, so a real crash right after a
     * planned restart is still recorded.
     */
    fun plannedAmong(walls: List<Long?>): Set<Int> {
        val own = HashSet<Int>()
        for (t in planned().sorted()) walls.indices.firstOrNull { i -> i !in own && walls[i]?.let { it - t in -1_000L..PLANNED_TOLERANCE_MS } == true }?.let { own += it }
        return own
    }

    private fun bootId(): String = try { File("/proc/sys/kernel/random/boot_id").readText().trim() } catch (_: Throwable) { "" }

    private fun limitOf(pid: String): Int = try {
        File("/proc/$pid/limits").readLines().firstOrNull { it.startsWith("Max open files") }
            ?.removePrefix("Max open files")?.trim()?.substringBefore(' ')?.toIntOrNull()?.takeIf { it >= 1_024 }
    } catch (_: Throwable) { null } ?: DEFAULT_LIMIT

    private fun statusNumber(pid: String, key: String): Int? = try {
        File("/proc/$pid/status").readLines().firstOrNull { it.startsWith(key) }?.removePrefix(key)?.trim()?.toIntOrNull()
    } catch (_: Throwable) { null }

    /** Takes the mark of an unfinished restart away. When that cannot be written now, every tick tries again. */
    private fun clearPending() { markLeft = !write(PENDING_FILE, "\n") }
    private var markLeft = false
    private var undoLeft = 0L

    /** Through a new file and a rename, so a kill in between never leaves half a file. True when it was written. */
    private fun write(f: File, text: String): Boolean = try {
        val tmp = File(f.path + ".new")
        tmp.writeText(text)
        tmp.renameTo(f)
    } catch (_: Throwable) { false }
}
