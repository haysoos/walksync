# Belt control: safety plan (approved 2026-12-24)

Approved by the owner on 2026-12-24 with the decisions under "Decisions" below.

## The main risk

A treadmill controlled from a phone can keep running when the phone stops talking to it: Bluetooth drops, the app
crashes or is killed, the phone's battery dies, or the phone falls off the treadmill. Over FTMS the app sends
commands; nothing tells the treadmill to stop when the app disappears. So:

**The app is never the only way to stop the belt.** The WalkingPad remote and the treadmill's own controls keep
working exactly as now, and the app never changes any treadmill setting that could affect them.

## Rules

1. **Off by default.** Control is a switch in Settings, turned on once after a safety screen you have to read and
   confirm. Turning it off makes the app read-only again (the current code path).
2. **Keep the remote within reach** whenever the belt is running, even when the app is controlling it. The safety
   screen says so, and the control screen shows a one-line reminder.
3. **Only these four commands**, all standard FTMS Control Point opcodes. Everything else stays blocked in code, as
   now:

   | Bytes | Command | When |
   |---|---|---|
   | `00` | Request control | Once after connecting, before any other command |
   | `07` | Start or resume | Start button (press and hold) |
   | `08 02`, then `08 01` | Pause, then stop | Stop button |
   | `02 xx xx` | Set target speed (0.01 km/h) | Speed buttons, only while the belt is moving |

   Plus exactly two frames on the KingSmith supplement channel (`24e2521c-…0d00fdf7`), which the KS-Z3C needs
   before it accepts any of the above (it answers Start with "control not permitted" otherwise). Both were copied
   from a KS Fit capture (`fixtures/ksfit-control-z3c.jsonl`); neither changes a setting or moves the belt:

   | Bytes | Command | When |
   |---|---|---|
   | `71 00 05 [r] [u32le(key + r)] [chk]` | Unlock; `key` = last four characters of the BLE name | Once after connecting |
   | `75 01 01 01 78` | Switch from standby to manual mode | Right after unlock |

   Request control (`00`) is sent before every command, as KS Fit does. Only these exact byte patterns pass; any
   other supplement frame (clock, properties, settings) stays blocked. Added with the owner's approval 2026-12-24.

   No settings writes (auto-stop, child lock, max speed, units, sound), no other vendor frames, no incline.
4. **Stop always works and is never disabled.** One tap, no confirmation. It sends pause, waits for 0 km/h (some
   KingSmith models reject stop while the belt moves), then stop, and retries if the treadmill's data shows the
   belt still moving. A **Stop belt** button is also in the notification.
5. **Start needs a deliberate action:** press and hold Start for 1 second (no pocket taps). The belt starts at the
   treadmill's minimum speed. Speed buttons stay disabled until the treadmill reports the belt moving (sending a
   speed too soon after start is known to drop the connection on these models).
6. **Speed limits:** never outside the range the treadmill reports (yours: 1.6 to 6.4 km/h, 1.0 to 4.0 mph), plus a
   maximum you can set lower in the app (default: the treadmill's maximum). The control screen works in mph: taps
   change speed by 0.1 mph, holding repeats 0.5 mph steps, at most one step every 0.6 s. Requests are rounded to the
   treadmill's 0.1 km/h steps. At most one speed command in flight; newer taps replace pending ones instead of queueing up.
7. **No commands while disconnected, and none queued for later.** After a reconnect the app never resends a speed or
   restarts the belt on its own.
8. **Show what the treadmill reports, not what was asked.** The big number is the belt's actual speed from its own
   data, with the requested speed small underneath. If the belt hasn't matched a request within 3 s, the screen says
   so.
9. **Connection lost while the belt was running:** full-screen red warning, vibration and an alarm sound: "Connection
   lost. Use the remote to stop the belt." The app keeps trying to reconnect to show the state, but does not send
   commands until you press something.
10. **Screen stays on** on the control screen while the belt runs, so Stop is always one tap away.
11. **Recording and Health Connect stay exactly as they are**; control does not change how walks are counted.

## How it gets built and tested

1. **Bench test first, from the Mac (like Phase 1):** a Python script sends the four commands while you stand
   *beside* the treadmill with the remote in hand, not on it. We record exactly how your KS-EW answers:
   - Does Request control succeed or need a vendor handshake?
   - Does stop work while moving, or only after pause?
   - What do Fitness Machine Status and the Control Point send back?
   - **What does the belt do when Bluetooth drops while it is running?** (Expect: it keeps going.)
   - Does it stop by itself when nobody is on it (auto-stop)? We check this, we don't assume it.
2. Only after that: the app's control screen, built on what the bench test showed.
3. Automated tests: command bytes and speed encoding, clamping to the limits, the opcode allow-list (fuzzed),
   rate limiting, nothing sent while disconnected, stop always allowed, and a source check that only the control
   module writes to the Control Point.
4. Real checks with you, standing beside the belt first, then walking:
   - [ ] Start, speed up and down by tap and by hold, stop, all from the app
   - [ ] The remote still starts, stops and changes speed while the app is connected
   - [ ] Bluetooth off mid-walk: the warning appears, and the remote stops the belt
   - [ ] Force-closing the app mid-walk: the remote stops the belt
   - [ ] Stop in the notification works with the screen locked

## Decisions

- Units: mph throughout the control screen.
- Maximum speed: the treadmill's own maximum (4.0 mph on the KS-Z3C); the owner's suggested 5 mph is above what it can do.
- Holding + or -: repeats 0.5 mph steps while held, one step every 0.6 s.
