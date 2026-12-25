# Buds Battery Fix

Buds Battery Fix keeps the left and right battery levels of my Pixel Buds 2a showing on my Lenovo
Googlebook 15 and my Lenovo Tab P12. Google's Fast Pair sometimes stores both earbuds as "unknown"
while the charging case has a real level, so Google's Batteries widget and the Bluetooth settings
show only the case. Buds Battery Fix notices that moment within a fraction of a second and puts back
the latest real levels that the earbuds themselves reported. Every new report from the earbuds passes
straight through, so the levels stay current. It never makes up a number.

Google's Fast Pair pop-up keeps its own copy of the levels and does not read those stored values. It
shows only the case once the earbuds have not reported for 2 minutes. So while my earbuds are
connected and out of the case, Buds Battery Fix makes sure they report in time, and the pop-up keeps
showing left, right and case.

On my Googlebook, LE Audio sometimes sounded flanged, with the left and right earbuds fading in and
out, while the Pixel Buds app kept a Classic Bluetooth connection to the earbuds open in the
background. While audio plays over LE Audio, Buds Battery Fix now closes that idle Classic connection
with Android's regular stop of the app, the moment the audio starts, and the app reconnects as usual
when I open it.

It also keeps the shared Bluetooth radio free of links nobody uses. Lenovo Vantage attaches itself to
almost every Bluetooth LE device that connects and keeps the link open after the app that opened it has
let go. When only Lenovo Vantage holds such a link to a device that is not paired, Buds Battery Fix
closes it. Lenovo Vantage keeps working, and paired devices are never touched.

It also makes sure my Pixel Buds keep connecting by themselves over LE Audio after a restart. On my
Googlebook, Bluetooth's start at boot can take the earbuds off LE Audio's auto-connect list, so they
no longer connect when I take them out of the case. Once after every Bluetooth start, Buds Battery
Fix checks that list and puts them back on it if they are missing.

It also keeps Bluetooth on my Googlebook from crashing when my earbuds stop being the active LE Audio device while
audio still flows. Android's Bluetooth module there has a bug that then deadlocks. Whenever Buds Battery Fix sees a
sign that the link is about to end, it pauses the LE Audio stream first, the way Android pauses it during calls, and
resumes it within 8 seconds at the most. After the lid closes, it resumes when the lid opens, when the earbuds are no
longer active, or after 30 seconds if my Googlebook stays awake.

When my Pixel Buds come out of their case while my Googlebook is not connected to them, for example after it slept,
Buds Battery Fix connects them. After I disconnected them by hand, it waits until that block ends. It never repeats a
connect while the display is off.

On my Tab P12, Bluetooth once crashed when it asked a frozen media app for the current track. Buds Battery Fix keeps
apps with an active media session from being frozen in the background.

My Tab P12 has three more faults that Buds Battery Fix works around there. Its Bluetooth never closes some of its file
handles and crashes when it runs out of them, so Buds Battery Fix restarts Bluetooth at a quiet moment before that
happens. Its Bluetooth sometimes stops telling the helper about battery changes, so the helper notices that and listens
again. And Android's regular cache clean-up took the pictures of my earbuds away, so the helper keeps the one system
setting in place that stops that clean-up from running every 10 hours.

It is built to survive system updates. After every start, which includes every GooglebookOS and
Bluetooth module update, and whenever I press Check now, it checks that everything it relies on still
works. A Play services update that arrives while the helper runs is noted at its next start or at the
next Check now. If something stopped working, the app says "Needs attention" with the reason and shows a
notification, so it can never break silently. A warning about a single moment goes away by itself
once the earbuds report again or are put away.

It runs on each device itself as a small helper, with no Linux Terminal involved, and a small native
Android app starts it again after every restart.

## What it does

* It watches the battery values that Android stores for each paired Fast Pair true wireless headset:
  left, right and case, each with a level and a charging flag.
* When Fast Pair stores the one bad combination, both earbuds "unknown" and "charging" while the case
  has a real level, it writes back the earbuds' latest real levels and charging states. The new case
  level that Fast Pair just stored is kept.
* It only uses a reading that it saw arrive itself, and only if that reading is less than 10 minutes
  old or the earbuds have stayed connected ever since. Otherwise it leaves the values alone.
* Every other change passes through untouched, including real reports and other "unknown" values,
  for example when the case is out of reach.
* It saves its latest real reading in a file, so a restart of the helper itself, for example after an
  app update, does not make it forget the reading. A saved reading is only used within the same boot of
  the device.
* It writes a line to its log for each fix, and the app shows how many fixes it made this month and
  when the last one was. At each fix, at most once a minute and ten times a day, it also saves the text
  of Google's pop-up and Play services' battery log lines in its folder, so the cause can be studied later.
* While the earbuds are connected and out of the case, it keeps Google's Fast Pair pop-up showing
  their levels. When the earbuds' last report is 90 seconds old, it briefly opens the connection that
  Play services uses to talk to the earbuds. Play services opens its own connection again within
  seconds, and the earbuds then report their real levels. When the earbuds reported by themselves, it
  does nothing.
* While audio plays to the Pixel Buds over LE Audio and the Pixel Buds app holds a Classic Bluetooth
  connection to them in the background, it stops that app with Android's regular stop and closes the
  idle Classic link. It reacts the moment audio starts playing or the app opens that connection. When
  another app, such as the Google app, is about to bring the Classic link back during LE Audio playback,
  it keeps the Pixel Buds app from noticing the link and closes it again. It never does this while the
  app is on screen or updating firmware, and a flanging watch logs every moment the app held its
  Classic connection during LE Audio playback.
* It closes Bluetooth LE links to devices that are not paired when only Lenovo Vantage has held them
  for at least a minute and no other app uses them. Out of the box it only logs which links it would
  close; a switch file turns the closing on.
* On a device where I switch it on, it turns Wireless debugging back on when Android turned it off
  because Wi-Fi dropped for a moment.
* When Bluetooth crashes, it saves the system log from the 10 minutes before the crash, so the cause
  can be traced later.
* While my earbuds are the active LE Audio device, it pauses the stream a moment before their link ends whenever it
  sees that coming: a read they leave unanswered for a second while audio plays, a disconnect this device asked for,
  the lid closing, or a lost audio channel. It never connects or disconnects anything itself.
* On my Googlebook, when Fast Pair reports my Pixel Buds out of the case but they are not connected over LE Audio,
  it connects them, at most twice in 10 minutes. A connect that failed is repeated by itself about every 10 minutes for
  up to an hour of awake time, but never while the display is off. After a manual disconnect it waits until that block
  ends.
* On my Tab P12, it counts the open file handles of Bluetooth and restarts Bluetooth once at a quiet moment when about
  20,000 of the 32,768 allowed are open. It compares the stored battery values with what it was told every 30 seconds
  and listens again when a change was missed. And it checks the setting that keeps my earbuds' pictures 20 seconds after
  every start and then every 6 hours of awake time.
* Every 30 seconds it keeps the processes of apps with an active media session from being frozen in the background,
  except sandbox processes.
* Once after every Bluetooth start, it looks in Bluetooth's own log to see whether the Pixel Buds are
  on LE Audio's auto-connect list. If they are, or if they are connected, it changes nothing. If not,
  and LE Audio is allowed for them, it re-applies their LE Audio setting, which puts them back on the
  list, and 35 seconds later it confirms the result. It never touches Classic Bluetooth audio, never does
  this while a manual disconnect blocks the earbuds, and on a device that does not use LE Audio it does
  nothing.
* After every start, and again whenever you press **Check now** in the app, it runs a self-check,
  records the system build and the Bluetooth and Play services versions, and logs which of them an
  update changed. The app shows "Needs attention" and a notification if any check fails. A warning
  about a single moment, such as a knock the earbuds did not answer, ends by itself once the helper
  sees the earbuds report again or sees them put away, and the helper then asks the app to check at
  once, so the warning and its notification disappear within about 30 seconds after that.

## The problem

The Fast Pair pop-up and the Batteries widget sometimes showed only my charging case, for example
"Case 97%", with no left or right earbud. It happened on both of my devices.

To find out why, I recorded everything Pixel Buds related on my Googlebook for 11 days with an
on-device recorder I wrote for this, taking 3,469 snapshots of the stored battery values. What it
showed:

* In 183 snapshots the Fast Pair pop-up showed only the case.
* In 198 snapshots the stored values were "left unknown, charging", "right unknown, charging" and a
  real case level. I believe this comes from a battery byte of 0xFF, which means "charging" plus
  "level unknown", but I could not see the raw values, because Google Play services hides them in
  its log.
* 197 of those 198 bad values were written by Fast Pair's advertisement path. Its log lines say
  "battery advertisement ... has battery values updated". For the remaining one, the last write before
  it came from the earbuds' direct Fast Pair connection to the device.
* At each of those moments, the last real reading of both earbuds was a median of about 2 minutes
  old, and the earbuds kept sending real readings afterwards.

So the earbuds keep reporting real levels, but now and then a battery advertisement arrives that
marks both earbuds as unknown, and Fast Pair stores it as it is. I could not tell whether the earbuds
send it that way or Play services reads it that way.

### The earbuds sometimes stopped connecting by themselves after a restart

My Googlebook plays audio to my Pixel Buds only over LE Audio, and Classic Bluetooth audio is
switched off for them. Usually they connect the moment I take them out of the case. After some
restarts they did not. I restarted with the earbuds in the closed case and saved the boot log before
taking them out. It showed this:

1. At boot, Bluetooth first starts for Android's system user. That user's LE Audio setting for my
   earbuds is "forbidden", so it switched LE Audio off for them, which also took them off LE Audio's
   auto-connect list, and that was saved.
2. Bluetooth then restarted for my own Android user and loaded the earbuds with auto-connect off.
3. Its own step that switches LE Audio back on for every allowed device ran 2 milliseconds before the
   earbuds were loaded, so it found no devices and switched nothing back on.

When I took the earbuds out, they called the Googlebook over Classic Bluetooth, the Googlebook
refused Classic audio as it should, LE Audio did not pick them up, and the earbuds hung up after
about 4 seconds. Because step 3 is a race, I believe this happens after some restarts and not after
others. I have not verified that.

### Google's pop-up kept showing only the case

After the stored values were fixed, the Batteries widget and the Bluetooth settings showed all three
levels, but Google's Fast Pair pop-up still showed only the case now and then. I tested it directly:
I held the stored values at real levels for 11 seconds, and the pop-up did not change. So the pop-up
does not read them.

I then looked inside Google Play services 26.43.30 to see where the pop-up gets its numbers. It has
only two sources: the earbuds' encrypted battery advertisement, and the battery message the earbuds
send over their direct Fast Pair connection to the device, which Google calls the Message Stream.
Play services keeps a known earbud level against an "unknown" advertisement only for 2 minutes after
the earbuds last reported. That limit is the Play services setting
`FastPairConfig__battery_all_the_time_battery_info_expire_millis`, which is 120000 milliseconds by
default, and only apps with Google's signature may change it.

My earbuds advertise "unknown" for both earbuds while audio plays, and I have seen them do it once
while idle too. So whenever they went 2 minutes without a real report, the pop-up dropped to "Case"
alone. The Fast Pair specification says that when a Message Stream connects, the earbuds send their
battery levels to every connected device, and I confirmed that on both of my devices.

### LE Audio sometimes sounded flanged on my Googlebook

While I watched videos over LE Audio, the sound sometimes flanged, and the left and right earbuds
faded in and out. It happened only on my Googlebook. My Tab P12 plays over Classic Bluetooth and never
did it. The Googlebook's own audio path was clean: its counters showed no lost audio packets and no
buffer underruns. The links to the earbuds, however, timed out several times, and the Pixel Buds app
kept reopening a Classic Bluetooth connection to the earbuds in the background while LE Audio played.
When I force-stopped the Pixel Buds app at 00:41 one night as a test, the earbuds closed their
Classic link to the Googlebook, and I heard no flanging in the next 35 minutes. The flanging comes and
goes, so one test cannot prove the cause.

In December I heard it again during videos, with the first version of the fix running. The reason was
another app. After every LE Audio connection of the earbuds, the Google app's headphone feature tries 14
times within about 3 minutes to open its own Classic connections to them, first 2, 4 and 8 seconds apart
and then every 16 seconds. The earbuds refuse those connections, but every try calls them over Classic
Bluetooth and brings the Classic link back. The Pixel Buds app is told about the new link and opens its
connection on it one second later. The first version of the fix closed the link once at the start of
playback and then waited 3 minutes, or 10 minutes if the link had come back, so a video that started
within those 3 minutes could flange for minutes. In 34 of its 64 actions that month the link was open
again 20 seconds later. My own tests that disconnected and reconnected the earbuds started the same
cycle each time.

In its code, the Pixel Buds app opens its own connection to the earbuds only over Classic Bluetooth.
It has a receiver that Android
wakes whenever the earbuds' Classic link opens or closes, or their LE Audio or headset connection
changes. When the Classic link closes, the app checks whether the earbuds are still connected by any
profile, counts LE Audio as connected, and starts reopening its Classic connection within about a
second. That is
why simply stopping the app does not help: the earbuds close the idle Classic link about 4 seconds
later, that event wakes the app, and it reconnects.

### Bluetooth itself crashed once

On November 25, 2026 at 05:15, while I was listening over LE Audio, Bluetooth on my Googlebook stopped
and restarted three times within ten seconds, and my earbuds dropped for about 20 seconds before they
reconnected by themselves. Android's crash report names the cause: the Bluetooth chip itself reported
"Hardware Error Event with code 0x0a". The chip is Intel's Bluetooth core inside the Panther Lake
processor, and it shares one radio with Wi-Fi. Intel has not published what code 0x0a means. An Intel
Linux kernel commit (daabd276) shows the same code in a firmware exception and blames bursts of events
from the chip. At that moment the radio was busy with my LE Audio stream, constant Bluetooth scanning
and a Bluetooth LE link to my phone, and a cloud gaming app had gone fullscreen eight minutes earlier. I could not prove which of
these set the chip off, because the detailed logs from that minute had already rolled over. So I removed
the Bluetooth load that serves no purpose, as described in the next section.

### The earbuds did not come back to my Googlebook after it had slept

On December 14 I put my Pixel Buds in their case, and four minutes later my Googlebook went to sleep. I took the
buds out again while it slept, and they connected only to my Tab P12. When the Googlebook woke, Android restarted
its LE Audio scan for the buds' "connect to me" announcement, but in 11 minutes it received nothing: the buds did
not announce themselves again. Android only reconnects on waking the devices that were connected when it went to
sleep, so the buds stayed disconnected from the Googlebook.

### Bluetooth on my Tab P12 ran out of file handles

Bluetooth on my Tab P12 crashed on November 26 and December 4 with "cannot create timerfd: Too many open files".
The crash reports list every open handle: of the 32,768 allowed, more than 32,500 were the same kind, an
"eventfd". I measured it on a freshly started Bluetooth: each knock of the pop-up guard that looked the Message
Stream channel up by its service ID leaked about 32 of them inside the tablet's Bluetooth (1,024 in 31 knocks,
2,048 in the next 66). The same knock on the fixed channel did not grow the count in 150 knocks. The helper used to
forget the channel whenever a knock was refused, which is normal on the tablet because Play services holds the
channel, so almost every knock did the leaking lookup. My Googlebook's knock goes over LE on a known channel and never
looks the channel up; after almost a day of knocks, its Bluetooth's file table was still at 512 handles, the size of a
freshly started Bluetooth.

A third crash on my Tab P12, on December 14, was Android's own: while I watched YouTube, Bluetooth asked a media
app that Android had frozen in the background for the current track, did not handle the failed answer, and
stopped.

On December 18 I found the reason in the machine code of the tablet's Bluetooth library. The function that frees a
queue tests its two event handles the wrong way round, so it closes them only when there are none. Every ended
connection therefore leaves handles open, and only a new Bluetooth process is free of them.

### The helper stopped hearing battery changes on my Tab P12

From December 18 to December 23, and again until December 25, the helper on my Tab P12 heard no battery change,
although its status said "watching". The reason is in Lenovo's Bluetooth app: when any app takes its own battery
listener for a device off, it removes the listeners of every app for that device. Lenovo's Settings app does that
whenever the rows of its Bluetooth page go away, and nothing tells the helper.

### The pictures of my earbuds vanished on my Tab P12

The pictures of the earbuds in the Bluetooth settings are files in the cache folder of Google Play services. While less
than 20 percent of the storage is free, Android empties every app cache that is over its share, once every 10 hours
that the device is awake. On December 25 I measured both numbers on my nearly full Tab P12: Play services' cache was
counted with 19.4 MB, and its share was 9.3 MB. On my Googlebook it was 16.2 MB with a share of 159.3 MB, so the
pictures stay there.

### My Googlebook connected the earbuds in the dark

About two minutes after the display went off, Play services writes all three battery levels as unknown, because it has
heard nothing for a while. The reconnect assist took that for a sign that the earbuds were near and connected them,
although nobody was using my Googlebook.

### Links nobody used kept the Bluetooth radio busy

Two things kept extra Bluetooth LE links open next to my LE Audio stream:

* **My phone's link.** Google's cross-device features talk to my Samsung phone over Wi-Fi when the
  laptop can reach it, and over Bluetooth LE when it cannot. My phone was on a different Wi-Fi network,
  so on November 25 the laptop tried to move that link to Wi-Fi 141 times between 16:57 and 22:26,
  negotiating each attempt over Bluetooth, and every attempt failed. The link stayed on Bluetooth LE and
  was renewed about every 10 minutes. Once my phone was back on the laptop's Wi-Fi network, the link
  moved to Wi-Fi by itself.
* **Lenovo Vantage.** Android's Bluetooth log shows Lenovo Vantage attaching its own connection to
  almost every Bluetooth LE device right after it connects, including my earbuds and my phone. It asks
  for high connection priority and searches the device's services, the link switches to the 2M radio
  mode right after, and Lenovo Vantage keeps the link open after the app that opened it has let go. At 23:55 that night it was the only app holding two LE
  links to my phone, after Google's cross-device service had already moved to Wi-Fi.

### Wireless debugging switched itself off on my Tab P12

Wireless debugging on my Tab P12 turned off by itself without a restart. Android's log showed
"Network disconnected. Disabling adbwifi." at the moment Wi-Fi dropped for a moment, which happened
when my router's 24 hour address lease ran out. Android turns Wireless debugging off when Wi-Fi
disconnects, and the helper's app needs it to stay on.

## How I solved it

### The stored values can be corrected safely

The adb shell user has Android's Bluetooth privileges, so it can read the stored battery values,
write them, and register to be told the moment they change. I checked reading, writing and listening
on both devices. On the Googlebook I also changed the stored left level by one percent and put it back
right away, and both writes were reported to the listener within milliseconds.

### The Batteries widget reads exactly these values

I traced where Google's Batteries widget gets its numbers. The widget asks the Settings app for the
Bluetooth battery data, and Settings answers with `device.getMetadata()` for the left, right and case
levels and charging flags. Those are the values this helper corrects. In my logs the widget asked
about one second after Fast Pair's update, and the helper finishes well before that.

### The helper

The helper is written in Kotlin and runs as the adb shell user through `app_process`, with its code
taken from the installed Buds Battery Fix app. It:

* listens for changes to the stored values of every paired Fast Pair true wireless headset;
* waits 30 milliseconds after a change, because Fast Pair writes the four earbud values one after
  another within about 15 milliseconds, and then looks at the whole picture;
* remembers each real reading Fast Pair stores while it is watching, and never trusts values that
  were already stored when it started, because their age is unknown;
* checks every 30 seconds whether each headset is still connected, so it knows whether a reading can
  still be current;
* exits if a Bluetooth call does not return within 20 seconds, or if Bluetooth is turned off, so a
  fresh helper can start cleanly.

A supervisor script, `budsfix.sh`, starts the helper and starts it again if it ever exits, after
5 seconds, and with longer pauses if it keeps failing.

### Remembering the last reading across restarts

The helper writes each real reading to `last-real.txt`, with the time it arrived, whether the earbuds
stayed connected since, and the device's boot ID. When the helper starts again within the same boot,
it takes that reading back, so a fix that is needed right after an app update still has a real
reading to put back. A reading from an earlier boot is never used.

### Keeping Google's Fast Pair pop-up right

Every 4 seconds while the earbuds are connected to the device and out of the case, the helper looks at
how long ago the earbuds last reported. Play services writes "The device pass battery info to seeker"
to its log at every report, whoever caused it, so the helper counts every report, including those the
earbuds send by themselves and those the other device caused. When the last report is 90 seconds old,
it knocks once:

* **On my Googlebook,** Play services uses the LE form of the Message Stream, an L2CAP channel on the
  LE link. The helper learns that channel number from Bluetooth's log, opens the same channel for a
  moment and closes it. The earbuds allow one such stream per device, so Play services' own stream
  closes, Play services opens it again within seconds, and the earbuds report. This never touches the
  Classic link.
* **On my Tab P12,** Play services uses the Classic form, an RFCOMM channel. The file `knock-rfcomm`
  in the helper's folder makes the helper knock there instead. The earbuds refuse the helper's
  connection, but the attempt still closes Play services' stream, and the earbuds report when Play
  services reconnects.

20 seconds after each knock, the helper checks Play services' log for the earbuds' report. Only then
does it count the knock as done. Otherwise the app says "Needs attention" with the reason, and the
helper waits the normal 90 seconds before it tries again. That warning clears itself as soon as the
earbuds are put away, disconnect or report again. I added this after I opened the case and closed it
again at once: the earbuds were asleep but still listed as connected, and the helper had knocked every
21 seconds and kept the warning for a day.

If Fast Pair shows the earbuds as unknown although they reported less than 112 seconds earlier, the
app says so too, and that warning also clears itself once the earbuds report again or are put away.
Until December 14 nothing cleared it, and on my Tab P12 it stayed on screen for ten days. Between
December 4 and December 13 this happened twice on my Tab P12 and once on my Googlebook. Each time,
Play services had been reconnecting its stream to the earbuds within the 17 seconds before. On the Tab
P12 it logged "non-BATT advertisement upgrades to BATT advertisement" both times, and Fast Pair stored
the earbuds' next "unknown" broadcast. Once the pop-up showed only the case for less than 30 seconds;
the other two times it kept all three levels. Whenever Fast Pair shows the earbuds as unknown, the helper knocks at once
(unless a knock is already running or waiting), and the stored values fix corrects the widget and the settings at the
same moment.

### Keeping the Classic link quiet while LE Audio plays

Android never delivers events like "link opened" or "link closed" to an app that carries its "stopped"
mark. It decides that when it sends the event, so it holds even while the app is running. A
force-stop sets that mark, but it also cancels the app's scheduled jobs and alarms and removes its
notifications, which I did not want. The adb shell user may set only the mark, without any of the
rest. The helper reads Bluetooth's log as it is written and reacts to these lines on a thread of its
own:

* **Another app tries a Classic connection to the earbuds** (the Google app's tries, for example) while
  audio plays to them over LE Audio, the Classic link is down and the Pixel Buds app is only in the
  background. The helper sets only the stopped mark on the Pixel Buds app, before the link comes up, so
  Android does not tell that app about the link. Once the other app's try has ended, the helper closes
  the idle Classic link from the device's side and clears the mark 150 milliseconds after the link reads
  closed. If no link comes up within 3 seconds, or the try ends without one, it clears the mark at once.
  The mark is never kept longer than 6.5 seconds. Nothing else happens to the Pixel Buds app: it is not
  stopped, and the other app's try goes on as it would have.
* **The Pixel Buds app opens its Classic connection while audio plays over LE Audio**, or audio starts
  while it holds one (Android tells the helper through its audio playback callback, and the helper
  also checks every 4 seconds). The helper then:

  1. sets only the stopped mark on the Pixel Buds app;
  2. stops the app with Android's regular stop, which ends its processes but keeps its jobs, alarms and
     notifications;
  3. closes the idle Classic link from the device's side with Android 17's `disconnectAcl`, for the
     Classic transport only, so LE Audio keeps playing;
  4. clears the mark 150 milliseconds after the link reads closed.

  It does this at most 6 times in 10 minutes and at least 10 seconds apart; past that limit it waits
  and says so under Needs attention. Android's companion service starts the Pixel Buds app again 10
  seconds after every stop, which is normal.

In an earlier test the full fix acted 3 milliseconds after playback started, the Classic link was
closed 147 milliseconds later, and the mark lasted 299 milliseconds. A watchdog clears the mark after 3
seconds at the most (6.5 seconds for a mark set ahead) if anything stalls. If the helper ever stops
while the mark is set, it clears the mark at its next start. It never sets the mark when the app
already carries one that it did not set, and it never acts while the app is on screen or runs a
foreground service, such as a firmware update. It sets the mark ahead at most 30 times in 10 minutes.
The Google app makes 14 tries after each connection, so this limit is only reached if something
unusual happens, and then the helper says so under Needs attention.

The helper also keeps a flanging watch. Every stretch in which the Pixel Buds app held its Classic
connection while audio played over LE Audio is written to its log with its length, and the self-check
shows how many such stretches there were that day, their total length and the longest one. A stretch
longer than 20 seconds, which means the fix could not end it, is shown under Needs attention.

Right after the helper starts, before the live log has shown whether the Pixel Buds app holds its
connection, the helper searches Bluetooth's log for that app's newest Classic line instead, at most
once a minute.

On my Googlebook's Bluetooth service, `disconnectAcl` reports an error code even when it does close
the link, so the helper ignores the code and waits until the link actually reads closed.

### Closing Bluetooth links that only Lenovo Vantage holds

Every minute, on a device where Lenovo Vantage is installed, the helper asks Android which devices are
connected over Bluetooth LE, which takes about a millisecond. Only when a device that is not paired has been connected for at least 2 minutes does it
read the Bluetooth service's report, at most once every 2 minutes, with a 10 second deadline and a
4 MB cap. That report lists, for every LE link, which apps hold it. When the only holder of a link has
been Lenovo Vantage for at least a minute, the helper closes that link with `disconnectAcl` on the LE
transport.

It never touches paired devices, so my earbuds and paired Lenovo accessories, such as a mouse, stay
connected. It never touches a link that any other app holds, so Google's own features keep their links.
Lenovo Vantage keeps its permissions and keeps working. When links it held closed on November 25, it did
not try to reconnect.

Out of the box this check only writes to the log which links it would close. The switch file
`close-vantage-only-links` turns the closing on, and `no-vantage-link-check` turns the check off.

If you use Google's cross-device features with a phone, keep the phone on the same Wi-Fi network as the
laptop. Then those features use Wi-Fi instead of a Bluetooth LE link.

### Keeping Bluetooth from deadlocking when LE Audio stops

Most of the Bluetooth crashes on my Googlebook were not the chip. Android's Bluetooth module (com.google.android.bt
version 371899999, code from June 2026) deadlocks when an LE Audio device stops being the active device while the
audio clock of its stream is still running: the thread that shuts the stream down holds a lock while it waits for
the stream's worker thread, and the worker's last task needs that same lock. After 2 seconds Android aborts
Bluetooth (`handler.cc:115 ClearAndWaitUntilStopped`). I found this crash 23 times in the crash reports from
November 13 to December 13, with both my Pixel Buds and my Galaxy Buds 4. When audio was still flowing, 6 of 7 such
moments in my saved logs crashed; when the stream had already stopped, none did. Google fixed this in its own code
(commit 5cf98f216, merged June 26, 2026), but that fix is not in the module on my Googlebook.

The helper's stream guard stops the audio clock before a link ends, with the same "LeAudioSuspended" switch Android
uses during calls. With the clock stopped, the shutdown never needs that lock. It acts on these warnings:

* **Link check:** while audio flows to an LE Audio device, the helper reads one small value from the earbuds every
  250 ms. In my tests they answered within 24 to 110 ms. After 1 second without an answer it stops the clock;
  Android only declares a silent link lost after 5 seconds.
* **Disconnects the device starts itself:** Bluetooth's log shows the request before the link drops: 26, 28 and
  39 ms before it in my tests on December 15, and only 6 ms on December 17, when the guard still stopped the clock
  3 ms ahead of the drop.
* **The lid closing**, through the same device state callback Android's Bluetooth sleep code uses (on my Googlebook
  only; my Tab P12 has no lid). While the lid is closed the link check pauses, because the laptop goes to sleep.
* **A lost audio channel:** Bluetooth logs every LE Audio channel that closes. When one closes for any reason other
  than this device ending it, for example because the earbuds closed it, the guard stops the clock. This is how the
  guard caught my Pixel Buds going into their case on December 14 and 15, both times within 3 ms and with a clean
  teardown. If the earbuds still answer reads sent after that a second later, the link is alive (for example only one
  earbud went into the case), and the stream resumes at once. I have not tested that case yet. Bluetooth writes the
  same log line for every connection that closes. Until December 25 the guard took each of them for a lost audio
  channel and sometimes paused my earbuds for 3 seconds without need, for example when their own Classic link closed
  or when the Googlebook could not reach my phone. The guard now follows which connection each number in the log
  belongs to, and it pauses the stream only when an audio channel or the earbuds' own LE link really ended. If it
  does not know a number, Bluetooth's next log line decides. After a system update that changes these log lines, the
  guard shows a warning when link changes no longer have their line three times in a row. I tested the changed lines
  only on my computer, not with a real update. This works with
  earbuds made of one device, such as my Pixel Buds. With earbuds made of two devices the line does not say which
  earbud's channel closed, so the guard leaves that case to the link check and the last net.
* **A last net:** the moment a link to the active device ends. After a Bluetooth restart the helper opens it again.

**A short pause without need can still happen.** In December the guard paused my earbuds 20 times although their
connection had not ended. My saved Bluetooth logs and reports show the cause of 16 of these pauses, and the rule of
December 25 no longer pauses for any of them: 9 times the earbuds' own Classic link closed, 4 times a link to another
device failed while it was being opened, and 3 times another device's link ended. The other 4 pauses (one on December
15, one on December 17 and two on December 23) are unexplained, because I found nothing about them in my saved logs.
I tested the new rule with saved logs on my computer. I have not yet watched it on the Googlebook while audio plays.

These rare cases can still pause the audio. I know them from reading the code, and none of them shows up in my saved
logs. The unexplained pauses may have been one of them:

* An audio channel is lost but the earbuds stay connected, for example after a short radio fault or when one earbud
  goes into the case. The pause lasts 1 to 3 seconds. With earbuds made of two devices this can also happen when
  Android names only one of them as active and the other one loses its channel.
* The earbuds do not answer the link check for 1 second but stay connected. The pause ends with their next answer, or
  after 8 seconds at the latest.
* The laptop or an app asks to disconnect the earbuds, and they stay connected. The pause lasts up to 3 seconds.
* The lid closes while the earbuds are active, and the laptop stays awake. The pause lasts up to 30 seconds. The
  guard does this on purpose, because it cannot know that the laptop will not go to sleep.
* A system update brings a new Bluetooth module. Until the audio has stopped normally once, the end of a connection
  that was opened before the helper started can pause the audio for up to 3 seconds. If the update also changes the
  log lines, such pauses can come back until I adapt the guard.

The guard resumes the stream as soon as the earbuds have not been the active device for 300 ms, because Android's
teardown is then over. After a link check warning it also resumes as soon as the earbuds answer again. After a lost
audio channel it resumes once a second has passed and the earbuds have answered a read sent after the pause. After
any other warning it resumes 3 seconds later if the earbuds are still the active device, and it never holds the
stream for more than 8 seconds. After the lid closes, it resumes when the lid opens, when the earbuds are no longer
active, or after 30 seconds if the Googlebook stayed awake. A resume that fails is tried again, and a stream that a stopped helper left
suspended is resumed when the helper ends or starts again. The link check uses only an opportunistic GATT client,
which shares the link that already exists and never opens or holds one. In a test on December 15 with a tone
playing, Android logged that the check registered as an opportunistic client, and the check got 110 answers
during a test run of 28 seconds with a 20 second tone. On an Android version without such a client, or without
Android's check of whether a device is connected over LE, the link check stays off. On a device without LE Audio, like
my Tab P12, the stream guard has nothing to guard: once Bluetooth's list of supported profiles shows no LE Audio, it
stops asking Bluetooth for the active LE Audio device and checks that list again only after a Bluetooth restart. It
checks itself through updates: it warns under Needs attention if the audio switch answers with an error, if its
log reader ends three times in a row within a minute of starting, if its link check cannot join the earbuds' link
or keeps stopping the stream for reads that are never answered, if it cannot write its suspension mark, or if its
instant reaction cannot start, and it notes when the Bluetooth module
changes, because a newer module may contain Google's fix. The guard never connects or disconnects anything, so a manual disconnect stays disconnected, and a real
drop reconnects by itself as before. With earbuds made of two devices, such as my Galaxy Buds 4, it does not
pause the stream when only one earbud drops, because I believe Android then keeps the other one playing and tears
nothing down. I have not tested that yet.

### Reconnecting the earbuds after the Googlebook slept

The helper does not wait for an announcement that may never come. Play services writes the buds' battery values
as soon as it sees their Fast Pair broadcast; on December 15 that happened one second after the Googlebook woke.
If the buds are then not connected to the Googlebook over LE Audio, the helper waits one second, waits until its log
reader has read every line up to that moment, checks again, and connects them. My rule stays intact: a real drop, or
taking the buds out of the case, reconnects by itself, but a manual disconnect stays disconnected. A manual
disconnect is one I make myself in the Bluetooth panel or in Settings; the Bluetooth log names the app that asked,
and a disconnect asked for by any other app counts like a drop and is only noted in the helper's log.

The block ends in four ways: when a bud reports charging in the case, which ends it at once; when the buds are
connected over LE Audio again, which the helper also checks every 30 seconds; when my Googlebook restarts; or when
the running helper has had no new battery values for the buds for 10 minutes of awake time and then gets some, for
example after they lay in their closed case. Only awake time counts, because my Googlebook gets a report from the
buds within a second of waking while I use them on my Tab P12, and counting the sleep would end the block after
every sleep. Fast Pair writes only values that changed, so 10 minutes of steady values count as not seen too.

The helper never connects them while a bud reports charging in the case (a connect that is waiting is dropped when
such a report arrives), while the lid is closed, while Bluetooth is off, or while it cannot read the Bluetooth log
(then it could miss a manual disconnect). Because Fast Pair may not write again for minutes, a connect held back by
one of those pauses is tried again every 5 seconds for 2 minutes once the pause ends. It tries at most twice in 10
minutes, at least a minute apart, a count that survives restarts, and only does this where LE Audio is allowed for
the buds and Classic audio, both music and calls, is switched off for them (my Googlebook). When the helper starts
again after a stop, it first reads the log lines it missed, as far back as Android's log still reaches, so a manual
disconnect made in between still counts, and it connects nothing until it has caught up. My Googlebook's log
reached back about 80 minutes when I measured it; if a stop lasted longer, the helper logs that a manual disconnect
from before that time cannot be seen. On my Tab P12 they reconnect by themselves over Classic, and two helpers both
pulling the buds could push each other off, since the buds hold two devices at a time.

A connect that failed, or a sighting that the limits allowed no try for, is repeated by itself for up to an hour of
awake time after the sighting, about every 10 minutes, so that one try always stays free for the next real sighting.
Such a repeat waits while the display is off. A report in which all three levels are unknown does not count as a
sighting any more, because it is Play services' own reset and says nothing about where the earbuds are.

### Listening for the earbuds after a restart (switched off by default)

After a restart on December 23 my earbuds stayed unconnected for 23 minutes although they were in range. Android then
only waited for an announcement that the earbuds did not send, and Fast Pair had written its battery values before the
helper started, so there was no sighting either.

The reconnect assist can therefore listen once after each Bluetooth start for the Fast Pair broadcast of the earbuds,
for at most 30 seconds, in Android's mildest scan mode and without opening a link. When it hears them, it makes one
normal connect under all the rules above. When it hears nothing, it does nothing. In a test on December 25 a separate
program heard five broadcasts of my earbuds on my Googlebook, the first after 4.7 seconds. The earbuds send the newer,
extended kind of broadcast, which Android's scanner passes on only when it is asked for with `setLegacy(false)`.

This part runs only where the file `start-check-on` exists. Earbuds that are heard from their closed case could show
"Connecting" there for up to 30 seconds, so I kept it off until I had tested that. On December 25 I listened twice for
30 seconds with my earbuds charging in the closed case, once at about 76 percent and once full. My Googlebook heard no
broadcast under the earbuds' own address, which is the only one the helper accepts. Fast Pair's own records from that
night show that it heard them in the closed case only under another, changing address. I then switched this part on for
my Googlebook.

I restarted the Googlebook once with it that night, with the earbuds out of the case. The helper began to listen at
03:19:25, heard them 0.3 seconds later and asked Android to connect them. When it checked at 03:19:39, they were
connected over LE Audio, and I had not touched anything. I have not tested a restart while my Tab P12 plays sound to the
earbuds, and I have not tested full earbuds that no longer charge in the closed case.

### Knocking without leaking on the Tab P12

The helper now keeps the Message Stream channel it learned, even when a knock is refused, and saves it in the file
`knock-rfcomm-port`, so it survives restarts. It looks the channel up again only when three knocks in a row bring
no report from the earbuds, and at most once every 6 hours. On December 15 the first knock with this change used
the fixed channel, and Play services had the earbuds' report 5.8 seconds later. Right before every knock, on both
devices, the helper checks that the earbuds' link is still up, so a knock never calls earbuds that were just
disconnected. While that link is not up, it does not knock, and it reads no log for a knock either.

### Restarting Bluetooth before it runs out of file handles

Where the file `restart-full-bluetooth` exists (my Tab P12), the helper reads from Bluetooth's log how many file handles
are open. From about 20,000 of 32,768 on, it waits for a quiet moment and then ends the Bluetooth app once with
Android's force-stop. Android starts Bluetooth again by itself, and its switch stays on all the time. A moment is quiet
when, for at least 3 minutes, the screen was off, nothing played, there was no call, and no earbuds, headset, phone,
computer or shared network was connected. A mouse or a keyboard on that Bluetooth loses its connection for a few
seconds. Two planned restarts are always at least 6 hours apart.

### Noticing a lost listener

On my Tab P12, the helper compares the stored battery values every 30 seconds with the last ones it was told. When a
stored value differs at two checks in a row, a change was missed. The helper then registers a new listener first and
takes its old one off afterwards. In that order the list never becomes empty, so the helper never causes the very fault
it repairs, and no other app's listener is touched. It does this at most 12 times an hour. When a change was missed
three times in a row although it listened again each time, it says so under Needs attention.

### Keeping the pictures of the earbuds

Where the file `keep-buds-pictures` exists (my Tab P12), the helper keeps Android's setting
`storage_native_boot/storage_threshold_percent_high` at 2. Android's default is 20. The regular cache clean-up then runs
only while less than 2 percent of the storage is free. The helper reads the setting 20 seconds after every start and
then every 6 hours of awake time, and sets it again with `device_config override` if an update reset it, at most 5
times per start. This changes the clean-up for every app: other apps' caches can grow larger between two clean-ups.
Android's separate clean-up for a nearly full device still works. To undo it, rename the file and run
`adb shell device_config clear_override storage_native_boot storage_threshold_percent_high`.

### Keeping media apps from being frozen while Bluetooth asks them for the track

For the crash on my Tab P12 while I watched YouTube, the helper keeps every app that has an active media session
from being frozen in the background. Every 30 seconds it reads Android's media session report and runs
`cmd activity unfreeze --sticky` once for each process of those apps; Android's own help says this "persists the
unfrozen state for the process lifetime". I cannot tell which of an app's processes Bluetooth's request reached,
so all of them are kept unfrozen, except isolated sandbox processes, such as Chrome's sandboxed tabs, which I
believe cannot hold a media session. Bluetooth's request for the current track then reaches an app that can
answer. An app whose media session becomes active, or a media app that starts a new process, is covered at the
next check, about 30 seconds later. The trade-off, which I accepted: media apps can use a little more battery in the background.
Android can still close them when it needs memory. The helper warns under Needs attention if an update changes
the report or the command.

### Recording Bluetooth crashes

When Bluetooth crashed on November 25, the system log from before the crash had already rolled over by
the time I looked, so its cause could not be traced. Android's Bluetooth manager keeps a list of the
times Bluetooth crashed since the device started. 15 seconds after every start of the helper, and then
every 10 minutes while Bluetooth is on, the helper reads that list from the Bluetooth service's report, with
a 10 second deadline and a 4 MB cap, and compares its length with the number it saved before. A quick
Bluetooth restart, such as the one after a crash, starts the helper again only when its 30 second check
happens to find Bluetooth off, so a crash may first be noticed at the next 10 minute read. The new count is
saved only after the record is written, so a record cut short by the helper ending is made again. When it grew, the helper saves the system log from 10 minutes before the first new crash,
with a 12 MB cap and a 30 second deadline, together with the Bluetooth service's report, into
`bt-crashes/`. It only reads and saves; it changes nothing on the device. On my Tab P12 the main log
covers only about 75 seconds, so a record there can lack the main log lines from before the crash. Each record is compressed with
gzip: my uncompressed records were 7 to 12 MB, and the same log compresses to under 1 MB. Recording
stops when the folder reaches 200 MB. Until December 14 the records were not compressed and the limit
was 100 MB, which ten records filled.

### Keeping Wireless debugging on, on the Tab P12

Only with the file `keep-wireless-debugging` in the helper's folder, the helper checks every 30
seconds whether Wireless debugging is on. If it is off, it switches it back on only when Android's
log shows that Android itself turned it off because Wi-Fi dropped, and only once Wi-Fi is connected
again, at most 3 times an hour. If Wireless debugging was turned off for any other reason, for example
by hand, it stays off, and the helper then looks at Android's log about it only every 5 minutes.

### Putting the earbuds back on LE Audio's auto-connect list

In the Bluetooth service on my Googlebook, setting a device's LE Audio connection policy to "allowed"
does two things: it switches LE Audio on for the device, which puts it back on the auto-connect list,
and it asks LE Audio to connect it. It is the same call that the LE Audio switch in Settings makes,
and the adb shell user may make it.

The helper notices each new start of the Bluetooth service, by its process ID and start time. Once
the service has run for 10 seconds, so LE Audio has loaded the paired earbuds, the helper reads the
Pixel Buds' LE Audio setting in the current Android user. If it is not "allowed", the helper leaves
it that way. If the earbuds are connected or connecting, it changes nothing. While a manual disconnect
blocks the earbuds, it leaves them alone too, because re-applying the setting asks LE Audio to connect
them, and it does the step once the block has ended.

Otherwise it reads that Bluetooth process's own log lines about the earbuds' LE Audio connection
state. When the latest one says they are on the auto-connect list, it changes nothing. When there is
none, which is what the failed restart looked like, it sets "allowed" again. The value stays the
same, so no setting changes. 35 seconds later, after LE Audio's 30 second connection request has had
time to finish, it reads the log again and confirms that the earbuds are connected or back on the
list. It does all this once per Bluetooth start, so a later restart of the helper itself, for example
after an app update, does not repeat it.

The log is read in a bounded way: only the Bluetooth process's lines about these earbuds, read while
they arrive, with a 10 second deadline and a 256 KB cap, after which the reader closes the pipe and
stops the command. If the log cannot be read, or an update changed its wording, the helper does not
guess. It sets "allowed" again anyway, which I tested and found harmless both when the earbuds were
missing from the list and when they were on it.

### Staying working through updates

An update of GooglebookOS, the Bluetooth module or Play services could change any of the system
parts this fix uses. So at every start, and from then on whenever something changes, the helper checks
each of them and writes the result to `/data/local/tmp/budsfix/health.txt`, one line per item, marked
`ok`, `info` or `attention`:

* that it could open Bluetooth as the adb shell user, and which of its four ways worked;
* that the adb shell user still has Android's Bluetooth privileges, which the battery fix needs;
* that each pair of Pixel Buds is marked by Fast Pair as true wireless earbuds and that Android
  accepted the listener for their battery values;
* whenever it writes a correction, that Android accepted every value;
* that it can find Bluetooth's process and that LE Audio answers. It also looks for a Bluetooth
  process whose name an update changed, by its name pattern and Bluetooth's user ID, but I could not
  test that case;
* the outcome of the LE Audio step and its confirmation;
* that the stream guard runs and which of its warnings work, that its audio switch answers as expected, that it
  can write its suspension mark, that it can ask Android for the active LE Audio device, that its link check can
  join the earbuds' link and Android accepts its reads, that its log reader keeps running, that its lid watch
  started where the device has a lid, that all of its start steps worked, that its checks do not keep failing, and
  which Bluetooth module is installed;
* that the reconnect assist runs and can act on this device, and that Android's connect call answered as expected
  the last time it was used;
* that the media freeze guard can read the media session report and the list of running processes, and that
  Android's unfreeze command answers as expected;
* that the pop-up guard's knocks bring a report and that it can find Play services' LE stream channel;
* that the Classic link fix could set and clear the Pixel Buds app's stopped mark and close the link, that it
  stays within its limits, that it can watch audio playback, and how often and how long the Pixel Buds app held
  its Classic connection during LE Audio playback that day (the flanging watch);
* that the crash recorder can read Bluetooth's crash list, and whether its folder is full;
* where it is switched on, whether Wireless debugging is on;
* that the battery levels Google Play services stores still have the form the helper understands;
* on my Tab P12, when the listener last heard a battery change, how many file handles of Bluetooth are open, and that
  the setting for the pictures is in place;
* the system build and the Bluetooth and Play services versions.

It keeps the versions in `versions.txt`. When an update changed one of them, the log says which one,
from which version to which, and the self-check runs right after. `budsfix.sh status` shows every
`attention` line and a summary. The app reads those lines at every check. If there are any, its
window says **Needs attention** with the reasons and it shows a notification, which goes away by
itself at the first check that finds everything working again. When a warning ends, the helper sends
the app its own "check now" command, at most once every 30 seconds, so the app does not wait for its
next 15 minute check. **Check now** in the app also asks the helper to run its self-check again and
says whether it answered within 20 seconds.

### The app

The Buds Battery Fix app is a native Android app written in Kotlin. It has its own paired Wireless
debugging key, separate from every other tool. At every restart, and every 15 minutes, it connects
to the device's own Wireless debugging service, proves it is talking to Android's adb service,
installs the bundled supervisor script if it changed, and makes sure the fix is running. After an
app update it restarts the helper with the new code. If the fix has not been running for an hour, it
shows a notification.

### Tests

* **Imitation test, on both devices:** a test tool first stored a real reading of 97% left and 96%
  right, then the bad combination with the case at 100%. On the Googlebook the helper put back 97% and
  96% about 40 milliseconds after the bad values were written. On the Tab P12 it took about a tenth of
  a second. The original values were restored afterwards.
* **Restarts:** I killed the running helper and the supervisor started a new one 5 seconds later.
  After an app update, the app restarted the helper with the new code by itself.
* **Independence:** I disconnected my computer from the Tab P12 completely for 45 seconds. The same
  supervisor and helper kept running.
* **Real restarts:** after I restarted my Googlebook, the app started the fix by itself, 16 seconds
  after Bluetooth came up, without the Linux Terminal or the app's window. I restarted again with the
  LE Audio step installed and the earbuds in the closed case. On that restart Bluetooth put the
  earbuds back on the auto-connect list by itself, the step ran 13 seconds after Bluetooth started,
  and when I took the earbuds out they connected by themselves over LE Audio and stayed connected.
* **Real bad values:** on November 10, 2026, it caught Fast Pair's real bad values for the first time
  on both devices. On the Googlebook, Fast Pair stored both earbuds as unknown with the case at 97%,
  and the helper put back 100% left and 100% right, which the earbuds had reported 2 minutes earlier
  while staying connected.
* **LE Audio, in the broken state after a restart:** I re-applied the earbuds' "allowed" LE Audio
  setting by hand while they were in my ears and not connected. They connected over LE Audio
  2 seconds later.
* **LE Audio, in the normal state:** with the earbuds back on the auto-connect list and in the closed
  case, I did the same. The connection request timed out after 30 seconds, the earbuds stayed on the
  auto-connect list, and when I took them out they connected by themselves over LE Audio. So the step
  does no harm after a restart where nothing went wrong.
* **On the Tab P12,** which does not use LE Audio, the new helper correctly reported that LE Audio is
  not in use and changed nothing.
* **The log check,** with the earbuds in the closed case: it read their state as on the auto-connect
  list, and the fix then said "already on LE Audio's auto-connect list; nothing changed". With the
  earbuds in my ears, it read them as connected.
* **The confirmation:** in a test run that re-applies the setting regardless, the helper re-applied
  it with the earbuds in the case and confirmed 35 seconds later that they were back on the
  auto-connect list. When I took them out, they connected by themselves over LE Audio.
* **The log reader's limits:** a small read finished normally, a large read stopped at a 4 KB cap,
  and an endless read stopped at a 2 second deadline. No reader process was left behind, and
  Bluetooth kept responding.
* **Restarts and the saved reading:** on my Googlebook, the helper took its saved reading back at
  each of its 13 restarts between November 11 and 12, 2026, all of them after app updates.
* **Google's pop-up on my Googlebook:** for 15 minutes of video on November 12, 2026, the pop-up
  showed left, right and case at every minute I checked, except while the earbuds were in the case.
  Play services got the earbuds' report 7.2 to 7.4 seconds after each knock, and the knocks never woke
  the Classic link. Once a report took 18 seconds, so I moved the knock from 95 to 90 seconds.
* **A miss while idle:** on November 12 at 01:44, with no audio playing, the pop-up showed only the
  case for less than half a minute, starting exactly 2 minutes after the earbuds' last report. Until then the guard only
  knocked during audio, because that was the only time I had seen the earbuds advertise "unknown". It
  now knocks whenever the earbuds are connected and out of the case.
* **Google's pop-up on my Tab P12:** the earbuds refused the helper's RFCOMM connection, Play services
  reconnected over RFCOMM 5 seconds later, and it got the earbuds' report 5.8 seconds after the knock.
* **Both devices at once:** for 8 minutes on November 12, with the earbuds connected to both devices,
  the pop-up showed left, right and case on both at every minute I checked. On the Tab P12 no audio was
  playing, and its guard knocked four times. Play services got the earbuds' report 5.6 to 15 seconds
  after each knock on the Tab P12, and 7.2 to 10.3 seconds after each knock on the Googlebook.
* **The Classic link during LE Audio:** on November 12 at 02:04, while a video played over LE Audio,
  the helper stopped the Pixel Buds app with the regular stop and the Googlebook closed only the
  Classic link. The link was down 440 milliseconds after the request, and the stopped mark lasted
  612 milliseconds in total. Android did not wake the app. It restarted 10 seconds later through
  Android's companion device service and stayed off Classic, and 20 seconds later the link was still
  closed. I heard no flanging during that video. In the first try a minute and a half earlier, the
  helper had
  trusted `disconnectAcl`'s error code, cleared the mark after 18 milliseconds, and the app woke up and
  reconnected, which is why it now waits for the link to read closed.
* **The instant reaction:** on November 26 at 00:04, I moved my earbuds from my Tab P12 to my
  Googlebook while they were in my ears and started audio. The helper acted 3 milliseconds after
  playback started, the Classic link was closed 147 milliseconds later, the stopped mark lasted 299
  milliseconds, and the link was still closed 20 seconds later. I heard no flanging. Before this change
  the helper looked only every 4 seconds, and on November 25 I had heard about 4 seconds of flanging in
  the same situation.
* **Links held only by Lenovo Vantage:** on November 26 at 00:01, in log-only mode, the helper reported
  two LE links to my phone held only by Lenovo Vantage. After I turned the closing on, it closed both at
  00:05:36, after Lenovo Vantage had held them alone for 607 and 645 seconds. Lenovo Vantage kept
  running in the same process without an error, nothing reconnected, Bluetooth stayed on, and my
  earbuds stayed connected over LE Audio.
* **The stream guard:** on December 14, with my Pixel Buds in my ears and a quiet test tone playing, closing
  the earbuds' LE link without the guard reproduced the exact crash. With the clock stopped first, 10 of 10 runs
  shut down cleanly. With the guard installed, it saw a disconnect request coming, stopped the clock in 1.7 ms,
  the link dropped about 20 ms later, Android's teardown finished cleanly, and the stream resumed 306 ms after it.
* **The reconnect assist:** on December 15 I put the buds in their case, closed the Googlebook's lid, took the
  buds out (they connected to my Tab P12) and opened the lid a minute later. Right after the Googlebook woke, the
  helper saw the buds and connected them, and 12 seconds later they were connected to both devices. In the same
  test the stream guard stopped the audio clock in 1 ms when the buds went into the case. Six seconds after the buds
  went into their case, that first version also asked Android to connect them. They did not connect, and since then
  the helper never connects them while a bud reports charging in the case.
* **The crash recorder:** a test run by hand read the Bluetooth manager's list of the three crashes of
  November 25, and read 10 minutes of system log, about 3.3 million characters, in 0.2 seconds, without
  writing anything. From November 26 to December 12 it saved ten real records on my Googlebook, until
  the folder passed its 100 MB limit. The first holds the chip's hardware error 0x0a. In the others that show
  the cause, Android's Bluetooth stack stopped itself because one of its own threads did not stop in
  time (`handler.cc:115 ClearAndWaitUntilStopped`), which is a different problem from the chip. On
  December 14 the same test also compressed 10 minutes of log, about 4.7 million characters, to 0.4 MB
  in 0.06 seconds and read it back identical.
* **Wireless debugging on my Tab P12:** on November 11 at 21:56, Android turned Wireless debugging off
  after a Wi-Fi drop, and the helper switched it back on within the same minute.
* **The self-check and the warning:** on my Googlebook every check passed. I added a test line marked
  `attention` to the self-check file, and the app showed the "Buds Battery Fix needs attention"
  notification with that text. After I took the line out, the app's next check removed the
  notification.
* **Warnings that clear themselves:** on December 14, with my earbuds in my ears and connected to my
  Tab P12, `test-imitate-unknown` wrote the "both earbuds unknown" values. The helper put back the real
  levels after 68 milliseconds, raised the warning and knocked. I asked the app to check right away,
  and its notification appeared within 3 seconds. The earbuds reported 5 seconds after the knock, and
  the helper confirmed that report at its 20 second check, ended the warning and asked the app to
  check. The notification was gone within 2 seconds after that, about 20 seconds after it appeared. When I then pressed **Check now**, the app said "Its self-check
  ran just now" and showed the new self-check time. On both devices the rule test passed all six cases,
  and the helper answered a self-check request within 2 seconds on the Tab P12 and 10 seconds on the
  Googlebook.

## Requirements

* A device with Google Play services and Fast Pair, running Android 14 or newer. I use it on my
  Lenovo Googlebook 15 with GooglebookOS (Android 17) and on my Lenovo Tab P12 with Android 15. I have
  not tested Android 14.
* Fast Pair earbuds that report left, right and case levels. I have only tested Pixel Buds 2a.
* The Linux Terminal with adb, a JDK and the Android SDK build tools 35.0.0 with the android-35
  platform, and a paired Wireless debugging connection to each device. The shared
  [Getting Started guide](https://github.com/iamflying29-sketch/googlebook-projects/blob/main/GETTING-STARTED.md)
  covers all of these, and also explains how to find your Android user ID and why you should turn on
  **Disable adb authorization timeout**.
* JetBrains' Kotlin command-line compiler, which the Getting Started guide does not cover. Download
  `kotlin-compiler-<version>.zip` from the
  [Kotlin releases page](https://github.com/JetBrains/kotlin/releases) and unpack it so that
  `~/tools/kotlin/kotlinc/bin/kotlinc` exists:

  ```bash
  mkdir -p ~/tools/kotlin
  unzip ~/Downloads/kotlin-compiler-*.zip -d ~/tools/kotlin
  ~/tools/kotlin/kotlinc/bin/kotlinc -version
  ```

  If you keep the compiler somewhere else, set `KOTLIN_HOME` to its `kotlinc` folder. I build with
  version 2.4.21.
* `openssl`, to turn the app's key into the format the app reads: `sudo apt install openssl`.

## Installation

These steps set up one device. To set up a second device, repeat steps 2 to 6 for it with its own key
folder, and add `-s <DEVICE_IP>:<PORT>` to each `adb` command so it goes to the right device.

### Step 1. Build the app

```bash
git clone https://github.com/iamflying29-sketch/googlebook-buds-battery-fix.git
cd googlebook-buds-battery-fix/app
KS_PASS='<your keystore password>' ./build.sh
```

This builds the version for my Googlebook. My Tab P12 runs a version with five different files, which are in the folder
`tab-p12`. To build that one, make a second copy of the repository and copy those files over the others first:

```bash
cp tab-p12/*.kt app/src/kotlin/local/budsfix/
```

The first build creates `keystore.jks` with your password. Keep both, because every later version
must be signed with the same keystore to install as an update.

### Step 2. Install it and give it what it needs

Use your Android user ID from the Getting Started guide. On my Googlebook it is 10, and on my
Tab P12 it is 0.

```bash
adb install --user <USER_ID> BudsBatteryFix.apk

# notifications, for the "not running" warning
adb shell pm grant --user <USER_ID> local.budsfix android.permission.POST_NOTIFICATIONS

# access to the device's own Wireless debugging service, needed on GooglebookOS (Android 17);
# Android 15 has no such permission, and the app works there without it
adb shell pm grant --user <USER_ID> local.budsfix android.permission.ACCESS_LOCAL_NETWORK

# battery: let its 15 minute check run, and never revoke its permissions automatically
adb shell cmd deviceidle whitelist +local.budsfix
adb shell appops set --user <USER_ID> local.budsfix RUN_ANY_IN_BACKGROUND allow
adb shell appops set --user <USER_ID> local.budsfix AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore
```

### Step 3. Create the app's own key

```bash
C=~/.config/buds-fix/googlebook
mkdir -p $C/adbhome/.android && chmod 700 $C $C/adbhome $C/adbhome/.android
cd $C/adbhome/.android && adb keygen adbkey
head -c 24 /dev/urandom | base64 | tr -d '/+=' > $C/p12.pass; chmod 600 $C/p12.pass
openssl req -new -x509 -key adbkey -out $C/cert.pem -days 36500 -subj /CN=BudsBatteryFix
openssl pkcs12 -export -inkey adbkey -in $C/cert.pem -out $C/key.p12 -passout "pass:$(cat $C/p12.pass)"
chmod 600 $C/cert.pem $C/key.p12
```

### Step 4. Pair the key with the device

On the device, open **Settings > System > Developer options > Wireless debugging**, tap **Pair device
with pairing code**, and leave that window open. Use the code and the **IP address & Port** shown in
that window. The pairing port is different from the normal one.

```bash
HOME=$C/adbhome adb -P 5045 pair <DEVICE_IP>:<PAIRING_PORT> <PAIRING_CODE>
```

It answers "Successfully paired". The separate adb server on port 5045 keeps this key apart from your
own adb key. Under **Paired devices**, the new entry is named after the computer that paired it, the
same name as your own adb key, so the name does not tell them apart. The **Device fingerprint** on an
entry's details page does. This prints the fingerprint of the app's key:

```bash
awk '{print $1}' $C/adbhome/.android/adbkey.pub | base64 -d | md5sum | cut -c1-32 | tr a-f A-F | sed 's/../&:/g; s/:$//'
```

### Step 5. Hand the key to the app and start the fix

```bash
adb shell am broadcast --user <USER_ID> -n local.budsfix/.ControlReceiver -a local.budsfix.PROVISION \
    --es p12 "$(base64 -w0 $C/key.p12)" --es pass "$(cat $C/p12.pass)"
adb shell am broadcast --user <USER_ID> -n local.budsfix/.ControlReceiver -a local.budsfix.CHECK
```

The first command must answer `data="provisioned"`, and the second `data="scheduled"`. Only the adb
shell or the system can send these, because the receiver requires a system permission.

### Step 6. Check that it runs

```bash
adb shell sh /data/local/tmp/budsfix/budsfix.sh status
```

After a few seconds the first line says `running`, and the log at the bottom shows the helper
starting and a line like this for your earbuds:

```
watching Pixel Buds 2a (XX:XX): listener registered; stored now L=100/true R=100/true C=100/false
```

## Using it

There is nothing to do. Open the **Buds Battery Fix** app to see:

* **Fixing** in green when the fix is running, or **Not running** in red;
* **Fixes this month** and **Last fix**;
* **Last check by this app**, and a **Check now** button that runs the same check as the 15 minute job
  and also has the helper run its self-check again;
* the self-check's result and the time it last ran.

Closing the app's window never affects the fix.

Each fix adds a line like this to the log in `/data/local/tmp/budsfix/fix-<year>-<month>.log`. The
helper writes every line into the file of the current month. Before December 14, a helper that kept
running into a new month kept writing into the file of the month it started in, so the app counted 0
fixes for that month.

```
fixed: Fast Pair stored the buds as unknown with the case at 100%; put back the buds' latest real reading L=97% R=96% (charging false/false), reported 1 s ago
```

After each Bluetooth start, the LE Audio step adds a line like one of these:

```
LE Audio after a Bluetooth start: Pixel Buds 2a (XX:XX): already on LE Audio's auto-connect list; nothing changed
LE Audio after a Bluetooth start: Pixel Buds 2a (XX:XX): already connected over LE Audio; nothing changed
LE Audio after a Bluetooth start: Pixel Buds 2a (XX:XX): re-applied their allowed LE Audio setting (the system log shows they were never put back on LE Audio's auto-connect list), so they are back on LE Audio's auto-connect list
LE Audio after a Bluetooth start: Pixel Buds 2a (XX:XX): re-applied their LE Audio setting; confirmed back on LE Audio's auto-connect list
LE Audio is not in use on this device; nothing to put back on its auto-connect list
```

The pop-up guard and the Classic link fix add lines like these:

```
pop-up guard: knocked (audio is playing, last report 96 s ago): opened LE channel 240, in 246 ms
pop-up guard: Play services got the buds' report 7.3 s after the knock
flanging fix: audio plays over LE Audio while the Pixel Buds app held the Classic link in the background (6 (IMPORTANT_FOREGROUND)); regular stop done; Classic link close requested (code 2147483647), closed after 459 ms; stopped mark set for 612 ms
flanging fix: 20 s later the Classic link is still closed
flanging fix: another app tried a Classic connection to the buds during LE Audio playback; the Pixel Buds app's stopped mark was set ahead for 1450 ms; closed the Classic link the other app had opened (closed after 120 ms)
flanging watch: the Pixel Buds app held its Classic connection for 0.4 s while audio played over LE Audio
Vantage link check: closed the link to an unpaired LE device (..DC:3E), held only by Lenovo Vantage for 607 s (request 2147483647)
```

At every start the log also says `self-check: all checks passed`, or how many items need attention,
and when you press Check now it says `self-check requested by the app: all checks passed`. A warning
that ends adds a `resolved:` line and `asked the app to check now`. After an update it names what
changed, for example
`an update was installed since the last start: Google Play services was ... and is now ...`.

### Commands

Run these with `adb shell sh /data/local/tmp/budsfix/budsfix.sh <command>`:

* `status`: whether it runs, the fixes this month, the last fix, every self-check item that needs
  attention with a summary line, and the end of the log;
* `stop`: stops the fix; it stays stopped, even after restarts, until `start`;
* `start`: starts it again after a stop.

### Switch files

These empty files in `/data/local/tmp/budsfix` switch single parts on or off. Create one with
`adb shell touch /data/local/tmp/budsfix/<name>` and remove it with
`adb shell rm /data/local/tmp/budsfix/<name>`. The helper reads most of them at every check. The three for the
stream guard, the reconnect assist and the media freeze guard take effect when the helper starts again, for
example with `sh budsfix.sh stop` and then `sh budsfix.sh start`.

* `no-popup-guard` switches the pop-up guard off.
* `no-classic-quiet` switches the Classic link fix off.
* `no-classic-premark` switches off only the stopped mark the Classic link fix sets ahead of another
  app's Classic connection try; the rest of the fix keeps working.
* `no-media-freeze-guard` switches the media freeze guard off.
* `no-reconnect-assist` switches the reconnect assist off. While a manual disconnect blocks it, the file
  `reconnect-manual` names the earbuds.
* `no-stream-guard` switches the stream guard off, and with it the reconnect assist, which needs the stream
  guard's log watch to see a manual disconnect. While the guard holds the stream suspended, the file
  `stream-guard-suspended` reads 1, so the supervisor resumes the stream when a helper ends, and a restarted
  helper resumes it first.
* `knock-rfcomm` makes the pop-up guard knock over RFCOMM. Use it on a device whose Play services
  uses the Classic form of the Message Stream, like my Tab P12 with Android 15.
* `keep-wireless-debugging` switches the Wireless debugging keeper on.
* `close-vantage-only-links` lets the Lenovo Vantage check close the links it finds. Without it, the
  check only logs them.
* `no-vantage-link-check` switches the Lenovo Vantage check off.
* `start-check-on` lets the reconnect assist listen for the earbuds once after each Bluetooth start. Only the Googlebook
  version has this part.
* `restart-full-bluetooth` switches the restart of a Bluetooth that runs out of file handles on. Only the Tab P12
  version has this part.
* `keep-buds-pictures` lets the helper keep the setting for the pictures in place. Only the Tab P12 version has this
  part.

## Updating

Build the new version and install it over the old one with `adb install -r --user <USER_ID>
BudsBatteryFix.apk`. The app notices its own update, copies a changed supervisor script to the device
and restarts the helper with the new code. I tested this on my Googlebook.

### Testing it yourself

The helper has thirteen test runs. Each one runs by hand, exits by itself, and leaves the running fix
running. Copy the app to the device first, then run them from `/data/local/tmp/budsfix`:

```bash
adb push BudsBatteryFix.apk /data/local/tmp/budsfix/helper-test.apk
adb shell 'cd /data/local/tmp/budsfix && timeout 40 app_process -cp helper-test.apk / local.budsfix.Helper test-log-reader'
adb shell 'cd /data/local/tmp/budsfix && timeout 30 app_process -cp helper-test.apk / local.budsfix.Helper test-le-state'
adb shell 'cd /data/local/tmp/budsfix && timeout 130 app_process -cp helper-test.apk / local.budsfix.Helper test-rearm-force'
adb shell 'cd /data/local/tmp/budsfix && timeout 15 app_process -cp helper-test.apk / local.budsfix.Helper test-audio'
adb shell 'cd /data/local/tmp/budsfix && timeout 45 app_process -cp helper-test.apk / local.budsfix.Helper test-knock'
adb shell 'cd /data/local/tmp/budsfix && timeout 20 app_process -cp helper-test.apk / local.budsfix.Helper test-mark'
adb shell 'cd /data/local/tmp/budsfix && timeout 40 app_process -cp helper-test.apk / local.budsfix.Helper test-quiet-timing'
adb shell 'cd /data/local/tmp/budsfix && timeout 60 app_process -cp helper-test.apk / local.budsfix.Helper test-classic-lines'
adb shell 'cd /data/local/tmp/budsfix && timeout 30 app_process -cp helper-test.apk / local.budsfix.Helper test-vantage-links'
adb shell 'cd /data/local/tmp/budsfix && timeout 60 app_process -cp helper-test.apk / local.budsfix.Helper test-bt-crash'
adb shell 'cd /data/local/tmp/budsfix && timeout 30 app_process -cp helper-test.apk / local.budsfix.Helper test-popup-limit'
adb shell 'cd /data/local/tmp/budsfix && timeout 30 app_process -cp helper-test.apk / local.budsfix.Helper test-imitate-unknown'
adb shell 'cd /data/local/tmp/budsfix && timeout 40 app_process -cp helper-test.apk / local.budsfix.Helper test-stream-guard 26'
```

* `test-stream-guard` runs only the stream guard for the given number of seconds (45 if none), logging to the
  terminal, with its own mark `test-stream-guard-suspended` and without a saved log position. At the end it
  resumes the stream if it holds it suspended and prints how many answers the link check got. While it runs, the
  running helper's own stream guard and its reconnect assist stand aside, so two guards never act at once and a test
  disconnect is not taken for a drop. Everything else in the running helper, the Classic link fix included, keeps
  working.
* `test-log-reader` checks the log reader's three endings: finished, stopped at the size cap and
  stopped at the deadline.
* `test-le-state` changes nothing. It prints Bluetooth's process and what the log says about the
  earbuds' LE Audio state.
* `test-rearm-force` runs only the LE Audio step, with its own self-check, versions, saved reading and
  LE Audio step files, and nothing else of the helper. It re-applies the earbuds' allowed LE Audio setting
  even when they are already on the list, then confirms the result and exits, at the latest after 120
  seconds. While they are connected, or while a manual disconnect blocks them, it changes nothing and exits
  at once. Run it with the earbuds in the closed case.
* `test-audio` changes nothing. It prints whether music plays, which devices are active for LE Audio
  and Classic audio, and how long ago Play services last got a report from the earbuds.
* `test-knock` knocks once, in the form the switch files choose, and prints whether Play services got
  the earbuds' report within 20 seconds. It writes its self-check results to `test-health.txt`.
* `test-mark` changes nothing. It prints whether the Pixel Buds app carries Android's stopped mark and
  whether the three Android calls the Classic link fix needs are present.
* `test-quiet-timing` changes nothing. It times each check of the Classic link fix and listens to audio
  playback changes for 8 seconds.
* `test-classic-lines` changes nothing. It reads the last 15 minutes of Bluetooth's log and prints the
  Classic events the fix reacts to for the Pixel Buds (other apps' Classic connection tries, the Classic
  link coming up and going down, and RFCOMM connections opening and closing), and how long the Pixel
  Buds app held its Classic connection in that time.
* `test-vantage-links` changes nothing. It lists the connected LE devices and, for each one that is not
  paired, the apps that hold its link.
* `test-bt-crash` changes nothing and writes nothing. It prints the Bluetooth crash times of this start
  of the device and how large a record of the last 10 minutes of system log would be, before and after
  compression, compressing it in memory only.
* `test-popup-limit` changes nothing. It checks every case of the rule that ends the "shown as unknown
  too early" warning and prints which log file this month's lines go to.
* `test-imitate-unknown` writes the exact values Fast Pair writes for "both earbuds unknown" once, so
  you can watch the running helper put back the real levels, raise its warning, knock and clear the
  warning when the earbuds report. Run it only with the earbuds connected and out of the case. If no
  helper puts the levels back within 2 seconds, it writes the earlier values back itself. The test
  counts as one fix in the log.

## Uninstalling

```bash
adb shell sh /data/local/tmp/budsfix/budsfix.sh stop
adb uninstall --user <USER_ID> local.budsfix
```

Then remove the app's key under **Paired devices** on the Wireless debugging screen: open each entry's
details, find the one whose **Device fingerprint** matches the command in step 4, and tap **Forget**.
The folder `/data/local/tmp/budsfix` with the log stays on the device until you remove it yourself
with `adb shell rm -r /data/local/tmp/budsfix`.

## Troubleshooting

* **The app says Not running, or you get the "Buds Battery Fix is not running" notification.** Make
  sure Wireless debugging is on, then tap **Check now**. If the app says it has no adb key, repeat
  step 5. If Wireless debugging cannot be reached, check that **Disable adb authorization timeout** is
  on; otherwise Android drops the app's pairing after 7 days without use, and you need to repeat
  steps 4 and 5.
* **The status says the supervisor is waiting.** Either the helper has just ended and the supervisor waits
  before starting it again (5 seconds, 1 minute after three quick ends in a row, or 10 minutes after six), or
  it cannot find the app's code at that moment, for example during an update, and tries again every 30
  seconds. The last `supervisor:` line in the log says which.
* **The log says "no real bud reading is known yet; left as is".** The helper only uses readings it saw
  arrive itself. Right after it starts, it has none until the earbuds report once.
* **The log says the last real reading is too old.** The reading was more than 10 minutes old and the
  earbuds disconnected in between, so the helper did not put it back.
* **Your earbuds are not watched.** The helper only watches paired devices that Fast Pair marks as true
  wireless headsets with left, right and case levels.
* **The app says Needs attention.** The reason is shown in the app and in the notification, and
  `budsfix.sh status` lists it too. A warning about a single moment, such as Fast Pair showing the
  earbuds as unknown too early or a knock they did not answer, goes away by itself once they report
  again or are put away. A lasting one is most likely a system update that changed something the fix
  relies on. Look in the log for the "an update was installed" line to see which update it
  was. Until it is solved, the parts of the fix that still work keep running.
* **The log says LE Audio is switched off for them.** LE Audio is switched off for the earbuds in
  their Bluetooth settings, so the helper leaves it that way. Switch it on there if you want it.
* **Google's pop-up still showed only the case.** Look for "pop-up guard" lines in the log around that
  time, and in the evidence file of that moment in `evidence/`, which holds the pop-up's text then,
  5 seconds later and 30 seconds later. If the guard was not knocking, check that `no-popup-guard`
  does not exist. If its knocks get no report, the self-check says so.
* **The Pixel Buds app's Classic connection keeps coming back.** That is expected after you open the
  app, after a Bluetooth restart, and after the earbuds connect again. The fix closes it again during
  the next LE Audio playback, at most 6 times in 10 minutes and at least 10 seconds apart.
* **Your phone's link runs over Bluetooth LE instead of Wi-Fi.** Google's cross-device features use
  Bluetooth LE only when the laptop cannot reach the phone over Wi-Fi. Put the phone on the same Wi-Fi
  network as the laptop.
* **The earbuds still did not connect by themselves after a restart.** Look for the "LE Audio after a
  Bluetooth start" line in the log. If it is missing, the helper had not yet seen that Bluetooth start.

## Safety and privacy notes

* The helper uses no network. It holds no wake lock, except for a few minutes on my Tab P12 while it waits for a quiet
  moment to restart Bluetooth. It only writes the four earbud values, left and
  right level and charging, of paired Fast Pair headsets, and only in the one bad combination described
  above.
* Its other actions are these, and nothing else:
  * the LE Audio step: once after each Bluetooth start, and only when the earbuds are missing from LE
    Audio's auto-connect list or the log cannot tell, it sets the Pixel Buds' LE Audio setting to
    "allowed" when it already is "allowed", so the value never changes;
  * the pop-up guard's knock: it opens Play services' Message Stream channel to the earbuds for about
    a quarter of a second and closes it, which makes Play services' own connection to the earbuds
    pause for usually 5 to 10 seconds before Play services restores it;
  * the Classic link fix: during LE Audio playback only, the stopped mark on the Pixel Buds app for
    612 milliseconds in my test and never more than 3 seconds, Android's regular stop of that app,
    and closing the earbuds' idle Classic link, never the LE link; and, when another app is about to
    bring the Classic link back during LE Audio playback, the stopped mark alone for never more than
    6.5 seconds, then closing that idle Classic link;
  * the Wireless debugging keeper, only where its switch file exists;
  * closing Bluetooth LE links to devices that are not paired, only when Lenovo Vantage alone has held
    them for at least a minute, and only where its switch file exists;
  * sending the app its own "check now" command when a warning ends, at most once every 30 seconds;
  * the stream guard: switching the LE Audio stream off and on again with Android's "LeAudioSuspended" audio
    setting around the end of a link, while audio flows one small GATT read from the active LE Audio earbuds
    every 250 milliseconds through a client that only shares the existing link, and a GATT server registered
    with Bluetooth, without any services of its own, only to be told the moment a link ends;
  * the reconnect assist: on the Googlebook only, at most twice in 10 minutes and at least a minute apart, asking
    Android to connect the Pixel Buds when Fast Pair reports them out of the case and they are not connected over
    LE Audio. It never does this while the lid is closed, Bluetooth is off or the log watch is not reading. After a
    manual disconnect it never does this until the buds have been back in the case, have been connected over LE
    Audio again, have gone 10 minutes of awake time without new battery values, or the device has restarted;
  * the media freeze guard: `cmd activity unfreeze --sticky` for the processes of apps with an active media
    session, except isolated sandbox processes;
  * only where `start-check-on` exists: one filtered Bluetooth LE scan of at most 30 seconds after a Bluetooth start,
    which opens no link;
  * only where `restart-full-bluetooth` exists: Android's force-stop of the Bluetooth app at a quiet moment, and
    switching Bluetooth on again if Android does not do it by itself;
  * only where `keep-buds-pictures` exists: setting `storage_native_boot/storage_threshold_percent_high` to 2.
* For the stream guard it reads the system log continuously as it is written, and drains it at once. After a
  restart it first reads the lines it missed, from this start of the device and as far back as Android's log still
  reaches, and uses those only to notice a manual disconnect. All
  other reads of Bluetooth's log and Play services' log are for the steps above, always with a deadline and a
  size cap. It reads Android's media session report every 30 seconds with a 10 second deadline and a 256 KB
  cap, and, while an app has an active media session, the list of running processes, with a 10 second deadline
  and a 512 KB cap. It reads the active notifications only to find the text of Google's battery pop-up. It reads
  the Bluetooth service's report about 15 seconds after each start of the helper and every 10 minutes after that,
  for the crash recorder; for the Lenovo Vantage check it reads it only when Lenovo Vantage is installed and a
  device that is not paired has been connected over LE for at least 2 minutes, at most once every 2 minutes and
  not again for the same links within 10 minutes. Each read has a 10 second deadline and a 4 MB cap.
* Besides its monthly log, it rewrites only its own small state files in `/data/local/tmp/budsfix`:
  `health.txt`, `versions.txt`, `le-audio-rearm.txt`, `last-real.txt`, `stream-channel.txt`,
  `stopped-mark.txt`, `bt-crash-seen.txt`, `check-answered`, `stream-guard-suspended`, `reconnect-manual`,
  `reconnect-tries`, `reconnect-start`, `start-check-deaf`, `knock-rfcomm-port`, `knock-rfcomm-lookup`, `log-watch-last`,
  `bt-handles`, `bt-planned-restarts`, `bt-restart-pending` and `test-stream-guard-suspended` (it resumes a stream that a killed test run left suspended). The app writes `check-request` when you
  press Check now. The evidence records go to `evidence/`, one file per moment, at most one a minute and
  10 a day, and recording stops when the folder reaches 30 MB. The Bluetooth crash records go to
  `bt-crashes/`, compressed, and recording stops when that folder reaches 200 MB. Once a month's log passes
  5 MB, the helper writes only fixes, warnings, ended warnings, its starts and its first self-check line into it
  for the rest of that month, and the start or end of any one warning at most once every 10 minutes. The
  supervisor's own lines and the output of its stream resume runs are still written in full. The test runs described above under Testing it yourself write their results to their own files whose
  names start with `test-`. `test-knock` also updates `stream-channel.txt`, `knock-rfcomm-port` and
  `knock-rfcomm-lookup`, like a real knock.
* It never makes up a value. It only writes back a reading that the earbuds reported shortly before.
* Its Bluetooth calls are watched. A call that has not returned after 20 seconds, a stream guard check that has not
  finished after 15 seconds, an audio switch that has not returned after 10 seconds, or the helper's worker not
  running for 2 minutes ends the helper, so the supervisor can start a clean one. A few short calls on their own
  threads, such as opening the stream guard's GATT server, rely on Android's own time limit. It also ends itself
  when Android's system server restarts, because its connection to Bluetooth is then gone.
* Apart from the Classic link fix's regular stop of the Pixel Buds app and the planned restart of Bluetooth on my Tab
  P12, the supervisor and the helper only ever
  stop their own processes. The supervisor finds itself by its exact command line, and finds the helper by a
  command line that starts with `app_process` and ends with the helper's class name, so test runs are left
  alone.
* Nothing is ever deleted. Each month gets its own log file.
* The app's control receiver accepts commands only from the adb shell or the system, and the app proves
  that its connection reaches Android's adb service before it sends anything.
* Wireless debugging gives a paired computer a lot of control over your device. Only pair computers
  and keys you own.

## Limitations

* The stream guard has not yet been tested against a real radio fade, with the lid closing while audio plays, with
  only one earbud put in its case, or with my Galaxy Buds 4. Putting both earbuds in the case worked twice in real
  use (December 14 and 15). During a call over LE Audio the stream guard leaves the stream alone, so such calls are
  not guarded. When the earbuds end the link without any warning, only its last net is there, and that
  net can be a few milliseconds too late.

* After I disconnect my Pixel Buds from my Googlebook by hand, the reconnect assist only learns that they were back in
  their case if the Googlebook sees them there, or from 10 minutes of awake time without news from them. If the buds
  then lie in their closed case overnight and I open the case before I wake the Googlebook, the block stays, and I
  tap Connect once.

* The newest parts are young. On December 25, 2026, the listener check, the pictures setting's guard and the rule about
  the dark display had passed their tests on my computer and two code reviews, but they had only just been installed. The
  listening after a restart passed its test with the earbuds in the closed case and connected them after one real
  restart. One restart is not many.

* While my earbuds are connected, the Bluetooth page in the settings of both devices currently shows only the left and
  right levels, not the case. This helper does not change that page. I am still working on that.

* **The Fast Pair pop-up is Google Play services' own notification.** It does not read the corrected
  values. The pop-up guard keeps it right by making the earbuds report in time. It relies on Play
  services' 2 minute limit and on the wording of its log line about the earbuds' reports. If an update
  changes either one, the self-check says so.
* While the guard knocks, Play services' own connection to the earbuds pauses for usually 5 to 10
  seconds, so for that time the pop-up and the Pixel Buds settings may not update.
* When the earbuds are connected to two devices that both run the fix, both devices often knock within
  a few seconds of each other, because both see the same reports. That does no harm, but one knock
  would be enough.
* The Classic link fix only acts on the Pixel Buds app, package
  `com.google.android.apps.wearables.maestro.companion`, and only while audio plays over LE Audio. The
  `disconnectAcl` call exists in Android 17; on older Android versions the fix cannot close the link.
* I cannot prove with a single test that the Classic link causes the flanging, because the flanging
  comes and goes. The flanging watch now measures every moment the Pixel Buds app held its Classic
  connection during LE Audio playback, so whether it is gone is shown by numbers, not only by ear.
* The Lenovo Vantage check relies on the package name `com.lenovo.vantage` and on the wording of the
  Bluetooth service's report about who holds each LE link. If an update changes that wording, the check
  finds nothing and closes nothing.
* I have not proven what made the Bluetooth chip crash on November 25. Removing unused links lowers
  the load on the radio. Intel's newer firmware for this chip reaches the Googlebook only with
  GooglebookOS updates, and I have not found a setting that prevents that crash.
* I have not found a safe way to stop Fast Pair from showing the earbuds as unknown in the moment right
  after Play services reconnects its stream. The helper corrects the stored values and knocks at once
  (unless a knock is already running or waiting), and the warning ends when the earbuds report again.
* The helper puts back the latest real reading, which was a median of about 2 minutes old at the bad
  moments in my 11 days of data, because that is when the earbuds last reported. It never puts back a
  reading that is more than 10 minutes old, unless the earbuds stayed connected the whole time.
* It only fixes the one bad combination. Other "unknown" values, such as the case being out of reach,
  are left as Fast Pair stored them.
* Lenovo's own battery widget on the Tab P12 shows earbuds as one combined level from a different
  source, so this fix does not change it.
* I have tested it only with Pixel Buds 2a, on GooglebookOS (Android 17) and Android 15.
* The LE Audio step only handles earbuds whose name or model contains "Pixel Buds".
* At the time of publishing, the restart that loses the race has not happened again with the fix
  installed. I tested that state by hand, and the real restart I did with the fix installed went the
  normal way.
* When the step does re-apply the setting while the earbuds are in the case, LE Audio's connection
  request waits up to 30 seconds before it times out, so for that time the Bluetooth settings may show
  the earbuds as connecting. When they are already on the list, which is the normal case, nothing
  happens at all.
* The log check depends on the wording of Bluetooth's own log lines. If an update changes it, the
  check cannot tell, so the step re-applies the setting anyway and says that it could not confirm the
  result.

## Files

* `app/` is the Buds Battery Fix app:
  * `src/kotlin/local/budsfix/Helper.kt` is the helper that watches and corrects the stored values,
    keeps Google's pop-up right, keeps the Classic link quiet during LE Audio, closes links only Lenovo
    Vantage holds, does the LE Audio step, keeps Wireless debugging on where asked, records evidence and
    Bluetooth crashes, runs the self-check, and starts the stream guard, the reconnect assist and the media
    freeze guard;
  * `StreamGuard.kt` is the stream guard, which pauses the LE Audio stream before a link ends so that Android's
    Bluetooth does not deadlock;
  * `ReconnectAssist.kt` is the reconnect assist, which connects my Pixel Buds to my Googlebook when they come out
    of the case and are not connected, and keeps a manual disconnect in place;
  * `MediaFreezeGuard.kt` is the media freeze guard, which keeps apps with an active media session from being
    frozen in the background;
  * `Fixer.kt` installs the supervisor script and keeps the fix running;
  * `Adb.kt` and `AdbClient.kt` are the app's own connection to the device's Wireless debugging;
  * `EnsureJob.kt` and `Receivers.kt` are the checks at every restart and every 15 minutes, and the
    control receiver;
  * `Status.kt` remembers the last check and shows the "not running" notification;
  * `MainActivity.kt` is the app window;
  * `build.sh` builds and signs the APK.
* `tab-p12/` holds the files in which the version on my Tab P12 differs:
  * `Helper.kt` and `ReconnectAssist.kt` replace the files of the same name;
  * `HandleGuard.kt` restarts Bluetooth at a quiet moment before it runs out of file handles;
  * `ListenerHealth.kt` decides whether a battery change was missed;
  * `PicturesGuard.kt` keeps the setting for the pictures of the earbuds in place.
* `device/budsfix.sh` is the supervisor that runs on the device. The app bundles it and installs it.

## Related projects

* [Battery Widget](https://github.com/iamflying29-sketch/googlebook-battery-widget) makes Google's
  Batteries widget on the Googlebook show connected Bluetooth earbuds at all.
* [Googlebook Projects](https://github.com/iamflying29-sketch/googlebook-projects) lists all of my
  Googlebook projects and has the Getting Started guide.

## Disclaimer and license

This is an independent, unofficial project. It is not affiliated with, endorsed by, or sponsored by
Google or Lenovo. All product names belong to their owners. Released under the MIT License.
Copyright (c) 2026 Thomas Liviakis.
