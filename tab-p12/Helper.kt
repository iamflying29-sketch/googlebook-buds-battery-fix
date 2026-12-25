package local.budsfix

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Buds Battery Fix helper. Runs on the device as the adb shell user (started by budsfix.sh with
 * app_process, code taken from the installed Buds Battery Fix app), so it needs no app to be open
 * and no Linux Terminal.
 *
 * What it fixes: Google Play services' Fast Pair sometimes receives a battery advertisement from
 * the earbuds that marks BOTH buds as "unknown, charging" (byte 0xFF) while the case has a real
 * level. Fast Pair stores that, so every screen that reads the stored levels (the Batteries widget,
 * Settings, Quick Settings) shows only the case until the next real report arrives.
 *
 * What it does: it listens for every change of the stored battery values of each paired Fast Pair
 * true wireless headset. When a change produces exactly that bad pattern, it puts back the buds'
 * latest real levels and charging states, which the earbuds themselves reported shortly before.
 * The reading counts as current if it arrived within MAX_AGE_MS, or if the earbuds have stayed
 * connected ever since (while connected, every change is reported). Otherwise it leaves the values
 * alone. Values that were already stored when the helper started are never used: their age is
 * unknown. The new case value is kept.
 * Every other change, real or unknown, passes through untouched, so any real report from the
 * earbuds always wins at once. It never invents a number and holds no wake lock.
 *
 * Second job, LE Audio auto-connect for the Pixel Buds: on a multi-user device, Bluetooth first starts
 * for the system user at boot. If that user's LE Audio setting for the buds is "forbidden", it takes
 * them off LE Audio's auto-connect list and saves that. When Bluetooth then starts for the person's
 * own user, its step that puts allowed devices back on the list can run before the buds are loaded
 * (seen on the Googlebook: 2 ms too early), so they are never put back and do not auto-connect. Once
 * per Bluetooth start, when Bluetooth has run for BT_SETTLE_MS, this helper looks at the buds' LE
 * Audio state in Bluetooth's own log. If they are already on the auto-connect list or connected, it
 * changes nothing. Otherwise, and only if their LE Audio setting already is "allowed" (100), it
 * re-applies that setting: the same call as the LE Audio switch in Settings, which puts the buds back
 * on the auto-connect list and asks LE Audio to connect them. If they are in the case, the request
 * times out after 30 s and they stay on the list. It then checks the log again to confirm. If the log
 * cannot be read or its wording changed in an update, it re-applies the setting anyway, which was
 * proven harmless in both states. Classic audio is never touched.
 *
 * Self-check, so an update can never break it silently: at every start it checks everything it relies
 * on and writes the result to HEALTH_FILE ("ok", "info" and "attention" lines). budsfix.sh status
 * shows the attention lines, and the app shows "Needs attention" with a notification. It records the
 * system build and the Bluetooth and Play services versions, and logs when an update changed them.
 */
object Helper {
    // BluetoothDevice metadata keys (Android's public constants).
    private const val MODEL_NAME = 1
    private const val UNTETHERED = 6
    private const val LEFT = 10
    private const val RIGHT = 11
    private const val CASE = 12
    private const val LEFT_CHARGING = 13
    private const val RIGHT_CHARGING = 14
    private const val CASE_CHARGING = 15
    private val WATCHED = setOf(LEFT, RIGHT, CASE, LEFT_CHARGING, RIGHT_CHARGING, CASE_CHARGING)

    /** A real reading older than this is not put back (it would no longer be current). */
    private const val MAX_AGE_MS = 10 * 60_000L
    /** Fast Pair writes left, left charging, right, right charging within about 15 ms. */
    private const val SETTLE_MS = 30L
    /** How often to look for newly paired headsets and check each one's connection. */
    private const val RESCAN_MS = 30_000L
    /** Any Bluetooth call that takes longer than this means something is wrong: exit and be restarted. */
    private const val STALL_MS = 20_000L

    // LE Audio auto-connect (second job). Profile number and values from BluetoothProfile.
    private const val LE_AUDIO = 22
    private const val POLICY_ALLOWED = 100
    private const val STATE_CONNECTING = 1
    private const val STATE_CONNECTED = 2
    /** Bluetooth must have run this long, so LE Audio has loaded the paired earbuds. */
    private const val BT_SETTLE_MS = 10_000L
    /** How long LE Audio may take to answer the profile request. */
    private const val PROXY_WAIT_MS = 15_000L
    /** LE Audio's connection request times out after 30 s; confirm the outcome after this. */
    private const val VERIFY_AFTER_MS = 35_000L
    /** Limits for reading Bluetooth's log: total time and size. */
    private const val LOG_DEADLINE_MS = 10_000L
    private const val LOG_CAP_BYTES = 256 * 1024
    /** Bluetooth's process names, plus a pattern for a renamed one (checked against its user id). */
    private val BT_NAMES = setOf("com.google.android.bluetooth", "com.android.bluetooth")
    private val BT_NAME_PATTERN = Regex("""^[a-z0-9_.]+\.bluetooth$""")
    private const val BT_APP_ID = 1002

    private const val DIR = "/data/local/tmp/budsfix"
    /** The Bluetooth start (process id and start time) the LE Audio step was last done for. */
    private var REARM_FILE = File("$DIR/le-audio-rearm.txt")
    /** The self-check's latest result, rewritten whenever it changes. */
    private var HEALTH_FILE = File("$DIR/health.txt")
    /** The versions seen at the last start, to notice updates. */
    private var VERSIONS_FILE = File("$DIR/versions.txt")
    /**
     * The latest real bud reading of each watched headset, with its time, so a restarted helper (after an
     * app update, a crash or Bluetooth turning off and on) still knows it. Only used within the same boot,
     * because the times are counted from the boot.
     */
    private var LAST_REAL_FILE = File("$DIR/last-real.txt")
    /**
     * Present only on devices where the owner wants it (on my Lenovo Tab P12): switch Wireless debugging back on
     * when Android switched it off because Wi-Fi dropped (for example when the router's address lease ran out).
     */
    private val KEEP_WD_FILE = File("$DIR/keep-wireless-debugging")

    // ---- Keeping Google's Fast Pair pop-up right while the buds are connected (see guard()) ----
    /**
     * Play services keeps a real bud level against the buds' "unknown" broadcasts for 120 s after the buds last
     * reported (FastPairConfig__battery_all_the_time_battery_info_expire_millis). While audio plays, the buds
     * broadcast "unknown" all the time, and sometimes while idle too (2026-11-12 01:44:32), so after 120 s without
     * a report the pop-up drops to "Case N%".
     * The knock: open the buds' LE Message Stream channel (the L2CAP channel Play services itself uses) for a
     * moment. The buds allow one LE stream per device, so Play services' stream closes; Play services re-opens it
     * by itself within about 7 s, and on that connect the buds send their battery to every connected device
     * (tested 2026-11-12 00:58). It never touches the Classic link, which competes with LE Audio for the radio.
     * On a device whose Play services uses the Classic (RFCOMM) form of the Message Stream, such as the Lenovo Tab P12
     * (Android 15, A2DP audio), the file KNOCK_RFCOMM_FILE selects an RFCOMM knock instead: same effect, Play
     * services' stream is knocked off and re-opened, and the buds report. Either way a knock only counts once Play
     * services has logged the buds' report.
     */
    private val MESSAGE_STREAM_UUID = java.util.UUID.fromString("df21fe2c-2515-4fdb-8886-f12c4d67927c")
    /** Present (on the Lenovo Tab P12 only) to knock over RFCOMM, the form its Play services uses. */
    private val KNOCK_RFCOMM_FILE = File("$DIR/knock-rfcomm")
    /** How often the guard looks: often while it protects (the buds connected here and out of the case), less often otherwise. */
    private const val GUARD_ACTIVE_EVERY_MS = 4_000L
    private const val GUARD_IDLE_EVERY_MS = 10_000L
    /**
     * Knock when the buds' last report is this old. Google's limit is 120 s; the guard looks every 4 s, a knock took
     * 0.3 to 1.5 s in tests, and Play services got the buds' report 5 to 18 s after a knock, so 90 s still lands before
     * the limit. Knocking this late lets more of the buds' own reports do the job.
     */
    private const val KNOCK_AFTER_MS = 90_000L
    /** After a knock, Play services' re-opened stream must bring a battery report within this time. */
    private const val KNOCK_VERIFY_MS = 20_000L
    /** How long a knock may take to open its channel before it is given up. */
    private const val KNOCK_CONNECT_LIMIT_MS = 5_000L

    // ---- Flanging fix (see quietClassic()) ----
    /**
     * Over LE Audio on my Googlebook, the sound sometimes flanged with left and right fading (2026-11-12).
     * Evidence: the Googlebook's own audio path was clean (no lost ISO events, no underruns), the links to the buds
     * timed out several times, and with the buds' Classic link to this device gone, ten minutes of video had no
     * flanging, no Classic activity and no timeouts. The Classic link was kept busy by the Pixel Buds app's
     * background connection. So while audio plays to the buds over LE Audio, if the Classic link is up and the
     * Pixel Buds app is only in the background (not on screen, not updating firmware), its background connection
     * is paused with a regular stop ("am stop-app", which keeps its scheduled jobs, alarms and notifications); the
     * buds then close the idle Classic link by themselves.
     * Why the stopped mark: the app's manifest receiver ClassicBTReceiver handles ACL_CONNECTED/DISCONNECTED and the
     * HFP and LE Audio connection changes. On ACL_DISCONNECTED it asks whether the buds are still connected by any
     * profile, LE Audio counts, and it reopens its RFCOMM channel at once (app 1.0.996096625, classes gpf and gil;
     * seen 2026-11-12 01:17:11). Android does not deliver such broadcasts to a package carrying the "stopped" mark
     * (the 00:41 test). The adb shell may set only that mark (PackageManagerService.setPackageStoppedState needs
     * CHANGE_COMPONENT_ENABLED_STATE; it does not cancel jobs, alarms or notifications, unlike a force-stop).
     * To keep the mark short, the Googlebook closes the idle Classic link itself right after the stop
     * (BluetoothDevice.disconnectAcl with transport BR/EDR only; LE Audio is untouched) instead of waiting about 4 s
     * for the buds to close it. The mark is cleared as soon as the link reads closed plus STOPPED_MARK_MARGIN_MS.
     * Opening the app, the buds' next connection change and Bluetooth turning on all reconnect it as usual.
     */
    private const val PIXEL_BUDS_APP = "com.google.android.apps.wearables.maestro.companion"
    /** "marked|user|wall ms" while the stopped mark is ours, "cleared|..." afterwards. */
    private val STOPPED_MARK_FILE = File("$DIR/stopped-mark.txt")
    /** After the Classic link reads closed, the time Android needs to send its "link closed" broadcast. */
    private const val STOPPED_MARK_MARGIN_MS = 150L
    /** The longest the Classic link may take to close after disconnectAcl. */
    private const val CLASSIC_CLOSE_WAIT_MS = 2_000L
    /** The mark is never kept longer than this; a watchdog thread clears it if anything stalls. */
    private const val STOPPED_MARK_LIMIT_MS = 3_000L
    /** After playback starts, how long the fast check keeps looking for the audio to reach the buds over LE Audio. */
    private const val FAST_WINDOW_MS = 3_000L
    private const val FAST_STEP_MS = 150L
    /** Present to switch the flanging fix off. */
    private val NO_QUIET_FILE = File("$DIR/no-classic-quiet")

    // ---- Links held only by Lenovo Vantage (see vantageLinkCheck()) ----
    /**
     * Lenovo Vantage 1.3.2611.9 attaches its own GATT client to almost every LE device that connects, requests
     * HIGH connection priority and the 2M PHY on that link, and keeps the link open after the app that opened it
     * (Play services Nearby) has let go (Android's Bluetooth log, 2026-11-25). Seen 23:55: two LE links to the
     * owner's phone held only by Vantage after Nearby moved to Wi-Fi. Such links carry nothing anyone uses,
     * but keep the shared Intel radio busy next to the LE Audio stream. This check finds unpaired LE links whose only
     * GATT holders are Vantage, for at least VANTAGE_ONLY_MIN_MS, and closes them with disconnectAcl on the LE
     * transport. Paired devices (real Lenovo accessories such as a mouse are paired), links any other app holds, and
     * the Pixel Buds are never touched. Vantage keeps working; after its links closed at 22:02:25 it did not reconnect.
     * By default it only logs what it would close (log-only mode); the file VANTAGE_ACT_FILE switches the closing on.
     */
    private val VANTAGE_ACT_FILE = File("$DIR/close-vantage-only-links")
    private val NO_VANTAGE_CHECK_FILE = File("$DIR/no-vantage-link-check")
    private const val VANTAGE_PKG = "com.lenovo.vantage"
    private const val VANTAGE_CHECK_EVERY_MS = 60_000L
    private const val VANTAGE_LINK_MIN_AGE_MS = 2 * 60_000L       // only look at links open at least this long
    private const val VANTAGE_ONLY_MIN_MS = 60_000L               // held only by Vantage at least this long
    private const val VANTAGE_DUMP_MIN_GAP_MS = 2 * 60_000L       // at most one Bluetooth report read per this time
    private const val BT_DUMP_CAP_BYTES = 4 * 1024 * 1024

    // ---- Bluetooth crash recorder (see checkBtCrashes()) ----
    /**
     * On 2026-11-25 at 05:15 the Bluetooth chip reported a hardware error and the stack aborted three times; by the
     * time anyone looked, the system log from before the crash had rolled over, so its cause could not be traced.
     * The Bluetooth manager keeps a list of crash times for the current boot ("Bluetooth crashed N times"). At every
     * helper start (the helper restarts when its 30-second check finds Bluetooth off) and every BT_CRASH_CHECK_EVERY_MS, the helper compares
     * that count with the one it saved; when it grew, it saves the Bluetooth manager report and the system log from
     * BT_CRASH_LOG_BEFORE_MS before the first new crash into BT_CRASH_DIR. Read only, bounded, never deletes.
     * Records are saved compressed with gzip (a 12 MB record became 0.9 MB, measured 2026-12-14): ten uncompressed
     * records had filled the old 100 MB limit by 2026-12-12, so the crash of 2026-12-13 was not saved.
     */
    private val BT_CRASH_DIR = File("$DIR/bt-crashes")
    private val BT_CRASH_SEEN_FILE = File("$DIR/bt-crash-seen.txt")
    private const val BT_CRASH_CHECK_EVERY_MS = 10 * 60_000L
    private const val BT_CRASH_LOG_BEFORE_MS = 10 * 60_000L
    private const val BT_CRASH_LOG_CAP_BYTES = 12 * 1024 * 1024
    private const val BT_CRASH_LOG_DEADLINE_MS = 30_000L
    private const val BT_CRASH_DIR_CAP_BYTES = 200L * 1024 * 1024
    /** Play services' LE stream channel to the buds, saved as "address|channel" for when the log has rolled over. */
    private val PSM_FILE = File("$DIR/stream-channel.txt")
    /** Present to switch the guard off (nothing else is affected). */
    private val NO_GUARD_FILE = File("$DIR/no-popup-guard")
    /** Evidence of each "buds unknown" event: the Fast Pair pop-up's text and Play services' battery log lines. */
    private val EVIDENCE_DIR = File("$DIR/evidence")
    private const val EVIDENCE_CAP_BYTES = 30L * 1024 * 1024
    private const val EVIDENCE_PER_DAY = 10
    private const val EVIDENCE_MIN_GAP_MS = 60_000L
    /** A connection check older than this, from before a restart, does not count as "connected since". */
    private const val RESTORE_GAP_MS = 60_000L
    /** Test run by hand ("test-rearm-force"): own state files, always re-applies, exits after confirming. */
    private var testForce = false

    private class Reading(val left: String, val leftCharging: String, val right: String, val rightCharging: String, val at: Long)

    private class Watched(val device: BluetoothDevice, var listener: Any) {
        /** The latest real bud reading Fast Pair stored while this helper was watching. */
        var lastReal: Reading? = null
        /** True while the earbuds have stayed connected at every check since lastReal arrived. */
        var connectedSinceReal = false
        /** When the connection was last checked and found connected (elapsed time), for the saved state. */
        var checkedAt = 0L
        val pending = mutableMapOf<Int, String>() // values we wrote ourselves and expect back
        val batch = mutableSetOf<Int>()           // keys Fast Pair changed in the batch being collected
        /** The deaf check's bookkeeping: what the listener delivered, and whether a change was missed. */
        val health = ListenerHealth(WATCHED)
        /** False while Android has refused to register this helper's listener. */
        var registered = false
    }

    private lateinit var adapter: BluetoothAdapter
    private var context: Context? = null
    private lateinit var listenerClass: Class<*>
    private lateinit var worker: Handler

    /**
     * The worker's handler: an exception in one task is logged (rate limited) instead of ending the worker thread,
     * and with it the helper. Every task posted to the worker is covered, also those without their own try.
     */
    private class SafeHandler(looper: Looper) : Handler(looper) {
        override fun dispatchMessage(msg: android.os.Message) {
            try { super.dispatchMessage(msg) } catch (e: Throwable) {
                if (e is VirtualMachineError) throw e
                logError("worker-task", "a task on the worker failed: $e")
            }
        }
    }
    private val watched = mutableMapOf<String, Watched>()
    private val notPixelBuds = mutableSetOf<String>()
    /** Start time of each thread's Bluetooth call that is still running (one slot per thread, so one call finishing
     *  can never hide another thread's hang). */
    private val callStarts = java.util.concurrent.ConcurrentHashMap<Thread, Long>()

    private var rearmBusy = false
    private var rearmBlockNoted = false
    private var rearmSkippedBlocked = false
    private var rearmBlockedKey = ""
    private var rearmToken: Any? = null
    private var rearmFor = ""
    private var rearmTries = 0
    private var missingBtProcess = 0
    private var lastEvidenceAt = 0L
    @Volatile private var lastReportWall = 0L       // wall clock ms of the buds' latest known battery report
    @Volatile private var knocking = false
    private val knockTimes = ArrayDeque<Long>()     // wall clock ms of recent knocks, for the self-check
    /** Play services' LE stream channel (PSM) to the buds, learned from the Bluetooth log, per Bluetooth start. */
    @Volatile private var streamPsm = 0
    @Volatile private var streamPsmFor = ""
    /**
     * Message Stream RFCOMM channel learned from a knock (RFCOMM devices, the Tab P12), kept in RFCOMM_PORT_FILE.
     * Looking the channel up by its service ID (an SDP search) leaks file handles inside the Tab P12's Bluetooth every
     * time (measured 2026-12-15: 1024 handles in 31 knocks, 2048 in 66), which crashed its Bluetooth with "Too many open
     * files" on 2026-11-26 and 12-04. A knock on the fixed channel leaks none itself (150 knocks, no growth), but Play
     * services then re-opens its own channel by service ID, which leaks 12 (2026-12-18). The cause and the remedy are in
     * HandleGuard.kt.
     * So the channel is looked up only when none is known, or after RFCOMM_RELEARN_MISSES knocks in a row brought no
     * report, and at most once per RFCOMM_LOOKUP_GAP_MS.
     */
    @Volatile private var rfcommPort = try { File("$DIR/knock-rfcomm-port").readText().trim().toInt().coerceAtLeast(0) } catch (_: Throwable) { 0 }
    private val RFCOMM_PORT_FILE = File("$DIR/knock-rfcomm-port")
    private const val RFCOMM_RELEARN_MISSES = 3
    private const val RFCOMM_LOOKUP_GAP_MS = 6 * 3_600_000L
    @Volatile private var rfcommMisses = 0
    /** Wall-clock time of the last lookup, saved in RFCOMM_LOOKUP_FILE: the leak lives in Bluetooth's process, which
     *  outlives helper restarts, so the 6-hour limit must too. */
    private val RFCOMM_LOOKUP_FILE = File("$DIR/knock-rfcomm-lookup")
    @Volatile private var rfcommLookupAt = try { RFCOMM_LOOKUP_FILE.readText().trim().toLong() } catch (_: Throwable) { 0L }
    private fun setRfcommLookupAt(t: Long) {
        rfcommLookupAt = t
        try { RFCOMM_LOOKUP_FILE.writeText("$t\n") } catch (_: Throwable) {}
    }
    private fun setRfcommPort(p: Int) {
        rfcommPort = p
        try { RFCOMM_PORT_FILE.writeText("$p\n") } catch (_: Throwable) {}
    }
    @Volatile private var knockBusyUntil = 0L      // wall clock: a knock is waiting for Play services' report
    @Volatile private var guardFailedAt = 0L       // wall clock of the last failed knock while its warning stands
    @Volatile private var popupLimitAt = 0L        // wall clock of a "shown as unknown too early" event while its warning stands
    /** The app writes an id here when you press Check now; the helper then reruns its self-check and writes the id to CHECK_ANSWER_FILE. */
    private val CHECK_REQUEST_FILE = File("$DIR/check-request")
    private val CHECK_ANSWER_FILE = File("$DIR/check-answered")
    private var answeredRequest: String? = null
    @Volatile private var quietBusy = false         // a stop is in progress
    private var lastVantageCheck = 0L               // elapsedRealtime of the last Vantage link check
    private var lastBtCrashCheck = 0L               // elapsedRealtime of the last crash-list check
    @Volatile private var btCrashSaving = false     // a crash record is being written
    private var lastBtDump = 0L                     // elapsedRealtime of the last Bluetooth report read
    private val leFirstSeen = HashMap<String, Long>()  // unpaired LE device address -> elapsedRealtime first seen
    private val vantageLogged = HashMap<String, Long>() // address -> elapsedRealtime of the last log line about it
    @Volatile private var playbackAt = 0L           // elapsedRealtime of the last playback start the callback saw
    @Volatile private var fastPending = false       // a fast check is scheduled on the worker
    private val markLock = Object()
    @Volatile private var markedUser: Int? = null   // user in which we set the stopped mark, until it is cleared
    private val uidCache = HashMap<String, Pair<Int, Long>>() // package name -> (uid in the current user, elapsedRealtime asked)
    private val uidMissAt = HashMap<String, Long>()  // package name -> elapsedRealtime when it was found missing
    private var wdLastOnAt = 0L                     // wall clock time Wireless debugging was last seen on
    private val wdSwitchOns = ArrayDeque<Long>()    // recent automatic switch-ons, for the limit
    private var updateNote: String? = null
    private var firstCheckDone = false

    /** True in the test modes run by hand: their lines go to the terminal, not into the fix's log. */
    private var logToStdout = false
    private val logLock = Any()

    /**
     * Appends one line to the log file of the CURRENT month (fix-YYYY-MM.log). The supervisor's output file is
     * chosen once, when it starts the helper, so a helper started in November kept writing into November's file all
     * of December (seen on the Lenovo Tab P12, 2026-12-14), and the count of this month's fixes read 0.
     */
    private fun log(msg: String) {
        val d = Date()
        val line = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(d) + " " + msg + "\n"
        synchronized(logLock) {
            if (!logToStdout) try {
                val f = File(DIR, "fix-${SimpleDateFormat("yyyy-MM", Locale.US).format(d)}.log")
                // The user's decision (2026-12-17): the logs must not take up much space. A normal month is under 1 MB; past
                // LOG_CAP_MONTH only fixes, warnings and starts are written (nothing is ever deleted).
                val len = f.length()
                if (len > LOG_CAP_MONTH && !LOG_ALWAYS.any { msg.startsWith(it) }) {
                    if (!logCapNoted) {
                        logCapNoted = true
                        java.io.FileOutputStream(f, true).use { it.write((SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(d) +
                            " this month's log reached ${LOG_CAP_MONTH / 1024 / 1024} MB; from now on only fixes, warnings and starts are written to it\n").toByteArray(Charsets.UTF_8)) }
                    }
                    return
                }
                if (len <= LOG_CAP_MONTH) logCapNoted = false
                java.io.FileOutputStream(f, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
                return
            } catch (_: Throwable) {}
            print(line)
            System.out.flush()
        }
    }

    private const val LOG_CAP_MONTH = 5L * 1024 * 1024
    private val LOG_ALWAYS = listOf("fixed:", "needs attention:", "resolved:", "helper started", "self-check:", "stopping after an error")
    private var logCapNoted = false

    /** Logs an error line once, then at most every 10 minutes with the count of the ones left out, per kind. */
    private val errorLines = HashMap<String, LongArray>()
    private fun logError(kind: String, msg: String) {
        val t = SystemClock.elapsedRealtime()
        val skipped = synchronized(errorLines) {
            val e = errorLines.getOrPut(kind) { longArrayOf(Long.MIN_VALUE / 2, 0L) }
            if (t - e[0] < 10 * 60_000L) { e[1]++; return }
            val n = e[1]; e[0] = t; e[1] = 0; n
        }
        log(if (skipped > 0) "$msg ($skipped more like it since the last such line)" else msg)
    }

    private fun now(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    // ---- Self-check -------------------------------------------------------------------------------

    private val health = sortedMapOf<String, Pair<String, String>>() // item -> (level, text)

    /** Records one self-check item ("ok", "info" or "attention") and rewrites HEALTH_FILE if it changed. */
    @Synchronized
    private fun health(item: String, level: String, text: String) {
        val old = health[item]
        if (old == level to text) return
        health[item] = level to text
        if (level == "attention" && old?.first != "attention") flipLog(item, "needs attention: $text")
        writeHealth()
        if (level != "attention" && old?.first == "attention") {
            flipLog(item, "resolved: $text")
            // The app shows a warning only from its own checks (every 15 minutes). Ask it to check now, so its
            // "Needs attention" and its notification go away as soon as the cause is over.
            askAppToCheck()
        }
    }

    private val flipLoggedAt = HashMap<String, Long>()
    private val flipSkipped = HashMap<String, Int>()

    /**
     * Writes a warning's start or end, at most once per item every 10 minutes: these lines are written past the log
     * cap, so a warning that keeps switching on and off must not fill the log. Left-out changes are counted.
     */
    private fun flipLog(item: String, line: String) {
        val now = SystemClock.elapsedRealtime()
        val skipped = synchronized(flipLoggedAt) {
            val last = flipLoggedAt[item]
            if (last != null && now - last < 10 * 60_000L) { flipSkipped[item] = (flipSkipped[item] ?: 0) + 1; return }
            flipLoggedAt[item] = now
            flipSkipped.remove(item) ?: 0
        }
        log(if (skipped > 0) "$line ($skipped earlier changes of this item in the last 10 minutes were not logged)" else line)
    }

    @Volatile private var appCheckPending = false
    @Volatile private var lastAppCheckAsk = 0L          // elapsedRealtime of the last request to the app
    private const val APP_CHECK_MIN_GAP_MS = 30_000L

    /**
     * Sends the app's "check now" command (local.budsfix.CHECK, which only the adb shell or the system may send).
     * At most one request per APP_CHECK_MIN_GAP_MS; a request inside that gap is sent when the gap is over. Runs on its
     * own thread with a time limit, so the helper never waits for it. Test runs by hand never send it.
     */
    private fun askAppToCheck() {
        if (logToStdout) return
        synchronized(this) {
            if (appCheckPending) return
            appCheckPending = true
        }
        val wait = (lastAppCheckAsk + APP_CHECK_MIN_GAP_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        Thread({
            try {
                if (wait > 0) SystemClock.sleep(wait)
                lastAppCheckAsk = SystemClock.elapsedRealtime()
                appCheckPending = false
                val r = runBounded(listOf("/system/bin/am", "broadcast", "--user", "current", "-a", "local.budsfix.CHECK",
                    "-n", "local.budsfix/.ControlReceiver"), 16 * 1024, 10_000)
                val answer = r.text.lines().firstOrNull { it.contains("result=") }?.trim() ?: "ended by ${r.ended}"
                log("asked the app to check now, so its window and notification show the change ($answer)")
            } catch (e: Throwable) {
                appCheckPending = false
                log("could not ask the app to check now: $e")
            }
        }, "budsfix-ask-app").apply { isDaemon = true; start() }
    }

    @Synchronized
    private fun healthRemove(item: String) {
        if (health.remove(item) != null) writeHealth()
    }

    @Synchronized
    private fun writeHealth() {
        val body = StringBuilder("checked ${now()}\n")
        for (want in listOf("attention", "ok", "info")) for ((_, v) in health) if (v.first == want) body.append("${v.first}: ${v.second}\n")
        try {
            val tmp = File(HEALTH_FILE.path + ".new")
            tmp.writeText(body.toString())
            if (!tmp.renameTo(HEALTH_FILE)) HEALTH_FILE.writeText(body.toString())
        } catch (e: Throwable) {
            log("could not write the self-check file: $e")
        }
    }

    /**
     * Whether a "shown as unknown too early" warning raised at [eventAt] (wall clock) ends now: "reported" when the
     * buds' latest report came after it, "away" when they are no longer connected here and out of the case, null to
     * keep it. Kept apart from the guard so the test mode can check every case.
     */
    private fun popupLimitEnd(eventAt: Long, lastReport: Long, budsPresent: Boolean): String? = when {
        eventAt <= 0L -> null
        lastReport > eventAt -> "reported"
        !budsPresent -> "away"
        else -> null
    }

    /** Runs on the guard tick: when the app asked for a self-check (Check now), run it and answer with the same id. */
    private fun answerCheckRequest() {
        val id = try { if (CHECK_REQUEST_FILE.exists()) CHECK_REQUEST_FILE.readText().trim() else "" } catch (_: Throwable) { "" }
        if (id.isEmpty() || id.length > 40 || id == answeredRequest) return
        if (answeredRequest == null) {
            // First look after a start: a request answered by an earlier helper is not run again.
            answeredRequest = try { CHECK_ANSWER_FILE.readText().trim() } catch (_: Throwable) { "" }
            if (id == answeredRequest) return
        }
        selfCheck("requested by the app")
        answeredRequest = id
        try { CHECK_ANSWER_FILE.writeText("$id\n") } catch (e: Throwable) { log("could not answer the app's self-check request: $e") }
    }

    /**
     * The self-check again, as at a start: the installed versions (an update since the last check is noted) and the adb
     * shell user's Bluetooth privileges. The 30 s check keeps the other items current. The result file is rewritten
     * even if nothing changed, so its time shows when this check ran.
     */
    private fun selfCheck(why: String) {
        checkVersions(atStart = false)
        checkPermission()
        writeHealth()
        val problems = synchronized(this) { health.values.count { it.first == "attention" } }
        log("self-check $why: " + if (problems == 0) "all checks passed" else "$problems item(s) need attention")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // Any argument means a test run by hand or the supervisor's resume-stream run: its lines go to standard output
        // (the supervisor appends them to the fix's log), and its self-check lines to test-health.txt, never over the
        // running helper's health.txt.
        if (args.isNotEmpty()) { logToStdout = true; HEALTH_FILE = File("$DIR/test-health.txt") }
        try {
            if (args.firstOrNull() == "test-log-reader") { testLogReader(); System.exit(0) }
            if (args.firstOrNull() == "test-le-state") { testLeState(); System.exit(0) }
            if (args.firstOrNull() == "test-audio") { testAudio(); System.exit(0) }
            if (args.firstOrNull() == "test-quiet-timing") {
                Looper.prepareMainLooper()
                try { Class.forName("android.app.ActivityThread").getMethod("initializeMainlineModules").invoke(null) } catch (_: Throwable) {}
                println("adapter: way ${shellAdapter()}")
                val d = adapter.bondedDevices.firstOrNull { isPixelBuds(it) }
                val uid = uidOf(PIXEL_BUDS_APP)
                if (d == null || uid == null) { println("no Pixel Buds or no Pixel Buds app"); System.exit(0) }
                fun <T> timed(name: String, f: () -> T): T { val t0 = SystemClock.uptimeMillis(); val r = f(); println("$name: $r in ${SystemClock.uptimeMillis() - t0} ms"); return r }
                timed("classic link up") { classicUp(d!!) }
                timed("app state over binder") { try { val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
                    am.javaClass.getMethod("getUidProcessState", Int::class.javaPrimitiveType, String::class.java).invoke(am, uid!!, "com.android.shell") } catch (e: Throwable) { "failed: ${e.cause ?: e}" } }
                timed("app state with cmd") { runBounded(listOf("/system/bin/cmd", "activity", "get-uid-state", "$uid"), 4096, 5_000).text.trim() }
                timed("app holds RFCOMM (log check)") { rfcommHeld(d!!, uid!!) }
                timed("app holds RFCOMM (last 5 minutes only)") { rfcommHeld(d!!, uid!!, System.currentTimeMillis() - 300_000) }
                timed("audio route") { audioRoute(d!!) }
                // Subscribe to playback changes for 8 s on a worker thread, print what arrives, then unsubscribe.
                val th = HandlerThread("budsfix-test").apply { start() }
                val h = Handler(th.looper)
                val am = context?.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager?
                val cb = object : android.media.AudioManager.AudioPlaybackCallback() {
                    override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) {
                        println("playback change: ${configs?.size ?: 0} players at ${SystemClock.uptimeMillis()}")
                    }
                }
                timed("subscribe to playback changes") { try { am?.registerAudioPlaybackCallback(cb, h); am != null } catch (e: Throwable) { "failed: $e" } }
                SystemClock.sleep(8_000)
                timed("unsubscribe") { try { am?.unregisterAudioPlaybackCallback(cb); true } catch (e: Throwable) { "failed: $e" } }
                System.out.flush(); System.exit(0)
            }
            if (args.firstOrNull() == "test-bt-crash") {
                Looper.prepareMainLooper()
                val t0 = SystemClock.uptimeMillis()
                val r = runBounded(listOf("/system/bin/dumpsys", "bluetooth_manager"), BT_DUMP_CAP_BYTES, LOG_DEADLINE_MS)
                println("Bluetooth report: ${r.text.length} characters, ended by ${r.ended}, in ${SystemClock.uptimeMillis() - t0} ms")
                println("crash times this boot: ${btCrashTimes(r.text)}")
                println("saved state: ${try { BT_CRASH_SEEN_FILE.readText().trim() } catch (_: Throwable) { "none" }}; boot id now ${bootId().take(8)}")
                val t1 = SystemClock.uptimeMillis()
                val since = (System.currentTimeMillis() - BT_CRASH_LOG_BEFORE_MS) / 1000.0
                val logs = runBounded(listOf("/system/bin/logcat", "-d", "-b", "main,system,crash", "-v", "threadtime",
                    "-T", String.format(Locale.US, "%.3f", since)), BT_CRASH_LOG_CAP_BYTES, BT_CRASH_LOG_DEADLINE_MS)
                println("a record of the last ${BT_CRASH_LOG_BEFORE_MS / 60_000} minutes of log would hold ${logs.text.length} characters (ended by ${logs.ended}, ${SystemClock.uptimeMillis() - t1} ms); nothing written")
                // The same compression the recorder uses, in memory only.
                val t2 = SystemClock.uptimeMillis()
                val packed = ByteArrayOutputStream()
                java.util.zip.GZIPOutputStream(packed).bufferedWriter(Charsets.UTF_8).use { it.write(logs.text) }
                val back = java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(packed.toByteArray())).bufferedReader(Charsets.UTF_8).use { it.readText() }
                println("compressed it would take ${packed.size()} bytes (${SystemClock.uptimeMillis() - t2} ms); read back ${if (back == logs.text) "identical" else "DIFFERENT"}; folder limit ${BT_CRASH_DIR_CAP_BYTES / 1024 / 1024} MB")
                System.out.flush(); System.exit(0)
            }
            if (args.firstOrNull() == "test-vantage-links") {
                Looper.prepareMainLooper()
                try { Class.forName("android.app.ActivityThread").getMethod("initializeMainlineModules").invoke(null) } catch (_: Throwable) {}
                println("adapter: way ${shellAdapter()}")
                val bm = context?.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager?
                val t0 = SystemClock.uptimeMillis()
                val connected = try { bm?.getConnectedDevices(7) } catch (e: Throwable) { println("getConnectedDevices failed: $e"); null }
                println("LE (GATT) connected devices: ${connected?.size} in ${SystemClock.uptimeMillis() - t0} ms")
                connected?.forEach { println("  ..${it.address.takeLast(5)} bonded=${it.bondState == BluetoothDevice.BOND_BONDED} pixelBuds=${isPixelBuds(it)}") }
                val t1 = SystemClock.uptimeMillis()
                val r = runBounded(listOf("/system/bin/dumpsys", "bluetooth_manager"), BT_DUMP_CAP_BYTES, LOG_DEADLINE_MS)
                println("Bluetooth report: ${r.text.length} chars, ended by ${r.ended}, in ${SystemClock.uptimeMillis() - t1} ms")
                connected?.filter { it.bondState != BluetoothDevice.BOND_BONDED }?.forEach { d ->
                    val tail = d.address.takeLast(5).lowercase(Locale.US)
                    val line = r.text.lineSequence().filter { it.contains("stack::gatt") && it.contains("xx:xx:xx:xx:$tail, BT_TRANSPORT_LE, state:") }.lastOrNull()
                    println("  ..${d.address.takeLast(5)} last record: ${line?.substringAfter("stack::gatt")?.trim()?.take(160)}")
                }
                System.out.flush(); System.exit(0)
            }
            if (args.firstOrNull() == "test-classic-lines") {
                // Changes nothing: reads the last 15 minutes of the main log (bounded) and prints the Classic events
                // the live fix would see for the Pixel Buds, and how long the Pixel Buds app held its connection.
                Looper.prepareMainLooper()
                try { Class.forName("android.app.ActivityThread").getMethod("initializeMainlineModules").invoke(null) } catch (_: Throwable) {}
                println("adapter: way ${shellAdapter()}")
                val d = adapter.bondedDevices.firstOrNull { isPixelBuds(it) }
                val app = uidOf(PIXEL_BUDS_APP)
                if (d == null || app == null) { println("no Pixel Buds or no Pixel Buds app"); System.exit(0) }
                val since = (System.currentTimeMillis() - 15 * 60_000L) / 1000.0
                val r = runBounded(listOf("/system/bin/logcat", "-d", "-b", "main", "-v", "epoch", "-T", String.format(Locale.US, "%.3f", since)),
                    BT_CRASH_LOG_CAP_BYTES, 30_000L)
                println("log read: ${r.text.length} characters, ended by ${r.ended}")
                val names = mapOf('A' to "Classic connection try", 'U' to "Classic link up", 'D' to "Classic link down", 'R' to "RFCOMM connected", 'C' to "RFCOMM closed")
                var heldAt = 0.0; var heldTotal = 0.0; var n = 0
                for (line in r.text.lines()) {
                    val (k, uid) = classicParse(line, d!!) ?: continue
                    val t = line.trim().substringBefore(' ').toDoubleOrNull() ?: continue
                    val who = when (uid) { -1 -> ""; app -> " (Pixel Buds app)"; else -> " (uid $uid)" }
                    println(String.format(Locale.US, "%s  %s%s", SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date((t * 1000).toLong())), names[k], who))
                    n++
                    if (k == 'R' && uid == app && heldAt == 0.0) heldAt = t
                    if ((k == 'C' && uid == app || k == 'D') && heldAt > 0.0) { heldTotal += t - heldAt; heldAt = 0.0 }
                }
                println(String.format(Locale.US, "%d events; the Pixel Buds app held its Classic connection for %.1f s in these 15 minutes%s (with or without audio)", n, heldTotal, if (heldAt > 0.0) " and still holds it" else ""))
                System.out.flush(); System.exit(0)
            }
            if (args.firstOrNull() == "test-mark") {
                Looper.prepareMainLooper()
                val uid = uidOf(PIXEL_BUDS_APP)
                println("Pixel Buds app uid: $uid; stopped mark in user ${uid?.div(100_000)}: ${uid?.let { isStopped(it / 100_000) }}")
                fun has(c: Class<*>, n: String, vararg t: Class<*>?) = try { c.getMethod(n, *t); true } catch (e: Throwable) { false }
                println("setPackageStoppedState: ${has(ipm().javaClass, "setPackageStoppedState", String::class.java, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)}; " +
                    "stopAppForUser: ${has(Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!.javaClass, "stopAppForUser", String::class.java, Int::class.javaPrimitiveType)}; " +
                    "disconnectAcl: ${has(BluetoothDevice::class.java, "disconnectAcl", Int::class.javaPrimitiveType)}")
                System.out.flush(); System.exit(0)
            }
            if (args.firstOrNull() == "test-knock") { HEALTH_FILE = File("$DIR/test-health.txt"); testKnock(); System.exit(0) }
            if (args.firstOrNull() == "test-popup-limit") { testPopupLimit(); System.exit(0) }
            if (args.firstOrNull() == "resume-stream") {
                // Run by budsfix.sh when a helper stopped or ended: resumes the earbuds' stream if it was left
                // suspended. "main" leaves a running test's own mark alone.
                StreamGuard.resumeLeftover(::log, keepTrying = false, testMarkToo = args.getOrNull(1) != "main")
                // A helper stopped inside the Classic link fix's short window may have left the Pixel Buds app stopped.
                try { healStoppedMark() } catch (_: Throwable) {}
                System.exit(0)
            }
            if (args.firstOrNull() == "test-stream-guard") {
                // Runs only the stream guard for N seconds (default 45), logging to the terminal, then resumes the
                // stream if it is suspended and exits. Uses the test health file.
                HEALTH_FILE = File("$DIR/test-health.txt")
                Looper.prepareMainLooper()
                try { Class.forName("android.app.ActivityThread").getMethod("initializeMainlineModules").invoke(null) } catch (_: Throwable) {}
                shellAdapter()
                val secs = args.getOrNull(1)?.toLongOrNull() ?: 45L
                context?.let { StreamGuard.start(it, adapter, ::log, ::health, testMark = true) } ?: run { println("no system context"); System.exit(1) }
                StreamGuard.consumersReady()
                Thread({ SystemClock.sleep(secs * 1000); StreamGuard.stopForTest(); log("test-stream-guard: done"); System.exit(0) }, "test-end").start()
                Looper.loop()
            }
            if (args.firstOrNull() == "test-imitate-unknown") { testImitateUnknown(); System.exit(0) }
            if (args.firstOrNull() == "test-rearm-force") {
                testForce = true
                REARM_FILE = File("$DIR/test-le-audio-rearm.txt")
                HEALTH_FILE = File("$DIR/test-health.txt")
                VERSIONS_FILE = File("$DIR/test-versions.txt")
                LAST_REAL_FILE = File("$DIR/test-last-real.txt")
                try { REARM_FILE.writeText("none\n") } catch (_: Throwable) {}
                runRearmTest()
            }
            run()
        } catch (e: Throwable) {
            // Exit at once: Android's own crash handler can stall in an app_process program.
            val why = "$e${e.cause?.let { " / $it" } ?: ""}"
            hardHaltIn(8_000L, 1)
            try { StreamGuard.releaseForExit() } catch (_: Throwable) {}
            health("start", "attention", "the helper could not start on this Android version: $why")
            log("stopping after an error: $why")
            System.exit(1)
        }
    }

    private fun run() {
        // The start itself is watched too: opening Bluetooth and the module setup run before the worker's watchdog.
        // If the helper has not reached "helper started" within 2 minutes, it ends so the supervisor starts it again.
        Thread({
            SystemClock.sleep(120_000L)
            if (!startDone) {
                hardHaltIn(8_000L, 7)
                try { StreamGuard.releaseForExit() } catch (_: Throwable) {}
                log("the helper's start has not finished within 2 minutes; exiting so the supervisor starts a fresh helper")
                Runtime.getRuntime().halt(7)
            }
        }, "budsfix-start-watchdog").apply { isDaemon = true; start() }
        // First thing, needing nothing else: a stream a stopped helper or a killed test run left suspended is resumed.
        try { StreamGuard.resumeLeftover(::log, keepTrying = true, healthf = ::health) } catch (e: Throwable) { log("stream guard: the leftover check failed: $e") }
        Looper.prepareMainLooper()
        try {
            Class.forName("android.app.ActivityThread").getMethod("initializeMainlineModules").invoke(null)
        } catch (e: Throwable) {
            // Needed on Android 17 so Bluetooth's module can be reached. If an update removes it, say so
            // and try anyway: the adapter step below proves whether Bluetooth still opens.
            health("modules", "info", "Android's module setup call is not available on this version ($e)")
        }
        val way = shellAdapter()
        health("start", "ok", "opened Bluetooth as the adb shell user (way $way of 4)")
        try { getMeta; setMeta; isConnected } catch (e: Throwable) {
            health("battery-api", "attention", "this Android version lacks a Bluetooth call the battery fix needs ($e)")
        }
        watchBluetoothManager()
        listenerClass = Class.forName("android.bluetooth.BluetoothAdapter\$OnMetadataChangedListener")
        try { addListener; removeListener } catch (e: Throwable) {
            health("battery-api", "attention", "this Android version lacks a Bluetooth call the battery fix needs to notice battery changes ($e)")
        }
        val thread = HandlerThread("budsfix").apply { start() }
        worker = SafeHandler(thread.looper)
        startWatchdog()
        startDone = true
        log("helper started (pid ${android.os.Process.myPid()}, Android ${android.os.Build.VERSION.RELEASE})")
        startMarkWatchdog()
        // The buds and the Pixel Buds app's uid are known before the log watch starts, so its first lines count.
        try {
            classicBuds = call { adapter.bondedDevices }?.firstOrNull { isPixelBuds(it) }
            if (classicBuds != null && hasLeAudio() == true) appUidLive = uidOf(PIXEL_BUDS_APP) ?: -1
        } catch (_: Throwable) {}
        StreamGuard.lineHooks += ::onClassicLine
        context?.let { StreamGuard.start(it, adapter, ::log, ::health, btIdentity = { bluetoothProcess()?.id }) }
            ?: health("stream-guard", "attention", "the stream guard cannot start without a system context")
        context?.let { ctx -> ReconnectAssist.start(ctx, adapter, ::log, ::health, { f -> call(f) }) { ms, f ->
            worker.postDelayed({ try { f() } catch (e: Throwable) { log("reconnect assist check failed: $e") } }, ms) } }
        StreamGuard.lineHooks += ::onReportLine
        context?.let { ctx -> HandleGuard.start(ctx, adapter, ::log, ::health, { f -> call(f) },
            { ms, f -> worker.postDelayed({ try { f() } catch (e: Throwable) { log("handle guard check failed: $e") } }, ms) },
            { cmd, cap, ms -> runBounded(cmd, cap, ms).let { it.text to it.ended } },
            { bluetoothProcess()?.let { HandleGuard.Bt(it.pid, it.id, cmdline(it.pid) ?: "") } },
            { watched.values.any { isPixelBuds(it.device) && connected(it.device) } },
            { (call { adapter.bondedDevices } ?: emptySet()).any { isPhoneOrComputer(it) && linkUpOrNull(it, 1) != false } },
            { endForFreshStart() }) }
        // The log watch starts reading only now, so the reconnect assist sees every line, the replayed ones too.
        StreamGuard.consumersReady()
        MediaFreezeGuard.start(::log, ::health) { cmd, cap, ms -> runBounded(cmd, cap, ms).let { it.text to it.ended } }
        PicturesGuard.start(::log, ::health) { cmd, cap, ms -> runBounded(cmd, cap, ms).let { it.text to it.ended } }
        // On the worker, so its heartbeat covers these calls too.
        worker.post { healStoppedMark(); checkVersions(); checkPermission() }
        lastBtCrashCheck = SystemClock.elapsedRealtime() // only the check 15 s from now runs at start
        worker.post(::rescan)
        worker.postDelayed(::guard, GUARD_IDLE_EVERY_MS)
        worker.post { registerPlaybackWatch() }
        worker.postDelayed({ checkBtCrashes() }, 15_000)
        Looper.loop()
    }

    /** Records the system build and the Bluetooth and Play services versions, and notes any update. */
    private fun checkVersions(atStart: Boolean = true) {
        val now = listOf(
            "system build" to android.os.Build.FINGERPRINT,
            "Bluetooth" to (versionOf("com.google.android.bluetooth") ?: versionOf("com.android.bluetooth") ?: "unknown"),
            "Google Play services" to (versionOf("com.google.android.gms") ?: "unknown"))
        val text = now.joinToString("\n") { "${it.first}: ${it.second}" }
        health("versions", "info", now.joinToString("; ") { "${it.first} ${it.second}" })
        val before = try { VERSIONS_FILE.readText().trim() } catch (_: Throwable) { "" }
        if (before == text) return
        if (before.isNotEmpty()) {
            val old = before.lines().associate { it.substringBefore(": ") to it.substringAfter(": ") }
            val changes = now.filter { old[it.first] != null && old[it.first] != it.second }
                .joinToString("; ") { "${it.first} was ${old[it.first]} and is now ${it.second}" }
            if (changes.isNotEmpty()) {
                updateNote = changes
                val since = if (atStart) "the last start" else "the last check"
                log("an update was installed since $since: $changes. Checking that everything still works.")
                health("update", "info", "an update was installed (noticed at ${now()}): $changes")
            }
        }
        try { VERSIONS_FILE.writeText("$text\n") } catch (e: Throwable) { log("could not save the versions: $e") }
    }

    private fun versionOf(pkg: String): String? = try {
        @Suppress("DEPRECATION")
        val pi = context!!.packageManager.getPackageInfo(pkg, 0)
        "${pi.versionName} (${pi.longVersionCode})"
    } catch (_: Throwable) { null }

    /** The battery fix needs Android's Bluetooth privileges for the adb shell user. */
    private fun checkPermission() {
        val perm = "android.permission.BLUETOOTH_PRIVILEGED"
        val granted = try {
            context!!.checkPermission(perm, android.os.Process.myPid(), android.os.Process.myUid()) == PackageManager.PERMISSION_GRANTED
        } catch (e: Throwable) {
            health("permission", "info", "could not check the adb shell user's Bluetooth privileges ($e)")
            return
        }
        if (granted) health("permission", "ok", "the adb shell user has Android's Bluetooth privileges")
        else health("permission", "attention", "the adb shell user no longer has Android's Bluetooth privileges, so the stored battery values cannot be corrected")
    }

    /** A Bluetooth adapter object that presents the adb shell user's identity. Returns which way worked. */
    private fun shellAdapter(): Int {
        val shell = AttributionSource.Builder(android.os.Process.myUid()).setPackageName("com.android.shell").build()
        val ctx = try { ShellContext(systemContext(), shell) } catch (e: Throwable) {
            health("context", "attention", "could not create a system context on this version ($e); the LE Audio step needs it")
            null
        }
        context = ctx
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "bluetooth_manager") as IBinder? ?: error("the Bluetooth manager service is not running")
        val mgrClass = Class.forName("android.bluetooth.IBluetoothManager")
        val mgr = Class.forName("android.bluetooth.IBluetoothManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        val tries = listOf<() -> Any?>(
            { BluetoothAdapter::class.java.getDeclaredConstructor(mgrClass, Context::class.java, AttributionSource::class.java)
                .apply { isAccessible = true }.newInstance(mgr, ctx ?: error("no context"), shell) },
            { BluetoothAdapter::class.java.getDeclaredConstructor(mgrClass, AttributionSource::class.java)
                .apply { isAccessible = true }.newInstance(mgr, shell) },
            { BluetoothAdapter::class.java.getDeclaredMethod("createAdapter", AttributionSource::class.java)
                .apply { isAccessible = true }.invoke(null, shell) },
            { BluetoothAdapter::class.java.getDeclaredMethod("createAdapter", Context::class.java)
                .apply { isAccessible = true }.invoke(null, ctx ?: error("no context")) },
        )
        for ((i, t) in tries.withIndex()) {
            val a = try { t() } catch (_: Throwable) { null }
            if (a is BluetoothAdapter) { adapter = a; return i + 1 }
        }
        error("no way to open the Bluetooth adapter on this Android version")
    }

    private fun systemContext(): Context {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        at.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
        at.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
        return at.getDeclaredMethod("getSystemContext").apply { isAccessible = true }.invoke(thread) as Context
    }

    private class ShellContext(base: Context, private val source: AttributionSource) : ContextWrapper(base) {
        override fun getPackageName() = "com.android.shell"
        override fun getOpPackageName() = "com.android.shell"
        override fun getAttributionSource() = source
        override fun getApplicationContext() = this
    }

    /** Runs one Bluetooth call under the watchdog. */
    private fun <T> call(block: () -> T): T {
        val t = Thread.currentThread()
        // A call inside a call keeps the outer start time, so the outer call's full length is watched.
        val outer = callStarts.putIfAbsent(t, SystemClock.uptimeMillis())
        try {
            return block()
        } finally {
            if (outer == null) callStarts.remove(t)
        }
    }

    /** uptime of the worker's last heartbeat; the watchdog ends the helper if the worker stops for WORKER_STALL_MS. */
    @Volatile private var workerAlive = 0L
    private const val WORKER_STALL_MS = 120_000L

    /** Ends the helper after [ms] whatever else happens, so no exit path can hang (a stuck write, release or exit). */
    private fun hardHaltIn(ms: Long, code: Int) {
        Thread({ SystemClock.sleep(ms); Runtime.getRuntime().halt(code) }, "budsfix-halt").apply { isDaemon = true; start() }
    }

    @Volatile private var startDone = false

    private fun startWatchdog() {
        workerAlive = SystemClock.uptimeMillis()
        Thread({
            while (true) {
                SystemClock.sleep(2_000)
                val now = SystemClock.uptimeMillis()
                worker.post { workerAlive = SystemClock.uptimeMillis() }
                val why = when {
                    callStarts.values.any { now - it > STALL_MS } -> "a Bluetooth call has not returned for ${STALL_MS / 1000} s"
                    now - workerAlive > WORKER_STALL_MS -> "the helper's worker has not run for ${WORKER_STALL_MS / 1000} s"
                    else -> null
                } ?: continue
                // A hard limit first, so neither a stuck log write nor the release can keep the helper from ending.
                hardHaltIn(8_000L, 4)
                if (!testForce) try { StreamGuard.releaseForExit() } catch (_: Throwable) {}
                log("$why; exiting so the supervisor starts a fresh helper")
                Runtime.getRuntime().halt(4)
            }
        }, "budsfix-watchdog").apply { isDaemon = true }.start()
    }

    /**
     * If Android's system server restarts, the Bluetooth manager binder this helper holds dies and nothing would work
     * any more while the helper kept running: end the helper then, so the supervisor starts a fresh one.
     */
    private fun watchBluetoothManager() {
        try {
            val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                .invoke(null, "bluetooth_manager") as android.os.IBinder?
            b?.linkToDeath({
                hardHaltIn(8_000L, 6)
                try { StreamGuard.releaseForExit() } catch (_: Throwable) {}
                log("Android's Bluetooth manager service ended (the system server restarted); exiting so a fresh helper starts")
                Runtime.getRuntime().halt(6)
            }, 0)
        } catch (e: Throwable) { log("could not watch the Bluetooth manager service: $e") }
    }

    // Resolved on first use, so a missing method cannot stop every mode of the helper (resume-stream included).
    private val getMeta by lazy { BluetoothDevice::class.java.getMethod("getMetadata", Int::class.javaPrimitiveType) }
    private val setMeta by lazy { BluetoothDevice::class.java.getMethod("setMetadata", Int::class.javaPrimitiveType, ByteArray::class.java) }

    private fun get(d: BluetoothDevice, key: Int): String? =
        call { (getMeta.invoke(d, key) as ByteArray?)?.toString(Charsets.UTF_8) }

    private fun set(d: BluetoothDevice, key: Int, value: String): Boolean =
        call { setMeta.invoke(d, key, value.toByteArray(Charsets.UTF_8)) as Boolean }

    private fun level(v: String?): Int = v?.trim()?.toIntOrNull() ?: -1

    private val isConnected by lazy { BluetoothDevice::class.java.getMethod("isConnected") }
    private fun connected(d: BluetoothDevice): Boolean = try { call { isConnected.invoke(d) as Boolean } } catch (_: Throwable) { false }

    private fun isPixelBuds(d: BluetoothDevice): Boolean {
        if ((call { d.name } ?: "").contains("Pixel Buds")) return true
        if (d.address in notPixelBuds) return false
        val model = try { get(d, MODEL_NAME) } catch (_: Throwable) { null }
        if ((model ?: "").contains("Pixel Buds")) return true
        // Unpaired LE devices use changing addresses: keep the set small.
        if (notPixelBuds.size >= 500) notPixelBuds.clear()
        notPixelBuds += d.address
        return false
    }

    private fun isPhoneOrComputer(d: BluetoothDevice): Boolean = when (call { d.bluetoothClass }?.majorDeviceClass) {
        android.bluetooth.BluetoothClass.Device.Major.PHONE, android.bluetooth.BluetoothClass.Device.Major.COMPUTER -> true
        else -> false
    }

    /** Ends this helper so that the supervisor starts a fresh one, whose listeners belong to the running Bluetooth. */
    private fun endForFreshStart() {
        hardHaltIn(8_000L, 3)
        try { StreamGuard.releaseForExit() } catch (_: Throwable) {}
        System.exit(3)
    }

    /**
     * Deaf check (2026-12-24). On the Lenovo Tab P12 the helper heard no battery change from 2026-12-18 06:16 until a
     * Bluetooth restart five days later, while its health said "watching". Lenovo's Bluetooth app removes EVERY app's
     * listener for a device when any app takes its own off (AdapterService.unregisterMetadataListener ends with
     * mMetadataListeners.remove(device)), and Lenovo's Settings does that whenever the rows of its Bluetooth page go
     * away. Nothing tells the helper.
     *
     * Every 30 seconds the stored values are compared with what the listener last delivered (ListenerHealth). When a
     * missed change is proven, the helper registers a NEW listener and then takes its old one off. Read in the
     * tablet's own framework: BluetoothAdapter.addOnMetadataChangedListener asks the Bluetooth app to register at every
     * add, and removeOnMetadataChangedListener asks it to unregister only when this app's own list for the device
     * becomes empty. With the new listener added first the list never becomes empty, so the helper never causes the
     * very wipe it suffers from, and no other app's listener is touched. The helper keeps running.
     */
    private fun listenerCheck() {
        for (w in watched.values.toList()) {
            val d = w.device
            val h = w.health
            val stored = try { storedNow(d) } catch (_: Throwable) { continue } // a failed read proves nothing
            val missedSince = h.lastEqualElapsed
            val lost = h.check(stored, SystemClock.elapsedRealtime())
            if (lost.isEmpty()) { listenerLine(w, false); continue }
            if (!h.takeAttempt(System.currentTimeMillis())) { listenerLine(w, true); continue }
            if (relisten(w)) {
                log("battery changes of ${d.name} had stopped reaching this helper (${lost.size} stored value(s) changed without a word, " +
                    "${heardText(h)}); it listens again now, without a restart")
                listenerLine(w, false)
                evaluate(w, missedSince)
            } else {
                log("battery changes of ${d.name} do not reach this helper, and listening again did not work this time (${heardText(h)})")
                listenerLine(w, true)
            }
        }
    }

    /** Registers a new listener for [w] and then takes the old one off. False when Android refused the new one; then nothing was taken off. */
    private fun relisten(w: Watched): Boolean {
        val d = w.device
        val fresh = newListener()
        val ok = try { call { addListener.invoke(adapter, d, Executor { it.run() }, fresh) as Boolean } } catch (e: Throwable) { log("listening again failed: $e"); false }
        if (!ok) return false
        val old = w.listener
        w.listener = fresh
        w.registered = true
        w.health.registered(try { storedNow(d) } catch (_: Throwable) { null }, SystemClock.elapsedRealtime(), again = true)
        try {
            call { removeListener.invoke(adapter, d, old) }
        } catch (e: Throwable) {
            // Two listeners of this helper would now get every change. A fresh helper has exactly one.
            log("the old listener could not be taken off ($e); exiting so a fresh helper starts with one listener")
            endForFreshStart()
        }
        return true
    }

    private fun heardText(h: ListenerHealth) = if (h.lastHeardWall == 0L) "no change heard yet since this helper started"
        else "last change heard at ${SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(h.lastHeardWall))}"

    /** The status line of one headset's listener. [missing] means that changes do not arrive and no new listener could be registered now. */
    private fun listenerLine(w: Watched, missing: Boolean) {
        val d = w.device
        val h = w.health
        val item = "buds-${d.address}"
        when {
            h.switchedOff() -> health(item, "attention", "watching the battery values of ${d.name}, but the check that notices a lost listener " +
                "misfired ${h.falseAlarms} times and is off until this helper starts again (${heardText(h)})")
            missing -> health(item, "attention", "battery changes of ${d.name} do not reach this helper right now; it tries to listen again at " +
                "the next check that is allowed (${h.attemptsInLastHour(System.currentTimeMillis())} tries in the last hour, ${heardText(h)})")
            !w.registered -> {} // Android refused the listener: the line that watch() wrote stays
            h.relistensUnheard >= 3 -> health(item, "attention", "the battery changes of ${d.name} were missed ${h.relistensUnheard} times in a row although this " +
                "helper listened again each time (${heardText(h)}); after an update the battery fix may no longer hear them")
            else -> health(item, "ok", "watching the battery values of ${d.name} (${heardText(h)}" +
                (if (h.relistens > 0) "; listener brought back ${h.relistens} time(s) since this helper started" else "") + ")")
        }
    }

    /** Finds paired Fast Pair true wireless headsets and listens to each one. Repeats every 30 seconds. */
    private fun rescan() {
        try {
            if (call { adapter.state } != BluetoothAdapter.STATE_ON) {
                // During its own restart the handle guard waits for Bluetooth and then ends this helper itself.
                if (watched.isNotEmpty() && !HandleGuard.restarting) {
                    // Bluetooth went off: its listeners are gone. A fresh helper registers again.
                    log("Bluetooth is off; exiting so a fresh helper starts when it is back on")
                    endForFreshStart()
                }
                health("bluetooth", "info", "Bluetooth is off; the checks continue when it is on")
            } else {
                health("bluetooth", "info", "Bluetooth is on")
                val bonded = call { adapter.bondedDevices } ?: emptySet()
                var pixelBuds = 0
                for (d in bonded) {
                    val pixel = isPixelBuds(d)
                    if (pixel) { pixelBuds++; ReconnectAssist.know(d) }
                    if (watched.containsKey(d.address)) continue
                    if (get(d, UNTETHERED) != "true") {
                        if (pixel) health("buds-${d.address}", "attention", "${d.name} are paired, but Fast Pair has not marked them as true " +
                            "wireless earbuds, so the battery fix cannot watch them")
                        continue
                    }
                    // Its own try block: a listener that an update broke must not stop the other steps of this check.
                    try { watch(d) } catch (e: Throwable) {
                        logError("watch", "watching ${d.name} failed: $e")
                        health("buds-${d.address}", "attention", "the battery changes of ${d.name} cannot be watched (${e.cause ?: e}); after an update the battery fix may no longer work")
                    }
                }
                if (pixelBuds == 0) health("buds", "info", "no Pixel Buds are paired with this device")
                else health("buds", "ok", "$pixelBuds Pixel Buds paired")
                var changed = false
                for (w in watched.values) if (w.connectedSinceReal) {
                    if (connected(w.device)) w.checkedAt = SystemClock.elapsedRealtime() else w.connectedSinceReal = false
                    changed = true
                }
                if (changed) saveReadings()
                listenerCheck()
                val gone = watched.keys - bonded.map { it.address }.toSet()
                for (a in gone) { watched.remove(a)?.let { retired[a] = it.listener }; healthRemove("buds-$a"); log("$a is no longer paired") }
                maybeRearm()
                keepWirelessDebugging()
                vantageLinkCheck()
                if (SystemClock.elapsedRealtime() - lastBtCrashCheck >= BT_CRASH_CHECK_EVERY_MS) checkBtCrashes()
                if (!firstCheckDone) {
                    firstCheckDone = true
                    val problems = synchronized(this) { health.values.count { it.first == "attention" } }
                    val summary = if (problems == 0) "all checks passed" else "$problems item(s) need attention"
                    log("self-check: $summary" + (updateNote?.let { " (after the update)" } ?: ""))
                }
            }
        } catch (e: Throwable) {
            logError("rescan", "rescan failed: $e")
        }
        try { HandleGuard.tick() } catch (e: Throwable) { logError("handles", "handle guard check failed: $e") }
        worker.postDelayed(::rescan, RESCAN_MS)
    }

    private val addListener by lazy { BluetoothAdapter::class.java.getMethod("addOnMetadataChangedListener",
        BluetoothDevice::class.java, Executor::class.java, listenerClass) }
    private val removeListener by lazy { BluetoothAdapter::class.java.getMethod("removeOnMetadataChangedListener",
        BluetoothDevice::class.java, listenerClass) }

    /** A new listener object. Every one of them hands a watched change to the worker. */
    private fun newListener(): Any = Proxy.newProxyInstance(listenerClass.classLoader, arrayOf(listenerClass)) { proxy, method, a ->
        when (method.name) {
            "onMetadataChanged" -> {
                val key = a[1] as Int
                if (key in WATCHED) {
                    val value = (a[2] as ByteArray?)?.toString(Charsets.UTF_8) ?: ""
                    val addr = (a[0] as BluetoothDevice).address
                    worker.post { onChanged(addr, key, value) }
                }
                null
            }
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === a[0]
            "toString" -> "BudsFixListener"
            else -> null
        }
    }

    /**
     * The listeners of headsets that are no longer paired. Android keeps them in this process's list, so when the same
     * headset is paired again, the old one is taken off after the new one was accepted. Otherwise every change would
     * arrive twice. Worker only.
     */
    private val retired = HashMap<String, Any>()

    /**
     * The stored value of every watched key, with "" for a key that has none. Android answers "nothing" for all of them
     * when Bluetooth is away, so that counts as a failed read.
     */
    private fun storedNow(d: BluetoothDevice): Map<Int, String> = WATCHED.associateWith { get(d, it) ?: "" }
        .also { m -> check(m.values.any { it.isNotEmpty() }) { "no stored value could be read" } }

    private fun watch(d: BluetoothDevice) {
        val listener = newListener()
        val ok = call { addListener.invoke(adapter, d, Executor { it.run() }, listener) as Boolean }
        if (ok) retired.remove(d.address)?.let { old ->
            try { call { removeListener.invoke(adapter, d, old) } } catch (e: Throwable) { log("the listener from before the new pairing could not be taken off ($e)") }
        }
        val w = Watched(d, listener)
        w.registered = ok
        // What is stored at this moment counts as delivered: the deaf check compares later stored values with it.
        // It is read AFTER the registration, so a change in between is delivered and handled as always.
        w.health.registered(try { storedNow(d) } catch (_: Throwable) { null }, SystemClock.elapsedRealtime(), again = false)
        watched[d.address] = w
        restoreReading(w)
        log("watching ${d.name} (${d.address.takeLast(5)}): listener ${if (ok) "registered" else "NOT registered"}; " +
            "stored now ${describe(d)}")
        if (ok) health("buds-${d.address}", "ok", "watching the battery values of ${d.name}")
        else health("buds-${d.address}", "attention", "Android refused to report battery changes of ${d.name}, so the battery fix cannot work")
    }

    private fun describe(d: BluetoothDevice) =
        "L=${get(d, LEFT)}/${get(d, LEFT_CHARGING)} R=${get(d, RIGHT)}/${get(d, RIGHT_CHARGING)} C=${get(d, CASE)}/${get(d, CASE_CHARGING)}"

    private fun onChanged(addr: String, key: Int, value: String) {
        val w = watched[addr] ?: return
        if (!w.health.delivered(key, value, System.currentTimeMillis(), SystemClock.elapsedRealtime())) return // the same change delivered twice
        val expected = w.pending[key]
        if (expected != null && expected == value) {
            w.pending.remove(key) // the echo of our own write
            return
        }
        w.batch += key
        // Wait until Fast Pair has finished writing this batch, then look at the whole picture.
        worker.removeCallbacksAndMessages(w)
        worker.postAtTime({ evaluate(w) }, w, SystemClock.uptimeMillis() + SETTLE_MS)
    }

    /**
     * @param missedSince -1 in the normal case: Fast Pair just wrote, and the listener delivered it. Otherwise this is
     * the catch up after a lost listener, and the value is the elapsed time of the last check that had found nothing
     * new, which is the earliest moment at which the stored values can have been written. A catch up is not a
     * sighting of the buds, and a stored reading is never taken as "just reported".
     */
    private fun evaluate(w: Watched, missedSince: Long = -1L) {
        try {
            val catchUp = missedSince >= 0
            val d = w.device
            val keys = if (catchUp) emptySet() else w.batch.toSet().also { w.batch.clear() }
            val l = get(d, LEFT); val r = get(d, RIGHT); val c = get(d, CASE)
            val lc = get(d, LEFT_CHARGING); val rc = get(d, RIGHT_CHARGING)
            // Fast Pair just saw the buds' broadcast: they are out and in range. Connect them here if they should be.
            // "In the case" only counts with a real level: Fast Pair also writes charging=true in its "both buds unknown" state.
            if (isPixelBuds(d) && !catchUp) try { ReconnectAssist.seen(d, (level(l) in 0..100 && lc == "true") || (level(r) in 0..100 && rc == "true")) } catch (e: Throwable) { log("reconnect assist failed: $e") }
            if (level(l) in 0..100 && level(r) in 0..100) {
                // A real reading: leave it exactly as Fast Pair wrote it. If Fast Pair just wrote the
                // buds' values, it is the latest real reading.
                if (catchUp) {
                    // It was stored while nothing was delivered. When it was reported is only known as "after the last
                    // check that found nothing new", so it gets that time and is never taken as fresher than it can be.
                    val known = w.lastReal
                    val lcv = lc ?: "false"
                    val rcv = rc ?: "false"
                    if (known == null || known.left != l || known.right != r || known.leftCharging != lcv || known.rightCharging != rcv) {
                        val nowElapsed = SystemClock.elapsedRealtime()
                        val gap = nowElapsed - missedSince
                        w.lastReal = Reading(l!!, lcv, r!!, rcv, missedSince)
                        // Only when both checks ran on time was there at most one check in between, as in normal use.
                        w.connectedSinceReal = gap <= 2 * RESCAN_MS + 15_000L && connected(d)
                        if (w.connectedSinceReal) w.checkedAt = nowElapsed
                        saveReadings()
                        lastReportWall = maxOf(lastReportWall, System.currentTimeMillis() - gap)
                        log("caught up: a real reading L=$l% R=$r% (charging $lcv/$rcv) was stored while no change reached this helper, at most ${gap / 1000} s ago")
                    }
                } else if (keys.any { it == LEFT || it == RIGHT || it == LEFT_CHARGING || it == RIGHT_CHARGING }) {
                    w.lastReal = Reading(l!!, lc ?: "false", r!!, rc ?: "false", SystemClock.elapsedRealtime())
                    w.connectedSinceReal = connected(d)
                    w.checkedAt = SystemClock.elapsedRealtime()
                    saveReadings()
                    lastReportWall = maxOf(lastReportWall, System.currentTimeMillis())
                }
                return
            }
            val badPattern = level(l) == -1 && level(r) == -1 && lc == "true" && rc == "true" && level(c) in 0..100
            if (!badPattern) return // genuinely unknown or partial: leave it alone
            recordEvidence(d, "Fast Pair stored the buds as unknown with the case at $c%")
            // Safety net: the guard did not prevent this one (for example audio from another device). Make the
            // buds report now.
            if (isPixelBuds(d) && connected(d) && !NO_GUARD_FILE.exists()) {
                val nowWall = System.currentTimeMillis()
                val sinceReport = if (lastReportWall > 0) nowWall - lastReportWall else -1L
                // Google normally keeps the buds' levels for 2 minutes after a report. When Fast Pair shows them as
                // unknown sooner, say so while it lasts. Seen three times in December 2026 (after 1, 16 and 64 s),
                // each time seconds after Play services had reconnected its stream; on the Tab P12 it also logged
                // "non-BATT advertisement upgrades to BATT advertisement" before storing the "unknown" broadcast. The
                // pop-up kept all three levels twice and showed only the case for under 30 s once, so the text says
                // only what the helper saw. It ends when the buds report again or are put away (see popupLimitEnd).
                if (!NO_GUARD_FILE.exists() && sinceReport in 0 until 112_000) {
                    popupLimitAt = nowWall
                    health("popup-limit", "attention", "Fast Pair showed the buds as unknown only ${sinceReport / 1000} s after their " +
                        "last report (${now()}), although Google normally keeps their levels for 2 minutes. This clears by itself " +
                        "when the buds report again or are put away")
                }
                // Posted, so it runs after the corrected levels below are written (the knock may read the log first).
                worker.post { try { knock(d, "Fast Pair showed the buds as unknown") } catch (e: Throwable) { logError("knock", "knock failed: $e") } }
            }
            val real = w.lastReal
            if (real == null) {
                log("buds shown as unknown with the case at $c%, but no real bud reading is known yet; left as is")
                return
            }
            val age = SystemClock.elapsedRealtime() - real.at
            val connectedAllAlong = w.connectedSinceReal && connected(d)
            if (age > MAX_AGE_MS && !connectedAllAlong) {
                log("buds shown as unknown with the case at $c%; the last real bud reading is ${age / 1000} s old and the buds " +
                    "disconnected since, so it may no longer be current; left as is")
                return
            }
            val writes = listOf(LEFT to real.left, LEFT_CHARGING to real.leftCharging, RIGHT to real.right, RIGHT_CHARGING to real.rightCharging)
            var ok = true
            for ((key, value) in writes) {
                if (get(d, key) == value) continue
                w.pending[key] = value
                if (!set(d, key, value)) { ok = false; w.pending.remove(key) }
            }
            log("fixed: Fast Pair stored the buds as unknown with the case at $c%; put back the buds' latest real reading " +
                "L=${real.left}% R=${real.right}% (charging ${real.leftCharging}/${real.rightCharging}), reported ${age / 1000} s ago" +
                (if (connectedAllAlong) ", buds connected since" else "") +
                if (ok) "" else " (some writes were refused)")
            // A refused write after an update would be the first sign that Android changed the rules.
            if (ok) health("writes", "ok", "the last fix was written completely (${now()})")
            else health("writes", "attention", "Android refused some of the corrected battery values at ${now()}")
        } catch (e: Throwable) {
            log("evaluate failed: $e")
        }
    }

    // ---- Guard for Google's pop-up (see MESSAGE_STREAM_UUID) ----------------------------------------------

    /** Runs on the worker every few seconds: the flanging fix during LE Audio playback, and the pop-up guard while the buds are connected here and out of the case. */
    private var classicFast = false

    private fun guard() {
        var protecting = false
        try {
            run {
                val w = watched.values.firstOrNull { isPixelBuds(it.device) }
                classicBuds = w?.device
                if (w != null && hasLeAudio() == true) {
                    val u = uidOf(PIXEL_BUDS_APP) ?: -1
                    if (u != appUidLive) { appUidLive = u; classicH.post { appHolds = null } }
                }
                // The Classic link fix and the flanging watch: whenever the buds are connected here, also with one bud
                // in the case or before their first real report (not only while both report out of the case).
                val wConnected = w != null && connected(w.device)
                val routeNow = if (wConnected && w != null) audioRoute(w.device) else null
                if (wConnected && w != null && hasLeAudio() == true && !NO_QUIET_FILE.exists()) {
                    val d = w.device
                    classicH.post { classicTick(d, routeNow) }
                    if (routeNow == "le") classicFast = true
                }
                val real = w?.lastReal
                // Only with the buds connected here and out of the case (both last really reported "not charging").
                val present = w != null && real != null && real.leftCharging == "false" && real.rightCharging == "false" && connected(w.device)
                if (psmMissing && !present) {
                    psmMissing = false
                    health("popup-guard-channel", "ok", "the buds were put away or disconnected while Play services' LE stream channel could not be found (${now()})")
                }
                // A failed knock's warning ends when the buds are put away or disconnect, or when they report again.
                if (guardFailedAt > 0L) {
                    if (!present) {
                        guardFailedAt = 0L
                        health("popup-guard", "ok", "the buds were put away or disconnected after a knock they did not answer (${now()})")
                    } else if (lastReportWall > guardFailedAt) {
                        guardFailedAt = 0L
                        health("popup-guard", "ok", "the buds reported again after a knock they did not answer (${now()})")
                    }
                }
                // The same for "shown as unknown too early": it was a moment, not a lasting fault.
                val at = popupLimitAt
                when (popupLimitEnd(at, lastReportWall, present)) {
                    "reported" -> { popupLimitAt = 0L; health("popup-limit", "ok", "the buds reported again (${now()}) after Fast Pair " +
                        "had shown them as unknown too early at ${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(at))}") }
                    "away" -> { popupLimitAt = 0L; health("popup-limit", "ok", "the buds were put away or disconnected (${now()}) after " +
                        "Fast Pair had shown them as unknown too early at ${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(at))}") }
                }
                answerCheckRequest()
                if (present && w != null) {
                    val now = System.currentTimeMillis()
                    val playing = routeNow != null
                    // The buds broadcast "unknown" while idle too (2026-11-12 01:44:32, no audio since 01:39:44), so
                    // the guard protects whenever they are connected here and out of the case; it still knocks only
                    // when their last report is KNOCK_AFTER_MS old (they often report by themselves).
                    if (!NO_GUARD_FILE.exists()) {
                        protecting = true
                        if (lastReportWall == 0L) lastReportWall = now - KNOCK_AFTER_MS / 2 // unknown: give it a short grace
                        // While no knock is possible, the log is not read either (no reads every few seconds).
                        if (now - lastReportWall >= KNOCK_AFTER_MS && !knockBlocked(w.device, now)) {
                            // Maybe the buds reported by themselves (or the other device knocked): Play services logs it.
                            latestReportFromLog()?.let { if (it > lastReportWall) lastReportWall = it }
                            if (now - lastReportWall >= KNOCK_AFTER_MS)
                                knock(w.device, if (playing) "audio is playing" else "buds connected, no audio")
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            logError("guard", "pop-up guard check failed: $e")
        }
        // Every 4 s while the pop-up guard protects or audio plays to the buds over LE Audio, otherwise less often.
        val fast = protecting || classicFast
        classicFast = false
        worker.postDelayed(::guard, if (fast) GUARD_ACTIVE_EVERY_MS else GUARD_IDLE_EVERY_MS)
    }

    /** True while music plays on this device and the buds are its active LE Audio or A2DP device. */
    private fun audioToBuds(d: BluetoothDevice): Boolean = audioRoute(d) != null

    @Volatile private var leAudioHere: Boolean? = null
    /** Whether Bluetooth here has LE Audio (its supported profiles), cached once known; null while it cannot say. */
    private fun hasLeAudio(): Boolean? = leAudioHere ?: try {
        val list = call { BluetoothAdapter::class.java.getMethod("getSupportedProfiles").invoke(adapter) as List<*>? }
        if (list.isNullOrEmpty()) null else (LE_AUDIO in list).also { leAudioHere = it }
    } catch (_: Throwable) { null }

    /** "le" or "a2dp" while music plays on this device to the buds over that profile, otherwise null. */
    private fun audioRoute(d: BluetoothDevice): String? {
        val music = try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager?
            call { am?.isMusicActive } ?: false
        } catch (_: Throwable) { false }
        if (!music) return null
        val getActive = try { BluetoothAdapter::class.java.getMethod("getActiveDevices", Int::class.javaPrimitiveType) } catch (_: Throwable) { return null }
        for ((profile, name) in listOf(LE_AUDIO to "le", 2 /* A2DP */ to "a2dp")) {
            // Without LE Audio, Bluetooth logs an error for every question about it (the Lenovo Tab P12).
            if (profile == LE_AUDIO && hasLeAudio() == false) continue
            val list = try { call { getActive.invoke(adapter, profile) as List<*>? } } catch (_: Throwable) { null } ?: continue
            if (list.any { (it as? BluetoothDevice)?.address == d.address }) return name
        }
        return null
    }

    /**
     * The uid of a package in the current user, from the package manager, or null if not installed. Kept for
     * 10 minutes, then asked again (a reinstall gives the app a new uid). A missing package, or a current user that
     * cannot be read, is not asked again for 10 minutes either (the user's decision, 2026-12-17: not two commands every 4 s).
     * Only the worker and the test modes call it.
     */
    private fun uidOf(pkg: String): Int? {
        val nowEl = SystemClock.elapsedRealtime()
        val cached = uidCache[pkg]
        if (cached != null && nowEl - cached.second < 10 * 60_000L) return cached.first
        uidMissAt[pkg]?.let { if (nowEl - it < 10 * 60_000L) return null }
        // A refresh that fails keeps the uid found before (asked again in a minute); only a complete answer that lacks
        // the package removes it.
        fun keepOld(): Int? = cached?.let { uidCache[pkg] = it.first to (nowEl - 9 * 60_000L); it.first }
        val userText = runBounded(listOf("/system/bin/cmd", "activity", "get-current-user"), 4096, 5_000)
        val user = userText.text.trim().toIntOrNull()
        if (user == null) {
            if (userText.ended == "done") logError("current-user", "could not read the current user (\"${userText.text.trim().take(60)}\")")
            return keepOld() ?: run { if (userText.ended == "done") uidMissAt[pkg] = nowEl; null }
        }
        val r = runBounded(listOf("/system/bin/pm", "list", "packages", "-U", "--user", "$user", pkg), 64 * 1024, 10_000)
        if (r.ended != "done") return keepOld()
        val uid = r.text.lines().firstOrNull { it.startsWith("package:$pkg ") }?.substringAfter("uid:")?.trim()?.substringBefore(',')?.toIntOrNull()
        if (uid == null || uid / 100_000 != user) {
            uidMissAt[pkg] = nowEl
            uidCache.remove(pkg)
            return null
        }
        uidCache[pkg] = uid to nowEl
        return uid
    }

    // ---- The Classic link fix against flanging, event driven since 2026-12-17 --------------------------------------
    /*
     * Research of 2026-12-17 (the Google app 17.78.14 and the Pixel Buds app 1.0.996096625 decompiled, the Googlebook's
     * Bluetooth and system services, and its log): after every LE connection of the buds, the Google app's headphone
     * feature tries 14 times within about 3 minutes (2, 4, 8, then 16 s apart) to open two RFCOMM channels to them, and
     * every try pages the buds and brings the Classic link back. The Pixel Buds app's manifest receiver sees
     * ACL_CONNECTED and opens its own RFCOMM connection 1 s later, which is what flanges. Android's companion service
     * restarts the app 10 s after every stop. Before, the fix acted once per playback start and then waited 3 minutes,
     * or 10 minutes after the link came back (34 of 64 actions this month were inside the Google app's 3 minutes).
     * Now the fix follows the live log on its own thread:
     *  - another app's Classic connection try for the buds during LE Audio playback, with the Classic link down and the
     *    Pixel Buds app in the background: the stopped mark is set ahead, without a stop ("pre-mark"), so Android does
     *    not tell the app about the link. Once the try is over, the link is closed and the mark cleared 150 ms after the
     *    link reads closed. No link within PREMARK_LINK_WAIT_MS: the mark is cleared. Never kept past PREMARK_KEEP_MS.
     *  - the Pixel Buds app holding its Classic connection during LE Audio playback (its live log line, a playback start
     *    or the 4 s check): the full fix (mark, regular stop, close, clear) at once, at most FULL_LIMIT times in
     *    10 minutes and FULL_MIN_GAP_MS apart.
     *  - a flanging watch logs every stretch in which the app held its Classic connection while audio played over
     *    LE Audio, and keeps a count for the day in the self-check.
     */
    /** The longest a pre-mark is kept (the mark watchdog clears it then, whatever happens). */
    private const val PREMARK_KEEP_MS = 6_500L // 3 s link wait, 1.5 s try end, the close (capped to fit) and the margin
    /** After the other app's try, the longest wait for the Classic link to come up. Seen: 0.57 to 1.53 s. */
    private const val PREMARK_LINK_WAIT_MS = 3_000L
    /** After the link came up, the longest wait for the other app's try to end (seen: about 0.5 s). */
    private const val PREMARK_TRY_END_WAIT_MS = 1_500L
    private const val PREMARK_LIMIT = 30          // pre-marks per 10 minutes (one Google loop is 14 tries)
    private const val FULL_LIMIT = 6              // full actions per 10 minutes
    private const val FULL_MIN_GAP_MS = 10_000L
    /** Present to switch the pre-mark off (the full fix stays). */
    private val NO_PREMARK_FILE = File("$DIR/no-classic-premark")
    /** The flanging watch warns when one stretch lasts longer than this (the fix could not end it). */
    private const val FLANGE_WARN_MS = 20_000L

    private val classicH: Handler by lazy { SafeHandler(HandlerThread("budsfix-classic").apply { start() }.looper) }
    @Volatile private var classicBuds: BluetoothDevice? = null  // the Pixel Buds watched here (set by the worker)
    @Volatile private var appUidLive = -1                        // the Pixel Buds app's uid (set by the worker)
    /** From the live log: the Pixel Buds app's RFCOMM connection to the buds is up. Null while unknown. */
    @Volatile private var appHolds: Boolean? = null
    // Classic thread only:
    private var quietCheckAfterEl = 0L      // elapsedRealtime: no new look before then (app in use, or not holding)
    private var lastFullAt = 0L             // elapsedRealtime of the last full action
    private val fullTimes = ArrayDeque<Long>()
    private val preMarkTimes = ArrayDeque<Long>()
    private var preMarkAt = 0L              // elapsedRealtime of the active pre-mark, 0 = none
    private var preMarkUser = 0
    private var preMarkDevice: BluetoothDevice? = null
    private var preMarkOtherConnected = false // the other app's own connection opened during the pre-mark
    private var preMarkUid = -1             // the app whose try it answers
    private var preMarkTries = 0            // channels that app tried (one log line each)
    private var preMarkEnds = 0             // of those, how many ended
    private var preMarkLinkAt = 0L          // elapsedRealtime when the Classic link came up during the pre-mark
    private var fullLimitWarned = false
    private var preMarkLimitWarned = false
    private var flangeSince = 0L            // elapsedRealtime when the app's connection and LE playback met
    private var flangeDay = ""
    private var flangeCount = 0
    private var flangeTotalMs = 0L
    private var flangeLongestMs = 0L
    @Volatile private var markKeepUntil = 0L  // uptime until which our stopped mark may stay

    /**
     * From the stream guard's log reader (its own thread): picks out the few Classic lines about the Pixel Buds and
     * hands them to the Classic thread. Replayed lines only update the known state; only live lines lead to actions.
     */
    private fun onClassicLine(l: String, @Suppress("UNUSED_PARAMETER") wall: Long, replay: Boolean) {
        val d = classicBuds ?: return
        val (kind, uid) = classicParse(l, d) ?: return
        classicH.post { classicEvent(kind, d, uid, !replay) }
    }

    /** Only Play services' own line counts: its tag stands where a "-v epoch" line has the tag, not somewhere in the text. */
    private val REPORT_LINE = Regex("^\\s*\\S+\\s+\\d+\\s+\\d+ [A-Z] NearbyDiscovery\\s*: .*pass battery info to seeker")

    /**
     * The buds' battery report as Play services logs it, seen by the continuous log reader. The search in the stored log
     * ([latestReportFromLog]) reaches back only as far as Android kept it: on the Tab P12 about 1 MB, 45 to 50 s while
     * something plays, so reports were missed and it knocked although one was 49 to 87 s old (10 of 33 knocks, 2026-12-18).
     */
    private fun onReportLine(l: String, wall: Long, replay: Boolean) {
        if (!l.contains("pass battery info to seeker") || !REPORT_LINE.containsMatchIn(l)) return
        val now = System.currentTimeMillis()
        val t = if (replay) wall else now
        if (t in (lastReportWall + 1)..now) lastReportWall = t
    }

    /** The Classic event a log line names for the buds [d] (kind and uid, -1 if none), or null. */
    private fun classicParse(l: String, d: BluetoothDevice): Pair<Char, Int>? {
        val kind = when {
            l.contains("connectSocket: device=") && l.contains("type=1,") -> 'A'
            l.contains("bta_dm_acl_up: Acl connected") && l.contains("BT_TRANSPORT_BR_EDR") -> 'U'
            l.contains("disconnected over transport BT_TRANSPORT_BR_EDR") -> 'D'
            l.contains("connected to RFCOMM socket connections") && !l.contains("disconnected") -> 'R'
            l.contains("disconnected from RFCOMM socket connections") -> 'C'
            else -> return null
        }
        if (!StreamGuard.namesAddress(l, d.address.takeLast(5))) return null
        val uid = when (kind) {
            'A' -> UID_PID.find(l)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            'R', 'C' -> APP_UID.find(l)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            else -> -1
        }
        return kind to uid
    }
    private val UID_PID = Regex("from uid/pid=([0-9]+)/")
    private val APP_UID = Regex("app_uid: ([0-9]+)")

    private fun classicEvent(kind: Char, d: BluetoothDevice, uid: Int, live: Boolean) {
        val app = appUidLive
        when (kind) {
            // Another app's Classic connection try (apps only: not Bluetooth, the shell or the Pixel Buds app).
            'A' -> if (live && uid != app && uid % 100_000 >= 10_000) onOtherTry(d, uid)
            'U' -> if (live) onLinkUp(d)
            'D' -> { appHolds = false; if (live) onLinkDown(d); flangeWatch(d, null) }
            'R' -> if (app <= 0) appHolds = null
                   else if (uid == app) { appHolds = true; if (live) onAppHolds(d) }
                   else if (live && preMarkAt != 0L && uid == preMarkUid) preMarkOtherConnected = true
            'C' -> if (app <= 0) appHolds = null
                   else if (uid == app) { appHolds = false; flangeWatch(d, null) }
                   else if (live && preMarkAt != 0L && uid == preMarkUid) onTryEnded(d)
        }
    }

    /** Another app is about to page the buds over Classic: keep the Pixel Buds app from being told about the link. */
    private fun onOtherTry(d: BluetoothDevice, uid: Int) {
        if (preMarkAt != 0L) { if (uid == preMarkUid) preMarkTries++; return } // the same try's second channel
        if (NO_QUIET_FILE.exists() || NO_PREMARK_FILE.exists() || hasLeAudio() != true || quietBusy) return
        if (classicUp(d) != false) return                 // the link is up (or unknown): nothing to keep off
        appHolds = false                                  // no Classic link, so no connection of the app on it
        if (audioRoute(d) != "le") return                 // only while audio plays to the buds over LE Audio
        val app = appUidLive.takeIf { it > 0 } ?: return
        val code = uidStateCode(app) ?: return
        if (code <= 5 || code == 12) return               // on screen or updating firmware: leave it alone
        val user = app / 100_000
        if (isStopped(user) != false) return              // stopped by someone else, or unreadable: never touch
        val now = SystemClock.elapsedRealtime()
        while (preMarkTimes.isNotEmpty() && now - preMarkTimes.first() > 10 * 60_000L) preMarkTimes.removeFirst()
        if (preMarkTimes.size >= PREMARK_LIMIT) {
            if (!preMarkLimitWarned) {
                preMarkLimitWarned = true
                health("classic-premark", "attention", "another app tried to open Classic connections to the buds more than $PREMARK_LIMIT times in 10 minutes during LE Audio playback (${now()}); the advance mark pauses until the 10 minutes are over")
            }
            return
        }
        if (preMarkLimitWarned) { preMarkLimitWarned = false; health("classic-premark", "ok", "the advance mark works within its limit again (${now()})") }
        if (!setOurMark(user, PREMARK_KEEP_MS)) { log("flanging fix: could not set the Pixel Buds app's stopped mark ahead of another app's Classic try"); return }
        preMarkTimes.addLast(now)
        preMarkAt = now; preMarkUser = user; preMarkUid = uid; preMarkTries = 1; preMarkEnds = 0; preMarkLinkAt = 0L
        preMarkDevice = d; preMarkOtherConnected = false
        classicH.removeCallbacks(preMarkNoLink); classicH.postDelayed(preMarkNoLink, PREMARK_LINK_WAIT_MS)
    }

    private val preMarkNoLink = Runnable {
        if (preMarkAt != 0L && preMarkLinkAt == 0L) endPreMark("no Classic link came up within ${PREMARK_LINK_WAIT_MS / 1000} s")
    }
    private val preMarkClose = Runnable { val d = preMarkDevice; if (d != null) closePreMarked(d) else endPreMark("the buds are no longer known") }

    private fun onLinkUp(d: BluetoothDevice) {
        if (preMarkAt == 0L || preMarkLinkAt != 0L) return // a link nobody announced: the full fix acts if the app connects
        preMarkLinkAt = SystemClock.elapsedRealtime()
        classicH.removeCallbacks(preMarkNoLink)
        // Binding one of the app's services clears the mark (Android's companion service rebinds it 10 s after a stop):
        // then the app does get this link's notice, and the full fix acts once it connects.
        if (isStopped(preMarkUser) != true) { endPreMark("the mark no longer read as set when the link came up (for example because Android started the app meanwhile)"); return }
        classicH.removeCallbacks(preMarkClose); classicH.postDelayed(preMarkClose, PREMARK_TRY_END_WAIT_MS)
    }

    private fun onTryEnded(d: BluetoothDevice) {
        preMarkEnds++
        if (preMarkEnds < preMarkTries) return
        if (preMarkLinkAt == 0L) { classicH.removeCallbacks(preMarkNoLink); endPreMark("the other app's try ended without a Classic link"); return }
        classicH.removeCallbacks(preMarkClose)
        closePreMarked(d)
    }

    private fun onLinkDown(d: BluetoothDevice) {
        // A pre-marked link that closed by itself: nothing left to close; clear the mark after the notice margin.
        if (preMarkAt != 0L && preMarkLinkAt != 0L) {
            classicH.removeCallbacks(preMarkClose)
            // The margin counts from Android's own state change (it sends the notice right after it), not the log line.
            waitClassicClosed(d, 500L)
            SystemClock.sleep(STOPPED_MARK_MARGIN_MS)
            endPreMark("the Classic link closed by itself")
        }
    }

    /** The other app's try is over: close the idle Classic link while the mark still keeps the app from noticing. */
    private fun closePreMarked(d: BluetoothDevice) {
        if (preMarkAt == 0L) return
        if (appHolds == true) { endPreMark("the Pixel Buds app reached the link anyway"); quietClassic(d, "the Pixel Buds app reached a Classic link during LE Audio playback", event = true); return }
        val up = classicUp(d)
        if (up == false) { SystemClock.sleep(STOPPED_MARK_MARGIN_MS); endPreMark("the Classic link was already closed"); return }
        if (up == null) { endPreMark("the Classic link's state could not be read, so it was left as it is"); return }
        // The other app's own connection worked, or its try is still running: its link is in use, so it is never cut.
        if (preMarkOtherConnected) { endPreMark("the other app's connection opened, so its link was left open"); return }
        if (preMarkEnds < preMarkTries) { endPreMark("the other app's try was still running, so its link was left open"); return }
        val disc = closeClassic(d)
        // The wait fits in the mark's time limit with the margin to spare, so the mark outlasts the "closed" notice.
        val left = markKeepUntil - SystemClock.uptimeMillis() - STOPPED_MARK_MARGIN_MS - 100L
        val closedMs = if (disc.startsWith("requested") && left > 0) waitClassicClosed(d, minOf(CLASSIC_CLOSE_WAIT_MS, left)) else -1L
        if (closedMs >= 0) SystemClock.sleep(STOPPED_MARK_MARGIN_MS)
        endPreMark(if (closedMs >= 0) "closed the Classic link the other app had opened (closed after $closedMs ms)" else "could not close the Classic link ($disc)")
    }

    private fun endPreMark(how: String) {
        if (preMarkAt == 0L) return
        val held = SystemClock.elapsedRealtime() - preMarkAt
        preMarkAt = 0L; preMarkLinkAt = 0L; preMarkDevice = null
        classicH.removeCallbacks(preMarkNoLink); classicH.removeCallbacks(preMarkClose)
        clearStoppedMark("done")
        log("flanging fix: another app tried a Classic connection to the buds during LE Audio playback; the Pixel Buds app's stopped mark was set ahead, for about $held ms at the most; $how")
    }

    private fun onAppHolds(d: BluetoothDevice) {
        if (preMarkAt != 0L) endPreMark("the Pixel Buds app reached the link anyway")
        flangeWatch(d, null)
        quietClassic(d, "the Pixel Buds app opened its Classic connection", event = true)
    }

    /**
     * The full fix. Called on the Classic thread at playback start, by the 4 s check and when the app connects. Leaves
     * the Pixel Buds app alone while it is on screen (TOP, BOUND_TOP, TOP_SLEEPING) or runs a foreground service such
     * as a firmware update (FOREGROUND_SERVICE, BOUND_FOREGROUND_SERVICE), and when it does not hold the Classic link.
     */
    private fun quietClassic(d: BluetoothDevice, why: String, routeLe: Boolean = false, event: Boolean = false) {
        if (routeLe) flangeWatch(d, true)
        // During a pre-mark, its own steps handle the link the other app opened.
        if (NO_QUIET_FILE.exists() || hasLeAudio() != true || quietBusy || preMarkAt != 0L) return
        val nowEl = SystemClock.elapsedRealtime()
        // The waits after a check only spare repeated checks; a live event (the app connected) is never held back.
        if (!event && nowEl < quietCheckAfterEl) return
        if (nowEl - lastFullAt < FULL_MIN_GAP_MS) {
            if (event) { classicH.removeCallbacks(gapRetry); classicH.postDelayed(gapRetry, FULL_MIN_GAP_MS - (nowEl - lastFullAt) + 50L) }
            return
        }
        val up = classicUp(d) ?: return
        if (!up) { appHolds = false; flangeWatch(d, null); return }
        if (!routeLe && audioRoute(d) != "le") return
        val uid = appUidLive.takeIf { it > 0 } ?: return
        val code = uidStateCode(uid) ?: run { quietCheckAfterEl = nowEl + 15_000; logError("uid-state", "could not read the Pixel Buds app's process state; the Classic link fix tries again in 15 s"); return }
        if (code <= 5 || code == 12) { if (!event) quietCheckAfterEl = nowEl + 15_000; return } // in use: on screen or updating
        // Whether the app holds its connection: the live log knows it; right after a start, the log is searched.
        val held = appHolds.takeIf { StreamGuard.logWatchHealthy() } ?: searchHeld(d, uid)
        if (held != true) { quietCheckAfterEl = nowEl + (if (held == false) 4_000 else 15_000); return }
        flangeWatch(d, true)
        val user = uid / 100_000
        if (isStopped(user) != false) { quietCheckAfterEl = nowEl + 60_000; return } // stopped by someone else, or unreadable
        while (fullTimes.isNotEmpty() && nowEl - fullTimes.first() > 10 * 60_000L) fullTimes.removeFirst()
        if (fullTimes.size >= FULL_LIMIT) {
            if (!fullLimitWarned) {
                fullLimitWarned = true
                health("classic-quiet-limit", "attention", "the Pixel Buds app's Classic connection kept coming back during LE Audio playback; the fix acted $FULL_LIMIT times in 10 minutes and waits until the 10 minutes are over (${now()})")
            }
            return
        }
        if (fullLimitWarned) { fullLimitWarned = false; health("classic-quiet-limit", "ok", "the Classic link fix acts within its limit again (${now()})") }
        fullTimes.addLast(nowEl); lastFullAt = nowEl
        val since = playbackAt
        val note = if (since > 0 && nowEl - since < 10_000) "; acted ${nowEl - since} ms after playback started" else ""
        quietBusy = true
        try { markAndStop(d, user, "$code (${procStateName(code)}); $why$note") } catch (e: Throwable) { log("flanging fix failed: $e") } finally { quietBusy = false }
    }

    /**
     * True if the Pixel Buds app's newest RFCOMM line for the buds in the Bluetooth log says connected (bounded read).
     * Only used while the live log has not shown the state yet (right after a start). With [sinceWall], only lines
     * from then on are read: a whole-log search took about 4 s (measured 2026-11-25).
     */
    private fun rfcommHeld(d: BluetoothDevice, uid: Int, sinceWall: Long = 0L): Boolean? {
        val tail = d.address.takeLast(5).lowercase(Locale.US)
        val from = if (sinceWall > 0) listOf("-T", String.format(Locale.US, "%.3f", sinceWall / 1000.0)) else emptyList()
        val lr = runBounded(listOf("/system/bin/logcat", "-d", "-b", "main,system", "-v", "epoch") + from + listOf("-e",
            "RFCOMM socket connections for device: [0-9a-fx:]*$tail, scn: [0-9]+, app_uid: $uid"), LOG_CAP_BYTES, LOG_DEADLINE_MS)
        if (lr.ended != "done") return null
        // No line: unknown (another app's try can also hold the link for a moment), so nothing is done on it.
        val last = lr.text.lines().lastOrNull { it.contains("app_uid: $uid") } ?: return null
        return last.contains("connected to RFCOMM")
    }

    /**
     * On the 4 s check: the flanging watch, the full fix while audio plays over LE Audio, and, only while the live log
     * has not shown the app's state yet, one log search ahead of time (so playback start does not wait for it).
     */
    private fun classicTick(d: BluetoothDevice, route: String?) {
        if (hasLeAudio() != true) return
        endStaleWarnings()
        flangeWatch(d, route == "le")
        if (route == "le") { quietClassic(d, "the 4 s check", routeLe = true); return }
        if (route == null && appHolds == null && classicUp(d) == true) {
            val uid = appUidLive.takeIf { it > 0 } ?: return
            val nowEl = SystemClock.elapsedRealtime()
            if (nowEl < prepareAfterEl) return
            prepareAfterEl = nowEl + 60_000L
            searchHeld(d, uid)
        }
    }
    private var prepareAfterEl = 0L
    private val gapRetry = Runnable { classicBuds?.let { if (appHolds == true) quietClassic(it, "the Pixel Buds app still held its connection when the 10 s gap ended", event = true) } }
    private var flangeWarnedAt = 0L

    /** Limit and flanging warnings end once their cause is over (checked every 4 s while the buds are connected). */
    private fun endStaleWarnings() {
        val nowEl = SystemClock.elapsedRealtime()
        if (preMarkLimitWarned) {
            while (preMarkTimes.isNotEmpty() && nowEl - preMarkTimes.first() > 10 * 60_000L) preMarkTimes.removeFirst()
            if (preMarkTimes.size < PREMARK_LIMIT) { preMarkLimitWarned = false; health("classic-premark", "ok", "the advance mark works within its limit again (${now()})") }
        }
        if (fullLimitWarned) {
            while (fullTimes.isNotEmpty() && nowEl - fullTimes.first() > 10 * 60_000L) fullTimes.removeFirst()
            if (fullTimes.size < FULL_LIMIT) { fullLimitWarned = false; health("classic-quiet-limit", "ok", "the Classic link fix acts within its limit again (${now()})") }
        }
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        if (flangeDay.isNotEmpty() && day != flangeDay) {
            flangeDay = day; flangeCount = 0; flangeTotalMs = 0L; flangeLongestMs = 0L; flangeWarnedAt = 0L
            health("flanging-watch", "info", "times the Pixel Buds app held its Classic connection while audio played over LE Audio: none yet today")
        } else if (flangeWarnedAt != 0L && nowEl - flangeWarnedAt > 30 * 60_000L) {
            flangeWarnedAt = 0L
            health("flanging-watch", "info", "no stretch longer than ${FLANGE_WARN_MS / 1000} s in the last 30 minutes; today ${flangeCount}x, ${"%.1f".format(Locale.US, flangeTotalMs / 1000.0)} s in all, the longest ${"%.1f".format(Locale.US, flangeLongestMs / 1000.0)} s")
        }
    }

    /**
     * The app's state from the log when the live log cannot tell: the whole log once, then only the lines since the
     * last search (a whole search took about 4 s). The answer is kept as the known state.
     */
    private fun searchHeld(d: BluetoothDevice, uid: Int): Boolean? {
        val now = System.currentTimeMillis()
        val last = searchedAt
        val r = if (last > 0L && searchedUid == uid && now - last < 30 * 60_000L) {
            // Only newer lines: no line means no change since the last answer.
            val newer = rfcommHeldSince(d, uid, last - 1_000L)
            if (newer == NO_LINE) searchedHeld else newer as Boolean?
        } else rfcommHeld(d, uid)
        if (r != null) { searchedAt = now; searchedUid = uid; searchedHeld = r; appHolds = r }
        return r
    }
    private var searchedAt = 0L
    private var searchedUid = -1
    private var searchedHeld: Boolean? = null
    private val NO_LINE = Any()

    /** Like rfcommHeld from [sinceWall] on, but NO_LINE when there is no line for the app (null if the read failed). */
    private fun rfcommHeldSince(d: BluetoothDevice, uid: Int, sinceWall: Long): Any? {
        val tail = d.address.takeLast(5).lowercase(Locale.US)
        val lr = runBounded(listOf("/system/bin/logcat", "-d", "-b", "main,system", "-v", "epoch", "-T", String.format(Locale.US, "%.3f", sinceWall / 1000.0),
            "-e", "RFCOMM socket connections for device: [0-9a-fx:]*$tail, scn: [0-9]+, app_uid: $uid"), LOG_CAP_BYTES, LOG_DEADLINE_MS)
        if (lr.ended != "done") return null
        val last = lr.text.lines().lastOrNull { it.contains("app_uid: $uid") } ?: return NO_LINE
        return last.contains("connected to RFCOMM") && !last.contains("disconnected")
    }

    /**
     * The flanging watch: a stretch in which the Pixel Buds app held its Classic connection while audio played to the
     * buds over LE Audio. [lePlaying] null: asked here. Logged when the stretch ends, counted for the day.
     */
    private fun flangeWatch(d: BluetoothDevice, lePlaying: Boolean?) {
        val nowEl = SystemClock.elapsedRealtime()
        val held = appHolds == true
        val playing = if (!held && flangeSince == 0L) false else (lePlaying ?: (audioRoute(d) == "le"))
        if (held && playing) { if (flangeSince == 0L) flangeSince = nowEl; return }
        if (flangeSince == 0L) return
        val ms = nowEl - flangeSince
        flangeSince = 0L
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        if (day != flangeDay) { flangeDay = day; flangeCount = 0; flangeTotalMs = 0L; flangeLongestMs = 0L }
        flangeCount++; flangeTotalMs += ms; flangeLongestMs = maxOf(flangeLongestMs, ms)
        log("flanging watch: the Pixel Buds app held its Classic connection for ${"%.1f".format(Locale.US, ms / 1000.0)} s while audio played over LE Audio")
        val text = "today ${flangeCount}x, ${"%.1f".format(Locale.US, flangeTotalMs / 1000.0)} s in all, the longest ${"%.1f".format(Locale.US, flangeLongestMs / 1000.0)} s (last at ${now()})"
        if (ms > FLANGE_WARN_MS) {
            flangeWarnedAt = nowEl
            health("flanging-watch", "attention", "the Pixel Buds app held its Classic connection for ${ms / 1000} s while audio played over LE Audio, so flanging was possible that long; $text")
        } else if (flangeWarnedAt == 0L) {
            // A standing warning about a long stretch stays (it ends after 30 quiet minutes); short ones only count.
            health("flanging-watch", "info", "times the Pixel Buds app held its Classic connection while audio played over LE Audio: $text")
        }
    }

    /** The app's process state from the activity manager over binder; `cmd activity get-uid-state` if that fails. */
    private fun uidStateCode(uid: Int): Int? {
        try {
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
            val code = call { am.javaClass.getMethod("getUidProcessState", Int::class.javaPrimitiveType, String::class.java)
                .invoke(am, uid, "com.android.shell") as Int }
            if (code in 0..20) return code
        } catch (_: Throwable) {}
        val state = runBounded(listOf("/system/bin/cmd", "activity", "get-uid-state", "$uid"), 4096, 5_000).text.trim()
        return state.substringBefore(' ').toIntOrNull()
    }

    private fun procStateName(code: Int): String = when (code) {
        0 -> "PERSISTENT"; 1 -> "PERSISTENT_UI"; 2 -> "TOP"; 3 -> "BOUND_TOP"; 4 -> "FOREGROUND_SERVICE"
        5 -> "BOUND_FOREGROUND_SERVICE"; 6 -> "IMPORTANT_FOREGROUND"; 7 -> "IMPORTANT_BACKGROUND"; 8 -> "TRANSIENT_BACKGROUND"
        9 -> "BACKUP"; 10 -> "SERVICE"; 11 -> "RECEIVER"; 12 -> "TOP_SLEEPING"; 13 -> "HEAVY_WEIGHT"; 14 -> "HOME"
        15 -> "LAST_ACTIVITY"; 16 -> "CACHED_ACTIVITY"; 17 -> "CACHED_ACTIVITY_CLIENT"; 18 -> "CACHED_RECENT"
        19 -> "CACHED_EMPTY"; 20 -> "NONEXISTENT"; else -> "unknown"
    }

    /**
     * Playback callback: when audio starts anywhere, check at once (instead of at the next 4 s check) whether it
     * goes to the buds over LE Audio while the app holds the Classic link, retrying for FAST_WINDOW_MS while the
     * route settles. Every playback change also lets the flanging watch close a stretch promptly.
     */
    private fun registerPlaybackWatch() {
        try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager? ?: return
            am.registerAudioPlaybackCallback(object : android.media.AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) {
                    classicBuds?.let { d -> if (flangeSince != 0L || appHolds == true) classicH.post { flangeWatch(d, null) } }
                    if (fastPending || NO_QUIET_FILE.exists() || hasLeAudio() != true) return
                    fastPending = true
                    playbackAt = SystemClock.elapsedRealtime()
                    val until = playbackAt + FAST_WINDOW_MS
                    fun step() {
                        try {
                            val d = classicBuds
                            if (d == null || !connected(d)) { fastPending = false; return }
                            if (audioRoute(d) == "le") { fastPending = false; classicH.post { quietClassic(d, "playback started", routeLe = true, event = true) }; return }
                            if (SystemClock.elapsedRealtime() < until) worker.postDelayed({ step() }, FAST_STEP_MS) else fastPending = false
                        } catch (e: Throwable) { fastPending = false; log("playback check failed: $e") }
                    }
                    worker.post { step() }
                }
            }, worker)
            health("playback-watch", "ok", "watching audio playback so the flanging fix reacts at once")
        } catch (e: Throwable) {
            health("playback-watch", "attention", "could not watch audio playback ($e); the flanging fix reacts within 4 s instead")
        }
    }

    private fun classicUp(d: BluetoothDevice): Boolean? = try {
        call { BluetoothDevice::class.java.getMethod("isConnected", Int::class.javaPrimitiveType).invoke(d, 1 /* BR/EDR */) as Boolean }
    } catch (_: Throwable) { null }

    /** Closes only the Classic link (BR/EDR); LE Audio is untouched. The code is only logged (see markAndStop). */
    private fun closeClassic(d: BluetoothDevice): String = try {
        val code = call { BluetoothDevice::class.java.getMethod("disconnectAcl", Int::class.javaPrimitiveType).invoke(d, 1 /* BR/EDR only */) as Int }
        "requested (code $code)"
    } catch (e: Throwable) { "failed: ${e.cause ?: e}" }

    /** Waits up to CLASSIC_CLOSE_WAIT_MS for the Classic link to read closed, asking every 25 ms. Ms taken, or -1. */
    private fun waitClassicClosed(d: BluetoothDevice, limitMs: Long = CLASSIC_CLOSE_WAIT_MS): Long {
        val t1 = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - t1 < limitMs) {
            if (classicUp(d) == false) return SystemClock.uptimeMillis() - t1
            SystemClock.sleep(25)
        }
        return if (classicUp(d) == false) SystemClock.uptimeMillis() - t1 else -1L
    }

    private fun ipm(): Any = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null)!!

    /** True if the Pixel Buds app carries Android's stopped mark in [user], null if unreadable. */
    private fun isStopped(user: Int, quiet: Boolean = false): Boolean? = try {
        val pm = ipm()
        call { pm.javaClass.getMethod("isPackageStoppedForUser", String::class.java, Int::class.javaPrimitiveType).invoke(pm, PIXEL_BUDS_APP, user) as Boolean }
    } catch (e: Throwable) { if (!quiet) log("could not read the Pixel Buds app's stopped mark: ${e.cause ?: e}"); null }

    /** Sets or clears only the stopped mark (no kill, no other effect); true if the mark then reads as wanted. */
    private fun setStopped(user: Int, stopped: Boolean, quiet: Boolean = false): Boolean = try {
        val pm = ipm()
        call { pm.javaClass.getMethod("setPackageStoppedState", String::class.java, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(pm, PIXEL_BUDS_APP, stopped, user) }
        isStopped(user, quiet) == stopped
    } catch (e: Throwable) { if (!quiet) log("could not ${if (stopped) "set" else "clear"} the Pixel Buds app's stopped mark: ${e.cause ?: e}"); false }

    /**
     * Sets our stopped mark, to be kept at most [keepMs]. Ownership is recorded before the call, so a mark that was set
     * but could not be confirmed is still cleared; if it cannot be confirmed, it is cleared at once.
     */
    private fun setOurMark(user: Int, keepMs: Long): Boolean {
        // Ownership, the file and the mark itself under one lock, so the mark watchdog can never clear in between.
        val ok = synchronized(markLock) {
            markedUser = user; markKeepUntil = SystemClock.uptimeMillis() + keepMs
            try { STOPPED_MARK_FILE.writeText("marked|$user|${System.currentTimeMillis()}\n") } catch (_: Throwable) {}
            setStopped(user, true)
        }
        if (ok) return true
        clearStoppedMark("the mark could not be confirmed")
        return false
    }

    @Volatile private var clearFailedSince = ""

    /**
     * Clears our stopped mark if it is still set. Safe to call twice. After a failure it keeps trying (the mark
     * watchdog), but logs and warns only once (the warning keeps the time of the first failure, so the health file is
     * not rewritten at every try).
     */
    private fun clearStoppedMark(why: String, onlyIfExpired: Boolean = false) {
        synchronized(markLock) {
            val user = markedUser ?: return
            if (onlyIfExpired && SystemClock.uptimeMillis() <= markKeepUntil) return
            val repeat = clearFailedSince.isNotEmpty()
            val ok = isStopped(user, repeat) == false || setStopped(user, false, repeat)
            if (ok) {
                markedUser = null
                try { STOPPED_MARK_FILE.writeText("cleared|$user|${System.currentTimeMillis()}\n") } catch (_: Throwable) {}
                if (why != "done") log("flanging fix: cleared the Pixel Buds app's stopped mark ($why)")
                if (repeat) { clearFailedSince = ""; health("classic-mark", "ok", "cleared the Pixel Buds app's stopped mark after an earlier failure") }
            } else if (!repeat) {
                clearFailedSince = now()
                health("classic-mark", "attention", "could not clear the Pixel Buds app's stopped mark ($why) at $clearFailedSince; the helper keeps trying")
            }
        }
    }

    /**
     * One thread for the helper's whole life: clears our stopped mark once its time is over, whatever any other thread
     * is doing (twice a second, every 2 s after a failed clear).
     */
    private fun startMarkWatchdog() {
        Thread({
            while (true) {
                SystemClock.sleep(if (clearFailedSince.isEmpty()) 500L else 2_000L)
                try {
                    if (markedUser != null && SystemClock.uptimeMillis() > markKeepUntil) clearStoppedMark("time limit", onlyIfExpired = true)
                } catch (_: Throwable) {}
            }
        }, "budsfix-mark-watchdog").apply { isDaemon = true; start() }
    }

    /** At start: if an earlier run ended while our mark was set, clear it. */
    private fun healStoppedMark() {
        val parts = try { STOPPED_MARK_FILE.readText().trim().split('|') } catch (_: Throwable) { return }
        if (parts.size < 2 || parts[0] != "marked") return
        val user = parts[1].toIntOrNull() ?: return
        synchronized(markLock) { markedUser = user; markKeepUntil = 0L }
        clearStoppedMark("an earlier run ended while it was set")
    }

    /** Stops the app with Android's regular stop: kills its processes, keeps its jobs, alarms and notifications. */
    private fun regularStop(user: Int): String = try {
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
        call { am.javaClass.getMethod("stopAppForUser", String::class.java, Int::class.javaPrimitiveType).invoke(am, PIXEL_BUDS_APP, user) }
        "done"
    } catch (e: Throwable) {
        val r = runBounded(listOf("/system/bin/am", "stop-app", "--user", "$user", PIXEL_BUDS_APP), 4096, 10_000)
        if (r.ended == "done") "done (am stop-app)" else "ended by ${r.ended}"
    }

    /**
     * The full fix, on the Classic thread: stopped mark, regular stop, the Googlebook closes the idle Classic link
     * (BR/EDR only), mark cleared once the link reads closed plus STOPPED_MARK_MARGIN_MS. The mark watchdog clears the
     * mark after STOPPED_MARK_LIMIT_MS whatever happens.
     */
    private fun markAndStop(d: BluetoothDevice, user: Int, appState: String) {
        val t0 = SystemClock.uptimeMillis()
        if (!setOurMark(user, STOPPED_MARK_LIMIT_MS)) {
            log("flanging fix: could not set the Pixel Buds app's stopped mark, so I did not stop the app")
            return
        }
        var closedAt = -1L
        var stopped = ""
        var disc = ""
        try {
            stopped = regularStop(user)
            // The Bluetooth service on this build returns Integer.MAX_VALUE even when it does close the link
            // (seen 2026-11-12 02:02:49: "disconnect_acl ... BR_EDR", link down 193 ms later), so the code is only
            // logged; what counts is whether the link really reads closed. The wait starts after the request.
            disc = closeClassic(d)
            if (disc.startsWith("requested")) {
                closedAt = waitClassicClosed(d)
                if (closedAt >= 0) SystemClock.sleep(STOPPED_MARK_MARGIN_MS)
            }
        } finally {
            clearStoppedMark("done")
        }
        val markMs = SystemClock.uptimeMillis() - t0
        log("flanging fix: audio plays over LE Audio while the Pixel Buds app held the Classic link in the background ($appState); " +
            "regular stop $stopped; Classic link close $disc, ${if (closedAt >= 0) "closed after $closedAt ms" else "not closed"}; " +
            "stopped mark set for $markMs ms")
        if (closedAt < 0) health("classic-quiet", "attention", "this device could not close the Classic link ($disc) at ${now()}")
        if (closedAt >= 0) appHolds = false
        flangeWatch(d, null)
        classicH.postDelayed({
            val up = classicUp(d)
            log("flanging fix: 20 s later the Classic link is ${if (up == false) "still closed" else if (up == true) "open again" else "unknown"}")
            if (up == false) health("classic-quiet", "ok", "kept the Classic link quiet during LE Audio playback (last at ${now()}, mark $markMs ms)")
            else if (up == true) {
                health("classic-quiet", "info", "the Classic link opened again after the flanging fix at ${now()}; the fix acts again if the Pixel Buds app holds it during LE Audio playback")
                quietClassic(d, "the 20 s check", event = true)
            }
        }, 20_000)
    }

    /**
     * Play services' LE stream channel to the buds, from the Bluetooth log line "L2CAP connection for device:
     * <buds>, channel: N, app_uid: <Play services>". Learned once per Bluetooth start; checked to be a dynamic LE
     * channel number (0x80 to 0xFF). Null if the log does not show it.
     */
    @Volatile private var idleKnockSkipNoted = false
    @Volatile private var leKnockSkipNoted = false
    @Volatile private var psmMissFor: String? = null
    @Volatile private var psmMissAt = 0L

    private fun streamPsmFor(d: BluetoothDevice): Int? {
        val bt = bluetoothProcess()?.id ?: return null
        if (streamPsmFor == bt && streamPsm > 0) return streamPsm
        // Not found for this Bluetooth start within the last 10 minutes: the whole-log search is not repeated at every
        // knock (Play services logs the channel when it opens it, which is mostly right after Bluetooth starts).
        if (psmMissFor == bt && SystemClock.elapsedRealtime() - psmMissAt < 10 * 60_000L) return null
        val gms = uidOf("com.google.android.gms") ?: return null
        val tail = d.address.takeLast(5).lowercase(Locale.US)
        val r = runBounded(listOf("/system/bin/logcat", "-d", "-b", "main,system", "-e",
            "L2CAP connection for device: [0-9a-fx:]*$tail, channel: [0-9]+, app_uid: $gms"), LOG_CAP_BYTES, LOG_DEADLINE_MS)
        val fromLog = if (r.ended == "done")
            r.text.lines().mapNotNull { Regex("channel: ([0-9]+), app_uid: $gms").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                .lastOrNull()?.takeIf { it in 0x80..0xFF } else null
        val psm = fromLog ?: try {
            PSM_FILE.readText().trim().split('|').takeIf { it.size == 2 && it[0] == d.address }?.get(1)?.toIntOrNull()?.takeIf { it in 0x80..0xFF }
        } catch (_: Throwable) { null } ?: run {
            if (r.ended == "done") { psmMissFor = bt; psmMissAt = SystemClock.elapsedRealtime() }
            return null
        }
        if (fromLog != null) try { PSM_FILE.writeText("${d.address}|$psm\n") } catch (_: Throwable) {}
        streamPsm = psm
        streamPsmFor = bt
        return psm
    }

    /**
     * Wall clock time of the newest "The device pass battery info to seeker" line from Play services (the buds'
     * battery report, whoever caused it) in the last 3 minutes, or null. Bounded read of the main log.
     */
    private fun latestReportFromLog(): Long? {
        val since = (System.currentTimeMillis() - 180_000) / 1000.0
        val r = try {
            runBounded(listOf("/system/bin/logcat", "-d", "-b", "main", "-v", "epoch", "-T", String.format(Locale.US, "%.3f", since),
                "-e", "pass battery info to seeker"), LOG_CAP_BYTES, LOG_DEADLINE_MS)
        } catch (_: Throwable) { return null }
        if (r.ended != "done") return null
        return r.text.lineSequence().mapNotNull { it.trim().substringBefore(' ').toDoubleOrNull() }
            .maxOrNull()?.let { (it * 1000).toLong() }
    }

    /**
     * True when knock() could not knock now: busy, no RFCOMM channel known and no lookup allowed yet, or the buds
     * have no link on the knock's transport here (LE on the Googlebook, Classic for the RFCOMM form on the tablet).
     * The guard then skips its log read too.
     */
    private fun knockBlocked(d: BluetoothDevice, now: Long): Boolean {
        if (knocking || now < knockBusyUntil) return true
        val viaRfcomm = KNOCK_RFCOMM_FILE.exists()
        if (viaRfcomm && rfcommPort <= 0) reloadRfcommState()
        if (viaRfcomm && rfcommPort <= 0 && now - rfcommLookupAt < RFCOMM_LOOKUP_GAP_MS) { noteLookupWait(now); return true }
        val up = linkUpOrNull(d, if (viaRfcomm) 1 else 2)
        if (up == false) {
            if (!linkWaitNoted) { linkWaitNoted = true; log("pop-up guard: the buds have no ${if (viaRfcomm) "Classic" else "LE"} link here right now, so the knock waits for it") }
            return true
        }
        linkWaitNoted = false
        return false
    }
    @Volatile private var linkWaitNoted = false
    /** Play services' LE stream channel could not be found; its own warning, cleared when found or the buds go away. */
    @Volatile private var psmMissing = false

    /** A test run (test-knock) may have learned the channel or done a lookup: take the saved values. */
    private fun reloadRfcommState() {
        val p = try { RFCOMM_PORT_FILE.readText().trim().toInt() } catch (_: Throwable) { 0 }
        if (p > 0) rfcommPort = p
        val t = try { RFCOMM_LOOKUP_FILE.readText().trim().toLong() } catch (_: Throwable) { 0L }
        if (t > rfcommLookupAt) rfcommLookupAt = t
    }

    @Volatile private var lookupWaitNoted = -1L
    /** Says once per lookup that the knock waits for the next allowed lookup. */
    private fun noteLookupWait(now: Long) {
        if (lookupWaitNoted == rfcommLookupAt) return
        lookupWaitNoted = rfcommLookupAt
        log("pop-up guard: no RFCOMM channel is known and the last lookup was ${(now - rfcommLookupAt) / 60_000} minutes ago; no knock until a lookup is allowed again (a lookup leaks file handles in this device's Bluetooth)")
        health("popup-guard-lookup", "info", "waiting until a channel lookup is allowed again (at most one per 6 hours, because each lookup leaks file handles in this device's Bluetooth)")
    }

    private val isConnectedOnTransport by lazy {
        try { BluetoothDevice::class.java.getMethod("isConnected", Int::class.javaPrimitiveType) } catch (_: Throwable) { null }
    }
    /** The buds' link on one transport (1 Classic, 2 LE); any link if this Android version cannot say which; null
     *  when Android could not be asked. */
    private fun linkUpOrNull(d: BluetoothDevice, transport: Int): Boolean? = try {
        val m = isConnectedOnTransport
        call { if (m != null) m.invoke(d, transport) as Boolean else isConnected.invoke(d) as Boolean }
    } catch (_: Throwable) { null }

    /**
     * The knock (see the top of this section): on the Googlebook it opens Play services' LE stream channel to the buds
     * for a moment (never the Classic link); on the tablet, whose Play services uses the Classic form of the Message
     * Stream, it opens the saved RFCOMM channel. Play services re-opens its own stream within seconds, and the buds then
     * report their battery to every connected device. Checks afterwards that the report really arrived. One knock at a
     * time, hard time limits, and the channel is always closed.
     */
    @Volatile private var knockConnector: Thread? = null
    @Volatile private var stuckConnectorNoted: Thread? = null

    private fun knock(d: BluetoothDevice, why: String) {
        if (knocking || System.currentTimeMillis() < knockBusyUntil) return
        // The user's decision, 2026-12-17: on a device without LE Audio (the Lenovo Tab P12) a knock goes over the buds' Classic
        // link and breaks Play services' Classic connection, which then calls the buds again. While the buds stream
        // LE Audio from another device (the Googlebook), that Classic traffic made them flange. So such a device knocks
        // only while it plays audio to the buds itself.
        val route = audioRoute(d)
        if (hasLeAudio() == false && route != "a2dp") {
            if (!idleKnockSkipNoted) { idleKnockSkipNoted = true; log("pop-up guard: no knock while this device plays no audio to the buds (its knock would wake their Classic link while they may stream from another device)") }
            knockBusyUntil = System.currentTimeMillis() + KNOCK_AFTER_MS
            return
        }
        // The user's decision, 2026-12-17: a knock while the buds play LE Audio from this device makes them push their battery
        // level to every device, which woke the Tab P12's Classic link for about 14 s and flanged in bursts every
        // 1.5 minutes. So no knock while audio plays to the buds over LE Audio; the knocks resume after playback.
        if (route == "le") {
            if (!leKnockSkipNoted) { leKnockSkipNoted = true; log("pop-up guard: no knock while audio plays to the buds over LE Audio (a knock makes them wake their other devices' links)") }
            knockBusyUntil = System.currentTimeMillis() + 10_000L
            return
        }
        idleKnockSkipNoted = false; leKnockSkipNoted = false
        // A knock whose connect hangs inside Bluetooth still holds its thread: never start a second one next to it.
        val stuck = knockConnector
        if (stuck?.isAlive == true) {
            knockBusyUntil = System.currentTimeMillis() + KNOCK_AFTER_MS
            if (stuckConnectorNoted !== stuck) { stuckConnectorNoted = stuck; log("pop-up guard: the last knock's connect has not returned yet; no new knock until it has") }
            return
        }
        val viaRfcomm = KNOCK_RFCOMM_FILE.exists()
        // The link check comes before any log read (the LE form looks its channel up in the log).
        if (linkUpOrNull(d, if (viaRfcomm) 1 else 2) == false) {
            knockBusyUntil = System.currentTimeMillis() + KNOCK_AFTER_MS
            log("pop-up guard: did not knock, because the buds have no ${if (viaRfcomm) "Classic" else "LE"} link here right now")
            return
        }
        val psm = if (viaRfcomm) 0 else streamPsmFor(d)
        if (psm == null) {
            // Wait the normal interval (no log reads every few seconds), warn once, and let the usual rules clear the
            // warning when the buds report again or are put away.
            knockBusyUntil = System.currentTimeMillis() + KNOCK_AFTER_MS
            if (!psmMissing) {
                psmMissing = true
                log("pop-up guard: could not determine Play services' LE stream channel to the buds (Bluetooth's process, Play services' user id or the Bluetooth log line was missing); trying again every ${KNOCK_AFTER_MS / 1000} s")
                health("popup-guard-channel", "attention", "could not determine Play services' LE stream channel to the buds (Bluetooth's process, Play services' user id " +
                    "or the Bluetooth log line was missing), so the pop-up guard cannot knock (since ${now()})")
            }
            return
        }
        if (psmMissing) {
            psmMissing = false
            health("popup-guard-channel", "ok", "found Play services' LE stream channel to the buds again (${now()})")
        }
        if (viaRfcomm && rfcommPort <= 0) reloadRfcommState()
        if (viaRfcomm && rfcommPort <= 0) {
            // No channel known: a lookup leaks file handles in this Bluetooth (see rfcommPort), so at most one per 6 h.
            val nowL = System.currentTimeMillis()
            if (rfcommLookupAt - nowL > RFCOMM_LOOKUP_GAP_MS) setRfcommLookupAt(nowL)
            val sinceLookup = nowL - rfcommLookupAt
            if (sinceLookup < RFCOMM_LOOKUP_GAP_MS) {
                knockBusyUntil = System.currentTimeMillis() + KNOCK_AFTER_MS
                noteLookupWait(System.currentTimeMillis())
                return
            }
        }
        // Last check right before the knock: connecting to buds whose link just ended would page them and could bring
        // the link back, against the rule that a manual disconnect stays off.
        if (linkUpOrNull(d, if (viaRfcomm) 1 else 2) != true) {
            knockBusyUntil = System.currentTimeMillis() + KNOCK_AFTER_MS
            log("pop-up guard: did not knock, because the buds' ${if (viaRfcomm) "Classic" else "LE"} link was not confirmed up at the moment of the knock")
            return
        }
        if (viaRfcomm && rfcommPort <= 0) setRfcommLookupAt(System.currentTimeMillis())
        knocking = true
        val startedWall = System.currentTimeMillis()
        knockBusyUntil = startedWall + KNOCK_VERIFY_MS + 2_000
        val ageS = if (lastReportWall > 0) (startedWall - lastReportWall) / 1000 else -1
        Thread({
            var sock: android.bluetooth.BluetoothSocket? = null
            var opened = false
            var result: String
            val port = rfcommPort
            val what = if (!viaRfcomm) "LE channel $psm" else if (port > 0) "RFCOMM channel $port" else "the RFCOMM Message Stream"
            try {
                sock = if (!viaRfcomm) d.createInsecureL2capChannel(psm)
                    else if (port > 0) BluetoothDevice::class.java.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                        .invoke(d, port) as android.bluetooth.BluetoothSocket
                    else d.createRfcommSocketToServiceRecord(MESSAGE_STREAM_UUID)
                val s = sock
                var connectError: Throwable? = null
                val connector = Thread({ try { s.connect() } catch (e: Throwable) { connectError = e } }, "budsfix-knock-connect")
                connector.isDaemon = true
                knockConnector = connector
                connector.start()
                connector.join(KNOCK_CONNECT_LIMIT_MS)
                opened = s.isConnected
                result = if (opened) "opened $what" else "could not open $what (${connectError ?: "no answer within ${KNOCK_CONNECT_LIMIT_MS / 1000} s"})"
                // After a lookup, keep the channel Android found, even when the buds refused the connection (normal on
                // the tablet): another lookup would leak again. mPort stays 0 or negative when none was found.
                if (viaRfcomm && port == 0) {
                    val found = try {
                        android.bluetooth.BluetoothSocket::class.java.getDeclaredField("mPort").apply { isAccessible = true }.getInt(s)
                    } catch (_: Throwable) { 0 }
                    if (found > 0) {
                        setRfcommPort(found)
                        log("pop-up guard: the lookup found the Message Stream on RFCOMM channel $found; kept for later knocks")
                        health("popup-guard-lookup", "ok", "the pop-up guard knocks on RFCOMM channel $found")
                    }
                }
                if (opened) SystemClock.sleep(200)
            } catch (e: Throwable) {
                result = "failed: $e"
            } finally {
                try { sock?.close() } catch (_: Throwable) {}
                knocking = false
            }
            val took = System.currentTimeMillis() - startedWall
            synchronized(knockTimes) {
                knockTimes.addLast(startedWall)
                while (knockTimes.isNotEmpty() && startedWall - knockTimes.first() > 3_600_000) knockTimes.removeFirst()
            }
            log("pop-up guard: knocked ($why, last report ${if (ageS >= 0) "$ageS s" else "unknown"} ago): $result, in $took ms")
            if (!opened) {
                // On RFCOMM a refusal is normal (Play services holds the channel) and still knocks its stream, so the
                // learned channel is kept; see rfcommPort for why a new lookup is expensive.
                if (!viaRfcomm) { streamPsm = 0; streamPsmFor = "" }
                // An RFCOMM attempt that the buds refuse can still knock Play services' stream off (seen on the
                // tablet 2026-11-11), so it is judged by the report below, like a knock that opened.
                if (!viaRfcomm) {
                    // Wait the normal interval before the next try (2026-11-19 07:07: unreachable buds were
                    // knocked every 21 s otherwise).
                    knockBusyUntil = System.currentTimeMillis() + KNOCK_AFTER_MS
                    // On the worker, like the guard's own clearing of this warning, so neither can undo the other halfway.
                    val r = result
                    worker.post { guardFailedAt = System.currentTimeMillis(); health("popup-guard", "attention", "the last knock did not work ($r) at ${now()}") }
                    return@Thread
                }
            }
            // Did Play services re-open its stream and get the buds' report?
            worker.postDelayed({
                val t = latestReportFromLog()
                if (t != null && t >= startedWall) {
                    if (t > lastReportWall) lastReportWall = t
                    rfcommMisses = 0
                    log("pop-up guard: Play services got the buds' report ${(t - startedWall) / 100 / 10.0} s after the knock")
                    guardFailedAt = 0L
                    health("popup-guard", "ok", "kept Google's pop-up current; ${synchronized(knockTimes) { knockTimes.size }} knocks in the last hour")
                } else {
                    knockBusyUntil = System.currentTimeMillis() + KNOCK_AFTER_MS
                    guardFailedAt = System.currentTimeMillis()
                    if (viaRfcomm && rfcommPort > 0 && ++rfcommMisses >= RFCOMM_RELEARN_MISSES &&
                        System.currentTimeMillis() - rfcommLookupAt > RFCOMM_LOOKUP_GAP_MS) {
                        log("pop-up guard: $rfcommMisses knocks on RFCOMM channel $rfcommPort in a row brought no report; looking the channel up again at the next knock")
                        rfcommMisses = 0
                        setRfcommPort(0)
                        health("popup-guard-lookup", "info", "the pop-up guard looks the RFCOMM channel up again at the next knock, because the last knocks brought no report")
                    }
                    log("pop-up guard: no report from the buds within ${KNOCK_VERIFY_MS / 1000} s of the knock")
                    health("popup-guard", "attention", "after the knock at ${now()}, Play services got no report from the buds within " +
                        "${KNOCK_VERIFY_MS / 1000} s")
                }
            }, KNOCK_VERIFY_MS)
        }, "budsfix-knock").apply { isDaemon = true; start() }
    }

    // ---- Evidence recorder (read only) ------------------------------------------------------------------

    /**
     * Saves what the owner would see and why, at a "buds unknown" event: the Fast Pair pop-up's text right away
     * and 5 and 30 seconds later, Play services' Fast Pair battery log lines from the minutes before, and the
     * earbuds' connection. Reads only; at most once a minute; the folder never grows past EVIDENCE_CAP_BYTES.
     * Runs on its own thread, so the fix itself is never delayed.
     */
    private fun recordEvidence(d: BluetoothDevice, what: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastEvidenceAt < EVIDENCE_MIN_GAP_MS) return
        lastEvidenceAt = now
        val connectedNow = connected(d)
        Thread({
            try {
                val used = EVIDENCE_DIR.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                if (used > EVIDENCE_CAP_BYTES) { logError("evidence-full", "evidence folder is full; not recording"); return@Thread }
                val stamp = SimpleDateFormat("yyyy-MM-dd/HHmmss", Locale.US).format(Date())
                // The user's decision (2026-12-17): records must not take up much space; at most EVIDENCE_PER_DAY a day.
                val today = File(EVIDENCE_DIR, stamp.substringBefore('/')).list()?.size ?: 0
                if (today >= EVIDENCE_PER_DAY) { logError("evidence-day", "already $today evidence records today; not recording more until tomorrow"); return@Thread }
                val f = File(EVIDENCE_DIR, "$stamp.txt")
                f.parentFile?.mkdirs()
                val out = StringBuilder()
                out.append("event ${now()}: $what\n")
                out.append("device: ${android.os.Build.MODEL}; buds connected to this device: $connectedNow\n")
                out.append("pop-up now: ${popupText()}\n")
                val logs = runBounded(listOf("/system/bin/logcat", "-d", "-b", "main", "-v", "threadtime", "-t", "6000"),
                    4 * 1024 * 1024, LOG_DEADLINE_MS)
                out.append("--- Play services Fast Pair battery lines (last 6000 log lines; ended by ${logs.ended}) ---\n")
                logs.text.lineSequence().filter { line ->
                    line.contains("FastPairBattery") || line.contains("DeviceInfoGroupListener") || line.contains("BatteryNotification") ||
                        line.contains("ConnectionSwitch") || line.contains("SassDevice") || line.contains("EventStream")
                }.toList().takeLast(400).forEach { out.append(it).append('\n') }
                SystemClock.sleep(5_000)
                out.append("pop-up 5 s later: ${popupText()}\n")
                SystemClock.sleep(25_000)
                out.append("pop-up 30 s later: ${popupText()}\n")
                f.writeText(out.toString())
                log("evidence saved: ${f.path}")
            } catch (e: Throwable) {
                log("evidence recording failed: $e")
            }
        }, "budsfix-evidence").apply { isDaemon = true }.start()
    }

    /** The Fast Pair battery pop-up's text from the active notifications, or a note that none is showing. */
    private fun popupText(): String {
        val r = runBounded(listOf("/system/bin/dumpsys", "notification", "--noredact"), 4 * 1024 * 1024, LOG_DEADLINE_MS)
        if (r.ended != "done") return "(could not read the notifications: ${r.ended})"
        val active = r.text.substringBefore("mArchive=")
        val ticker = active.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("tickerText=") && it.contains(" Battery: ") }
        return ticker?.removePrefix("tickerText=") ?: "(no Fast Pair battery pop-up showing)"
    }

    // ---- Wireless debugging keeper (only with KEEP_WD_FILE) -----------------------------------------------

    /**
     * Android switches Wireless debugging off whenever Wi-Fi disconnects, even for a second. This switches it
     * back on, but only when Android's own log says a Wi-Fi drop caused it ("... Disabling adbwifi." from
     * AdbDebuggingManager), never when the person switched it off, only once Wi-Fi is connected again, and at
     * most 3 times an hour.
     */
    /** The crash times the Bluetooth manager lists for this boot ("MM-dd HH:mm:ss.SSS"), or null if unreadable. */
    private fun btCrashTimes(report: String): List<String>? {
        val lines = report.lineSequence().toList()
        val i = lines.indexOfFirst { it.startsWith("Bluetooth crashed ") && (it.trimEnd().endsWith("times") || it.trimEnd().endsWith(" time")) }
        if (i < 0) return null
        val n = lines[i].removePrefix("Bluetooth crashed ").substringBefore(' ').toIntOrNull() ?: return null
        val times = lines.drop(i + 1).takeWhile { Regex("^\\s+\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\s*$").matches(it) }.map { it.trim() }
        // The listed times are what is compared (the manager may keep fewer than the count says).
        return if (n >= 0) times else null
    }

    /**
     * The wall-clock time of one entry of the crash list ("MM-dd HH:mm:ss.SSS"), or null. The list has no year: this
     * year, or last year if that would lie in the future (a crash on December 31 checked on January 1).
     */
    private fun crashWall(time: String): Long? {
        val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val fmt = SimpleDateFormat("yyyy MM-dd HH:mm:ss.SSS", Locale.US)
        return try {
            fmt.parse("$year $time")?.time?.let { t ->
                if (t > System.currentTimeMillis() + 86_400_000L) fmt.parse("${year - 1} $time")?.time else t
            }
        } catch (_: Throwable) { null }
    }

    /** Writes a small state file through a temporary file and a rename, so a kill mid-write never leaves it empty. */
    private fun writeAtomic(f: File, text: String) {
        val tmp = File(f.path + ".new")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) f.writeText(text)
    }

    /** See BT_CRASH_DIR. Runs on the worker; the saving itself runs on its own thread. */
    private fun checkBtCrashes() {
        lastBtCrashCheck = SystemClock.elapsedRealtime()
        if (btCrashSaving) return
        try {
            val r = runBounded(listOf("/system/bin/dumpsys", "bluetooth_manager"), BT_DUMP_CAP_BYTES, LOG_DEADLINE_MS)
            if (r.ended != "done") { health("bt-crash-recorder", "info", "the last check could not read the whole Bluetooth manager report (it ended at its ${if (r.ended == "cap") "size limit" else "time limit"}); it tries again in 10 minutes"); return }
            val times = btCrashTimes(r.text) ?: run {
                health("bt-crash-recorder", "attention", "the Bluetooth manager report no longer lists Bluetooth's crashes in the form the recorder reads (after an update?), so crashes are not recorded")
                return
            }
            val boot = bootId()
            val saved = try { BT_CRASH_SEEN_FILE.readText().trim().split('|') } catch (_: Throwable) { null }
            val seenCount = when {
                saved == null || saved.size < 2 -> { // first run ever: start counting from now, nothing to recover
                    writeAtomic(BT_CRASH_SEEN_FILE, "$boot|${times.size}\n"); return
                }
                saved[0] != boot -> 0                 // a new boot: every crash in its list is new
                else -> saved[1].toIntOrNull() ?: times.size
            }
            // Android lists the handle guard's planned restarts as crashes too; they are not recorded.
            val own = HandleGuard.plannedAmong(times.map { crashWall(it) })
            val count = "${times.size - own.size} this boot" + if (own.isEmpty()) "" else ", and ${own.size} planned restarts"
            if (times.size <= seenCount) {
                if (times.size < seenCount || saved[0] != boot) writeAtomic(BT_CRASH_SEEN_FILE, "$boot|${times.size}\n")
                // A full folder stays a warning (the next crash could not be saved either); the size is summed
                // only here, every 10 minutes, over the few files the folder holds.
                val used = try { BT_CRASH_DIR.walkTopDown().filter { it.isFile }.sumOf { it.length() } } catch (_: Throwable) { 0L }
                if (used > BT_CRASH_DIR_CAP_BYTES) {
                    if (synchronized(this) { health["bt-crash-recorder"]?.first } != "attention")
                        health("bt-crash-recorder", "attention", "the crash folder is full (${used / 1024 / 1024} MB of ${BT_CRASH_DIR_CAP_BYTES / 1024 / 1024} MB), so the next Bluetooth crash cannot be saved")
                } else health("bt-crash-recorder", "ok", "watching for Bluetooth crashes ($count)")
                return
            }
            val newTimes = times.filterIndexed { i, _ -> i >= seenCount && i !in own }
            if (newTimes.isEmpty()) {
                writeAtomic(BT_CRASH_SEEN_FILE, "$boot|${times.size}\n")
                health("bt-crash-recorder", "ok", "watching for Bluetooth crashes ($count)")
                return
            }
            // The count is saved only after the record has been written (below), so a helper that ends during the
            // save leaves the crash unsaved, and the next helper records it.
            val first = crashWall(newTimes.first()) ?: (System.currentTimeMillis() - BT_CRASH_LOG_BEFORE_MS)
            val report = r.text
            btCrashSaving = true
            Thread({
                try { saveBtCrash(newTimes, first, report) } catch (e: Throwable) { log("Bluetooth crash recorder failed: $e") } finally {
                    try { writeAtomic(BT_CRASH_SEEN_FILE, "$boot|${times.size}\n") } catch (_: Throwable) {}
                    btCrashSaving = false
                }
            }, "budsfix-btcrash").apply { isDaemon = true; start() }
        } catch (e: Throwable) {
            logError("btcrash", "Bluetooth crash check failed: $e")
        }
    }

    private fun saveBtCrash(newTimes: List<String>, firstWall: Long, report: String) {
        val used = BT_CRASH_DIR.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        if (used > BT_CRASH_DIR_CAP_BYTES) {
            log("Bluetooth crash recorder: Bluetooth crashed at ${newTimes.joinToString()}, but the folder is full; not recording")
            health("bt-crash-recorder", "attention", "Bluetooth crashed at ${newTimes.joinToString()}; the crash folder is full, so nothing was saved")
            return
        }
        val since = (firstWall - BT_CRASH_LOG_BEFORE_MS) / 1000.0
        val logs = runBounded(listOf("/system/bin/logcat", "-d", "-b", "main,system,crash", "-v", "threadtime",
            "-T", String.format(Locale.US, "%.3f", since)), BT_CRASH_LOG_CAP_BYTES, BT_CRASH_LOG_DEADLINE_MS)
        val stamp = SimpleDateFormat("yyyy-MM-dd/HHmmss", Locale.US).format(Date())
        val f = File(BT_CRASH_DIR, "$stamp-bluetooth-crash.txt.gz")
        f.parentFile?.mkdirs()
        java.util.zip.GZIPOutputStream(java.io.FileOutputStream(f)).bufferedWriter(Charsets.UTF_8).use { w ->
            w.write("Bluetooth crashed at: ${newTimes.joinToString()}\n")
            w.write("saved at ${now()} on ${android.os.Build.MODEL}, build ${android.os.Build.FINGERPRINT}\n")
            w.write("system log from ${BT_CRASH_LOG_BEFORE_MS / 60_000} minutes before the first crash (ended by ${logs.ended}, ${logs.text.length} characters):\n")
            w.write(logs.text)
            w.write("\n--- Bluetooth manager report (dumpsys bluetooth_manager) ---\n")
            w.write(report)
        }
        log("Bluetooth crash recorder: Bluetooth crashed at ${newTimes.joinToString()}; saved the logs from ${BT_CRASH_LOG_BEFORE_MS / 60_000} minutes before to ${f.path}")
        health("bt-crash-recorder", "info", "Bluetooth crashed at ${newTimes.joinToString()}; the logs from before it are saved in ${f.path}")
    }

    /** Runs from the 30 s check; see VANTAGE_ACT_FILE. Cheap unless an unpaired LE link has been open for minutes. */
    /** Whether Lenovo Vantage is installed (checked once): without it there is nothing to look for. */
    private val vantageInstalled by lazy { versionOf(VANTAGE_PKG) != null }
    /** Addresses whose last report showed other holders: not looked at again for 10 minutes (the user's decision, 2026-12-17). */
    private val vantageSkipUntil = HashMap<String, Long>()

    private fun vantageLinkCheck() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastVantageCheck < VANTAGE_CHECK_EVERY_MS || NO_VANTAGE_CHECK_FILE.exists()) return
        lastVantageCheck = now
        if (!vantageInstalled) return
        try {
            val bm = context?.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager? ?: return
            val connected = call { bm.getConnectedDevices(7 /* GATT */) } ?: return
            val unpaired = connected.filter { call { it.bondState } != BluetoothDevice.BOND_BONDED && !isPixelBuds(it) }
            leFirstSeen.keys.retainAll(unpaired.map { it.address }.toSet())
            vantageLogged.keys.retainAll(unpaired.map { it.address }.toSet())
            vantageSkipUntil.keys.retainAll(unpaired.map { it.address }.toSet())
            for (d in unpaired) leFirstSeen.putIfAbsent(d.address, now)
            val old = unpaired.filter { now - (leFirstSeen[it.address] ?: now) >= VANTAGE_LINK_MIN_AGE_MS && now >= (vantageSkipUntil[it.address] ?: 0L) }
            if (old.isEmpty() || now - lastBtDump < VANTAGE_DUMP_MIN_GAP_MS) return
            lastBtDump = now
            val r = runBounded(listOf("/system/bin/dumpsys", "bluetooth_manager"), BT_DUMP_CAP_BYTES, LOG_DEADLINE_MS)
            if (r.ended != "done") { log("Vantage link check: the Bluetooth report ended by ${r.ended}; skipped"); return }
            val tz = java.util.TimeZone.getDefault()
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).apply { timeZone = tz }
            for (d in old) {
                val tail = d.address.takeLast(5).lowercase(Locale.US)
                val line = r.text.lineSequence().filter { it.contains("stack::gatt") && it.contains("xx:xx:xx:xx:$tail, BT_TRANSPORT_LE, state:") }
                    .lastOrNull() ?: continue
                if (!line.contains("state: GATT_CH_OPEN") || !line.contains("ACL holders app_id:")) continue
                val holders = Regex("([A-Za-z0-9_.\\[\\]]+) \\((\\d+)\\)").findAll(line.substringAfter("ACL holders app_id:")).map { it.groupValues[1] }.toList()
                if (holders.isEmpty() || holders.any { it != VANTAGE_PKG }) { vantageSkipUntil[d.address] = now + 10 * 60_000L; continue }
                val stamp = Regex("(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3})").find(line)?.groupValues?.get(1) ?: continue
                val since = try { fmt.parse(stamp)?.time } catch (_: Throwable) { null } ?: continue
                val heldMs = System.currentTimeMillis() - since
                if (heldMs < VANTAGE_ONLY_MIN_MS) continue
                val who = "an unpaired LE device (..${d.address.takeLast(5)})"
                if (!VANTAGE_ACT_FILE.exists()) {
                    if (now - (vantageLogged[d.address] ?: 0L) >= 10 * 60_000L) {
                        vantageLogged[d.address] = now
                        log("Vantage link check (log only): would close the link to $who, held only by Lenovo Vantage for ${heldMs / 1000} s")
                    }
                    continue
                }
                val code = try { call { BluetoothDevice::class.java.getMethod("disconnectAcl", Int::class.javaPrimitiveType).invoke(d, 2 /* LE */) } } catch (e: Throwable) { "failed: ${e.cause ?: e}" }
                log("Vantage link check: closed the link to $who, held only by Lenovo Vantage for ${heldMs / 1000} s (request $code)")
                health("vantage-links", "ok", "closed a link held only by Lenovo Vantage (${now()})")
            }
        } catch (e: Throwable) {
            logError("vantage", "Vantage link check failed: $e")
        }
    }

    @Volatile private var wdOffNotWifiAt = 0L
    /** The log line that showed Android switched Wireless debugging off because of Wi-Fi, kept until it is on again. */
    @Volatile private var wdWifiCause: String? = null

    private fun keepWirelessDebugging() {
        if (!KEEP_WD_FILE.exists()) return
        try {
            val setting = runBounded(listOf("/system/bin/settings", "get", "global", "adb_wifi_enabled"), 4096, 5_000)
            if (setting.ended != "done") return
            val now = System.currentTimeMillis()
            if (setting.text.trim() == "1") { wdLastOnAt = now; wdOffNotWifiAt = 0L; wdWifiCause = null; health("wireless-debugging", "ok", "Wireless debugging is on"); return }
            // Off and not because of Wi-Fi when last looked: read the log again only every 5 minutes (the user's decision,
            // 2026-12-17), not at every 30 s check.
            if (wdOffNotWifiAt > 0 && now - wdOffNotWifiAt < 5 * 60_000L) return
            // The hour's limit first, so a reached limit costs no further reads.
            while (wdSwitchOns.isNotEmpty() && now - wdSwitchOns.first() > 60 * 60_000) wdSwitchOns.removeFirst()
            if (wdSwitchOns.size >= 3) {
                health("wireless-debugging", "attention", "Wi-Fi keeps dropping, so Wireless debugging was switched back on 3 times " +
                    "this hour; not switching it on again until the hour is over")
                return
            }
            // Off. Was it Android, because of Wi-Fi? Look only at lines since it was last seen on (or the last
            // 10 minutes if this helper has not seen it on yet). A Wi-Fi cause found once is kept until it is on
            // again, so while Wi-Fi stays down the later checks only ask Wi-Fi, not the log.
            val cause = wdWifiCause ?: run {
                val since = if (wdLastOnAt > 0) wdLastOnAt else now - 10 * 60_000
                val log = runBounded(listOf("/system/bin/logcat", "-d", "-b", "system", "-v", "epoch", "-s", "AdbDebuggingManager:I"),
                    LOG_CAP_BYTES, LOG_DEADLINE_MS)
                if (log.ended != "done") return
                log.text.lines().lastOrNull { line ->
                    val t = line.trim().substringBefore(' ').toDoubleOrNull()?.times(1000)?.toLong() ?: return@lastOrNull false
                    t >= since && line.contains("Disabling adbwifi") &&
                        (line.contains("Network disconnected") || line.contains("Wifi disabled") || line.contains("wifi network change") ||
                            line.contains("BSSID"))
                }
            }
            if (cause == null) {
                wdOffNotWifiAt = now
                health("wireless-debugging", "info", "Wireless debugging is off, and not because of Wi-Fi, so it is left off")
                return
            }
            wdOffNotWifiAt = 0L
            wdWifiCause = cause
            val wifi = runBounded(listOf("/system/bin/cmd", "wifi", "status"), 64 * 1024, 5_000)
            if (wifi.ended != "done" || !wifi.text.lines().any { it.startsWith("Wifi is connected") }) return // next check
            val reason = cause.substringAfter("AdbDebuggingManager:").trim()
            runBounded(listOf("/system/bin/settings", "put", "global", "adb_wifi_enabled", "1"), 4096, 5_000)
            val after = runBounded(listOf("/system/bin/settings", "get", "global", "adb_wifi_enabled"), 4096, 5_000)
            wdSwitchOns.addLast(now)
            if (after.text.trim() == "1") {
                wdLastOnAt = now
                log("Wireless debugging: Android switched it off after a Wi-Fi drop (\"$reason\"); switched it back on")
                health("wireless-debugging", "ok", "switched Wireless debugging back on after a Wi-Fi drop at ${now()}")
            } else {
                log("Wireless debugging: tried to switch it back on after a Wi-Fi drop, but it is still off")
            }
        } catch (e: Throwable) {
            logError("wd", "Wireless debugging check failed: $e")
        }
    }

    // ---- The saved reading (survives helper restarts within the same boot) ---------------------------

    private fun bootId(): String = try { File("/proc/sys/kernel/random/boot_id").readText().trim() } catch (_: Throwable) { "" }

    /** Writes every watched headset's latest real reading and connection state to LAST_REAL_FILE. */
    private fun saveReadings() {
        val boot = bootId()
        if (boot.isEmpty()) return
        val body = StringBuilder()
        for ((addr, w) in watched) {
            val r = w.lastReal ?: continue
            body.append(listOf(addr, r.left, r.leftCharging, r.right, r.rightCharging, r.at, w.connectedSinceReal, w.checkedAt, boot)
                .joinToString("|")).append('\n')
        }
        try {
            val tmp = File(LAST_REAL_FILE.path + ".new")
            tmp.writeText(body.toString())
            if (!tmp.renameTo(LAST_REAL_FILE)) LAST_REAL_FILE.writeText(body.toString())
        } catch (e: Throwable) {
            log("could not save the last real reading: $e")
        }
    }

    /**
     * Takes back the reading a previous helper saved, if it is from this boot. Its time is kept, so the
     * 10 minute rule still applies to its real age. "Connected since" is kept only if the previous helper
     * saw the earbuds connected less than RESTORE_GAP_MS ago and they are connected now.
     */
    private fun restoreReading(w: Watched) {
        try {
            val boot = bootId()
            if (boot.isEmpty() || !LAST_REAL_FILE.exists()) return
            val f = LAST_REAL_FILE.readLines().map { it.split("|") }
                .firstOrNull { it.size == 9 && it[0] == w.device.address && it[8] == boot } ?: return
            val at = f[5].toLongOrNull() ?: return
            val now = SystemClock.elapsedRealtime()
            if (at > now) return
            val checkedAt = f[7].toLongOrNull() ?: 0L
            w.lastReal = Reading(f[1], f[2], f[3], f[4], at)
            w.connectedSinceReal = f[6] == "true" && now - checkedAt <= RESTORE_GAP_MS && connected(w.device)
            if (w.connectedSinceReal) w.checkedAt = now
            log("restored the last real reading saved before this start: L=${f[1]}% R=${f[3]}% " +
                "(charging ${f[2]}/${f[4]}), reported ${(now - at) / 1000} s ago" + if (w.connectedSinceReal) ", buds connected since" else "")
            health("restore-${w.device.address}", "ok", "kept the last real reading across the restart at ${now()}")
        } catch (e: Throwable) {
            log("could not restore the last real reading: $e")
        }
    }

    // ---- LE Audio auto-connect (second job) -----------------------------------------------------------

    private class BtProcess(val pid: String, val id: String, val ageMs: Long)

    @Volatile private var btPidCache: String? = null // also read by the stream guard's thread

    private fun cmdline(pid: String): String? = try {
        File("/proc/$pid/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8)
    } catch (_: Throwable) { null }

    /**
     * The running Bluetooth process, or null if there is none or more than one (a user switch). While the
     * process found last time is still alive, only that one is checked; otherwise all processes are read.
     */
    private fun bluetoothProcess(): BtProcess? {
        btPidCache?.let { pid ->
            val name = cmdline(pid)
            if (name != null && (name in BT_NAMES || BT_NAME_PATTERN.matches(name))) return describeBt(pid)
            btPidCache = null
        }
        val found = ArrayList<String>()
        for (p in File("/proc").list() ?: return null) {
            if (p.isEmpty() || !p.all { it.isDigit() }) continue
            val name = try { File("/proc/$p/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8) } catch (_: Throwable) { continue }
            if (name in BT_NAMES) { found += p; continue }
            // A renamed Bluetooth app (an update could rename it): a package-like name ending in
            // "bluetooth" that runs as Bluetooth's user id. The Bluetooth hardware service runs as the
            // same id, but its name is a file path, so the pattern does not match it.
            if (BT_NAME_PATTERN.matches(name)) {
                val uid = try { File("/proc/$p/status").readLines().firstOrNull { it.startsWith("Uid:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull() } catch (_: Throwable) { null }
                if (uid != null && uid % 100_000 == BT_APP_ID) found += p
            }
        }
        if (found.size != 1) return null
        btPidCache = found[0]
        return describeBt(found[0])
    }

    private fun describeBt(pid: String): BtProcess? {
        val stat = try { File("/proc/$pid/stat").readText() } catch (_: Throwable) { return null }
        // Field 22 (start time, in clock ticks since boot) counted after the ")" that ends the name.
        val start = stat.substringAfterLast(')').trim().split(' ').getOrNull(19)?.toLongOrNull() ?: return null
        val ticks = android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK).takeIf { it > 0 } ?: 100L
        return BtProcess(pid, "$pid:$start", SystemClock.elapsedRealtime() - start * 1000 / ticks)
    }

    /** The output of a bounded command and why it ended: "done", "cap" or "deadline". */
    private class Bounded(val text: String, val ended: String)

    /**
     * Runs a command with a total deadline and a size cap, reading its output WHILE it writes. At the cap
     * the reader closes the pipe, so the command gets an error instead of waiting on a full pipe; at the
     * deadline the pipe is closed and the command is stopped.
     */
    private fun runBounded(cmd: List<String>, capBytes: Int, deadlineMs: Long): Bounded {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = ByteArrayOutputStream()
        val capped = java.util.concurrent.atomic.AtomicBoolean(false)
        val reader = Thread({
            try {
                p.inputStream.use { s ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = s.read(buf)
                        if (n < 0) break
                        if (out.size() + n > capBytes) { capped.set(true); break }
                        out.write(buf, 0, n)
                    }
                }
            } catch (_: Throwable) {}
        }, "budsfix-reader").apply { isDaemon = true; start() }
        val finished = p.waitFor(deadlineMs, TimeUnit.MILLISECONDS)
        if (!finished || capped.get()) {
            try { p.inputStream.close() } catch (_: Throwable) {}
            p.destroyForcibly()
        }
        reader.join(2_000)
        val ended = when { capped.get() -> "cap"; !finished -> "deadline"; else -> "done" }
        return Bounded(synchronized(out) { out.toString(Charsets.UTF_8.name()) }, ended)
    }

    /**
     * The buds' latest LE Audio connection state as Bluetooth's own log reports it ("CONNECTING_AUTOCONNECT"
     * means on the auto-connect list), "NONE" if the log has no state change for them, or null if the
     * log could not be read. Only lines of the given Bluetooth process are read.
     */
    private fun nativeLeState(bt: BtProcess, d: BluetoothDevice): String? {
        val tail = d.address.takeLast(5).lowercase(Locale.US)
        val r = try {
            runBounded(listOf("/system/bin/logcat", "-d", "-b", "main,system", "--pid=${bt.pid}",
                "-e", "SetConnectionState: [0-9a-fx:]*$tail,"), LOG_CAP_BYTES, LOG_DEADLINE_MS)
        } catch (_: Throwable) { null } ?: return null
        if (r.ended != "done") return null // cut off: the latest line may be missing
        val text = r.text
        val last = text.lineSequence().lastOrNull { it.contains("SetConnectionState:") && it.contains(" --> ") } ?: return "NONE"
        return last.substringAfter(" --> ").trim().substringBefore(' ')
    }

    private fun isArmedOrConnected(state: String?) =
        state == "CONNECTING_AUTOCONNECT" || state == "CONNECTED" || state == "CONNECTED_AUTOCONNECT_GETTING_READY"

    /** Once per Bluetooth start: make sure the Pixel Buds are on LE Audio's auto-connect list (see the top). */
    private val rearmLater = Runnable { try { maybeRearm() } catch (e: Throwable) { logError("rearm", "LE Audio step failed: $e") } }

    private fun maybeRearm() {
        if (rearmBusy) return
        val bt = bluetoothProcess()
        if (bt == null) {
            // Two processes during a user switch are normal for a moment; only a lasting absence is a problem.
            if (++missingBtProcess >= 3) health("bt-process", "attention", "could not find Bluetooth's process, so the LE Audio " +
                "step cannot tell when Bluetooth starts")
            return
        }
        missingBtProcess = 0
        health("bt-process", "ok", "found Bluetooth's process")
        val done = try { REARM_FILE.readText().trim() } catch (_: Throwable) { "" }
        if (done == bt.id) return
        // While the log watch replays the lines a stopped helper missed, a manual disconnect may not be known yet:
        // wait for it, so the step never reconnects buds that were disconnected by hand.
        if (!testForce && StreamGuard.isRunning() && !StreamGuard.logWatchHealthy()) {
            worker.removeCallbacks(rearmLater); worker.postDelayed(rearmLater, 5_000)
            return
        }
        val all = watched.values.map { it.device }.filter { isPixelBuds(it) }
        // Buds disconnected by hand stay disconnected (the user's decision, 2026-12-17): no repair for them while the block
        // stands. Not saved as done, so the step runs once the block has ended; a change in which buds are blocked
        // gives the step its tries again.
        val blocked = if (testForce) all.filter { testBlocked(it) } else all.filter { ReconnectAssist.isBlocked(it) }
        rearmSkippedBlocked = blocked.isNotEmpty()
        val blockedKey = blocked.joinToString { it.address }
        if (blockedKey != rearmBlockedKey) { rearmBlockedKey = blockedKey; rearmTries = 0 }
        if (rearmFor != bt.id) { rearmFor = bt.id; rearmTries = 0 }
        if (rearmTries >= 2) return
        if (bt.ageMs < BT_SETTLE_MS) {
            worker.postDelayed(::maybeRearm, BT_SETTLE_MS - bt.ageMs + 1_000)
            return
        }
        if (blocked.isNotEmpty() && !rearmBlockNoted) {
            rearmBlockNoted = true
            log("LE Audio step: not re-applying the setting for ${blocked.joinToString { it.address.takeLast(5) }} while a manual disconnect blocks them")
        }
        if (blocked.isEmpty()) rearmBlockNoted = false
        val buds = all - blocked.toSet()
        if (buds.isEmpty()) { testDone("no Pixel Buds to check (none paired, or a manual disconnect blocks them)"); return }
        val profiles = try {
            call { BluetoothAdapter::class.java.getMethod("getSupportedProfiles").invoke(adapter) as List<*> }
        } catch (_: Throwable) { emptyList<Any>() }
        if (profiles.isNotEmpty() && LE_AUDIO !in profiles) {
            health("le-audio", "info", "LE Audio is not in use on this device, so there is no LE Audio auto-connect list to look after")
            log("LE Audio is not in use on this device; nothing to put back on its auto-connect list")
            saveRearm(bt.id)
            testDone("LE Audio is not in use here")
            return
        }
        val ctx = context
        if (ctx == null) {
            health("le-audio", "attention", "the LE Audio step cannot run on this version, because no system context could be created")
            saveRearm(bt.id)
            testDone("no system context")
            return
        }
        rearmTries++
        rearmBusy = true
        val token = Any()
        rearmToken = token
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                worker.post {
                    // An answer that came after its wait ran out is not used.
                    if (!rearmBusy || rearmToken !== token) { closeProxy(proxy); return@post }
                    worker.removeCallbacksAndMessages(token)
                    rearm(bt, proxy, buds)
                }
            }
            override fun onServiceDisconnected(profile: Int) {}
        }
        val asked = try { call { adapter.getProfileProxy(ctx, listener, LE_AUDIO) } } catch (e: Throwable) { log("LE Audio request failed: $e"); false }
        if (!asked) {
            rearmBusy = false
            rearmToken = null
            health("le-audio", "info", "LE Audio is not available on this device")
            log("LE Audio is not available on this device; nothing to put back on its auto-connect list")
            saveRearm(bt.id)
            testDone("LE Audio is not available here")
            return
        }
        worker.postAtTime({
            rearmBusy = false
            rearmToken = null
            log("LE Audio did not answer within ${PROXY_WAIT_MS / 1000} s" + if (rearmTries < 2) "; trying again at the next check" else "; not trying again until Bluetooth restarts")
            if (rearmTries >= 2) {
                health("le-audio", "attention", "LE Audio did not answer after Bluetooth started, so the Pixel Buds' auto-connect could not be checked")
                saveRearm(bt.id)
                testDone("LE Audio did not answer")
            }
        }, token, SystemClock.uptimeMillis() + PROXY_WAIT_MS)
    }

    private fun rearm(bt: BtProcess, proxy: BluetoothProfile, buds: List<BluetoothDevice>) {
        var keepProxy = false
        try {
            val c = proxy.javaClass
            val getPolicy = c.getMethod("getConnectionPolicy", BluetoothDevice::class.java)
            val setPolicy = c.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.javaPrimitiveType)
            for (d in buds) {
                val name = "${d.name} (${d.address.takeLast(5)})"
                val policy = call { getPolicy.invoke(proxy, d) as Int }
                val state = call { proxy.getConnectionState(d) }
                if (policy != POLICY_ALLOWED) {
                    report(name, "info", "LE Audio is switched off for them in their Bluetooth settings (setting $policy); left that way")
                    continue
                }
                if (state == STATE_CONNECTED || state == STATE_CONNECTING) {
                    report(name, "ok", "already ${if (state == STATE_CONNECTED) "connected" else "connecting"} over LE Audio; nothing changed")
                    continue
                }
                val logged = nativeLeState(bt, d)
                if (testForce) log("test: the log says $logged; re-applying anyway")
                if (!testForce && isArmedOrConnected(logged)) {
                    report(name, "ok", "already on LE Audio's auto-connect list; nothing changed")
                    continue
                }
                // A manual disconnect seen since the list was made (the decision can be up to 15 s old): leave them.
                if (!testForce && ReconnectAssist.isBlocked(d)) {
                    rearmSkippedBlocked = true // not saved as done: the step runs again once the block has ended
                    report(name, "info", "disconnected by hand since this step started; left alone until that block ends")
                    continue
                }
                // Not on the list (or the log could not tell): re-apply the allowed setting.
                val why = when (logged) {
                    null -> "the system log could not be read"
                    "NONE" -> "the system log shows they were never put back on LE Audio's auto-connect list"
                    else -> "the system log shows them as $logged"
                }
                if (call { setPolicy.invoke(proxy, d, POLICY_ALLOWED) as Boolean }) {
                    report(name, "ok", "re-applied their allowed LE Audio setting ($why), so they are back on LE Audio's auto-connect list")
                    keepProxy = true
                    worker.postDelayed({ verify(bt, proxy, d, name, 1) }, VERIFY_AFTER_MS)
                } else {
                    report(name, "attention", "re-applying their LE Audio setting was refused ($why); they may not connect by themselves " +
                        "until you tap Connect once")
                }
            }
            // With blocked buds left out, the step is not done yet: it runs for them once their block has ended.
            if (!rearmSkippedBlocked) saveRearm(bt.id)
        } catch (e: Throwable) {
            log("LE Audio step failed: $e${e.cause?.let { " / $it" } ?: ""}")
            health("le-audio", "attention", "the LE Audio step failed after Bluetooth started: $e")
        } finally {
            if (!keepProxy) closeProxy(proxy)
            rearmBusy = false
            rearmToken = null
            if (!keepProxy) testDone("nothing was re-applied")
        }
    }

    /** After re-applying: confirms the buds are connected or back on the auto-connect list. */
    private fun verify(bt: BtProcess, proxy: BluetoothProfile, d: BluetoothDevice, name: String, attempt: Int) {
        var again = false
        try {
            val state = try { call { proxy.getConnectionState(d) } } catch (_: Throwable) { -1 }
            if (state == STATE_CONNECTED) { report(name, "ok", "re-applied their LE Audio setting; confirmed connected over LE Audio"); return }
            val logged = nativeLeState(bt, d)
            when {
                isArmedOrConnected(logged) -> report(name, "ok", "re-applied their LE Audio setting; confirmed back on LE Audio's auto-connect list")
                logged == "CONNECTING_BY_USER" && attempt < 2 -> again = true
                logged == "DISCONNECTED" || logged == "CONNECTING_BY_USER" ->
                    report(name, "attention", "after re-applying their LE Audio setting, LE Audio did not keep them on its auto-connect list " +
                        "(log: $logged); they may not connect by themselves until you tap Connect once")
                else -> report(name, "info", "re-applied their LE Audio setting; the system log could not confirm the result")
            }
        } finally {
            if (again) worker.postDelayed({ verify(bt, proxy, d, name, attempt + 1) }, 30_000L)
            else {
                closeProxy(proxy)
                testDone("the result was checked")
            }
        }
    }

    private fun report(name: String, level: String, text: String) {
        log("LE Audio after a Bluetooth start: $name: $text")
        health("le-audio", level, "LE Audio after the Bluetooth start at ${now()}: $name: $text")
    }

    private fun closeProxy(proxy: BluetoothProfile) {
        try { call { adapter.closeProfileProxy(LE_AUDIO, proxy) } } catch (_: Throwable) {}
    }

    /** In the test run the reconnect assist is not started, so the manual block is read from its file. */
    private fun testBlocked(d: BluetoothDevice): Boolean = try {
        MANUAL_FILE_FOR_TEST.readLines().firstOrNull()?.trim().orEmpty().equals(d.address.takeLast(5), ignoreCase = true)
    } catch (_: Throwable) { false }
    private val MANUAL_FILE_FOR_TEST = File("$DIR/reconnect-manual")

    /**
     * test-rearm-force: ONLY the LE Audio step (no battery listeners, stream guard, reconnect assist, knocks,
     * Classic link fix or recorders, so it never acts next to the running helper), ended within 120 s.
     */
    private fun runRearmTest() {
        Looper.prepareMainLooper()
        try { Class.forName("android.app.ActivityThread").getMethod("initializeMainlineModules").invoke(null) } catch (_: Throwable) {}
        shellAdapter()
        worker = SafeHandler(HandlerThread("budsfix").apply { start() }.looper)
        startWatchdog()
        worker.post {
            for (d in call { adapter.bondedDevices } ?: emptySet()) if (isPixelBuds(d)) watched[d.address] = Watched(d, Any())
            if (watched.isEmpty()) testDone("no Pixel Buds are paired")
            maybeRearm()
        }
        worker.postDelayed({ testDone("time limit of 120 s") }, 120_000L) // the longest normal run is about 80 s
        Looper.loop()
    }

    /** Ends a "test-rearm-force" run once the step has nothing more to do. */
    private fun testDone(why: String) {
        if (!testForce) return
        log("test finished: $why")
        System.exit(0)
    }

    private fun saveRearm(id: String) {
        try { REARM_FILE.writeText("$id\n") } catch (e: Throwable) { log("could not save the LE Audio step's state: $e") }
    }

    /** Read-only test: what the guard sees right now (no knock). */
    private fun testAudio() {
        Looper.prepareMainLooper()
        try { Class.forName("android.app.ActivityThread").getMethod("initializeMainlineModules").invoke(null) } catch (_: Throwable) {}
        println("adapter: way ${shellAdapter()}")
        val d = adapter.bondedDevices.firstOrNull { isPixelBuds(it) } ?: run { println("no Pixel Buds paired"); return }
        val am = context?.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager?
        println("context: ${context != null}; audio manager: ${am != null}")
        println("isMusicActive: ${try { am?.isMusicActive } catch (e: Throwable) { "failed: $e" }}")
        val getActive = try { BluetoothAdapter::class.java.getMethod("getActiveDevices", Int::class.javaPrimitiveType) } catch (e: Throwable) { println("getActiveDevices missing: $e"); null }
        for (profile in listOf(LE_AUDIO, 2)) println("active devices for profile $profile: " +
            (try { (getActive?.invoke(adapter, profile) as List<*>?)?.map { (it as? BluetoothDevice)?.address?.takeLast(5) } } catch (e: Throwable) { "failed: ${e.cause ?: e}" }))
        println("buds connected here: ${connected(d)}; audioToBuds: ${audioToBuds(d)}")
        println("latest report in Play services' log: ${latestReportFromLog()?.let { "${(System.currentTimeMillis() - it) / 1000} s ago" } ?: "none in 3 minutes"}")
        System.out.flush()
    }

    /** Test run by hand: one knock now, and whether audio plays to the buds. It uses and may update the saved RFCOMM
     *  channel and lookup time (knock-rfcomm-port, knock-rfcomm-lookup), like a real knock. */
    private fun testKnock() {
        Looper.prepareMainLooper()
        try { Class.forName("android.app.ActivityThread").getMethod("initializeMainlineModules").invoke(null) } catch (_: Throwable) {}
        println("adapter: way ${shellAdapter()}")
        val thread = HandlerThread("budsfix").apply { start() }
        worker = SafeHandler(thread.looper)
        val d = adapter.bondedDevices.firstOrNull { isPixelBuds(it) } ?: run { println("no Pixel Buds paired"); return }
        println("buds connected here: ${connected(d)}; audio playing to them: ${audioToBuds(d)}")
        val fromLog = latestReportFromLog()
        println("latest report in Play services' log: ${fromLog?.let { "${(System.currentTimeMillis() - it) / 1000} s ago" } ?: "none in the last 3 minutes"}")
        println(if (KNOCK_RFCOMM_FILE.exists()) "knock form: RFCOMM (knock-rfcomm file present)" else "Play services' LE stream channel: ${streamPsmFor(d) ?: "not found"}")
        knock(d, "test by hand")
        // The verification runs KNOCK_VERIFY_MS after the knock thread ends, which can take KNOCK_CONNECT_LIMIT_MS.
        SystemClock.sleep(KNOCK_CONNECT_LIMIT_MS + KNOCK_VERIFY_MS + 2_000)
        System.out.flush()
    }

    /** Test run by hand, changes nothing: every case of popupLimitEnd, and the log file this month's lines go to. */
    private fun testPopupLimit() {
        val e = 1_000_000L
        val cases = listOf(
            Triple("no warning standing", Triple(0L, e + 5, true), null),
            Triple("buds connected, no report since the event", Triple(e, e - 16_000, true), null),
            Triple("buds connected, a report at the same moment as the event", Triple(e, e, true), null),
            Triple("buds connected, a report after the event", Triple(e, e + 1, true), "reported"),
            Triple("buds put away, no report since", Triple(e, e - 16_000, false), "away"),
            Triple("buds put away, but a report came after the event", Triple(e, e + 1, false), "reported"))
        var failed = 0
        for ((name, input, want) in cases) {
            val got = popupLimitEnd(input.first, input.second, input.third)
            val ok = got == want
            if (!ok) failed++
            println("${if (ok) "pass" else "FAIL"}: $name: ${got ?: "keep the warning"} (expected ${want ?: "keep the warning"})")
        }
        println("this month's log file: $DIR/fix-${SimpleDateFormat("yyyy-MM", Locale.US).format(Date())}.log")
        println(if (failed == 0) "all ${cases.size} cases passed" else "$failed of ${cases.size} cases FAILED")
        System.out.flush()
    }

    /**
     * Live test run by hand, with the owner's yes and the buds connected: writes the exact pattern Fast Pair writes for
     * "both buds unknown" once (left -1 charging, right -1 charging; the case is kept), so the running helper must put
     * back the real levels within milliseconds, raise its "shown as unknown too early" warning if the buds reported less
     * than 112 s ago, knock, and end the warning when the buds report. If after 2 s the levels still read unknown (no
     * helper running), it writes the levels it read before back itself.
     */
    private fun testImitateUnknown() {
        Looper.prepareMainLooper()
        try { Class.forName("android.app.ActivityThread").getMethod("initializeMainlineModules").invoke(null) } catch (_: Throwable) {}
        println("adapter: way ${shellAdapter()}")
        val d = adapter.bondedDevices.firstOrNull { isPixelBuds(it) } ?: run { println("no Pixel Buds paired"); return }
        val before = listOf(LEFT, LEFT_CHARGING, RIGHT, RIGHT_CHARGING).associateWith { get(d, it) }
        println("before: ${describe(d)}; connected here: ${connected(d)}")
        if (level(before[LEFT]) !in 0..100 || level(before[RIGHT]) !in 0..100 || level(get(d, CASE)) !in 0..100) {
            println("the buds' or the case's level is not known right now; nothing written")
            return
        }
        for ((key, value) in listOf(LEFT to "-1", LEFT_CHARGING to "true", RIGHT to "-1", RIGHT_CHARGING to "true")) set(d, key, value)
        val t0 = SystemClock.uptimeMillis()
        println("wrote the unknown pattern at ${now()}")
        while (SystemClock.uptimeMillis() - t0 < 2_000) {
            if (level(get(d, LEFT)) in 0..100 && level(get(d, RIGHT)) in 0..100) break
            SystemClock.sleep(10)
        }
        val back = level(get(d, LEFT)) in 0..100 && level(get(d, RIGHT)) in 0..100
        println(if (back) "the levels were put back after ${SystemClock.uptimeMillis() - t0} ms: ${describe(d)}"
            else "the levels were NOT put back within 2 s; writing the earlier values back myself")
        if (!back) for ((key, value) in before) if (value != null) set(d, key, value)
        System.out.flush()
    }

    /** Read-only test, run by hand: what the LE Audio step would see right now. Changes nothing. */
    private fun testLeState() {
        Looper.prepareMainLooper()
        try { Class.forName("android.app.ActivityThread").getMethod("initializeMainlineModules").invoke(null) } catch (_: Throwable) {}
        println("adapter: way ${shellAdapter()}")
        val bt = bluetoothProcess()
        println("Bluetooth process: ${bt?.let { "pid ${it.pid}, id ${it.id}, running ${it.ageMs / 1000} s" } ?: "not found"}")
        for (d in adapter.bondedDevices) if (isPixelBuds(d)) {
            println("${d.name} (${d.address.takeLast(5)}): connected=${connected(d)}, " +
                "LE Audio state in the log: ${bt?.let { nativeLeState(it, d) } ?: "no process"}")
        }
        System.out.flush()
    }

    /** Bounded test of the log reader, run by hand: a normal read, then one that hits the size cap. */
    private fun testLogReader() {
        fun show(label: String, cmd: List<String>, cap: Int, deadline: Long) {
            val t = SystemClock.uptimeMillis()
            val r = runBounded(cmd, cap, deadline)
            println("$label: ended by ${r.ended} after ${SystemClock.uptimeMillis() - t} ms with ${r.text.length} chars")
        }
        show("normal read (expect done)", listOf("/system/bin/logcat", "-d", "-b", "main", "-t", "5"), LOG_CAP_BYTES, LOG_DEADLINE_MS)
        show("big read with a 4 KB cap (expect cap)", listOf("/system/bin/logcat", "-d", "-b", "main,system"), 4096, LOG_DEADLINE_MS)
        show("endless read with a 2 s deadline (expect deadline)", listOf("/system/bin/logcat", "-b", "main", "-T", "1"), 1024 * 1024, 2_000)
        System.out.flush()
    }
}
