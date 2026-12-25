# Walk Sync

A private Android app that reads a KingSmith WalkingPad treadmill over Bluetooth Low Energy and saves each walk to
Health Connect, so apps like Built With Science+ and Google Health can use the steps.

    Treadmill --BLE--> Walk Sync --> Health Connect --> other apps

- **Read-only by default.** Out of the box it never starts, stops or changes the belt: the only thing it sends is the
  standard Bluetooth "send me notifications" request for its live data.
- **Optional belt control** (Settings › Belt control, after a safety screen): a Belt tab with giant + / − buttons
  (0.1 mph per tap, 0.5 mph steps while held), hold-to-start and one-tap Stop, also in the notification. Only five
  FTMS commands and two KingSmith setup frames can be sent; everything else is blocked in code and by tests. See
  [SAFETY_PLAN.md](SAFETY_PLAN.md). **The belt keeps running if the phone loses Bluetooth**: keep the remote within
  reach; the app sounds an alarm if the connection drops while the belt runs.
- **No cloud.** No internet permission, accounts, analytics, ads or trackers. Walks stay on the phone and in Health
  Connect.
- **Write-only Health Connect access.** It writes steps, distance and a walking session; it never reads health data.
  No calories.
- **Steps come from the treadmill's own foot sensor**, not an estimate.

## Supported treadmills

Tested with a WalkingPad Z3 (`KS-Z3C`, advertises as `KS-EW-ZC3`, firmware V74.02.26), which uses the standard FTMS
Fitness Machine Service with KingSmith's step-count extension. Other KingSmith FTMS models probably work. Older
WiLink models and the newer encrypted protocol are not supported.

## Install on your phone

You need Android 9 or later. On Android 13 and lower, install Health Connect from the Play Store first.

1. Copy `WalkSync-<version>.apk` to the phone, or install it from a computer (below).
2. Open it and allow installing from that source when Android asks.
3. In Walk Sync: allow Bluetooth and notifications, pick your treadmill, allow Health Connect.
4. Settings › Background recording: set battery use to **Unrestricted** so it keeps recording with the screen locked.
5. Close KS Fit: the treadmill accepts only one Bluetooth connection at a time.

**From a computer with USB debugging:** on the phone, Settings › About phone › tap *Build number* seven times, then
Settings › System › Developer options › *USB debugging* on. Connect the cable, accept the prompt, then run
`adb install -r WalkSync-<version>.apk`.

## Avoid double counting

Your phone or watch may count steps during the same walk. In Health Connect › Data and access › Steps › Data sources
and priority, move Walk Sync to the top (and the same for Distance). Health Connect then uses Walk Sync's numbers for
that time.

## How it records

- A walk starts when the belt moves and ends after it has been stopped for 2 minutes (adjustable).
- The treadmill's counters are cumulative; the app stores a baseline so repeated packets, reconnects, connecting
  mid-walk and restarts never count a step twice. A counter reset (new treadmill session) ends the walk.
- Progress is saved on the phone every second. A crash or force-close keeps everything up to that moment.
- Each walk is written to Health Connect with stable record IDs, so a retry updates instead of duplicating.

## Known limits

- Distance from the treadmill moves in 10 m steps.
- The start time of a walk joined mid-way is back-dated by the treadmill's elapsed time, which excludes pauses.
- If the phone loses the connection and the treadmill is reset before it reconnects, the steps after the drop are
  lost (the treadmill keeps no history the app can read).
- If the belt was already running before tracking started and had paused, steps from before the pause may be
  skipped rather than risk double counting.
- Android may still stop background apps on some phones; keep battery use Unrestricted.

## Build it yourself

Needs JDK 17+ and the Android SDK (platform 37).

```
cd android
./gradlew testDebugUnitTest     # unit tests, using packets recorded from a real treadmill
./gradlew assembleDebug         # debug APK: app/build/outputs/apk/debug/
./gradlew assembleRelease       # release APK, signed with your key (below) or the debug key
```

Release signing: create a key with `keytool -genkeypair -keystore release.jks -alias walksync -keyalg RSA -keysize 4096 -validity 36500`
and add `android/keystore.properties` (never commit it):

```
STORE_FILE=/path/to/release.jks
STORE_PASSWORD=...
KEY_ALIAS=walksync
KEY_PASSWORD=...
```

**Back up the key and its password.** Android installs updates only over an APK signed with the same key.

## Bluetooth research tools

`ble/` has the Python scripts used to work out the protocol (Mac, Linux or Windows with Bluetooth):

```
python3 -m venv .venv && .venv/bin/pip install bleak
.venv/bin/python ble/scan.py        # list the treadmill's services (read-only)
.venv/bin/python ble/log.py         # log live data and save raw packets (read-only)
.venv/bin/python ble/bench_control.py   # belt-control bench test: stand beside the belt, remote in hand
python3 -I ble/btsnoop_att.py btsnoop_hci.log   # decode GATT traffic from an Android Bluetooth HCI log
```

Findings are in `PHASE1.md`; recorded packets are in `fixtures/`.

## Credits

Protocol details from [mcdax/walkingpad-controller](https://github.com/mcdax/walkingpad-controller) (MIT), including
the KingSmith unlock frame, confirmed against a capture of the official app.

## License

MIT, see [LICENSE](LICENSE). Not affiliated with KingSmith or WalkingPad.
