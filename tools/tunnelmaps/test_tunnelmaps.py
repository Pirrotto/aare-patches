"""Tests of the tunnel maps builder: python3 -m unittest discover tools/tunnelmaps"""
import datetime
import gzip
import unittest

import tunnelmaps as tm


def line(lat, lon, n, step=0.001):
    """[n] points due north, about 111 m apart for step 0.001."""
    return [(lat + i * step, lon) for i in range(n)]


class EncodingTest(unittest.TestCase):
    def test_roundtrip(self):
        ways = [(True, [(47.3769, 8.5417), (47.3800, 8.5500)]), (False, [(-33.9, 151.2), (-33.8999, 151.2001), (-33.8, 151.3)])]
        country, back = tm.decode(tm.encode("ch", ways))
        self.assertEqual("CH", country)
        self.assertEqual(len(ways), len(back))
        for (ow, pts), (ow2, pts2) in zip(ways, back):
            self.assertEqual(ow, ow2)
            for a, b in zip(pts, pts2):
                self.assertAlmostEqual(a[0], b[0], places=6)
                self.assertAlmostEqual(a[1], b[1], places=6)

    def test_the_same_tunnels_give_the_same_bytes(self):
        ways = [(False, line(46.0, 8.0, 5))]
        self.assertEqual(tm.encode("CH", ways), tm.encode("CH", ways))

    def test_bad_input_is_refused(self):
        for bad in [("C", []), ("C1", []), ("CH", [(False, [(1, 1)])]), ("CH", [(False, [(91, 0), (0, 0)])]),
                    ("CH", [(False, [(0, 181), (0, 0)])])]:
            with self.assertRaises(ValueError, msg=str(bad)):
                tm.encode(*bad)

    def test_a_damaged_file_is_refused(self):
        good = gzip.decompress(tm.encode("CH", [(False, line(46.0, 8.0, 3))]))
        with self.assertRaises(ValueError):
            tm.decode(gzip.compress(b"XXXXXXX" + good[7:]))
        with self.assertRaises(ValueError):
            tm.decode(gzip.compress(good + b"\x00"))
        with self.assertRaises(Exception):
            tm.decode(gzip.compress(good[:-2]))

    def test_varint(self):
        self.assertEqual(b"\x00", tm.varint(0))
        self.assertEqual(b"\xac\x02", tm.varint(300))
        self.assertEqual(1, tm.zigzag(-1))
        self.assertEqual(2, tm.zigzag(1))
        with self.assertRaises(ValueError):
            tm.varint(-1)


class GeometryTest(unittest.TestCase):
    def test_distance(self):
        self.assertAlmostEqual(111.2, tm.distance_m((46.0, 8.0), (46.001, 8.0)), delta=0.5)

    def test_a_straight_tunnel_keeps_its_ends_only(self):
        self.assertEqual(2, len(tm.simplify(line(46.0, 8.0, 20))))

    def test_a_curve_is_kept(self):
        pts = line(46.0, 8.0, 5) + [(46.004, 8.0 + 0.001 * i) for i in range(1, 6)]
        out = tm.simplify(pts)
        self.assertIn((46.004, 8.0), out)
        self.assertEqual(pts[0], out[0])
        self.assertEqual(pts[-1], out[-1])

    def test_short_tunnels_are_dropped_but_a_long_one_split_in_ways_stays(self):
        short = (False, line(45.0, 7.0, 2))  # 111 m
        part1 = (False, line(46.0, 8.0, 2))  # 111 m
        part2 = (False, [line(46.0, 8.0, 2)[-1], (46.002, 8.0)])  # joined to part1: 222 m together
        kept = tm.long_tunnels([short, part1, part2])
        self.assertEqual([part1, part2], kept)


class OverpassTest(unittest.TestCase):
    def test_ways_and_directions(self):
        els = [
            {"type": "way", "tags": {"highway": "motorway"}, "geometry": [{"lat": 1, "lon": 1}, {"lat": 2, "lon": 2}]},
            {"type": "way", "tags": {"highway": "primary", "oneway": "-1"}, "geometry": [{"lat": 1, "lon": 1}, {"lat": 2, "lon": 2}]},
            {"type": "way", "tags": {"highway": "primary"}, "geometry": [{"lat": 1, "lon": 1}, {"lat": 2, "lon": 2}]},
            {"type": "way", "tags": {"highway": "primary"}, "geometry": [{"lat": 1, "lon": 1}]},
            {"type": "node", "lat": 1, "lon": 1},
        ]
        ways = tm.from_overpass(els)
        self.assertEqual(3, len(ways))
        self.assertTrue(ways[0][0])
        self.assertEqual([(2, 2), (1, 1)], ways[1][1])
        self.assertTrue(ways[1][0])
        self.assertFalse(ways[2][0])

    def test_build(self):
        data, n = tm.build("CH", [(False, line(46.0, 8.0, 5))])
        self.assertEqual(1, n)
        self.assertEqual("CH", tm.decode(data)[0])



class IndexTest(unittest.TestCase):
    def test_roundtrip_and_order(self):
        c = {"DE": {"sha256": "b" * 64, "bytes": 2, "ways": 3, "file": "Germany.aaretun", "date": "20261126"},
             "CH": {"sha256": "a" * 64, "bytes": 23783, "ways": 940, "file": "Switzerland.aaretun", "date": "20261101"}}
        text = tm.write_index(c)
        self.assertEqual("AARETUN-INDEX 2\nCH " + "a" * 64 + " 23783 940 Switzerland.aaretun 20261101\nDE " + "b" * 64
                         + " 2 3 Germany.aaretun 20261126\n", text)
        self.assertEqual(c, tm.read_index(text))

    def test_a_bad_index_is_refused(self):
        f = " Switzerland.aaretun 20261126"
        for bad in ["", "AARETUN-INDEX 1\n", "AARETUN-INDEX 2\nch " + "a" * 64 + " 1 1" + f,
                    "AARETUN-INDEX 2\nCH " + "a" * 63 + " 1 1" + f, "AARETUN-INDEX 2\nCH " + "a" * 64 + " -1 1" + f,
                    "AARETUN-INDEX 2\nCH " + "a" * 64 + " 1 1" + f + "\nCH " + "a" * 64 + " 1 1" + f,
                    "AARETUN-INDEX 2\nCH " + "a" * 64 + " 1 1 ../x.aaretun 20261126", "AARETUN-INDEX 2\nCH " + "a" * 64 + " 1 1",
                    "AARETUN-INDEX 2\nCH " + "a" * 64 + " 1 1 Switzerland.aaretun", "AARETUN-INDEX 2\nCH " + "a" * 64 + " 1 1 Switzerland.aaretun 20261340"]:
            with self.assertRaises(ValueError, msg=bad):
                tm.read_index(bad)



class PublishEachTest(unittest.TestCase):
    def test_order(self):
        self.assertEqual(["CH", "DE", "AT", "FR"], tm.ordered(["AT", "CH", "DE", "FR"], ["CH", "DE", "XX"]))
        self.assertEqual(["AT", "CH"], tm.ordered(["AT", "CH"], []))

    def test_merge_index(self):
        e = {"sha256": "a" * 64, "bytes": 5, "ways": 1, "file": "Switzerland.aaretun", "date": "20261101"}
        text = tm.merge_index("", "CH", e)
        self.assertEqual({"CH": e}, tm.read_index(text))
        e2 = {"sha256": "b" * 64, "bytes": 7, "ways": 2, "file": "Austria.aaretun", "date": "20261126"}
        text = tm.merge_index(text, "AT", e2)
        text = tm.merge_index(text, "CH", e2)
        self.assertEqual({"AT": e2, "CH": e2}, tm.read_index(text))
        self.assertEqual({"CH": e2}, tm.read_index(tm.merge_index(text, "AT", None)))



class PackTest(unittest.TestCase):
    def test_roundtrip(self):
        m = tm.encode("CH", [(False, line(46.0, 8.0, 3))])
        sig = bytes(range(70))
        packed = tm.pack(m, sig)
        self.assertEqual(b"AARETUNS\x01\x00\x46", packed[:11])
        self.assertEqual((m, sig), tm.unpack(packed))

    def test_bad_packs(self):
        for bad in [b"", b"AARETUNX\x01\x00\x01xy", b"AARETUNS\x02\x00\x01xy", b"AARETUNS\x01\x00\x05xy",
                    b"AARETUNS\x01\x00\x00y"]:
            with self.assertRaises(ValueError, msg=bad):
                tm.unpack(bad)
        with self.assertRaises(ValueError):
            tm.pack(b"m", b"")

    def test_file_names(self):
        self.assertEqual("Switzerland.aaretun", tm.file_name("Switzerland", "CH"))
        self.assertEqual("United-States.aaretun", tm.file_name("United States", "US"))
        self.assertEqual("Cote-d-Ivoire.aaretun", tm.file_name("Côte d'Ivoire", "CI"))
        self.assertEqual("XK.aaretun", tm.file_name("", "XK"))
        self.assertEqual("Congo-CG.aaretun", tm.file_name("Congo", "CG", {"Congo.aaretun"}))



class DueTest(unittest.TestCase):
    def test_what_is_built_and_in_which_order(self):
        import datetime
        today = datetime.date(2026, 11, 26)
        e = lambda d: {"sha256": "a" * 64, "bytes": 1, "ways": 1, "file": "X.aaretun", "date": d}
        index = {"CH": e("20261120"), "DE": e("20261001"), "AT": e("20261020"), "FR": e("20261125")}
        codes = ["AT", "CH", "DE", "FR", "IT", "US"]
        # CH and FR are recent: not due. IT and US are missing; DE (56 days) and AT (37) are old.
        self.assertEqual(["IT", "US", "DE", "AT"], tm.due(codes, index, [], today))
        # The first ones come first when they are due; a recent one stays out.
        self.assertEqual(["AT", "IT", "US", "DE"], tm.due(codes, index, ["CH", "AT"], today))
        self.assertEqual(codes, tm.due(codes, {}, [], today))


if __name__ == "__main__":
    unittest.main()


class TilesTest(unittest.TestCase):
    def test_split_covers_the_box_in_four(self):
        q = tm.split((40.0, 0.0, 50.0, 20.0))
        self.assertEqual(q, [(40.0, 0.0, 45.0, 10.0), (40.0, 10.0, 45.0, 20.0), (45.0, 0.0, 50.0, 10.0), (45.0, 10.0, 50.0, 20.0)])

    def test_a_way_in_two_tiles_is_kept_once(self):
        a = [{"type": "way", "id": 1, "x": 1}, {"type": "way", "id": 2}]
        b = [{"type": "way", "id": 2}, {"type": "way", "id": 3}]
        self.assertEqual([e["id"] for e in tm.merge_elements(a, b)], [1, 2, 3])

    def test_a_failing_tile_is_split_and_the_ways_merged(self):
        calls = []

        def fetch(box):
            calls.append(box)
            if box == (0.0, 0.0, 4.0, 4.0):
                raise RuntimeError("502")
            return [{"type": "way", "id": 7}, {"type": "way", "id": int(box[0] * 10 + box[1])}]

        out = tm.tile_elements("DE", (0.0, 0.0, 4.0, 4.0), 1, fetch)
        self.assertEqual(len(calls), 5)  # the whole tile, then its four quarters
        # Way 7 comes from every quarter but is kept once.
        self.assertEqual(sorted(e["id"] for e in out), [0, 2, 7, 20, 22])

    def test_a_tile_failing_at_the_last_depth_fails_the_country(self):
        def fetch(box):
            raise RuntimeError("502")
        with self.assertRaises(RuntimeError):
            tm.tile_elements("DE", (0.0, 0.0, 4.0, 4.0), 1, fetch)

    def test_no_tiles_after_the_deadline(self):
        with self.assertRaises(RuntimeError):
            tm.tile_elements("DE", (0.0, 0.0, 4.0, 4.0), 2, lambda b: [], deadline=0.0)


class NamesTest(unittest.TestCase):
    WORLD = {("%c%c" % (65 + i // 26, 65 + i % 26)): "Country %d" % i for i in range(200)}

    def test_names_roundtrip(self):
        names = {"CH": "Switzerland", "BA": "Bosnia and Herzegovina"}
        self.assertEqual(tm.read_names(tm.write_names(names)), names)

    def test_bad_lines_are_skipped(self):
        self.assertEqual(tm.read_names("CH Switzerland\nxx bad\nDE\n\nFR France\n"), {"CH": "Switzerland", "FR": "France"})

    def test_the_servers_list_is_used_when_it_comes(self):
        names, cached = tm.names_or_cached(lambda: {"CH": "Switzerland"}, tm.write_names(self.WORLD))
        self.assertEqual((names, cached), ({"CH": "Switzerland"}, False))

    def test_the_kept_list_is_used_when_the_servers_fail(self):
        def fail():
            raise RuntimeError("Overpass failed: HTTP Error 502")
        names, cached = tm.names_or_cached(fail, tm.write_names(self.WORLD))
        self.assertTrue(cached)
        self.assertEqual(names, self.WORLD)

    def test_a_small_kept_list_is_not_trusted(self):
        def fail():
            raise RuntimeError("Overpass failed")
        with self.assertRaises(RuntimeError):
            tm.names_or_cached(fail, "CH Switzerland\n")
        with self.assertRaises(RuntimeError):
            tm.names_or_cached(fail, "")


class GeofabrikTest(unittest.TestCase):
    INDEX = {"features": [
        {"properties": {"id": "europe", "iso3166-1:alpha2": [], "urls": {"pbf": "https://download.geofabrik.de/europe-latest.osm.pbf"}}},
        {"properties": {"id": "alps", "iso3166-1:alpha2": ["CH", "LI", "AT"], "urls": {"pbf": "https://download.geofabrik.de/europe/alps-latest.osm.pbf"}}},
        {"properties": {"id": "switzerland", "iso3166-1:alpha2": ["CH"], "urls": {"pbf": "https://download.geofabrik.de/europe/switzerland-latest.osm.pbf"}}},
        {"properties": {"id": "elsewhere", "iso3166-1:alpha2": ["XX"], "urls": {"pbf": "https://example.com/xx.osm.pbf"}}},
    ]}

    def test_the_smallest_extract_of_the_country_is_taken(self):
        self.assertEqual("https://download.geofabrik.de/europe/switzerland-latest.osm.pbf", tm.geofabrik_extract(self.INDEX, "CH"))
        self.assertEqual("https://download.geofabrik.de/europe/alps-latest.osm.pbf", tm.geofabrik_extract(self.INDEX, "AT"))

    def test_no_extract_or_one_off_geofabrik_is_not_used(self):
        self.assertIsNone(tm.geofabrik_extract(self.INDEX, "FR"))
        self.assertIsNone(tm.geofabrik_extract(self.INDEX, "XX"))
        self.assertIsNone(tm.geofabrik_extract({}, "CH"))

    def test_the_country_boundary_is_found(self):
        poly = {"type": "MultiPolygon", "coordinates": []}
        features = [
            {"properties": {"ISO3166-1": "CH", "admin_level": "4"}, "geometry": {"type": "Polygon", "coordinates": []}},
            {"properties": {"ISO3166-1": "DE", "admin_level": "2"}, "geometry": {"type": "Polygon", "coordinates": []}},
            {"properties": {"ISO3166-1": "CH", "admin_level": "2"}, "geometry": {"type": "LineString", "coordinates": []}},
            {"properties": {"ISO3166-1": "CH", "admin_level": "2"}, "geometry": poly},
        ]
        self.assertIs(poly, tm.boundary(features, "CH"))
        self.assertIsNone(tm.boundary(features, "FR"))

    def test_only_car_road_tunnels_are_kept_in_their_direction(self):
        line = lambda *pts: {"type": "LineString", "coordinates": [[lon, lat] for lat, lon in pts]}
        features = [
            {"properties": {"highway": "motorway", "tunnel": "yes"}, "geometry": line((46.0, 8.0), (46.01, 8.0))},
            {"properties": {"highway": "primary", "tunnel": "yes", "oneway": "-1"}, "geometry": line((46.0, 8.1), (46.01, 8.1))},
            {"properties": {"highway": "footway", "tunnel": "yes"}, "geometry": line((46.0, 8.2), (46.01, 8.2))},
            {"properties": {"highway": "primary", "tunnel": "building_passage"}, "geometry": line((46.0, 8.3), (46.01, 8.3))},
            {"properties": {"railway": "rail", "tunnel": "yes"}, "geometry": line((46.0, 8.4), (46.01, 8.4))},
            {"properties": {"highway": "primary", "tunnel": "yes"}, "geometry": {"type": "Point", "coordinates": [8.5, 46.0]}},
        ]
        ways = tm.from_geojson(features)
        self.assertEqual([(True, [(46.0, 8.0), (46.01, 8.0)]), (True, [(46.01, 8.1), (46.0, 8.1)])], ways)

    def test_without_osmium_geofabrik_is_skipped(self):
        which = tm.shutil.which
        tm.shutil.which = lambda name: None
        try:
            self.assertIsNone(tm.geofabrik_ways("CH"))
        finally:
            tm.shutil.which = which

    def test_overpass_does_it_when_geofabrik_fails_or_has_nothing(self):
        geo, over = tm.geofabrik_ways, tm.overpass_ways
        tm.overpass_ways = lambda code: ["overpass " + code]
        try:
            def fails(code):
                raise RuntimeError("download cut short")
            tm.geofabrik_ways = fails
            self.assertEqual(["overpass FR"], tm.country_ways("FR"))
            tm.geofabrik_ways = lambda code: None
            self.assertEqual(["overpass FR"], tm.country_ways("FR"))
            tm.geofabrik_ways = lambda code: ["geofabrik " + code]
            self.assertEqual(["geofabrik FR"], tm.country_ways("FR"))
        finally:
            tm.geofabrik_ways, tm.overpass_ways = geo, over


class GeofabrikFirstTest(unittest.TestCase):
    TODAY = datetime.date(2026, 11, 29)

    def test_countries_with_a_geofabrik_file_come_first(self):
        # AI and BB have no Geofabrik file: they wait on Overpass, after FR and NL.
        order = tm.due(["AI", "BB", "CH", "FR", "NL"], {}, ["CH"], self.TODAY, fast={"CH", "FR", "NL"})
        self.assertEqual(["CH", "FR", "NL", "AI", "BB"], order)

    def test_without_the_list_the_order_is_unchanged(self):
        self.assertEqual(["CH", "AI", "BB", "FR"], tm.due(["AI", "BB", "CH", "FR"], {}, ["CH"], self.TODAY))
