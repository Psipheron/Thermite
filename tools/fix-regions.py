#!/usr/bin/env python3
"""Put every chunk back in the region slot its own coordinates name.

Minecraft's region files are a 8 KiB header (1024 slot entries + 1024 timestamps)
followed by 4 KiB sectors. Each non-zero slot entry says where a chunk's data
starts and how many sectors it takes; each chunk's NBT carries its own xPos/zPos.
When the two disagree the game reports "chunk file at X is in the wrong location"
and relocates it, and when a slot holds *another* chunk's bytes a chunk is
mismatched or lost.

This rewrites each region file from the data out: every record is placed in the
slot its own coordinates call for, duplicates are dropped, and slots with no
record are left empty so the game regenerates those chunks from the world seed.
Payload bytes are moved verbatim — nothing is recompressed, so a repaired file is
byte-identical to the original apart from the header and the placement.

Usage: tools/fix-regions.py <world directory> [--dry-run]
Writes <region>.orig once, and refuses to touch a file that already has one.
"""
import glob
import os
import re
import shutil
import struct
import sys
import zlib
import gzip


def skip_payload(b, i, tag):
    if tag == 1:
        return i + 1
    if tag == 2:
        return i + 2
    if tag in (3, 5):
        return i + 4
    if tag in (4, 6):
        return i + 8
    if tag == 7:
        (length,) = struct.unpack_from(">i", b, i)
        return i + 4 + length
    if tag == 8:
        (length,) = struct.unpack_from(">H", b, i)
        return i + 2 + length
    if tag == 9:
        element = b[i]
        (length,) = struct.unpack_from(">i", b, i + 1)
        i += 5
        for _ in range(length):
            i = skip_payload(b, i, element)
        return i
    if tag == 10:
        while True:
            tag = b[i]
            i += 1
            if tag == 0:
                return i
            (length,) = struct.unpack_from(">H", b, i)
            i += 2 + length
            i = skip_payload(b, i, tag)
    if tag == 11:
        (length,) = struct.unpack_from(">i", b, i)
        return i + 4 + 4 * length
    if tag == 12:
        (length,) = struct.unpack_from(">i", b, i)
        return i + 4 + 8 * length
    raise ValueError("tag %d" % tag)


def read_position(nbt):
    """xPos and zPos from a chunk's root compound, or None."""
    i = 0
    if nbt[i] != 10:
        return None
    i += 1
    (length,) = struct.unpack_from(">H", nbt, i)
    i += 2 + length
    x = z = None
    while i < len(nbt):
        tag = nbt[i]
        i += 1
        if tag == 0:
            break
        (length,) = struct.unpack_from(">H", nbt, i)
        i += 2
        key = nbt[i:i + length].decode("utf-8", "replace")
        i += length
        if tag == 3:
            (value,) = struct.unpack_from(">i", nbt, i)
            if key == "xPos":
                x = value
            elif key == "zPos":
                z = value
        i = skip_payload(nbt, i, tag)
    return None if x is None or z is None else (x, z)


def decompress(compression, payload):
    if compression == 1:
        return gzip.decompress(payload)
    if compression == 2:
        return zlib.decompress(payload)
    if compression == 3:
        return payload
    return None


def fix(path, dry_run):
    data = open(path, "rb").read()
    if len(data) < 8192:
        print("%s: too small, skipped" % os.path.basename(path))
        return 0, 0
    name = os.path.basename(path)
    match = re.match(r"r\.(-?\d+)\.(-?\d+)\.mca$", name)
    region_x, region_z = int(match.group(1)), int(match.group(2))
    header = data[:4096]
    timestamps = data[4096:8192]

    records = {}
    corrected = 0
    dropped_garbage = 0
    dropped_duplicate = 0
    dropped_outside = 0
    for slot in range(1024):
        (entry,) = struct.unpack_from(">I", header, slot * 4)
        if entry == 0:
            continue
        offset = (entry >> 8) & 0xFFFFFF
        start = offset * 4096
        if start + 5 > len(data):
            dropped_garbage += 1
            continue
        (length,) = struct.unpack_from(">I", data, start)
        compression = data[start + 4]
        payload = data[start + 5:start + 4 + length]
        if length <= 1 or start + 4 + length > len(data):
            dropped_garbage += 1
            continue
        try:
            nbt = decompress(compression, payload)
        except Exception:
            dropped_garbage += 1
            continue
        if nbt is None:
            dropped_garbage += 1
            continue
        position = read_position(nbt)
        if position is None:
            dropped_garbage += 1
            continue
        x, z = position
        if not (region_x * 32 <= x < region_x * 32 + 32
                and region_z * 32 <= z < region_z * 32 + 32):
            dropped_outside += 1
            continue
        correct = (x - region_x * 32) % 32 + ((z - region_z * 32) % 32) * 32
        if correct in records:
            dropped_duplicate += 1
            continue
        if correct != slot:
            corrected += 1
        records[correct] = (compression, payload, timestamps[slot * 4:slot * 4 + 4])

    new_header = bytearray(4096)
    new_timestamps = bytearray(4096)
    body = bytearray()
    sector = 2
    for slot in sorted(records):
        compression, payload, stamp = records[slot]
        record = struct.pack(">I", len(payload) + 1) + bytes([compression]) + payload
        sectors = (len(record) + 4095) // 4096
        if sectors > 255:
            print("%s: slot %d needs %d sectors, dropped" % (name, slot, sectors))
            continue
        struct.pack_into(">I", new_header, slot * 4, (sector << 8) | sectors)
        new_timestamps[slot * 4:slot * 4 + 4] = stamp
        body += record + b"\x00" * (sectors * 4096 - len(record))
        sector += sectors

    print("%s: %d chunks kept (%d were in the wrong slot), %d duplicates dropped, "
          "%d unusable, %d outside the region"
          % (name, len(records), corrected, dropped_duplicate, dropped_garbage,
             dropped_outside))
    if dry_run or not body:
        return len(records), dropped_duplicate
    if os.path.exists(path + ".orig"):
        raise SystemExit("%s.orig already exists; refusing to overwrite the backup" % path)
    shutil.copy2(path, path + ".orig")
    temp = path + ".tmp"
    with open(temp, "wb") as out:
        out.write(bytes(new_header))
        out.write(bytes(new_timestamps))
        out.write(bytes(body))
    os.replace(temp, path)
    return len(records), dropped_duplicate


def main():
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    world = sys.argv[1]
    dry_run = "--dry-run" in sys.argv
    kept = dropped = 0
    for path in sorted(glob.glob(os.path.join(world, "region", "r.*.mca"))):
        k, d = fix(path, dry_run)
        kept += k
        dropped += d
    print("total: %d chunks kept, %d duplicates dropped%s"
          % (kept, dropped, " (dry run)" if dry_run else ""))


if __name__ == "__main__":
    main()
