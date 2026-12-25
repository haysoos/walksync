#!/usr/bin/env python3
"""Phase 1, step 4: log live speed, distance, time and steps from the WalkingPad, and save raw packets.

READ-ONLY. The only thing sent to the treadmill is the standard "enable notifications" request (a write to each
characteristic's CCCD descriptor, done by the Bluetooth stack inside start_notify) for the characteristics in
NOTIFY_ALLOWED. Writing to any characteristic (which is how belt commands are sent) is blocked in ReadOnlyClient.

  .venv/bin/python ble/log.py --minutes 10      # start/stop the belt with its own remote; Ctrl-C to stop early
"""
import argparse, asyncio, json, sys, time
from datetime import datetime
from pathlib import Path

from bleak import BleakClient, BleakScanner

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ftms import parse_treadmill_data  # noqa: E402

FTMS_SERVICE = "00001826-0000-1000-8000-00805f9b34fb"
TREADMILL_DATA = "00002acd-0000-1000-8000-00805f9b34fb"
NOTIFY_ALLOWED = {
    TREADMILL_DATA: "treadmill_data",                                   # speed, distance, time, steps
    "00002ad3-0000-1000-8000-00805f9b34fb": "training_status",          # idle / walking etc.
    "00002ada-0000-1000-8000-00805f9b34fb": "machine_status",           # started / stopped / paused events
    "24e2521c-f63b-48ed-85be-c5330b00fdf7": "ks_supplement_notify",     # KingSmith vendor channel (passive capture)
    "5833ff03-9b8b-5191-6142-22a4536ef123": "ks_5833_notify",           # unknown vendor channel (passive capture)
}
OUT = Path(__file__).resolve().parent.parent / "fixtures"


class ReadOnlyClient(BleakClient):
    """BleakClient that refuses every characteristic/descriptor write and any notify outside the allow-list."""

    async def write_gatt_char(self, *a, **k):
        raise PermissionError("Blocked: this tool is read-only and never writes to the treadmill")

    async def write_gatt_descriptor(self, *a, **k):
        raise PermissionError("Blocked: descriptor writes are not allowed (notifications go through start_notify)")

    async def start_notify(self, char, callback, **k):
        uuid = (char if isinstance(char, str) else char.uuid).lower()
        if uuid not in NOTIFY_ALLOWED:
            raise PermissionError(f"Blocked: {uuid} is not in the notification allow-list")
        return await super().start_notify(char, callback, **k)


async def find():
    print("Scanning for the treadmill (FTMS service)...")
    dev = await BleakScanner.find_device_by_filter(
        # Only the treadmill advertises FTMS; its remote (KS-REMOTE-*) also starts with "KS-", so never match by name.
        lambda d, a: FTMS_SERVICE in [u.lower() for u in a.service_uuids],
        timeout=15)
    if not dev:
        sys.exit("Treadmill not found. Is it on, and is KS Fit closed on every phone?")
    return dev


async def main(minutes):
    dev = await find()
    OUT.mkdir(exist_ok=True)
    path = OUT / f"session-{datetime.now():%Y%m%d-%H%M%S}.jsonl"
    t0 = time.monotonic()
    last = {}
    counts = {}
    with open(path, "w") as f:
        def handler(name):
            def cb(_char, data: bytearray):
                t = round(time.monotonic() - t0, 3)
                f.write(json.dumps({"t": t, "ch": name, "hex": bytes(data).hex()}) + "\n")
                counts[name] = counts.get(name, 0) + 1
                if name == "treadmill_data":
                    p = parse_treadmill_data(bytes(data))
                    if p is None:
                        return
                    key = (p.speed_kmh, p.distance_m, p.elapsed_s, p.steps)
                    if key != last.get("key"):
                        last["key"] = key
                        print(f"{t:8.1f}s  speed {p.speed_kmh if p.speed_kmh is not None else '-':>5} km/h  "
                              f"dist {p.distance_m if p.distance_m is not None else '-':>5} m  "
                              f"time {p.elapsed_s if p.elapsed_s is not None else '-':>5} s  "
                              f"steps {p.steps if p.steps is not None else '-':>5}  flags 0x{p.flags:04x}"
                              f"{'  TRUNCATED' if p.truncated else ''}", flush=True)
                else:
                    print(f"{t:8.1f}s  [{name}] {bytes(data).hex()}", flush=True)
            return cb

        async with ReadOnlyClient(dev, timeout=20) as client:
            print(f"Connected to {dev.name}. Logging for up to {minutes} min to {path.name}. "
                  "Start the belt with its remote and walk.\n")
            for uuid, name in NOTIFY_ALLOWED.items():
                if client.services.get_characteristic(uuid):
                    await client.start_notify(uuid, handler(name))
            end = t0 + minutes * 60
            warned = False
            while time.monotonic() < end and client.is_connected:
                await asyncio.sleep(1)
                if not warned and time.monotonic() - t0 > 5 and not counts.get("treadmill_data"):
                    print("(no Treadmill Data yet; some KingSmith firmware ignores the first subscribe)")
                    warned = True
            if not client.is_connected:
                print("Disconnected by the treadmill.")
    print(f"\nPackets per channel: {counts}\nSaved raw packets to {path}")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--minutes", type=float, default=10)
    try:
        asyncio.run(main(p.parse_args().minutes))
    except KeyboardInterrupt:
        print("\nStopped.")
