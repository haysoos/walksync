#!/usr/bin/env python3
"""Decode ATT (GATT) traffic from an Android btsnoop_hci.log: writes the phone sent and notifications it received,
with handles mapped to characteristic UUIDs from the service discovery in the same log.

  python3 -I ble/btsnoop_att.py btsnoop_hci.log [--json out.jsonl]

Prints no device addresses (BLE connection handles only).
"""
import json, struct, sys
from collections import defaultdict

OPS = {0x12: "write_req", 0x52: "write_cmd", 0x1b: "notify", 0x1d: "indicate", 0x13: "write_rsp", 0x01: "error",
       0x0a: "read_req", 0x0b: "read_rsp"}


def uuid_str(b: bytes) -> str:
    if len(b) == 2:
        return f"0000{struct.unpack('<H', b)[0]:04x}-0000-1000-8000-00805f9b34fb"
    h = b[::-1].hex()
    return f"{h[:8]}-{h[8:12]}-{h[12:16]}-{h[16:20]}-{h[20:]}"


def records(path):
    with open(path, "rb") as f:
        if f.read(8) != b"btsnoop\0":
            sys.exit("not a btsnoop file")
        _ver, dlt = struct.unpack(">II", f.read(8))
        while True:
            hdr = f.read(24)
            if len(hdr) < 24:
                return
            _orig, incl, flags, _drops, ts = struct.unpack(">IIIIq", hdr)
            data = f.read(incl)
            sent = (flags & 1) == 0
            if dlt == 1002:  # H4: first byte is the packet type
                if not data or data[0] != 0x02:
                    continue
                data = data[1:]
            elif dlt != 1001:
                continue
            yield ts, sent, data


def att_pdus(path):
    """Reassemble ACL fragments into L2CAP frames and yield ATT PDUs (cid 4)."""
    partial = {}
    for ts, sent, acl in records(path):
        if len(acl) < 4:
            continue
        hf, length = struct.unpack("<HH", acl[:4])
        conn, pb = hf & 0x0FFF, (hf >> 12) & 0x3
        payload = acl[4:4 + length]
        key = (conn, sent)
        if pb == 0x1:  # continuation
            if key in partial:
                partial[key][1] += payload
        else:
            partial[key] = [ts, payload]
        buf = partial.get(key)
        if not buf or len(buf[1]) < 4:
            continue
        l2len, cid = struct.unpack("<HH", buf[1][:4])
        if len(buf[1]) - 4 < l2len:
            continue
        frame = buf[1][4:4 + l2len]
        del partial[key]
        if cid == 0x0004 and frame:
            yield buf[0], sent, conn, frame


def main():
    path = sys.argv[1]
    out = open(sys.argv[sys.argv.index("--json") + 1], "w") if "--json" in sys.argv else None
    names = defaultdict(dict)  # conn -> handle -> uuid
    rows = []
    t0 = None
    for ts, sent, conn, pdu in att_pdus(path):
        op = pdu[0]
        t0 = t0 or ts
        t = (ts - t0) / 1e6
        if op == 0x09 and len(pdu) > 2:  # Read By Type response: characteristic declarations
            n = pdu[1]
            for i in range(2, len(pdu) - n + 1, n):
                item = pdu[i:i + n]
                if n in (7, 21):  # handle(2) props(1) value_handle(2) uuid(2|16)
                    names[conn][struct.unpack("<H", item[3:5])[0]] = uuid_str(item[5:])
        elif op == 0x05 and len(pdu) > 2:  # Find Information response: descriptors
            fmt = pdu[1]
            step = 4 if fmt == 1 else 18
            for i in range(2, len(pdu) - step + 1, step):
                h = struct.unpack("<H", pdu[i:i + 2])[0]
                names[conn].setdefault(h, uuid_str(pdu[i + 2:i + step]))
        if op in (0x12, 0x52, 0x1b, 0x1d) and len(pdu) >= 3:
            h = struct.unpack("<H", pdu[1:3])[0]
            rows.append((t, sent, conn, OPS[op], h, pdu[3:]))
        elif op == 0x01 and len(pdu) >= 5:
            rows.append((t, sent, conn, "error", struct.unpack("<H", pdu[2:4])[0], pdu[1:2] + pdu[4:5]))
    for t, sent, conn, kind, h, val in rows:
        u = names[conn].get(h, "")
        # Descriptor writes show the CCCD handle; name it from the characteristic just before it.
        if not u and kind.startswith("write") and h - 1 in names[conn]:
            u = names[conn][h - 1] + " (CCCD?)"
        line = {"t": round(t, 3), "dir": "phone->pad" if sent else "pad->phone", "conn": conn, "op": kind,
                "handle": h, "uuid": u, "hex": val.hex()}
        if out:
            out.write(json.dumps(line) + "\n")
        print(f"{t:9.3f} {line['dir']:10} c{conn:<4} {kind:9} h{h:<4} {u[:8] + '…' + u[-12:] if len(u) > 20 else u:<24} {val.hex()}")


if __name__ == "__main__":
    main()
