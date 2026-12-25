#!/usr/bin/env python3
"""Belt-control bench test (SAFETY_PLAN.md, step 1). Run only with someone standing BESIDE the treadmill, remote in
hand, nobody on the belt. Every step is announced out loud with macOS `say`.

Sends only the four approved FTMS Control Point commands (request control, start, pause/stop, set speed up to
3.2 km/h = 2.0 mph). Everything else is blocked. Always tries to stop the belt on exit, error or Ctrl-C.

Sequence (~2.5 min):
  request control -> start -> 10 s at minimum speed -> 2.4 km/h -> 3.2 km/h -> STOP while moving (is it accepted?)
  -> pause/stop if needed -> start again -> 2.4 km/h -> DROP BLUETOOTH for 15 s (does the belt keep running?)
  -> reconnect -> stop.

  .venv/bin/python ble/bench_control.py
"""
import asyncio, json, signal, subprocess, sys, time
from datetime import datetime
from pathlib import Path

from bleak import BleakClient, BleakScanner

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ftms import parse_treadmill_data  # noqa: E402

FTMS = "00001826-0000-1000-8000-00805f9b34fb"
TD = "00002acd-0000-1000-8000-00805f9b34fb"
CP = "00002ad9-0000-1000-8000-00805f9b34fb"
STATUS = "00002ada-0000-1000-8000-00805f9b34fb"
TRAINING = "00002ad3-0000-1000-8000-00805f9b34fb"
NOTIFY = {TD: "treadmill_data", CP: "control_point", STATUS: "machine_status", TRAINING: "training_status"}
MAX_KMH = 3.2  # bench limit (2.0 mph)

REQUEST_CONTROL = bytes([0x00])
START = bytes([0x07])
STOP = bytes([0x08, 0x01])
PAUSE = bytes([0x08, 0x02])


def speed_cmd(kmh: float) -> bytes:
    v = round(kmh * 100)
    return bytes([0x02, v & 0xFF, v >> 8])


def allowed(data: bytes) -> bool:
    if data in (REQUEST_CONTROL, START, STOP, PAUSE):
        return True
    if len(data) == 3 and data[0] == 0x02:
        kmh = (data[1] | data[2] << 8) / 100
        return 1.6 <= kmh <= MAX_KMH
    return False


def say(text: str):
    print(f"\n>>> {text}", flush=True)
    subprocess.Popen(["say", "-r", "190", text])


class Bench:
    def __init__(self, dev, log):
        self.dev, self.log, self.t0 = dev, log, time.monotonic()
        self.client = None
        self.speed = None

    def t(self):
        return round(time.monotonic() - self.t0, 2)

    def record(self, kind, **kw):
        self.log.write(json.dumps({"t": self.t(), "kind": kind, **kw}) + "\n")
        self.log.flush()

    def on(self, name):
        def cb(_c, data: bytearray):
            b = bytes(data)
            self.record("rx", ch=name, hex=b.hex())
            if name == "treadmill_data":
                p = parse_treadmill_data(b)
                if p and p.speed_kmh is not None:
                    if p.speed_kmh != self.speed:
                        print(f"{self.t():7.1f}s  belt {p.speed_kmh:.1f} km/h  steps {p.steps}", flush=True)
                    self.speed = p.speed_kmh
            else:
                print(f"{self.t():7.1f}s  [{name}] {b.hex()}", flush=True)
        return cb

    async def connect(self):
        self.client = BleakClient(self.dev, timeout=20)
        await self.client.connect()
        for uuid, name in NOTIFY.items():
            await self.client.start_notify(uuid, self.on(name))
        self.record("connected")

    async def send(self, data: bytes, label: str):
        if not allowed(data):
            raise PermissionError(f"blocked command {data.hex()}")
        print(f"{self.t():7.1f}s  SEND {label}: {data.hex()}", flush=True)
        self.record("tx", label=label, hex=data.hex())
        try:
            await self.client.write_gatt_char(CP, data, response=True)
        except Exception as e:
            print(f"{self.t():7.1f}s  write error: {e}", flush=True)
            self.record("tx_error", label=label, error=str(e))

    async def wait_speed(self, pred, timeout):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            if self.speed is not None and pred(self.speed):
                return True
            await asyncio.sleep(0.2)
        return False

    async def stop_belt(self):
        """Stop as the app will: STOP; if still moving, PAUSE, wait for 0, STOP. Retries."""
        for attempt in range(3):
            await self.send(STOP, "stop")
            if await self.wait_speed(lambda s: s == 0, 6):
                return True
            await self.send(PAUSE, "pause")
            await self.wait_speed(lambda s: s == 0, 15)
            await self.send(STOP, "stop after pause")
            if await self.wait_speed(lambda s: s == 0, 4):
                return True
        return False


async def main():
    dev = await BleakScanner.find_device_by_filter(lambda d, a: FTMS in [u.lower() for u in a.service_uuids], timeout=15)
    if not dev:
        sys.exit("Treadmill not found. Is it on, and are KS Fit and Walk Sync tracking stopped?")
    out = Path(__file__).resolve().parent.parent / "fixtures" / f"bench-control-{datetime.now():%Y%m%d-%H%M%S}.jsonl"
    with open(out, "w") as log:
        b = Bench(dev, log)
        try:
            await b.connect()
            say("Connected. Stand beside the treadmill, not on it, with the remote in your hand. Starting in 5 seconds.")
            await asyncio.sleep(6)
            say("Requesting control.")
            await b.send(REQUEST_CONTROL, "request control")
            await asyncio.sleep(3)
            say("Starting the belt.")
            await b.send(START, "start")
            moving = await b.wait_speed(lambda s: s > 0, 15)
            b.record("note", text=f"belt moving after start: {moving}")
            if not moving:
                say("The belt did not start. Ending the test.")
                return
            await asyncio.sleep(10)
            say("Speed 1.5 miles per hour.")
            await b.send(speed_cmd(2.4), "speed 2.4")
            await b.wait_speed(lambda s: abs(s - 2.4) < 0.05, 10)
            await asyncio.sleep(5)
            say("Speed 2 miles per hour.")
            await b.send(speed_cmd(3.2), "speed 3.2")
            await b.wait_speed(lambda s: abs(s - 3.2) < 0.05, 10)
            await asyncio.sleep(5)
            say("Stopping while moving.")
            await b.send(STOP, "stop while moving")
            stopped = await b.wait_speed(lambda s: s == 0, 8)
            b.record("note", text=f"plain stop while moving worked: {stopped}")
            if not stopped:
                say("Plain stop did not work. Pausing, then stopping.")
                await b.stop_belt()
            await asyncio.sleep(5)

            say("Next, the disconnect test. Starting the belt again.")
            await b.send(START, "start 2")
            if not await b.wait_speed(lambda s: s > 0, 15):
                say("The belt did not start again. Ending the test.")
                return
            await asyncio.sleep(4)
            await b.send(speed_cmd(2.4), "speed 2.4 (2)")
            await asyncio.sleep(6)
            say("Dropping Bluetooth now. Watch the belt. Use the remote if you want it stopped. I reconnect in 15 seconds.")
            await b.client.disconnect()
            b.record("note", text="bluetooth dropped by bench")
            b.speed = None
            await asyncio.sleep(15)
            say("Reconnecting.")
            await b.connect()
            await b.wait_speed(lambda s: True, 8)
            b.record("note", text=f"speed seen after reconnect: {b.speed}")
            say(f"After reconnecting the belt reports {b.speed if b.speed is not None else 'unknown'} kilometers per hour. Stopping.")
            await b.stop_belt()
            say("Test complete. Tell Claude what you saw during the disconnect.")
        except asyncio.CancelledError:  # Ctrl-C (see the signal handler below): fall through to stop the belt
            say("Aborted.")
        finally:
            try:
                if b.client and b.client.is_connected and (b.speed or 0) > 0:
                    say("Stopping the belt.")
                    await b.stop_belt()
            finally:
                if b.client:
                    await b.client.disconnect()
    print(f"\nSaved {out}")


async def guarded():
    task = asyncio.current_task()
    asyncio.get_running_loop().add_signal_handler(signal.SIGINT, task.cancel)
    asyncio.get_running_loop().add_signal_handler(signal.SIGTERM, task.cancel)
    await main()


if __name__ == "__main__":
    asyncio.run(guarded())
