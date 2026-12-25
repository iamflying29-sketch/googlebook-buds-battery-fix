#!/system/bin/sh
# Buds Battery Fix: on-device supervisor. Runs as the adb shell user, so it needs neither the Linux
# Terminal nor an open app. The Buds Battery Fix app installs it into /data/local/tmp/budsfix and
# starts it through its own paired adb key at every restart and every 15 minutes.
#
#   sh budsfix.sh start     start (does nothing if it is already running); clears a stop
#   sh budsfix.sh ensure    the app's automatic start: does nothing if you stopped it
#   sh budsfix.sh restart   the app's restart after an app update (not if you stopped it)
#   sh budsfix.sh stop      stop; it stays stopped until "start"
#   sh budsfix.sh status    first line "running" or "NOT running", then details
#
# The helper's code always comes from the installed Buds Battery Fix app. It holds no wake lock,
# except for a few minutes while the handle guard (below) waits for its quiet moment and restarts Bluetooth. Its
# actions are listed in Helper.kt and in the README's safety notes: correcting the earbuds' stored battery
# values in one exact situation, the pop-up guard's knock, the Classic link fix, the stream guard (it
# suspends and resumes the LE Audio stream around the end of a link), the reconnect assist (it asks
# Android to connect the Pixel Buds), the media freeze guard (it keeps media apps from being frozen),
# closing LE links that only Lenovo Vantage holds (only if the file close-vantage-only-links exists), the handle
# guard (only if the file restart-full-bluetooth exists, on the Lenovo Tab P12: it ends the Bluetooth app once at a
# quiet moment when its file handles run low, and Android starts it again), and the switches it re-applies.
# Nothing is ever deleted: each month gets its own log file.

D=/data/local/tmp/budsfix
SCRIPT=$D/budsfix.sh
PKG=local.budsfix
HLP_CLASS=local.budsfix.Helper
umask 022
mkdir -p $D

note() { echo "$(date '+%Y-%m-%d %H:%M:%S %Z') supervisor: $*" >> $D/fix-$(date +%Y-%m).log; }
control() { cat $D/control 2>/dev/null; }

SUP="sh $SCRIPT supervise"
# The process list, or a failure when ps did not finish (for example killed by its time limit). A failed list
# must never read as "nothing is running": the functions below then print "?" instead of process ids.
ps_list() { timeout 10 ps -A -o PID,ARGS 2>/dev/null; }
pids_of() {
    o=$(ps_list) || { echo "?"; return; }
    echo "$o" | sed 1d | while read -r p a; do [ "$a" = "$1" ] && echo "$p"; done
}
# 0 = the supervisor runs, 1 = it does not, 2 = unknown (the process list could not be read).
supervisor_alive() { s=$(pids_of "$SUP"); [ "$s" = "?" ] && return 2; [ -n "$s" ]; }
# The helper: a process whose command line STARTS with app_process and names our helper class
# (never a "contains" match on the whole line, which could hit an unrelated command).
# Only the live helper: its command line ENDS with the class name. Test runs and resume-stream have arguments
# after it and are left alone.
helper_pids() {
    o=$(ps_list) || { echo "?"; return; }
    echo "$o" | sed 1d | while read -r p a; do
        case "$a" in app_process*|/system/bin/app_process*) case "$a" in *" $HLP_CLASS") echo "$p" ;; esac ;; esac
    done
}
# resume-stream runs started by an earlier supervisor or stop.
resume_pids() {
    o=$(ps_list) || { echo "?"; return; }
    echo "$o" | sed 1d | while read -r p a; do
        case "$a" in app_process*|/system/bin/app_process*) case "$a" in *" $HLP_CLASS resume-stream"*) echo "$p" ;; esac ;; esac
    done
}
# The process id saved in file $1, if that process is still ours (its command line contains $2).
saved_pid() {
    p=$(cat $D/$1 2>/dev/null)
    case "$p" in ''|*[!0-9]*) return ;; esac
    tr '\0' ' ' < /proc/$p/cmdline 2>/dev/null | grep -qF "$2" && echo "$p"
}

# The installed app's code (empty if the package manager has no answer right now).
apk_path() {
    for u in current 0; do
        a=$(timeout 10 pm path --user $u $PKG 2>/dev/null | head -1 | cut -d: -f2)
        [ -n "$a" ] && [ -r "$a" ] && { echo "$a"; return; }
    done
}

supervise() {
    echo $$ > $D/supervisor.pid
    note "started (pid $$, build $(getprop ro.build.fingerprint))"
    fails=0; miss=0
    while [ "$(control)" != stop ]; do
        [ "$(cat $D/supervisor.pid 2>/dev/null)" = "$$" ] || exit 0
        hp=$(helper_pids)
        if [ "$hp" = "?" ]; then
            # Without the process list another helper could still be running: never start a second one blind.
            note "could not read the process list; trying again in 30 s"
            sleep 30; continue
        fi
        for p in $hp; do kill $p 2>/dev/null; done   # never two helpers
        APK=$(apk_path)
        if [ -z "$APK" ]; then
            # Noted on the first miss and then once an hour, not every 30 s.
            [ $((miss % 120)) -eq 0 ] && note "the app's code is not available right now; trying again every 30 s"
            miss=$((miss + 1)); sleep 30; continue
        fi
        miss=0
        t0=$(date +%s)
        app_process -cp "$APK" / $HLP_CLASS >> $D/fix-$(date +%Y-%m).log 2>&1 9>&- &
        echo $! > $D/helper.pid
        wait $!
        rc=$?
        # The helper's run time, measured before the resume below (which can take a while itself).
        ran=$(( $(date +%s) - t0 ))
        [ "$(control)" = stop ] && break
        resume_if_marked main
        if [ $ran -lt 60 ]; then fails=$((fails + 1)); else fails=0; fi
        delay=5; [ $fails -ge 3 ] && delay=60; [ $fails -ge 6 ] && delay=600
        note "helper exited (code $rc); starting it again in $delay s"
        sleep $delay
    done
    note "stopped"
}

# A helper that ended while its stream guard held the earbuds' stream suspended must not leave it that
# way, nor the Pixel Buds app with the Classic link fix's stopped mark (resume-stream also clears that).
# $1 = all (also a test run's mark) or main (leaves a running test's own mark alone).
resume_if_marked() {
    if [ "$(cat $D/stream-guard-suspended 2>/dev/null)" = 1 ] || { [ "$1" = all ] && [ "$(cat $D/test-stream-guard-suspended 2>/dev/null)" = 1 ]; } \
        || [ "$(cut -d'|' -f1 $D/stopped-mark.txt 2>/dev/null)" = marked ]; then
        # During an app update the package manager may briefly have no answer: try again every 5 s, for at most
        # 45 s in all (each try itself can take up to 20 s), so a restart through adb stays within its time limit.
        t1=$(date +%s)
        A=$(apk_path)
        while [ -z "$A" ] && [ $(( $(date +%s) - t1 )) -lt 45 ]; do sleep 5; A=$(apk_path); done
        if [ -n "$A" ]; then
            # A guard suspension younger than 3 s may sit inside the link teardown it protects against: let it reach
            # the 3 s the guard itself holds at least, as the guard would have.
            if [ "$(cat $D/stream-guard-suspended 2>/dev/null)" = 1 ]; then
                age=$(( $(date +%s) - $(stat -c %Y $D/stream-guard-suspended 2>/dev/null || date +%s) ))
                [ $age -ge 0 ] && [ $age -lt 3 ] && sleep $((3 - age))
            fi
            timeout 40 app_process -cp "$A" / $HLP_CLASS resume-stream $1 >> $D/fix-$(date +%Y-%m).log 2>&1
        else
            note "could not find the app to resume the earbuds' stream; the next start resumes it"
        fi
    fi
}

locked() {
    (
        i=0
        until flock -n 9; do
            i=$((i + 1)); [ $i -ge 30 ] && { echo "another start or stop is still in progress"; exit 0; }
            sleep 1
        done
        "$@"
    ) 9>>$D/control.lock
}
do_start() {   # $1 = start | ensure
    [ "$1" = ensure ] && [ "$(control)" = stop ] && { echo "stopped by you"; return; }
    [ "$1" = start ] && echo run > $D/control
    supervisor_alive; st=$?
    [ $st -eq 0 ] && { echo "already running"; return; }
    if [ $st -eq 2 ]; then
        note "could not read the process list, so nothing was started"
        echo "could not read the process list, so nothing was started; the next check tries again"
        return
    fi
    setsid sh $SCRIPT supervise < /dev/null > /dev/null 2>&1 9>&- &
    i=0
    while ! supervisor_alive && [ $i -lt 5 ]; do sleep 1; i=$((i + 1)); done
    if supervisor_alive; then echo "started"; else echo "failed to start"; fi
}
# Process ids of the supervisor and the live helper; from their saved ids when the process list cannot be read.
our_pids() {
    sp=$(pids_of "$SUP"); [ "$sp" = "?" ] && sp=$(saved_pid supervisor.pid "budsfix.sh supervise")
    hp=$(helper_pids); [ "$hp" = "?" ] && hp=$(saved_pid helper.pid "$HLP_CLASS")
    echo $sp $hp
}
stop_all() {
    for p in $(our_pids); do kill $p 2>/dev/null; done
    i=0
    while [ -n "$(our_pids)" ] && [ $i -lt 5 ]; do sleep 1; i=$((i + 1)); done
    for p in $(our_pids); do kill -9 $p 2>/dev/null; done
    # A resume-stream run that the killed supervisor had started must end before a new helper starts, or it could
    # resume a suspension the new helper's guard holds. It ends by itself within its own limits; wait up to 20 s.
    i=0
    while [ -n "$(resume_pids | grep -v '?')" ] && [ $i -lt 20 ]; do sleep 1; i=$((i + 1)); done
}
do_restart() {
    [ "$(control)" = stop ] && { echo "stopped by you"; return; }
    stop_all
    resume_if_marked main
    note "restarting with the newly installed app"
    do_start ensure
}
do_stop() {
    echo stop > $D/control
    stop_all
    resume_if_marked all
    note "stopped by request"
    echo "stopped"
}

case "$1" in
    start|ensure) locked do_start "$1" ;;
    restart)      locked do_restart ;;
    stop)         locked do_stop ;;
    supervise)    supervise ;;
    status)
        supervisor_alive; st=$?
        hp=$(helper_pids)
        if [ $st -eq 2 ] || [ "$hp" = "?" ]; then echo "unknown: the process list could not be read"
        elif [ $st -eq 0 ] && [ -n "$hp" ]; then echo "running"
        elif [ $st -eq 0 ]; then echo "NOT running: the supervisor is waiting to start the helper"
        else echo "NOT running"; fi
        [ "$(control)" = stop ] && echo "stopped by you"
        # Count by each line's own date, in the two newest log files: until 2026-12-14 a helper wrote into the file of
        # the month it was started in, so this month's fixes can also be in last month's file.
        LOGS=$(ls $D/fix-*.log 2>/dev/null | tail -2)
        n=0
        [ -n "$LOGS" ] && n=$(cat $LOGS 2>/dev/null | grep ' fixed: ' | grep -c "^$(date +%Y-%m)-")
        echo "fixes this month: ${n:-0}"
        echo "last fix: $([ -n "$LOGS" ] && cat $LOGS 2>/dev/null | grep ' fixed: ' | tail -1 | cut -c1-19)"
        # The helper's self-check (see Helper.kt): every "attention:" line is something to look at.
        if [ -f $D/health.txt ]; then
            grep '^attention: ' $D/health.txt
            echo "self-check: $(grep -c '^ok: ' $D/health.txt) passed, $(grep -c '^attention: ' $D/health.txt) need attention, $(head -1 $D/health.txt)"
        fi
        echo "--- log ---"
        tail -n "${2:-8}" "$(ls -t $D/fix-*.log 2>/dev/null | head -1)" 2>/dev/null
        ;;
    *) echo "usage: sh budsfix.sh start|ensure|restart|stop|status"; exit 2 ;;
esac
