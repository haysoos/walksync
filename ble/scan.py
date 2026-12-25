#!/usr/bin/env python3
"""Phase 1, step 1: find the WalkingPad and list its Bluetooth services and characteristics.

READ-ONLY: this script scans, connects, and reads characteristics that allow reading. It never
writes anything and never subscribes to notifications.

  .venv/bin/python ble/scan.py            # scan 10 s, list candidates, inspect the best match
  .venv/bin/python ble/scan.py --all      # also list every nearby BLE device seen
"""
import argparse, asyncio, json, re, sys
from pathlib import Path

from bleak import BleakClient, BleakScanner

FTMS = "00001826-0000-1000-8000-00805f9b34fb"
NAME_HINT = re.compile(r"walking|kingsmith|^ks[-_ ](?!remote)|walkingpad", re.I)  # KS-REMOTE-* is the handheld remote
DEVICE_INFO = {  # Device Information service (0x180A) characteristics worth reading
    "00002a24-0000-1000-8000-00805f9b34fb": "model_number",
    "00002a29-0000-1000-8000-00805f9b34fb": "manufacturer",
    "00002a26-0000-1000-8000-00805f9b34fb": "firmware",
    "00002a27-0000-1000-8000-00805f9b34fb": "hardware",
    "00002a28-0000-1000-8000-00805f9b34fb": "software",
    "00002a25-0000-1000-8000-00805f9b34fb": "serial_number",  # identifier: masked in output
    "00002a23-0000-1000-8000-00805f9b34fb": "system_id",  # derived from the device address: masked
}
OUT = Path(__file__).resolve().parent.parent / "fixtures"


def protocol_guess(uuids):
    u = {x.lower() for x in uuids}
    found = []
    if FTMS in u:
        found.append("FTMS (0x1826)")
    if any(x.startswith(("00011234", "00021234")) for x in u):
        found.append("newer encrypted KingSmith protocol (00011234/00021234)")
    if any(x.startswith("0000fe00") for x in u):
        found.append("WiLink-style KingSmith service (0xFE00)")
    return found


def score(dev, adv):
    s = 0
    if dev.name and NAME_HINT.search(dev.name):
        s += 2
    if protocol_guess(adv.service_uuids):
        s += 3
    return s


async def main(show_all):
    print("Scanning for 10 seconds... (close KS Fit first; keep the treadmill switched on)")
    found = await BleakScanner.discover(timeout=10.0, return_adv=True)
    rows = sorted(found.values(), key=lambda da: (-score(*da), -(da[1].rssi or -999)))
    cands = [(d, a) for d, a in rows if score(d, a) > 0]
    shown = rows if show_all else cands
    print(f"\n{len(found)} BLE devices seen, {len(cands)} look like a treadmill\n")
    for d, a in shown:
        print(f"  {d.name or a.local_name or '(no name)':<24} rssi {a.rssi:>4}  services {a.service_uuids}"
              f"  mfr ids {list(a.manufacturer_data)}  {'<- candidate' if score(d, a) else ''}")
    if not cands:
        print("\nNo treadmill found. Is it on, near the Mac, and is KS Fit closed? Try --all to see everything.")
        return
    dev, adv = cands[0]
    print(f"\nConnecting to {dev.name!r} (read-only)...")
    report = {"name": dev.name, "advertised_services": adv.service_uuids,
              "manufacturer_ids": list(adv.manufacturer_data), "protocol_guess": protocol_guess(adv.service_uuids),
              "services": []}
    async with BleakClient(dev, timeout=20) as client:
        for svc in client.services:
            s = {"uuid": svc.uuid, "description": svc.description, "characteristics": []}
            for ch in svc.characteristics:
                c = {"uuid": ch.uuid, "description": ch.description, "properties": ch.properties}
                if "read" in ch.properties:
                    try:
                        raw = await client.read_gatt_char(ch)
                        key = DEVICE_INFO.get(ch.uuid)
                        if key in ("serial_number", "system_id"):
                            c["value"] = "<masked>"
                        else:
                            c["value_hex"] = raw.hex()
                            txt = raw.decode("utf-8", "replace").strip("\x00")
                            if txt.isprintable() and txt:
                                c["value_text"] = txt
                        if key and key not in ("serial_number", "system_id"):
                            report[key] = c.get("value_text", raw.hex())
                    except Exception as e:
                        c["read_error"] = str(e)
                s["characteristics"].append(c)
            report["services"].append(s)
    report["protocol_guess"] = protocol_guess(adv.service_uuids + [s["uuid"] for s in report["services"]])
    for s in report["services"]:
        print(f"\nService {s['uuid']}  {s['description']}")
        for c in s["characteristics"]:
            val = c.get("value_text") or c.get("value_hex") or c.get("value") or c.get("read_error") or ""
            print(f"   char {c['uuid']}  {','.join(c['properties']):<34} {c['description']}  {val}")
    print("\nModel number:", report.get("model_number", "(not reported)"),
          "| manufacturer:", report.get("manufacturer", "?"), "| firmware:", report.get("firmware", "?"))
    print("Protocol guess:", "; ".join(report["protocol_guess"]) or "unknown")
    OUT.mkdir(exist_ok=True)
    (OUT / "gatt_profile.json").write_text(json.dumps(report, indent=2))
    print(f"\nSaved {OUT / 'gatt_profile.json'} (no addresses; serial number masked)")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--all", action="store_true")
    asyncio.run(main(p.parse_args().all))
