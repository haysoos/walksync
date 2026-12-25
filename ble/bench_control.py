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
SUP_NOTIFY = "24e2521c-f63b-48ed-85be-c5330b00fdf7"
SUP_WRITE = "24e2521c-f63b-48ed-85be-c5330d00fdf7"
NOTIFY = {TD: "treadmill_data", CP: "control_point", STATUS: "machine_status", TRAINING: "training_status",
          SUP_NOTIFY: "supplement"}
MAX_KMH = 3.2  # bench limit (2.0 mph)

REQUEST_CONTROL = bytes([0x00])
START = bytes([0x07])
STOP = bytes([0x08, 0x01])
PAUSE = bytes([0x08, 0x02])


# KingSmith supplement channel: exactly two frames are allowed (SAFETY_PLAN.md rule 3), as KS Fit sends them.
MANUAL_MODE = bytes([0x75, 0x01, 0x01, 0x01, 0x78])  # switch from standby to manual mode; the belt does not move


def unlock_frame(ble_name: str, r: int) -> bytes:
    """71 00 05 [r] [u32le(key + r)] [chk]; key = last four characters of the BLE name, little-endian."""
    key = int.from_bytes(ble_name[-4:].encode("ascii"), "little")
    body = bytes([0x71, 0x00, 0x05, r]) + ((key + r) & 0xFFFFFFFF).to_bytes(4, "little")
    return body + bytes([sum(body) & 0xFF])


def supplement_allowed(data: bytes, ble_name: str) -> bool:
    if data == MANUAL_MODE:
        return True
    return len(data) == 9 and data[:3] == bytes([0x71, 0x00, 0x05]) and data[3] < 255 and data == unlock_frame(ble_name, data[3])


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
        self.status = None
        self.sup_rx = []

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
                if name == "machine_status" and b:
                    self.status = b[0]
                if name == "supplement":
                    self.sup_rx.append(b)
                print(f"{self.t():7.1f}s  [{name}] {b.hex()}", flush=True)
        return cb

    async def connect(self):
        self.client = BleakClient(self.dev, timeout=20)
        await self.client.connect()
        for uuid, name in NOTIFY.items():
            await self.client.start_notify(uuid, self.on(name))
        self.record("connected")

    async def send_supplement(self, data: bytes, label: str, reply: bytes) -> bool:
        if not supplement_allowed(data, self.dev.name or ""):
            raise PermissionError(f"blocked supplement frame {data.hex()}")
        print(f"{self.t():7.1f}s  SEND {label}: {data.hex()}", flush=True)
        self.record("tx", label=label, hex=data.hex(), ch="supplement")
        self.sup_rx.clear()
        await self.client.write_gatt_char(SUP_WRITE, data, response=False)
        end = time.monotonic() + 3
        while time.monotonic() < end:
            if any(r[:2] == reply for r in self.sup_rx):
                return True
            await asyncio.sleep(0.1)
        return False

    async def setup_control(self) -> bool:
        """KS Fit's sequence: unlock the vendor channel, then switch to manual mode."""
        import random
        if not await self.send_supplement(unlock_frame(self.dev.name or "", random.randrange(255)), "unlock", b"\x71\x80"):
            return False
        return await self.send_supplement(MANUAL_MODE, "manual mode", b"\x75\x81")

    async def command(self, data: bytes, label: str):
        """KS Fit requests control before every command; do the same."""
        await self.send(REQUEST_CONTROL, "request control")
        await asyncio.sleep(0.15)
        await self.send(data, label)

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

    async def wait_stopped(self, timeout):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            # Only 0 km/h counts: status 02 (paused) arrives while the belt is still slowing down (bench test 2).
            if self.speed == 0 or self.status == 0x01:
                return True
            await asyncio.sleep(0.2)
        return False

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
            self.status = None; await self.command(STOP, "stop")
            if await self.wait_stopped( 6):
                return True
            self.status = None; await self.command(PAUSE, "pause")
            await self.wait_stopped( 15)
            self.status = None; await self.command(STOP, "stop after pause")
            if await self.wait_stopped( 4):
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
            say("Unlocking and switching to manual mode.")
            if not await b.setup_control():
                say("The treadmill did not accept the unlock. Ending the test.")
                return
            await asyncio.sleep(2)
            say("Starting the belt.")
            b.status = None; await b.command(START, "start")
            moving = await b.wait_speed(lambda s: s > 0, 15)
            b.record("note", text=f"belt moving after start: {moving}")
            if not moving:
                say("The belt did not start. Ending the test.")
                return
            await asyncio.sleep(10)
            say("Speed 1.5 miles per hour.")
            await b.command(speed_cmd(2.4), "speed 2.4")
            await b.wait_speed(lambda s: abs(s - 2.4) < 0.05, 10)
            await asyncio.sleep(5)
            say("Speed 2 miles per hour.")
            await b.command(speed_cmd(3.2), "speed 3.2")
            await b.wait_speed(lambda s: abs(s - 3.2) < 0.05, 10)
            await asyncio.sleep(5)
            say("Stopping while moving.")
            b.status = None; await b.command(STOP, "stop while moving")
            stopped = await b.wait_stopped( 8)
            b.record("note", text=f"plain stop while moving worked: {stopped}")
            if not stopped:
                say("Plain stop did not work. Pausing, then stopping.")
                await b.stop_belt()
            await asyncio.sleep(5)

            say("Next, the disconnect test. Starting the belt again.")
            b.status = None; await b.command(START, "start 2")
            if not await b.wait_speed(lambda s: s > 0, 15):
                say("The belt did not start again. Ending the test.")
                return
            await asyncio.sleep(4)
            await b.command(speed_cmd(2.4), "speed 2.4 (2)")
            await asyncio.sleep(6)
            say("Dropping Bluetooth now. Watch the belt. Use the remote if you want it stopped. I reconnect in 15 seconds.")
            await b.client.disconnect()
            b.record("note", text="bluetooth dropped by bench")
            b.speed = None
            await asyncio.sleep(15)
            say("Reconnecting.")
            await b.connect()
            await b.setup_control()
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
