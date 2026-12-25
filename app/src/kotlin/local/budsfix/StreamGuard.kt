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
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
 *  - link check: while audio flows to an LE Audio device, one small GATT read every 250 ms. When a read has gone
 *    unanswered for 1 s the clock is stopped; Android only declares a silent link lost after 5 s.
 *  - disconnects this device starts (Settings, apps, this helper): the Bluetooth log line "disconnect_acl:
 *    Disconnecting peer" comes about 25 ms before the link drops.
 *  - lid closed: the laptop goes to sleep, and Bluetooth then closes its links.
 *  - last net: the moment a link to the active device ends (reopened after every Bluetooth restart).
 * The stream is resumed as soon as the earbuds answer again or have stopped being the active device, and always
 * within 8 s; after a lid close, when the lid opens, or after 30 s if the device stayed awake. A resume that
 * fails is retried. The guard never connects or disconnects anything: its link check uses only an opportunistic
 * GATT client, which shares a link that already exists; on an Android version without one, the link check stays
 * off. File no-stream-guard switches it off.
 */
object StreamGuard {
    private const val DIR = "/data/local/tmp/budsfix"
    private val OFF_FILE = File("$DIR/no-stream-guard")
    /** "1" while the guard holds the stream suspended, so a restarted helper resumes it first. Tests use their own. */
    private val MAIN_MARK = File("$DIR/stream-guard-suspended")
    private val TEST_MARK = File("$DIR/test-stream-guard-suspended")
    /** A test run writes its process id here; the running helper's guard stands aside while that process runs. */
    private val TEST_PID = File("$DIR/test-stream-guard-pid")
    private var markFile = MAIN_MARK

    private const val LE_AUDIO = 22
    private const val TICK_FLOWING_MS = 250L
    private const val TICK_ACTIVE_MS = 500L
    private const val TICK_IDLE_MS = 2_000L
    private const val WAKE_MIN_GAP_MS = 200L
    /** A read unanswered this long means the link is dying (the earbuds answered within 24 to 110 ms in tests). */
    private const val SILENCE_MS = 1_000L
    private const val ANSWER_FRESH_MS = 300L
    private const val CONNECT_WAIT_MS = 1_500L
    private const val WATCH_RETRY_MS = 30_000L
    /** Reads Android refuses in a row (about 10 s) before the link check reports that it cannot watch. */
    private const val REFUSALS_LIMIT = 40
    /** Keep checking this long after music stops: the output only goes to standby 3 s after the last sound. */
    private const val FLOW_GRACE_MS = 5_000L
    private const val RESUME_AFTER_GONE_MS = 300L
    private const val MAX_SUSPEND_MS = 8_000L
    private const val NO_DROP_MAX_MS = 3_000L
    /** With the lid closed the laptop sleeps; if it is still awake after this long, resume. */
    private const val LID_AWAKE_MAX_MS = 30_000L
    private const val RESUME_RETRY_MS = 2_000L
    private const val CALL_LIMIT_MS = 10_000L
    private const val TICK_LIMIT_MS = 15_000L
    /** A read unanswered this long while the link stays up is given up, and the check pauses for a minute. */
    private const val READ_GIVE_UP_MS = 5_000L
    private const val CHECK_PAUSE_MS = 60_000L
    /** After a lost audio channel, wait at least this long before an answer may count as "the link is alive". */
    private const val ISO_MIN_HOLD_MS = 1_000L

    private val BATTERY_LEVEL = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
    private val DEVICE_NAME = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")

    private lateinit var ctx: Context
    private lateinit var adapter: BluetoothAdapter
    private lateinit var log: (String) -> Unit
    private lateinit var health: (String, String, String) -> Unit
    private lateinit var h: Handler
    @Volatile private var started = false

    private class Watch(val device: BluetoothDevice, val openedAt: Long) {
        @Volatile var gatt: BluetoothGatt? = null
        @Volatile var ch: BluetoothGattCharacteristic? = null
        @Volatile var connected = false
        @Volatile var gone = false
        @Volatile var lastAnswer = 0L
        @Volatile var sentAt = 0L
        @Volatile var outstanding = false
        @Volatile var refusals = 0
        @Volatile var refusedSince = 0L
        @Volatile var noReadable = false
        /** When the read that got the last real answer was sent (elapsedRealtime). */
        @Volatile var answeredSentAt = 0L
        /** When the link check joined the link (elapsedRealtime), to notice a service discovery that never ends. */
        @Volatile var connectedAt = 0L
    }

    private val lock = Any()
    private val watches = HashMap<String, Watch>()
    private val retryAfter = HashMap<String, Long>()
    /** Guards every change of the suspension. A ReentrantLock so the exit path can wait for it with a time limit. */
    private val suspendLock = ReentrantLock()
    /** Set when the helper is about to exit: no new suspension may start after the exit's resume. */
    @Volatile private var exiting = false

    @Volatile private var activeAddrs: Set<String> = emptySet()
    @Volatile private var activeNames: Map<String, String> = emptyMap()
    @Volatile private var activeQueryFails = 0
    /** Wall time of the first failure in the current run, so a warning names when the trouble began. */
    @Volatile private var activeQueryFailSince = 0L
    @Volatile private var goneSince = 0L
    @Volatile private var flowing = false
    @Volatile private var mode = AudioManager.MODE_NORMAL
    @Volatile private var lastFlowAt = 0L
    @Volatile private var lidClosed = false
    @Volatile private var suspendedAt = 0L
    @Volatile private var suspendedUptime = 0L
    @Volatile private var suspendKind = ""
    @Volatile private var resumeRetryAt = 0L
    @Volatile private var callStartedAt = 0L
    @Volatile private var tickStartedAt = 0L
    @Volatile private var lastTickAt = 0L
    @Volatile private var stops = 0
    private val answers = java.util.concurrent.atomic.AtomicLong()
    private val watchesOpened = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var pausedUntil = 0L
    @Volatile private var refusedNow = false
    @Volatile private var lidWatchOk = false
    @Volatile private var serverOk = false
    @Volatile private var logWatchOk = false
    @Volatile private var tickUptime = 0L
    @Volatile private var resumeFailedSince = ""
    @Volatile private var resumeFailures = 0
    @Volatile private var suspendFailures = 0
    @Volatile private var suspendFailedSince = ""
    /** A stream left suspended by an earlier helper that could not be resumed at start; retried in the background. */
    @Volatile private var leftoverPending = false
    @Volatile private var guardResumes = 0
    @Volatile private var testRun = false
    @Volatile private var lastTestMarkCheck = 0L
    @Volatile private var lastServerCheck = 0L
    @Volatile private var serverRetryAt = 0L
    @Volatile private var btSeenId: String? = null
    private var btId: (() -> String?)? = null
    /** The log watch waits (at most 10 s) until the helper's other parts have attached to it, so no line is missed. */
    private val consumers = java.util.concurrent.CountDownLatch(1)
    /** Wall-clock time of the last log line read, saved so a restarted helper replays the lines it missed. */
    private var logSeenFile: File? = File("$DIR/log-watch-last")
    @Volatile private var server: BluetoothGattServer? = null
    @Volatile private var serverOpening = false
    /** Raised whenever the server is closed, so an opening still running for an older Bluetooth process is dropped. */
    @Volatile private var serverGen = 0
    /** null while not known yet; false where Bluetooth has no LE Audio (the Lenovo Tab P12): nothing to guard there. */
    @Volatile private var leSupported: Boolean? = null
    @Volatile private var lastLeSupportCheck = 0L
    @Volatile private var callNoted = false
    @Volatile private var testMarkFailures = 0
    /** Registration failures of the link check per device address (a client Android could not register). */
    private val joinFailures = HashMap<String, Int>()
    /** Addresses whose join warning stands, so it can be withdrawn when they are no longer active. */
    private val joinWarned = HashSet<String>()
    /** Other link check failures per address (client not created, service discovery failed or never finished). */
    private val watchFailures = HashMap<String, Int>()
    private val serverLock = Any()
    private val switchLock = Any()
    @Volatile private var lastAdapterOn = true
    @Volatile private var checkFailures = 0
    private var tickFailRun = 0
    private const val TICK_FAIL_WARN = 20
    @Volatile private var markFailed = false
    /** Ends of "silent" suspensions at the 8 s limit while the earbuds stayed active (elapsedRealtime). */
    private val silentLimitEnds = ArrayDeque<Long>()
    @Volatile private var silentWarnedAt = 0L
    /** uptime of the last log line read, and the reader process, so a reader that stops delivering is restarted. */
    @Volatile private var lastLineUptime = 0L
    /** Log time of the last line the reader finished handling, and whether it is handling a line right now. */
    @Volatile private var lastLineWall = 0L
    @Volatile private var inLine = false
    @Volatile private var logProc: Process? = null
    @Volatile private var stallNoted = false
    /** True while a test-stream-guard run is running next to this (live) helper: this guard then stands aside. */
    @Volatile private var standAside = false
    /** The newest read time of the last silence the guard acted on (or tried to), so each silence is tried once. */
    private var silentTriedFor = 0L
    @Volatile private var lastTestPidCheck = 0L
    private val tickTask = Runnable { tick() }

    /**
     * Other parts of the helper (the reconnect assist) see every log line here, after the guard: the line, its
     * wall-clock time (0 for lines read live once the reader has caught up), and whether it is a replayed line from
     * before this log reader started (after a helper start or a reader restart).
     */
    /** Each log line goes to these after the guard (the reconnect assist, the Classic link fix); on the log thread. */
    val lineHooks = java.util.concurrent.CopyOnWriteArrayList<(String, Long, Boolean) -> Unit>()
    /** Called once the helper's other parts have attached to the log watch. */
    fun consumersReady() = consumers.countDown()

    /**
     * True when a log line names the device whose address ends in [suffix] ("28:21"), written in full or masked as
     * Android writes it ("XX:XX:XX:XX:28:21"). A bare suffix is not enough: a clock time such as 14:28:21 contains it.
     */
    fun namesAddress(line: String, suffix: String): Boolean {
        if (!line.contains(suffix, ignoreCase = true)) return false
        val r = addrPatterns.getOrPut(suffix.lowercase()) {
            Regex("(?i)[0-9a-fx]{2}:[0-9a-fx]{2}:[0-9a-fx]{2}:[0-9a-fx]{2}:" + Regex.escape(suffix) + "(?![0-9a-f])")
        }
        return r.containsMatchIn(line)
    }
    private val addrPatterns = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    /** True when the guard runs, including its log watch (the reconnect assist depends on it). */
    fun isRunning(): Boolean = started
    /** True while the log watch is reading (the reconnect assist cannot see manual disconnects otherwise). */
    fun logWatchHealthy(): Boolean = started && logWatchOk
    fun isLidClosed(): Boolean = lidClosed
    /** True while a test-stream-guard run is running next to this helper (the guard and the reconnect assist wait). */
    fun testRunning(): Boolean = standAside
    /** Whether Bluetooth has LE Audio here: null while unknown (for example while Bluetooth is off). */
    fun leAudioSupported(): Boolean? = leSupported
    /**
     * True when the log reader has handled every line up to [wall] (a wall-clock time): a later line was handled, or
     * the reader waits for new lines (it handles no line and delivered none for half a second), so nothing is queued.
     */
    fun logReadPast(wall: Long): Boolean = started && logWatchOk &&
        (lastLineWall >= wall || (!inLine && lastLineUptime != 0L && SystemClock.uptimeMillis() - lastLineUptime >= 500L))

    /**
     * Resumes a stream that a previous helper or a killed test run left suspended. Runs first thing when the helper
     * starts and needs nothing but Android's audio service. One successful resume restarts the stream for every mark,
     * because the switch is a single setting. Each attempt gets at most 3 s, 4 attempts (at most 18 s). If all fail
     * and keepTrying is set (the running helper), a background thread keeps trying, 2 s growing to 60 s apart, until
     * it works, also when the guard is switched off. testMarkToo = false leaves a running test's own mark alone.
     */
    fun resumeLeftover(logf: (String) -> Unit, keepTrying: Boolean, testMarkToo: Boolean = true,
                       healthf: ((String, String, String) -> Unit)? = null) {
        // A test run that is still running holds its own suspension: never resume that one from here.
        val takeTest = testMarkToo && !testRunActive()
        val marks = (if (takeTest) listOf(MAIN_MARK, TEST_MARK) else listOf(MAIN_MARK))
            .filter { (try { it.readText().trim() } catch (_: Throwable) { "" }) == "1" }
        if (marks.isEmpty()) return
        val names = marks.joinToString(" and ") { it.name }
        for (attempt in 1..4) {
            val r = boundedSwitch(false, 3_000L)
            if (r == 0) {
                for (f in marks) try { f.writeText("0\n") } catch (_: Throwable) {}
                logf("stream guard: resumed the stream that $names showed as left suspended")
                return
            }
            logf("stream guard: resuming the stream left suspended ($names) failed (answer $r); attempt $attempt of 4")
            if (attempt < 4) SystemClock.sleep(2_000)
        }
        if (!keepTrying) { logf("stream guard: could not resume the stream left suspended ($names); the next helper start tries again"); return }
        leftoverPending = true
        val resumesBefore = guardResumes
        logf("stream guard: could not resume the stream left suspended ($names); trying again in the background until it works")
        healthf?.invoke("stream-guard-switch", "attention", "the earbuds' stream was left suspended by an earlier run and could not be resumed yet; the helper keeps trying")
        Thread({
            var n = 0
            while (true) {
                SystemClock.sleep(minOf(60_000L, 2_000L shl minOf(n, 5)))
                n++
                val done = suspendLock.withLock {
                    when {
                        // The guard holds its own suspension now: its resume restarts the stream too. Wait for it.
                        suspendedAt != 0L -> null
                        // The guard suspended and resumed since: the stream runs, and only the marks are left.
                        guardResumes != resumesBefore -> "the guard's own resume restarted it"
                        else -> {
                            val r = boundedSwitch(false, 3_000L)
                            if (r == 0) "resumed at background attempt $n" else {
                                if (n == 1 || n % 10 == 0) logf("stream guard: resuming the stream left suspended ($names) still fails (answer $r, background attempt $n)")
                                null
                            }
                        }
                    }?.also {
                        for (f in marks) try { f.writeText("0\n") } catch (_: Throwable) {}
                        leftoverPending = false
                    }
                }
                if (done != null) {
                    logf("stream guard: the stream left suspended ($names) runs again ($done)")
                    healthf?.invoke("stream-guard-switch", "ok", "the stream an earlier run had left suspended runs again")
                    return@Thread
                }
            }
        }, "budsfix-streamguard-leftover").apply { isDaemon = true; start() }
    }

    /** True while a test-stream-guard run is running (its command line, read from /proc). */
    private fun testRunActive(): Boolean = try {
        val me = android.os.Process.myPid().toString()
        (File("/proc").list() ?: emptyArray()).any { p ->
            p != me && p.isNotEmpty() && p.all { it.isDigit() } && isTestRun(p)
        }
    } catch (_: Throwable) { false }

    /** True when process [pid] is a test-stream-guard run of this helper (not, say, a command that names the file). */
    private fun isTestRun(pid: String): Boolean = try {
        val args = File("/proc/$pid/cmdline").readText().split('\u0000')
        args.any { it == "local.budsfix.Helper" } && args.any { it == "test-stream-guard" }
    } catch (_: Throwable) { false }

    /**
     * Before the helper exits for another reason (a stalled Bluetooth call, Bluetooth switched off): one resume of at
     * most 3 s if the guard holds the stream suspended. The mark is cleared only when that worked and no switch call
     * is still running; otherwise the next helper resumes from the mark.
     */
    fun releaseForExit() {
        exiting = true
        // Wait up to 2 s for a suspension that is being switched right now; inside the lock no new one can start.
        val locked = try { suspendLock.tryLock(2, TimeUnit.SECONDS) } catch (_: Throwable) { false }
        try {
            if (suspendedAt == 0L && !readMark()) return
            val r = boundedSwitch(false, 3_000L)
            // The mark is cleared only when the resume worked and nothing else can still switch afterwards.
            if (r == 0 && locked && callStartedAt == 0L) writeMark(false)
            try {
                log(if (r == 0) "stream guard: the helper is exiting; resumed the stream first"
                    else "stream guard: the helper is exiting; resuming the stream failed (answer $r), so the next helper resumes it from the mark")
            } catch (_: Throwable) {}
        } finally { if (locked) suspendLock.unlock() }
    }

    /** The audio switch on its own thread with a time limit, so a hung audio service cannot hang the caller. */
    @Volatile private var switchThread: Thread? = null
    private fun boundedSwitch(suspend: Boolean, limitMs: Long): Any? {
        var r: Any? = "no answer within ${limitMs} ms"
        val t = synchronized(switchLock) {
            // A switch call that never returned still holds its thread: do not start a second one next to it.
            if (switchThread?.isAlive == true) return "the previous switch call has not returned yet"
            Thread({ r = try { Class.forName("android.media.AudioSystem").getMethod("setParameters", String::class.java)
                .invoke(null, "LeAudioSuspended=" + (if (suspend) "true" else "false")) } catch (e: Throwable) { "failed: ${e.cause ?: e}" } },
                "budsfix-streamguard-switch").apply { isDaemon = true; start() }.also { switchThread = it }
        }
        t.join(limitMs)
        return r
    }

    fun start(c: Context, a: BluetoothAdapter, logf: (String) -> Unit, healthf: (String, String, String) -> Unit,
              testMark: Boolean = false, btIdentity: (() -> String?)? = null) {
        ctx = c; adapter = a; log = logf; health = healthf; btId = btIdentity
        if (testMark) {
            // A test run: its own mark, no saved log position (the running helper's replay must stay intact). It
            // records its process id, so the running helper's guard stands aside instead of being stopped: the rest
            // of the running helper (the Classic link fix against flanging included) keeps working during the test.
            testRun = true; markFile = TEST_MARK; logSeenFile = null
            try { TEST_PID.writeText("${android.os.Process.myPid()}\n") } catch (_: Throwable) {}
        }
        // The helper already ran resumeLeftover() first thing. A test run resumes its own mark here.
        if (testMark && readMark() && (try { MAIN_MARK.readText().trim() } catch (_: Throwable) { "" }) != "1")
            setSuspended(false, "the previous test run stopped while the stream was suspended", "")
        if (OFF_FILE.exists()) {
            health("stream-guard", "info", "the stream guard is switched off (file no-stream-guard)")
            return
        }
        started = true
        val t = HandlerThread("budsfix-streamguard").apply { start() }
        h = Handler(t.looper)
        startWatchdog()
        h.post {
            // Watched like a check: if one of these calls hangs, the watchdog ends the helper.
            tickStartedAt = SystemClock.uptimeMillis()
            try {
                btSeenId = try { btId?.invoke() } catch (_: Throwable) { null }
                // Each step on its own: one that fails must not skip the others, and it is reported, not only logged.
                val failed = ArrayList<String>()
                fun step(name: String, f: () -> Unit) {
                    try { f() } catch (e: Throwable) { failed += name; log("stream guard: the start step \"$name\" failed: $e") }
                }
                step("LE Audio check") { checkLeSupport(SystemClock.elapsedRealtime(), force = true) }
                step("instant reaction") { openServerAsync() }
                step("log watch") { startLogWatch() }
                step("lid watch") { startLidWatch() }
                step("playback wake") { registerPlaybackWake() }
                step("module check") { checkModule() }
                if (!linkCheckAvailable()) {
                    log("stream guard: this Android version lacks the opportunistic GATT connect or the LE connection check, so the link check stays off (it never opens a link of its own)")
                    health("stream-guard-check", "info", "the link check is off on this Android version, because it lacks the opportunistic GATT connect or the LE connection check; the other early warnings still work")
                }
                if (failed.isNotEmpty()) health("stream-guard-start", "attention", "the stream guard could not start: ${failed.joinToString(", ")}; the helper's log has the details")
                step("report") { report() }
            } catch (e: Throwable) {
                log("stream guard: a start step failed: $e")
            } finally { tickStartedAt = 0L }
            h.post(tickTask)
        }
    }

    /** Ends a test run: resumes the stream if the guard holds it suspended. */
    fun stopForTest() {
        log("stream guard test: the link check joined the earbuds' link ${watchesOpened.get()} times and got ${answers.get()} answers")
        for (attempt in 1..3) {
            if (suspendedAt == 0L && !readMark()) break
            setSuspended(false, "the test run ends", "")
            if (!readMark()) break
            SystemClock.sleep(1_000)
        }
        try { TEST_PID.writeText("\n") } catch (_: Throwable) {}
    }

    /** The Bluetooth module this guard was written and tested for. A newer one may contain Google's fix. */
    private const val TESTED_MODULE = 371899999L

    private fun checkModule() {
        val v = try {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo("com.google.android.bt", 0x40000000 /* MATCH_APEX */).longVersionCode
        } catch (_: Throwable) { -1L }
        moduleVersion = v
        when {
            v == TESTED_MODULE -> health("stream-guard-module", "ok", "Bluetooth module $v, the version with the deadlock this guard prevents")
            v > 0 -> health("stream-guard-module", "info", "the Bluetooth module is now $v (the guard was tested on $TESTED_MODULE); the guard stays on. If this version contains Google's fix, the guard is no longer needed, but it still pauses the earbuds' audio briefly when a link is about to end")
            else -> health("stream-guard-module", "info", "could not read the Bluetooth module version")
        }
    }

    private fun report() {
        if (leSupported == false) {
            health("stream-guard", "info", "LE Audio is not in use on this device, so the stream guard has nothing to guard (it checks again after every Bluetooth restart)")
            return
        }
        val parts = mutableListOf<String>()
        if (linkCheckAvailable()) parts += "link check while audio plays"
        if (logWatchOk) parts += "disconnects this device starts"
        if (lidWatchOk) parts += "lid"
        if (serverOk) parts += "instant reaction"
        // No counts in this text: it would rewrite the health file at every suspension.
        health("stream-guard", "ok", "guarding the LE Audio stream against Android's Bluetooth deadlock" +
            if (parts.isEmpty()) " (no early warning is available yet)" else " (${parts.joinToString(", ")})")
    }

    // ---- the audio switch -------------------------------------------------------------------------

    private val setParams by lazy { Class.forName("android.media.AudioSystem").getMethod("setParameters", String::class.java) }

    private fun audioSwitch(suspend: Boolean): Any? {
        callStartedAt = SystemClock.uptimeMillis()
        return try { setParams.invoke(null, "LeAudioSuspended=" + (if (suspend) "true" else "false")) }
        catch (e: Throwable) { "failed: ${e.cause ?: e}" }
        finally { callStartedAt = 0L }
    }

    /**
     * Stops (on = true) or restarts the earbuds' audio stream. Logs why. Safe to call from any thread. A resume with
     * [expect] set only happens while the suspension is still of that kind (it is decided inside the lock).
     */
    private fun setSuspended(on: Boolean, why: String, kind: String, expect: String? = null) {
        suspendLock.withLock {
            if (on) {
                if (exiting) return
                if (suspendedAt != 0L) {
                    // Already suspended for another reason: after a lid close the lid rules decide when to resume.
                    if (kind == "lid" && suspendKind != "lid") { suspendKind = "lid"; suspendedUptime = SystemClock.uptimeMillis(); resumeRetryAt = 0L }
                    return
                }
                // A test run is running next to this helper: it guards the stream itself.
                if (standAside) return
                if (mode != AudioManager.MODE_NORMAL) {
                    // During a call the guard leaves the stream alone (logged once per call). In a Classic (HFP) call
                    // Android suspends LE Audio itself; an LE Audio call is not guarded.
                    if (!callNoted) { callNoted = true; log("stream guard: $why, but a call is active (audio mode $mode), so the stream is left alone") }
                    return
                }
                // The mark goes first: if the switch hangs and the watchdog ends the helper, the next one resumes.
                val markOk = writeMark(true)
                val t0 = SystemClock.elapsedRealtimeNanos()
                val r = audioSwitch(true)
                val us = (SystemClock.elapsedRealtimeNanos() - t0) / 1000
                // Reported after the switch, so a slow log or health write never delays the stop.
                if (!markOk) {
                    if (!markFailed) { markFailed = true; log("stream guard: could not write the suspension mark ${markFile.name}"); health("stream-guard-mark", "attention", "the stream guard could not write its suspension mark ${markFile.name} (is storage full?); if the helper ended during a suspension, the next one would not know to resume") }
                } else if (markFailed) { markFailed = false; health("stream-guard-mark", "ok", "the stream guard writes its suspension mark again") }
                if (r != 0) {
                    // Nothing was suspended: do not hold a suspension that does not exist. The mark stays only for a
                    // leftover suspension that is still being resumed in the background.
                    if (!leftoverPending) writeMark(false)
                    suspendFailures++
                    if (suspendFailedSince.isEmpty()) suspendFailedSince = clock()
                    // Logged on the first failure and then every tenth, so a switch that always fails cannot flood the log.
                    if (suspendFailures == 1 || suspendFailures % 10 == 0)
                        log("stream guard: $why; tried to stop the earbuds' audio clock, but the switch answered $r (in $us us, failure $suspendFailures)")
                    if (suspendFailures == 1)
                        health("stream-guard-switch", "attention", "the audio switch the stream guard uses has answered $r instead of 0 since $suspendFailedSince; after an Android update it may no longer stop the earbuds' audio clock")
                    return
                }
                suspendedAt = SystemClock.elapsedRealtime(); suspendedUptime = SystemClock.uptimeMillis()
                suspendKind = kind; resumeRetryAt = 0L
                stops++
                log("stream guard: $why; stopped the earbuds' audio clock first (in $us us)")
                if (suspendFailures > 0 || resumeFailures == 0) health("stream-guard-switch", "ok", "the audio switch worked the last time it was used")
                suspendFailures = 0; suspendFailedSince = ""
                if (started) h.post(::report)
            } else {
                if (expect != null && suspendKind != expect) return
                val r = audioSwitch(false)
                val held = if (suspendedAt != 0L) " after ${SystemClock.elapsedRealtime() - suspendedAt} ms" else ""
                if (r != 0) {
                    // Keep the state and the mark, and try again (2 s, growing to 60 s): the stream must never stay
                    // suspended. Logged on the first failure and then every tenth.
                    resumeFailures++
                    if (resumeFailedSince.isEmpty()) resumeFailedSince = clock()
                    val wait = minOf(60_000L, RESUME_RETRY_MS shl minOf(resumeFailures - 1, 5))
                    resumeRetryAt = SystemClock.elapsedRealtime() + wait
                    if (resumeFailures == 1 || resumeFailures % 10 == 0)
                        log("stream guard: $why, but resuming the stream failed (the switch answered $r, attempt $resumeFailures); trying again in ${wait / 1000} s")
                    if (resumeFailures == 1) health("stream-guard-switch", "attention", "resuming the earbuds' stream has failed since $resumeFailedSince (the switch answered $r); the guard keeps trying")
                    return
                }
                if (resumeFailures > 0) health("stream-guard-switch", "ok", "the audio switch worked again")
                resumeFailures = 0; resumeFailedSince = ""
                guardResumes++
                log("stream guard: $why; resumed the stream$held")
                suspendedAt = 0L; suspendedUptime = 0L; suspendKind = ""; resumeRetryAt = 0L
                writeMark(false)
            }
        }
    }

    private fun clock(at: Long = System.currentTimeMillis()): String = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(at))
    private fun readMark(): Boolean = try { markFile.readText().trim() == "1" } catch (_: Throwable) { false }
    private fun writeMark(on: Boolean): Boolean = try { markFile.writeText(if (on) "1\n" else "0\n"); true } catch (_: Throwable) { false }

    /**
     * If the audio switch or a whole check hangs, try once to resume the stream from this thread, then end the helper
     * so the supervisor starts a fresh one (which resumes again from the mark).
     */
    private fun startWatchdog() {
        Thread({
            while (true) {
                SystemClock.sleep(1_000)
                val now = SystemClock.uptimeMillis()
                val c = callStartedAt
                val t = tickStartedAt
                val last = tickUptime
                val why = when {
                    c != 0L && now - c > CALL_LIMIT_MS -> "the audio switch has not returned for ${CALL_LIMIT_MS / 1000} s"
                    t != 0L && now - t > TICK_LIMIT_MS -> "a check has not finished for ${TICK_LIMIT_MS / 1000} s"
                    // uptime does not count deep sleep, so a sleeping laptop is not mistaken for a stopped loop
                    last != 0L && t == 0L && now - last > 30_000L -> "the checks have stopped running for 30 s"
                    else -> null
                } ?: continue
                log("stream guard: $why; exiting so a fresh helper starts and resumes the stream")
                // One bounded attempt from here; the mark stays as it is, so the next helper resumes again. A resume
                // when neither the guard nor Android holds a suspension changes nothing; Android's own suspension (a
                // Classic call, or after Bluetooth stopped) is ended too.
                if (suspendedAt != 0L || readMark()) boundedSwitch(false, 3_000L)
                Runtime.getRuntime().halt(5)
            }
        }, "budsfix-streamguard-watchdog").apply { isDaemon = true }.start()
    }

    // ---- state of the active LE Audio device ------------------------------------------------------

    /**
     * The active LE Audio devices, or null only when the call itself could not be made (reflection failed). Android
     * answers an empty list both when nothing is active and when its Bluetooth service is missing or a binder call
     * failed, so an empty list is read as "nothing active".
     */
    private fun activeLe(): List<BluetoothDevice>? = try {
        (BluetoothAdapter::class.java.getMethod("getActiveDevices", Int::class.javaPrimitiveType)
            .invoke(adapter, LE_AUDIO) as List<*>).filterIsInstance<BluetoothDevice>()
    } catch (_: Throwable) { null }

    private val isConnectedOn: java.lang.reflect.Method? by lazy {
        try { BluetoothDevice::class.java.getMethod("isConnected", Int::class.javaPrimitiveType) } catch (_: Throwable) { null }
    }
    private fun leConnected(d: BluetoothDevice): Boolean = try { isConnectedOn?.invoke(d, 2 /* LE */) as Boolean? ?: false } catch (_: Throwable) { false }
    /** The link check needs both the opportunistic GATT connect and the per-transport connection check. */
    private fun linkCheckAvailable(): Boolean = opportunisticConnect != null && isConnectedOn != null

    /**
     * Whether Bluetooth has LE Audio at all (its supported profiles), asked at start, every 2 s while the answer is
     * unknown, and again after every Bluetooth restart. An empty or failed answer (Bluetooth off) stays unknown.
     */
    private fun checkLeSupport(now: Long, force: Boolean) {
        if (!force && leSupported != null) return
        if (!force && now - lastLeSupportCheck < TICK_IDLE_MS) return
        lastLeSupportCheck = now
        val list = try { BluetoothAdapter::class.java.getMethod("getSupportedProfiles").invoke(adapter) as List<*> } catch (_: Throwable) { null }
        val before = leSupported
        leSupported = if (list.isNullOrEmpty()) null else LE_AUDIO in list
        if (leSupported != before && leSupported != null) {
            log(if (leSupported == true) "stream guard: Bluetooth has LE Audio here; guarding it" else "stream guard: Bluetooth has no LE Audio on this device, so the stream guard has nothing to guard")
            if (started) h.post(::report)
        }
    }
    private fun otherStillConnected(addr: String): Boolean = try { leConnected(adapter.getRemoteDevice(addr)) } catch (_: Throwable) { false }

    private fun audioManager(): AudioManager? = try { ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager? } catch (_: Throwable) { null }

    private fun nameOf(addr: String?): String = addr?.let { activeNames[it] } ?: "the earbuds"

    private fun suffixMatch(line: String): String? {
        for (a in activeAddrs) if (namesAddress(line, a.takeLast(5))) return a
        return null
    }

    // ---- the periodic check -----------------------------------------------------------------------

    private fun tick() {
        var next = TICK_IDLE_MS
        tickStartedAt = SystemClock.uptimeMillis()
        tickUptime = tickStartedAt
        lastTickAt = SystemClock.elapsedRealtime()
        try {
            val now = SystemClock.elapsedRealtime()
            val am = audioManager()
            mode = try { am?.mode ?: AudioManager.MODE_NORMAL } catch (_: Throwable) { AudioManager.MODE_NORMAL }
            if (mode == AudioManager.MODE_NORMAL) callNoted = false
            checkLeSupport(now, force = false)
            checkTestRun(now)
            // Without LE Audio there is nothing to ask: Bluetooth would log an error for every question.
            val queried = if (leSupported == false) emptyList() else activeLe()
            if (queried == null) {
                // Android could not be asked: keep the last known state, never resume on it.
                if (++activeQueryFails == 1) activeQueryFailSince = System.currentTimeMillis()
                if (activeQueryFails == 10) health("stream-guard-state", "attention", "the stream guard cannot ask Android for the active LE Audio device (since ${clock(activeQueryFailSince)})")
            } else {
                if (activeQueryFails >= 10) health("stream-guard-state", "ok", "the stream guard can ask Android for the active LE Audio device again")
                activeQueryFails = 0
                activeAddrs = queried.map { it.address }.toSet()
                // Names are asked once per address (a Bluetooth call each), not at every tick.
                val known = activeNames
                activeNames = queried.associate { it.address to (known[it.address] ?: try { it.name } catch (_: Throwable) { null } ?: "the earbuds") }
                goneSince = if (activeAddrs.isEmpty()) (if (goneSince == 0L) now else goneSince) else 0L
            }
            val active = queried ?: emptyList()
            val music = try { am?.isMusicActive ?: false } catch (_: Throwable) { false }
            if (music) lastFlowAt = now
            flowing = activeAddrs.isNotEmpty() && (music || now - lastFlowAt < FLOW_GRACE_MS)
            if (activeAddrs.isNotEmpty()) next = if (flowing) TICK_FLOWING_MS else TICK_ACTIVE_MS
            if (leSupported == false) next = 10_000L
            if (suspendedAt != 0L) next = TICK_FLOWING_MS // resume promptly

            val checking = flowing && !lidClosed && now >= pausedUntil && queried != null && !standAside
            if (checking) for (d in active) ensureWatch(d, now)
            val keep = if (checking) activeAddrs else emptySet()
            val drop = synchronized(lock) { watches.values.filter { it.device.address !in keep || it.gone } }
            for (w in drop) closeWatch(w, retry = false)

            // A watch that joined the link but whose service discovery never finished cannot read: close it and retry.
            val noValue = synchronized(lock) { watches.values.filter { it.connected && it.ch == null && !it.noReadable && !it.gone && it.connectedAt > 0L && now - it.connectedAt > 10_000L } }
            for (w in noValue) {
                val n = synchronized(lock) { (watchFailures[w.device.address] ?: 0).plus(1).also { watchFailures[w.device.address] = it } }
                if (n == 1 || n % 10 == 0) log("stream guard: reading the services of ${nameOf(w.device.address)} did not finish within 10 s (failure $n); the link check tries again in ${WATCH_RETRY_MS / 1000} s")
                closeWatch(w, retry = true)
            }
            val stale = synchronized(lock) { joinWarned.filter { it !in activeAddrs }.also { joinWarned.removeAll(it.toSet()); for (a in it) joinFailures.remove(a) } }
            if (stale.isNotEmpty()) health("stream-guard-join", "info", "the link check's earlier join problem is not current, because those earbuds are no longer active")
            checkLogStall()
            if (silentWarnedAt != 0L && now - silentWarnedAt > 30 * 60_000L && synchronized(silentLimitEnds) { silentLimitEnds.none { now - it < 30 * 60_000L } }) {
                silentWarnedAt = 0L
                health("stream-guard-check", "ok", "the link check has not stopped the stream for unanswered reads for 30 minutes")
            }
            val ready = synchronized(lock) { watches.values.filter { it.connected && it.ch != null && !it.gone } }
            val stuck = ready.filter { it.outstanding && now - it.sentAt > READ_GIVE_UP_MS }
            if (stuck.isNotEmpty() && suspendedAt == 0L && checking) {
                // The link is still up (Android has not declared it lost) but a read went unanswered for 5 s: stop
                // reading for a minute rather than keep stopping the stream on a link that works.
                for (w in stuck) closeWatch(w, retry = true)
                pausedUntil = now + CHECK_PAUSE_MS
                log("stream guard: ${nameOf(stuck.first().device.address)} left a read unanswered for ${READ_GIVE_UP_MS / 1000} s while the link stayed up; pausing the link check for a minute")
            }
            val ws = ready.filter { it !in stuck }
            if (now >= pausedUntil) for (w in ws) sendRead(w, now)
            for (w in ws) if (w.refusals == REFUSALS_LIMIT) {
                w.refusals++ // report once per run of refusals
                refusedNow = true
                log("stream guard: Android refused $REFUSALS_LIMIT reads in a row for ${nameOf(w.device.address)}; the link check cannot watch it right now")
                health("stream-guard-reads", "attention", "Android refuses the link check's reads for ${nameOf(w.device.address)} (since ${clock(w.refusedSince)})")
            }
            if (refusedNow && ws.isNotEmpty() && ws.all { it.refusals == 0 }) {
                refusedNow = false
                health("stream-guard-reads", "ok", "the link check's reads work again")
            } else if (refusedNow && !flowing) {
                refusedNow = false
                health("stream-guard-reads", "ok", "the link check is idle because no audio plays to the earbuds; it warns again if Android refuses its reads")
            }
            checkServer(now)
            checkTestMark()

            if (resumeRetryAt != 0L) {
                // A resume of the guard's own suspension failed: keep trying until it works.
                if (now >= resumeRetryAt) setSuspended(false, "retrying the resume", "", expect = suspendKind)
            } else if (suspendedAt == 0L) {
                // Silence = every watched earbud has a read that went out and got no answer for a second.
                val watched = ws.filter { it.refusals < REFUSALS_LIMIT }
                if (flowing && checking && watched.isNotEmpty() && watched.all { it.outstanding && now - it.sentAt >= SILENCE_MS }) {
                    // One try per silence: if the switch failed, the same unanswered reads do not retry it every tick.
                    val key = watched.maxOf { it.sentAt }
                    if (key != silentTriedFor) {
                        silentTriedFor = key
                        val silent = watched.minOf { now - it.sentAt }
                        setSuspended(true, "${nameOf(watched.first().device.address)} stopped answering for $silent ms (link check)", "silent")
                    }
                }
            } else {
                resumeIfDone(now, ws, queried != null)
            }
            if (tickFailRun >= TICK_FAIL_WARN) health("stream-guard-tick", "ok", "the stream guard's checks run again")
            tickFailRun = 0
        } catch (e: Throwable) {
            // Logged on the first failure and then every hundredth, so a repeating error cannot flood the log.
            checkFailures++
            if (checkFailures == 1 || checkFailures % 100 == 0) log("stream guard: check failed (failure $checkFailures): $e")
            // Twenty failed checks in a row (5 to 40 s) mean the guard is not working: say so instead of failing quietly.
            if (++tickFailRun == TICK_FAIL_WARN) health("stream-guard-tick", "attention", "the stream guard's checks keep failing ($e); it may not protect the earbuds' link right now")
        } finally {
            tickStartedAt = 0L
        }
        h.removeCallbacks(tickTask)
        h.postDelayed(tickTask, next)
    }

    private fun resumeIfDone(now: Long, ws: List<Watch>, known: Boolean) {
        val held = now - suspendedAt
        val gone = known && activeAddrs.isEmpty() && goneSince != 0L && now - goneSince >= RESUME_AFTER_GONE_MS
        val k = suspendKind
        when (k) {
            "lid" -> when {
                !lidClosed -> setSuspended(false, "the lid is open again", "", expect = k)
                gone -> setSuspended(false, "the earbuds are no longer the active device (the lid is closed)", "", expect = k)
                SystemClock.uptimeMillis() - suspendedUptime > LID_AWAKE_MAX_MS ->
                    setSuspended(false, "the lid is closed but this device stayed awake", "", expect = k)
            }
            else -> when {
                k == "silent" && ws.any { now - it.lastAnswer < ANSWER_FRESH_MS } ->
                    setSuspended(false, "the earbuds answer again", "", expect = k)
                // One audio channel closed but the earbuds still answer reads sent after the suspension (for example
                // one earbud went into the case): the link is alive, so do not keep the other earbud silent.
                k == "iso" && held >= ISO_MIN_HOLD_MS && ws.any { it.answeredSentAt > suspendedAt } ->
                    setSuspended(false, "the earbuds still answer reads sent after the audio channel closed, so the link is alive", "", expect = k)
                gone -> setSuspended(false, "the earbuds are no longer the active device, so Android's teardown is over", "", expect = k)
                k != "silent" && known && activeAddrs.isNotEmpty() && held > NO_DROP_MAX_MS ->
                    setSuspended(false, if (k == "local") "the link did not end" else "the earbuds are still the active device ${NO_DROP_MAX_MS / 1000} s later", "", expect = k)
                held > MAX_SUSPEND_MS -> {
                    if (k == "silent" && known && activeAddrs.isNotEmpty()) noteSilentLimit(now)
                    setSuspended(false, "the longest suspension (8 s) passed", "", expect = k)
                }
            }
        }
    }

    /** The running helper's guard stands aside while a test-stream-guard run (its pid in TEST_PID) is running. */
    private fun checkTestRun(now: Long) {
        if (testRun || now - lastTestPidCheck < 2_000L) return
        lastTestPidCheck = now
        val pid = try { TEST_PID.readText().trim() } catch (_: Throwable) { "" }
        val running = pid.isNotEmpty() && pid.all { it.isDigit() } &&
            isTestRun(pid)
        if (running != standAside) {
            standAside = running
            log(if (running) "stream guard: a test run (pid $pid) is running; standing aside until it ends" else "stream guard: the test run ended; guarding again")
        }
    }

    /** A "silent" suspension ran into the 8 s limit while the earbuds stayed active: three in 10 minutes is a warning. */
    private fun noteSilentLimit(now: Long) {
        val n = synchronized(silentLimitEnds) {
            silentLimitEnds.addLast(now)
            while (silentLimitEnds.isNotEmpty() && now - silentLimitEnds.first() > 10 * 60_000L) silentLimitEnds.removeFirst()
            silentLimitEnds.size
        }
        if (n >= 3 && silentWarnedAt == 0L) {
            silentWarnedAt = now
            log("stream guard: the link check stopped the stream $n times in 10 minutes for reads that were never answered while the link stayed up")
            health("stream-guard-check", "attention", "the link check stopped the earbuds' stream $n times in 10 minutes for reads that were never answered while the link stayed up (since ${clock()}); it may be misreading the link")
        } else if (silentWarnedAt != 0L) silentWarnedAt = now
    }

    /** A log reader that is alive but has delivered no line for 2 minutes is ended, so the loop starts a fresh one. */
    private fun checkLogStall() {
        if (!logWatchOk) { stallNoted = false; return }
        val quiet = SystemClock.uptimeMillis() - lastLineUptime
        if (lastLineUptime == 0L || quiet < 120_000L) { stallNoted = false; return }
        if (!stallNoted) { stallNoted = true; log("stream guard: the log reader delivered no line for ${quiet / 1000} s; starting a fresh one") }
        try { logProc?.destroy() } catch (_: Throwable) {}
    }

    // ---- link check -------------------------------------------------------------------------------

    /**
     * BluetoothDevice.connectGatt with opportunistic = true: the client only shares a link that already exists and
     * never creates or holds one. Android 17 has the form that takes an Executor (checked in the Googlebook's
     * framework); older versions have one that takes a Handler. Without either the link check stays off: the plain
     * form would start a connection of its own if the link dropped in between, and would hold the link open.
     */
    private class Opportunistic(val m: java.lang.reflect.Method, val viaExecutor: Boolean)
    private val opportunisticConnect: Opportunistic? by lazy {
        val base = arrayOf(Context::class.java, Boolean::class.javaPrimitiveType, BluetoothGattCallback::class.java,
            Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        try { Opportunistic(BluetoothDevice::class.java.getMethod("connectGatt", *base, Executor::class.java), true) }
        catch (_: Throwable) {
            try { Opportunistic(BluetoothDevice::class.java.getMethod("connectGatt", *base, Handler::class.java), false) }
            catch (_: Throwable) { null }
        }
    }
    private val directExecutor = Executor { it.run() }

    private fun ensureWatch(d: BluetoothDevice, now: Long) {
        val existing = synchronized(lock) { watches[d.address] }
        if (existing != null) {
            // A watch that saw its link end is closed by the drop step and its callback, with the wait it chose.
            if (!existing.gone && !existing.connected && now - existing.openedAt > CONNECT_WAIT_MS) closeWatch(existing, retry = true)
            return
        }
        if (now < (synchronized(lock) { retryAfter[d.address] } ?: 0L)) return
        val o = opportunisticConnect ?: return
        if (isConnectedOn == null) return
        // Only ever join an existing LE link: a watch must never create or restore a connection.
        if (!leConnected(d)) return
        val w = Watch(d, now)
        synchronized(lock) { watches[d.address] = w }
        try {
            w.gatt = o.m.invoke(d, ctx, false, watchCallback(w), BluetoothDevice.TRANSPORT_LE, true, 1 /* PHY_LE_1M_MASK */,
                if (o.viaExecutor) directExecutor else h) as BluetoothGatt?
            if (w.gatt == null) { noteWatchFailure(d.address, "Android gave no client"); closeWatch(w, retry = true) }
        } catch (e: Throwable) {
            noteWatchFailure(d.address, "${e.cause ?: e}")
            closeWatch(w, retry = true)
        }
    }

    /** Logs a failure to start the link check on the first time and then every tenth, per address. */
    private fun noteWatchFailure(addr: String, why: String) {
        val n = synchronized(lock) { (watchFailures[addr] ?: 0).plus(1).also { watchFailures[addr] = it } }
        if (n == 1 || n % 10 == 0) log("stream guard: could not start the link check for ${nameOf(addr)} ($why, failure $n); trying again in ${WATCH_RETRY_MS / 1000} s")
    }

    private fun closeWatch(w: Watch, retry: Boolean, retryMs: Long = WATCH_RETRY_MS) {
        synchronized(lock) {
            if (watches[w.device.address] === w) watches.remove(w.device.address)
            if (retry) retryAfter[w.device.address] = SystemClock.elapsedRealtime() + retryMs
            if (retryAfter.size > 16) retryAfter.entries.removeIf { it.value < SystemClock.elapsedRealtime() }
        }
        try { w.gatt?.close() } catch (_: Throwable) {}
        w.gatt = null
    }

    private fun sendRead(w: Watch, now: Long) {
        if (w.outstanding) return
        val g = w.gatt ?: return
        val c = w.ch ?: return
        // Marked before the call: the answer arrives on a binder thread and can be handled before the call returns.
        w.sentAt = SystemClock.elapsedRealtime(); w.outstanding = true
        val ok = try { g.readCharacteristic(c) } catch (_: Throwable) { false }
        if (ok) w.refusals = 0
        else {
            w.outstanding = false
            if (w.refusals == 0) w.refusedSince = System.currentTimeMillis()
            w.refusals = (w.refusals + 1).coerceAtMost(REFUSALS_LIMIT + 1)
        }
    }

    private fun watchCallback(w: Watch) = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            // A callback that was already on its way for a watch the tick has closed changes nothing.
            if (synchronized(lock) { watches[w.device.address] } !== w) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                w.connected = true
                w.connectedAt = SystemClock.elapsedRealtime()
                watchesOpened.incrementAndGet()
                val before = synchronized(lock) { joinFailures.remove(w.device.address) ?: 0 }
                if (before >= 5) { synchronized(lock) { joinWarned.remove(w.device.address) }; health("stream-guard-join", "ok", "the link check joins the earbuds' link again") }
                val discovering = try { g.discoverServices() } catch (_: Throwable) { false }
                if (!discovering) { noteWatchFailure(w.device.address, "Android refused to read the earbuds' services"); if (started) h.post { closeWatch(w, retry = true) } }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val was = w.connected
                w.gone = true; w.connected = false
                if (was) linkGone(w.device.address, "the link check saw the link end")
                // Never connected and an error status (for example 257, the client could not be registered): wait
                // 5 s before the next try, so a failing registration is not repeated four times a second.
                // A client that never joined waits before the next try, whatever the status (a status 0 end too).
                val failed = !was
                var wait = 5_000L
                if (failed) {
                    val n = synchronized(lock) { (joinFailures[w.device.address] ?: 0).plus(1).also { joinFailures[w.device.address] = it } }
                    if (n >= 5) wait = WATCH_RETRY_MS
                    // Logged on the first failure and then every tenth; a warning after five in a row.
                    if (n == 1 || n % 10 == 0) log("stream guard: the link check could not join ${nameOf(w.device.address)}'s link (status $status, failure $n); trying again in ${wait / 1000} s")
                    if (n == 5 && status != BluetoothGatt.GATT_SUCCESS) {
                        // The warning first, then the note that withdraws it later: the other order could leave a
                        // warning that nothing clears, if the tick withdrew the note in between.
                        health("stream-guard-join", "attention", "the link check cannot join the earbuds' link (status $status, since ${clock()}); the other early warnings still work")
                        synchronized(lock) { joinWarned.add(w.device.address) }
                    }
                }
                val retryMs = wait
                if (started) h.post { closeWatch(w, retry = failed, retryMs = retryMs) }
            }
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (synchronized(lock) { watches[w.device.address] } !== w) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                noteWatchFailure(w.device.address, "reading the earbuds' services failed with status $status")
                if (started) h.post { closeWatch(w, retry = true) }
                return
            }
            val all = try { g.services.flatMap { it.characteristics } } catch (_: Throwable) { emptyList() }
            val readable = all.filter { (it.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0 }
            val c = readable.firstOrNull { it.uuid == BATTERY_LEVEL } ?: readable.firstOrNull { it.uuid == DEVICE_NAME } ?: readable.firstOrNull()
            if (c == null) {
                if (!w.noReadable) {
                    log("stream guard: ${nameOf(w.device.address)} offers no readable value, so the link check cannot watch it")
                    health("stream-guard-check-value", "info", "${nameOf(w.device.address)} offer no readable value, so the link check cannot watch them; the other early warnings still work")
                }
                w.noReadable = true
                return
            }
            synchronized(lock) { watchFailures.remove(w.device.address) }
            // Not counted as an answer: Android can serve a discovery from its cache without hearing the earbuds.
            w.ch = c
        }
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            // sentAt is read before outstanding is cleared, while the next read cannot have been sent yet.
            val sent = w.sentAt
            // Only a real answer counts; an error (for example the read failing as the link drops) is not one.
            if (status == BluetoothGatt.GATT_SUCCESS) { answers.incrementAndGet(); w.lastAnswer = SystemClock.elapsedRealtime(); w.answeredSentAt = sent }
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

    /**
     * Every 5 s (10 s where LE Audio is not in use): a Bluetooth restart (its process changed) or Bluetooth having been
     * off ends the GATT server and the link check's clients without telling them, so both are closed and the server is
     * opened again once Bluetooth is on. Nothing is read from /proc while Bluetooth is off. A server that could not be
     * opened is retried every 30 s.
     */
    private fun checkServer(now: Long) {
        if (now - lastServerCheck < 5_000L) return
        lastServerCheck = now
        val on = (try { adapter.state } catch (_: Throwable) { -1 }) == BluetoothAdapter.STATE_ON
        val wasOn = lastAdapterOn
        lastAdapterOn = on
        if (!on) return
        val id = try { btId?.invoke() } catch (_: Throwable) { null }
        val seen = btSeenId
        val restarted = id != null && seen != null && id != seen
        if (restarted || (!wasOn && server != null)) {
            log(if (restarted) "stream guard: Bluetooth restarted; opening the instant reaction again" else "stream guard: Bluetooth is on again; opening the instant reaction again")
            closeServer(if (restarted) "after a Bluetooth restart" else "after Bluetooth was switched on again")
            serverRetryAt = 0L
            for (w in synchronized(lock) { watches.values.toList() }) closeWatch(w, retry = false)
        }
        if (id != null) btSeenId = id
        if (restarted) checkLeSupport(now, force = true)
        if (server == null && !serverOpening && now >= serverRetryAt) {
            serverRetryAt = now + 30_000L
            openServerAsync()
        }
    }

    /**
     * Opens the GATT server on its own thread: Android waits up to 10 s for the registration, and the checks must not
     * stop for that long. One opening at a time; a result for an older Bluetooth process is closed again.
     */
    private fun openServerAsync() {
        if (serverOpening) return
        serverOpening = true
        val gen = serverGen
        Thread({
            try { openGattServer(gen) } finally { serverOpening = false }
        }, "budsfix-streamguard-server").apply { isDaemon = true; start() }
    }

    private fun closeServer(why: String) {
        val s0 = synchronized(serverLock) { serverGen++; server.also { server = null; serverOk = false } }
        try { s0?.close() } catch (_: Throwable) {}
        health("stream-guard-net", "info", "the stream guard's instant reaction is being opened again $why")
        if (started) h.post(::report)
    }

    private fun openGattServer(gen: Int) {
        try {
            val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val since = SystemClock.uptimeMillis()
            val s1 = bm.openGattServer(ctx, object : BluetoothGattServerCallback() {
                override fun onConnectionStateChange(dev: BluetoothDevice, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_DISCONNECTED) linkGone(dev.address, "instant reaction")
                    checkLogShape(newState == BluetoothProfile.STATE_CONNECTED, since)
                }
            })
            // Compared and stored in one lock with closeServer, so a server of an older Bluetooth process is never kept.
            val installed = synchronized(serverLock) { if (gen != serverGen) false else { server = s1; true } }
            if (!installed) { try { s1?.close() } catch (_: Throwable) {}; return } // Bluetooth restarted meanwhile
            if (s1 == null) {
                if ((try { adapter.state } catch (_: Throwable) { -1 }) != BluetoothAdapter.STATE_ON)
                    health("stream-guard-net", "info", "the stream guard's instant reaction starts when Bluetooth is on")
                else health("stream-guard-net", "attention", "the stream guard's instant reaction could not start (no GATT server); it tries again every 30 s")
            }
            else { serverOk = true; health("stream-guard-net", "ok", "the stream guard's instant reaction is ready"); if (started) h.post(::report) }
        } catch (e: Throwable) {
            health("stream-guard-net", "attention", "the stream guard's instant reaction could not start ($e)")
        }
    }

    /**
     * Reads the system log as it is written, to see a disconnect this device starts about 25 ms before the link
     * drops. Drains continuously. If the reader ends, it is restarted after 5 s; if it keeps ending right away, the
     * wait grows to 5 minutes and a warning stands until it runs again.
     */
    private fun startLogWatch() {
        Thread({
            // Attach the helper's other parts first, so the replay reaches them too. 25 s is longer than the helper's
            // 20 s call limit: either they attach, or a hung call ends the helper.
            val attached = try { consumers.await(25, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) { false }
            if (!attached) log("stream guard: the helper's other parts did not attach within 25 s; the log watch starts without them")
            var quickEnds = 0
            // Replay the lines a stopped helper missed (this boot only, as far back as Android's log still reaches):
            // the reconnect assist must still see a manual disconnect made while the helper was down. Replayed lines
            // never make the guard itself act. Times are epoch milliseconds ("-v epoch"), so the year, the time zone
            // and daylight saving time play no part.
            val seenFile = logSeenFile
            val bootWall = System.currentTimeMillis() - SystemClock.elapsedRealtime()
            val startWall = System.currentTimeMillis()
            var since = if (seenFile == null) 0L else try { seenFile.readText().trim().toLong() } catch (_: Throwable) { 0L }
            if (since < bootWall || since > startWall) since = 0L
            var gapChecked = since == 0L
            var lastSave = 0L
            while (true) {
                var p: Process? = null
                val began = SystemClock.elapsedRealtime()
                val readerFrom = System.currentTimeMillis() // lines older than this reader's start are a replay
                // A position later than now (the clock went back) would make logcat wait for that time: start now.
                if (since > readerFrom) since = 0L
                try {
                    // Without a saved position, start at this moment (no old line may count as live).
                    val fromMs = if (since > 0L) since - 2_000L else readerFrom
                    val from = "${fromMs / 1000}.${(fromMs % 1000).toString().padStart(3, '0')}"
                    p = ProcessBuilder("/system/bin/logcat", "-b", "main", "-v", "epoch", "-T", from).redirectErrorStream(true).start()
                    logProc = p
                    lastLineUptime = SystemClock.uptimeMillis()
                    linkOfHandle.clear(); pendingEnd = -1 // connections may have ended while no reader ran
                    var live = since == 0L
                    p.inputStream.bufferedReader().forEachLine { line ->
                        inLine = true
                        lastLineUptime = SystemClock.uptimeMillis()
                        val t: Long
                        if (live) {
                            // A live line goes to the guard before anything else is done with it.
                            onLogLine(line, 0L, replay = false)
                            t = lineWall(line)
                        } else {
                            t = lineWall(line)
                            if (!gapChecked && t > 0L) {
                                gapChecked = true
                                // Android's log no longer reaches back to the saved position: say so once.
                                if (t > since + 60_000L) log("stream guard: Android's log now starts at ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(t))}, after the helper stopped; a manual disconnect made before that time cannot be seen")
                            }
                            if (t >= readerFrom - 1_000L) live = true
                            // Until the reader is live, every line (also one without a time) is a replay.
                            onLogLine(line, t, replay = !live)
                        }
                        if (t > 0L) { since = t; lastLineWall = t }
                        inLine = false
                        lastLineUptime = SystemClock.uptimeMillis()
                        if (live && !logWatchOk) {
                            // Only live reading counts as watching: during the replay the reconnect assist waits.
                            logOkSince = SystemClock.uptimeMillis()
                            logWatchOk = true
                            health("stream-guard-log", "ok", "the stream guard reads the Bluetooth log")
                            if (started) h.post(::report)
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastSave > 30_000L) {
                            lastSave = now
                            if (seenFile != null && since > 0L) try {
                                // Through a temporary file: a kill mid-write must not leave it empty (no replay then).
                                val tmp = File(seenFile.path + ".new"); tmp.writeText("$since\n"); if (!tmp.renameTo(seenFile)) seenFile.writeText("$since\n")
                            } catch (_: Throwable) {}
                            if (quickEnds > 0 && SystemClock.elapsedRealtime() - began > 60_000L) quickEnds = 0
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    try { p?.destroy() } catch (_: Throwable) {}
                }
                logWatchOk = false
                if (SystemClock.elapsedRealtime() - began < 60_000L) quickEnds++ else quickEnds = 0
                if (quickEnds >= 3) health("stream-guard-log", "attention", "the stream guard cannot keep reading the Bluetooth log (it ended $quickEnds times in a row)")
                else health("stream-guard-log", "info", "the stream guard's log reader ended; it starts again in 5 s")
                if (started) h.post(::report)
                SystemClock.sleep(if (quickEnds >= 3) minOf(300_000L, 5_000L shl minOf(quickEnds - 3, 6)) else 5_000L)
            }
        }, "budsfix-streamguard-log").apply { isDaemon = true }.start()
    }

    /** Wall-clock time in ms of a "-v epoch" log line ("   1797340264.429  1234  5678 I Tag: ..."), or 0. */
    private fun lineWall(l: String): Long {
        var i = 0
        while (i < l.length && l[i] == ' ') i++
        var sec = 0L
        val d0 = i
        while (i < l.length && l[i] in '0'..'9' && i - d0 < 12) { sec = sec * 10 + (l[i] - '0'); i++ }
        if (i - d0 < 9 || i + 4 > l.length || l[i] != '.') return 0L
        var ms = 0
        for (k in 1..3) { val c = l[i + k]; if (c !in '0'..'9') return 0L; ms = ms * 10 + (c - '0') }
        return sec * 1000 + ms
    }

    private fun onLogLine(l: String, wall: Long, replay: Boolean) {
        if (!replay) guardLine(l)
        for (f in lineHooks) try { f(l, wall, replay) } catch (_: Throwable) {}
    }

    /**
     * What each open connection number (handle) in Bluetooth's log belongs to: the end of a device's address for its LE
     * link, [CLASSIC] for a Classic link, [CHANNEL] for an LE audio channel. Bluetooth writes "ISO disconnection from GD"
     * for every number that closes. Until 2026-12-25 the guard took each such line for a lost audio channel and paused the
     * earbuds for 3 s: 18 of that December's 19 wrong pauses came from it, most of those with a known cause when the
     * earbuds' own Classic link closed, which carries no LE Audio. Log reader thread only.
     */
    private val linkOfHandle = HashMap<Int, String>()
    private const val CLASSIC = "classic"
    private const val CHANNEL = "audio"
    private val UP = Regex("Acl connected peer:\\S*([0-9a-fA-F]{2}:[0-9a-fA-F]{2}) .*handle:(\\d+)(?!\\w)")
    private val DOWN = Regex("ISO disconnection from GD, handle: 0x([0-9a-fA-F]+)")
    private val REASON = Regex("0x[0-9a-f]{2}\\b|LOCAL_HOST|CONNECTION_TIMEOUT|REMOTE_USER|FAILED_ESTABLISHMENT")
    private val CIS_UP = Regex("CIS established event.* handle: 0x([0-9a-fA-F]+)")
    private val CIS_DOWN = Regex("cis_handle 0x([0-9a-fA-F]+)")

    /** A closed number that the helper does not know (opened before its start), and since when; -1 = none. */
    private var pendingEnd = -1
    private var pendingAt = 0L
    /** Whether this Bluetooth version names a closed audio channel in a line of its own ("disconnection_complete: ... cis_handle"). */
    private var cisLineSeen = false
    @Volatile private var moduleVersion = -1L

    /**
     * Follows the connection numbers and returns true when [l] proves that an audio channel or the LE link of the active
     * earbuds ended without this device closing it. For an unknown number Bluetooth's next line decides, which it writes
     * in the same millisecond. If this Bluetooth version is not known to write that line (after an update, until it is
     * seen once), an unknown number counts as lost, as before.
     */
    private fun channelLost(l: String): Boolean {
        if (!l.contains("andle")) {
            if (pendingEnd < 0 || !l.contains("bta_dm_acl_down") || !l.contains("BT_TRANSPORT_LE") || suffixMatch(l) == null) return false
            return pendingFits()
        }
        if (l.contains("Acl connected peer:")) {
            // An address that an update hides completely ("xx:xx") does not match: its link then counts as unknown.
            UP.find(l)?.let { m ->
                m.groupValues[2].toIntOrNull()?.let {
                    linkOfHandle[it] = if (l.contains("BT_TRANSPORT_BR_EDR")) CLASSIC else m.groupValues[1].lowercase()
                    logShape.line(LogShape.UP, SystemClock.uptimeMillis())
                }
            }
            return false
        }
        if (l.contains("CIS established event")) {
            CIS_UP.find(l)?.groupValues?.get(1)?.toIntOrNull(16)?.let { linkOfHandle[it] = CHANNEL }
            return false
        }
        if (l.contains("disconnection_complete") && l.contains("cis_handle 0x")) {
            cisLineSeen = true
            return pendingEnd >= 0 && CIS_DOWN.find(l)?.groupValues?.get(1)?.toIntOrNull(16) == pendingEnd && pendingFits()
        }
        if (!l.contains("ISO disconnection from GD")) return false
        val handle = DOWN.find(l)?.groupValues?.get(1)?.toIntOrNull(16)
        // The reason is checked by its word and by its number: the number is fixed by the Bluetooth standard.
        val why = l.substringAfter("reason", "")
        if (handle != null && REASON.containsMatchIn(why)) logShape.line(LogShape.DOWN, SystemClock.uptimeMillis())
        // The number is free from here on, and Bluetooth may give it to another connection next.
        val who = if (handle == null) null else linkOfHandle.remove(handle)
        if (why.contains("LOCAL_HOST") || why.contains("0x16")) return false // normal stream stops and reconfigurations
        // A link that failed right after it was opened (for example to a phone that Google's cross-device service calls).
        // An audio channel that was never established ends with another log line, so this cannot be the earbuds' channel.
        if (why.contains("0x3e") || why.contains("FAILED_ESTABLISHMENT")) return false
        return when (who) {
            CHANNEL -> true
            CLASSIC -> false
            null -> if (handle != null && (cisLineSeen || moduleVersion == TESTED_MODULE)) { pendingEnd = handle; pendingAt = SystemClock.uptimeMillis(); false } else true
            else -> activeAddrs.any { it.takeLast(5).lowercase() == who }
        }
    }

    private fun pendingFits(): Boolean { val fits = SystemClock.uptimeMillis() - pendingAt < 2_000L; pendingEnd = -1; return fits }

    /**
     * Notices when an Android update changes the two log lines above. Android's GATT server tells the helper about every
     * LE link that opens or ends, and Bluetooth writes the matching line within milliseconds. When that line is missing
     * at three such moments in a row, at least 10 s apart, a warning says so; the next line that fits ends it.
     */
    private class LogShape(val tell: (Boolean) -> Unit) {
        private val lastLine = java.util.concurrent.atomic.AtomicLongArray(2)
        private val misses = IntArray(2)
        private val lastMiss = LongArray(2)
        private var warned = false

        fun line(kind: Int, now: Long) = lastLine.set(kind, now)

        /** Called [WAIT_MS] after a link opened (UP) or ended (DOWN) at [at]. */
        @Synchronized fun check(kind: Int, at: Long) {
            if (lastLine.get(kind) >= at - WAIT_MS) {
                misses[kind] = 0
                if (warned && misses.all { it < 3 }) { warned = false; tell(true) }
            } else if (misses[kind] == 0 || at - lastMiss[kind] >= 10_000L) {
                lastMiss[kind] = at
                if (++misses[kind] >= 3 && !warned) { warned = true; tell(false) }
            }
        }

        companion object { const val UP = 0; const val DOWN = 1; const val WAIT_MS = 5_000L }
    }

    private val logShape = LogShape { ok ->
        if (ok) health("stream-guard-log-lines", "ok", "Bluetooth's log names opening and ending links in the known form again")
        else health("stream-guard-log-lines", "attention", "Bluetooth's log no longer names opening or ending links in the known form (after an update?); the stream guard may miss a lost audio channel in the log, or pause the earbuds for up to 3 s without need. Its other early warnings do not use these lines")
    }

    /** Compares a link change that Android reported with the log, only while the log has been read for a while. */
    private fun checkLogShape(up: Boolean, serverSince: Long) {
        val at = SystemClock.uptimeMillis()
        // A new server is also told about links that were open before; those have no new line.
        if (!logWatchOk || at - logOkSince < 10_000L || (up && at - serverSince < 10_000L)) return
        h.postDelayed({ if (logWatchOk && at >= logOkSince) logShape.check(if (up) LogShape.UP else LogShape.DOWN, at) }, LogShape.WAIT_MS)
    }

    /** uptime at which the current log reader became live. */
    @Volatile private var logOkSince = 0L

    private fun guardLine(l: String) {
        val lost = channelLost(l) // before the return below: connections are followed also while nothing is active
        if (activeAddrs.isEmpty() || suspendedAt != 0L) return
        if (l.contains("disconnect_acl: Disconnecting peer")) {
            if (!l.contains("BT_TRANSPORT_LE")) return
            val a = suffixMatch(l) ?: return
            setSuspended(true, "this device is closing the link to ${nameOf(a)} (seen in the Bluetooth log before the link drops)", "local")
        } else if (l.contains("Binder") && l.contains("isconnect") && l.contains("from uid/pid")) {
            if (l.contains("transport=1")) return
            val a = suffixMatch(l) ?: return
            setSuspended(true, "an app asked Bluetooth to disconnect ${nameOf(a)}", "local")
        } else if (lost) {
            // With two-device earbuds the line does not say which earbud's channel closed; one earbud dropping
            // leaves the group active. Their last-earbud drop is caught by the link check and the instant reaction.
            if (activeAddrs.size > 1) return
            setSuspended(true, "an audio channel to ${nameOf(activeAddrs.firstOrNull())} was lost (seen in the Bluetooth log)", "iso")
        }
    }

    /**
     * The running helper resumes a stream that a test run left suspended when that test was killed. A test run's own
     * suspension ends within 8 s (MAX_SUSPEND_MS), or within 30 s of awake time after a lid close, so a test mark still
     * saying "1" more than 90 s after it was written belongs to a test run that ended without resuming.
     */
    private fun checkTestMark() {
        if (testRun) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTestMarkCheck < 30_000L) return
        lastTestMarkCheck = now
        if (standAside) return // the test run handles its own mark
        if ((try { TEST_MARK.readText().trim() } catch (_: Throwable) { "" }) != "1") return
        if (System.currentTimeMillis() - TEST_MARK.lastModified() < 90_000L) return
        suspendLock.withLock {
            // While the guard holds its own suspension, its resume restarts the stream too.
            if (suspendedAt != 0L) return
            val r = audioSwitch(false)
            if (r == 0) {
                try { TEST_MARK.writeText("0\n") } catch (_: Throwable) {}
                testMarkFailures = 0
                log("stream guard: a test run had left the stream suspended; resumed it")
            } else {
                testMarkFailures++
                if (testMarkFailures == 1 || testMarkFailures % 10 == 0)
                    log("stream guard: a test run had left the stream suspended; resuming it failed (answer $r, attempt $testMarkFailures), trying again every 30 s")
            }
        }
    }

    /** The lid, through the same device state callback Android's Bluetooth sleep code uses. */
    private fun startLidWatch() {
        var registering = false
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
            registering = true
            dsmClass.getMethod("registerCallback", Executor::class.java, cbClass).invoke(dsm, Executor { it.run() }, cb)
            lidWatchOk = true
        } catch (e: Throwable) {
            log("stream guard: the lid watch is not available on this version (${e.cause ?: e})")
            // This Android knows the lid state but refused the watch: the guard cannot react to the lid, and the
            // reconnect assist cannot pause while it is closed. A missing class or field (no lid, the tablet) is normal.
            if (registering) health("stream-guard-lid", "attention", "this device reports a lid, but the lid watch could not start; the stream guard cannot react to the lid closing, and the reconnect assist cannot pause while it is closed")
        }
    }

    private fun onLid(closed: Boolean) {
        val was = lidClosed
        lidClosed = closed
        if (closed && !was && activeAddrs.isNotEmpty()) {
            // setSuspended also switches a suspension already held for another reason to the lid rules, in one lock.
            setSuspended(true, "the lid closed while ${nameOf(activeAddrs.firstOrNull())} were active; this device goes to sleep and Bluetooth will close the link", "lid")
        }
        if (!closed && was && started) h.post { if (!lidClosed) setSuspended(false, "the lid is open again", "", expect = "lid") }
    }

    /** Checks soon when playback starts or stops, instead of at the next tick, but never more often than every 200 ms. */
    private fun registerPlaybackWake() {
        try {
            audioManager()?.registerAudioPlaybackCallback(object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) {
                    val wait = (lastTickAt + WAKE_MIN_GAP_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                    h.removeCallbacks(tickTask); h.postDelayed(tickTask, wait)
                }
            }, h)
        } catch (e: Throwable) {
            log("stream guard: could not watch playback ($e); checking on a timer only")
        }
    }
}
