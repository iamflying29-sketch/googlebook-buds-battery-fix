package local.budsfix

import android.os.Handler
import android.os.HandlerThread
import java.io.File

/**
 * Media freeze guard: keeps apps that have an active media session from being frozen in the background.
 *
 * Why: on 2026-12-14 at 22:23:28 Bluetooth on the Lenovo Tab P12 crashed while the user watched YouTube. Its media
 * control code (AVRCP, MediaPlayerWrapper.sendMediaUpdate) asked a media session for the current track
 * (MediaController.getMetadata), the call went to an app that Android's app freezer had frozen ("com.android.bluetooth
 * sent binder code 32 with flags 0 to frozen apps" 17 ms before), the call failed and Bluetooth did not catch the
 * failure (DeadSystemRuntimeException). An app the freezer leaves alone always answers.
 *
 * How: every 30 s the helper reads the media session service's report, takes the sessions marked active=true (the
 * ones Bluetooth's media control talks to), and runs `cmd activity unfreeze --sticky <pid>` once for the session's
 * owner process and every other running process of that package (once per process: a handled process is remembered
 * until it is gone). It cannot be proven which of an app's processes
 * Bluetooth's request reached, so all of them are kept unfrozen, except isolated sandbox processes (app ids 90000 to
 * 99999, such as Chrome's sandboxed tabs), which I believe cannot reach Android's media session service and so cannot
 * hold a session. Android's help text says --sticky "persists the unfrozen state for the process lifetime"; a new
 * process of the app, or a newly active session, is handled at the next check, at most about 30 s later. It never freezes, stops or changes anything else. File no-media-freeze-guard switches it off. Trade-off, accepted by the user on
 * 2026-12-15: those media apps can use a little more battery in the background.
 */
object MediaFreezeGuard {
    private const val DIR = "/data/local/tmp/budsfix"
    private val OFF_FILE = File("$DIR/no-media-freeze-guard")
    private const val EVERY_MS = 30_000L
    private val SKIP = setOf("android", "com.android.server.telecom", "com.android.systemui", "com.android.bluetooth",
        "com.google.android.bluetooth", "com.android.shell")

    private lateinit var log: (String) -> Unit
    private lateinit var health: (String, String, String) -> Unit
    /** Runs a bounded command: its output and how it ended ("done", "cap" or "deadline"). */
    private lateinit var run: (List<String>, Int, Long) -> Pair<String, String>
    private lateinit var h: Handler
    /**
     * Handled processes: process id and the process's start time (clock ticks since boot, from /proc), or null when
     * the start time could not be read. A handled process stays handled until it is gone, because Android's --sticky
     * lasts for the process lifetime. Until 2026-12-24 this list was cut down to the processes of the sessions that
     * were active at that moment, so the command was repeated every time a session became active again (the audit of
     * 2026-12-23 counted 1,293 such lines among the 3,443 lines of the tablet's helper log).
     */
    private val handled = HashMap<Int, Long?>()
    private val WS = Regex("\\s+")
    /** Empty answers in a row per pid from a command that finished: three mean the command changed. */
    private val emptyAnswers = HashMap<Int, Int>()
    private val checkTask = Runnable { check() }

    fun start(logf: (String) -> Unit, healthf: (String, String, String) -> Unit, runf: (List<String>, Int, Long) -> Pair<String, String>) {
        log = logf; health = healthf; run = runf
        if (OFF_FILE.exists()) { health("media-freeze-guard", "info", "the media freeze guard is switched off (file no-media-freeze-guard)"); return }
        val t = HandlerThread("budsfix-mediafreeze").apply { start() }
        h = Handler(t.looper)
        h.post(checkTask)
    }

    /** The start time of a process (field 22 of /proc/<pid>/stat), or null when it is gone or cannot be read. */
    private fun startOf(pid: Int): Long? = try {
        File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ').getOrNull(19)?.toLongOrNull()
    } catch (_: Throwable) { null }

    private class Session(val pkg: String, val ownerPid: Int)

    /** The active sessions, or why they could not be read. */
    private class Report(val sessions: List<Session>?, val problem: String)

    /**
     * Active media sessions from `dumpsys media_session` (small, bounded). Each session block has the lines
     * "ownerPid=N, ownerUid=..., userId=...", "package=P" and "active=true|false" (checked on 2026-12-15).
     * A report without that shape (an update changed it) is a problem, and so is one cut off by its deadline or cap.
     */
    private fun activeSessions(): Report {
        val (out, ended) = run(listOf("/system/bin/dumpsys", "media_session"), 256 * 1024, 10_000L)
        if (ended != "done") return Report(null, "the media session report did not finish (it ended at its ${if (ended == "cap") "size limit" else "time limit"})")
        if (!out.contains("Sessions Stack")) return Report(null, "the media session report no longer has the expected shape (after an update?)")
        val listed = Regex("""Sessions Stack - have (\d+) sessions""").findAll(out).sumOf { it.groupValues[1].toInt() }
        val found = mutableListOf<Session>()
        var blocks = 0
        var incomplete = 0
        var pid = -1; var pkg: String? = null
        for (raw in out.lines()) {
            val l = raw.trim()
            when {
                l.startsWith("ownerPid=") -> { pid = l.substringAfter("ownerPid=").substringBefore(',').trim().toIntOrNull() ?: -1; pkg = null }
                l.startsWith("package=") -> pkg = l.substringAfter("package=").trim()
                l.startsWith("active=") -> {
                    blocks++
                    val p = pkg
                    if (p == null || pid <= 0) incomplete++
                    else if (l == "active=true" && p !in SKIP) found += Session(p, pid)
                    pkg = null; pid = -1
                }
            }
        }
        // Sessions listed but none could be read, or a session without its owner or package: the shape changed.
        if ((listed > 0 && blocks == 0) || incomplete > 0)
            return Report(null, "the media session report no longer has the expected shape (after an update?)")
        return Report(found, "")
    }

    /**
     * pid and name of the session owners and of every running process whose name is a package or "package:...",
     * except isolated sandbox processes (app id 90000 to 99999).
     */
    private fun processesOf(sessions: List<Session>): List<Pair<Int, String>>? {
        if (sessions.isEmpty()) return emptyList()
        val pkgs = sessions.map { it.pkg }.toSet()
        val owners = sessions.map { it.ownerPid }.filter { it > 0 }.toSet()
        val (out, ended) = run(listOf("/system/bin/ps", "-A", "-o", "PID,UID,NAME"), 512 * 1024, 10_000L)
        // A cut-off list or one with other columns (after an update) would drop every process: say so instead.
        if (ended != "done" || !WS.split(out.lineSequence().firstOrNull()?.trim().orEmpty()).take(3).equals(listOf("PID", "UID", "NAME"))) return null
        var rows = 0
        val found = out.lines().mapNotNull { l ->
            val p = l.trim().split(WS)
            if (p.size < 3) return@mapNotNull null
            val pid = p[0].toIntOrNull() ?: return@mapNotNull null
            val uid = p[1].toIntOrNull() ?: return@mapNotNull null
            rows++
            val name = p[2]
            if (pid !in owners && uid % 100_000 in 90_000..99_999) return@mapNotNull null
            if (pid in owners || pkgs.any { name == it || name.startsWith("$it:") }) pid to name else null
        }
        // A list in which no row could be read (its rows changed shape after an update) protects nothing: say so.
        return if (rows == 0) null else found
    }

    private fun check() {
        try {
            val report = activeSessions()
            val sessions = report.sessions
            if (sessions == null) {
                health("media-freeze-guard", "attention", "${report.problem}, so the media freeze guard cannot find media apps right now; it tries again every 30 s")
            } else {
                val procs = processesOf(sessions)
                if (procs == null) {
                    health("media-freeze-guard", "attention", "the list of running processes could not be read (cut off, or its shape changed after an update), so the media freeze guard cannot protect media apps right now; it tries again every 30 s")
                    h.removeCallbacks(checkTask); h.postDelayed(checkTask, EVERY_MS)
                    return
                }
                val listed = procs.map { it.first }.toSet()
                synchronized(handled) {
                    // Forget a process only when it is gone: another start time means the number went to a new process.
                    // Where the start time could not be read, the older rule holds (handled while its session is active).
                    handled.entries.removeIf { e -> val was = e.value; if (was != null) startOf(e.key) != was else e.key !in listed }
                    emptyAnswers.keys.retainAll(listed)
                }
                for ((pid, name) in procs) {
                    if (synchronized(handled) { handled.containsKey(pid) }) continue
                    val started = startOf(pid)
                    // A command that did not finish counts as no answer: tried again at the next check. One that finished
                    // with no output three times in a row means an update changed it.
                    val (text, ended) = run(listOf("/system/bin/cmd", "activity", "unfreeze", "--sticky", "$pid"), 16 * 1024, 10_000L)
                    val r = if (ended == "done") text.trim() else ""
                    if (ended == "done" && r.isEmpty()) {
                        val n = synchronized(handled) { (emptyAnswers[pid] ?: 0).plus(1).also { emptyAnswers[pid] = it } }
                        if (n >= 3) {
                            synchronized(handled) { handled[pid] = null } // tried again when its session becomes active again
                            health("media-freeze-guard-command", "attention", "Android's unfreeze command gave no answer three times in a row for $name; after an update the media freeze guard may no longer protect Bluetooth")
                        }
                        continue
                    }
                    when {
                        r.startsWith("Unfreezing process") -> {
                            synchronized(handled) { handled[pid] = started }
                            log("media freeze guard: keeping $name (pid $pid) from being frozen, because Bluetooth reads its media session")
                            health("media-freeze-guard-command", "ok", "Android's unfreeze command works")
                        }
                        r.contains("could not find process") -> {} // it ended in between
                        r.isEmpty() -> {} // no answer this time; tried again at the next check
                        else -> {
                            // Update-proof: anything else means an update changed the command; say so, do not fail quietly.
                            synchronized(handled) { handled[pid] = null } // tried again when its session becomes active again
                            health("media-freeze-guard-command", "attention", "Android's unfreeze command answered \"${r.take(120)}\" instead of \"Unfreezing process\"; after an update the media freeze guard may no longer protect Bluetooth")
                        }
                    }
                }
                val pkgs = sessions.map { it.pkg }.toSortedSet()
                health("media-freeze-guard", "ok", "keeps the processes of apps with an active media session unfrozen for their lifetime (sandbox processes excepted), checked every 30 s, so Bluetooth's track requests reach an app that is not frozen" +
                    if (pkgs.isNotEmpty()) " (now: ${pkgs.joinToString(", ")})" else "")
            }
        } catch (e: Throwable) {
            health("media-freeze-guard", "attention", "the media freeze guard check failed ($e)")
        }
        h.removeCallbacks(checkTask)
        h.postDelayed(checkTask, EVERY_MS)
    }
}
