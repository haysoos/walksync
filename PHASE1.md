# Phase 1 results (2026-12-24)

**Treadmill:** KingSmith WalkingPad, advertises `KS-EW-ZC3`, model number `KS-Z3C`, firmware V74.02.26.
Its handheld remote also advertises over BLE as `KS-REMOTE-*`: match the treadmill by the FTMS service, never by name.

**Protocol:** standard FTMS (service 0x1826). Fitness Machine Feature 0x00001244 = total distance, step count,
expended energy, elapsed time. Speed range 1.6-6.4 km/h, 0.1 step. Also present: KingSmith "supplement" service
`24e2521c-…` and an unknown `5833ff01-…` service; neither sent anything while subscribed.

**Treadmill Data (0x2ACD):** flags `0x2484` in every packet: speed (0.01 km/h), total distance (uint24, metres,
moves in 10 m steps), expended energy (5 bytes), elapsed time (uint16 s), KingSmith steps (bit 0x2000: uint16 LE + 1
pad byte). About 1 packet/s, idle and walking. Training Status and Fitness Machine Status sent no notifications.

**Walk test** (connected 35 s into the walk, stopped with the remote):

| | Display | BLE |
|---|---|---|
| Time | 4:38 | 278 s |
| Steps | 488 | 488 |
| Distance | 0.19 mi | 300 m (0.186 mi) |
| Calories | 21 kcal | 21 |

Counters are cumulative from the start of the walk (connecting mid-walk gives the running totals) and keep their
values after the belt stops while connected. Elapsed time stops at the stop; speed decays to 0 over ~12 s.

**Only writes sent:** CCCD "enable notifications" for Treadmill Data, Training Status, Fitness Machine Status and
the two vendor notify characteristics. Characteristic and descriptor writes are blocked in `ble/log.py`.

Fixtures: `fixtures/gatt_profile.json` (serial, system ID masked), `fixtures/idle-z3c.jsonl`,
`fixtures/walk-z3c-mid-connect-488-steps.jsonl` (no device addresses).

**Open questions for Phase 2:** when the counters reset to 0 (next start, or after an idle timeout); behaviour
on disconnect mid-walk; whether a pause keeps the totals.
