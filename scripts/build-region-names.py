#!/usr/bin/env python3
# Prints region-names.json with its "worldMapLocations" section rebuilt from the game cache, every other entry (the
# hand-made area names) kept as it is. RegionNames names a tile by the area names first, then by these:
#   "maps": each world map but the surface, by its world map id (WorldMapPins#mapAt), e.g. "Brimhaven Dungeon";
#   "labels": the surface map's town, sea, kingdom and ocean labels, [name, x, y], for "North-east of Varrock".
#   python3 scripts/build-region-names.py > region-names.new.json
# then review and replace src/main/resources/com/groundmarkervariables/variables/support/region-names.json with it.
# The cache is abex's (github.com/abextm/osrs-cache, latest master) unless --cache names a folder holding 2.flatcache
# and 19.flatcache. The decoding mirrors RuneLite's cache library (runelite/cache, BSD 2-Clause): WorldMapLoader,
# WorldMapCompositeLoader, WorldMapElementLoader and AreaLoader.
import argparse
import base64
import bz2
import gzip
import json
import os
import struct
import sys
import tempfile
import urllib.request

CACHE = "https://raw.githubusercontent.com/abextm/osrs-cache/master/"
OURS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "src", "main", "resources", "com", "groundmarkervariables",
    "variables", "support", "region-names.json")
SECTION = "worldMapLocations"
# Index 19 (world map): archive 0 each map's details, archive 1 its composite (map squares, zones and elements).
# Config archive 35: map element ("area") definitions, with label names.
WORLDMAP, DETAILS, COMPOSITE, CONFIG, AREAS = "19.flatcache", 0, 1, "2.flatcache", 35
# Label text scales kept: 1 towns and seas, 2 kingdoms and oceans (0, small places, left out).
LABEL_SCALES = (1, 2)


def flatcache_group(path, gid):
    """An archive's files (id -> bytes) from a flatcache file."""
    lines = open(path, encoding="latin-1").read().split("\n")
    i = lines.index("id=%d" % gid)
    contents, files = None, []
    for line in lines[i + 1:]:
        if line.startswith("id="):
            break
        if line.startswith("contents="):
            contents = line[9:]
        if line.startswith("file="):
            files.append(int(line.split("=")[1]))
    raw = base64.b64decode(contents)
    ctype, clen = raw[0], struct.unpack(">i", raw[1:5])[0]
    data = raw[5:5 + clen] if ctype == 0 else (bz2.decompress(b"BZh1" + raw[9:9 + clen]) if ctype == 1 else gzip.decompress(raw[9:9 + clen]))
    if len(files) == 1:
        return {files[0]: data}
    n, chunks = len(files), data[-1]
    out = [bytearray() for _ in files]
    pos = 0
    for c in range(chunks):
        size = 0
        at = len(data) - 1 - chunks * n * 4 + c * n * 4
        for f in range(n):
            size += struct.unpack(">i", data[at:at + 4])[0]
            at += 4
            out[f] += data[pos:pos + size]
            pos += size
    return dict(zip(files, map(bytes, out)))


class Stream:
    def __init__(self, data):
        self.data, self.pos = data, 0

    def take(self, fmt):
        value = struct.unpack_from(fmt, self.data, self.pos)[0]
        self.pos += struct.calcsize(fmt)
        return value

    def u8(self):
        return self.take(">B")

    def u16(self):
        return self.take(">H")

    def s16(self):
        return self.take(">h")

    def i32(self):
        return self.take(">i")

    def big_smart2(self):
        if self.data[self.pos] >= 128:
            return self.i32() & 0x7FFFFFFF
        value = self.u16()
        return -1 if value == 32767 else value

    def string(self):
        end = self.data.index(0, self.pos)
        value = self.data[self.pos:end].decode("latin-1")
        self.pos = end + 1
        return value


def world_map(data):
    """WorldMapLoader: the map's name and whether it's the surface."""
    s = Stream(data)
    s.string()
    name = s.string()
    s.i32(), s.i32(), s.i32(), s.u8()
    return name, s.u8() == 1


def composite(data):
    """WorldMapCompositeLoader: map squares and zones (source = the real place, display = where the map draws it) and
    map elements (area id, display x, y)."""
    s = Stream(data)
    squares, zones, elements = [], [], []
    for _ in range(s.u16()):
        assert s.u8() == 0
        squares.append(dict(minLevel=s.u8(), levels=s.u8(), sx=s.u16(), sz=s.u16(), dx=s.u16(), dz=s.u16()))
    for _ in range(s.u16()):
        assert s.u8() == 1
        zones.append(dict(minLevel=s.u8(), levels=s.u8(), sx=s.u16(), sz=s.u16(), szx=s.u8(), szz=s.u8(),
            dx=s.u16(), dz=s.u16(), dzx=s.u8(), dzz=s.u8()))
    for _ in range(s.u16()):
        area = s.big_smart2()
        position = s.i32()
        s.u8()
        elements.append((area, (position >> 14) & 16383, position & 16383))
    return squares, zones, elements


def world_position(squares, zones, x, y):
    """WorldMapCompositeDefinition.calculateWorldOffset: a display position back in the world."""
    sqx, sqz, zx, zz = x // 64, y // 64, (x & 63) // 8, (y & 63) // 8
    for sq in squares:
        if (sq["dx"], sq["dz"]) == (sqx, sqz):
            return x + (sq["sx"] - sq["dx"]) * 64, y + (sq["sz"] - sq["dz"]) * 64
    for z in zones:
        if (z["dx"], z["dz"], z["dzx"], z["dzz"]) == (sqx, sqz, zx, zz):
            return x + (z["sx"] - z["dx"]) * 64 + (z["szx"] - z["dzx"]) * 8, y + (z["sz"] - z["dz"]) * 64 + (z["szz"] - z["dzz"]) * 8
    return x, y


def label(data):
    """AreaLoader: a map element's label name and text scale (name None if it has none)."""
    s = Stream(data)
    name, scale = None, None
    skips = {2: Stream.big_smart2, 4: lambda st: (st.u8(), st.u8(), st.u8()), 5: lambda st: (st.u8(), st.u8(), st.u8()),
        7: Stream.u8, 8: Stream.u8, 18: Stream.big_smart2, 19: Stream.u16, 21: Stream.i32, 22: Stream.i32,
        23: lambda st: (st.u8(), st.u8(), st.u8()), 24: lambda st: (st.s16(), st.s16()), 25: Stream.big_smart2,
        28: Stream.u8, 29: Stream.u8, 30: Stream.u8}
    while True:
        op = s.u8()
        if op == 0:
            return name, scale
        if op == 1:
            s.big_smart2()
        elif op == 3:
            name = s.string().replace("<br>", " ")
        elif op == 6:
            scale = s.u8()
        elif 10 <= op <= 14 or op == 17:
            s.string()
        elif op == 15:
            count = s.u8()
            for _ in range(count * 2):
                s.s16()
            s.i32()
            for _ in range(s.u8()):
                s.i32()
            s.pos += count
        elif op == 16:
            pass
        elif op in skips:
            skips[op](s)
        else:
            raise ValueError("unknown area opcode %d" % op)


def cache_folder(given):
    if given:
        return given
    folder = tempfile.mkdtemp(prefix="osrs-cache-")
    for name in (WORLDMAP, CONFIG):
        urllib.request.urlretrieve(CACHE + name, os.path.join(folder, name))
    return folder


def locations(cache):
    details = flatcache_group(os.path.join(cache, WORLDMAP), DETAILS)
    composites = flatcache_group(os.path.join(cache, WORLDMAP), COMPOSITE)
    areas = {aid: label(data) for aid, data in flatcache_group(os.path.join(cache, CONFIG), AREAS).items()}
    maps, labels = {}, []
    for fid in sorted(details):
        name, is_surface = world_map(details[fid])
        if not is_surface:
            maps[str(fid)] = name
            continue
        squares, zones, elements = composite(composites[fid])
        for aid, x, y in elements:
            text, scale = areas.get(aid, (None, None))
            if text and scale in LABEL_SCALES:
                labels.append([text, *world_position(squares, zones, x, y)])
    return {"maps": maps, "labels": labels}


def dump(names, section):
    """region-names.json's layout: a tab-indented line per area name, then the section, a line per map and label."""
    lines = []
    for name, entries in names.items():
        parts = [json.dumps(e, ensure_ascii=False) if isinstance(e, int)
            else json.dumps(e, ensure_ascii=False, separators=(", ", ": ")) for e in entries]
        lines.append("\t" + json.dumps(name, ensure_ascii=False) + ": [" + ", ".join(parts) + "]")
    maps = ",\n".join("\t\t\t" + json.dumps(i) + ": " + json.dumps(n, ensure_ascii=False) for i, n in section["maps"].items())
    labels = ",\n".join("\t\t\t" + json.dumps(l, ensure_ascii=False, separators=(", ", ": ")) for l in section["labels"])
    lines.append("\t" + json.dumps(SECTION) + ": {\n\t\t\"maps\": {\n" + maps + "\n\t\t},\n\t\t\"labels\": [\n" + labels + "\n\t\t]\n\t}")
    return "{\n" + ",\n".join(lines) + "\n}\n"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--cache", help="folder holding 2.flatcache and 19.flatcache")
    args = parser.parse_args()
    names = json.load(open(OURS, encoding="utf-8"))
    names.pop(SECTION, None)
    section = locations(cache_folder(args.cache))
    sys.stdout.write(dump(names, section))
    print(f"{len(names)} area names kept; {len(section['maps'])} maps and {len(section['labels'])} labels.", file=sys.stderr)


if __name__ == "__main__":
    main()
