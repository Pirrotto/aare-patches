#!/usr/bin/env python3
"""
Builds the tunnel maps: the shape of every road tunnel of a country, from OpenStreetMap, for the
tunnel estimate (TunnelNavigation) to follow instead of the gyroscope. Runs on GitHub (see
.github/workflows/tunnel-maps.yml), never on the phone. Only the Python standard library.

File format (README.md beside this script): a gzip of
  b"AARETUN" + version (1 byte, 1), country (2 ASCII bytes), way count (varint), then per way:
  flags (1 byte: bit 0 one way), point count (varint), and its points as zigzag varint deltas of
  latitude and longitude in millionths of a degree, running on from the previous point of the file.
gzip with mtime 0, so the same tunnels give the same bytes and an unchanged country is not
published again.

Published, each country is one file named in English ("Switzerland.aaretun"), holding the map and
its signature: b"AARETUNS", version (1 byte, 1), signature length (2 bytes, big-endian), the
signature (ECDSA P-256 / SHA-256, DER, of the map), then the map (the gzip above).

The index (index.txt, signed by index.txt.sig) is plain text the phone reads without a JSON parser:
the line "AARETUN-INDEX 2", then one line per country, sorted:
"<CC> <map's sha256> <file's bytes> <ways> <file name> <YYYYMMDD built>". The SHA-256 is the
map's, not the file's: a signature differs at every signing, the map only when the tunnels changed.
The date says when the country was last built, so a run that stops at GitHub's time limit is
resumed the next day with the countries still due (missing, or built more than MAX_AGE_DAYS ago).

Data © OpenStreetMap contributors, ODbL 1.0.
"""
import argparse
import datetime
import gzip
import hashlib
import json
import math
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unicodedata
import time
import urllib.parse
import urllib.request

MAGIC = b"AARETUN"
VERSION = 1
# Car roads only (no paths, railways or parking garages' service roads).
HIGHWAYS = ("motorway|trunk|primary|secondary|tertiary|unclassified|residential|living_street|"
            "motorway_link|trunk_link|primary_link|secondary_link|tertiary_link")
# A tunnel (its connected tunnel ways together) shorter than this needs no map: the gyroscope's
# estimate is honest enough for it.
MIN_TUNNEL_M = 200.0
# Points closer than this to the line through their neighbours are dropped (Douglas-Peucker).
SIMPLIFY_M = 2.0
# One way of a few kilometres can't have more than this many points once simplified; more means
# broken data, and the phone refuses such a file rather than trusting it.
MAX_POINTS = 65535
OVERPASS = ("https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter")
EARTH_M = 6371008.8


# region Encoding

def varint(n):
    if n < 0:
        raise ValueError("varint of a negative number")
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def zigzag(n):
    return (n << 1) if n >= 0 else ((-n << 1) - 1)


def encode(country, ways):
    """[ways]: (one_way, [(lat, lon), ...]) in degrees. Returns the gzip bytes."""
    if len(country) != 2 or not country.isascii() or not country.isalpha():
        raise ValueError("country must be a two-letter code")
    body = bytearray(MAGIC)
    body.append(VERSION)
    body += country.upper().encode("ascii")
    body += varint(len(ways))
    plat = plon = 0
    for one_way, points in ways:
        if not 2 <= len(points) <= MAX_POINTS:
            raise ValueError("a way needs 2 to %d points" % MAX_POINTS)
        body.append(1 if one_way else 0)
        body += varint(len(points))
        for lat, lon in points:
            if not (-90 <= lat <= 90 and -180 <= lon <= 180):
                raise ValueError("point out of range")
            ilat, ilon = round(lat * 1e6), round(lon * 1e6)
            body += varint(zigzag(ilat - plat)) + varint(zigzag(ilon - plon))
            plat, plon = ilat, ilon
    return gzip.compress(bytes(body), compresslevel=9, mtime=0)


def decode(data):
    """The reverse of [encode], for the tests and to check every file before it is published."""
    raw = gzip.decompress(data)
    if raw[:7] != MAGIC or raw[7] != VERSION:
        raise ValueError("not a tunnel map of version %d" % VERSION)
    country = raw[8:10].decode("ascii")
    pos = 10

    def read():
        nonlocal pos
        n = shift = 0
        while True:
            b = raw[pos]
            pos += 1
            n |= (b & 0x7F) << shift
            if not b & 0x80:
                return n
            shift += 7

    def unzig(n):
        return (n >> 1) if not n & 1 else -((n + 1) >> 1)

    ways = []
    plat = plon = 0
    for _ in range(read()):
        one_way = bool(raw[pos] & 1)
        pos += 1
        points = []
        for _ in range(read()):
            plat += unzig(read())
            plon += unzig(read())
            points.append((plat / 1e6, plon / 1e6))
        ways.append((one_way, points))
    if pos != len(raw):
        raise ValueError("trailing bytes")
    return country, ways

# endregion

# region Geometry


def distance_m(a, b):
    la1, lo1, la2, lo2 = map(math.radians, (a[0], a[1], b[0], b[1]))
    h = math.sin((la2 - la1) / 2) ** 2 + math.cos(la1) * math.cos(la2) * math.sin((lo2 - lo1) / 2) ** 2
    return 2 * EARTH_M * math.asin(min(1.0, math.sqrt(h)))


def length_m(points):
    return sum(distance_m(points[i], points[i + 1]) for i in range(len(points) - 1))


def simplify(points, tolerance_m=SIMPLIFY_M):
    """Douglas-Peucker in a local flat projection (fine over a tunnel's few kilometres)."""
    if len(points) <= 2:
        return list(points)
    lat0 = math.radians(sum(p[0] for p in points) / len(points))
    xy = [(math.radians(p[1]) * math.cos(lat0) * EARTH_M, math.radians(p[0]) * EARTH_M) for p in points]
    keep = [False] * len(points)
    keep[0] = keep[-1] = True
    stack = [(0, len(points) - 1)]
    while stack:
        i, j = stack.pop()
        (x1, y1), (x2, y2) = xy[i], xy[j]
        dx, dy = x2 - x1, y2 - y1
        seg = math.hypot(dx, dy)
        worst, at = 0.0, -1
        for k in range(i + 1, j):
            x, y = xy[k]
            d = abs(dy * (x - x1) - dx * (y - y1)) / seg if seg > 0 else math.hypot(x - x1, y - y1)
            if d > worst:
                worst, at = d, k
        if worst > tolerance_m:
            keep[at] = True
            stack += [(i, at), (at, j)]
    return [p for p, k in zip(points, keep) if k]


def long_tunnels(ways, min_m=MIN_TUNNEL_M):
    """
    Keeps the ways whose tunnel (the tunnel ways joined end to end, sharing an end point) is at
    least [min_m] long. A tunnel is often split into several ways (at a lane change, a bridge
    inside it, a junction), so one short way can belong to a long tunnel.
    """
    parent = list(range(len(ways)))

    def find(i):
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    def key(p):
        return round(p[0] * 1e6), round(p[1] * 1e6)

    at_end = {}
    for i, (_, pts) in enumerate(ways):
        for p in (pts[0], pts[-1]):
            j = at_end.setdefault(key(p), i)
            parent[find(i)] = find(j)
    total = {}
    for i, (_, pts) in enumerate(ways):
        r = find(i)
        total[r] = total.get(r, 0.0) + length_m(pts)
    return [w for i, w in enumerate(ways) if total[find(i)] >= min_m]

# endregion

# region OpenStreetMap


def one_way(tags):
    v = tags.get("oneway", "")
    if v in ("yes", "true", "1", "-1"):
        return True
    if v == "no":
        return False
    return tags.get("highway") in ("motorway", "motorway_link") or tags.get("junction") == "roundabout"


def from_overpass(elements):
    """The tunnel ways of an Overpass "out tags geom" answer, as (one_way, points)."""
    ways = []
    for e in elements:
        if e.get("type") != "way" or "geometry" not in e:
            continue
        tags = e.get("tags", {})
        pts = [(g["lat"], g["lon"]) for g in e["geometry"] if g]
        if len(pts) < 2:
            continue
        if tags.get("oneway") == "-1":
            pts.reverse()  # drawn against the traffic: stored in its direction
        ways.append((one_way(tags), pts))
    return ways


# One request may take this long (s), and is tried this many times: a slow country is left for the
# next run rather than holding the others (each country is published as soon as it is built).
REQUEST_S = 300
ATTEMPTS = 3
# The wait after a failed request grows: 60 s, then 120 s.
BUSY_WAIT_S = 60
# A country the servers can't answer whole (Germany, France: a 502 every time) is asked for in
# tiles of its bounding box, each tile split again when it fails too, down to this depth
# (2x2 per level: at most 4^3 = 64 tiles).
TILE_DEPTH = 3
TILE_REQUEST_S = 180
TILE_ATTEMPTS = 2
# A country in tiles gives up after this long, so the others still get their turn in the run.
TILES_BUDGET_S = 45 * 60


def overpass(query, attempts=ATTEMPTS, timeout=REQUEST_S):
    data = urllib.parse.urlencode({"data": query}).encode()
    last = None
    for attempt in range(attempts):
        url = OVERPASS[attempt % len(OVERPASS)]
        try:
            req = urllib.request.Request(url, data=data, headers={"User-Agent": "aare-patches tunnel maps"})
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return json.load(r)
        except Exception as e:  # network or server busy: wait and try the other server
            last = e
            if attempt + 1 < attempts:
                time.sleep(BUSY_WAIT_S * (attempt + 1))  # a busy server (502, 504) needs longer each time
    raise RuntimeError("Overpass failed: %s" % last)


def countries():
    """Every country: code -> its English name (as OpenStreetMap has it, else its own)."""
    # The boundary relations, not their areas: the same tags, a lighter request.
    q = '[out:json][timeout:300];rel["ISO3166-1"~"^[A-Z]{2}$"]["admin_level"="2"];out tags;'
    out = {}
    for e in overpass(q, attempts=5)["elements"]:
        t = e.get("tags", {})
        code = t.get("ISO3166-1")
        if code and code not in out:
            out[code] = t.get("name:en") or t.get("int_name") or t.get("name") or code
    return out


def read_names(text):
    """A names file ("CC Name" per line, as [write_names] makes it): code -> name."""
    out = {}
    for line in text.splitlines():
        parts = line.strip().split(" ", 1)
        if len(parts) == 2 and re.fullmatch(r"[A-Z]{2}", parts[0]) and parts[1].strip():
            out[parts[0]] = parts[1].strip()
    return out


def write_names(names):
    return "".join("%s %s\n" % (c, names[c].replace("\n", " ")) for c in sorted(names))


def names_or_cached(fetch, cached_text):
    """
    The countries' names from [fetch], or from the names kept by the last run when the servers
    can't answer: (names, from_cache). A cache too small to be the world's list isn't trusted.
    """
    try:
        return fetch(), False
    except RuntimeError:
        cached = read_names(cached_text or "")
        if len(cached) < 150:
            raise
        return cached, True


def file_name(name, code, taken=()):
    """
    "Switzerland.aaretun" from "Switzerland": ASCII letters, digits and dashes only (GitHub keeps
    those as they are in a file name); the code is added when the name is empty or already taken.
    """
    ascii_name = unicodedata.normalize("NFKD", name or "").encode("ascii", "ignore").decode("ascii")
    base = re.sub(r"[^A-Za-z0-9]+", "-", ascii_name).strip("-")[:50]
    if not base:
        base = code
    if base + ".aaretun" in taken:
        base = base + "-" + code
    return base + ".aaretun"


def _tunnel_query(code, timeout, box=None):
    where = "" if box is None else "(%.6f,%.6f,%.6f,%.6f)" % box
    return ('[out:json][timeout:%d];area["ISO3166-1"="%s"]["admin_level"="2"]->.a;'
            'way(area.a)%s["highway"~"^(%s)$"]["tunnel"="yes"];out tags geom;') % (timeout, code, where, HIGHWAYS)


def split(box):
    """A (south, west, north, east) box in four quarters."""
    s, w, n, e = box
    mlat, mlon = (s + n) / 2, (w + e) / 2
    return [(s, w, mlat, mlon), (s, mlon, mlat, e), (mlat, w, n, mlon), (mlat, mlon, n, e)]


def merge_elements(*answers):
    """The elements of several Overpass answers, each way once (tiles overlap on their edges)."""
    seen = set()
    out = []
    for elements in answers:
        for e in elements:
            key = (e.get("type"), e.get("id"))
            if e.get("id") is not None and key in seen:
                continue
            seen.add(key)
            out.append(e)
    return out


def country_box(code):
    """The country's bounding box (south, west, north, east), from its boundary relation."""
    q = '[out:json][timeout:120];rel["ISO3166-1"="%s"]["admin_level"="2"];out bb;' % code
    for e in overpass(q, timeout=180)["elements"]:
        b = e.get("bounds")
        if b:
            return (b["minlat"], b["minlon"], b["maxlat"], b["maxlon"])
    raise RuntimeError("no bounding box for %s" % code)


def tile_elements(code, box, depth, fetch=None, deadline=None):
    """
    The tunnel ways of [box] in [code]; a tile that fails is split, [depth] more times at most.
    Past [deadline] (time.monotonic()) no more tiles are asked for: the country fails and is tried
    again at the next run.
    """
    if deadline is not None and time.monotonic() > deadline:
        raise RuntimeError("%s: out of time for its tiles" % code)
    fetch = fetch or (lambda b: overpass(_tunnel_query(code, TILE_REQUEST_S, b), TILE_ATTEMPTS, TILE_REQUEST_S + 30)["elements"])
    try:
        return fetch(box)
    except Exception:
        if depth <= 0:
            raise
        print("  %s: tile %.2f,%.2f,%.2f,%.2f busy, in quarters" % ((code,) + tuple(box)), file=sys.stderr)
        return merge_elements(*[tile_elements(code, q, depth - 1, fetch, deadline) for q in split(box)])


def overpass_ways(code):
    """The country's tunnel ways from Overpass: whole, else in tiles."""
    try:
        return from_overpass(overpass(_tunnel_query(code, REQUEST_S))["elements"])
    except RuntimeError as whole:
        print("  %s: whole country failed (%s), in tiles" % (code, whole), file=sys.stderr)
    box = country_box(code)
    deadline = time.monotonic() + TILES_BUDGET_S
    elements = merge_elements(*[tile_elements(code, q, TILE_DEPTH - 1, deadline=deadline) for q in split(box)])
    return from_overpass(elements)


def country_ways(code):
    """
    The country's tunnel ways: from its Geofabrik extract when there is one (fast, and no shared
    server to wait for), else, or when that fails, from Overpass.
    """
    try:
        ways = geofabrik_ways(code)
        if ways is not None:
            print("  %s: from Geofabrik, %d tunnel ways" % (code, len(ways)), file=sys.stderr)
            return ways
    except Exception as e:  # a download or osmium problem: Overpass can still do it
        print("  %s: Geofabrik failed (%s), from Overpass" % (code, e), file=sys.stderr)
    return overpass_ways(code)

# endregion

# region Geofabrik

# Geofabrik publishes OpenStreetMap every day, cut by country, and lists every file with the
# countries' ISO codes. The tunnels are taken out of the country's file with osmium-tool on the
# runner, keeping, as Overpass's way(area) does, every tunnel way with a point inside the country's
# boundary (from the same file). Nothing of this runs on the phone.
GEOFABRIK_INDEX = "https://download.geofabrik.de/index-v1-nogeom.json"
# A bigger file (the United States' 11 GB) doesn't fit the runner's disk: Overpass does it.
GEOFABRIK_MAX_BYTES = 8 * 1000 ** 3
GEOFABRIK_TIMEOUT_S = 120
USER_AGENT = "aare-patches tunnel maps (https://github.com/Pirrotto/aare-patches)"
# All ways as lines (a closed tunnel way is still a road), no areas.
OSMIUM_LINES = {"linear_tags": True, "area_tags": False}
_geofabrik_index = None


def geofabrik_extract(index, code):
    """
    The pbf URL of [code]'s extract in Geofabrik's [index] (its JSON), or None. Geofabrik puts a
    code on the smallest extract that holds the country; with several, the one with fewest codes.
    """
    best = None
    for f in index.get("features", []):
        p = f.get("properties", {})
        codes = p.get("iso3166-1:alpha2") or []
        url = (p.get("urls") or {}).get("pbf")
        if code in codes and url and url.startswith("https://download.geofabrik.de/"):
            if best is None or len(codes) < best[0]:
                best = (len(codes), url)
    return best[1] if best else None


def boundary(features, code):
    """The GeoJSON geometry of [code]'s country boundary among exported [features], or None."""
    for f in features:
        p = f.get("properties", {})
        g = f.get("geometry") or {}
        if (p.get("ISO3166-1") == code or p.get("ISO3166-1:alpha2") == code) and p.get("admin_level") == "2" \
                and g.get("type") in ("Polygon", "MultiPolygon"):
            return g
    return None


def from_geojson(features):
    """The tunnel ways among osmium's exported [features] (lines with their tags), as Overpass'."""
    allowed = re.compile("^(%s)$" % HIGHWAYS)
    elements = []
    for f in features:
        p = f.get("properties", {})
        g = f.get("geometry") or {}
        if g.get("type") != "LineString" or p.get("tunnel") != "yes" or not allowed.match(p.get("highway", "")):
            continue
        tags = {k: v for k, v in p.items() if isinstance(v, str)}
        elements.append({"type": "way", "tags": tags,
                         "geometry": [{"lat": c[1], "lon": c[0]} for c in g.get("coordinates", [])]})
    return from_overpass(elements)


def _get(url, timeout=GEOFABRIK_TIMEOUT_S):
    return urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": USER_AGENT}), timeout=timeout)


def _osmium(*args):
    subprocess.run(("osmium",) + args + ("--no-progress",), check=True, stdout=subprocess.DEVNULL)


def _features(path):
    with open(path) as f:
        for line in f:
            line = line.strip().lstrip("\x1e")
            if line:
                yield json.loads(line)


def geofabrik_ways(code):
    """
    [code]'s tunnel ways from its Geofabrik extract; None when Geofabrik has no extract for it, it
    is too big or osmium isn't installed (then Overpass does it).
    """
    global _geofabrik_index
    if shutil.which("osmium") is None:
        return None
    if _geofabrik_index is None:
        with _get(GEOFABRIK_INDEX) as r:
            _geofabrik_index = json.load(r)
    url = geofabrik_extract(_geofabrik_index, code)
    if url is None:
        return None
    work = tempfile.mkdtemp(prefix="tunnelmaps-")
    try:
        pbf = os.path.join(work, "country.osm.pbf")
        with _get(url) as r:
            size = int(r.headers.get("Content-Length") or 0)
            if size > GEOFABRIK_MAX_BYTES:
                print("  %s: Geofabrik's file is %.1f GB, from Overpass" % (code, size / 1e9), file=sys.stderr)
                return None
            started = time.monotonic()
            with open(pbf, "wb") as out:
                shutil.copyfileobj(r, out, 1 << 20)
        took = max(1, int(time.monotonic() - started))
        print("  %s: Geofabrik's file, %.2f GB in %d s" % (code, os.path.getsize(pbf) / 1e9, took), file=sys.stderr)
        if size and os.path.getsize(pbf) != size:
            raise RuntimeError("download cut short")
        lines = os.path.join(work, "lines.json")
        with open(lines, "w") as f:
            json.dump(OSMIUM_LINES, f)
        # The boundary, from the same day's data.
        _osmium("tags-filter", pbf, "r/admin_level=2", "-o", os.path.join(work, "b.pbf"))
        _osmium("export", os.path.join(work, "b.pbf"), "-f", "geojsonseq", "-o", os.path.join(work, "b.json"))
        shape = boundary(_features(os.path.join(work, "b.json")), code)
        # Tunnel ways (whole, with their points).
        _osmium("tags-filter", pbf, "w/tunnel=yes", "-o", os.path.join(work, "t.pbf"))
        os.remove(pbf)
        tunnels = os.path.join(work, "t.pbf")
        if shape is None:
            # A boundary that can't be closed from this file (France's takes in its overseas
            # regions, which aren't in it): the whole file, Geofabrik's cut of the country with a
            # few kilometres around it. A tunnel on the border is then in both countries' maps too,
            # which the phone takes for one (TunnelMatch: fits at the same place).
            print("  %s: boundary not in Geofabrik's file, its whole cut is used" % code, file=sys.stderr)
        else:
            with open(os.path.join(work, "country.geojson"), "w") as f:
                json.dump({"type": "Feature", "properties": {}, "geometry": shape}, f)
            # Those with a point inside the country, as Overpass's way(area).
            _osmium("extract", "-p", os.path.join(work, "country.geojson"), "-s", "complete_ways",
                    tunnels, "-o", os.path.join(work, "c.pbf"))
            tunnels = os.path.join(work, "c.pbf")
        _osmium("export", tunnels, "-c", lines, "-f", "geojsonseq", "-o", os.path.join(work, "c.json"))
        return from_geojson(_features(os.path.join(work, "c.json")))
    finally:
        shutil.rmtree(work, ignore_errors=True)

# endregion

# region Index

INDEX_HEADER = "AARETUN-INDEX 2"
_INDEX_LINE = re.compile(r"^([A-Z]{2}) ([0-9a-f]{64}) ([0-9]+) ([0-9]+) ([A-Za-z0-9-]{1,60}\.aaretun) ([0-9]{8})$")
# A country is built again when its map is older than this.
MAX_AGE_DAYS = 30
PACK_MAGIC = b"AARETUNS"


def pack(map_bytes, signature):
    """The published file: the map with its signature (format at the top)."""
    if not 0 < len(signature) < 65536:
        raise ValueError("bad signature")
    return PACK_MAGIC + bytes([1]) + len(signature).to_bytes(2, "big") + signature + map_bytes


def unpack(data):
    """The reverse of [pack]: (map, signature)."""
    if data[:8] != PACK_MAGIC or len(data) < 11 or data[8] != 1:
        raise ValueError("not a packed tunnel map")
    n = int.from_bytes(data[9:11], "big")
    if n == 0 or len(data) < 11 + n + 1:
        raise ValueError("bad packed tunnel map")
    return data[11 + n:], data[11:11 + n]


def write_index(countries):
    """[countries]: code -> {"sha256", "bytes", "ways", "file"}. Sorted: the same maps, the same index."""
    lines = [INDEX_HEADER]
    for code in sorted(countries):
        c = countries[code]
        lines.append("%s %s %d %d %s %s" % (code, c["sha256"], c["bytes"], c["ways"], c["file"], c["date"]))
    return "\n".join(lines) + "\n"


def read_index(text):
    """The reverse of [write_index]; a malformed index raises ValueError."""
    lines = text.splitlines()
    if not lines or lines[0] != INDEX_HEADER:
        raise ValueError("not a tunnel maps index")
    out = {}
    for line in lines[1:]:
        m = _INDEX_LINE.match(line)
        if not m or m.group(1) in out:
            raise ValueError("bad index line")
        try:
            datetime.datetime.strptime(m.group(6), "%Y%m%d")
        except ValueError:
            raise ValueError("bad date in the index")
        out[m.group(1)] = {"sha256": m.group(2), "bytes": int(m.group(3)), "ways": int(m.group(4)), "file": m.group(5),
                           "date": m.group(6)}
    return out

# endregion


def build(code, ways):
    """The map file of [code] from its tunnel ways: long tunnels only, simplified."""
    kept = [(ow, simplify(pts)) for ow, pts in long_tunnels(ways)]
    data = encode(code, kept)
    if decode(data)[0] != code.upper():
        raise RuntimeError("the file doesn't read back")
    return data, len(kept)


def due(codes, index, first, today, max_age=MAX_AGE_DAYS, fast=None):
    """
    The countries to build now, in order: the [first] ones that are due, then the missing ones,
    then the others from the oldest; with [fast] (the codes Geofabrik has a file for), those come
    before the others, which wait on the shared Overpass servers. A country is due when it isn't
    in [index] or was built more than [max_age] days before [today] (a date).
    """
    def age(code):
        e = index.get(code)
        if e is None:
            return None
        return (today - datetime.datetime.strptime(e["date"], "%Y%m%d").date()).days

    todo = [c for c in codes if age(c) is None or age(c) > max_age]
    head = [c for c in first if c in todo]
    rest = sorted((c for c in todo if c not in head),
                  key=lambda c: (fast is not None and c not in fast, age(c) is not None, -(age(c) or 0), c))
    return head + rest


def ordered(codes, first):
    """[codes] with [first] (the ones wanted soonest) at the front, in that order."""
    head = [c for c in first if c in codes]
    return head + [c for c in codes if c not in head]


def merge_index(text, code, entry):
    """The index [text] (empty for none yet) with [code] set to [entry], or removed for None."""
    countries = read_index(text) if text else {}
    if entry is None:
        countries.pop(code, None)
    else:
        countries[code] = entry
    return write_index(countries)


def main(argv=None):
    """
    due INDEX [--first CC,..]   "CC FileName" per line: the countries to build now, in order
    country CC --out DIR        builds DIR/CC.tun; prints "<sha256> <ways>", nothing if no tunnel
    pack MAP SIG OUT CC WAYS    writes OUT (the map with its signature); prints its index line
    merge INDEX LINE            sets that country in the index file (created if missing)
    touch INDEX CC              marks an unchanged country as built today
    """
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[1])
    sub = ap.add_subparsers(dest="cmd", required=True)
    d = sub.add_parser("due")
    d.add_argument("index")
    d.add_argument("--first", default="")
    d.add_argument("--names", help="the names kept by the last run, used when the servers can't list the countries")
    d.add_argument("--save-names", help="where to write the names used, for the next run")
    one = sub.add_parser("country")
    one.add_argument("code")
    one.add_argument("--out", required=True)
    pk = sub.add_parser("pack")
    for a_ in ("map", "sig", "out", "code"):
        pk.add_argument(a_)
    pk.add_argument("ways", type=int)
    m = sub.add_parser("merge")
    m.add_argument("index")
    m.add_argument("line")
    t = sub.add_parser("touch")
    t.add_argument("index")
    t.add_argument("code")
    args = ap.parse_args(argv)
    today = datetime.datetime.now(datetime.timezone.utc).date()

    def load(path):
        try:
            with open(path) as f:
                text = f.read()
        except FileNotFoundError:
            return ""
        return text

    if args.cmd == "due":
        first = [x.strip().upper() for x in args.first.split(",") if x.strip()]
        text = load(args.index)
        try:
            index = read_index(text) if text else {}
        except ValueError:
            index = {}  # an index of an older format: everything is due
        names, cached = names_or_cached(countries, load(args.names) if args.names else "")
        if cached:
            print("the servers can't list the countries: the last run's list is used", file=sys.stderr)
        if args.save_names:
            with open(args.save_names, "w") as f:
                f.write(write_names(names))
        taken = set()
        files = {}
        for code in sorted(names):
            files[code] = file_name(names[code], code, taken)
            taken.add(files[code])
        fast = None
        try:
            with _get(GEOFABRIK_INDEX) as r:
                geo = json.load(r)
            fast = {c for c in names if geofabrik_extract(geo, c)}
        except Exception as e:  # without Geofabrik's list, the usual order
            print("Geofabrik's list not loaded (%s): the usual order" % e, file=sys.stderr)
        for code in due(sorted(names), index, first, today, fast=fast):
            print("%s %s" % (code, files[code]))
        return 0
    if args.cmd == "country":
        code = args.code.strip().upper()
        data, n = build(code, country_ways(code))
        if n == 0:
            return 0
        with open("%s/%s.tun" % (args.out, code), "wb") as f:
            f.write(data)
        print("%s %d" % (hashlib.sha256(data).hexdigest(), n))
        return 0
    if args.cmd == "pack":
        with open(args.map, "rb") as f:
            map_bytes = f.read()
        with open(args.sig, "rb") as f:
            sig = f.read()
        data = pack(map_bytes, sig)
        with open(args.out, "wb") as f:
            f.write(data)
        print("%s %s %d %d %s %s" % (args.code, hashlib.sha256(map_bytes).hexdigest(), len(data), args.ways,
                                     args.out.rsplit("/", 1)[-1], today.strftime("%Y%m%d")))
        return 0
    text = load(args.index)
    if args.cmd == "touch":
        index = read_index(text)
        entry = dict(index[args.code])
        entry["date"] = today.strftime("%Y%m%d")
        with open(args.index, "w") as f:
            f.write(merge_index(text, args.code, entry))
        return 0
    # merge
    line = read_index(INDEX_HEADER + "\n" + args.line + "\n")
    (code, entry), = line.items()
    with open(args.index, "w") as f:
        f.write(merge_index(text, code, entry))
    return 0


if __name__ == "__main__":
    sys.exit(main())
