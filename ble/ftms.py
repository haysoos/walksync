"""Parsing for the FTMS Treadmill Data characteristic (0x2ACD) with the KingSmith step extension.

Field order and sizes follow the Bluetooth SIG Fitness Machine Service spec (Treadmill Data). KingSmith adds
flag bit 13 (0x2000): uint16 LE step count + 1 padding byte, as documented by mcdax/walkingpad-controller (MIT).
"""
import struct
from dataclasses import dataclass, asdict
from typing import Optional

# (flag bit, size in bytes, name) in spec order, after the flags and the speed field.
FIELDS = (
    (0x0002, 2, "avg_speed"),
    (0x0004, 3, "distance_m"),
    (0x0008, 4, "inclination"),
    (0x0010, 4, "elevation_gain"),
    (0x0020, 1, "inst_pace"),
    (0x0040, 1, "avg_pace"),
    (0x0080, 5, "energy"),
    (0x0100, 1, "heart_rate"),
    (0x0200, 1, "met"),
    (0x0400, 2, "elapsed_s"),
    (0x0800, 2, "remaining_s"),
    (0x1000, 4, "force_power"),
    (0x2000, 3, "steps"),  # KingSmith extension
)


@dataclass
class TreadmillData:
    flags: int
    speed_kmh: Optional[float] = None
    distance_m: Optional[int] = None
    elapsed_s: Optional[int] = None
    steps: Optional[int] = None
    energy_kcal: Optional[int] = None
    truncated: bool = False

    def as_dict(self):
        return asdict(self)


def parse_treadmill_data(data: bytes) -> Optional[TreadmillData]:
    """Returns None for packets too short to hold flags. Never raises on malformed input."""
    if len(data) < 2:
        return None
    flags = struct.unpack_from("<H", data, 0)[0]
    out = TreadmillData(flags=flags)
    off = 2
    # Spec: bit 0 "More Data" = 0 means Instantaneous Speed is present.
    if not flags & 0x0001:
        if off + 2 > len(data):
            out.truncated = True
            return out
        out.speed_kmh = struct.unpack_from("<H", data, off)[0] / 100.0
        off += 2
    for bit, size, name in FIELDS:
        if not flags & bit:
            continue
        if off + size > len(data):
            out.truncated = True
            break
        if name == "distance_m":
            out.distance_m = data[off] | data[off + 1] << 8 | data[off + 2] << 16
        elif name == "elapsed_s":
            out.elapsed_s = struct.unpack_from("<H", data, off)[0]
        elif name == "steps":
            out.steps = struct.unpack_from("<H", data, off)[0]
        elif name == "energy":
            out.energy_kcal = struct.unpack_from("<H", data, off)[0]
        off += size
    return out
