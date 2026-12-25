package local.budsfix

/**
 * The bookkeeping of the "deaf check" (2026-12-24). It uses no Android class, so that it runs in a plain JVM test
 * (tools/listener-health-test).
 *
 * Why it exists: on the Lenovo Tab P12 the Bluetooth app drops EVERY app's metadata listener for a device as soon as
 * any app takes its own listener off (AdapterService.unregisterMetadataListener ends in
 * mMetadataListeners.remove(device)), and Lenovo's Settings does that when the rows of its Bluetooth page go away.
 * Nothing tells the helper. From 2026-12-18 06:16 until a Bluetooth restart five days later the helper heard no battery
 * change while its status said "watching".
 *
 * How it decides. It remembers the last value that the listener DELIVERED for every watched key. Every 30 seconds the
 * stored values are compared with that. A stored value that differs from the last delivered one at two checks in a row,
 * with the SAME stored value both times, proves that a change was not delivered, because a change that is only on its
 * way arrives within milliseconds.
 *
 * A change delivered twice. The Bluetooth app announces a value only when it really changed
 * (DatabaseManager.setCustomMeta returns early for an equal value, read in the tablet's own code). So the same key and
 * value delivered twice in a row can only mean that this process is registered twice. That happens only when the
 * listener was registered again although the earlier registration was still alive, which is a false alarm of this
 * check. Such a delivery is dropped, and the false alarm is counted once for that registration.
 */
internal class ListenerHealth(
    private val keys: Set<Int>,
    private val maxAttemptsPerHour: Int = 12,
    private val maxFalseAlarms: Int = 2,
) {
    private val heard = HashMap<Int, String>()
    private val deliveredLast = HashMap<Int, String>()
    private var suspect: Map<Int, String> = emptyMap()
    private val attemptWall = ArrayList<Long>()
    private var registeredAgain = false
    private var duplicateInThisRegistration = false
    private var baselineKnown = false
    private var registeredElapsed = 0L

    /** Wall clock time of the last delivered change. It is 0 until the first one. */
    var lastHeardWall = 0L
        private set

    /** Elapsed time of the last check that found every stored value equal to the last delivered one. */
    var lastEqualElapsed = 0L
        private set

    /** Registrations made again in this process although the one before was still alive. */
    var falseAlarms = 0
        private set

    /** Registrations made again since the last delivered change. Several in a row mean that registering no longer helps. */
    var relistensUnheard = 0
        private set

    /** How many times the listener was registered again in this process. */
    var relistens = 0
        private set

    /**
     * The listener was just registered, for the first time or again. What is stored at this moment counts as
     * delivered. When the stored values could not be read, pass null: the first check that can read them then takes
     * them as the starting point and proves nothing.
     */
    fun registered(stored: Map<Int, String>?, nowElapsed: Long, again: Boolean) {
        heard.clear()
        baselineKnown = stored != null
        if (stored != null) for (k in keys) heard[k] = stored[k] ?: ""
        deliveredLast.clear()
        suspect = emptyMap()
        lastEqualElapsed = nowElapsed
        registeredElapsed = nowElapsed
        duplicateInThisRegistration = false
        if (again) {
            relistens++
            relistensUnheard++
            registeredAgain = true
        }
    }

    /**
     * A change that the listener delivered. Returns false when it must be ignored, which is the case for the same key
     * and value as the delivery right before it for that key.
     *
     * A double delivery in the first [GRACE_MS] after a new registration is dropped but not counted as a false alarm:
     * for a moment the old and the new listener object are both in this app's list, so one announcement can reach both.
     */
    fun delivered(key: Int, value: String, nowWall: Long, nowElapsed: Long): Boolean {
        if (deliveredLast[key] == value) {
            if (registeredAgain && !duplicateInThisRegistration && nowElapsed - registeredElapsed > GRACE_MS) {
                duplicateInThisRegistration = true
                falseAlarms++
            }
            return false
        }
        deliveredLast[key] = value
        heard[key] = value
        lastHeardWall = nowWall
        relistensUnheard = 0
        return true
    }

    /**
     * The check that runs every 30 seconds. Returns the keys that prove a lost listener. The set is empty when
     * everything was delivered, and also when a difference is seen for the first time.
     */
    fun check(stored: Map<Int, String>, nowElapsed: Long): Set<Int> {
        if (!baselineKnown) {
            // Values that the listener delivered in the meantime stay; everything else starts from what is stored now.
            for (k in keys) if (k !in deliveredLast) heard[k] = stored[k] ?: ""
            baselineKnown = true
        }
        val differing = HashMap<Int, String>()
        for (k in keys) {
            val s = stored[k] ?: ""
            if (s != (heard[k] ?: "")) {
                differing[k] = s
                // A change was missed for this key, so the next delivery is news even if it repeats the last one heard.
                deliveredLast.remove(k)
            }
        }
        if (differing.isEmpty()) {
            suspect = emptyMap()
            lastEqualElapsed = nowElapsed
            return emptySet()
        }
        val proven = differing.filter { (k, v) -> suspect[k] == v }.keys
        suspect = differing
        return proven
    }

    /** True when this check has misfired too often and is therefore off until the helper starts again. */
    fun switchedOff() = falseAlarms >= maxFalseAlarms

    /**
     * Asks for one attempt to register the listener again. It is granted at most [maxAttemptsPerHour] times an hour and
     * never after [maxFalseAlarms] false alarms. A granted attempt is counted at once, whether it succeeds or not.
     */
    fun takeAttempt(nowWall: Long): Boolean {
        if (switchedOff()) return false
        attemptWall.removeAll { nowWall - it !in 0..3_600_000L }
        if (attemptWall.size >= maxAttemptsPerHour) return false
        attemptWall += nowWall
        return true
    }

    /** How many attempts were made in the last hour. */
    fun attemptsInLastHour(nowWall: Long) = attemptWall.count { nowWall - it in 0..3_600_000L }

    companion object {
        const val GRACE_MS = 2_000L
    }
}
