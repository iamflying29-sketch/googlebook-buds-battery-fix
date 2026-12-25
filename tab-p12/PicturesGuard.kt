package local.budsfix

import android.os.Handler
import android.os.HandlerThread
import java.io.File

/**
 * Pictures guard: keeps the one system setting in place that lets the pictures of the Pixel Buds stay on the tablet.
 *
 * Why: the pictures are files in the cache folder of Google Play services. While less than about 20 percent of the
 * tablet's storage is free, Android empties the caches that are over their share, every 10 hours that the tablet is
 * awake. Measured on 2026-12-25 on the Lenovo Tab P12: Play services' cache was counted with 19.4 MB and its share was
 * 9.3 MB. The setting storage_native_boot/storage_threshold_percent_high = 2 (default 20) makes that clean-up start only when less
 * than about 2 percent is free. It must survive updates.
 *
 * How: 20 s after the helper's start and then every 6 hours it reads this one value. If it is not 2, for example after
 * a system update reset it, it sets it again with Android's own command "device_config override", which also keeps
 * Google's server from changing it. It changes nothing else and never touches the pictures or any cache. At most
 * [MAX_SETS] attempts per start of the helper, so it can never argue with the system without end.
 * It runs only where the file keep-buds-pictures exists in the helper's folder (the Lenovo Tab P12). Rename that file to
 * switch it off. To undo the setting as well:
 * device_config clear_override storage_native_boot storage_threshold_percent_high
 */
object PicturesGuard {
    private val ON_FILE = File("/data/local/tmp/budsfix/keep-buds-pictures")
    private const val TOOL = "/system/bin/device_config"
    private const val NAMESPACE = "storage_native_boot"
    private const val KEY = "storage_threshold_percent_high"
    private const val WANTED = "2"
    private const val FIRST_MS = 20_000L
    private const val EVERY_MS = 6 * 3_600_000L
    /** After an answer that could not be read: one slow moment, for example right after a restart, is no reason to warn. */
    private const val AGAIN_MS = 10 * 60_000L
    private const val DEADLINE_MS = 10_000L
    private const val CAP_BYTES = 4_096
    private const val MAX_SETS = 5

    private lateinit var log: (String) -> Unit
    private lateinit var health: (String, String, String) -> Unit
    private lateinit var run: (List<String>, Int, Long) -> Pair<String, String>
    private lateinit var h: Handler
    private var sets = 0
    private var unreadable = 0
    private val checkTask = Runnable { check() }

    fun start(logf: (String) -> Unit, healthf: (String, String, String) -> Unit, runf: (List<String>, Int, Long) -> Pair<String, String>) {
        log = logf; health = healthf; run = runf
        val t = HandlerThread("budsfix-pictures").apply { start() }
        h = Handler(t.looper)
        h.postDelayed(checkTask, FIRST_MS)
    }

    /** The stored value: a number, "null" when it is not set, or null when the command did not answer as expected. */
    private fun read(): String? {
        val (text, ended) = run(listOf(TOOL, "get", NAMESPACE, KEY), CAP_BYTES, DEADLINE_MS)
        val v = text.trim()
        return if (ended == "done" && (v == "null" || (v.isNotEmpty() && v.length <= 9 && v.all { it.isDigit() }))) v else null
    }

    private fun check() {
        var next = EVERY_MS
        try {
            if (!ON_FILE.exists()) health("pictures-guard", "info", "the pictures guard is off on this device (there is no file keep-buds-pictures)")
            else if (keep()) unreadable = 0
            else { unreadable++; if (unreadable < 3) next = AGAIN_MS else cannotRead("the setting could not be read or not be set") }
        } catch (e: Throwable) {
            unreadable++; if (unreadable < 3) next = AGAIN_MS else cannotRead("$e")
        } finally {
            h.removeCallbacks(checkTask); h.postDelayed(checkTask, next)
        }
    }

    private fun cannotRead(why: String) =
        health("pictures-guard", "attention", "Android's command for the setting that keeps the buds' pictures did not answer as it should three times in a row ($why); after an update the pictures may vanish again")

    /** False when the setting could not be read or not be set. */
    private fun keep(): Boolean {
        val before = read() ?: return false
        if (before == WANTED) { health("pictures-guard", "ok", "the setting that stops the regular cache clean-up, which took the buds' pictures, is in place"); return true }
        if (sets >= MAX_SETS) {
            health("pictures-guard", "attention", "the setting that keeps the buds' pictures was reset $sets times and is $before now")
            return true
        }
        sets++
        run(listOf(TOOL, "override", NAMESPACE, KEY, WANTED), CAP_BYTES, DEADLINE_MS)
        val after = read()
        log("pictures guard: the setting $NAMESPACE/$KEY was $before, set it to $WANTED, it is ${after ?: "unreadable"} now")
        if (after == WANTED) health("pictures-guard", "ok", "the setting that keeps the buds' pictures had been reset and is in place again")
        // One slow moment is no reason to warn: false means that [check] tries again after AGAIN_MS and warns at the third failure.
        return after == WANTED
    }
}
